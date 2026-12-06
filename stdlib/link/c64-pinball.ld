/* C64 Ultimate Pinball PRG file linker script (VIC Bank 2 top-packed memory map).
 *
 * Memory layout:
 *   $0801-$AFFF  Program code, LUTs, soft-float routines, and .bss (LENGTH = 0xA7FF)
 *   $B000-$B3FF  VIC Bank 2 Screen RAM (1000 bytes + sprite ptrs $B3F8-$B3FF)
 *   $B400-$B7FF  VIC Bank 2 Sprite shapes (blocks 208-220)
 *   $B800-$BFFF  VIC Bank 2 Custom Hires Charset (256 x 8 = 2048 bytes, $BFFF = $00)
 *   $C000-$CC7F  tileNormal (40x80 = 3200 bytes)
 *   $CC80-$CFFF  C soft stack growing down from $D000 (896 bytes)
 *   $D000-$DFFF  VIC-II / SID / CIA / Color RAM I/O
 *   $E000-$EC7F  playfieldScreen (40x80 = 3200 bytes, KERNAL banked out via $01=$35)
 *   $EC80-$F8FF  playfieldMeta ((tileKind << 4) | color, 40x80 = 3200 bytes)
 *   $FFFA-$FFFF  6502 hardware NMI / RESET / IRQ vectors
 */

__basic_zp_start = 0x0002;
__basic_zp_end = 0x0090;

MEMORY {
    ram (rw) : ORIGIN = 0x0801, LENGTH = 0xA7FF
}

INCLUDE commodore.ld

INPUT(unmap-basic.o)

/* The soft stack grows down from $D000 toward $B200. */
__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
