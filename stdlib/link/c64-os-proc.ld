/* C64 REU-swapped user process (.wproc) linker script.
 *
 * Memory layout:
 *   $0002-$0021  LLVM-MOS imaginary registers __rc0..__rc31 (swapped per task)
 *   $0050-$008F  Process-private .zp.data, .zp.bss, .zp.noinit (64 bytes)
 *   $5000-$500F  .wproc header ("WP" + ABI/entry/loadEnd/memEnd/ZP metadata)
 *   $5010-$C7FF  Code, rodata, data, bss, noinit, heap
 *   $C800-$CFFF  Active task soft stack (2 KiB, outside the swapped window)
 *
 * Output is a PRG-style image: two-byte load address $3000 followed by the
 * image bytes starting at $3000.
 */

__rc0 = 0x0002;
INCLUDE imag-regs.ld

__proc_zp_start = 0x0050;
__proc_zp_end = 0x0090;
__proc_flags = 0x00;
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
}

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
