package glue.boards

import glue.sim.{Cpu6502, SimMemory, SimSystem}
import org.scalatest.funsuite.AnyFunSuite
import spinal.core.sim._

import java.io.File
import java.nio.file.Files
import scala.sys.process._

// Builds firmware/w65c02/examples/bankswitch.s through the real cc65 toolchain (ca65/ld65, via
// cl65) and runs the resulting binary through Cpu6502 against a real W65C02GlueTop -- the same
// exercise as W65C02RunCodeSpec's hand-assembled BankSwitchProgram, but proving the toolchain
// integration itself (firmware/w65c02/w65c02.cfg, crt0.s, the cl65 invocation) produces
// something Cpu6502 can actually run, not just that Cpu6502 can execute hand-picked bytes.
class W65C02Cc65Spec extends AnyFunSuite {

  private val firmwareDir = new File("../firmware/w65c02").getCanonicalFile

  private def build(sourceRelPath: String): Array[Int] = {
    val outFile = File.createTempFile("w65c02-cc65-", ".bin")
    outFile.deleteOnExit()
    val cmd = Seq("cl65", "-t", "none", "-C", "w65c02.cfg", "--cpu", "65C02",
      "-o", outFile.getAbsolutePath, "crt0.s", sourceRelPath)
    val log = new StringBuilder
    val logger = ProcessLogger(line => log.append(line).append('\n'))
    val exitCode = Process(cmd, cwd = firmwareDir).!(logger)
    assert(exitCode == 0, s"cl65 failed (exit $exitCode) building $sourceRelPath in $firmwareDir:\n$log")
    Files.readAllBytes(outFile.toPath).map(_ & 0xFF)
  }

  test("firmware/w65c02/examples/bankswitch.s assembles and runs the same bank-switch exercise") {
    val image = build("examples/bankswitch.s")
    assert(image.length == 0x1000, s"expected a full 4K ROM image (see w65c02.cfg's ROM fill), got ${image.length} bytes")

    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 1) { dut =>
      val mem = new SimMemory
      // image covers $F000-$FFFF; under the default boot mapping window 15 is the only Flash
      // window, defaulting to bank 0, so the image loads verbatim at physical offset 0.
      for (i <- image.indices) mem.flash(0 + i) = image(i)
      // Same sentinels as W65C02RunCodeSpec's BankSwitchProgram.
      mem.sram(mem.physAddr(page = 1, cpuA = 0x1000)) = 0xAA
      mem.sram(mem.physAddr(page = 25, cpuA = 0x1000)) = 0x55

      // Genuinely read the linked RESET vector rather than assuming an entry address -- crt0.s
      // put reset's address at $FFFC/$FFFD, exactly where a real 65C02 would fetch it from
      // (physically bank 0's own $0FFC/$0FFD, per window 15's default mapping).
      val resetVector = mem.flash(0x0FFC) | (mem.flash(0x0FFD) << 8)
      val cpu = new Cpu6502(startPc = resetVector)
      val sys = new SimSystem(dut, cpu, mem)
      sys.startClock()
      // ~7 cycles of crt0 (LDX#/TXS/JMP) + ~19 of the program body to reach the spin loop.
      sys.run(40)

      assert(mem.sram(mem.physAddr(page = 1, cpuA = 0x1000)) == 0x42,
        "STA $1000 should have landed in bank 1 (window 1's mapping at that point)")
      assert(cpu.a == 0x55, f"A should hold the bank-25 sentinel (0x55), got 0x${cpu.a}%02x")
      assert(mem.sram(mem.physAddr(page = 25, cpuA = 0x1001)) == 0x55,
        "STA $1001 should have landed in bank 25 (window 1's mapping after the remap)")
    }
  }
}
