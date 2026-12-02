package glue.boards

import org.scalatest.funsuite.AnyFunSuite
import spinal.core._
import spinal.core.sim._

// W65C02GlueTestHarness lives in its own file (W65C02GlueTestHarness.scala) -- it's shared
// with W65C02RunCodeSpec.
class W65C02GlueTopSpec extends AnyFunSuite {

  // W65C02GlueTop takes its clock on a plain named port (clkRef), not SpinalSim's synthetic
  // default "clk" -- so dut.clockDomain (which drives that synthetic default) never ticks our
  // logic at all. Drive clkRef by hand instead, and step by counting its edges.
  def startClock(dut: W65C02GlueTestHarness, period: Long = 10): Unit = {
    dut.io.clkRef #= false
    fork {
      while (true) {
        sleep(period / 2)
        dut.io.clkRef #= !dut.io.clkRef.toBoolean
      }
    }
  }

  def step(dut: W65C02GlueTestHarness, cycles: Int = 1): Unit = {
    for (_ <- 0 until cycles) {
      waitUntil(dut.io.clkRef.toBoolean == false)
      waitUntil(dut.io.clkRef.toBoolean == true)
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

  test("window 15 ($F000) reads select Flash bank 0 by default -- the sole boot page") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 2) { dut =>
      startClock(dut)
      idle(dut)
      dut.io.cpuA #= 0xF000
      step(dut, 20)

      assert(dut.io.page.toInt == 0, "window 15 must default to Flash bank 0")
      var sawFlashSelected = false
      for (_ <- 0 until 20) {
        if (!dut.io.flashCeN.toBoolean) sawFlashSelected = true
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for window 15")
        step(dut)
      }
      assert(sawFlashSelected, "flashCeN should assert at some point while addressing window 15")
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

  test("$0F02 (Flash bank-override register) is disabled by default and reads back 0") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 3) { dut =>
      startClock(dut)
      idle(dut)
      dut.io.cpuA #= 0x0F02
      step(dut, 20)

      for (_ <- 0 until 20) {
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for the $0F02 hole itself")
        assert(dut.io.flashCeN.toBoolean, "flashCeN must never assert for the $0F02 hole itself")
        step(dut)
      }
      assert(dut.io.busRead.toInt == 0, "the override register should reset disabled (0), same as before it existed")
    }
  }

  test("$0F02's override substitutes the bank only for window 1, never other windows (even Flash ones) or SRAM") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 6) { dut =>
      startClock(dut)
      idle(dut)

      // Point window 1 at Flash (any bank -- about to be overridden), so the override has a
      // Flash-selected window 1 to actually apply to.
      dut.io.cpuA #= 0x0F11
      dut.io.cpuRwb #= false
      dut.io.busDrive #= true
      dut.io.busValue #= 0x80 // {Flash, bank 0}
      step(dut, 20)

      // Enable the override: {enable=1, bank=99}.
      dut.io.cpuA #= 0x0F02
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

      // Window 15 defaults to {Flash, bank 0} -- a DIFFERENT Flash-selected window must be
      // completely unaffected. This is the whole point of scoping the override to window 1 only:
      // firmware itself executes from Flash through window 15 (its boot page), and a broader
      // override would redirect the CPU's own instruction fetches the instant it's enabled
      // (found the hard way, via W65C02FlashCommandsSpec crashing into an unimplemented opcode).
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

  test("a write to $0F15 (window 5's page register) is visible from then on") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 4) { dut =>
      startClock(dut)
      idle(dut)

      // Default: window 5 -> {SRAM, bank 5}.
      dut.io.cpuA #= 0x5000
      step(dut, 20)
      assert(dut.io.page.toInt == 5, "window 5 should default to bank 5")

      // Write {Flash, bank 99} into window 5's register at $0F15.
      val newVal = 0x80 | 99
      dut.io.cpuA #= 0x0F15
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

  test("PHI2 HIGH phase stretches for a Flash-mapped access vs. an SRAM-mapped one") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 5) { dut =>
      startClock(dut)
      idle(dut)

      val sramHighTicks  = measureHighTicks(dut, 0x1000) // window 1, default SRAM
      val flashHighTicks = measureHighTicks(dut, 0xF000) // window 15, default (and only) Flash
      assert(flashHighTicks > sramHighTicks,
        s"Flash access (window 15, $flashHighTicks ticks) should hold PHI2 high longer than " +
          s"an SRAM access (window 1, $sramHighTicks ticks)")
    }
  }
}
