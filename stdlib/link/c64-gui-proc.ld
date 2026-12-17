/* C64 no-KERNAL hires graphical OS user process (.wproc) linker script.
 *
 * Memory layout:
 *   $0002-$0021  LLVM-MOS imaginary registers __rc0..__rc31 (swapped per task)
 *   $0080-$00F9  Process-private .zp.data, .zp.bss, .zp.noinit (122 bytes)
 *   $6000-$600F  .wproc header ("WP", flags bit 3 = GUI app / server)
 *   $6010-$BFFF  Contiguous code, rodata, data, bss, noinit, heap (24 KiB)
 *   $C800-$CFFF  Active task soft stack (2 KiB, outside the swapped window)
 *
 * Output is a PRG-style image: two-byte load address $6000 followed by the
 * image bytes starting at $6000.
 */

__rc0 = 0x0002;
INCLUDE imag-regs.ld

__proc_zp_start = 0x0080;
__proc_zp_end = 0x00FA;
__proc_flags = 0x08;
__proc_header_start = 0x6000;

MEMORY {
    zp       : ORIGIN = 0x0080, LENGTH = 0x007A
    ram (rw) : ORIGIN = 0x6000, LENGTH = 0x6000
}

REGION_ALIAS("c_readonly", ram)
REGION_ALIAS("c_writeable", ram)

SECTIONS {
    .wproc_header 0x6000 : {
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

    . = 0x6010;
    /DISCARD/ : { *(.init.250) }
    INCLUDE text.ld
    INCLUDE rodata.ld
    INCLUDE zp-data.ld
    INCLUDE data.ld
    __proc_load_end = .;
    . = ALIGN(., 2);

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

    __proc_mem_end = ALIGN(., 256);
    ASSERT(__proc_mem_end <= 0xC000, "GUI process exceeds $BFFF")
}

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
