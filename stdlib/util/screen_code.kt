package wolin

// The screen code for a PETSCII byte.
//
// Screen RAM holds screen codes, not PETSCII: the VIC-II indexes the
// character ROM by the screen code, and the two differ. CHROUT converts
// between them on the way to the screen, so a program that writes screen
// RAM directly has to convert itself.
//
// The mapping was measured on a C64: every PETSCII byte was sent through
// CHROUT and the resulting screen RAM read back.
//
// The $40 bit carries the case, which is why the halves of the range swap:
// PETSCII $41 is a lowercase 'a' and screen code $41 is an uppercase 'A'.
fun screenCode(p: ubyte): ubyte {
    if (p >= 0x20 && p <= 0x3F) { return p }
    if (p >= 0x40 && p <= 0x5F) { return p - 0x40 }
    if (p >= 0x60 && p <= 0x7F) { return p - 0x20 }
    if (p >= 0x80 && p <= 0x9F) { return 0x00 }
    if (p >= 0xA0 && p <= 0xBF) { return p - 0x40 }
    if (p >= 0xC0 && p <= 0xFE) { return p - 0x80 }
    // The KERNAL maps $FF to $5E rather than $7F.
    return 0x5E
}
