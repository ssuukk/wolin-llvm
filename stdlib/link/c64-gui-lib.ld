/* C64 no-KERNAL hires graphical OS shared library (.wlib / WL1) linker script.
 *
 * Memory layout (read-only, stateless, reentrant):
 *   $0002-$0021  Shared LLVM-MOS imaginary registers __rc0..__rc31 (swapped per task)
 *   (no private ZP, no .data, no .bss, no .noinit — all locals live on per-task
 *    soft stack $C800-$CFFF so libraries are 100% preemption-safe & reentrant)
 *   $A000-$A00F  16-byte WL1 header:
 *                  $A000..$A001  'W', 'L' (0x57, 0x4C)
 *                  $A002         version (1)
 *                  $A003         slot (0..7)
 *                  $A004..$A005  codeSize (bytes from $A000..__wlib_end, <= 8192)
 *                  $A006         pages (ceil(codeSize / 256), 1..32)
 *                  $A007         exportCount (0..255)
 *                  $A008..$A00F  8-byte uppercase ASCII name (space-padded)
 *   $A010+       3-byte-per-export JMP vector table (export k at $A010 + k*3)
 *   ...-$BFFF    .text and .rodata (8,192 bytes max including header & vectors)
 *
 * Output is a PRG-style binary: 2-byte load address $A000 followed by the
 * image bytes starting at $A000. Stored in REU Bank 6 at slot * $2000.
 */

__rc0 = 0x0002;
INCLUDE imag-regs.ld

__wlib_base = 0xA000;
__wlib_limit = 0xC000;

MEMORY {
    zp       : ORIGIN = 0x0080, LENGTH = 0x0000
    ram (rx) : ORIGIN = 0xA000, LENGTH = 0x2000
}

REGION_ALIAS("c_readonly", ram)
REGION_ALIAS("c_writeable", ram)

SECTIONS {
    .wlib_header 0xA000 : {
        BYTE(0x57)
        BYTE(0x4C)
        BYTE(0x01)
        KEEP(*(.wlib_slot))
        SHORT(__wlib_size)
        BYTE(__wlib_pages)
        KEEP(*(.wlib_meta))
        __wlib_header_end = .;
        KEEP(*(.wlib_vectors))
        __wlib_vectors_end = .;
    } >ram
    ASSERT(__wlib_header_end == 0xA010, "WL1 header must be exactly 16 bytes ($A000-$A00F)")

    /DISCARD/ : { *(.init.250) }
    INCLUDE text.ld
    INCLUDE rodata.ld
    __wlib_end = .;

    INCLUDE data.ld
    INCLUDE bss.ld

    .noinit (NOLOAD) : {
        __noinit_start = .;
        *(.noinit .noinit.* NULL INIT ZPSAVE)
        __noinit_end = .;
    } >c_writeable
    __noinit_size = __noinit_end - __noinit_start;

    __wlib_size = __wlib_end - __wlib_base;
    __wlib_pages = (__wlib_size + 255) / 256;

    ASSERT(SIZEOF(.data) == 0, "WLIB must be stateless (.data != 0)")
    ASSERT(SIZEOF(.bss) == 0, "WLIB must be stateless (.bss != 0)")
    ASSERT(__noinit_size == 0, "WLIB must be reentrant/stateless (.noinit != 0)")
    ASSERT(__wlib_end <= __wlib_limit, "WLIB exceeds 8 KiB window ($A000-$BFFF)")
}

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
