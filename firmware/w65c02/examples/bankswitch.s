; Same exercise as W65C02RunCodeSpec's hand-assembled BankSwitchProgram, but built through the
; real cc65 toolchain (ca65/ld65) instead of hand-encoded opcode bytes -- proves the toolchain
; integration itself (config, crt0, linking) produces something Cpu6502 can actually run.
;
; Writes to window 1 while it's {SRAM, bank 1}, re-points window 1's page register at bank 25,
; then confirms the next access to the same CPU address lands in bank 25 instead.

.export _start

.segment "CODE"
_start:
    LDA #$42
    STA $1000       ; window 1 is still {SRAM, bank 1} here
    LDA #$19        ; {SRAM, bank 25} -- see PageTable's entry format
    STA $00F1       ; re-point window 1's page register at bank 25
    LDA $1000       ; now reads from SRAM bank 25, not bank 1
    STA $1001       ; write it back out, still under the bank-25 mapping
loop:
    JMP loop        ; spin -- no HALT on a 6502, this is the "done" marker
