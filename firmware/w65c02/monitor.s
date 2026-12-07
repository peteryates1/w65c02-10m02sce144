; W65C02 monitor (v1) -- a minimal WOZMON-style command interpreter over the UART console.
; Boots to a banner, then repeatedly prompts "> " and accepts one of:
;
;   M aaaa          examine 16 bytes starting at aaaa
;   D aaaa bb [bb...]  deposit one or more bytes starting at aaaa
;   G aaaa          call (JSR) aaaa; control returns here if/when it RTSs
;   P               list all 15 page-table entries (windows 1-15)
;   P n             show window n's current page-table entry
;   P n vv          set window n's page-table entry to vv, then show it
;   I               read the Flash chip's JEDEC software ID (manufacturer, device)
;   E bb            erase Flash bank bb (one 4K page -- see Flash management below)
;   W ss dd         write SRAM bank ss's 4096 bytes into Flash bank dd (erase dd first)
;   C ss dd         copy Flash bank ss's 4096 bytes into SRAM bank dd
;   S n dd          "shadow" window n: copy its current content into SRAM bank dd, then
;                   repoint window n at {SRAM, dd} (e.g. to patch a ROM-resident routine)
;
; All addresses/bytes are hex (no "$" prefix needed, matching WOZMON convention). The page-table
; commands print the window number and bank in DECIMAL (not hex) -- friendlier for a "which bank
; is this" question than a hex index would be; this is the one deliberate asymmetry in an
; otherwise all-hex command set.
;
; No program loader in v1 (deferred) -- "G" is the only way to run something, and it has to
; already be in memory (POKEd in with "D", or already resident in Flash/SRAM).
;
; Indirect JSR trick: the 6502 has no JSR (indirect) instruction at all, so "G" can't just jump
; to a runtime address directly. (JMP (indirect) exists and Cpu6502 now models it -- see its
; jmpIndirect -- but a jump is not a call: "G" needs control to come back here on RTS.) Instead it patches the operand bytes of a tiny JSR/RTS pair sitting in RAM (see
; `trampoline` below) and calls THAT -- a standard, legitimate 6502 idiom for indirect calls
; (real monitors have done this since the Apple 1/KIM-1 days), not a hack specific to this board.
;
; Flash management ("E"/"C"/"S"): real Flash isn't simply memory-mapped-writable -- erasing needs
; the SST39VF040's real JEDEC unlock command sequence, six writes to the chip's own physical
; addresses $5555/$2AAA (bank 5 offset $555, bank 2 offset $AAA -- see SimMemory's header comment
; for the full sequence). Neither bank is mapped into any window by default, and no fixed window
; convention would reach them robustly (any window can get remapped later), so "E" instead uses
; the glue logic's Flash bank-override register at $0F02 (see W65C02GlueTop's header comment) --
; deliberately scoped in hardware to window 1 ONLY (not any Flash-selected window), since this
; monitor's own code executes from Flash too (window 15, its boot page); a broader override
; would redirect the CPU's own instruction fetches the instant it's enabled. Window 1 is pointed
; at Flash just once (saved/restored around the whole operation), and the override register --
; not window 1's real page-table entry -- does the actual bank-hopping for each command byte.
; "C"/"S" don't need any of this (Flash reads never require a command sequence): they just use
; ordinary page-table writes through scratch windows 1/2.
;
; "I" exists because a plain read cannot answer "is the Flash chip actually there". An erased
; SST39xF040 reads $FF at every address, and so does an empty socket with nothing driving the
; shared data bus -- the two are indistinguishable, so "P 1 80" followed by "M 1000" showing all
; $FF proves precisely nothing. The JEDEC software ID is the only *positive* test available
; without already knowing what is programmed: three writes put the chip into Product
; Identification mode, after which it returns its manufacturer ID at even addresses and its
; device ID at odd ones, and an $F0 write returns it to normal reads.
;
; Expected manufacturer ID is $BF for any SST part. The only device ID this project has from a
; datasheet it actually read is $B7, the SST39SF040 (DS20005022 Table 2, note 5) -- which is the
; part fitted to the CoreEP4CE6 carrier. The SST39VF040 on the EPM570 board and the SST39LF040 on
; the EPM1270 will report something else, deliberately not guessed at here; "I" prints the raw
; bytes rather than decoding them, which is both honest and what you want on a bench.
;
; "W" is the inverse of "C", and completes the pair: with it, an image loaded over serial into
; SRAM can be burned into Flash from the monitor itself, with no BootstrapTop bitstream and no
; Quartus compile involved. It programs only -- it does NOT erase first, deliberately, because
; programming can only clear bits (1->0) and so writing over un-erased content silently ANDs the
; two together. Run "E dd" first. They are kept separate for the same reason the rest of these
; are primitives, and because the erase carries a hazard "W" does not: see below.
;
; Per byte, skipping any source byte that is already $FF (nothing to clear, so nothing to do --
; the same optimisation BootstrapTop makes): the 4-write JEDEC program sequence ($AA->$5555,
; $55->$2AAA, $A0->$5555, data->target), then DQ7 polling, then a read-back compare. The poll
; compares DQ7 against *that byte's own* bit 7 rather than erase's "wait for 1" shortcut, which
; does not generalise: a byte being programmed may legitimately have bit 7 clear, and waiting for
; a 1 would then never finish. The read-back is a cheap safety net and aborts with the failing
; address rather than reporting success over a bad write.
;
; Only the data write and the poll live in RAM (`prog_stub`), not the whole sequence: the chip
; goes busy chip-wide on the *fourth* write, so the three unlock writes before it can be fetched
; from Flash normally, and by the time the stub returns the chip is idle again. Same reasoning as
; "E"'s erase_stub, just a different boundary.
;
; HAZARD, shared with "E" and not guarded against in either: neither command can safely target
; the Flash bank the monitor is itself executing from (window 15's bank, on a board that boots
; from Flash). "E" on it destroys the running code outright; "W" on it corrupts it. Use "S" first
; to shadow window 15 into a spare SRAM bank, which moves the running code to RAM and makes both
; safe -- that is what "S" is for, and it is the documented route rather than a workaround.
;
; Note that ID mode is chip-WIDE, exactly like an erase: once entered, every Flash read returns
; an ID byte, including the monitor's own instruction fetches on a board where it runs from Flash
; (window 15). So the entry write, both reads and the exit all run from `id_stub` in RAM, for the
; same reason "E"'s trigger and poll do. Only the first two unlock writes can run in place, since
; the chip is still in normal Read mode until the third.
;
; A second, easy-to-miss consequence of there being one physical Flash chip: it goes busy
; CHIP-WIDE while erasing, not just in the sector being erased -- so once "E" triggers the erase,
; the monitor's OWN code (Flash-resident, via window 15) can no longer be fetched from until
; it's done. The trigger write and poll loop therefore can't run from the monitor's normal
; Flash-resident code at all -- they run from `erase_stub`, a small fixed routine in RAM (built
; once at boot, the same idea as `trampoline` but with no per-call patching needed, since it
; always targets window 1's fixed base address). Found this the hard way: the first working
; version of "E" crashed into an unimplemented opcode the instant the erase actually started,
; because the very next instruction fetch (the poll loop's own code) was answered with Flash's
; busy status instead of the real opcode.

.export _start

LINE_BUF_MAX = 40

.segment "ZEROPAGE"
STR_PTR:  .res 2 ; pointer argument to print_string
ARG_ADDR: .res 2 ; parsed address argument; also the base for (ARG_ADDR),Y dereferencing
SCRATCH:  .res 1
SCRATCH2: .res 1
SCRATCH3: .res 1
SCRATCH4: .res 1
SCRATCH5: .res 1
SCRATCH6: .res 1
SCRATCH7: .res 1
SCRATCH8: .res 1

ERASE_BANK:    .res 1 ; E command's target bank
SAVED_W1:      .res 1 ; window 1's real page-table entry, saved/restored around E/C
SAVED_W2:      .res 1 ; window 2's real page-table entry, saved/restored around C/S
SRC_BANK:      .res 1 ; C command's source Flash bank
DST_BANK:      .res 1 ; C/S commands' destination SRAM bank
SWITCH_WINDOW: .res 1 ; S command's window number
COPY_SRC_PTR:  .res 2 ; copy_4k_block's source pointer (a window base address)
COPY_DST_PTR:  .res 2 ; copy_4k_block's destination pointer (a window base address)
COPY_COUNT:    .res 1 ; copy_4k_block's outer-loop counter
PROG_BANK:     .res 1 ; W command's destination Flash bank, pre-ORed with $80 for $0F02
PROG_BYTE:     .res 1 ; the source byte currently being programmed; prog_stub's DQ7 compare
                       ; reads it too, so it has to be zero page (window 0, always present)
PROG_SRC_PTR:  .res 2 ; pointer into window 2 -- the SRAM source
PROG_DST_PTR:  .res 2 ; pointer into window 1 -- the Flash destination; prog_stub indexes it
PROG_COUNT:    .res 1 ; W's outer-loop counter

.segment "BSS"
LINE_BUF:   .res LINE_BUF_MAX
trampoline: .res 4 ; JSR <patched addr 2 bytes> ; RTS -- see header comment
; STA $1000 ; LDA $1000 ; BPL <back 5> ; RTS -- see header comment ("E"'s trigger+poll loop,
; run from RAM since Flash goes chip-wide busy while erasing). No per-call patching needed
; (always targets window 1's fixed base), so this is 9 fully fixed bytes, poked once at boot.
erase_stub: .res 9
; The "I" command's ID-mode routine, copied from `id_stub_src` on each use (31 bytes is more than
; is worth poking in byte by byte the way erase_stub is, and a copied template stays readable as
; assembly). It contains no branches and no references to itself, so it runs correctly from here
; despite being assembled elsewhere.
id_stub: .res 31
; "W"'s per-byte program trigger and DQ7 poll, copied from `prog_stub_src` once per command.
; Position-independent: zero-page and (zp),Y addressing only, and its one branch is relative to
; a target inside itself.
prog_stub: .res 11

.segment "CODE"

_start:
    LDA #$20
    STA trampoline     ; JSR opcode -- fixed, only the operand changes per "G"
    LDA #$60
    STA trampoline+3    ; RTS opcode

    LDA #$8D            ; STA opcode
    STA erase_stub
    LDA #$00
    STA erase_stub+1
    LDA #$10
    STA erase_stub+2    ; -> STA $1000 (the erase trigger write)
    LDA #$AD            ; LDA opcode
    STA erase_stub+3
    LDA #$00
    STA erase_stub+4
    LDA #$10
    STA erase_stub+5    ; -> LDA $1000 ("poll")
    LDA #$10            ; BPL opcode
    STA erase_stub+6
    LDA #$FB
    STA erase_stub+7    ; -> BPL erase_stub+3 ("poll")
    LDA #$60
    STA erase_stub+8    ; RTS

    LDA #<msg_banner
    STA STR_PTR
    LDA #>msg_banner
    STA STR_PTR+1
    JSR print_string
    JMP monitor_loop

; ---- console I/O -----------------------------------------------------------------------------

; sends A over the UART; blocks until the transmitter is free. Preserves A.
putchar:
    PHA
putchar_wait:
    LDA $0F01
    AND #$02        ; TX ready?
    BEQ putchar_wait
    PLA
    STA $0F00
    RTS

; blocks until a byte has arrived, returns it in A (reading $0F00 clears RX-ready).
getchar:
    LDA $0F01
    AND #$01        ; RX ready?
    BEQ getchar
    LDA $0F00
    RTS

; prints the null-terminated string pointed to by STR_PTR. Clobbers A, Y.
print_string:
    LDY #$00
print_string_loop:
    LDA (STR_PTR),Y
    BEQ print_string_done
    JSR putchar
    INY
    JMP print_string_loop
print_string_done:
    RTS

; prints the low nibble of A as one hex digit. Clobbers A.
print_hex_nibble:
    AND #$0F
    CMP #$0A
    BCC print_hex_nibble_digit
    CLC
    ADC #$37        ; 'A' - 10
    JMP print_hex_nibble_out
print_hex_nibble_digit:
    CLC
    ADC #$30        ; '0'
print_hex_nibble_out:
    JSR putchar
    RTS

; prints A as two hex digits. Preserves X/Y; clobbers A.
print_hex_byte:
    PHA
    LSR A
    LSR A
    LSR A
    LSR A
    JSR print_hex_nibble
    PLA
    AND #$0F
    JSR print_hex_nibble
    RTS

; prints ARG_ADDR (high byte first) as four hex digits. Clobbers A.
print_hex_word:
    LDA ARG_ADDR+1
    JSR print_hex_byte
    LDA ARG_ADDR
    JSR print_hex_byte
    RTS

; prints A (0-255) in decimal, no leading zeros (always at least one digit). Clobbers A.
print_decimal_byte:
    STA SCRATCH6
    LDA #$00
    STA SCRATCH7
print_decimal_hundreds:
    LDA SCRATCH6
    CMP #100
    BCC print_decimal_tens
    SEC
    SBC #100
    STA SCRATCH6
    INC SCRATCH7
    JMP print_decimal_hundreds
print_decimal_tens:
    LDA #$00
    STA SCRATCH8
print_decimal_tens_loop:
    LDA SCRATCH6
    CMP #10
    BCC print_decimal_emit
    SEC
    SBC #10
    STA SCRATCH6
    INC SCRATCH8
    JMP print_decimal_tens_loop
print_decimal_emit:
    LDA SCRATCH7
    BEQ print_decimal_no_hundreds
    CLC
    ADC #$30
    JSR putchar
    LDA SCRATCH8
    CLC
    ADC #$30
    JSR putchar
    JMP print_decimal_units
print_decimal_no_hundreds:
    LDA SCRATCH8
    BEQ print_decimal_units
    CLC
    ADC #$30
    JSR putchar
print_decimal_units:
    LDA SCRATCH6
    CLC
    ADC #$30
    JSR putchar
    RTS

; ---- line input and hex parsing --------------------------------------------------------------

; reads a line into LINE_BUF (null-terminated), stopping at CR. Handles backspace (0x08/0x7F)
; and echoes typed characters (the terminal on the other end doesn't echo locally). Clobbers A, X.
read_line:
    LDX #$00
read_line_loop:
    JSR getchar
    CMP #$0D
    BEQ read_line_done
    CMP #$08
    BEQ read_line_backspace
    CMP #$7F
    BEQ read_line_backspace
    CPX #LINE_BUF_MAX-1
    BCS read_line_loop      ; buffer full -- ignore the character
    STA LINE_BUF,X
    INX
    JSR putchar
    JMP read_line_loop
read_line_backspace:
    CPX #$00
    BEQ read_line_loop      ; nothing to delete
    DEX
    LDA #$08
    JSR putchar
    LDA #$20
    JSR putchar
    LDA #$08
    JSR putchar
    JMP read_line_loop
read_line_done:
    LDA #$00
    STA LINE_BUF,X
    LDA #$0D
    JSR putchar
    LDA #$0A
    JSR putchar
    RTS

; advances X past any spaces at LINE_BUF,X. Clobbers A.
skip_spaces:
    LDA LINE_BUF,X
    CMP #$20
    BNE skip_spaces_done
    INX
    JMP skip_spaces
skip_spaces_done:
    RTS

; A (ASCII) -> nibble value 0-15 in A, carry clear; carry set (A undefined) if not a hex digit.
parse_hex_digit:
    CMP #$30            ; '0'
    BCC parse_hex_digit_bad
    CMP #$3A            ; '9'+1
    BCS parse_hex_digit_alpha
    SEC
    SBC #$30
    CLC
    RTS
parse_hex_digit_alpha:
    CMP #$41            ; 'A'
    BCC parse_hex_digit_bad
    CMP #$47            ; 'F'+1
    BCS parse_hex_digit_lower
    SEC
    SBC #$37            ; 'A'-10
    CLC
    RTS
parse_hex_digit_lower:
    CMP #$61            ; 'a'
    BCC parse_hex_digit_bad
    CMP #$67            ; 'f'+1
    BCS parse_hex_digit_bad
    SEC
    SBC #$57            ; 'a'-10
    CLC
    RTS
parse_hex_digit_bad:
    SEC
    RTS

; doubles the 16-bit value at ARG_ADDR/ARG_ADDR+1 in place. Clobbers A.
double_arg_addr:
    LDA ARG_ADDR
    ASL A
    STA ARG_ADDR
    LDA ARG_ADDR+1
    STA SCRATCH
    ADC SCRATCH         ; = high*2 + carry-in from the low byte's shift
    STA ARG_ADDR+1
    RTS

; parses hex digits at LINE_BUF,X into ARG_ADDR (value = value*16 + digit per digit), stopping
; at the first non-hex character (or after 4 digits' worth of shifting -- callers just don't
; give it more). Advances X past the digits consumed. Clobbers A.
parse_addr:
    LDA #$00
    STA ARG_ADDR
    STA ARG_ADDR+1
parse_addr_loop:
    LDA LINE_BUF,X
    JSR parse_hex_digit
    BCS parse_addr_done
    STA SCRATCH2
    INX
    JSR double_arg_addr
    JSR double_arg_addr
    JSR double_arg_addr
    JSR double_arg_addr
    LDA ARG_ADDR
    ORA SCRATCH2
    STA ARG_ADDR
    JMP parse_addr_loop
parse_addr_done:
    RTS

; parses up to 2 hex digits at LINE_BUF,X into A. Advances X past the digits consumed. If no hex
; digit is found at all, returns with carry set (A undefined); otherwise carry clear.
parse_byte:
    LDA #$00
    STA SCRATCH2        ; accumulated value
    STA SCRATCH3        ; digit counter
parse_byte_loop:
    LDA LINE_BUF,X
    JSR parse_hex_digit
    BCS parse_byte_check
    STA SCRATCH
    INX
    LDA SCRATCH2
    ASL A
    ASL A
    ASL A
    ASL A
    ORA SCRATCH
    STA SCRATCH2
    INC SCRATCH3
    LDA SCRATCH3
    CMP #$02
    BCC parse_byte_loop
parse_byte_check:
    LDA SCRATCH3
    BEQ parse_byte_none
    LDA SCRATCH2
    CLC
    RTS
parse_byte_none:
    SEC
    RTS

; ---- command dispatch -------------------------------------------------------------------------

monitor_loop:
    LDA #<msg_prompt
    STA STR_PTR
    LDA #>msg_prompt
    STA STR_PTR+1
    JSR print_string
    JSR read_line
    LDA LINE_BUF
    BEQ monitor_loop        ; empty line -- just reprompt
    ; BEQ/BNE can't reach these handlers directly (too far for a relative branch), so each
    ; check is BNE-past-a-JMP instead of a direct BEQ to the handler.
    CMP #'M'
    BNE dispatch_not_m
    JMP cmd_examine
dispatch_not_m:
    CMP #'D'
    BNE dispatch_not_d
    JMP cmd_deposit
dispatch_not_d:
    CMP #'G'
    BNE dispatch_not_g
    JMP cmd_go
dispatch_not_g:
    CMP #'P'
    BNE dispatch_not_p
    JMP cmd_page
dispatch_not_p:
    CMP #'E'
    BNE dispatch_not_e
    JMP cmd_erase
dispatch_not_e:
    CMP #'I'
    BNE dispatch_not_i
    JMP cmd_identify
dispatch_not_i:
    CMP #'W'
    BNE dispatch_not_w
    JMP cmd_write
dispatch_not_w:
    CMP #'C'
    BNE dispatch_not_c
    JMP cmd_copy
dispatch_not_c:
    CMP #'S'
    BNE dispatch_not_s
    JMP cmd_shadow
dispatch_not_s:
    JMP print_unknown_and_loop

print_unknown_and_loop:
    LDA #<msg_unknown
    STA STR_PTR
    LDA #>msg_unknown
    STA STR_PTR+1
    JSR print_string
    JMP monitor_loop

; M aaaa -- dump 16 bytes from aaaa.
cmd_examine:
    LDX #$01
    JSR skip_spaces
    JSR parse_addr
    JSR print_hex_word
    LDA #':'
    JSR putchar
    LDA #' '
    JSR putchar
    LDY #$00
cmd_examine_loop:
    LDA (ARG_ADDR),Y
    JSR print_hex_byte
    LDA #' '
    JSR putchar
    INY
    CPY #$10
    BCC cmd_examine_loop
    LDA #$0D
    JSR putchar
    LDA #$0A
    JSR putchar
    JMP monitor_loop

; D aaaa bb [bb...] -- deposit one or more bytes starting at aaaa.
cmd_deposit:
    LDX #$01
    JSR skip_spaces
    JSR parse_addr
    LDY #$00
cmd_deposit_loop:
    JSR skip_spaces
    JSR parse_byte
    BCS cmd_deposit_done
    STA (ARG_ADDR),Y
    INY
    JMP cmd_deposit_loop
cmd_deposit_done:
    ; no output of its own -- read_line already printed a CRLF after Enter, and the prompt's own
    ; leading CRLF gives the usual one-blank-line separation before "> ".
    JMP monitor_loop

; G aaaa -- JSR to aaaa via the RAM trampoline (see header comment); back here if/when it RTSs.
cmd_go:
    LDX #$01
    JSR skip_spaces
    JSR parse_addr
    LDA #<msg_running
    STA STR_PTR
    LDA #>msg_running
    STA STR_PTR+1
    JSR print_string
    LDA ARG_ADDR
    STA trampoline+1
    LDA ARG_ADDR+1
    STA trampoline+2
    JSR trampoline
    JMP monitor_loop

; P / P n / P n vv -- list, show, or set page-table entries.
cmd_page:
    LDX #$01
    JSR skip_spaces
    LDA LINE_BUF,X
    BEQ cmd_page_list
    JSR parse_byte
    BCC cmd_page_have_window
    JMP print_unknown_and_loop
cmd_page_have_window:
    STA SCRATCH4            ; window number
    BNE cmd_page_valid_window
    JMP print_unknown_and_loop ; window 0 is hardwired, not a real page register. "P 0 ..."
                                ; would land on $0F10, window 0's reserved slot, which is inert --
                                ; back when the I/O block was in zero page that address was the
                                ; Flash bank-override register, a different thing entirely
cmd_page_valid_window:
    JSR skip_spaces
    JSR parse_byte
    BCS cmd_page_show       ; no value given -- just show the current entry
    STA SCRATCH5
    LDX SCRATCH4
    LDA SCRATCH5
    STA $0F10,X             ; window N's page register lives at $0F10+N
cmd_page_show:
    LDX SCRATCH4
    LDA $0F10,X
    STA SCRATCH5
    JSR print_page_entry
    JMP monitor_loop
cmd_page_list:
    LDX #$01
print_page_table_loop:
    STX SCRATCH4
    LDA $0F10,X
    STA SCRATCH5
    JSR print_page_entry
    INX
    CPX #$10
    BCC print_page_table_loop
    JMP monitor_loop

; copies 4096 bytes from (COPY_SRC_PTR) to (COPY_DST_PTR), advancing both pointers by one page.
; Assumes the caller has already pointed COPY_SRC_PTR/COPY_DST_PTR at the right window base
; addresses and configured those windows' page-table entries (or, for E, the Flash override) to
; the right banks. Clobbers A, Y.
copy_4k_block:
    LDA #$10
    STA COPY_COUNT
copy_4k_outer:
    LDY #$00
copy_4k_inner:
    LDA (COPY_SRC_PTR),Y
    STA (COPY_DST_PTR),Y
    INY
    BNE copy_4k_inner
    INC COPY_SRC_PTR+1
    INC COPY_DST_PTR+1
    DEC COPY_COUNT
    BNE copy_4k_outer
    RTS

; I -- read the Flash chip's JEDEC software ID. See the header comment for why this is the only
; positive test that a chip is present, and why most of it has to run from RAM.
cmd_identify:
    LDA #<msg_id
    STA STR_PTR
    LDA #>msg_id
    STA STR_PTR+1
    JSR print_string

    ; Copy the stub into RAM first: once ID mode is entered, nothing can be fetched from Flash,
    ; and that includes the template itself on a Flash-resident monitor.
    LDY #IDSTUBLEN-1
cmd_id_copy:
    LDA id_stub_src,Y
    STA id_stub,Y
    DEY
    BPL cmd_id_copy

    LDA $0F11
    STA SAVED_W1
    LDA #$80            ; {Flash, bank 0} -- bank irrelevant, overridden below
    STA $0F11

    ; Unlock writes 1 and 2 are safe in place: the chip is still in normal Read mode until the
    ; third write, which id_stub does.
    LDA #$85            ; override: {enable=1, bank=5}
    STA $0F02
    LDA #$AA
    STA $1555           ; window 1 base ($1000) + offset $555 -> physical $5555

    LDA #$82            ; override: {enable=1, bank=2}
    STA $0F02
    LDA #$55
    STA $1AAA           ; -> physical $2AAA

    JSR id_stub         ; enters ID mode, reads both bytes into SCRATCH/SCRATCH2, exits again

    LDA #$00
    STA $0F02           ; disable the override
    LDA SAVED_W1
    STA $0F11           ; restore window 1's real mapping

    LDA SCRATCH
    JSR print_hex_byte
    LDA #' '
    JSR putchar
    LDA SCRATCH2
    JSR print_hex_byte
    LDA #$0D
    JSR putchar
    LDA #$0A
    JSR putchar
    JMP monitor_loop

; The ID-mode routine, assembled here but executed from `id_stub` in RAM. Position-independent:
; immediate, absolute and zero-page addressing only, no branches, no self-references.
id_stub_src:
    LDA #$85
    STA $0F02           ; override: {enable=1, bank=5}
    LDA #$90
    STA $1555           ; -> physical $5555. THE CHIP IS IN ID MODE FROM HERE: every byte below
                        ; must already be in RAM, which it is.
    LDA #$80            ; override: {enable=1, bank=0}
    STA $0F02
    LDA $1000           ; physical $0000, A0=0 -> manufacturer ID
    STA SCRATCH
    LDA $1001           ; physical $0001, A0=1 -> device ID
    STA SCRATCH2
    LDA #$F0
    STA $1000           ; ID exit; any address will do, so window 1's base is as good as any
    RTS
id_stub_end:
IDSTUBLEN = id_stub_end - id_stub_src
.assert IDSTUBLEN = 31, error, "id_stub's BSS reservation is out of step with id_stub_src"

; E bb -- erase Flash bank bb (one 4K page). See the header comment for why this goes through
; the Flash bank-override register rather than window 1's real page-table entry.
cmd_erase:
    LDX #$01
    JSR skip_spaces
    JSR parse_byte
    BCC cmd_erase_have_bank
    JMP print_unknown_and_loop
cmd_erase_have_bank:
    STA ERASE_BANK
    LDA #<msg_erasing
    STA STR_PTR
    LDA #>msg_erasing
    STA STR_PTR+1
    JSR print_string

    LDA $0F11
    STA SAVED_W1
    LDA #$80            ; {Flash, bank 0} -- bank irrelevant, about to be overridden
    STA $0F11

    LDA #$85            ; override: {enable=1, bank=5}
    STA $0F02
    LDA #$AA
    STA $1555           ; window 1 base ($1000) + offset $555 -> physical $5555

    LDA #$82            ; override: {enable=1, bank=2}
    STA $0F02
    LDA #$55
    STA $1AAA           ; -> physical $2AAA

    LDA #$85
    STA $0F02
    LDA #$80
    STA $1555

    LDA #$85
    STA $0F02
    LDA #$AA
    STA $1555

    LDA #$82
    STA $0F02
    LDA #$55
    STA $1AAA

    LDA ERASE_BANK
    ORA #$80
    STA $0F02           ; override: {enable=1, bank=ERASE_BANK} -- stays active through the
                         ; trigger and the whole poll, both done from erase_stub in RAM (see
                         ; header comment): Flash goes chip-wide busy once the erase starts, and
                         ; the monitor's own code -- Flash-resident too -- can't be fetched from
                         ; again until it's done.
    LDA #$30
    JSR erase_stub      ; erase_stub: STA $1000 (triggers it); poll: LDA $1000; BPL poll; RTS

    LDA #$00
    STA $0F02           ; disable the override
    LDA SAVED_W1
    STA $0F11           ; restore window 1's real mapping
    JMP monitor_loop

; W ss dd -- write SRAM bank ss's 4096 bytes into Flash bank dd. See the header comment for why
; this does not erase first, why only part of it runs from RAM, and the hazard it shares with "E".
cmd_write:
    LDX #$01
    JSR skip_spaces
    JSR parse_byte
    BCC cmd_write_have_src
    JMP print_unknown_and_loop
cmd_write_have_src:
    STA SRC_BANK
    JSR skip_spaces
    JSR parse_byte
    BCC cmd_write_have_dst
    JMP print_unknown_and_loop
cmd_write_have_dst:
    ORA #$80            ; {Flash, dd} -- the value the override register wants
    STA PROG_BANK

    LDA #<msg_writing
    STA STR_PTR
    LDA #>msg_writing
    STA STR_PTR+1
    JSR print_string

    ; Copy the stub into RAM before anything can make Flash unfetchable.
    LDY #PROGSTUBLEN-1
cmd_write_copy_stub:
    LDA prog_stub_src,Y
    STA prog_stub,Y
    DEY
    BPL cmd_write_copy_stub

    LDA $0F11
    STA SAVED_W1
    LDA $0F12
    STA SAVED_W2

    LDA #$80            ; window 1 -> {Flash, bank 0}; the override picks the real bank per access
    STA $0F11
    LDA SRC_BANK
    AND #$7F            ; window 2 -> {SRAM, ss}
    STA $0F12

    LDA #$00
    STA PROG_DST_PTR
    LDA #$10
    STA PROG_DST_PTR+1  ; window 1 base = $1000
    LDA #$00
    STA PROG_SRC_PTR
    LDA #$20
    STA PROG_SRC_PTR+1  ; window 2 base = $2000
    LDA #$10
    STA PROG_COUNT      ; 16 x 256 bytes

cmd_write_outer:
    LDY #$00
cmd_write_inner:
    LDA (PROG_SRC_PTR),Y
    CMP #$FF
    BEQ cmd_write_next  ; already erased -- programming can only clear bits, so nothing to do
    STA PROG_BYTE

    LDA #$85            ; override: {enable=1, bank=5}
    STA $0F02
    LDA #$AA
    STA $1555           ; -> physical $5555

    LDA #$82            ; override: {enable=1, bank=2}
    STA $0F02
    LDA #$55
    STA $1AAA           ; -> physical $2AAA

    LDA #$85
    STA $0F02
    LDA #$A0
    STA $1555           ; program setup

    LDA PROG_BANK
    STA $0F02           ; override: the destination bank, for the data write and the poll
    LDA PROG_BYTE
    JSR prog_stub       ; trigger + DQ7 poll, from RAM (chip goes busy chip-wide here)

    LDA (PROG_DST_PTR),Y ; read-back verify; the chip is idle again by now
    CMP PROG_BYTE
    BNE cmd_write_failed
cmd_write_next:
    INY
    BNE cmd_write_inner
    INC PROG_SRC_PTR+1
    INC PROG_DST_PTR+1
    DEC PROG_COUNT
    BNE cmd_write_outer

    LDA #$00
    STA $0F02           ; disable the override
    LDA SAVED_W1
    STA $0F11
    LDA SAVED_W2
    STA $0F12
    JMP monitor_loop

; A byte failed its read-back. Report where and stop, rather than carrying on over bad Flash.
cmd_write_failed:
    LDA #$00
    STA $0F02
    LDA SAVED_W1
    STA $0F11
    LDA SAVED_W2
    STA $0F12
    LDA #<msg_wfail
    STA STR_PTR
    LDA #>msg_wfail
    STA STR_PTR+1
    JSR print_string
    LDA PROG_DST_PTR+1  ; the window-1 address that failed
    JSR print_hex_byte
    TYA
    JSR print_hex_byte
    LDA #$0D
    JSR putchar
    LDA #$0A
    JSR putchar
    JMP monitor_loop

; The per-byte trigger and poll, assembled here but executed from `prog_stub` in RAM. Entered
; with A = the byte, Y = its offset within the page, PROG_DST_PTR = the page's window-1 base.
; DQ7 reads back as the COMPLEMENT of the byte's bit 7 while the program is in progress, and as
; the true bit once it completes -- so EOR against the byte and test bit 7.
prog_stub_src:
    STA (PROG_DST_PTR),Y ; triggers the program; the chip goes busy chip-wide
prog_stub_poll:
    LDA (PROG_DST_PTR),Y
    EOR PROG_BYTE
    AND #$80
    BNE prog_stub_poll
    RTS
prog_stub_end:
PROGSTUBLEN = prog_stub_end - prog_stub_src
.assert PROGSTUBLEN = 11, error, "prog_stub's BSS reservation is out of step with prog_stub_src"

; C ss dd -- copy Flash bank ss's 4096 bytes into SRAM bank dd. No override register needed --
; Flash reads never require a command sequence, only writes that change its content do.
cmd_copy:
    LDX #$01
    JSR skip_spaces
    JSR parse_byte
    BCC cmd_copy_have_src
    JMP print_unknown_and_loop
cmd_copy_have_src:
    STA SRC_BANK
    JSR skip_spaces
    JSR parse_byte
    BCC cmd_copy_have_dst
    JMP print_unknown_and_loop
cmd_copy_have_dst:
    STA DST_BANK

    LDA $0F11
    STA SAVED_W1
    LDA $0F12
    STA SAVED_W2

    LDA SRC_BANK
    ORA #$80            ; {Flash, ss}
    STA $0F11
    LDA DST_BANK
    AND #$7F            ; {SRAM, dd}
    STA $0F12

    LDA #$00
    STA COPY_SRC_PTR
    LDA #$10
    STA COPY_SRC_PTR+1  ; window 1 base = $1000
    LDA #$00
    STA COPY_DST_PTR
    LDA #$20
    STA COPY_DST_PTR+1  ; window 2 base = $2000
    JSR copy_4k_block

    LDA SAVED_W1
    STA $0F11
    LDA SAVED_W2
    STA $0F12
    JMP monitor_loop

; S n dd -- "shadow" window n: copy whatever bank it currently maps to (read directly through
; its own live mapping -- no remapping needed for the source) into SRAM bank dd via window 2,
; then repoint window n's own page-table entry at {SRAM, dd}.
cmd_shadow:
    LDX #$01
    JSR skip_spaces
    JSR parse_byte
    BCC cmd_shadow_have_window
    JMP print_unknown_and_loop
cmd_shadow_have_window:
    STA SWITCH_WINDOW
    BNE cmd_shadow_valid_window
    JMP print_unknown_and_loop ; window 0 is hardwired -- can't be shadowed, and "STA $0F10,X"
                                ; with X=0 would land on its inert reserved slot
cmd_shadow_valid_window:
    JSR skip_spaces
    JSR parse_byte
    BCC cmd_shadow_have_dst
    JMP print_unknown_and_loop
cmd_shadow_have_dst:
    STA DST_BANK

    LDA $0F12
    STA SAVED_W2
    LDA DST_BANK
    AND #$7F
    STA $0F12

    ; window n's base address: n<<4 as the high byte, 0 as the low byte (n is a runtime value)
    LDA SWITCH_WINDOW
    ASL A
    ASL A
    ASL A
    ASL A
    STA COPY_SRC_PTR+1
    LDA #$00
    STA COPY_SRC_PTR
    STA COPY_DST_PTR
    LDA #$20
    STA COPY_DST_PTR+1  ; window 2 base = $2000
    JSR copy_4k_block

    LDA SAVED_W2
    STA $0F12

    LDX SWITCH_WINDOW
    LDA DST_BANK
    AND #$7F
    STA $0F10,X           ; repoint window n at {SRAM, dd}
    JMP monitor_loop

; prints "window N -> {SRAM|Flash, bank B}\r\n" for window SCRATCH4, register value SCRATCH5.
; Window and bank are printed in decimal -- see the header comment for why.
print_page_entry:
    LDA #<msg_window
    STA STR_PTR
    LDA #>msg_window
    STA STR_PTR+1
    JSR print_string
    LDA SCRATCH4
    JSR print_decimal_byte
    LDA #<msg_arrow
    STA STR_PTR
    LDA #>msg_arrow
    STA STR_PTR+1
    JSR print_string
    LDA SCRATCH5
    AND #$80
    BEQ print_page_entry_sram
    LDA #<msg_flash
    STA STR_PTR
    LDA #>msg_flash
    STA STR_PTR+1
    JMP print_page_entry_mem
print_page_entry_sram:
    LDA #<msg_sram
    STA STR_PTR
    LDA #>msg_sram
    STA STR_PTR+1
print_page_entry_mem:
    JSR print_string
    LDA SCRATCH5
    AND #$7F
    JSR print_decimal_byte
    LDA #<msg_close
    STA STR_PTR
    LDA #>msg_close
    STA STR_PTR+1
    JSR print_string
    RTS

.segment "RODATA"
msg_banner:  .byte $0D,$0A,"W65C02 MONITOR",$0D,$0A,$00
msg_prompt:  .byte $0D,$0A,"> ",$00
msg_unknown: .byte "?",$0D,$0A,$00
msg_running: .byte "running...",$0D,$0A,$00
msg_erasing: .byte "erasing...",$0D,$0A,$00
msg_id:      .byte "flash id: ",$00
msg_writing: .byte "writing...",$0D,$0A,$00
msg_wfail:   .byte "write failed at ",$00
msg_window:  .byte "window ",$00
msg_arrow:   .byte " -> {",$00
msg_sram:    .byte "SRAM, bank ",$00
msg_flash:   .byte "Flash, bank ",$00
msg_close:   .byte "}",$0D,$0A,$00
