package glue.boards

import org.scalatest.funsuite.AnyFunSuite
import spinal.core._
import spinal.core.sim._

// W65C02GlueTestHarness lives in its own file (W65C02GlueTestHarness.scala) -- it's shared
// with W65C02RunCodeSpec.
class W65C02GlueTopSpec extends AnyFunSuite {

  // W65C02GlueTop takes its clock on a plain named port (clk50), not SpinalSim's synthetic
  // default "clk" -- so dut.clockDomain (which drives that synthetic default) never ticks our
  // logic at all. Drive clk50 by hand instead, and step by counting its edges.
  def startClock(dut: W65C02GlueTestHarness, period: Long = 10): Unit = {
    dut.io.clk50 #= false
    fork {
      while (true) {
        sleep(period / 2)
        dut.io.clk50 #= !dut.io.clk50.toBoolean
      }
    }
  }

  def step(dut: W65C02GlueTestHarness, cycles: Int = 1): Unit = {
    for (_ <- 0 until cycles) {
      waitUntil(dut.io.clk50.toBoolean == false)
      waitUntil(dut.io.clk50.toBoolean == true)
      sleep(1) // let combinational logic settle just past the edge before we sample
    }
  }

  def idle(dut: W65C02GlueTestHarness): Unit = {
    dut.io.cpuA #= 0
    dut.io.cpuRwb #= true // read
    dut.io.cpuSync #= false
    dut.io.cpuMlb #= true
    dut.io.cpuVpb #= false
    dut.io.busDrive #= false
    dut.io.busValue #= 0
    dut.io.rxd #= true
    dut.io.rts #= true
  }

  // Writes one of the FPGA's own zero-page registers, holding address and data across a whole
  // access window so the DUT's end-of-HIGH-phase capture actually sees them.
  def writeReg(dut: W65C02GlueTestHarness, addr: Int, value: Int): Unit = {
    dut.io.cpuA #= addr
    dut.io.cpuRwb #= false
    dut.io.busDrive #= true
    dut.io.busValue #= value
    step(dut, 20)
    dut.io.busDrive #= false
    dut.io.cpuRwb #= true
  }

  // Samples cpuD one tick into a FRESH HIGH phase -- the DUT only drives the bus while PHI2 is
  // high, so sampling at an arbitrary moment can catch the undriven net instead of the data.
  def readByte(dut: W65C02GlueTestHarness, addr: Int): Int = {
    dut.io.cpuA #= addr
    dut.io.cpuRwb #= true
    dut.io.busDrive #= false
    step(dut, 4) // let the new address settle before the next phase boundary
    waitUntil(!dut.io.cpuPhi2.toBoolean)
    waitUntil(dut.io.cpuPhi2.toBoolean)
    step(dut)
    dut.io.busRead.toInt
  }

  // $00ED bit 0: route window 15 through its page-table entry instead of the BRAM boot ROM.
  private val CtrlWindowFPageTable = 0x01

  // A position-dependent pattern, so any byte read back reveals which ROM offset it came from.
  private val testRom: Seq[Int] = Seq.tabulate(4096)(i => (i * 31 + 7) & 0xFF)

  test("window 0 ($0000) reads select SRAM bank 0, never Flash") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 1) { dut =>
      startClock(dut)
      idle(dut)
      dut.io.cpuA #= 0x0000
      step(dut, 20)

      assert(dut.io.page.toInt == 0, "window 0 must select bank 0")
      // Over 20 cycles we're guaranteed to have sampled at least one full access window.
      var sawSramSelected = false
      for (_ <- 0 until 20) {
        if (!dut.io.sramCeN.toBoolean) sawSramSelected = true
        assert(dut.io.flashCeN.toBoolean, "flashCeN must never assert for window 0")
        step(dut)
      }
      assert(sawSramSelected, "sramCeN should assert at some point while addressing window 0")
    }
  }

  test("window 15 ($F000) reads the BRAM boot ROM by default, selecting no external chip at all") {
    SimConfig.compile(new W65C02GlueTestHarness(testRom)).doSim(seed = 2) { dut =>
      startClock(dut)
      idle(dut)

      // The whole point of the boot ROM: this works on a board where neither the Flash nor the
      // SRAM has ever been written, because the data comes out of the bitstream.
      for (offset <- Seq(0x000, 0x001, 0x123, 0xFFC, 0xFFD, 0xFFF)) {
        val got = readByte(dut, 0xF000 + offset)
        assert(got == testRom(offset),
          f"boot ROM offset $$$offset%03X should read $$${testRom(offset)}%02X, got $$$got%02X")
      }

      dut.io.cpuA #= 0xF000
      step(dut, 20)
      for (_ <- 0 until 20) {
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for a boot-ROM read")
        assert(dut.io.flashCeN.toBoolean, "flashCeN must never assert for a boot-ROM read")
        assert(dut.io.oeN.toBoolean, "oeN must stay deasserted -- no external chip may drive cpuD")
        step(dut)
      }
    }
  }

  test("$00ED bit 0 switches window 15 over to its page-table entry ({Flash, bank 0} by default)") {
    SimConfig.compile(new W65C02GlueTestHarness(testRom)).doSim(seed = 12) { dut =>
      startClock(dut)
      idle(dut)

      assert(readByte(dut, 0x00ED) == 0, "the control register must reset to 0 (boot ROM selected)")

      // Reserved bits are not storage: writing all ones must still read back just bit 0.
      writeReg(dut, 0x00ED, 0xFF)
      assert(readByte(dut, 0x00ED) == CtrlWindowFPageTable,
        "bits 1-7 are reserved and must read 0 regardless of what was written")

      dut.io.cpuA #= 0xF000
      step(dut, 20)
      assert(dut.io.page.toInt == 0, "window 15's page-table entry still defaults to Flash bank 0")
      var sawFlashSelected = false
      for (_ <- 0 until 20) {
        if (!dut.io.flashCeN.toBoolean) sawFlashSelected = true
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for a Flash-mapped window 15")
        step(dut)
      }
      assert(sawFlashSelected, "flashCeN should now assert -- window 15 is Flash-backed again")

      // And back again, so the switch is genuinely a two-way control rather than a latch.
      writeReg(dut, 0x00ED, 0x00)
      assert(readByte(dut, 0xF000) == testRom(0), "clearing bit 0 must return window 15 to the boot ROM")
    }
  }

  test("window 15 is read-only whatever is behind it -- writes never reach a chip") {
    SimConfig.compile(new W65C02GlueTestHarness(testRom)).doSim(seed = 13) { dut =>
      startClock(dut)
      idle(dut)

      // A wild store into the CPU's own execution window is the case this protects against, so
      // check it in BOTH configurations: BRAM behind window 15, and then Flash behind it.
      def assertWriteNeverStrobes(what: String): Unit = {
        dut.io.cpuA #= 0xF000
        dut.io.cpuRwb #= false
        dut.io.busDrive #= true
        dut.io.busValue #= 0x5A
        step(dut, 4)
        for (_ <- 0 until 40) {
          assert(dut.io.weN.toBoolean, s"weN must never assert for a write to window 15 ($what)")
          assert(dut.io.sramCeN.toBoolean, s"sramCeN must never assert for a write to window 15 ($what)")
          assert(dut.io.flashCeN.toBoolean, s"flashCeN must never assert for a write to window 15 ($what)")
          step(dut)
        }
        dut.io.busDrive #= false
        dut.io.cpuRwb #= true
      }

      assertWriteNeverStrobes("boot ROM")
      writeReg(dut, 0x00ED, CtrlWindowFPageTable)
      assertWriteNeverStrobes("page table / Flash")

      // A write through a DIFFERENT window aimed at the same place is still allowed -- the
      // protection is window-scoped, which is exactly what makes the write-alias trick work.
      dut.io.cpuA #= 0x5000 // window 5, {SRAM, bank 5} by default
      dut.io.cpuRwb #= false
      dut.io.busDrive #= true
      dut.io.busValue #= 0x5A
      step(dut, 4)
      var sawWeAsserted = false
      for (_ <- 0 until 40) {
        if (!dut.io.weN.toBoolean) sawWeAsserted = true
        step(dut)
      }
      assert(sawWeAsserted, "a write through an ordinary window must still assert weN")
    }
  }

  test("window 8 ($8000) reads select SRAM bank 8 by default -- only window 15 is Flash by default") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 7) { dut =>
      startClock(dut)
      idle(dut)
      dut.io.cpuA #= 0x8000
      step(dut, 20)

      assert(dut.io.page.toInt == 8, "window 8 must default to bank 8")
      var sawSramSelected = false
      for (_ <- 0 until 20) {
        if (!dut.io.sramCeN.toBoolean) sawSramSelected = true
        assert(dut.io.flashCeN.toBoolean, "flashCeN must never assert for window 8 by default")
        step(dut)
      }
      assert(sawSramSelected, "sramCeN should assert at some point while addressing window 8")
    }
  }

  test("$00F0 (Flash bank-override register) is disabled by default and reads back 0") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 3) { dut =>
      startClock(dut)
      idle(dut)
      dut.io.cpuA #= 0x00F0
      step(dut, 20)

      for (_ <- 0 until 20) {
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for the $00F0 hole itself")
        assert(dut.io.flashCeN.toBoolean, "flashCeN must never assert for the $00F0 hole itself")
        step(dut)
      }
      assert(dut.io.busRead.toInt == 0, "the override register should reset disabled (0), same as before it existed")
    }
  }

  test("$00F0's override substitutes the bank only for window 1, never other windows (even Flash ones) or SRAM") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 6) { dut =>
      startClock(dut)
      idle(dut)

      // Point window 1 at Flash (any bank -- about to be overridden), so the override has a
      // Flash-selected window 1 to actually apply to.
      dut.io.cpuA #= 0x00F1
      dut.io.cpuRwb #= false
      dut.io.busDrive #= true
      dut.io.busValue #= 0x80 // {Flash, bank 0}
      step(dut, 20)

      // Enable the override: {enable=1, bank=99}.
      dut.io.cpuA #= 0x00F0
      dut.io.busValue #= (0x80 | 99)
      step(dut, 20)
      dut.io.busDrive #= false
      dut.io.cpuRwb #= true

      // Window 1 (now Flash-selected) should read the overridden bank 99.
      dut.io.cpuA #= 0x1000
      step(dut, 20)
      assert(dut.io.page.toInt == 99, s"window 1 should read the overridden bank 99, got ${dut.io.page.toInt}")
      var sawFlashSelected = false
      for (_ <- 0 until 20) {
        if (!dut.io.flashCeN.toBoolean) sawFlashSelected = true
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for a Flash-selected window")
        step(dut)
      }
      assert(sawFlashSelected, "window 1 should still be Flash-selected -- the override only changes the bank")

      // Window 15's page-table entry is {Flash, bank 0} -- a DIFFERENT Flash-selected window
      // must be completely unaffected. This is the whole point of scoping the override to
      // window 1 only: a broader override would redirect the CPU's own instruction fetches the
      // instant it's enabled, through whichever Flash window it happened to be executing from
      // (found the hard way, via W65C02FlashCommandsSpec crashing into an unimplemented opcode).
      // Firmware runs from the BRAM boot ROM now rather than from Flash, so that particular
      // trap is no longer reachable by default -- but the scoping still has to hold for
      // firmware that has switched window 15 over to Flash and is executing from there.
      dut.io.cpuA #= 0xF000
      step(dut, 20)
      assert(dut.io.page.toInt == 0, s"window 15 must be unaffected by the override, got ${dut.io.page.toInt}")

      // Window 5 defaults to {SRAM, bank 5} -- the override must not apply here either.
      dut.io.cpuA #= 0x5000
      step(dut, 20)
      assert(dut.io.page.toInt == 5,
        s"window 5 (SRAM) must be unaffected by the Flash override, got ${dut.io.page.toInt}")
      for (_ <- 0 until 20) {
        assert(dut.io.flashCeN.toBoolean, "flashCeN must never assert for an SRAM-selected window, override or not")
        step(dut)
      }
    }
  }

  test("a write to $00F5 (window 5's page register) is visible from then on") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 4) { dut =>
      startClock(dut)
      idle(dut)

      // Default: window 5 -> {SRAM, bank 5}.
      dut.io.cpuA #= 0x5000
      step(dut, 20)
      assert(dut.io.page.toInt == 5, "window 5 should default to bank 5")

      // Write {Flash, bank 99} into window 5's register at $00F5.
      val newVal = 0x80 | 99
      dut.io.cpuA #= 0x00F5
      dut.io.cpuRwb #= false // write
      dut.io.busDrive #= true
      dut.io.busValue #= newVal
      step(dut, 20) // comfortably more than one full write access window

      // Back to idle/read, then confirm window 5 picked up the new mapping.
      dut.io.busDrive #= false
      dut.io.cpuRwb #= true
      dut.io.cpuA #= 0x5000
      step(dut, 20)

      assert(dut.io.page.toInt == 99, s"window 5 should now map to bank 99, got ${dut.io.page.toInt}")
      var sawFlashSelected = false
      for (_ <- 0 until 20) {
        if (!dut.io.flashCeN.toBoolean) sawFlashSelected = true
        step(dut)
      }
      assert(sawFlashSelected, "window 5 should now be Flash-backed, not SRAM")
    }
  }

  // Waits for cpuPhi2 to change level, then measures how many ticks the NEW level lasts.
  def measurePhase(dut: W65C02GlueTestHarness): (Boolean, Int) = {
    val before = dut.io.cpuPhi2.toBoolean
    while (dut.io.cpuPhi2.toBoolean == before) step(dut)
    val level = dut.io.cpuPhi2.toBoolean
    var ticks = 1
    var continuing = true
    while (continuing) {
      step(dut)
      if (dut.io.cpuPhi2.toBoolean != level) continuing = false else ticks += 1
    }
    (level, ticks)
  }

  def measureHighTicks(dut: W65C02GlueTestHarness, addr: Int): Int = {
    dut.io.cpuA #= addr
    step(dut, 4) // let the new address settle before we start measuring
    val (lvl1, len1) = measurePhase(dut)
    val (lvl2, len2) = measurePhase(dut)
    if (lvl1) len1 else len2
  }

  test("PHI2 HIGH stretches for Flash but not for the on-chip boot ROM") {
    SimConfig.compile(new W65C02GlueTestHarness(testRom)).doSim(seed = 5) { dut =>
      startClock(dut)
      idle(dut)

      val sramHighTicks = measureHighTicks(dut, 0x1000) // window 1, default SRAM

      // Window 15's page-table entry says Flash, but the boot ROM is on-chip and answers in the
      // same tick budget as SRAM -- stretching it would cost 40ns on every instruction fetch the
      // monitor makes, for a memory that has no external access time at all.
      val bootRomHighTicks = measureHighTicks(dut, 0xF000)
      assert(bootRomHighTicks == sramHighTicks,
        s"a boot-ROM access ($bootRomHighTicks ticks) must not be stretched -- it should match " +
          s"the fast SRAM tier ($sramHighTicks ticks)")

      // Route window 15 at Flash for real, and the stretch must come back.
      writeReg(dut, 0x00ED, CtrlWindowFPageTable)
      val flashHighTicks = measureHighTicks(dut, 0xF000)
      assert(flashHighTicks > sramHighTicks,
        s"Flash access (window 15, $flashHighTicks ticks) should hold PHI2 high longer than " +
          s"an SRAM access (window 1, $sramHighTicks ticks)")
    }
  }
}
