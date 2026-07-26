package glue.sim

// A tiny, deliberately partial 6502/65C02 bus-cycle model for simulation only. It knows just
// enough instructions to write meaningful exercise programs against W65C02GlueTop; the opcode
// table is a plain Map from opcode byte to "enqueue this instruction's remaining bus cycles",
// built out of a handful of addressing-mode helpers (immediate/absolute/implied/branch). Adding
// more of the ISA later means adding a helper (if the addressing mode is new) and a map entry
// (for the opcode) -- not touching the cycle-stepping engine itself.
//
// Cycle-accurate in the sense that matters here: one call to nextBusCycle()/completeBusCycle()
// == one CPU_PHI2 cycle, with the same read/write and addressing-mode cycle counts a real 6502
// spends (see http://www.6502.org/tutorials/6502opcodes.html for the reference timings).
//
// Simplifications, to be revisited as more of the ISA/realism gets added:
//  - No interrupts (IRQ/NMI/BRK); `sp` exists only for TXS/TSX -- no real stack (JSR/RTS/
//    PHA/PLA/...) yet, and no flags beyond Z/N/C.
//  - Reset is NOT modeled as a real 65C02 reset sequence (dummy cycles + vector fetch from
//    $FFFC/$FFFD) -- `pc` is just set directly to a starting address by the test.
//  - Branch timing doesn't add the extra cycle for a page-crossing branch.
//  - Only zero-page, absolute, immediate, and implied addressing exist so far (no indexed or
//    indirect modes).
class Cpu6502(startPc: Int) {
  var pc: Int = startPc & 0xFFFF
  var a, x, y, sp: Int = 0
  var zero, negative, carry: Boolean = false

  /** What the bus should do on the next cycle. */
  case class BusCycle(addr: Int, isWrite: Boolean, writeData: Int = 0)

  private sealed trait Step
  private case class Read(addr: () => Int, onData: Int => Unit) extends Step
  private case class Write(addr: () => Int, data: () => Int) extends Step

  private var queue: List[Step] = Nil
  private var opLo, opHi: Int = 0 // operand-fetch latches, reused by every absolute-mode opcode

  private def enqueue(steps: Step*): Unit = queue = queue ++ steps

  private def setZN(v: Int): Unit = { zero = (v & 0xFF) == 0; negative = (v & 0x80) != 0 }
  private def compare(reg: Int, m: Int): Unit = {
    carry = reg >= m
    setZN((reg - m) & 0xFF)
  }

  private def fetchOperandAbs(onAddr: Int => Unit): Unit = enqueue(
    Read(() => pc, b => { opLo = b; pc = (pc + 1) & 0xFFFF }),
    Read(() => pc, b => { opHi = b; pc = (pc + 1) & 0xFFFF; onAddr((opHi << 8) | opLo) })
  )

  private def absReadInto(setReg: Int => Unit): Unit =
    fetchOperandAbs(addr => enqueue(Read(() => addr, setReg)))

  private def absWriteFrom(getReg: () => Int): Unit =
    fetchOperandAbs(addr => enqueue(Write(() => addr, getReg)))

  private def fetchOperandZp(onAddr: Int => Unit): Unit = enqueue(
    Read(() => pc, b => { pc = (pc + 1) & 0xFFFF; onAddr(b) })
  )

  private def zpReadInto(setReg: Int => Unit): Unit =
    fetchOperandZp(addr => enqueue(Read(() => addr, setReg)))

  private def zpWriteFrom(getReg: () => Int): Unit =
    fetchOperandZp(addr => enqueue(Write(() => addr, getReg)))

  private def immediate(onData: Int => Unit): Unit = enqueue(
    Read(() => pc, b => { pc = (pc + 1) & 0xFFFF; onData(b) })
  )

  // 6502/65C02 implied-mode ops still burn a 2nd bus cycle re-reading (and discarding) the byte
  // at PC, without advancing it -- matches real bus timing, not just "1 cycle instructions".
  private def implied(op: () => Unit): Unit = enqueue(Read(() => pc, _ => op()))

  private def branch(taken: => Boolean): Unit = enqueue(
    Read(() => pc, offsetByte => {
      pc = (pc + 1) & 0xFFFF
      if (taken) {
        val offset = if (offsetByte >= 0x80) offsetByte - 0x100 else offsetByte
        // One more (dummy) bus cycle, as a real 6502 spends recomputing PCL -- then apply it.
        enqueue(Read(() => pc, _ => { pc = (pc + offset) & 0xFFFF }))
      }
    })
  )

  private def jmpAbs(): Unit = fetchOperandAbs(addr => pc = addr)

  // Opcode -> "enqueue this instruction's remaining bus cycles". Extend this table (and the
  // addressing-mode helpers above) to grow the supported ISA.
  private val opcodes: Map[Int, () => Unit] = Map(
    0xA9 -> (() => immediate(b => { a = b; setZN(a) })), // LDA #imm
    0xA5 -> (() => zpReadInto(b => { a = b; setZN(a) })), // LDA zp
    0xAD -> (() => absReadInto(b => { a = b; setZN(a) })), // LDA abs
    0x85 -> (() => zpWriteFrom(() => a)), // STA zp
    0x8D -> (() => absWriteFrom(() => a)), // STA abs
    0xA2 -> (() => immediate(b => { x = b; setZN(x) })), // LDX #imm
    0xA6 -> (() => zpReadInto(b => { x = b; setZN(x) })), // LDX zp
    0xAE -> (() => absReadInto(b => { x = b; setZN(x) })), // LDX abs
    0x86 -> (() => zpWriteFrom(() => x)), // STX zp
    0x8E -> (() => absWriteFrom(() => x)), // STX abs
    0xA0 -> (() => immediate(b => { y = b; setZN(y) })), // LDY #imm
    0xA4 -> (() => zpReadInto(b => { y = b; setZN(y) })), // LDY zp
    0xAC -> (() => absReadInto(b => { y = b; setZN(y) })), // LDY abs
    0x84 -> (() => zpWriteFrom(() => y)), // STY zp
    0x8C -> (() => absWriteFrom(() => y)), // STY abs
    0xE8 -> (() => implied(() => { x = (x + 1) & 0xFF; setZN(x) })), // INX
    0xCA -> (() => implied(() => { x = (x - 1) & 0xFF; setZN(x) })), // DEX
    0xC8 -> (() => implied(() => { y = (y + 1) & 0xFF; setZN(y) })), // INY
    0x88 -> (() => implied(() => { y = (y - 1) & 0xFF; setZN(y) })), // DEY
    0x9A -> (() => implied(() => { sp = x })), // TXS (no flags affected)
    0xBA -> (() => implied(() => { x = sp; setZN(x) })), // TSX
    0x29 -> (() => immediate(b => { a = a & b; setZN(a) })), // AND #imm
    0x25 -> (() => zpReadInto(b => { a = a & b; setZN(a) })), // AND zp
    0x2D -> (() => absReadInto(b => { a = a & b; setZN(a) })), // AND abs
    0xC9 -> (() => immediate(b => compare(a, b))), // CMP #imm
    0xC5 -> (() => zpReadInto(b => compare(a, b))), // CMP zp
    0xCD -> (() => absReadInto(b => compare(a, b))), // CMP abs
    0xE0 -> (() => immediate(b => compare(x, b))), // CPX #imm
    0xE4 -> (() => zpReadInto(b => compare(x, b))), // CPX zp
    0xC0 -> (() => immediate(b => compare(y, b))), // CPY #imm
    0xC4 -> (() => zpReadInto(b => compare(y, b))), // CPY zp
    0xD0 -> (() => branch(!zero)), // BNE rel
    0xF0 -> (() => branch(zero)), // BEQ rel
    0x4C -> (() => jmpAbs()), // JMP abs
    0xEA -> (() => implied(() => ())) // NOP
  )

  /** What to drive on the bus this cycle. Call once per PHI2 cycle, before the HIGH phase. */
  def nextBusCycle(): BusCycle = {
    if (queue.isEmpty) {
      // Between instructions: this cycle is always an opcode fetch.
      BusCycle(pc, isWrite = false)
    } else queue.head match {
      case Read(addr, _)     => BusCycle(addr(), isWrite = false)
      case Write(addr, data) => BusCycle(addr(), isWrite = true, writeData = data())
    }
  }

  /** Feed back the result of the cycle just requested (the byte read, or ignored for a write).
    * Call once per PHI2 cycle, after the HIGH phase (once the data is valid / the write landed). */
  def completeBusCycle(readData: Int): Unit = {
    if (queue.isEmpty) {
      // That was the opcode fetch.
      val opcodePc = pc
      pc = (pc + 1) & 0xFFFF
      opcodes.getOrElse(readData & 0xFF,
        throw new IllegalStateException(
          f"Cpu6502: unimplemented opcode 0x${readData & 0xFF}%02X at pc=0x$opcodePc%04X")
      ).apply()
    } else {
      queue.head match {
        case Read(_, onData) => onData(readData)
        case Write(_, _)     => // nothing to latch back on a write
      }
      queue = queue.tail
    }
  }
}
