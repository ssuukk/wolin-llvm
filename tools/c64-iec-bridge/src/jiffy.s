; JiffyDOS fast transfer, cycle-exact core (see jiffy.rs for the protocol
; and the chosen instants).
;
; Separate file rather than asm!/global_asm!: see the top of isr.s for the
; reason (no InlineAsmArch::Mos in this compiler).
;
; Called from Rust (llvm-mos convention: u8 returned in A; A, X, Y are
; caller-saved). Zero page is never touched: the data lives in its own
; .data section, never moved by the linker (a zero-page access would take
; 3 cycles instead of 4 and shift the whole timing).
; Return codes: 0 = OK, 1 = drive not ready, 2 = no acknowledge,
; 3 = NMI (RESTORE) between drive ready and the end: timing is off.
;
; The reception is the JIFFY_RX macro (src/jiffy_rx.inc), shared with the
; launcher's loader (src/launch.s).

    .include "jiffy_rx.inc"

    .section .data.c64_jiffy,"aw",@progbits
    .globl c64_jiffy_out
c64_jiffy_out:              ; 0 idle, 1-4 pairs, 5 end, 6 idle|DATA, 7 idle|CLK
    .fill 8,1,0
    .globl c64_jiffy_in
c64_jiffy_in:                ; 4 samples + EOI state
    .fill 5,1,0
c64_jiffy_nmi:                ; RESTORE_COUNT before the transfer
    .byte 0

    .section .text.c64_jiffy,"ax",@progbits
    ; ---------------- C64 -> drive ----------------
    .globl c64_jiffy_tx
c64_jiffy_tx:
    php
    sei
    ldx #0
    ldy #0
jtx_ready:
    bit $DD00                ; N = DATA IN
    bmi jtx_snap             ; DATA released: drive ready
    dex
    bne jtx_ready
    dey
    bne jtx_ready
    lda #1
    jmp jtx_out
jtx_snap:
    lda RESTORE_COUNT        ; an NMI (RESTORE) during what follows
    sta c64_jiffy_nmi        ; would shift the timing
jtx_go:
    ; Raster sync: only start if the next ~4 lines have no badline (see
    ; jiffy.rs). The drive waits for our edge.
    lda $D011
    bmi jtx_start             ; line >= 256: bottom border
    lda $D012
    cmp #$30
    bcc jtx_start             ; top border
    cmp #$F8
    bcs jtx_start             ; bottom border
    and #$07
    cmp #$04
    bcc jtx_go                ; lines 0-3 (mod 8): badline too close
jtx_start:
    nop                       ; drive arming delay (tunable)
    nop
    nop
    nop
    lda c64_jiffy_out
    sta $DD00                 ; t=0: CLK released
    lda c64_jiffy_out+1
    jmp jtx_d1                ; jmp to the next line: 3 cycles, for odd gaps
jtx_d1:
    sta $DD00                 ; +11: b4 b5
    lda c64_jiffy_out+2
    jmp jtx_d2
jtx_d2:
    nop
    sta $DD00                 ; +24: b6 b7
    lda c64_jiffy_out+3
    jmp jtx_d3
jtx_d3:
    sta $DD00                 ; +35: b3 b1
    lda c64_jiffy_out+4
    jmp jtx_d4
jtx_d4:
    nop
    sta $DD00                 ; +48: b2 b0
    lda c64_jiffy_out+5
    jmp jtx_d5
jtx_d5:
    nop
    sta $DD00                 ; +61: CLK pulled, or released for EOI
    ldx #0
jtx_ack:
    bit $DD00
    bpl jtx_acked             ; DATA pulled: byte accepted
    dex
    bne jtx_ack
    lda #2
    jmp jtx_out
jtx_acked:
    lda c64_jiffy_out+7
    sta $DD00                 ; take CLK back (needed after an EOI)
    lda RESTORE_COUNT
    cmp c64_jiffy_nmi
    beq jtx_ok
    lda #3                    ; NMI during the transfer
    jmp jtx_out
jtx_ok:
    lda #0
jtx_out:
    plp
    rts
    ; ---------------- drive -> C64 ----------------
    .globl c64_jiffy_rx
c64_jiffy_rx:
    JIFFY_RX jrx, c64_jiffy_out, c64_jiffy_in, c64_jiffy_nmi, RESTORE_COUNT
