/* C64 hires PRG file linker script.
 *
 * The main RAM region ends at $C000: $C000-$CFFF is the soft stack,
 * $D000-$DFFF is I/O and $E000-$FFFF holds the hires bitmap under the
 * KERNAL. Code and data must not be placed in the stack or bitmap region.
 */

__basic_zp_start = 0x0002;
__basic_zp_end = 0x0090;

MEMORY {
    ram (rw) : ORIGIN = 0x0801, LENGTH = 0xB7FF
}

INCLUDE commodore.ld

INPUT(unmap-basic.o)

/* The soft stack grows down from $D000 through $C000-$CFFF. */
__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
