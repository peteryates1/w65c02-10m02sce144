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

  test("window 8 ($8000) reads select Flash bank 8 by default (reset identity map)") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 2) { dut =>
      startClock(dut)
      idle(dut)
      dut.io.cpuA #= 0x8000
      step(dut, 20)

      assert(dut.io.page.toInt == 8, "window 8 must default to bank 8")
      var sawFlashSelected = false
      for (_ <- 0 until 20) {
        if (!dut.io.flashCeN.toBoolean) sawFlashSelected = true
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for window 8")
        step(dut)
      }
      assert(sawFlashSelected, "flashCeN should assert at some point while addressing window 8")
    }
  }

  test("$00F0 (open hole) never selects SRAM or Flash, and reads back 0") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 3) { dut =>
      startClock(dut)
      idle(dut)
      dut.io.cpuA #= 0x00F0
      step(dut, 20)

      for (_ <- 0 until 20) {
        assert(dut.io.sramCeN.toBoolean, "sramCeN must never assert for the $00F0 hole")
        assert(dut.io.flashCeN.toBoolean, "flashCeN must never assert for the $00F0 hole")
        step(dut)
      }
      assert(dut.io.busRead.toInt == 0, "$00F0 is reserved/unbacked and should read 0")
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

  test("PHI2 HIGH phase stretches for a Flash-mapped access vs. an SRAM-mapped one") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 5) { dut =>
      startClock(dut)
      idle(dut)

      val sramHighTicks  = measureHighTicks(dut, 0x1000) // window 1, default SRAM
      val flashHighTicks = measureHighTicks(dut, 0x8000) // window 8, default Flash
      assert(flashHighTicks > sramHighTicks,
        s"Flash access (window 8, $flashHighTicks ticks) should hold PHI2 high longer than " +
          s"an SRAM access (window 1, $sramHighTicks ticks)")
    }
  }
}
