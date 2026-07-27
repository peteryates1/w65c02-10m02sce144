; W65C02 monitor (v1) -- a minimal WOZMON-style command interpreter over the UART console.
; Boots to a banner, then repeatedly prompts "> " and accepts one of:
;
;   M aaaa          examine 16 bytes starting at aaaa
;   D aaaa bb [bb...]  deposit one or more bytes starting at aaaa
;   G aaaa          call (JSR) aaaa; control returns here if/when it RTSs
;   P               list all 15 page-table entries (windows 1-15)
;   P n             show window n's current page-table entry
;   P n vv          set window n's page-table entry to vv, then show it
;
; All addresses/bytes are hex (no "$" prefix needed, matching WOZMON convention). The page-table
; commands print the window number and bank in DECIMAL (not hex) -- friendlier for a "which bank
; is this" question than a hex index would be; this is the one deliberate asymmetry in an
; otherwise all-hex command set.
;
; No program loader in v1 (deferred) -- "G" is the only way to run something, and it has to
; already be in memory (POKEd in with "D", or already resident in Flash/SRAM).
;
; Indirect JSR trick: the 6502 has no JSR (indirect) instruction (and this project's Cpu6502
; model doesn't implement JMP (indirect) either), so "G" can't just jump to a runtime address
; directly. Instead it patches the operand bytes of a tiny JSR/RTS pair sitting in RAM (see
; `trampoline` below) and calls THAT -- a standard, legitimate 6502 idiom for indirect calls
; (real monitors have done this since the Apple 1/KIM-1 days), not a hack specific to this board.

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

.segment "BSS"
LINE_BUF:   .res LINE_BUF_MAX
trampoline: .res 4 ; JSR <patched addr 2 bytes> ; RTS -- see header comment

.segment "CODE"

_start:
    LDA #$20
    STA trampoline     ; JSR opcode -- fixed, only the operand changes per "G"
    LDA #$60
    STA trampoline+3    ; RTS opcode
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
    LDA $00EF
    AND #$02        ; TX ready?
    BEQ putchar_wait
    PLA
    STA $00EE
    RTS

; blocks until a byte has arrived, returns it in A (reading $00EE clears RX-ready).
getchar:
    LDA $00EF
    AND #$01        ; RX ready?
    BEQ getchar
    LDA $00EE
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
    JSR skip_spaces
    JSR parse_byte
    BCS cmd_page_show       ; no value given -- just show the current entry
    STA SCRATCH5
    LDX SCRATCH4
    LDA SCRATCH5
    STA $F0,X               ; window N's page register lives at $00F0+N
cmd_page_show:
    LDX SCRATCH4
    LDA $F0,X
    STA SCRATCH5
    JSR print_page_entry
    JMP monitor_loop
cmd_page_list:
    LDX #$01
print_page_table_loop:
    STX SCRATCH4
    LDA $F0,X
    STA SCRATCH5
    JSR print_page_entry
    INX
    CPX #$10
    BCC print_page_table_loop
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
msg_window:  .byte "window ",$00
msg_arrow:   .byte " -> {",$00
msg_sram:    .byte "SRAM, bank ",$00
msg_flash:   .byte "Flash, bank ",$00
msg_close:   .byte "}",$0D,$0A,$00
