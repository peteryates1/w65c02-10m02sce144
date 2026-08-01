package glue.boards

import glue.sim.{Cpu6502, SimMemory, SimSystem, UartBridge}
import org.scalatest.funsuite.AnyFunSuite
import spinal.core.sim._

import java.io.{File, PipedInputStream, PipedOutputStream}
import java.nio.file.Files
import scala.sys.process._

// Builds firmware/w65c02/monitor.s through the real cc65 toolchain and drives a full UART
// session against it -- the same UartBridge bit-banging W65C02UartPtyDemo uses to talk to a real
// terminal over a PTY, just wired to in-JVM PipedInputStream/PipedOutputStream pairs instead of a
// PTY, so the whole thing is a normal automated (no external process) ScalaTest. Scripts a
// command sequence covering the monitor's whole command set (boot banner, D deposit, M examine,
// P page-table set, G call-and-return) and asserts on the exact transcript.
class W65C02MonitorSpec extends AnyFunSuite {

  private val firmwareDir = new File("../firmware/w65c02").getCanonicalFile
  // Matches UartCtrl's actual bit period at 50MHz/115200 baud -- see W65C02UartPtyDemo/W65C02UartSpec.
  private val bitPeriodNs = 54 * 8 * 20.0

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

  test("monitor.s: boot banner, D/M round-trip, P bank-switch, and G call-and-return all work over UART") {
    val image = build("monitor.s")
    assert(image.length == 0x1000, s"expected a full 4K ROM image, got ${image.length} bytes")

    // The image covers $F000-$FFFF and lives in the DUT's own BRAM (window 15's boot ROM), not
    // in Flash -- nothing has to be provisioned for the CPU to find a reset vector and boot.
    val resetVector = image(0x0FFC) | (image(0x0FFD) << 8)

    SimConfig.compile(new W65C02GlueTestHarness(image.toSeq)).doSim(seed = 1) { dut =>
      val mem = new SimMemory

      val cpu = new Cpu6502(startPc = resetVector)
      val sys = new SimSystem(dut, cpu, mem)
      sys.startClock()

      // toDut: test -> UartBridge.rxFromStream -> dut.rxd. fromDut: dut.txd -> UartBridge.txToStream -> test.
      val toDutOut = new PipedOutputStream()
      val toDutIn = new PipedInputStream(toDutOut)
      val fromDutOut = new PipedOutputStream()
      val fromDutIn = new PipedInputStream(fromDutOut)

      UartBridge.txToStream(dut, fromDutOut, bitPeriodNs)
      UartBridge.rxFromStream(dut, toDutIn, bitPeriodNs)

      fork { while (true) sys.runCycle() }

      def send(s: String): Unit = for (c <- s) toDutOut.write(c.toInt & 0xFF)

      def readByte(): Int = {
        val deadlineNs = simTime() + (bitPeriodNs * 10 * 200).toLong // ~200 char-times
        while (fromDutIn.available() == 0) {
          assert(simTime() < deadlineNs, "timed out waiting for a response byte from the monitor")
          sleep(bitPeriodNs)
        }
        fromDutIn.read()
      }

      def expect(s: String): Unit = {
        val got = new StringBuilder
        for (_ <- s.indices) got.append(readByte().toChar)
        assert(got.toString == s, s"expected ${s.map(_.toInt)} but got ${got.toString.map(_.toInt)}")
      }

      expect("\r\nW65C02 MONITOR\r\n\r\n> ")

      // D 1000 EA -- deposit a byte, no output of its own beyond the echo + fresh prompt.
      send("D 1000 EA\r")
      expect("D 1000 EA\r\n\r\n> ")

      // M 1000 -- should read back the byte just deposited.
      send("M 1000\r")
      expect("M 1000\r\n1000: EA 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 \r\n\r\n> ")

      // P 1 19 -- redirect window 1 to {SRAM, bank 25 decimal == $19}, shown in decimal. Verify
      // the redirect actually took effect (not just the printed confirmation) via a sentinel
      // byte planted at bank 25's copy of $1000, the same way W65C02Cc65Spec verifies bank
      // switches -- checking dut.io.page directly would be checking a transient combinational
      // signal for whatever address the CPU happens to be driving moments later, not a real
      // assertion about window 1's mapping.
      mem.sram(mem.physAddr(page = 25, cpuA = 0x1000)) = 0x77
      send("P 1 19\r")
      expect("P 1 19\r\nwindow 1 -> {SRAM, bank 25}\r\n\r\n> ")
      send("M 1000\r")
      expect("M 1000\r\n1000: 77 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 \r\n\r\n> ")

      // D 1010 60 -- deposit a bare RTS, then G 1010 should call it and immediately return.
      send("D 1010 60\r")
      expect("D 1010 60\r\n\r\n> ")
      send("G 1010\r")
      expect("G 1010\r\nrunning...\r\n\r\n> ")

      // D into window 15 is refused rather than silently dropped: the window is read-only in
      // hardware, so the store would never land and a following M would show the old value.
      send("D F100 EA\r")
      expect("D F100 EA\r\n?\r\n\r\n> ")

      // The check is per byte, not just on the start address -- this one starts in writable
      // SRAM and walks into the protected window, so the first two bytes land and the third
      // is refused.
      send("D EFFE 11 22 33\r")
      expect("D EFFE 11 22 33\r\n?\r\n\r\n> ")
      send("M EFFE\r")
      expect("M EFFE\r\nEFFE: 11 22 ")
    }
  }
}
