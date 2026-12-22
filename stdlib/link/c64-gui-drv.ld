/* C64 no-KERNAL hires graphical OS loadable resident driver (WMD1) linker script.
 *
 * Memory layout:
 *   $0002-$0021  Shared LLVM-MOS imaginary registers __rc0..__rc31
 *   (no private ZP — kernel owns $0022-$007F, processes own $0080-$00F9)
 *   $5D00-$5D0F  16-byte WMD1 header:
 *                  $5D00: JMP drvInit
 *                  $5D03: JMP drvPoll
 *                  $5D06: 'M','D', abiVersion(1), flags, 6-byte ASCII name
 *   $5D10-$5FFF  Driver code, rodata, data, bss, noinit (752 bytes max)
 *
 * Output is a PRG-style image: two-byte load address $5D00 followed by the
 * image bytes starting at $5D00. The kernel loader zeroes $5D00-$5FFF before
 * copying the driver payload, so .bss starts zero-initialized without crt0.
 */

__rc0 = 0x0002;
INCLUDE imag-regs.ld

__drv_slot_start = 0x5D00;
__drv_slot_end = 0x6000;

MEMORY {
    zp       : ORIGIN = 0x0080, LENGTH = 0x0000
    ram (rw) : ORIGIN = 0x5D00, LENGTH = 0x0300
}

REGION_ALIAS("c_readonly", ram)
REGION_ALIAS("c_writeable", ram)

SECTIONS {
    .wmd_header 0x5D00 : {
        KEEP(*(.wmd_header))
        KEEP(*(.wmd_meta))
        __drv_header_end = .;
    } >ram
    ASSERT(__drv_header_end == 0x5D10, "WMD1 driver header must be exactly 16 bytes ($5D00-$5D0F)")

    /DISCARD/ : { *(.init.250) }
    INCLUDE text.ld
    INCLUDE rodata.ld
    INCLUDE data.ld
    __drv_load_end = .;

    INCLUDE bss.ld

    .noinit (NOLOAD) : {
        __noinit_start = .;
        *(.noinit .noinit.* NULL INIT ZPSAVE)
        __noinit_end = .;
    } >c_writeable
    __noinit_size = __noinit_end - __noinit_start;

    ASSERT(. <= 0x6000, "GUI driver exceeds 768-byte resident slot ($5D00-$5FFF)")
}

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
