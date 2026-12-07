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

  test("monitor.s: E erases a page, W writes SRAM->Flash, C copies Flash->SRAM, S shadows a window into writable RAM") {
    val image = build("monitor.s")
    assert(image.length == 0x1000, s"expected a full 4K ROM image, got ${image.length} bytes")

    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 1) { dut =>
      // Short, test-only -- see the class header. byteProgramNs matters for "W" the way
      // pageEraseNs does for "E": the real 20us would make a page of programming cost tens of
      // thousands of simulated CPU cycles for nothing this test is trying to prove.
      val mem = new SimMemory(pageEraseNs = 1000.0, byteProgramNs = 200.0)
      // image covers $F000-$FFFF; window 15 (the monitor's boot page) defaults to Flash bank 0,
      // so it loads verbatim at physical offset 0.
      for (i <- image.indices) mem.flash(0 + i) = image(i)
      val resetVector = mem.flash(0x0FFC) | (mem.flash(0x0FFD) << 8)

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

      // ---- W 11 33 -- write SRAM bank $11 into Flash bank $33, the inverse of "C".
      // SimMemory's SRAM is zero-initialised and $00 is a byte that genuinely needs programming,
      // so the source page is filled with $FF first and only a few real values planted. That
      // exercises the skip-already-erased path across most of the page -- and keeps the test to a
      // few thousand cycles instead of 4096 full program sequences -- while still covering the
      // values that matter. $7F and $00 have bit 7 CLEAR, which is what makes the DQ7 poll
      // compare against the byte's own bit 7 rather than erase's "wait for 1": the shortcut would
      // hang forever on these two.
      for (i <- 0 until 4096) mem.sram(mem.physAddr(page = 0x11, cpuA = i)) = 0xFF
      val payload = Map(0 -> 0xA5, 1 -> 0x00, 2 -> 0x7F, 3 -> 0x80, 4095 -> 0x5A)
      for ((off, v) <- payload) mem.sram(mem.physAddr(page = 0x11, cpuA = off)) = v
      // The destination has to be erased first: programming can only clear bits, which is exactly
      // why "W" does not erase for you.
      for (i <- 0 until 4096) mem.flash(mem.physAddr(page = 0x33, cpuA = i)) = 0xFF
      mem.flash(mem.physAddr(page = 0x34, cpuA = 0)) = 0x77 // adjacent-page sentinel

      send("W 11 33\r")
      expect("W 11 33\r\nwriting...\r\n\r\n> ")
      for ((off, v) <- payload) {
        val got = mem.flash(mem.physAddr(page = 0x33, cpuA = off))
        assert(got == v,
          f"offset $$$off%X should have been programmed to $$$v%02X, got $$$got%02X")
      }
      assert(mem.flash(mem.physAddr(page = 0x33, cpuA = 5)) == 0xFF,
        "a source byte of $FF must be skipped, leaving the destination erased")
      assert(mem.flash(mem.physAddr(page = 0x34, cpuA = 0)) == 0x77,
        "an adjacent page must be untouched by W")

      // ---- C 32 10 -- copy Flash bank $32's content into SRAM bank $10.
      mem.flash(mem.physAddr(page = 0x32, cpuA = 0)) = 0x99
      mem.flash(mem.physAddr(page = 0x32, cpuA = 1)) = 0xAB
      send("C 32 10\r")
      expect("C 32 10\r\n\r\n> ")
      assert(mem.sram(mem.physAddr(page = 0x10, cpuA = 0)) == 0x99, "copied byte 0 should match the Flash source")
      assert(mem.sram(mem.physAddr(page = 0x10, cpuA = 1)) == 0xAB, "copied byte 1 should match the Flash source")

      // ---- S 8 20 -- shadow window 8 into SRAM bank $20. Window 8 is SRAM by default now (only
      // window 15 defaults to Flash), so first explicitly point it at {Flash, bank 8} via "P"
      // (an otherwise-unused bank -- not the monitor's own live code, which now lives in bank 0
      // via window 15) before planting the sentinel, to genuinely exercise "shadow a Flash-mapped
      // window" rather than one that's already SRAM-backed.
      send("P 8 88\r") // {Flash, bank 8}: 0x88 = 0x80 | 8
      expect("P 8 88\r\nwindow 8 -> {Flash, bank 8}\r\n\r\n> ")
      mem.flash(mem.physAddr(page = 8, cpuA = 0)) = 0x42
      send("S 8 20\r")
      expect("S 8 20\r\n\r\n> ")
      assert(mem.sram(mem.physAddr(page = 0x20, cpuA = 0)) == 0x42,
        "shadow copy should preserve window 8's original content")

      // D through window 8 should now actually mutate SRAM bank $20 directly -- proving the
      // window is genuinely RAM-backed, not just that a printed confirmation looked right.
      send("D 8000 EA\r")
      expect("D 8000 EA\r\n\r\n> ")
      assert(mem.sram(mem.physAddr(page = 0x20, cpuA = 0)) == 0xEA,
        "window 8 should now be genuinely writable (SRAM-backed) -- the deposit should actually stick")
    }
  }
}
