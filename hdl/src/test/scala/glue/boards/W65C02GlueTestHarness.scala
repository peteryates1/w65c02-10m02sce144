package glue.boards

import spinal.core._

// W65C02GlueTop's cpuD is a real tri-state Analog pin (correct for synthesis), which
// SpinalSim's poke/peek API can't drive directly. This harness plays the part of "whichever
// device is driving the bus this cycle" (the CPU on a write, SRAM/Flash/FPGA on a read) from
// plain ports instead, so the test bench never has to touch the Analog signal itself.
//
// Shared by W65C02GlueTopSpec (direct bus-decode checks) and W65C02RunCodeSpec (a full
// Cpu6502 model running real instructions against it).
class W65C02GlueTestHarness(cfg: BoardConfig = W65C02GlueTestHarness.defaultCfg)
    extends Component {
  val io = new Bundle {
    val clkRef  = in  Bool()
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

  val dut = new W65C02GlueTop(cfg)
  dut.io.clkRef  := io.clkRef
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

object W65C02GlueTestHarness {
  // 62.5MHz, not the board's 60MHz, because SimSystem drives the clock with a 16ns period:
  // sleep() takes whole nanoseconds, so 16.667ns isn't expressible, and 16ns is the integer
  // period on the pessimistic side (see SimSystem.startClock for why that direction matters).
  // This has to agree with that period or UartCtrl's baud divider -- which SpinalHDL derives
  // from the declared ClockDomain frequency -- would be computed for a clock the simulation
  // isn't actually running, putting the DUT's bit rate ~4% off what UartBridge expects. At
  // 62.5MHz the divider lands on 114890 baud, 0.27% from 115200; the hardware's 60MHz build
  // lands on 115385, 0.16% the other way.
  val simRefFreq = 62.5 MHz

  // The Phi2Gen tick counts of the real board, with no boot ROM -- which is exactly how the
  // hardware behaves once bootloader.s has cleared the overlay, and so the right default for
  // every spec that is about the glue logic rather than about booting. With the overlay out of
  // the picture, a spec's firmware keeps its reset vector and its $FC00-$FFFF reads in
  // Flash/SRAM where they have always been.
  def defaultCfg: BoardConfig =
    BoardConfig(simRefFreq, lowTicks = 4, highTicksFast = 4, highTicksSlow = 6)

  // Same board, with the boot overlay present and a UFM behind it backed by `words` -- see
  // W65C02BootSpec. `latencyTicks` models the real serial-read latency rather than wishing it
  // away: the whole question the boot test answers is whether the firmware copes with it.
  def bootCfg(words: Seq[Int], latencyTicks: Int = 192): BoardConfig =
    defaultCfg.copy(bootRomPort =
      Some(() => new glue.UfmBootRom(new glue.SimUfmWordPort(words, latencyTicks))))

  // The same overlay with the other backend: an M9K-style ROM that answers in a cycle, as on the
  // CoreEP4CE6 test bed. Same boot firmware, same handshake, a latency three orders of magnitude
  // apart -- which is the point of testing it, since the fast path is the one where an off-by-one
  // in the handshake would hand the CPU a stale byte instead of simply being slow.
  def bootCfgBram(bytes: Seq[Int]): BoardConfig =
    defaultCfg.copy(bootRomPort = Some(() => new glue.BramBootRom(bytes)))
}
