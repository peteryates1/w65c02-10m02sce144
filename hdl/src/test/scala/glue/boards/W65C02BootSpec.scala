package glue.boards

import glue.sim.{Cpu6502, SimMemory, SimSystem, UartBridge}
import org.scalatest.funsuite.AnyFunSuite
import spinal.core.sim._

import java.io.{ByteArrayOutputStream, File, PipedInputStream, PipedOutputStream}
import java.nio.file.Files
import scala.sys.process._

// Boots the board the way a real one boots: the UFM boot ROM overlaid at $FC00-$FFFF, running
// the actual firmware/w65c02/bootloader.s binary built by the real cc65 toolchain, against a
// real W65C02GlueTop with the UFM's multi-microsecond read latency modelled rather than wished
// away. What these tests are really for is the two decisions the bootloader makes -- hand over
// to Flash, or pull an image in over the UART -- plus the one timing claim its receive loop
// rests on.
//
// Cpu6502 doesn't model a 65C02 reset sequence (see its header), so `pc` starts at $FC00 rather
// than being fetched from $FFFC. The overlay serving that vector is checked separately, by
// putting the Flash program somewhere only reachable once the overlay is gone.
class W65C02BootSpec extends AnyFunSuite {

  private val firmwareDir = new File("../firmware/w65c02").getCanonicalFile

  // Must match W65C02UartSpec/W65C02GlueTestHarness.simRefFreq: 8 samples/bit at divider 67.
  private val bitPeriodNs = 68 * 8 * 16.0

  /** Builds bootloader.s with the real toolchain and returns it as the 512 UFM words the
    * hardware would get from bootloader.mif -- same little-endian packing as bin2mif.py, so a
    * byte-order mistake here would be a byte-order mistake there. */
  private def buildUfm(defines: String*): Seq[Int] = {
    val out = File.createTempFile("w65c02-ufm-", ".bin")
    out.deleteOnExit()
    val cmd = Seq("cl65", "-t", "none", "-C", "ufm.cfg", "--cpu", "65C02") ++
      defines.flatMap(d => Seq("-Wa", s"-D$d")) ++
      Seq("-o", out.getAbsolutePath, "bootloader.s")
    val log = new StringBuilder
    val exitCode = Process(cmd, cwd = firmwareDir).!(ProcessLogger(l => log.append(l).append('\n')))
    assert(exitCode == 0, s"cl65 failed (exit $exitCode) building bootloader.s:\n$log")
    val bytes = Files.readAllBytes(out.toPath).map(_ & 0xFF)
    assert(bytes.length == 1024, s"expected a 1KB UFM image (see ufm.cfg), got ${bytes.length}")
    (0 until 512).map(i => bytes(2 * i) | (bytes(2 * i + 1) << 8))
  }

  /** Runs PHI2 cycles until `done`, or fails after `limit` of them. */
  private def runUntil(sys: SimSystem, limit: Int, what: String)(done: => Boolean): Int = {
    var cycles = 0
    while (!done) {
      assert(cycles < limit, s"gave up after $limit PHI2 cycles waiting for $what")
      sys.runCycle()
      cycles += 1
    }
    cycles
  }

  test("a bootable Flash image is handed over to, from inside the overlay window") {
    // LISTEN=1 shortens the host-request window from ~130ms of simulated time to ~4ms; the
    // timeout then expires on its own, which is the path a board with good Flash and no host
    // actually takes.
    val ufm = buildUfm("LISTEN=1")
    SimConfig.compile(new W65C02GlueTestHarness(W65C02GlueTestHarness.bootCfg(ufm)))
      .doSim(seed = 1) { dut =>
        val mem = new SimMemory

        // The Flash program sits at $FE00 -- deliberately INSIDE the overlay window. If the
        // bootloader failed to clear the overlay before jumping, these bytes would be shadowed
        // by the UFM and the CPU would execute something else entirely, so reaching them is
        // what proves the overlay actually went away.
        //   $FE00  A9 5A     LDA #$5A
        //   $FE02  8D 00 30  STA $3000     ; window 3 -> SRAM bank 3
        //   $FE05  4C 05 FE  JMP $FE05     ; spin (the "done" marker)
        val prog = Seq(0xA9, 0x5A, 0x8D, 0x00, 0x30, 0x4C, 0x05, 0xFE)
        for ((b, i) <- prog.zipWithIndex) mem.flash(mem.physAddr(page = 0, cpuA = 0xFE00 + i)) = b
        mem.flash(mem.physAddr(page = 0, cpuA = 0xFFFC)) = 0x00 // reset vector -> $FE00
        mem.flash(mem.physAddr(page = 0, cpuA = 0xFFFD)) = 0xFE

        val cpu = new Cpu6502(startPc = 0xFC00)
        val sys = new SimSystem(dut, cpu, mem)
        sys.startClock()
        dut.io.rxd #= true // idle: no host asking for the loader
        dut.io.rts #= true

        // Waits on the sentinel write, not on pc: the CPU's pc reaches the spin address while
        // it is still fetching the STA's operand bytes, a cycle before the write cycle itself.
        val cycles = runUntil(sys, 12000, "the Flash program's sentinel write")(
          mem.sram(mem.physAddr(page = 3, cpuA = 0x3000)) == 0x5A)
        info(s"handed over to Flash after $cycles PHI2 cycles")
        // Then the JMP that follows it: pc steps through its operand fetches before landing
        // back on the spin address, so wait for that rather than counting cycles.
        runUntil(sys, 8, "the Flash program's spin loop")(cpu.pc == 0xFE05)
      }
  }

  test("blank Flash falls into the loader, which maps the received image and hands over to it") {
    val ufm = buildUfm("LISTEN=1", "PAGES=1")
    SimConfig.compile(new W65C02GlueTestHarness(W65C02GlueTestHarness.bootCfg(ufm, latencyTicks = 48)))
      .doSim(seed = 2) { dut =>
        val mem = new SimMemory // Flash is all $FF -- i.e. erased, nothing to boot

        // What the host sends: one page, starting with a program that drops a sentinel.
        //   $F000  A9 A5     LDA #$A5
        //   $F002  8D 00 40  STA $4000     ; window 4 -> SRAM bank 4
        //   $F005  4C 05 F0  JMP $F005     ; spin
        val prog = Seq(0xA9, 0xA5, 0x8D, 0x00, 0x40, 0x4C, 0x05, 0xF0)
        val payload = (prog ++ Seq.fill(256 - prog.length)(0xEA)).map(_.toByte).toArray

        // PAGES=1 means the loader only fills the first 256 bytes of the bank, so the vector at
        // offset $FFC that a full 16-page image would have brought with it has to be seeded here
        // instead. Everything the loader itself does -- receive, map window 15, read the vector,
        // hand over -- is still exercised.
        mem.sram(mem.physAddr(page = 15, cpuA = 0xFFFC)) = 0x00 // -> $F000
        mem.sram(mem.physAddr(page = 15, cpuA = 0xFFFD)) = 0xF0

        val fromDut = new ByteArrayOutputStream
        val toDut   = new PipedOutputStream
        UartBridge.txToStream(dut, fromDut, bitPeriodNs)
        UartBridge.rxFromStream(dut, new PipedInputStream(toDut, 1 << 16), bitPeriodNs)

        val cpu = new Cpu6502(startPc = 0xFC00)
        val sys = new SimSystem(dut, cpu, mem)
        sys.startClock()
        dut.io.rts #= true

        toDut.write('L'.toInt) // ask for the loader
        toDut.flush()
        runUntil(sys, 20000, "the loader's 'K' acknowledgement")(fromDut.toByteArray.contains('K'.toByte))

        toDut.write(payload)
        toDut.flush()
        val cycles = runUntil(sys, 60000, "the loaded program's sentinel write")(
          mem.sram(mem.physAddr(page = 4, cpuA = 0x4000)) == 0xA5)
        info(s"loaded 256 bytes and handed over after $cycles PHI2 cycles")
        runUntil(sys, 8, "the loaded program's spin loop")(cpu.pc == 0xF005)

        for ((b, i) <- payload.zipWithIndex) {
          assert(mem.sram(mem.physAddr(page = 15, cpuA = 0x1000 + i)) == (b & 0xFF),
            s"payload byte $i should have landed in SRAM bank 15")
        }
        assert(mem.sram(mem.physAddr(page = 4, cpuA = 0x4000)) == 0xA5,
          "the loaded image's STA $4000 should have landed in SRAM bank 4")
      }
  }

  test("the receive loop keeps up with back-to-back bytes at the UFM's real read latency") {
    // The claim in bootloader.s is ~42us to consume a byte and get back to polling, against the
    // 87us a 115200 byte takes on the wire -- with every instruction fetched through the UFM at
    // its real ~3.2us-per-word latency (latencyTicks defaults to that). If that margin were
    // wrong the holding register would be overwritten before the loop read it and bytes would go
    // missing, so streaming at full line rate and checking every byte arrived in order is a
    // direct test of it. PAGES=1 means the loader is still receiving when this ends -- the
    // handover is test 2's business, not this one's.
    val ufm = buildUfm("LISTEN=1", "PAGES=1")
    SimConfig.compile(new W65C02GlueTestHarness(W65C02GlueTestHarness.bootCfg(ufm)))
      .doSim(seed = 3) { dut =>
        val mem = new SimMemory
        val stream = (0 until 16).map(i => (0x11 * i).toByte).toArray

        val fromDut = new ByteArrayOutputStream
        val toDut   = new PipedOutputStream
        UartBridge.txToStream(dut, fromDut, bitPeriodNs)
        UartBridge.rxFromStream(dut, new PipedInputStream(toDut, 1 << 16), bitPeriodNs)

        val cpu = new Cpu6502(startPc = 0xFC00)
        val sys = new SimSystem(dut, cpu, mem)
        sys.startClock()
        dut.io.rts #= true

        toDut.write('L'.toInt)
        toDut.flush()
        runUntil(sys, 20000, "the loader's 'K' acknowledgement")(fromDut.toByteArray.contains('K'.toByte))

        toDut.write(stream) // back-to-back, no inter-byte gap
        toDut.flush()
        runUntil(sys, 40000, "all 16 streamed bytes to be stored")(
          mem.sram(mem.physAddr(page = 15, cpuA = 0x1000 + stream.length - 1)) == (stream.last & 0xFF))

        for ((b, i) <- stream.zipWithIndex) {
          assert(mem.sram(mem.physAddr(page = 15, cpuA = 0x1000 + i)) == (b & 0xFF),
            s"streamed byte $i was dropped or stored out of order -- the receive loop is too slow")
        }
      }
  }
}
