package glue.boards

import glue.sim.SimMemory
import org.scalatest.funsuite.AnyFunSuite
import spinal.core.sim._

// Verifies BootstrapTop's own erase+program bus sequencing against SimMemory -- there's no
// Cpu6502 here at all, since BootstrapTop itself is the bus master (see its header comment).
// The DUT autonomously drives page/cpuA/cpuD/flashCeN/weN/oeN; this spec just watches the bus
// and responds the way a real SRAM/Flash chip would, the same role SimSystem already plays for
// CPU-driven cycles, just with the master/slave roles reversed.
//
// Uses a small synthetic ROM (not real 6502 code -- this test is about the bus sequencing, not
// the firmware) and short pageEraseNs/byteProgramNs overrides: the real ~25ms/~10us defaults
// would make even this small a run impractically slow to simulate (the same tradeoff already
// made for W65C02FlashCommandsSpec's "E" command). SimMemorySpec already verifies the state
// machine and the real defaults' timing arithmetic directly and fast, so nothing is lost by not
// re-proving the timing constants here.
//
// Deliberately does NOT drive the full real 4096-byte monitor.s image through this DUT-level
// test either (also impractically slow, and unnecessary): once this proves the FSM correctly
// erases+programs an arbitrary image at small scale, W65C02MonitorSpec/W65C02FlashCommandsSpec
// already prove "given this exact compiled image in Flash bank 0, the system boots and runs the
// monitor correctly" (they preload mem.flash with the real compiled bytes and boot from the
// reset vector) -- the two together cover the whole provisioning chain without one slow
// combined test.
//
// Cycle-boundary detection: consecutive bus cycles within a single JEDEC sequence don't
// necessarily toggle flashCeN/oeN/page/cpuA between them (CE# staying low across back-to-back
// command bytes is real, valid chip behavior -- see BootstrapTop's `cycleStart` comment), so this
// watches `core.cycleStart` (tagged simPublic) instead of trying to infer boundaries from the bus
// signals themselves.
//
// The limit of that approach, and why the second test below exists: synthesizing one
// SimMemory.write per detected cycle models the DUT's *intent*, so it cannot distinguish six
// separate writes from a single WE# assertion held low across all six. Real hardware can, and
// did -- a blank SST39SF040 stayed blank because WE# never pulsed. The waveform test checks the
// physical strobe against the datasheet's TWP/TWPH directly.
class BootstrapTopSpec extends AnyFunSuite {

  // A deliberately varied test pattern: some bytes already $FF (must be skipped, not
  // "reprogrammed"), a mix of bit-7-set and bit-7-clear values (to exercise the DQ7-compare-to-
  // target logic, not just an erase-style "wait for 1" check).
  private val testRom = Seq(0x11, 0xFF, 0x80, 0x00, 0x42, 0xFF, 0x7F, 0xAB,
                             0xFF, 0xFF, 0x01, 0x02, 0x03, 0xFF, 0x99, 0x55)
  private val targetBank = 30 // arbitrary, non-default -- proves targetBank is genuinely wired up

  test("BootstrapTop erases the target page and programs exactly the ROM's bytes, leaving the rest $FF") {
    SimConfig.compile(new BootstrapTestHarness(testRom, targetBank)).doSim(seed = 1) { dut =>
      val mem = new SimMemory(pageEraseNs = 200.0, byteProgramNs = 100.0) // short, test-only

      // Pre-existing content the erase must actually clear (proves erase really ran, not just
      // that program happened to produce the right bytes some other way).
      mem.flash(mem.physAddr(page = targetBank, cpuA = 0)) = 0x00
      mem.flash(mem.physAddr(page = targetBank, cpuA = testRom.length)) = 0x00
      // Sentinel in an adjacent bank that must survive untouched.
      val adjacentBank = targetBank + 1
      mem.flash(mem.physAddr(page = adjacentBank, cpuA = 0)) = 0x77

      dut.io.clk50 #= false
      fork {
        while (true) {
          sleep(10) // 20ns period == 50MHz, matching real clk50
          dut.io.clk50 #= !dut.io.clk50.toBoolean
        }
      }
      dut.io.busDrive #= false

      // Watches the bus autonomously, one cycle at a time: on detecting a new cycle (cycleStart),
      // immediately captures page/addr/direction/write-data (all combinationally valid together,
      // the instant the state transitions) and, for a read, drives SimMemory's value right away
      // so it's stable well before the DUT's own internal last-tick sample. The true elapsed
      // hold time (for the AC-timing check) and the write itself are only knowable once the
      // NEXT cycle starts, so they're processed one iteration late, carried across loop
      // iterations. (The very last bus cycle before "done" -- always a read here -- never gets
      // this trailing check, since there's no cycle after it; harmless, since a read has nothing
      // to write and SimMemorySpec already covers the timing arithmetic directly.)
      fork {
        var prevStartNs = -1.0
        var prevPhysAddr = 0
        var prevIsWrite = false
        var prevWriteData = 0

        while (true) {
          waitUntil(dut.dut.core.cycleStart.toBoolean)
          val nowNs = simTime()

          if (prevStartNs >= 0) {
            val elapsedNs = nowNs - prevStartNs
            assert(elapsedNs >= SimMemory.Flash.minAccessNs,
              s"BootstrapTop's Flash cycle only held for ${elapsedNs}ns, needs >= ${SimMemory.Flash.minAccessNs}ns")
            if (prevIsWrite) mem.write(SimMemory.Flash, prevPhysAddr, prevWriteData, elapsedNs, prevStartNs)
          }

          val page = dut.io.page.toInt
          val addr = dut.io.cpuA.toInt & 0xFFF
          val physAddr = mem.physAddr(page, addr)
          // Not `!dut.io.weN`: WE# only pulses for ticks 1-4 of a write cycle (see
          // BootstrapTop's weStrobe comment), so at tick 0 -- which is exactly when cycleStart
          // fires -- it is still high. Peek the DUT's own write intent instead.
          val isWrite = dut.dut.core.isWrite.toBoolean
          if (!isWrite) {
            val value = mem.read(SimMemory.Flash, physAddr, elapsedNs = 1000.0, nowNs = nowNs)
            dut.io.busValue #= value
            dut.io.busDrive #= true
          } else {
            dut.io.busDrive #= false
          }
          // Read the DUT's own internal write-data signal directly rather than reading it back
          // through the shared cpuD net -- see BootstrapTop's dataOut comment for why.
          val writeData = if (isWrite) dut.dut.core.dataOut.toInt else 0

          prevStartNs = nowNs
          prevPhysAddr = physAddr
          prevIsWrite = isWrite
          prevWriteData = writeData

          waitUntil(!dut.dut.core.cycleStart.toBoolean) // past this instant, so the next
                                                          // iteration's waitUntil doesn't
                                                          // re-trigger on the same moment
        }
      }

      val deadlineNs = 200000.0 // generously more than this small ROM should ever need
      while (!dut.io.done.toBoolean && !dut.io.error.toBoolean) {
        assert(simTime() < deadlineNs, "timed out waiting for BootstrapTop to finish")
        sleep(20)
      }

      assert(!dut.io.error.toBoolean, "BootstrapTop reported a verify error")
      assert(dut.io.done.toBoolean, "BootstrapTop should report done")

      for (i <- testRom.indices) {
        assert(mem.flash(mem.physAddr(targetBank, i)) == testRom(i),
          s"byte $i should match the ROM (0x${testRom(i).toHexString}), " +
            s"got 0x${mem.flash(mem.physAddr(targetBank, i)).toHexString}")
      }
      for (i <- testRom.length until 4096) {
        assert(mem.flash(mem.physAddr(targetBank, i)) == 0xFF,
          s"byte $i past the ROM's content should be left as erased ($$FF)")
      }
      assert(mem.flash(mem.physAddr(adjacentBank, 0)) == 0x77,
        "an adjacent page's sentinel must be untouched")
    }
  }

  test("WE# pulses once per write cycle, meeting the SST39SF040's TWP and TWPH") {
    SimConfig.compile(new BootstrapTestHarness(testRom, targetBank)).doSim(seed = 1) { dut =>
      dut.io.clk50 #= false
      dut.io.busDrive #= false
      fork {
        while (true) {
          sleep(10) // 20ns period == 50MHz
          dut.io.clk50 #= !dut.io.clk50.toBoolean
        }
      }

      // The erase sequence's six writes all happen before the first read, and with nothing
      // driving cpuD the FSM then parks in erasePoll (DQ7 never reads back as 1) -- so a short
      // window captures exactly the back-to-back write burst this test is about, with no need to
      // model the Flash at all.
      val lowPulses = scala.collection.mutable.ArrayBuffer[Double]()
      val highGaps = scala.collection.mutable.ArrayBuffer[Double]()
      var prevHigh = true
      var lastEdgeNs = 0.0
      while (simTime() < 2000) {
        val high = dut.io.weN.toBoolean
        if (high != prevHigh) {
          val width = simTime().toDouble - lastEdgeNs
          if (high) lowPulses += width else highGaps += width
          lastEdgeNs = simTime().toDouble
          prevHigh = high
        }
        sleep(1)
      }

      assert(lowPulses.length >= 6,
        "each of the erase sequence's six writes needs its own WE# pulse; saw " +
          s"${lowPulses.length} -- a WE# held low across them is one write to the chip")
      lowPulses.foreach { w =>
        assert(w >= 40.0, s"a WE# low pulse of ${w}ns violates TWP (40ns min)")
      }
      // The first gap is from time 0 to the very first falling edge, which is the FSM's own
      // start-up (tick 0 of the first write) rather than a gap between two writes.
      highGaps.drop(1).foreach { w =>
        assert(w >= 30.0, s"a WE# high gap of ${w}ns between writes violates TWPH (30ns min)")
      }
    }
  }
}
