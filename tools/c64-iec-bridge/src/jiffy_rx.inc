; JiffyDOS byte reception: the body of c64_jiffy_rx (src/jiffy.s, see
; there and jiffy.rs for the protocol and the sampling instants), as a
; macro so that the launcher's loader (src/launch.s) runs the same
; cycle-exact code from its own address, with its own variables.
;
; JIFFY_RX p, out, in, saved, count
;   p      prefix of the labels, unique per instance
;   out    8 bytes: out+0 = $DD00 idle, out+6 = idle with DATA pulled
;   in     5 bytes: the 4 samples (b0 b1) (b2 b3) (b4 b5) (b6 b7) and EOI
;   saved  1 byte: copy of `count` at the start of the byte
;   count  1 byte incremented by the NMI handler (RESTORE)
; None of them in zero page: a zero-page access would shift the timing.
;
; Returns A = 0 (ok), 1 (drive not ready), 3 (NMI during the transfer).

.macro JIFFY_RX p, out, in, saved, count
    php
    sei
    ldx #0
    ldy #0
\p\()_ready:
    bit $DD00                 ; V = CLK IN
    bvs \p\()_snap              ; CLK released: byte available
    dex
    bne \p\()_ready
    dey
    bne \p\()_ready
    lda #1
    jmp \p\()_out
\p\()_snap:
    lda \count
    sta \saved
\p\()_go:
    lda $D011                 ; same raster sync as when sending
    bmi \p\()_start
    lda $D012
    cmp #$30
    bcc \p\()_start
    cmp #$F8
    bcs \p\()_start
    and #$07
    cmp #$04
    bcc \p\()_go
\p\()_start:
    nop                       ; drive arming delay (tunable)
    nop
    nop
    nop
    nop
    nop
    nop
    nop
    nop
    nop
    lda \out
    sta $DD00                 ; t=0: DATA released
    nop
    nop
    nop
    nop
    nop
    nop
    lda $DD00                 ; +16: b0 b1
    sta \in
    nop
    lda $DD00                 ; +26: b2 b3
    sta \in+1
    jmp \p\()_d1
\p\()_d1:
    lda $DD00                 ; +37: b4 b5
    sta \in+2
    jmp \p\()_d2
\p\()_d2:
    lda $DD00                 ; +48: b6 b7
    sta \in+3
    jmp \p\()_d3
\p\()_d3:
    lda $DD00                 ; +59: EOI?
    sta \in+4
    lda \out+6
    sta $DD00                 ; DATA pulled: acknowledge / busy
    lda \count
    cmp \saved
    beq \p\()_ok
    lda #3                    ; NMI during the transfer
    jmp \p\()_out
\p\()_ok:
    lda #0
\p\()_out:
    plp
    rts
.endm
