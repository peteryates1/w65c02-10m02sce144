package glue

import org.scalatest.funsuite.AnyFunSuite
import spinal.core._
import spinal.core.sim._

class PageTableSpec extends AnyFunSuite {

  test("reset defaults are an identity map: windows 1-7 -> SRAM, 8-15 -> Flash") {
    SimConfig.compile(new PageTable).doSim(seed = 1) { dut =>
      dut.clockDomain.forkStimulus(10)
      dut.io.wrEn #= false
      dut.io.wrIndex #= 1
      dut.io.wrData #= 0
      dut.clockDomain.waitSampling()

      for (n <- 1 to 7) {
        dut.io.pageSel #= n
        dut.io.rdIndex #= n
        dut.clockDomain.waitSampling()
        assert(dut.io.entry.toInt == n, s"window $n entry should default to {SRAM, bank $n}")
        assert(dut.io.rdData.toInt == n, s"window $n rdData should default to {SRAM, bank $n}")
      }
      for (n <- 8 to 15) {
        dut.io.pageSel #= n
        dut.io.rdIndex #= n
        dut.clockDomain.waitSampling()
        val expected = 0x80 | n
        assert(dut.io.entry.toInt == expected, s"window $n entry should default to {Flash, bank $n}")
        assert(dut.io.rdData.toInt == expected, s"window $n rdData should default to {Flash, bank $n}")
      }
    }
  }

  test("window 0 always reads {SRAM, bank 0} -- it is hardwired, not a register") {
    SimConfig.compile(new PageTable).doSim(seed = 2) { dut =>
      dut.clockDomain.forkStimulus(10)
      dut.io.wrEn #= false
      dut.io.wrIndex #= 1
      dut.io.wrData #= 0
      dut.io.pageSel #= 0
      dut.io.rdIndex #= 0
      dut.clockDomain.waitSampling(3)
      assert(dut.io.entry.toInt == 0, "window 0 must be hardwired to {SRAM, bank 0}")
    }
  }

  test("a write to window N takes effect on both entry(N) and rdData(N), and only N") {
    SimConfig.compile(new PageTable).doSim(seed = 3) { dut =>
      dut.clockDomain.forkStimulus(10)
      dut.io.wrEn #= false
      dut.clockDomain.waitSampling()

      val newVal = 0x80 | 42 // {Flash, bank 42}
      dut.io.wrIndex #= 3
      dut.io.wrData #= newVal
      dut.io.wrEn #= true
      dut.clockDomain.waitSampling()
      dut.io.wrEn #= false

      dut.io.pageSel #= 3
      dut.io.rdIndex #= 3
      dut.clockDomain.waitSampling()
      assert(dut.io.entry.toInt == newVal, "write to window 3 should show up in entry(3)")
      assert(dut.io.rdData.toInt == newVal, "write to window 3 should show up in rdData(3)")

      dut.io.pageSel #= 4
      dut.io.rdIndex #= 4
      dut.clockDomain.waitSampling()
      assert(dut.io.entry.toInt == 4, "unrelated window 4 must be untouched by the write to window 3")
    }
  }

  test("wrEn low leaves the register file untouched even if wrIndex/wrData change") {
    SimConfig.compile(new PageTable).doSim(seed = 4) { dut =>
      dut.clockDomain.forkStimulus(10)
      dut.io.wrEn #= false
      dut.io.wrIndex #= 9
      dut.io.wrData #= 0xFF
      dut.clockDomain.waitSampling(3)

      dut.io.pageSel #= 9
      dut.io.rdIndex #= 9
      dut.clockDomain.waitSampling()
      assert(dut.io.entry.toInt == (0x80 | 9), "window 9 must keep its reset default when wrEn is low")
    }
  }
}
