package glue

import spinal.core._

// Generates CPU_PHI2 by counting ticks of this component's own clock (driven straight from
// the board's reference oscillator -- see W65C02GlueTop). Two-phase cycle:
//   LOW  (lowTicks ticks)     -- PHI2 held low; gives the CPU time to present the new address
//                                after the previous falling edge (tADS margin) before the
//                                page table / IO-hole decode is sampled.
//   HIGH (highTicksFast/Slow) -- PHI2 held high; this is the bus access window. Its length is
//                                latched at the LOW->HIGH transition from `isFlash`/`isBootRom`, so
//                                a decode based on the now-settled address picks a short window
//                                for SRAM/IO-hole accesses, a longer one for Flash, and an
//                                open-ended one for the boot ROM (see below).
// `phaseEnd` pulses on the last tick of whichever phase is currently active -- the caller uses
// it (ANDed with `phi2`) as the one safe moment near the end of a HIGH phase to latch write
// data off the bus, since the CPU is still guaranteed to be driving it.
//
// Tick counts are in units of the input clock period (16.667ns/tick at 60MHz), chosen against
// real datasheet numbers at 3.3V/8MHz:
//   - W65C02S6TQG-14 (Table 6-3, 3.3V column): tCYC >= 125ns, tPWH >= 62ns, tPWL >= 63ns,
//     tADS <= 40ns, tDSR >= 15ns.
//   - CY7C1049GN30-10 SRAM: tAA/tACE <= 10ns -- trivial next to the CPU's own tPWH minimum.
//   - SST39VF040-70 Flash: tAA/tCE <= 70ns.
// lowTicks=4 (66.7ns) clears tPWL (63ns) and tADS (40ns, plus ~21ns of measured cpuA->page
// decode delay -- see w65c02_glue.sdc). highTicksFast=4 (66.7ns) clears tPWH (62ns); the fast
// path is always SRAM/IO, whose access time is trivial inside that window. highTicksSlow=6
// (100ns) covers Flash's 70ns access time plus the CPU's 15ns data setup and the ~8ns from the
// phi2 register to the OE#/CE# pins (93ns needed), leaving ~7ns. Net effect: an 8-tick (133.3ns,
// 7.5MHz) SRAM/IO cycle and a 10-tick (166.7ns, 6.0MHz) Flash cycle -- both comfortably inside
// the 125ns/8MHz CPU minimum.
//
// Why 60MHz and not something faster: each phase is a whole number of ticks, so four ticks have
// to cover tPWL's 63ns, which caps the reference at 63.49MHz. Above that a fifth tick appears
// and the CPU gets *slower* (64MHz needs low=5 and yields 7.11MHz; 66.666MHz yields 6.67MHz).
//
// A boot ROM access (see BootRom) is the one whose latency isn't a fixed number of ticks, and
// how far from fixed depends on the board: the EPM570's UFM is a serial block on its own
// oscillator and takes ~3.2us for a word (~200 ticks, and not a deterministic count), while the
// EP4CE6 test bed's M9K answers in a cycle. So an `isBootRom` cycle holds PHI2 HIGH until
// `bootRomReady` is seen and only then runs `bootTailTicks` ticks to cover the CPU's tDSR --
// which costs the fast backend nothing and is the only workable scheme for the slow one. That's
// legal because the W65C02S is a fully static design with no maximum PHI2 high time; it is the
// same mechanism as the Flash stretch above, handshaked instead of counted.
class Phi2Gen(
    lowTicks: Int = 4,
    highTicksFast: Int = 4,
    highTicksSlow: Int = 6,
    bootTailTicks: Int = 4
) extends Component {
  val io = new Bundle {
    val isFlash  = in  Bool() // decoded target of the NOW-settled address
    val isBootRom    = in  Bool() // ditto, boot ROM window
    val bootRomReady = in  Bool() // boot ROM data valid for the address being read
    val phi2     = out Bool() // CPU_PHI2
    val phaseEnd = out Bool() // last tick of the current phase
  }

  val counterWidth =
    log2Up(List(lowTicks, highTicksFast, highTicksSlow, bootTailTicks).max + 1)
  val high      = Reg(Bool()) init False
  val slowCycle = Reg(Bool()) init False
  val bootCycle  = Reg(Bool()) init False
  // Set on entry to a UFM HIGH phase and held until the ROM answers; while it is set the tick
  // counter is frozen, so the phase simply doesn't advance.
  val bootWait   = Reg(Bool()) init False
  val counter   = Reg(UInt(counterWidth bits)) init 0

  val ticksThisPhase =
    high ? (bootCycle ? U(bootTailTicks, counterWidth bits) |
             (slowCycle ? U(highTicksSlow, counterWidth bits) | U(highTicksFast, counterWidth bits))) |
      U(lowTicks, counterWidth bits)
  val lastTick = !bootWait && (counter === (ticksThisPhase - 1))

  when(bootWait) {
    when(io.bootRomReady) { bootWait := False }
  } elsewhen (lastTick) {
    counter := 0
    when(!high) { // latch the decode for the upcoming HIGH phase
      slowCycle := io.isFlash
      bootCycle  := io.isBootRom
      bootWait   := io.isBootRom
    }
    high := !high
  } otherwise {
    counter := counter + 1
  }

  io.phi2     := high
  io.phaseEnd := lastTick
}
