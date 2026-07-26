; Minimal startup for the W65C02 side of this board -- no C runtime yet (no zeropage/BSS
; init, no DATA copy-down): just set the stack pointer and jump to the program's entry point.
; Add those back in once a real cl65/C target is needed.

.export reset
.import _start

.segment "STARTUP"
reset:
    LDX #$FF
    TXS             ; SP = $01FF
    JMP _start

; NMI/IRQ are unused for now (Cpu6502 doesn't model interrupts yet) -- point them at reset
; rather than an undefined address, so an accidental interrupt fails loud (restarts) instead
; of jumping into garbage.
.segment "VECTORS"
    .word reset     ; NMI   ($FFFA-$FFFB)
    .word reset     ; RESET ($FFFC-$FFFD)
    .word reset     ; IRQ/BRK ($FFFE-$FFFF)
