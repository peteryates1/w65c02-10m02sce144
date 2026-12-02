package glue.sim

import org.scalatest.funsuite.AnyFunSuite

// Direct, fast unit tests for Cpu6502 against a trivial flat 64K memory array -- no DUT, no
// Verilator, just driving nextBusCycle()/completeBusCycle() the same way SimSystem does against
// the real glue logic. These exist because Cpu6502's ISA grew a lot in one go (stack ops,
// JSR/RTS, arithmetic, indexed/indirect addressing with real page-crossing timing); bugs here
// should surface immediately rather than only through a full monitor/firmware run.
class Cpu6502Spec extends AnyFunSuite {

  private def newMem(): Array[Int] = new Array[Int](0x10000)

  /** Drives exactly `cycles` bus cycles against a flat memory array. */
  private def runCycles(cpu: Cpu6502, mem: Array[Int], cycles: Int): Unit = {
    for (_ <- 0 until cycles) {
      val bus = cpu.nextBusCycle()
      if (bus.isWrite) {
        mem(bus.addr & 0xFFFF) = bus.writeData & 0xFF
        cpu.completeBusCycle(0)
      } else {
        cpu.completeBusCycle(mem(bus.addr & 0xFFFF))
      }
    }
  }

  test("JSR/RTS: JSR pushes return-address-minus-1 and jumps in exactly 6 cycles, RTS restores it") {
    val mem = newMem()
    mem(0x0800) = 0x20; mem(0x0801) = 0x34; mem(0x0802) = 0x12 // JSR $1234
    mem(0x0803) = 0xEA // NOP -- landing spot after RTS
    mem(0x1234) = 0x60 // RTS

    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.sp = 0xFF
    runCycles(cpu, mem, 5) // one short of JSR's 6 cycles
    assert(cpu.pc == 0x0802, "the final jump shouldn't have happened yet after only 5 cycles")
    assert(cpu.sp == 0xFD, "but both push cycles should already have landed")
    runCycles(cpu, mem, 1)
    assert(cpu.pc == 0x1234, "JSR should jump to the target address")
    assert(mem(0x01FF) == 0x08, "pushed PCH should be the high byte of the JSR operand address")
    assert(mem(0x01FE) == 0x02, "pushed PCL should be the low byte of the JSR operand address")

    runCycles(cpu, mem, 6) // RTS: 6 cycles
    assert(cpu.pc == 0x0803, "RTS should return to the instruction after JSR")
    assert(cpu.sp == 0xFF, "RTS should restore SP")
  }

  test("PHA/PLA round-trip through the stack") {
    val mem = newMem()
    mem(0x0800) = 0x48 // PHA
    mem(0x0801) = 0xA9; mem(0x0802) = 0x00 // LDA #0 (clobber A)
    mem(0x0803) = 0x68 // PLA

    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.sp = 0xFF; cpu.a = 0x5A
    runCycles(cpu, mem, 3) // PHA: 3 cycles
    assert(cpu.sp == 0xFE)
    assert(mem(0x01FF) == 0x5A)
    runCycles(cpu, mem, 2) // LDA #0: 2 cycles
    assert(cpu.a == 0x00)
    runCycles(cpu, mem, 4) // PLA: 4 cycles
    assert(cpu.a == 0x5A)
    assert(cpu.sp == 0xFF)
  }

  test("ADC sets carry and overflow like real 6502 binary-mode addition") {
    val mem1 = newMem()
    mem1(0x0800) = 0x69; mem1(0x0801) = 0x01 // ADC #1
    val cpu1 = new Cpu6502(startPc = 0x0800)
    cpu1.a = 0x7F; cpu1.carry = false
    runCycles(cpu1, mem1, 2)
    assert(cpu1.a == 0x80)
    assert(cpu1.overflow, "0x7F + 1 (pos+pos=neg) should set overflow")
    assert(!cpu1.carry)
    assert(cpu1.negative)

    val mem2 = newMem()
    mem2(0x0800) = 0x69; mem2(0x0801) = 0x01 // ADC #1
    val cpu2 = new Cpu6502(startPc = 0x0800)
    cpu2.a = 0xFF; cpu2.carry = true // carry-in
    runCycles(cpu2, mem2, 2)
    assert(cpu2.a == 0x01, "0xFF + 1 + carry-in(1) wraps to 0x01")
    assert(cpu2.carry, "should carry out")
    assert(cpu2.zero == false)
  }

  test("SBC borrows correctly (clear carry indicates a borrow occurred)") {
    val mem = newMem()
    mem(0x0800) = 0xE9; mem(0x0801) = 0x01 // SBC #1
    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.a = 0x00; cpu.carry = true // carry set = "no borrow" going in
    runCycles(cpu, mem, 2)
    assert(cpu.a == 0xFF, "0x00 - 1 wraps to 0xFF")
    assert(!cpu.carry, "clear carry indicates a borrow occurred")
  }

  test("BEQ: not-taken is 2 cycles, taken same-page is 3, taken page-crossing is 4") {
    val mem = newMem()
    mem(0x0800) = 0xF0; mem(0x0801) = 0x05 // BEQ +5, not taken
    val cpuNotTaken = new Cpu6502(startPc = 0x0800)
    cpuNotTaken.zero = false
    runCycles(cpuNotTaken, mem, 2)
    assert(cpuNotTaken.pc == 0x0802, "not-taken branch just falls through")

    mem(0x0810) = 0xF0; mem(0x0811) = 0x05 // BEQ +5 -> target 0x0817, same page
    val cpuSamePage = new Cpu6502(startPc = 0x0810)
    cpuSamePage.zero = true
    runCycles(cpuSamePage, mem, 3)
    assert(cpuSamePage.pc == 0x0817, "taken same-page branch lands at pc-after-fetch + offset")

    mem(0x08F0) = 0xF0; mem(0x08F1) = 0x10 // BEQ +16 -> pc after fetch 0x08F2, target 0x0902
    val cpuCrossing = new Cpu6502(startPc = 0x08F0)
    cpuCrossing.zero = true
    runCycles(cpuCrossing, mem, 3) // one short of the 4 a crossing branch needs
    assert(cpuCrossing.pc == 0x08F2, "the crossing-page correction shouldn't have landed yet")
    runCycles(cpuCrossing, mem, 1)
    assert(cpuCrossing.pc == 0x0902, "taken crossing-page branch still lands at the right target")
  }

  test("LDA abs,X: 4 cycles without crossing, 5 with -- STA abs,X always 5") {
    val memNoCross = newMem()
    memNoCross(0x0800) = 0xBD; memNoCross(0x0801) = 0x00; memNoCross(0x0802) = 0x12 // LDA $1200,X
    memNoCross(0x1201) = 0x55
    val cpuNoCross = new Cpu6502(startPc = 0x0800)
    cpuNoCross.x = 1
    runCycles(cpuNoCross, memNoCross, 4)
    assert(cpuNoCross.a == 0x55)

    val memCross = newMem()
    memCross(0x0800) = 0xBD; memCross(0x0801) = 0xFF; memCross(0x0802) = 0x12 // LDA $12FF,X
    memCross(0x1300) = 0x77
    val cpuCross = new Cpu6502(startPc = 0x0800)
    cpuCross.x = 1
    runCycles(cpuCross, memCross, 4) // one short of the 5 a crossing read needs
    assert(cpuCross.a == 0, "shouldn't have loaded yet with only 4 of the required 5 cycles")
    runCycles(cpuCross, memCross, 1)
    assert(cpuCross.a == 0x77)

    val memSta = newMem()
    memSta(0x0800) = 0x9D; memSta(0x0801) = 0xFF; memSta(0x0802) = 0x12 // STA $12FF,X
    val cpuSta = new Cpu6502(startPc = 0x0800)
    cpuSta.x = 1; cpuSta.a = 0x99
    runCycles(cpuSta, memSta, 5) // STA pays the crossing-safety cycle unconditionally
    assert(memSta(0x1300) == 0x99)
  }

  test("LDA (zp),Y: 5 cycles without crossing, 6 with") {
    val memNoCross = newMem()
    memNoCross(0x0010) = 0x00; memNoCross(0x0011) = 0x12 // ptr = $1200
    memNoCross(0x1201) = 0x44
    memNoCross(0x0800) = 0xB1; memNoCross(0x0801) = 0x10 // LDA ($10),Y
    val cpuNoCross = new Cpu6502(startPc = 0x0800)
    cpuNoCross.y = 1
    runCycles(cpuNoCross, memNoCross, 5)
    assert(cpuNoCross.a == 0x44)

    val memCross = newMem()
    memCross(0x0020) = 0x01; memCross(0x0021) = 0x12 // ptr = $1201
    memCross(0x1300) = 0x33
    memCross(0x0800) = 0xB1; memCross(0x0801) = 0x20 // LDA ($20),Y
    val cpuCross = new Cpu6502(startPc = 0x0800)
    cpuCross.y = 0xFF
    runCycles(cpuCross, memCross, 5) // one short of the 6 a crossing read needs
    assert(cpuCross.a == 0, "shouldn't have loaded yet with only 5 of the required 6 cycles")
    runCycles(cpuCross, memCross, 1)
    assert(cpuCross.a == 0x33)
  }

  test("LDA zp,X wraps within zero page rather than crossing into page 1") {
    val mem = newMem()
    mem(0x0001) = 0x66 // the wrapped-to target: ($FF + 2) & 0xFF = $01
    mem(0x0101) = 0xDE // decoy at the un-wrapped (wrong) address
    mem(0x0800) = 0xB5; mem(0x0801) = 0xFF // LDA $FF,X
    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.x = 2
    runCycles(cpu, mem, 4)
    assert(cpu.a == 0x66, "zp,X must wrap within page 0")
  }

  test("INC/DEC memory: 5 cycles for zero page, 6 for absolute") {
    val memZp = newMem()
    memZp(0x0050) = 0x7F
    memZp(0x0800) = 0xE6; memZp(0x0801) = 0x50 // INC $50
    val cpuZp = new Cpu6502(startPc = 0x0800)
    runCycles(cpuZp, memZp, 5)
    assert(memZp(0x0050) == 0x80)
    assert(cpuZp.negative, "0x80 should set the negative flag")

    val memAbs = newMem()
    memAbs(0x1234) = 0x01
    memAbs(0x0800) = 0xCE; memAbs(0x0801) = 0x34; memAbs(0x0802) = 0x12 // DEC $1234
    val cpuAbs = new Cpu6502(startPc = 0x0800)
    runCycles(cpuAbs, memAbs, 6)
    assert(memAbs(0x1234) == 0x00)
    assert(cpuAbs.zero)
  }

  test("TAX/TXA/TAY/TYA transfer registers and set Z/N") {
    val memTax = newMem(); memTax(0x0800) = 0xAA // TAX
    val cpuTax = new Cpu6502(startPc = 0x0800); cpuTax.a = 0x80
    runCycles(cpuTax, memTax, 2)
    assert(cpuTax.x == 0x80 && cpuTax.negative)

    val memTxa = newMem(); memTxa(0x0800) = 0x8A // TXA
    val cpuTxa = new Cpu6502(startPc = 0x0800); cpuTxa.x = 0x00
    runCycles(cpuTxa, memTxa, 2)
    assert(cpuTxa.a == 0x00 && cpuTxa.zero)

    val memTay = newMem(); memTay(0x0800) = 0xA8 // TAY
    val cpuTay = new Cpu6502(startPc = 0x0800); cpuTay.a = 0x01
    runCycles(cpuTay, memTay, 2)
    assert(cpuTay.y == 0x01)

    val memTya = newMem(); memTya(0x0800) = 0x98 // TYA
    val cpuTya = new Cpu6502(startPc = 0x0800); cpuTya.y = 0x42
    runCycles(cpuTya, memTya, 2)
    assert(cpuTya.a == 0x42)
  }

  // BRA/STZ were added to the model because bootloader.s had been contorted to avoid them (JMPs
  // where a branch reads better, LDA #$00/STA where STZ would do). Cycle counts are the point of
  // these tests, not just the side effects: SimMemory's AC-timing enforcement counts real
  // nanoseconds per bus cycle, so an opcode modelled with the wrong number of cycles would
  // quietly invalidate the timing budget it validates.

  test("BRA: always branches, 3 cycles within a page and 4 across one") {
    val mem = newMem()
    mem(0x0810) = 0x80; mem(0x0811) = 0x04 // BRA +4 -> $0816, same page
    val cpu = new Cpu6502(startPc = 0x0810)
    runCycles(cpu, mem, 2)
    assert(cpu.pc == 0x0812, "after 2 cycles only the opcode and offset should have been fetched")
    runCycles(cpu, mem, 1)
    assert(cpu.pc == 0x0816, s"BRA should reach the target on its 3rd cycle, got 0x${cpu.pc.toHexString}")

    // The penalty cycle depends on the page of the PC *after the operand fetch*, not the page the
    // instruction itself started in -- so $08FE+2 = $0900 branching to $0904 is NOT a crossing
    // (both in page $09) and takes 3 cycles. $08F0+2 = $08F2 branching to $0932 is.
    val mem2 = newMem()
    mem2(0x08F0) = 0x80; mem2(0x08F1) = 0x40 // BRA +$40 -> $0932, page $08 -> $09
    val cpu2 = new Cpu6502(startPc = 0x08F0)
    runCycles(cpu2, mem2, 3)
    assert(cpu2.pc != 0x0932, "a page-crossing BRA must not have landed yet after 3 cycles")
    runCycles(cpu2, mem2, 1)
    assert(cpu2.pc == 0x0932, s"page-crossing BRA should land on its 4th cycle, got 0x${cpu2.pc.toHexString}")
  }

  test("BRA: backwards offsets are taken as signed") {
    val mem = newMem()
    mem(0x0900) = 0x80; mem(0x0901) = 0xFC // BRA -4 -> $08FE
    val cpu = new Cpu6502(startPc = 0x0900)
    runCycles(cpu, mem, 4) // crosses back into the previous page, so 4 cycles
    assert(cpu.pc == 0x08FE, s"BRA -4 from $$0900 should reach $$08FE, got 0x${cpu.pc.toHexString}")
  }

  test("STZ zp/abs: writes zero in 3 and 4 cycles, touching no register") {
    val mem = newMem()
    mem(0x00ED) = 0xAA
    mem(0x1234) = 0xBB
    mem(0x0800) = 0x64; mem(0x0801) = 0xED // STZ $ED
    mem(0x0802) = 0x9C; mem(0x0803) = 0x34; mem(0x0804) = 0x12 // STZ $1234

    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.a = 0x5A; cpu.x = 0x11; cpu.y = 0x22

    runCycles(cpu, mem, 2)
    assert(mem(0x00ED) == 0xAA, "STZ zp must not have written before its 3rd cycle")
    runCycles(cpu, mem, 1)
    assert(mem(0x00ED) == 0x00, "STZ zp should have written zero on its 3rd cycle")

    runCycles(cpu, mem, 3)
    assert(mem(0x1234) == 0xBB, "STZ abs must not have written before its 4th cycle")
    runCycles(cpu, mem, 1)
    assert(mem(0x1234) == 0x00, "STZ abs should have written zero on its 4th cycle")

    assert(cpu.a == 0x5A && cpu.x == 0x11 && cpu.y == 0x22, "STZ must not disturb any register")
    assert(!cpu.zero && !cpu.negative, "STZ sets no flags (unlike LDA #$00/STA)")
  }

  test("STZ zp,X / abs,X: indexed, 4 and 5 cycles, and zp,X wraps inside page zero") {
    val mem = newMem()
    mem(0x0010) = 0xAA // $F0 + X($20) wraps to $10, it must not touch $0110
    mem(0x0110) = 0xBB
    mem(0x20FF) = 0xCC // $2000 + X($FF): crosses into the next page
    mem(0x0800) = 0x74; mem(0x0801) = 0xF0 // STZ $F0,X
    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.x = 0x20
    runCycles(cpu, mem, 3)
    assert(mem(0x0010) == 0xAA, "STZ zp,X must not have written before its 4th cycle")
    runCycles(cpu, mem, 1)
    assert(mem(0x0010) == 0x00, "STZ zp,X should wrap within page zero and write $0010")
    assert(mem(0x0110) == 0xBB, "STZ zp,X must not escape page zero")

    val mem2 = newMem()
    mem2(0x20FF) = 0xCC
    mem2(0x0800) = 0x9E; mem2(0x0801) = 0x00; mem2(0x0802) = 0x20 // STZ $2000,X
    val cpu2 = new Cpu6502(startPc = 0x0800)
    cpu2.x = 0xFF
    runCycles(cpu2, mem2, 4)
    assert(mem2(0x20FF) == 0xCC, "STZ abs,X must not have written before its 5th cycle")
    runCycles(cpu2, mem2, 1)
    assert(mem2(0x20FF) == 0x00, "STZ abs,X should have written zero on its 5th cycle")
  }

  /** Drives `cycles` bus cycles, returning (address, isWrite) for each -- so a test can pin
    * which addresses a dummy/penalty cycle actually touches, not just the final effect. */
  private def traceCycles(cpu: Cpu6502, mem: Array[Int], cycles: Int): Seq[(Int, Boolean)] =
    (0 until cycles).map { _ =>
      val bus = cpu.nextBusCycle()
      if (bus.isWrite) { mem(bus.addr & 0xFFFF) = bus.writeData & 0xFF; cpu.completeBusCycle(0) }
      else cpu.completeBusCycle(mem(bus.addr & 0xFFFF))
      (bus.addr & 0xFFFF, bus.isWrite)
    }

  // Per Table 7-1 of the W65C02S datasheet the penalty cycle reads the LAST INSTRUCTION BYTE,
  // where an NMOS 6502 reads the un-carried ("invalid") address. On this board that is the
  // difference between an inert code-stream read and a read that could land on a zero-page I/O
  // hole and consume a UART byte, so it is worth pinning rather than leaving to a comment.
  test("abs,X page-crossing penalty cycle re-reads the last instruction byte, not $20FF") {
    val mem = newMem()
    mem(0x0800) = 0xBD; mem(0x0801) = 0xFF; mem(0x0802) = 0x20 // LDA $20FF,X
    mem(0x20FF) = 0xDE // the un-carried address an NMOS part would have read
    mem(0x2100) = 0x5A // the real target, with X = 1
    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.x = 0x01

    val addrs = traceCycles(cpu, mem, 5).map(_._1)
    assert(addrs == Seq(0x0800, 0x0801, 0x0802, 0x0802, 0x2100),
      s"expected the penalty cycle at $$0802 (the AAH operand), got ${addrs.map(a => f"$$$a%04X")}")
    assert(cpu.a == 0x5A, "and the real read must still land on the carried address")
  }

  // Unlike abs,X, this mode's penalty cycle re-reads the POINTER's high byte in zero page, not
  // an instruction byte -- the only dummy read in the model that lands in the I/O-hole page. No
  // legitimate pointer placement makes it hit a side-effecting register under the current map
  // (see fetchOperandIndY), but it is the one address worth pinning, since that would change if
  // the map did.
  test("(zp),Y page-crossing penalty cycle re-reads the pointer's high byte in zero page") {
    val mem = newMem()
    mem(0x0800) = 0xB1; mem(0x0801) = 0x10 // LDA ($10),Y
    mem(0x0010) = 0xFF; mem(0x0011) = 0x20 // pointer -> $20FF
    mem(0x2100) = 0xA5
    val cpu = new Cpu6502(startPc = 0x0800)
    cpu.y = 0x01

    val addrs = traceCycles(cpu, mem, 6).map(_._1)
    assert(addrs == Seq(0x0800, 0x0801, 0x0010, 0x0011, 0x0011, 0x2100),
      s"expected the penalty cycle at $$0011 (the pointer high byte), got ${addrs.map(a => f"$$$a%04X")}")
    assert(cpu.a == 0xA5)
  }

  // The branch's dummy cycles must not touch the target: this model used to drive the target
  // address during the branch's last cycle, which on this board would decode the target's window
  // (and so its chip-select and PHI2 stretch) a cycle before real hardware does.
  test("a taken branch's dummy cycles read the following PC, never the target") {
    val mem = newMem()
    mem(0x0800) = 0x80; mem(0x0801) = 0x04 // BRA +4 -> $0806
    mem(0x0806) = 0xEA // NOP sitting at the target
    val cpu = new Cpu6502(startPc = 0x0800)
    val addrs = traceCycles(cpu, mem, 4).map(_._1)
    assert(addrs == Seq(0x0800, 0x0801, 0x0802, 0x0806),
      s"expected one dummy read at $$0802 then the target's own opcode fetch, got " +
        s"${addrs.map(a => f"$$$a%04X")}")

    // Page-crossing: a second dummy read, at the same following-PC address.
    val mem2 = newMem()
    mem2(0x08F0) = 0x80; mem2(0x08F1) = 0x40 // BRA +$40 -> $0932
    mem2(0x0932) = 0xEA
    val cpu2 = new Cpu6502(startPc = 0x08F0)
    val addrs2 = traceCycles(cpu2, mem2, 5).map(_._1)
    assert(addrs2 == Seq(0x08F0, 0x08F1, 0x08F2, 0x08F2, 0x0932),
      s"expected two dummy reads at $$08F2, got ${addrs2.map(a => f"$$$a%04X")}")
  }

  test("JMP (abs): 6 cycles, and the pointer's page increments across $xxFF") {
    val mem = newMem()
    mem(0x0800) = 0x6C; mem(0x0801) = 0x34; mem(0x0802) = 0x12 // JMP ($1234)
    mem(0x1234) = 0x78; mem(0x1235) = 0x56 // -> $5678
    val cpu = new Cpu6502(startPc = 0x0800)
    val addrs = traceCycles(cpu, mem, 5).map(_._1)
    assert(cpu.pc != 0x5678, "JMP (abs) must not have jumped after only 5 cycles on a 65C02")
    traceCycles(cpu, mem, 1)
    assert(cpu.pc == 0x5678, s"JMP (abs) should jump on its 6th cycle, got 0x${cpu.pc.toHexString}")
    assert(addrs == Seq(0x0800, 0x0801, 0x0802, 0x0802, 0x1234),
      s"unexpected bus sequence: ${addrs.map(a => f"$$$a%04X")}")

    // The NMOS bug: with the operand at $12FF the high byte came from $1200. The W65C02S reads
    // $1300 instead, which is the whole reason for the sixth cycle (datasheet Table 7-1).
    val mem2 = newMem()
    mem2(0x0800) = 0x6C; mem2(0x0801) = 0xFF; mem2(0x0802) = 0x12 // JMP ($12FF)
    mem2(0x12FF) = 0x78
    mem2(0x1200) = 0xAA // what an NMOS 6502 would have taken as the high byte
    mem2(0x1300) = 0x56 // what the W65C02S takes
    val cpu2 = new Cpu6502(startPc = 0x0800)
    runCycles(cpu2, mem2, 6)
    assert(cpu2.pc == 0x5678,
      s"the pointer's page must increment: expected $$5678, got 0x${cpu2.pc.toHexString} " +
        "($$AA78 would mean the NMOS page-wrap bug)")
  }
}
