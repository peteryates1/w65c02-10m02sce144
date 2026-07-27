package glue

import spinal.core._

// 16-window page table mapping the CPU's top address nibble (A15-12) to a 4K bank in SRAM or
// Flash. Window 0 ($0000-$0FFF) is hardwired to {SRAM, bank 0} -- it holds the zero page, the
// stack, and this table's own registers, so it can never be remapped without stranding all
// three. Windows 1-15 are real registers, exposed on the bus at $00F0+N by the caller (window
// 1 -> $00F1, window 15 -> $00FF; $00F0 itself is not backed by this table -- it's a separate
// Flash bank-override register implemented in W65C02GlueTop, not part of this 16-window table).
// Entry format:
//   bit 7   : memory select (0 = SRAM, 1 = Flash)
//   bit 6-0 : bank number (0-127), drives the shared PAGE[6:0] bus
// Reset default is an identity map: windows 1-7 -> SRAM banks 1-7, windows 8-15 -> Flash banks
// 8-15 -- together with window 0's hardwired SRAM bank 0, that gives bottom-32K-RAM /
// top-32K-Flash at power-on, so the CPU can find a sane reset vector in Flash at $FFFC/$FFFD
// before software has touched the table.
//
// Precondition (enforced by the caller, not by this component): wrIndex must be 1-15 whenever
// wrEn is high, and rdIndex must be 1-15 whenever rdData is actually being used.
class PageTable extends Component {
  val io = new Bundle {
    val pageSel = in  UInt (4 bits) // CPU_A[15:12] for the CURRENT access, 0-15
    val entry   = out Bits (8 bits) // resolved entry for pageSel

    val wrEn    = in  Bool()
    val wrIndex = in  UInt (4 bits) // 1-15
    val wrData  = in  Bits (8 bits)

    val rdIndex = in  UInt (4 bits) // 1-15
    val rdData  = out Bits (8 bits)
  }

  // regs(0) is unused padding (window 0 is hardwired below, never sourced from here);
  // regs(1)-regs(15) back windows 1-15. Values computed as plain Scala Ints (not via the `##`
  // hardware concatenation operator) so the Verilog backend can fold them into register reset
  // literals: {memSel, bank} = n for SRAM (bit 7 = 0), or 0x80 | n for Flash (bit 7 = 1).
  val resetVals = (0 to 15).map { n =>
    val v: Int = if (n == 0) 0 else if (n <= 7) n else 0x80 | n
    B(v, 8 bits)
  }
  val regs = Vec(resetVals.map(v => Reg(Bits(8 bits)) init (v)))

  when(io.wrEn) {
    regs(io.wrIndex) := io.wrData
  }

  io.entry  := (io.pageSel === U(0, 4 bits)) ? B(0, 8 bits) | regs(io.pageSel)
  io.rdData := regs(io.rdIndex)
}
