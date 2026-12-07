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

  private def issueProgramSequence(mem: SimMemory, targetAddr: Int, data: Int, nowNs: Double): Unit = {
    mem.write(SimMemory.Flash, 0x5555, 0xAA, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x5555, 0xA0, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, targetAddr, data, elapsedNs = 100.0, nowNs)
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

  test("a full unlock+program sequence writes exactly the target byte after an erase") {
    val mem = new SimMemory()
    val addr = 0x60000
    issueProgramSequence(mem, addr, 0x42, nowNs = 0.0)
    val doneNs = 0.0 + 10000.0 + 1.0
    assert(mem.read(SimMemory.Flash, addr, 100.0, doneNs) == 0x42,
      "programming an erased ($FF) byte should write it exactly")
    assert(mem.read(SimMemory.Flash, addr + 1, 100.0, doneNs) == 0xFF,
      "an untouched neighboring byte must be unaffected")
  }

  test("programming can only clear bits, never set them") {
    val mem = new SimMemory()
    val addr = 0x60000
    mem.flash(addr) = 0x0F // pre-existing content -- bits 4-7 already clear

    // Try to program $F0 (would need to SET bits 4-7, which program can't do).
    issueProgramSequence(mem, addr, 0xF0, nowNs = 0.0)
    val doneNs = 0.0 + 10000.0 + 1.0
    assert(mem.read(SimMemory.Flash, addr, 100.0, doneNs) == 0x00,
      "programming ANDs with the existing content ($0F & $F0 = $00) -- it can't set bits back to 1")
  }

  test("Flash reads during a byte program compare against the TARGET byte's bit 7, not just wait for 1") {
    val mem = new SimMemory() // real ~10us default byteProgramNs
    val addr = 0x70000
    // Target byte $42 has bit 7 CLEAR -- an erase-style "wait for bit 7 = 1" check would never
    // complete for this target, so busy must read the complement of the target's bit 7 (1) here.
    issueProgramSequence(mem, addr, 0x42, nowNs = 1000.0)

    val stillBusy = mem.read(SimMemory.Flash, addr, elapsedNs = 100.0, nowNs = 1000.0 + 100.0)
    assert((stillBusy & 0x80) != 0,
      "busy read should show the COMPLEMENT of the target byte's bit 7 (target's bit 7 is 0, so busy reads 1)")

    val doneNs = 1000.0 + 10000.0 + 1.0
    val doneValue = mem.read(SimMemory.Flash, addr, elapsedNs = 100.0, nowNs = doneNs)
    assert(doneValue == 0x42, "should read the true programmed value once busy time has elapsed")
  }

  test("an out-of-order byte during a program sequence aborts with no effect") {
    val mem = new SimMemory()
    val addr = 0x60000
    mem.flash(addr) = 0x11

    mem.write(SimMemory.Flash, 0x5555, 0xAA, 100.0, 0.0)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, 100.0, 0.0)
    mem.write(SimMemory.Flash, 0x5555, 0xA1, 100.0, 0.0) // wrong (should be $A0)
    mem.write(SimMemory.Flash, addr, 0x42, 100.0, 0.0)

    assert(mem.read(SimMemory.Flash, addr, 100.0, nowNs = 1.0) == 0x11,
      "an aborted (out-of-order) program sequence must not write anything")
  }

  private def issueIdEntry(mem: SimMemory, nowNs: Double): Unit = {
    mem.write(SimMemory.Flash, 0x5555, 0xAA, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, elapsedNs = 100.0, nowNs)
    mem.write(SimMemory.Flash, 0x5555, 0x90, elapsedNs = 100.0, nowNs)
  }

  test("software ID mode reads the manufacturer ID at even addresses and the device ID at odd ones, chip-wide") {
    val mem = new SimMemory()
    mem.flash(0x00000) = 0x11 // real content: must be hidden while in ID mode, and back after
    mem.flash(0x00001) = 0x22

    issueIdEntry(mem, nowNs = 0.0)

    assert(mem.read(SimMemory.Flash, 0x00000, 100.0, 0.0) == 0xBF,
      "an even address should read SST's manufacturer ID")
    assert(mem.read(SimMemory.Flash, 0x00001, 100.0, 0.0) == 0xB7,
      "an odd address should read the device ID")
    // Chip-wide, which is the entire reason firmware has to run this from RAM.
    assert(mem.read(SimMemory.Flash, 0x3ABCC, 100.0, 0.0) == 0xBF,
      "ID mode must apply at ANY even address, not just $0000")
    assert(mem.read(SimMemory.Flash, 0x3ABCD, 100.0, 0.0) == 0xB7,
      "ID mode must apply at ANY odd address, not just $0001")

    mem.write(SimMemory.Flash, 0x1234, 0xF0, elapsedNs = 100.0, nowNs = 0.0) // single-write exit
    assert(mem.read(SimMemory.Flash, 0x00000, 100.0, 0.0) == 0x11,
      "normal reads should resume once ID mode is exited")
    assert(mem.read(SimMemory.Flash, 0x00001, 100.0, 0.0) == 0x22)
  }

  test("the datasheet's three-write ID exit is equivalent to the single $F0 write") {
    val mem = new SimMemory()
    mem.flash(0) = 0x5A
    issueIdEntry(mem, nowNs = 0.0)
    assert(mem.read(SimMemory.Flash, 0, 100.0, 0.0) == 0xBF)
    mem.write(SimMemory.Flash, 0x5555, 0xAA, elapsedNs = 100.0, nowNs = 0.0)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, elapsedNs = 100.0, nowNs = 0.0)
    mem.write(SimMemory.Flash, 0x5555, 0xF0, elapsedNs = 100.0, nowNs = 0.0)
    assert(mem.read(SimMemory.Flash, 0, 100.0, 0.0) == 0x5A,
      "the three-write exit should leave ID mode too")
  }

  test("the reported IDs are configurable, since only the SST39SF040's is datasheet-confirmed") {
    val mem = new SimMemory(flashMfrId = 0xBF, flashDeviceId = 0xD7)
    issueIdEntry(mem, nowNs = 0.0)
    assert(mem.read(SimMemory.Flash, 0, 100.0, 0.0) == 0xBF)
    assert(mem.read(SimMemory.Flash, 1, 100.0, 0.0) == 0xD7,
      "a board with a different part fitted should be modellable without editing the model")
  }

  test("entering ID mode leaves Flash contents untouched") {
    val mem = new SimMemory()
    mem.flash(0x20000) = 0x7E
    issueIdEntry(mem, nowNs = 0.0)
    mem.write(SimMemory.Flash, 0, 0xF0, elapsedNs = 100.0, nowNs = 0.0)
    assert(mem.read(SimMemory.Flash, 0x20000, 100.0, 0.0) == 0x7E,
      "ID mode is a read mode -- it must not alter storage")
  }

  test("a mis-addressed ID entry aborts the sequence without entering ID mode") {
    val mem = new SimMemory()
    mem.flash(0) = 0x3C
    mem.write(SimMemory.Flash, 0x5555, 0xAA, elapsedNs = 100.0, nowNs = 0.0)
    mem.write(SimMemory.Flash, 0x2AAA, 0x55, elapsedNs = 100.0, nowNs = 0.0)
    mem.write(SimMemory.Flash, 0x1234, 0x90, elapsedNs = 100.0, nowNs = 0.0) // wrong address
    assert(mem.read(SimMemory.Flash, 0, 100.0, 0.0) == 0x3C,
      "a mis-addressed ID entry must not take effect")
  }

  test("program data of $F0 is still data -- the single-write ID exit must not swallow it") {
    val mem = new SimMemory()
    issueEraseSequence(mem, 0x40000, nowNs = 0.0)
    issueProgramSequence(mem, 0x40000, 0xF0, nowNs = 26000000.0)
    val v = mem.read(SimMemory.Flash, 0x40000, elapsedNs = 100.0, nowNs = 26000000.0 + 20000.0)
    assert(v == 0xF0,
      "$F0 as a program sequence's 4th byte is data, not an ID-exit command")
  }
}
