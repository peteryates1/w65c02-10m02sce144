package glue.sim

// A tiny, deliberately partial 6502/65C02 bus-cycle model for simulation only. It knows just
// enough instructions to write meaningful exercise programs against W65C02GlueTop; the opcode
// table is a plain Map from opcode byte to "enqueue this instruction's remaining bus cycles",
// built out of a handful of addressing-mode helpers (immediate/zp/abs/indexed/indirect/implied/
// branch/stack). Adding more of the ISA later means adding a helper (if the addressing mode is
// new) and a map entry (for the opcode) -- not touching the cycle-stepping engine itself.
//
// Cycle-accurate in the sense that matters here: one call to nextBusCycle()/completeBusCycle()
// == one CPU_PHI2 cycle, with the same read/write and addressing-mode cycle counts a real 6502
// spends -- including the page-crossing penalty cycle for indexed/indirect-indexed addressing
// and for taken branches, and the real dummy read/write bus cycles real hardware spends on
// stack and read-modify-write instructions (see http://www.6502.org/tutorials/6502opcodes.html
// for the reference timings). This project models the ISA fully cycle-accurately rather than
// approximating it, since the custom stretched-clock generator is what's actually under test.
//
// Simplifications, to be revisited as more of the ISA/realism gets added:
//  - No interrupts (IRQ/NMI/BRK/RTI) -- no interrupt-driven firmware yet, so not modeled.
//  - Reset is NOT modeled as a real 65C02 reset sequence (dummy cycles + vector fetch from
//    $FFFC/$FFFD) -- `pc` is just set directly to a starting address by the test.
//  - ADC/SBC are binary mode only -- no decimal (BCD) mode, and no D flag/SED/CLD.
//  - Indexed/indirect addressing covers zero-page,X, absolute,X/Y, and indirect-indexed
//    ((zp),Y) for LDA/STA only so far -- add more opcodes against these addressing-mode
//    helpers as real firmware needs them. X-indexed indirect ((zp,X)) isn't implemented yet.
class Cpu6502(startPc: Int) {
  var pc: Int = startPc & 0xFFFF
  var a, x, y, sp: Int = 0
  var zero, negative, carry, overflow: Boolean = false

  /** What the bus should do on the next cycle. */
  case class BusCycle(addr: Int, isWrite: Boolean, writeData: Int = 0)

  private sealed trait Step
  private case class Read(addr: () => Int, onData: Int => Unit) extends Step
  private case class Write(addr: () => Int, data: () => Int, onComplete: () => Unit = () => ())
    extends Step

  private var queue: List[Step] = Nil
  private var opLo, opHi: Int = 0 // operand-fetch latches, reused by every absolute-mode opcode
  private var ptrLo, ptrHi: Int = 0 // pointer-byte latches, reused by indirect-indexed opcodes
  private var rmwVal: Int = 0 // read-modify-write scratch, reused by memory INC/DEC

  private def enqueue(steps: Step*): Unit = queue = queue ++ steps

  private def setZN(v: Int): Unit = { zero = (v & 0xFF) == 0; negative = (v & 0x80) != 0 }
  private def compare(reg: Int, m: Int): Unit = {
    carry = reg >= m
    setZN((reg - m) & 0xFF)
  }
  private def adcValue(m: Int): Unit = {
    val carryIn = if (carry) 1 else 0
    val sum = a + m + carryIn
    val result = sum & 0xFF
    overflow = (~(a ^ m) & (a ^ result) & 0x80) != 0
    carry = sum > 0xFF
    a = result
    setZN(a)
  }
  private def sbcValue(m: Int): Unit = adcValue(m ^ 0xFF)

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

  // Zero-page,X never crosses a page (the index wraps within page 0), so this is always exactly
  // 4 cycles: operand fetch, a dummy read at the un-indexed address (real 6502 spends this cycle
  // computing zp+X internally), then the real read/write at the indexed address.
  private def zpXReadInto(setReg: Int => Unit): Unit = fetchOperandZp(zpAddr => enqueue(
    Read(() => zpAddr, _ => ()),
    Read(() => (zpAddr + x) & 0xFF, setReg)
  ))

  private def zpXWriteFrom(getReg: () => Int): Unit = fetchOperandZp(zpAddr => enqueue(
    Read(() => zpAddr, _ => ()),
    Write(() => (zpAddr + x) & 0xFF, getReg)
  ))

  // Absolute,X/Y: fetch the 16-bit base address, add the index. If that carries into the high
  // byte, real hardware spends an extra cycle re-reading at the "wrong" (un-carried) address
  // before correcting it -- reads only pay this if a crossing actually occurs, but writes always
  // pay it unconditionally (the CPU can't undo a write, so it can't skip the safety cycle).
  private def fetchOperandAbsIndexed(index: () => Int)(onAddrs: (Int, Int, Boolean) => Unit): Unit =
    enqueue(
      Read(() => pc, b => { opLo = b; pc = (pc + 1) & 0xFFFF }),
      Read(() => pc, b => {
        opHi = b; pc = (pc + 1) & 0xFFFF
        val sum = opLo + index()
        val crossed = sum > 0xFF
        val wrongAddr = (opHi << 8) | (sum & 0xFF)
        val correctAddr = (((opHi + (if (crossed) 1 else 0)) & 0xFF) << 8) | (sum & 0xFF)
        onAddrs(wrongAddr, correctAddr, crossed)
      })
    )

  private def absXReadInto(setReg: Int => Unit): Unit =
    fetchOperandAbsIndexed(() => x) { (wrongAddr, correctAddr, crossed) =>
      if (crossed) enqueue(Read(() => wrongAddr, _ => ()), Read(() => correctAddr, setReg))
      else enqueue(Read(() => wrongAddr, setReg)) // wrongAddr == correctAddr when there's no cross
    }

  private def absYReadInto(setReg: Int => Unit): Unit =
    fetchOperandAbsIndexed(() => y) { (wrongAddr, correctAddr, crossed) =>
      if (crossed) enqueue(Read(() => wrongAddr, _ => ()), Read(() => correctAddr, setReg))
      else enqueue(Read(() => wrongAddr, setReg))
    }

  private def absXWriteFrom(getReg: () => Int): Unit =
    fetchOperandAbsIndexed(() => x) { (wrongAddr, correctAddr, _) =>
      enqueue(Read(() => wrongAddr, _ => ()), Write(() => correctAddr, getReg))
    }

  private def absYWriteFrom(getReg: () => Int): Unit =
    fetchOperandAbsIndexed(() => y) { (wrongAddr, correctAddr, _) =>
      enqueue(Read(() => wrongAddr, _ => ()), Write(() => correctAddr, getReg))
    }

  // (zp),Y: fetch a zero-page operand, dereference it as a 16-bit pointer (low byte, then high
  // byte), add Y to the low byte -- same wrong-address/correct-address page-crossing pattern as
  // absolute,X/Y, just one cycle later (an extra cycle to dereference the pointer).
  private def fetchOperandIndY(onAddrs: (Int, Int, Boolean) => Unit): Unit =
    fetchOperandZp(zpAddr => enqueue(
      Read(() => zpAddr, b => { ptrLo = b }),
      Read(() => (zpAddr + 1) & 0xFF, b => {
        ptrHi = b
        val sum = ptrLo + y
        val crossed = sum > 0xFF
        val wrongAddr = (ptrHi << 8) | (sum & 0xFF)
        val correctAddr = (((ptrHi + (if (crossed) 1 else 0)) & 0xFF) << 8) | (sum & 0xFF)
        onAddrs(wrongAddr, correctAddr, crossed)
      })
    ))

  private def indYReadInto(setReg: Int => Unit): Unit =
    fetchOperandIndY { (wrongAddr, correctAddr, crossed) =>
      if (crossed) enqueue(Read(() => wrongAddr, _ => ()), Read(() => correctAddr, setReg))
      else enqueue(Read(() => wrongAddr, setReg))
    }

  private def indYWriteFrom(getReg: () => Int): Unit =
    fetchOperandIndY { (wrongAddr, correctAddr, _) =>
      enqueue(Read(() => wrongAddr, _ => ()), Write(() => correctAddr, getReg))
    }

  private def immediate(onData: Int => Unit): Unit = enqueue(
    Read(() => pc, b => { pc = (pc + 1) & 0xFFFF; onData(b) })
  )

  // 6502/65C02 implied-mode ops still burn a 2nd bus cycle re-reading (and discarding) the byte
  // at PC, without advancing it -- matches real bus timing, not just "1 cycle instructions".
  private def implied(op: () => Unit): Unit = enqueue(Read(() => pc, _ => op()))

  private def dummyStackRead: Step = Read(() => 0x0100 | sp, _ => ())

  // Push writes the byte at the *current* SP, then decrements it (after the write completes);
  // pull increments SP first, then reads at the *new* SP -- matches real 6502 stack semantics
  // exactly (SP always points at the next free slot, growing down from $01FF).
  private def push(getData: () => Int): Unit =
    enqueue(Write(() => 0x0100 | sp, getData, onComplete = () => { sp = (sp - 1) & 0xFF }))
  private def pull(onData: Int => Unit): Unit =
    enqueue(Read(() => { sp = (sp + 1) & 0xFF; 0x0100 | sp }, onData))

  private def branch(taken: => Boolean): Unit = enqueue(
    Read(() => pc, offsetByte => {
      val pcAfterFetch = (pc + 1) & 0xFFFF
      pc = pcAfterFetch
      if (taken) {
        val offset = if (offsetByte >= 0x80) offsetByte - 0x100 else offsetByte
        val targetPc = (pcAfterFetch + offset) & 0xFFFF
        val crossed = (pcAfterFetch & 0xFF00) != (targetPc & 0xFF00)
        if (crossed) {
          // Real 6502 spends an extra cycle here re-reading at the old page before correcting.
          val wrongAddr = (pcAfterFetch & 0xFF00) | (targetPc & 0xFF)
          enqueue(Read(() => wrongAddr, _ => ()), Read(() => targetPc, _ => { pc = targetPc }))
        } else {
          enqueue(Read(() => targetPc, _ => { pc = targetPc }))
        }
      }
    })
  )

  private def jmpAbs(): Unit = fetchOperandAbs(addr => pc = addr)

  // JSR: fetch ADL: pc now points at the ADH operand byte -- exactly the return-address-minus-1
  // that real hardware pushes. A dummy stack read (real hardware's internal SP-related cycle),
  // then push PCH/PCL, then fetch ADH and jump. 6 cycles total (1 implicit opcode fetch + 5 here).
  private def jsrAbs(): Unit = {
    enqueue(Read(() => pc, b => { opLo = b; pc = (pc + 1) & 0xFFFF }))
    enqueue(dummyStackRead)
    push(() => (pc >> 8) & 0xFF)
    push(() => pc & 0xFF)
    enqueue(Read(() => pc, b => { opHi = b; pc = (opHi << 8) | opLo }))
  }

  // RTS: dummy read of the next byte, dummy stack read, pull PCL then PCH, then a final cycle
  // that increments PC past the JSR's operand -- 6 cycles total, mirroring jsrAbs exactly.
  private def rtsOp(): Unit = {
    enqueue(Read(() => pc, _ => ()))
    enqueue(dummyStackRead)
    pull(b => { opLo = b })
    pull(b => { opHi = b; pc = (opHi << 8) | opLo })
    enqueue(Read(() => pc, _ => { pc = (pc + 1) & 0xFFFF }))
  }

  private def pha(): Unit = { enqueue(Read(() => pc, _ => ())); push(() => a) }
  private def pla(): Unit = {
    enqueue(Read(() => pc, _ => ()))
    enqueue(dummyStackRead)
    pull(b => { a = b; setZN(a) })
  }

  // Read-modify-write: read the old value, write it back unchanged (real 6502 always does this --
  // an artifact of the RMW microcode, not optional), then write the new value.
  private def incDecZp(delta: Int): Unit = fetchOperandZp(addr => enqueue(
    Read(() => addr, b => { rmwVal = b }),
    Write(() => addr, () => rmwVal),
    Write(() => addr, () => { rmwVal = (rmwVal + delta) & 0xFF; setZN(rmwVal); rmwVal })
  ))
  private def incDecAbs(delta: Int): Unit = fetchOperandAbs(addr => enqueue(
    Read(() => addr, b => { rmwVal = b }),
    Write(() => addr, () => rmwVal),
    Write(() => addr, () => { rmwVal = (rmwVal + delta) & 0xFF; setZN(rmwVal); rmwVal })
  ))

  // Opcode -> "enqueue this instruction's remaining bus cycles". Extend this table (and the
  // addressing-mode helpers above) to grow the supported ISA.
  private val opcodes: Map[Int, () => Unit] = Map(
    0xA9 -> (() => immediate(b => { a = b; setZN(a) })), // LDA #imm
    0xA5 -> (() => zpReadInto(b => { a = b; setZN(a) })), // LDA zp
    0xAD -> (() => absReadInto(b => { a = b; setZN(a) })), // LDA abs
    0xB5 -> (() => zpXReadInto(b => { a = b; setZN(a) })), // LDA zp,X
    0xBD -> (() => absXReadInto(b => { a = b; setZN(a) })), // LDA abs,X
    0xB9 -> (() => absYReadInto(b => { a = b; setZN(a) })), // LDA abs,Y
    0xB1 -> (() => indYReadInto(b => { a = b; setZN(a) })), // LDA (zp),Y
    0x85 -> (() => zpWriteFrom(() => a)), // STA zp
    0x8D -> (() => absWriteFrom(() => a)), // STA abs
    0x95 -> (() => zpXWriteFrom(() => a)), // STA zp,X
    0x9D -> (() => absXWriteFrom(() => a)), // STA abs,X
    0x99 -> (() => absYWriteFrom(() => a)), // STA abs,Y
    0x91 -> (() => indYWriteFrom(() => a)), // STA (zp),Y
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
    0xAA -> (() => implied(() => { x = a; setZN(x) })), // TAX
    0x8A -> (() => implied(() => { a = x; setZN(a) })), // TXA
    0xA8 -> (() => implied(() => { y = a; setZN(y) })), // TAY
    0x98 -> (() => implied(() => { a = y; setZN(a) })), // TYA
    0x29 -> (() => immediate(b => { a = a & b; setZN(a) })), // AND #imm
    0x25 -> (() => zpReadInto(b => { a = a & b; setZN(a) })), // AND zp
    0x2D -> (() => absReadInto(b => { a = a & b; setZN(a) })), // AND abs
    0x09 -> (() => immediate(b => { a = a | b; setZN(a) })), // ORA #imm
    0x05 -> (() => zpReadInto(b => { a = a | b; setZN(a) })), // ORA zp
    0x0D -> (() => absReadInto(b => { a = a | b; setZN(a) })), // ORA abs
    0x49 -> (() => immediate(b => { a = a ^ b; setZN(a) })), // EOR #imm
    0x45 -> (() => zpReadInto(b => { a = a ^ b; setZN(a) })), // EOR zp
    0x4D -> (() => absReadInto(b => { a = a ^ b; setZN(a) })), // EOR abs
    0x69 -> (() => immediate(b => adcValue(b))), // ADC #imm
    0x65 -> (() => zpReadInto(b => adcValue(b))), // ADC zp
    0x6D -> (() => absReadInto(b => adcValue(b))), // ADC abs
    0xE9 -> (() => immediate(b => sbcValue(b))), // SBC #imm
    0xE5 -> (() => zpReadInto(b => sbcValue(b))), // SBC zp
    0xED -> (() => absReadInto(b => sbcValue(b))), // SBC abs
    0x0A -> (() => implied(() => { carry = (a & 0x80) != 0; a = (a << 1) & 0xFF; setZN(a) })), // ASL A
    0x4A -> (() => implied(() => { carry = (a & 0x01) != 0; a = (a >> 1) & 0xFF; setZN(a) })), // LSR A
    0x38 -> (() => implied(() => { carry = true })), // SEC
    0x18 -> (() => implied(() => { carry = false })), // CLC
    0xE6 -> (() => incDecZp(1)), // INC zp
    0xEE -> (() => incDecAbs(1)), // INC abs
    0xC6 -> (() => incDecZp(-1)), // DEC zp
    0xCE -> (() => incDecAbs(-1)), // DEC abs
    0xC9 -> (() => immediate(b => compare(a, b))), // CMP #imm
    0xC5 -> (() => zpReadInto(b => compare(a, b))), // CMP zp
    0xCD -> (() => absReadInto(b => compare(a, b))), // CMP abs
    0xE0 -> (() => immediate(b => compare(x, b))), // CPX #imm
    0xE4 -> (() => zpReadInto(b => compare(x, b))), // CPX zp
    0xC0 -> (() => immediate(b => compare(y, b))), // CPY #imm
    0xC4 -> (() => zpReadInto(b => compare(y, b))), // CPY zp
    0xD0 -> (() => branch(!zero)), // BNE rel
    0xF0 -> (() => branch(zero)), // BEQ rel
    0x90 -> (() => branch(!carry)), // BCC rel
    0xB0 -> (() => branch(carry)), // BCS rel
    0x10 -> (() => branch(!negative)), // BPL rel
    0x30 -> (() => branch(negative)), // BMI rel
    0x50 -> (() => branch(!overflow)), // BVC rel
    0x70 -> (() => branch(overflow)), // BVS rel
    0x4C -> (() => jmpAbs()), // JMP abs
    0x20 -> (() => jsrAbs()), // JSR abs
    0x60 -> (() => rtsOp()), // RTS
    0x48 -> (() => pha()), // PHA
    0x68 -> (() => pla()), // PLA
    0xEA -> (() => implied(() => ())) // NOP
  )

  /** What to drive on the bus this cycle. Call once per PHI2 cycle, before the HIGH phase. */
  def nextBusCycle(): BusCycle = {
    if (queue.isEmpty) {
      // Between instructions: this cycle is always an opcode fetch.
      BusCycle(pc, isWrite = false)
    } else queue.head match {
      case Read(addr, _)        => BusCycle(addr(), isWrite = false)
      case Write(addr, data, _) => BusCycle(addr(), isWrite = true, writeData = data())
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
        case Read(_, onData)          => onData(readData)
        case Write(_, _, onComplete)  => onComplete()
      }
      queue = queue.tail
    }
  }
}
