package c64.hires

// Byte offset of pixel row y inside the VIC hi-res cell layout:
// (y / 8) * 320 + (y % 8). The remaining offset for a pixel is
// (x & 0xf8), plus 256 for x >= 256.
const val rowTable: uword[ubyte, 200] = { y ->
    (y.toUword() / 8) * 320 + (y.toUword() % 8)
}

// Bit for x % 8: leftmost pixel of a byte is bit 7.
const val bitMask: ubyte[ubyte, 8] = { x -> 0x80 shr x }

// Masks for a horizontal span inside one byte.
// leftMask[k] keeps pixels k..7; rightMask[k] keeps pixels 0..k.
const val leftMask: ubyte[ubyte, 8] = { k -> 0xff shr k }
const val rightMask: ubyte[ubyte, 8] = { k -> 0xff xor (0x7f shr k) }
