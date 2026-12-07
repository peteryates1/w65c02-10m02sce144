package glue.sim

// Byte-addressable stand-ins for the board's SRAM (U3) and Flash (U4): 512K each, addressed as
// (page << 12) | (cpuA & 0xFFF) -- exactly how the real chips see it, since PAGE[6:0] drives
// their upper address bits (A12-18) while CPU_A0-11 wires straight through (see
// W65C02GlueTop's header comment). SRAM is plain read/write; Flash models the SST39VF040's real
// JEDEC command-sequence software interface -- see the Flash command-sequence section below --
// rather than being simply memory-mapped-writable.
//
// AC timing IS enforced (not just modeled functionally): read()/write() take the real elapsed
// simulation time (ns) that CE#/OE#/WE# were actually asserted for -- see SimSystem, which
// measures this from the DUT's own generated PHI2, not from clkRef tick counts -- and assert it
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
// ---- Flash command sequence (JEDEC/SST39VF040-style) ----
// Real Flash isn't simply memory-mapped-writable: erasing and programming both require unlock
// command sequences written to the chip's own physical addresses $5555/$2AAA (not CPU addresses
// -- see W65C02GlueTop's Flash bank-override register, which is what lets firmware reach those
// physical addresses despite the page-table windowing; BootstrapTop, which drives the bus
// directly with no CPU/page-table involved at all, doesn't need that indirection). This project
// calls the erasable unit a "page" throughout (matching the existing page-table/bank/window
// vocabulary) even though the datasheet calls it a "sector" -- same 4KB unit, terminology only.
//
// Page erase (6 writes):
//   1. $AA -> $5555   2. $55 -> $2AAA   3. $80 -> $5555
//   4. $AA -> $5555   5. $55 -> $2AAA   6. $30 -> <any address in the target 4K-aligned page>
//
// Byte program (4 writes):
//   1. $AA -> $5555   2. $55 -> $2AAA   3. $A0 -> $5555   4. <data> -> <target address>
//
// Software ID / Product Identification (3 writes in, 1 out):
//   1. $AA -> $5555   2. $55 -> $2AAA   3. $90 -> $5555
//   Exit: $F0 -> any address (the datasheet's 3-write exit ending $F0 -> $5555 is equivalent).
// While in this mode, reads return the manufacturer ID at even addresses and the device ID at
// odd ones, for ANY address: the mode is chip-wide. That is what makes it the only *positive*
// test for "is a Flash chip actually there" -- an erased chip and an empty socket both read
// $FF everywhere, so plain data reads cannot tell them apart. It is also why firmware that
// lives in Flash must run the entry write, the two reads and the exit from RAM, exactly as it
// must for an erase (see monitor.s's `id_stub`).
//
// The two IDs are constructor parameters because only one of them is pinned down by a datasheet
// this project has actually read. $BF is SST's manufacturer ID (stated in both the SST39SF040
// and the SST25VF080B datasheets), and $B7 is the SST39SF040's device ID (DS20005022 Table 2,
// note 5: "SST39SF040 Device ID = B7H, is read with A0 = 1"). The SST39VF040/LF040 device IDs
// are deliberately NOT guessed here -- Microchip's download redirect refuses automated fetches
// -- so the defaults describe an SF040, and the tests assert the *mechanism* rather than a magic
// number. Fill in the real value when a datasheet for the fitted part is to hand.
//
// Any write that doesn't match the next expected (address, byte) pair resets the sequence to
// idle with no effect -- matching real chip behavior, and consistent with plain "not a
// recognized command" Flash writes already being a no-op. Programming can only CLEAR bits
// (1->0) -- applied as `flash(addr) &= data`, so a byte that needs to SET a bit that's currently
// clear silently doesn't, matching real hardware (only a page erase sets bits back to 1).
//
// Both operations take a genuinely long real time (SST39VF040 datasheet: ~25ms typical page
// erase, ~10us typical byte program) -- modeled for real via `pageEraseNs`/`byteProgramNs`
// rather than approximated away, consistent with this project's AC-timing enforcement
// elsewhere. While busy, Flash reads return a DQ7-data-polling-style pattern for any address
// (real parts are busy chip-wide, not just at the target) until enough simulated time (`nowNs`,
// passed into read/write alongside the existing per-cycle `elapsedNs`) has elapsed: bit 7 reads
// as the COMPLEMENT of the busy operation's target byte's bit 7 (erase's implicit target is
// always $FF, so this reduces to a flat bit-7-clear during an erase -- byte program's target is
// whatever's being written, which might itself have bit 7 clear, so comparing against the real
// target -- not just waiting for a 1 -- is what the real datasheet's DQ7 check does, and what
// distinguishes "done" from "still busy" correctly for both operations). Writes received while
// busy are ignored (erase-suspend isn't modeled).
//
// What's still NOT modeled: chip-erase (only page/sector erase), DQ6 toggle-bit polling (DQ7
// data polling alone is sufficient and simpler), no per-signal timing (tOE vs tACE separately,
// address/CE#/OE# setup-to-write-end, WE# pulse width in isolation), no SRAM power-up garbage
// (it zero-inits instead). A single "access time" threshold per chip is used for both reads and
// writes, which happens to equal that chip's real read AND write cycle time at these specific
// speed grades (SRAM: tAA/tACE/tRC/tWC all 10ns; Flash: TAA/TCE/TRC all 70ns) -- not a
// coincidence worth relying on for a different part, but fine here.
object SimMemory {
  sealed trait Chip { def label: String; def minAccessNs: Double }
  // CY7C1049GN30-10ZSXIT (Infineon datasheet): -10 speed grade, tAA/tACE max = 10ns.
  case object Sram extends Chip { val label = "SRAM (CY7C1049GN30-10)"; val minAccessNs = 10.0 }
  // SST39VF040-70 (Microchip/SST datasheet): -70 speed grade, TAA/TCE max = 70ns.
  case object Flash extends Chip { val label = "Flash (SST39VF040-70)"; val minAccessNs = 70.0 }

  // Physical Flash addresses (not CPU addresses) for the JEDEC unlock sequence.
  private val UnlockAddr1 = 0x5555 // bank 5, offset $555
  private val UnlockAddr2 = 0x2AAA // bank 2, offset $AAA

  private sealed trait FlashCmdState
  private case object Idle extends FlashCmdState
  private case object Unlocked1 extends FlashCmdState
  private case object Unlocked2 extends FlashCmdState
  private case object EraseArmed extends FlashCmdState
  private case object EraseArmedUnlocked1 extends FlashCmdState
  private case object EraseArmedUnlocked2 extends FlashCmdState
  private case object ProgramArmed extends FlashCmdState
}

// `pageEraseNs`/`byteProgramNs` default to the SST39VF040's real ~25ms/~10us typical times (best
// available datasheet figures) -- tests that need to actually observe completion without paying
// that in simulated PHI2 cycles construct their own SimMemory with a short override; see
// SimMemorySpec (verifies the state machine/timing arithmetic directly, fast, against the real
// defaults) vs. W65C02FlashCommandsSpec/BootstrapTopSpec (verify the real bus mechanics, using a
// short override purely for automated-suite speed).
class SimMemory(pageEraseNs: Double = 25000000.0, byteProgramNs: Double = 10000.0,
                flashMfrId: Int = 0xBF, flashDeviceId: Int = 0xB7) {
  import SimMemory._

  val sram  = new Array[Int](512 * 1024) // zero-initialized; real SRAM powers up with garbage
  // Real Flash reads all-0xFF when erased/unprogrammed -- match that rather than Scala's
  // default zero-fill, in case anything ever depends on "unprogrammed" content.
  val flash = Array.fill(512 * 1024)(0xFF)

  private var flashCmdState: FlashCmdState = Idle
  // Software ID mode is a persistent *device* mode, not a step in a command sequence: the
  // sequence returns to Idle once entered, and only an $F0 write leaves it.
  private var idMode: Boolean = false
  private var busyUntilNs: Double = Double.NegativeInfinity // -infinity == not busy
  private var busyTargetByte: Int = 0xFF // meaningful only while busy -- see class header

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
    * selected for (CE#/OE# asserted); asserts it met the chip's access time before returning.
    * nowNs is the absolute simulated time of this access, used only to resolve a Flash
    * erase/program operation's busy/done status (see the class header). */
  def read(chip: Chip, addr: Int, elapsedNs: Double, nowNs: Double): Int = {
    requireAccessTime(chip, elapsedNs)
    chip match {
      case Sram => sram(addr)
      case Flash =>
        if (nowNs < busyUntilNs) (~busyTargetByte) & 0x80 // DQ7 data polling -- see class header
        else if (idMode) if ((addr & 1) == 0) flashMfrId else flashDeviceId
        else flash(addr)
    }
  }

  /** Writes addr on the given chip, asserting elapsedNs met the chip's write-cycle time. SRAM
    * writes land directly; Flash writes are interpreted as JEDEC command-sequence bytes (see the
    * class header) -- a write that doesn't recognizably continue or complete a sequence is a
    * no-op, same as a plain data write to Flash always has been in this model. */
  def write(chip: Chip, addr: Int, data: Int, elapsedNs: Double, nowNs: Double): Unit = {
    requireAccessTime(chip, elapsedNs)
    chip match {
      case Sram  => sram(addr) = data
      case Flash => flashWrite(addr, data & 0xFF, nowNs)
    }
  }

  private def flashWrite(addr: Int, data: Int, nowNs: Double): Unit = {
    if (nowNs < busyUntilNs) return // chip ignores commands while busy (no erase-suspend)
    (flashCmdState, addr, data) match {
      case (Idle, UnlockAddr1, 0xAA)                => flashCmdState = Unlocked1
      case (Unlocked1, UnlockAddr2, 0x55)            => flashCmdState = Unlocked2
      case (Unlocked2, UnlockAddr1, 0x80)            => flashCmdState = EraseArmed
      case (Unlocked2, UnlockAddr1, 0xA0)            => flashCmdState = ProgramArmed
      case (Unlocked2, UnlockAddr1, 0x90)            => idMode = true;  flashCmdState = Idle
      case (Unlocked2, UnlockAddr1, 0xF0)            => idMode = false; flashCmdState = Idle
      // Single-write exit, to any address. A plain data write of $F0 to an idle chip really is
      // this command on the real part, so catching it here is the hardware's behaviour, not a
      // shortcut.
      case (Idle, _, 0xF0)                           => idMode = false
      case (EraseArmed, UnlockAddr1, 0xAA)           => flashCmdState = EraseArmedUnlocked1
      case (EraseArmedUnlocked1, UnlockAddr2, 0x55)  => flashCmdState = EraseArmedUnlocked2
      case (EraseArmedUnlocked2, sectorAddr, 0x30) =>
        val pageBase = sectorAddr & ~0xFFF
        for (i <- 0 until 4096) flash(pageBase + i) = 0xFF
        busyUntilNs = nowNs + pageEraseNs
        busyTargetByte = 0xFF
        flashCmdState = Idle
      case (ProgramArmed, programAddr, programData) =>
        flash(programAddr) = flash(programAddr) & programData // can only clear bits, never set
        busyUntilNs = nowNs + byteProgramNs
        busyTargetByte = programData
        flashCmdState = Idle
      case _ => flashCmdState = Idle // any unrecognized byte aborts the sequence, no effect
    }
  }
}
