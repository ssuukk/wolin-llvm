; Minimal interrupt masking glue and RESTORE_COUNT symbol for c64-iec-bridge.
; Adapted from sebastien.bechet's c64-nokernal (MIT License).
; Zero page is never touched.

    .section .bss.c64_iec_glue,"aw",@nobits
    .globl RESTORE_COUNT
RESTORE_COUNT:
    .byte 0

    .section .text.mos_irq,"ax",@progbits
    .globl mos_irq_save
mos_irq_save:
    php
    pla                     ; previous P register in A (bit 2 = I)
    sei
    rts

    .globl mos_sei
mos_sei:
    sei
    rts

    .globl mos_cli
mos_cli:
    cli
    rts
