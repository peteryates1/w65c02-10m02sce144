package glue

import spinal.core._

// Generates CPU_PHI2 by counting ticks of this component's own clock (driven straight from
// the board's 50MHz reference -- see W65C02GlueTop). Two-phase cycle:
//   LOW  (lowTicks ticks)     -- PHI2 held low; gives the CPU time to present the new address
//                                after the previous falling edge (tADS margin) before the
//                                page table / IO-hole decode is sampled.
//   HIGH (highTicksFast/Slow) -- PHI2 held high; this is the bus access window. Its length is
//                                latched at the LOW->HIGH transition from `isFlash`, so a
//                                decode based on the now-settled address picks a short window
//                                for SRAM/IO-hole accesses and a longer one for Flash.
// `phaseEnd` pulses on the last tick of whichever phase is currently active -- the caller uses
// it (ANDed with `phi2`) as the one safe moment near the end of a HIGH phase to latch write
// data off the bus, since the CPU is still guaranteed to be driving it.
//
// Tick counts are in units of the input clock period (20ns/tick at 50MHz), chosen against real
// datasheet numbers at 3.3V/8MHz:
//   - W65C02S6TQG-14 (Table 6-3, 3.3V column): tCYC >= 125ns, tPWH >= 62ns, tPWL >= 63ns,
//     tADS <= 40ns, tDSR >= 15ns.
//   - CY7C1049GN30-10 SRAM: tAA/tACE <= 10ns -- trivial next to the CPU's own tPWH minimum.
//   - SST39VF040-70 Flash: tAA/tCE <= 70ns.
// lowTicks=4 (80ns) clears tPWL (63ns) and tADS (40ns) with margin. highTicksFast=4 (80ns)
// clears tPWH (62ns); the fast path is always SRAM/IO, whose access time is trivial inside
// that window. highTicksSlow=6 (120ns) covers Flash's 70ns access time plus the CPU's 15ns
// data setup (85ns needed) with ~35ns left over for FPGA decode/routing and board trace delay
// that haven't been characterized yet. Net effect: an 8-tick (160ns, 6.25MHz) SRAM/IO cycle and
// a 10-tick (200ns, 5MHz) Flash cycle -- both comfortably inside the 125ns/8MHz CPU minimum.
class Phi2Gen(lowTicks: Int = 4, highTicksFast: Int = 4, highTicksSlow: Int = 6) extends Component {
  val io = new Bundle {
    val isFlash  = in  Bool() // decoded target of the NOW-settled address
    val phi2     = out Bool() // CPU_PHI2
    val phaseEnd = out Bool() // last tick of the current phase
  }

  val counterWidth = log2Up(List(lowTicks, highTicksFast, highTicksSlow).max + 1)
  val high      = Reg(Bool()) init False
  val slowCycle = Reg(Bool()) init False
  val counter   = Reg(UInt(counterWidth bits)) init 0

  val ticksThisPhase =
    high ? (slowCycle ? U(highTicksSlow, counterWidth bits) | U(highTicksFast, counterWidth bits)) |
      U(lowTicks, counterWidth bits)
  val lastTick = counter === (ticksThisPhase - 1)

  when(lastTick) {
    counter := 0
    when(!high) { slowCycle := io.isFlash } // latch decode for the upcoming HIGH phase
    high := !high
  } otherwise {
    counter := counter + 1
  }

  io.phi2     := high
  io.phaseEnd := lastTick
}
