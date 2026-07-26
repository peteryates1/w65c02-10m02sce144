package glue.sim

// Byte-addressable stand-ins for the board's SRAM (U3) and Flash (U4): 512K each, addressed as
// (page << 12) | (cpuA & 0xFFF) -- exactly how the real chips see it, since PAGE[6:0] drives
// their upper address bits (A12-18) while CPU_A0-11 wires straight through (see
// W65C02GlueTop's header comment). Flash is read-only here (no SST39VF040 command-sequence /
// programming model yet); SRAM is plain read/write.
//
// AC timing IS enforced (not just modeled functionally): read()/write() take the real elapsed
// simulation time (ns) that CE#/OE#/WE# were actually asserted for -- see SimSystem, which
// measures this from the DUT's own generated PHI2, not from clk50 tick counts -- and assert it
// met the selected chip's real datasheet access/cycle time. This is what actually validates
// Phi2Gen's tick budget against the real chips, rather than just trusting it: if that budget
// were ever cut below what the datasheets require, these assertions would fail rather than the
// gap going unnoticed the way it did before this was added.
//
// Bus contention (two physical drivers fighting over the same wires) is checked via
// resolveChip(): SRAM_CE# and FLASH_CE# are asserted, real hardware would have two separate
// chips actively driving conflicting data onto cpuD, so this asserts they're never both
// asserted at once. (An earlier version of this also tried asserting that whatever SimSystem
// drove during a write read back unchanged, to catch the DUT wrongly driving cpuD too -- that
// turned out not to work: SpinalHDL's Analog simulation doesn't model genuine multi-driver
// electrical contention -- no 'x' resolution -- it silently resolves conflicting drivers, and
// in testing that resolution happened to favor whichever side the test bench itself was
// driving, so the mismatch never appeared even with the DUT genuinely misbehaving. Catching
// that class of bug reliably needs a direct look at the DUT's own drive-intent signal instead
// of inferring it from bus values -- see SimSystem.checkControlSignals and
// W65C02GlueTestHarness's dbgIoHoleDrivesCpuD.)
//
// What's still NOT modeled: no per-signal timing (tOE vs tACE separately, address/CE#/OE#
// setup-to-write-end, WE# pulse width in isolation), no Flash program/erase timing (writes to
// Flash are a no-op, so there's nothing to time), no SRAM power-up garbage (it zero-inits
// instead). A single "access time" threshold per chip is used for both reads and writes, which
// happens to equal that chip's real read AND write cycle time at these specific speed grades
// (SRAM: tAA/tACE/tRC/tWC all 10ns; Flash: TAA/TCE/TRC all 70ns) -- not a coincidence worth
// relying on for a different part, but fine here.
object SimMemory {
  sealed trait Chip { def label: String; def minAccessNs: Double }
  // CY7C1049GN30-10ZSXIT (Infineon datasheet): -10 speed grade, tAA/tACE max = 10ns.
  case object Sram extends Chip { val label = "SRAM (CY7C1049GN30-10)"; val minAccessNs = 10.0 }
  // SST39VF040-70 (Microchip/SST datasheet): -70 speed grade, TAA/TCE max = 70ns.
  case object Flash extends Chip { val label = "Flash (SST39VF040-70)"; val minAccessNs = 70.0 }
}

class SimMemory {
  import SimMemory._

  val sram  = new Array[Int](512 * 1024) // zero-initialized; real SRAM powers up with garbage
  // Real Flash reads all-0xFF when erased/unprogrammed -- match that rather than Scala's
  // default zero-fill, in case anything ever depends on "unprogrammed" content.
  val flash = Array.fill(512 * 1024)(0xFF)

  def physAddr(page: Int, cpuA: Int): Int = ((page & 0x7F) << 12) | (cpuA & 0xFFF)

  /** Resolves which chip (if either) SRAM_CE#/FLASH_CE# select, asserting they're never both
    * asserted at once -- see the class header. */
  def resolveChip(sramSelected: Boolean, flashSelected: Boolean): Option[Chip] = {
    assert(!(sramSelected && flashSelected),
      "bus contention: SRAM_CE# and FLASH_CE# are both asserted -- two chips would be driving the shared data bus at once")
    if (sramSelected) Some(Sram)
    else if (flashSelected) Some(Flash)
    else None
  }

  private def requireAccessTime(chip: Chip, elapsedNs: Double): Unit =
    assert(elapsedNs >= chip.minAccessNs,
      f"${chip.label} access time violated: chip was only selected for $elapsedNs%.1fns, needs >= ${chip.minAccessNs}%.1fns")

  /** Reads addr from the given chip. elapsedNs is the real simulated time the chip was actually
    * selected for (CE#/OE# asserted); asserts it met the chip's access time before returning. */
  def read(chip: Chip, addr: Int, elapsedNs: Double): Int = {
    requireAccessTime(chip, elapsedNs)
    chip match {
      case Sram  => sram(addr)
      case Flash => flash(addr)
    }
  }

  /** Writes addr on the given chip, asserting elapsedNs met the chip's write-cycle time. Flash
    * writes are still a no-op (see class header) -- only the timing is checked, not applied. */
  def write(chip: Chip, addr: Int, data: Int, elapsedNs: Double): Unit = {
    requireAccessTime(chip, elapsedNs)
    chip match {
      case Sram  => sram(addr) = data
      case Flash => // read-only in this model
    }
  }
}
