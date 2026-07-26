; UART echo loop for W65C02UartPtyDemo: polls the status register, and whenever a byte has
; arrived, waits for the transmitter to be free and sends it straight back out. Meant to be
; typed at interactively (through the PTY bridge -- see UartBridge/W65C02UartPtyDemo), not run
; as an automated test.

.export _start

.segment "CODE"
_start:
loop:
    LDA $00EF       ; status
    AND #$01        ; RX ready?
    BEQ loop        ; no data yet, keep polling
wait_tx:
    LDA $00EF
    AND #$02        ; TX ready?
    BEQ wait_tx
    LDA $00EE       ; read the received byte (clears RX-ready)
    STA $00EE       ; write it straight back out (echo)
    JMP loop
