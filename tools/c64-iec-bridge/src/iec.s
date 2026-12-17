; Standard IEC byte reception, listener side (see iec.rs, receive_byte).
;
; In assembly rather than Rust for the same reason as jiffy.s: the loops
; must stay tight. A stock 1541 holds each bit on the bus for a few tens
; of microseconds and the VIC-II steals ~40 cycles on every badline; the
; compiled Rust loop (~20 cycles per poll plus a call between the EOI
; handshake and the first bit) missed a bit now and then, always on the
; last byte of a reply (the one with EOI), seen under VICE on 2026-09-30
; with the drive already waiting for the frame acknowledgement.
;
; Same sequence as the KERNAL's ACPTR, with timeouts:
; - release DATA (ready for data), then wait up to 256 us (CIA2 Timer B)
;   for the talker to pull CLK;
; - no CLK within 256 us: EOI. Acknowledge it (DATA pulled ~60 us), then
;   wait again, same code; a second timeout is an error;
; - 8 bits: wait for CLK released (bit valid), read DATA, wait for CLK
;   pulled. Polls are `bit $DD00` (V = CLK IN) with a 16-bit X/Y counter:
;   11 cycles per poll, ~0.7 s timeout;
; - pull DATA: frame acknowledgement, the byte is ours.
;
; Call with interrupts masked, DATA pulled by us and CLK released by the
; talker (it has a byte ready). Returns A = byte, X = 0 (ok), 1 (ok, EOI)
; or 2 (timeout). A, X and Y are caller-saved (llvm-mos convention).
; Zero page is never touched: data in a .data section of its own.
;
; The code itself is the IEC_RX macro (src/iec_rx.inc), shared with the
; launcher's loader (src/launch.s).

    .include "iec_rx.inc"

    .section .data.c64_iec,"aw",@progbits
rx_eoi:
    .byte 0
rx_count:
    .byte 0
rx_value:
    .byte 0
tx_value:
    .byte 0
tx_flags:
    .byte 0
tx_jiffy:
    .byte 0
tx_tries:
    .byte 0
in_tries:
    .byte 0
.ifdef JIFFYDOS
in_value:
    .byte 0
.endif

    .section .text.c64_iec,"ax",@progbits
c64_iec_rx:
    IEC_RX rx, rx_eoi, rx_count, rx_value

; Receives a byte, we are the listener and hold DATA (iec.rs, rx), sprites
; off (iec.rs, SpritesOff). A = 1: JiffyDOS (assembled with JIFFYDOS),
; otherwise standard. Returns A = byte, X = 0 (ok), 1 (ok, EOI), 2
; (timeout) or 3 (NMI during a JiffyDOS byte: it may be wrong).
;
; Standard: wait up to ~2 s (3 slices of ~0.7 s, interrupts enabled) for
; the talker to release CLK, a drive may be reading a sector or moving
; the head; then c64_iec_rx, interrupts masked.
    .globl c64_iec_in
c64_iec_in:
.ifdef JIFFYDOS
    lsr
    bcs in_fast
.endif
    lda #3
    sta in_tries
in_slice:
    ldx #0
    ldy #0
in_wait:
    bit $DD00
    bvs in_std              ; CLK released: a byte is ready
    dex
    bne in_wait
    dey
    bne in_wait
    dec in_tries
    bne in_slice
in_timeout:
    ldx #2
    rts
in_std:
    php
    sei
    jsr c64_iec_rx
    plp                     ; A and X kept
    rts

.ifdef JIFFYDOS
    ; JiffyDOS: c64_jiffy_rx (src/jiffy.s), up to 14 times (~0.7 s each)
    ; while the drive is not ready, then the byte from the 4 samples
    ; (bits 7-6 of each: b1 b0, b3 b2, b5 b4, b7 b6).
in_fast:
    lda $DD00
    and #$07                ; idle, and idle + DATA pulled
    sta c64_jiffy_out
    ora #$20
    sta c64_jiffy_out+6
    lda #14
    sta in_tries
in_fast_try:
    jsr c64_jiffy_rx
    cmp #1
    bne in_fast_got
    dec in_tries
    bne in_fast_try
    beq in_timeout
in_fast_got:
    ldx #3
    cmp #0
    bne in_fast_end         ; NMI during the byte
    ldy #0
    tya
in_fast_bits:
    lsr
    lsr
    sta in_value
    lda c64_jiffy_in,y
    and #$C0
    ora in_value
    iny
    cpy #4
    bne in_fast_bits
    ldx #0
    bit c64_jiffy_in+4      ; V = CLK IN: released = EOI
    bvc in_fast_end
    inx
in_fast_end:
    rts
.endif

; Standard IEC byte emission, talker side (see iec.rs, send_byte), in
; assembly for size (the Rust version took ~600 bytes) and so that the bit
; timing no longer depends on the compiled code.
;
; - release CLK (ready to send), then wait for every listener to
;   release DATA (a busy drive can take seconds): up to 14 slices of
;   ~0.7 s, ~10 s in all, interrupts masked during each slice and
;   restored between them. Masked because an ISR (~400 us) between "DATA
;   released" and "CLK pulled again" would look like an EOI to the drive
;   (256 us timeout), which happened intermittently when writing several
;   blocks; in slices because less than one second masked loses no
;   second on the clock (counted on the CIA1 TOD);
; - EOI: CLK not pulled again; the listener acknowledges after 200 us by
;   pulling then releasing DATA;
; - pull CLK, ~125 cycles to the first bit: a stock 1541 waits for this
;   pull in a ~58-cycle loop and must not miss it (seen on 2026-09-30);
; - 8 bits, LSB first: DATA set, ~70 cycles, CLK released (bit valid),
;   ~60 cycles, CLK pulled and DATA released. A JiffyDOS 1541 that waits
;   more than ~190 us for a bit runs its detection on the bits so far:
;   the loop stays short;
; - JiffyDOS (probe flag, assembled with JIFFYDOS): before the last bit,
;   CLK held and DATA released, wait ~400 us; a JiffyDOS drive pulls DATA
;   then releases it;
; - wait for DATA pulled: the listener acknowledges the byte.
; Short waits are polls of 11 cycles counted in X: 256 turns, ~2.8 ms
; (the protocol asks for 1 ms at most).
;
; With the JiffyDOS flag (bit 2, assembled with JIFFYDOS): the byte goes
; through c64_jiffy_tx (src/jiffy.s) instead, see tx_fast.
;
; Call with CLK pulled by us. A = byte, X = flags (bit 0 EOI, bit 1
; JiffyDOS probe, bit 2 JiffyDOS transfer). Returns A = 0 (ok), 1 (ok,
; the drive speaks JiffyDOS), 2 (timeout) or 3 (NMI during a JiffyDOS
; byte); CLK pulled on exit. The interrupt mask is the caller's again on
; exit. Zero page is never touched.
    .globl c64_iec_tx
c64_iec_tx:
    sta tx_value
    stx tx_flags
    lda #0
    sta tx_jiffy
    lda #14
    sta tx_tries
.ifdef JIFFYDOS
    txa
    and #4
    bne tx_fast
.endif
tx_slice:
    php
    sei
    jsr tx_byte
    plp                     ; the caller's interrupt mask
    cmp #3
    bne tx_end
    dec tx_tries
    bne tx_slice
    lda #2
tx_end:
    rts

.ifdef JIFFYDOS
    ; JiffyDOS: the $DD00 values of c64_jiffy_tx (bit set = line pulled):
    ; 0 idle, 1-4 the pairs (b4 b5) (b6 b7) (b3 b1) (b2 b0), CLK first,
    ; 5 CLK pulled (released: EOI), 6 idle + DATA, 7 idle + CLK. Then up
    ; to 14 attempts (~0.7 s each) while the drive is not ready: right
    ; after an OPEN for writing, a 1541 can stay busy for more than 2 s.
tx_fast:
    lda $DD00
    and #$07
    sta c64_jiffy_out
    ora #$20
    sta c64_jiffy_out+6
    eor #$30
    sta c64_jiffy_out+7
    sta c64_jiffy_out+5
    lsr tx_flags            ; C = EOI
    bcc tx_fast_pairs
    lda c64_jiffy_out
    sta c64_jiffy_out+5
tx_fast_pairs:
    lda tx_value
    and #$30                ; b4 -> CLK, b5 -> DATA
    ora c64_jiffy_out
    sta c64_jiffy_out+1
    lda tx_value
    lsr
    lsr
    and #$30                ; b6, b7
    ora c64_jiffy_out
    sta c64_jiffy_out+2
    lda tx_value
    asl                     ; b << 1: b3 -> CLK
    tax
    and #$10
    sta c64_jiffy_out+3
    txa
    asl                     ; b << 2: b2 -> CLK
    tax
    and #$10
    sta c64_jiffy_out+4
    txa
    asl
    asl                     ; b << 4: b1 -> DATA
    tax
    and #$20
    ora c64_jiffy_out+3
    ora c64_jiffy_out
    sta c64_jiffy_out+3
    txa
    asl                     ; b << 5: b0 -> DATA
    and #$20
    ora c64_jiffy_out+4
    ora c64_jiffy_out
    sta c64_jiffy_out+4
tx_fast_try:
    jsr c64_jiffy_tx        ; 0 ok, 1 not ready, 2 timeout, 3 NMI
    cmp #1
    bne tx_fast_end
    dec tx_tries
    bne tx_fast_try
    lda #2
tx_fast_end:
    rts
.endif

    ; One slice; returns 3 if the listeners are still not ready.
tx_byte:
    lda $DD00
    and #$EF
    sta $DD00               ; release CLK: ready to send
    ldx #0
    ldy #0
tx_ready:
    bit $DD00
    bmi tx_go               ; DATA released: the listeners are ready
    dex
    bne tx_ready
    dey
    bne tx_ready
    lda #3
    rts
tx_go:
    lsr tx_flags            ; C = EOI
    bcc tx_clk
    jsr tx_wait_pulled      ; EOI acknowledged by the listener
    jsr tx_wait_released
tx_clk:
    lda $DD00
    ora #$10
    sta $DD00               ; pull CLK
    ldx #3                  ; ~125 cycles to the first bit
    jsr tx_delay
    ldy #8
tx_bit:
.ifdef JIFFYDOS
    cpy #1
    bne tx_send
    lsr tx_flags            ; C = probe, before the last bit
    bcc tx_send
    ldx #37                 ; ~400 us
tx_probe:
    bit $DD00
    bpl tx_detected         ; DATA pulled: JiffyDOS
    dex
    bne tx_probe
    beq tx_send
tx_detected:
    inc tx_jiffy
    jsr tx_wait_released
tx_send:
.endif
    lda $DD00
    and #$DF                ; DATA released: 1
    lsr tx_value
    bcs tx_set
    ora #$20                ; DATA pulled: 0
tx_set:
    sta $DD00
    ldx #10                 ; ~70 cycles
    jsr tx_delay
    and #$EF
    sta $DD00               ; release CLK: bit valid
    ldx #8                  ; ~60 cycles
    jsr tx_delay
    ora #$10
    and #$DF
    sta $DD00               ; pull CLK, release DATA
    dey
    bne tx_bit
    jsr tx_wait_pulled      ; the byte is acknowledged
    lda tx_jiffy
    rts

    ; X turns of 5 cycles, A and Y kept.
tx_delay:
    dex
    bne tx_delay
    rts

    ; Wait for DATA pulled / released. On timeout, leave tx_byte (only
    ; called from it, one return address on the stack) with A = 2.
tx_wait_pulled:
    ldx #0
tx_wait_p:
    bit $DD00
    bpl tx_wait_ok
    dex
    bne tx_wait_p
    beq tx_wait_fail
tx_wait_released:
    ldx #0
tx_wait_r:
    bit $DD00
    bmi tx_wait_ok
    dex
    bne tx_wait_r
tx_wait_fail:
    pla
    pla
    lda #2
tx_wait_ok:
    rts
