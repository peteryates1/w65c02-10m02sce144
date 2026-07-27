package glue.boards

import glue.sim.{Cpu6502, SimMemory, SimSystem}
import org.scalatest.funsuite.AnyFunSuite
import spinal.core.sim._

// Runs a small hand-assembled 6502 program through Cpu6502 against a real W65C02GlueTop,
// exercising the whole stack together: instruction fetch/execute, the SRAM/Flash chip-select
// decode, and a live page-table remap actually redirecting where a window's reads/writes land.
//
// Program (starts at $8000, which defaults to SRAM bank 8 -- see PageTable's reset map):
//   $8000  A9 42        LDA #$42
//   $8002  8D 00 10     STA $1000       ; window 1 is still {SRAM, bank 1} here
//   $8005  A9 19        LDA #$19        ; {SRAM, bank 25} -- see PageTable's entry format
//   $8007  8D F1 00     STA $00F1       ; re-point window 1's page register at bank 25
//   $800A  AD 00 10     LDA $1000       ; now reads from SRAM bank 25, not bank 1
//   $800D  8D 01 10     STA $1001       ; write it back out, still under the bank-25 mapping
//   $8010  4C 10 80     JMP $8010       ; spin (no HALT on a 6502 -- this is the "done" marker)
object BankSwitchProgram {
  val startAddr = 0x8000
  val bytes: Seq[Int] = Seq(
    0xA9, 0x42, // LDA #$42
    0x8D, 0x00, 0x10, // STA $1000
    0xA9, 0x19, // LDA #$19
    0x8D, 0xF1, 0x00, // STA $00F1
    0xAD, 0x00, 0x10, // LDA $1000
    0x8D, 0x01, 0x10, // STA $1001
    0x4C, 0x10, 0x80 // JMP $8010
  )
  // 2+4+2+4+4+4 cycles to fall through into the JMP spin loop, plus margin for a couple of
  // JMP iterations (3 cycles each) so the test isn't racing the exact instruction boundary.
  val cyclesToSettle = 20 + 3 * 4
}

class W65C02RunCodeSpec extends AnyFunSuite {

  test("bank-switching window 1 via its page register redirects subsequent SRAM accesses") {
    SimConfig.compile(new W65C02GlueTestHarness).doSim(seed = 1) { dut =>
      val mem = new SimMemory
      // Program lives in SRAM bank 8 (physAddr(8, $8000) == 0x8000, i.e. bank*4096 + offset) --
      // window 8 defaults to {SRAM, bank 8} now (only window 15 defaults to Flash).
      for ((b, i) <- BankSwitchProgram.bytes.zipWithIndex) {
        mem.sram(mem.physAddr(page = 8, cpuA = BankSwitchProgram.startAddr + i)) = b
      }
      // Sentinel in bank 1 (window 1's default mapping): must NOT be what ends up read back
      // after the remap, or the remap didn't actually take effect.
      mem.sram(mem.physAddr(page = 1, cpuA = 0x1000)) = 0xAA
      // Sentinel in bank 25 (where window 1 gets remapped to): this is what a correct remap
      // should make $1000 read.
      mem.sram(mem.physAddr(page = 25, cpuA = 0x1000)) = 0x55

      val cpu = new Cpu6502(startPc = BankSwitchProgram.startAddr)
      val sys = new SimSystem(dut, cpu, mem)
      sys.startClock()
      sys.run(BankSwitchProgram.cyclesToSettle)

      assert(mem.sram(mem.physAddr(page = 1, cpuA = 0x1000)) == 0x42,
        "STA $1000 should have landed in bank 1 (window 1's mapping at that point)")
      assert(cpu.a == 0x55,
        s"A should hold the bank-25 sentinel (0x55) after the remapped LDA $$1000, got 0x${cpu.a}%02x")
      assert(mem.sram(mem.physAddr(page = 25, cpuA = 0x1001)) == 0x55,
        "STA $1001 should have landed in bank 25 (window 1's mapping after the remap)")
      assert(cpu.pc == 0x8010, s"CPU should be spinning in the JMP loop, got pc=0x${cpu.pc}%04x")
    }
  }
}
