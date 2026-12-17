; Standard IEC byte reception, listener side: the body of c64_iec_rx
; (src/iec.s, see there for the protocol and the timing), as a macro so
; that the launcher's loader (src/launch.s) runs the same code from its
; own address, with its own variables.
;
; IEC_RX p, eoi, count, value
;   p      prefix of the labels, unique per instance
;   eoi, count, value  one byte each, not in zero page
;
; Same contract as c64_iec_rx: call with interrupts masked, DATA pulled
; by us and CLK released by the talker. Returns A = byte, X = 0 (ok),
; 1 (ok, EOI) or 2 (timeout).

.macro IEC_RX p, eoi, count, value
    lda #0
    sta \eoi
\p\()_wait_start:
    sta $DD06               ; Timer B = $0100: 256 us (A = 0 here)
    lda #1
    sta $DD07
    lda #$19                ; one-shot, force load, start
    sta $DD0F
    lda $DD00
    and #$DF                ; release DATA: ready for data
    sta $DD00
\p\()_start:
    bit $DD00
    bvc \p\()_bits          ; CLK pulled: the first bit is coming
    lda $DD0F
    lsr                     ; C = timer still running
    bcs \p\()_start
    ; 256 us without CLK: EOI, or an error the second time.
    lda \eoi
    bne \p\()_timeout
    inc \eoi
    lda $DD00
    ora #$20                ; pull DATA: acknowledge the EOI
    sta $DD00
    ldx #12                 ; ~60 us (5 cycles per turn)
\p\()_ack:
    dex
    bne \p\()_ack
    lda #0
    jmp \p\()_wait_start    ; release DATA again, wait for CLK

\p\()_bits:
    lda #8
    sta \count
\p\()_bit:
    ldx #0
    ldy #0
\p\()_released:
    bit $DD00
    bvs \p\()_valid         ; CLK released: bit valid
    dex
    bne \p\()_released
    dey
    bne \p\()_released
    jmp \p\()_timeout
\p\()_valid:
    lda $DD00
    asl                     ; C = DATA IN: released = 1
    ror \value
\p\()_pulled:
    bit $DD00
    bvc \p\()_next          ; CLK pulled: end of the bit
    dex
    bne \p\()_pulled
    dey
    bne \p\()_pulled
    jmp \p\()_timeout
\p\()_next:
    dec \count
    bne \p\()_bit
    lda $DD00
    ora #$20                ; pull DATA: frame acknowledgement
    sta $DD00
    lda \value
    ldx \eoi
    rts

\p\()_timeout:
    lda \value
    ldx #2
    rts
.endm
