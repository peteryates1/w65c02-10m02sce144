package glue.boards

import spinal.core._

// BootstrapTop's cpuD is a real tri-state Analog pin (correct for synthesis), which SpinalSim's
// poke/peek API can't drive directly -- same workaround as W65C02GlueTestHarness: play "whichever
// device is driving the bus this cycle" (BootstrapTop itself on a write, the simulated Flash
// chip on a read) from plain ports instead, so the test bench never has to touch the Analog
// signal itself.
class BootstrapTestHarness(rom: Seq[Int], targetBank: Int = 0) extends Component {
  val io = new Bundle {
    val clk50 = in Bool()

    // Bench-side bus driver, standing in for Flash's own output during a simulated read.
    val busDrive = in  Bool()
    val busValue = in  Bits (8 bits)
    val busRead  = out Bits (8 bits)

    val cpuA    = out Bits (16 bits)
    val cpuBe   = out Bool()
    val cpuResB = out Bool()
    val sramCeN  = out Bool()
    val flashCeN = out Bool()
    val weN      = out Bool()
    val oeN      = out Bool()
    val page     = out Bits (7 bits)
    val done     = out Bool()
    val error    = out Bool()
  }

  val dut = new BootstrapTop(rom, targetBank)
  dut.io.clk50 := io.clk50

  // See W65C02GlueTestHarness's header comment for why this indirection is needed.
  val cpuDBus = Analog(Bits(8 bits))
  cpuDBus := dut.io.cpuD
  dut.io.cpuD := cpuDBus
  io.busRead := cpuDBus
  when(io.busDrive) { cpuDBus := io.busValue }

  io.cpuA     := dut.io.cpuA
  io.cpuBe    := dut.io.cpuBe
  io.cpuResB  := dut.io.cpuResB
  io.sramCeN  := dut.io.sramCeN
  io.flashCeN := dut.io.flashCeN
  io.weN      := dut.io.weN
  io.oeN      := dut.io.oeN
  io.page     := dut.io.page
  io.done     := dut.io.done
  io.error    := dut.io.error
}
