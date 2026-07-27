package glue.sim

import org.scalatest.funsuite.AnyFunSuite

// Direct, fast unit tests for SimMemory's Flash command-sequence state machine (JEDEC unlock +
// page erase) and busy-timing arithmetic -- no DUT/Verilator needed, just calling read()/write()
// directly with synthetic nowNs values. Complements W65C02FlashCommandsSpec, which drives the
// same erase through a real DUT + firmware (with a short test-only pageEraseNs override for
// speed) -- this spec uses the real ~25ms default directly, since it never drives an actual PHI2
// cycle, so the realistic constant costs nothing here.
class SimMemorySpec extends AnyFunSuite {

  private def issueEraseSequence(mem: SimMemory, targetAddr: Int, nowNs: Double): Unit = {
    mem.write(SimMemory.Flash, 0x5555, 0xAA, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x5555, 0x80, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x5555, 0xAA, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, targetAddr, 0x30, elapsedNs = 100.0, nowNs)
  }

  test("a full unlock+erase sequence clears exactly the target 4K page to $FF") {
    val mem = new SimMemory()
    val pageBase = 0x30000 // bank 48
    mem.flash(pageBase) = 0x11
    mem.flash(pageBase + 100) = 0x22
    mem.flash(pageBase + 4095) = 0x33
    val untouchedPageBase = 0x31000 // bank 49, adjacent page -- must survive
    mem.flash(untouchedPageBase) = 0x44

    issueEraseSequence(mem, pageBase + 0x10, nowNs = 0.0)

    val afterDone = mem.read(SimMemory.Flash, pageBase, elapsedNs = 100.0, nowNs = 26000000.0)
    assert(afterDone == 0xFF, "target page should read fully erased once busy time has passed")
    assert(mem.flash(pageBase + 100) == 0xFF)
    assert(mem.flash(pageBase + 4095) == 0xFF)
    assert(mem.flash(untouchedPageBase) == 0x44, "an adjacent page must be untouched by the erase")
  }

  test("an out-of-order byte aborts the sequence with no effect") {
    val mem = new SimMemory()
    val pageBase = 0x30000
    mem.flash(pageBase) = 0x11

    // Same sequence, but the 3rd byte is wrong ($81 instead of $80) -- should abort, no erase.
    mem.write(SimMemory.Flash, 0x5555, 0xAA, 100.0, 0.0)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, 100.0, 0.0)
    mem.write(SimMemory.Flash, 0x5555, 0x81, 100.0, 0.0) // wrong
    mem.write(SimMemory.Flash, 0x5555, 0xAA, 100.0, 0.0)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, 100.0, 0.0)
    mem.write(SimMemory.Flash, pageBase, 0x30, 100.0, 0.0)

    assert(mem.read(SimMemory.Flash, pageBase, 100.0, nowNs = 1.0) == 0x11,
      "an aborted (out-of-order) sequence must not erase anything")
  }

  test("plain writes to Flash outside any recognized command sequence remain a no-op") {
    val mem = new SimMemory()
    mem.flash(0x1234) = 0x55
    mem.write(SimMemory.Flash, 0x1234, 0x42, elapsedNs = 100.0, nowNs = 0.0)
    assert(mem.read(SimMemory.Flash, 0x1234, 100.0, 1.0) == 0x55,
      "a plain (non-command) Flash write should still have no effect, same as before command-sequence modeling existed")
  }

  test("Flash reads are busy (bit 7 clear) until the real erase time has elapsed, then return the erased value") {
    val mem = new SimMemory() // real ~25ms default
    val pageBase = 0x40000
    issueEraseSequence(mem, pageBase, nowNs = 1000.0)

    val stillBusy = mem.read(SimMemory.Flash, pageBase, elapsedNs = 100.0, nowNs = 1000.0 + 1000.0)
    assert((stillBusy & 0x80) == 0,
      "should still read busy (bit 7 clear) well before the real ~25ms erase completes")

    val busyAtAnyAddr = mem.read(SimMemory.Flash, pageBase + 500, elapsedNs = 100.0, nowNs = 1000.0 + 1000.0)
    assert((busyAtAnyAddr & 0x80) == 0,
      "busy status should show for any address, not just the exact target byte")

    val doneNs = 1000.0 + 25000000.0 + 1.0
    val doneValue = mem.read(SimMemory.Flash, pageBase, elapsedNs = 100.0, nowNs = doneNs)
    assert(doneValue == 0xFF, "should read the true erased value once the real busy time has elapsed")
  }

  test("writes received while busy are ignored") {
    val mem = new SimMemory()
    val pageBase = 0x50000
    issueEraseSequence(mem, pageBase, nowNs = 0.0)

    // Try to start a fresh unlock sequence while still busy -- should have no effect at all.
    mem.write(SimMemory.Flash, 0x5555, 0xAA, 100.0, nowNs = 100.0)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, 100.0, nowNs = 100.0)
    mem.write(SimMemory.Flash, 0x5555, 0x80, 100.0, nowNs = 100.0)
    mem.write(SimMemory.Flash, 0x5555, 0xAA, 100.0, nowNs = 100.0)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, 100.0, nowNs = 100.0)
    mem.write(SimMemory.Flash, pageBase + 0x800, 0x30, 100.0, nowNs = 100.0) // different offset, same page

    // The ORIGINAL erase should still complete on its ORIGINAL schedule, unaffected.
    val doneNs = 0.0 + 25000000.0 + 1.0
    val doneValue = mem.read(SimMemory.Flash, pageBase, elapsedNs = 100.0, nowNs = doneNs)
    assert(doneValue == 0xFF,
      "the original erase should complete on schedule, unaffected by writes attempted while busy")
  }
}
