package glue.boards

import glue.sim.{Cpu6502, SimMemory, SimSystem, UartBridge}
import org.scalatest.funsuite.AnyFunSuite
import spinal.core.sim._

import java.io.{File, PipedInputStream, PipedOutputStream}
import java.nio.file.Files
import scala.sys.process._

// Builds firmware/w65c02/monitor.s and drives its Flash-management commands (E/C/S) over a
// scripted UART session -- same UartBridge/piped-stream technique as W65C02MonitorSpec. Uses a
// short, explicitly test-only pageEraseNs override: SimMemorySpec already verifies the Flash
// command-sequence state machine and the real ~25ms default's timing arithmetic directly and
// fast (no DUT needed for that), so this test is about the real bus/firmware mechanics -- does
// the actual DUT + firmware sequence (window 1 + the Flash bank-override register) reach and
// trigger SimMemory's erase correctly -- and paying the real ~25ms here would only slow the
// automated suite down without testing anything this test doesn't already cover.
class W65C02FlashCommandsSpec extends AnyFunSuite {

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

  test("monitor.s: E erases a page, C copies Flash->SRAM, S shadows a window into writable RAM") {
    val image = build("monitor.s")
    assert(image.length == 0x8000, s"expected a full 32K ROM image, got ${image.length} bytes")

    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 1) { dut =>
      val mem = new SimMemory(pageEraseNs = 1000.0) // short, test-only -- see class header
      for (i <- image.indices) mem.flash(0x8000 + i) = image(i)
      val resetVector = mem.flash(0xFFFC) | (mem.flash(0xFFFD) << 8)

      val cpu = new Cpu6502(startPc = resetVector)
      val sys = new SimSystem(dut, cpu, mem)
      sys.startClock()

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

      // ---- E 30 -- erase Flash bank $30 (48); confirm the whole page is cleared and an
      // adjacent page ($31) is untouched.
      mem.flash(mem.physAddr(page = 0x30, cpuA = 0)) = 0x11
      mem.flash(mem.physAddr(page = 0x31, cpuA = 0)) = 0x22
      send("E 30\r")
      expect("E 30\r\nerasing...\r\n\r\n> ")
      assert(mem.flash(mem.physAddr(page = 0x30, cpuA = 0)) == 0xFF, "target page should be erased")
      assert(mem.flash(mem.physAddr(page = 0x30, cpuA = 4095)) == 0xFF, "erase should cover the whole 4K page")
      assert(mem.flash(mem.physAddr(page = 0x31, cpuA = 0)) == 0x22, "an adjacent page must be untouched")

      // ---- C 32 10 -- copy Flash bank $32's content into SRAM bank $10.
      mem.flash(mem.physAddr(page = 0x32, cpuA = 0)) = 0x99
      mem.flash(mem.physAddr(page = 0x32, cpuA = 1)) = 0xAB
      send("C 32 10\r")
      expect("C 32 10\r\n\r\n> ")
      assert(mem.sram(mem.physAddr(page = 0x10, cpuA = 0)) == 0x99, "copied byte 0 should match the Flash source")
      assert(mem.sram(mem.physAddr(page = 0x10, cpuA = 1)) == 0xAB, "copied byte 1 should match the Flash source")

      // ---- S 8 20 -- shadow window 8 (default Flash bank 8) into SRAM bank $20: confirm the
      // original content survived the copy, and that the window is now genuinely writable (a D
      // deposit actually sticks -- proving it's RAM-backed now, unlike the original Flash
      // mapping, not just that the printed confirmation looked right).
      mem.flash(mem.physAddr(page = 8, cpuA = 0)) = 0x42
      send("S 8 20\r")
      expect("S 8 20\r\n\r\n> ")
      assert(mem.sram(mem.physAddr(page = 0x20, cpuA = 0)) == 0x42,
        "shadow copy should preserve window 8's original content")

      // D through window 8 should now actually mutate SRAM bank $20 directly -- proving the
      // window is genuinely RAM-backed, not just that a printed confirmation looked right. (Not
      // checked via "M 8000": bank 8 is the live monitor image itself, so bytes beyond the one
      // sentinel this test controls hold real, unpredictable-to-a-reader code, not zeros.)
      send("D 8000 EA\r")
      expect("D 8000 EA\r\n\r\n> ")
      assert(mem.sram(mem.physAddr(page = 0x20, cpuA = 0)) == 0xEA,
        "window 8 should now be genuinely writable (SRAM-backed) -- the deposit should actually stick")
    }
  }
}
