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
// 65C02-specific instructions are added here as firmware needs them rather than left out: a
// missing opcode silently constrains what the firmware is allowed to be written in, which is the
// wrong way round (BRA and STZ were added for exactly that reason -- firmware/w65c02/bootloader.s
// had been written around their absence).
//
// BRA and STZ needed no guesswork: BRA is the existing taken-branch timing, and STZ's four
// addressing modes are STA's with a constant source. JMP (abs) needed a little -- see
// jmpIndirect, which separates what the datasheet states (six cycles, and the page-increment
// fix) from what is inferred from the part's documented behaviour elsewhere (which address the
// extra cycle re-reads). monitor.s still uses a patched JSR/RTS trampoline for its "G" command,
// but that is because the 6502 has no JSR (indirect) at all, not because of this model.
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
  // byte the processor spends an extra cycle before the real access -- and WHAT IT READS during
  // that cycle is part-specific. Per Table 7-1 of the W65C02S datasheet ("Indexed addressing
  // across page boundary"), the NMOS 6502 does an "extra read of invalid address" (the
  // un-carried address) where the W65C02S does an "extra read of last instruction byte". This
  // models the W65C02S, which is what the board has.
  //
  // That distinction is not cosmetic: the un-carried address can land anywhere, where the last
  // instruction byte is always in the code stream and inert. The model used to do the NMOS thing,
  // which could have masked or invented a memory access in any test that crossed a page -- and
  // back when the I/O registers were in zero page, an access with real side effects.
  //
  // Reads only pay the penalty cycle when a crossing actually occurs; writes always pay it (the
  // CPU can't undo a write, so it can't skip the safety cycle).
  private def fetchOperandAbsIndexed(index: () => Int)(onAddrs: (Int, Int, Boolean) => Unit): Unit =
    enqueue(
      Read(() => pc, b => { opLo = b; pc = (pc + 1) & 0xFFFF }),
      Read(() => pc, b => {
        opHi = b; pc = (pc + 1) & 0xFFFF
        val lastInstructionByte = (pc - 1) & 0xFFFF // the AAH operand byte just fetched
        val sum = opLo + index()
        val crossed = sum > 0xFF
        val effectiveAddr = (((opHi + (if (crossed) 1 else 0)) & 0xFF) << 8) | (sum & 0xFF)
        onAddrs(lastInstructionByte, effectiveAddr, crossed)
      })
    )

  private def absXReadInto(setReg: Int => Unit): Unit =
    fetchOperandAbsIndexed(() => x) { (penaltyAddr, addr, crossed) =>
      if (crossed) enqueue(Read(() => penaltyAddr, _ => ()), Read(() => addr, setReg))
      else enqueue(Read(() => addr, setReg))
    }

  private def absYReadInto(setReg: Int => Unit): Unit =
    fetchOperandAbsIndexed(() => y) { (penaltyAddr, addr, crossed) =>
      if (crossed) enqueue(Read(() => penaltyAddr, _ => ()), Read(() => addr, setReg))
      else enqueue(Read(() => addr, setReg))
    }

  private def absXWriteFrom(getReg: () => Int): Unit =
    fetchOperandAbsIndexed(() => x) { (penaltyAddr, addr, _) =>
      enqueue(Read(() => penaltyAddr, _ => ()), Write(() => addr, getReg))
    }

  private def absYWriteFrom(getReg: () => Int): Unit =
    fetchOperandAbsIndexed(() => y) { (penaltyAddr, addr, _) =>
      enqueue(Read(() => penaltyAddr, _ => ()), Write(() => addr, getReg))
    }

  // (zp),Y: fetch a zero-page operand, dereference it as a 16-bit pointer (low byte, then high
  // byte), add Y to the low byte -- same page-crossing penalty cycle as absolute,X/Y above, one
  // cycle later (an extra cycle to dereference the pointer), but NOT at the same address.
  //
  // Here the penalty cycle re-reads the pointer's high byte in zero page (zp+1), not an
  // instruction byte. The datasheet's Table 7-1 phrase ("extra read of last instruction byte")
  // was written for the absolute-indexed modes, where the last address driven happens to BE the
  // last instruction byte; for this mode those diverge, and the address that gets re-driven is
  // zp+1. Corroborated against the w65c02s Rust crate, whose bus traffic is verified against
  // real hardware via the 65test suite, and which agrees with the datasheet exactly on the
  // absolute-indexed case above.
  //
  // This is the only dummy read in the whole model that lands in ZERO PAGE. Together with zp,X's
  // dummy read of its un-indexed base, it is the entire reason this board's I/O registers were
  // moved out of zero page to $0F00 (see W65C02GlueTop's header): with a read-with-side-effect
  // register like UART data down there, whether a spurious read was harmless depended on which
  // register happened to sit next to a pointer or an index base. Now no spurious read can reach a
  // register at all, and the two zero-page ones can only touch RAM.
  private def fetchOperandIndY(onAddrs: (Int, Int, Boolean) => Unit): Unit =
    fetchOperandZp(zpAddr => enqueue(
      Read(() => zpAddr, b => { ptrLo = b }),
      Read(() => (zpAddr + 1) & 0xFF, b => {
        ptrHi = b
        val pointerHighByte = (zpAddr + 1) & 0xFF // what the penalty cycle re-reads
        val sum = ptrLo + y
        val crossed = sum > 0xFF
        val effectiveAddr = (((ptrHi + (if (crossed) 1 else 0)) & 0xFF) << 8) | (sum & 0xFF)
        onAddrs(pointerHighByte, effectiveAddr, crossed)
      })
    ))

  private def indYReadInto(setReg: Int => Unit): Unit =
    fetchOperandIndY { (penaltyAddr, addr, crossed) =>
      if (crossed) enqueue(Read(() => penaltyAddr, _ => ()), Read(() => addr, setReg))
      else enqueue(Read(() => addr, setReg))
    }

  private def indYWriteFrom(getReg: () => Int): Unit =
    fetchOperandIndY { (penaltyAddr, addr, _) =>
      enqueue(Read(() => penaltyAddr, _ => ()), Write(() => addr, getReg))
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

  // A taken branch burns one cycle, plus a second one if the target is on a different page than
  // the instruction that follows the branch. Both are reads of that following PC -- NOT of the
  // branch target, and not of the "un-carried" target an NMOS 6502 would read. The target's
  // first appearance on the bus is the next instruction's own opcode fetch.
  //
  // The datasheet is silent on this one (it documents the indexed-addressing penalty cycle in
  // Table 7-1, not the branch one); this follows the w65c02s Rust crate, whose bus traffic is
  // hardware-verified against the 65test suite. It matters beyond pedantry here: this model
  // previously drove the TARGET address during the branch's last cycle, which made the target
  // window's decode (and therefore SRAM_CE#/FLASH_CE# and Phi2Gen's stretch) happen a cycle
  // earlier than real hardware -- so SimMemory could have been enforcing Flash access timing
  // against a cycle that is really a code-stream read.
  private def branch(taken: => Boolean): Unit = enqueue(
    Read(() => pc, offsetByte => {
      val pcAfterFetch = (pc + 1) & 0xFFFF
      pc = pcAfterFetch
      if (taken) {
        val offset = if (offsetByte >= 0x80) offsetByte - 0x100 else offsetByte
        val targetPc = (pcAfterFetch + offset) & 0xFFFF
        val crossed = (pcAfterFetch & 0xFF00) != (targetPc & 0xFF00)
        if (crossed) {
          enqueue(
            Read(() => pcAfterFetch, _ => ()),
            Read(() => pcAfterFetch, _ => { pc = targetPc })
          )
        } else {
          enqueue(Read(() => pcAfterFetch, _ => { pc = targetPc }))
        }
      }
    })
  )

  private def jmpAbs(): Unit = fetchOperandAbs(addr => pc = addr)

  // JMP (a): SIX cycles on the W65C02S against five on the NMOS part (Table 4-1 of the
  // datasheet), because the W65C02S fixed the NMOS bug where an operand of $xxFF read the
  // vector's high byte from $xx00 instead of the next page -- Table 7-1: "Jump indirect, operand
  // = XXFF ... Page address increments, one additional cycle". The count is unconditional:
  // Table 4-1 gives Absolute Indirect a flat 6 with none of the page-boundary footnotes the
  // indexed modes carry.
  //
  // What the extra cycle READS is not in that datasheet -- it has no cycle-by-cycle operation
  // table (only Tables 3-2, 4-1, 5-1, 6-1/2/3 and 7-1). It is modelled as a re-read of the last
  // instruction byte (the AAH operand), following Table 7-1's idiom for this part's other extra
  // cycle, and that now has independent corroboration: the w65c02s Rust crate -- bus-verified
  // against real hardware via the 65test suite -- emits exactly this sequence, a spurious read
  // at the post-increment PC (the AAH operand's address) between the operand fetches and the two
  // pointer reads.
  private def jmpIndirect(): Unit = fetchOperandAbs(ia => {
    val lastInstructionByte = (pc - 1) & 0xFFFF
    enqueue(
      Read(() => lastInstructionByte, _ => ()),
      Read(() => ia, b => { ptrLo = b }),
      // Full 16-bit increment: this is the W65C02S's fix. An NMOS 6502 would read ($xx00) here.
      Read(() => (ia + 1) & 0xFFFF, b => { pc = ((b << 8) | ptrLo) & 0xFFFF })
    )
  })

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
    // STZ: 65C02-only, and the same four write addressing modes as STA with a constant source,
    // so it inherits their exact cycle counts (3/4/4/5 -- abs,X pays the unconditional write
    // penalty cycle, same as STA abs,X).
    0x64 -> (() => zpWriteFrom(() => 0)), // STZ zp
    0x9C -> (() => absWriteFrom(() => 0)), // STZ abs
    0x74 -> (() => zpXWriteFrom(() => 0)), // STZ zp,X
    0x9E -> (() => absXWriteFrom(() => 0)), // STZ abs,X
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
    // BRA: 65C02-only, and simply a branch whose condition is always true -- so it is always the
    // taken-branch timing, 3 cycles, or 4 when the target is on a different page.
    0x80 -> (() => branch(true)), // BRA rel
    0x4C -> (() => jmpAbs()), // JMP abs
    0x6C -> (() => jmpIndirect()), // JMP (abs) -- 65C02 timing/behaviour, see jmpIndirect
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
