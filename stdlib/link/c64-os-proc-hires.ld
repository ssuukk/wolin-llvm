/* C64 REU-swapped hires-UI user process (.wproc) linker script.
 *
 * Same as c64-os-proc.ld, with VIC bank 2 hires buffers reserved inside the
 * process window:
 *   $5000-$500F  .wproc header (flags bit 2 set: hires UI)
 *   $5010-$7FFF  Code, rodata, data
 *   $8000-$83FF  Hires screen RAM (1 KiB hole, VIC bank 2 offset $0000)
 *   $8400-$9FFF  .bss / .noinit
 *   $A000-$BFFF  Hires bitmap (8 KiB hole, VIC bank 2 offset $2000)
 *   $C000-$C7FF  memEnd floor (window swap covers through $BFFF)
 */

__rc0 = 0x0002;
INCLUDE imag-regs.ld

__proc_zp_start = 0x0050;
__proc_zp_end = 0x0090;
__proc_flags = 0x04;
__proc_header_start = 0x5000;

MEMORY {
    zp       : ORIGIN = 0x0050, LENGTH = 0x0040
    ram (rw) : ORIGIN = 0x5000, LENGTH = 0x7800
}

REGION_ALIAS("c_readonly", ram)
REGION_ALIAS("c_writeable", ram)

SECTIONS {
    .wproc_header 0x5000 : {
        BYTE(0x57)
        BYTE(0x50)
        BYTE(0x01)
        BYTE(__proc_flags)
        SHORT(_start)
        SHORT(__proc_load_end)
        SHORT(__proc_mem_end)
        SHORT(__zp_data_load_start)
        BYTE(__zp_data_size)
        BYTE(__zp_bss_size)
        SHORT(0)
        __proc_header_end = .;
    } >ram

    . = 0x5010;
    /DISCARD/ : { *(.init.250) }
    INCLUDE text.ld
    INCLUDE rodata.ld
    INCLUDE zp-data.ld
    INCLUDE data.ld
    . = ALIGN(., 2);
    __proc_load_end = .;
    ASSERT(__proc_load_end <= 0x8000, "hires process code/data exceeds $7FFF")
    __hires_screen_start = 0x8000;
    __hires_screen_end = 0x8400;
    . = 0x8400;

    INCLUDE zp-bss.ld
    .zp (NOLOAD) : {
        __zp_noinit_start = .;
        INCLUDE zp-noinit-sections.ld
        __zp_noinit_end = .;
    } >zp
    __zp_noinit_size = __zp_noinit_end - __zp_noinit_start;

    INCLUDE bss.ld

    .noinit (NOLOAD) : {
        __noinit_start = .;
        *(.noinit .noinit.* NULL INIT ZPSAVE)
        __noinit_end = .;
        __heap_start = ALIGN(., 2);
    } >c_writeable
    __noinit_size = __noinit_end - __noinit_start;
    ASSERT(. <= 0xA000, "hires process bss/noinit exceeds $9FFF")
    __hires_bitmap_start = 0xA000;
    __hires_bitmap_end = 0xC000;
    . = 0xC000;
    __proc_mem_end = ALIGN(., 256);
}

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
