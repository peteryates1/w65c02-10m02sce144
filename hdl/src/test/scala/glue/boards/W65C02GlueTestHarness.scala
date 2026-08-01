package glue.boards

import spinal.core._

// W65C02GlueTop's cpuD is a real tri-state Analog pin (correct for synthesis), which
// SpinalSim's poke/peek API can't drive directly. This harness plays the part of "whichever
// device is driving the bus this cycle" (the CPU on a write, SRAM/Flash/FPGA on a read) from
// plain ports instead, so the test bench never has to touch the Analog signal itself.
//
// Shared by W65C02GlueTopSpec (direct bus-decode checks) and W65C02RunCodeSpec (a full
// Cpu6502 model running real instructions against it).
// `bootRom` is forwarded straight to W65C02GlueTop -- specs that boot real firmware pass the
// compiled image here (it lives in the DUT's BRAM now, not in SimMemory's flash array), and
// everything else takes the all-$FF default.
class W65C02GlueTestHarness(bootRom: Seq[Int] = Seq.fill(4096)(0xFF)) extends Component {
  val io = new Bundle {
    val clk50   = in  Bool()
    val cpuA    = in  Bits (16 bits)
    val cpuRwb  = in  Bool()
    val cpuSync = in  Bool()
    val cpuMlb  = in  Bool()
    val cpuVpb  = in  Bool()

    // Bench-side bus driver, standing in for the CPU during a simulated write.
    val busDrive = in  Bool()
    val busValue = in  Bits (8 bits)
    val busRead  = out Bits (8 bits)

    val cpuBe   = out Bool()
    val cpuPhi2 = out Bool()
    val cpuResB = out Bool()
    val cpuRdy  = out Bool()
    val cpuIrqB = out Bool()
    val cpuNmiB = out Bool()
    val cpuSob  = out Bool()

    val sramCeN  = out Bool()
    val flashCeN = out Bool()
    val weN      = out Bool()
    val oeN      = out Bool()
    val page     = out Bits (7 bits)

    val rxd = in  Bool()
    val txd = out Bool()
    val rts = in  Bool()
    val cts = out Bool()
  }

  val dut = new W65C02GlueTop(bootRom)
  dut.io.clk50   := io.clk50
  dut.io.cpuA    := io.cpuA
  dut.io.cpuRwb  := io.cpuRwb
  dut.io.cpuSync := io.cpuSync
  dut.io.cpuMlb  := io.cpuMlb
  dut.io.cpuVpb  := io.cpuVpb
  dut.io.rxd     := io.rxd
  dut.io.rts     := io.rts

  // A plain read of a sub-component's Analog port from the parent hits a SpinalHDL Verilog
  // codegen bug (the read ends up referencing the child's internal port name, which isn't in
  // scope at the parent). Routing through our own local Analog net and tying the two together
  // works around it.
  val cpuDBus = Analog(Bits(8 bits))
  cpuDBus := dut.io.cpuD
  dut.io.cpuD := cpuDBus
  io.busRead := cpuDBus
  when(io.busDrive) { cpuDBus := io.busValue }

  io.cpuBe   := dut.io.cpuBe
  io.cpuPhi2 := dut.io.cpuPhi2
  io.cpuResB := dut.io.cpuResB
  io.cpuRdy  := dut.io.cpuRdy
  io.cpuIrqB := dut.io.cpuIrqB
  io.cpuNmiB := dut.io.cpuNmiB
  io.cpuSob  := dut.io.cpuSob

  io.sramCeN  := dut.io.sramCeN
  io.flashCeN := dut.io.flashCeN
  io.weN      := dut.io.weN
  io.oeN      := dut.io.oeN
  io.page     := dut.io.page

  io.txd := dut.io.txd
  io.cts := dut.io.cts
}
