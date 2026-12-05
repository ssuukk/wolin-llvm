/* C64 all-RAM PRG file linker script.
 *
 * Allows code and data across $0801-$FFFF (62 KiB) with BASIC unmapped at
 * startup. The soft stack grows down from $D000 through $C000-$CFFF so stack
 * accesses stay safely in RAM even before main() adjusts $01 to bank out I/O
 * or KERNAL ROM.
 */

__basic_zp_start = 0x0002;
__basic_zp_end = 0x0090;

MEMORY {
    ram (rw) : ORIGIN = 0x0801, LENGTH = 0xF7FF
}

INCLUDE commodore.ld

INPUT(unmap-basic.o)

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
