; UFM boot ROM for the EPM570 board -- the 1KB image that gets compiled into the CPLD's POF and
; overlaid at $FC00-$FFFF at power-up (see W65C02GlueTop's "Boot overlay" header section and
; UfmBootRom.scala). This is what the CPU's reset vector points at on a board whose Flash is
; blank, which is what makes a virgin board self-sufficient: no second FPGA image, no
; pre-programmed Flash, just a USB cable.
;
; What it does, in order:
;   1. Listen ~130ms for the host to ask for the loader by sending 'L'. A host tool spamming 'L'
;      at power-up will always land one inside that window (a byte every 87us at 115200), and a
;      board with a perfectly good Flash image is still recoverable this way -- which a
;      blank-Flash check alone could never do.
;   2. Otherwise check Flash bank 0 for a reset vector. Read through window 1 (the designated
;      scratch window) at $1FFC/$1FFD, NOT at $FFFC: while the overlay is active the top 1KB is
;      the UFM, so the Flash's own vector isn't reachable there. Both bytes $FF means an erased
;      chip with nothing to boot -> fall into the loader anyway.
;   3. Hand over: patch the trampoline's JMP with whichever vector won, clear the overlay, jump.
;
; The loader protocol is deliberately the artifact the build already produces: w65c02.cfg links
; every firmware program as a full 4096-byte image padded to $FFFF, so the host just sends 4096
; raw bytes after the 'K' acknowledgement -- no length header, no framing, which also keeps the
; receive loop short enough to keep up (see the timing note at rxbyte).
;
; Load destination is SRAM bank 15, which the power-on default map leaves unused (windows 1-14
; are SRAM banks 1-14, window 15 is Flash bank 0). Bytes arrive through window 1 pointed at that
; bank rather than through window 15 directly, because writes into the overlay window are
; dropped while the overlay is active -- so the top 1KB of the image, vectors included, could
; not otherwise be written at all.

; ---- hardware registers (see W65C02GlueTop) ----
; The I/O block lives at $0F00-$0F1F, inside window 0 -- the one window that is hardwired and can
; never be remapped, so these are always reachable whatever the page table says. They used to be
; in zero page; W65C02GlueTop's header records why they moved.
OVERLAY = $0F03         ; bit 0 = boot overlay enabled
UARTD   = $0F00         ; UART data (read = RX, write = TX)
UARTS   = $0F01         ; UART status: bit 0 = RX ready, bit 1 = TX ready
PAGE1   = $0F11         ; page-table entry, window 1 ($1000-$1FFF)
PAGE15  = $0F1F         ; page-table entry, window 15 ($F000-$FFFF)

; ---- zero page scratch. Free to clobber: nothing else has run yet, and the image we hand over
; ---- to initialises its own zero page.
dst     = $10           ; 2 bytes, receive pointer
vec     = $12           ; 2 bytes, the reset vector we hand over to

; ---- page-table entry values: bit 7 = Flash, bits 6-0 = bank ----
FLASH0  = $80           ; {Flash, bank 0}  -- the Flash boot page
SRAM15  = $0F           ; {SRAM,  bank 15} -- spare in the default map, so safe to load into
SRAM1   = $01           ; {SRAM,  bank 1}  -- window 1's power-on default, restored on handover

WINDOW1 = $1000         ; window 1's base address
TRAMP   = $0200         ; trampoline lands here: window 0, which is always SRAM bank 0
MAGIC   = 'L'           ; host -> "give me the loader"
ACK     = 'K'           ; loader -> "send PAGES x 256 bytes"

; Both overridable from the assembler command line (ca65 -D), which is how W65C02BootSpec keeps
; a simulated boot down to seconds: at the UFM's real ~3.2us word latency the full-size listen
; window alone is ~130ms of simulated time, and a full 4K payload at 115200 baud is another
; 356ms. The hardware build uses the defaults and never passes either.
.ifndef PAGES
PAGES   = $10           ; 16 x 256 bytes = one full 4K image
.endif
.ifndef LISTEN
LISTEN  = $20           ; x 256 inner iterations ~= 130ms of listening
.endif

.segment "STARTUP"
reset:
    LDX #$FF
    TXS                     ; SP = $01FF (window 0 SRAM, always present)

    ; ---- 1. listen for a loader request ----
    ; LISTEN x 256 iterations of a ~9-byte loop. Executing from the UFM that is ~29us per
    ; iteration (see rxbyte's note on UFM fetch cost), so roughly 130ms at the default LISTEN of
    ; 32 -- imperceptible on a normal boot. Any byte that is not MAGIC falls straight through to
    ; the Flash check, so a host that sends something else does not delay the boot either.
    LDX #LISTEN
    LDY #$00
listen:
    LDA UARTS
    AND #$01
    BNE gotbyte
    DEY
    BNE listen
    DEX
    BNE listen
    BRA checkflash          ; window closed, nobody asked
gotbyte:
    LDA UARTD               ; consume it either way, so a stray byte can't wedge the UART
    CMP #MAGIC
    BEQ loader

    ; ---- 2. is there a bootable Flash image? ----
checkflash:
.ifndef NOFLASH
    LDA #FLASH0
    STA PAGE1
    LDA WINDOW1+$FFC        ; Flash bank 0 offset $FFC = the image's reset vector
    STA vec
    LDA WINDOW1+$FFD
    STA vec+1
    AND vec                 ; both bytes $FF (erased) -> $FF
    CMP #$FF
    BEQ loader
    BRA handover
.endif
    ; With NOFLASH the whole probe is compiled out and control falls straight through into the
    ; loader below -- which is right for a board with an empty Flash socket (the CoreEP4CE6 test
    ; bed): there is nothing to probe, and reading the socket would just be trusting whatever a
    ; floating bus happens to return. Assemble with `ca65 -DNOFLASH=1`.

    ; ---- 3a. pull a 4096-byte image in over the UART ----
loader:
    LDA #SRAM15
    STA PAGE1               ; window 1 -> the bank we are about to fill
    LDA #ACK
    JSR putc

    STZ dst
    LDA #>WINDOW1
    STA dst+1
    LDX #PAGES
    LDY #$00
    ; Timing: this inner loop is 15 bytes (it was 13 when the UART registers were in zero page --
    ; absolute addressing costs a byte per access), and UfmBootRom does one UFM word read per byte
    ; fetched (there is no word cache -- it did not fit, see its header), so at ~3.2us per read
    ; that is ~48us to consume a byte and get back to polling, against the 87us between bytes at
    ; 115200. Still ~1.8x margin, which is why the loop can stay in the UFM instead of being
    ; copied into RAM first. W65C02BootSpec streams bytes at full line rate against the real
    ; modelled latency rather than taking that margin on trust.
rxbyte:
    LDA UARTS
    AND #$01
    BEQ rxbyte
    LDA UARTD
    STA (dst),Y
    INY
    BNE rxbyte
    INC dst+1
    DEX
    BNE rxbyte

    LDA WINDOW1+$FFC        ; the image we just loaded brought its own vectors
    STA vec
    LDA WINDOW1+$FFD
    STA vec+1
    LDA #SRAM15
    STA PAGE15              ; window 15 -> the loaded image, vectors included

    ; ---- 3b. hand over ----
    ; Clearing the overlay pulls $FC00-$FFFF (this code) out from under the CPU, so the last two
    ; instructions have to execute somewhere else: copy them into window 0 and run them there.
handover:
    LDY #TRAMPLEN-1
copytramp:
    LDA tramp_src,Y
    STA TRAMP,Y
    DEY
    BPL copytramp
    LDA vec
    STA TRAMP+4             ; patch the JMP's operand (see tramp_src's byte layout)
    LDA vec+1
    STA TRAMP+5
    LDA #SRAM1
    STA PAGE1               ; put window 1 back to its power-on default
    JMP TRAMP

; The trampoline, assembled here but executed from TRAMP. Byte layout, which the patching above
; depends on:  +0 9C 03 0F (STZ OVERLAY)  +3 4C lo hi (JMP vec)
tramp_src:
    STZ OVERLAY
    JMP $FFFF               ; operand patched with `vec` before this ever runs
tramp_end:
TRAMPLEN = tramp_end - tramp_src

; Blocking single-byte TX. The UART has no FIFO, so a write while the shifter is busy is silently
; dropped -- poll TX-ready first.
putc:
    PHA
putcwait:
    LDA UARTS
    AND #$02
    BEQ putcwait
    PLA
    STA UARTD
    RTS

.segment "VECTORS"
    .word reset             ; NMI   ($FFFA-$FFFB)
    .word reset             ; RESET ($FFFC-$FFFD)
    .word reset             ; IRQ/BRK ($FFFE-$FFFF)
