package glue

import org.scalatest.funsuite.AnyFunSuite
import spinal.core._
import spinal.core.sim._

class Phi2GenSpec extends AnyFunSuite {

  // Waits for the end of the CURRENT phase, then measures the length (in ticks) and level of
  // the phase that follows. Assumes the clock is already running.
  def measureNextPhase(dut: Phi2Gen): (Boolean, Int) = {
    while (!dut.io.phaseEnd.toBoolean) dut.clockDomain.waitSampling()
    dut.clockDomain.waitSampling() // step onto the first tick of the next phase
    val level = dut.io.phi2.toBoolean
    var ticks = 1
    while (!dut.io.phaseEnd.toBoolean) {
      dut.clockDomain.waitSampling()
      ticks += 1
    }
    (level, ticks)
  }

  test("fast path (isFlash=false): LOW/HIGH phases match lowTicks/highTicksFast") {
    SimConfig.compile(new Phi2Gen(lowTicks = 4, highTicksFast = 4, highTicksSlow = 6))
      .doSim(seed = 1) { dut =>
        dut.clockDomain.forkStimulus(10)
        dut.io.isFlash #= false
        dut.clockDomain.waitSampling(2)

        val (lvl1, len1) = measureNextPhase(dut)
        val (lvl2, len2) = measureNextPhase(dut)
        assert(lvl1 != lvl2, "phases must alternate")
        val (lowLen, highLen) = if (!lvl1) (len1, len2) else (len2, len1)
        assert(lowLen == 4, s"LOW phase should be 4 ticks, got $lowLen")
        assert(highLen == 4, s"HIGH phase should be 4 (fast) ticks, got $highLen")
      }
  }

  test("slow path (isFlash=true): HIGH phase stretches to highTicksSlow, LOW is unchanged") {
    SimConfig.compile(new Phi2Gen(lowTicks = 4, highTicksFast = 4, highTicksSlow = 6))
      .doSim(seed = 2) { dut =>
        dut.clockDomain.forkStimulus(10)
        dut.io.isFlash #= true
        dut.clockDomain.waitSampling(2)

        val (lvl1, len1) = measureNextPhase(dut)
        val (lvl2, len2) = measureNextPhase(dut)
        assert(lvl1 != lvl2, "phases must alternate")
        val (lowLen, highLen) = if (!lvl1) (len1, len2) else (len2, len1)
        assert(lowLen == 4, s"LOW phase should still be 4 ticks, got $lowLen")
        assert(highLen == 6, s"HIGH phase should stretch to 6 (slow) ticks, got $highLen")
      }
  }

  test("isFlash is latched at the LOW->HIGH transition, not sampled continuously") {
    SimConfig.compile(new Phi2Gen(lowTicks = 4, highTicksFast = 4, highTicksSlow = 6))
      .doSim(seed = 3) { dut =>
        dut.clockDomain.forkStimulus(10)
        dut.io.isFlash #= false
        dut.clockDomain.waitSampling(2)

        // Land on the first tick of a HIGH phase that was decoded fast (isFlash was false).
        while (!(dut.io.phaseEnd.toBoolean && !dut.io.phi2.toBoolean)) dut.clockDomain.waitSampling()
        dut.clockDomain.waitSampling()
        assert(dut.io.phi2.toBoolean, "expected to have just entered a HIGH phase")

        // Flipping isFlash mid-HIGH must not retroactively stretch the phase already in flight.
        dut.io.isFlash #= true
        var ticks = 1
        while (!dut.io.phaseEnd.toBoolean) {
          dut.clockDomain.waitSampling()
          ticks += 1
        }
        assert(ticks == 4, s"in-flight HIGH phase must not stretch once already decoded fast, got $ticks")

        // The *next* HIGH phase, decoded with isFlash still true, must be the slow length.
        val (lowLvl, lowLen) = measureNextPhase(dut)
        assert(!lowLvl, "expected a LOW phase here")
        assert(lowLen == 4, s"LOW phase should be 4 ticks, got $lowLen")
        val (highLvl, highLen) = measureNextPhase(dut)
        assert(highLvl, "expected a HIGH phase here")
        assert(highLen == 6, s"next HIGH phase should pick up isFlash=true and stretch, got $highLen")
      }
  }
}
