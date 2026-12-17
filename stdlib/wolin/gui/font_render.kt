package wolin.gui

// Pixel-aligned, clipped character & string renderer for the resident 864-byte
// system font (`font_data.kt`).
//
// Targets any C64 cell-row-ordered hires bitmap row buffer (8 consecutive bytes
// per 8-pixel cell), so the same routines render directly into:
//   - live VIC Bank 3 ($E000 + row * 320) for Top Menu Bar and window title bars
//   - the Window Server's 320-byte REU cell-row working cache (`guiRowBuf`)

// Compute advance width of one ASCII character under [style].
fun guiCharAdvance(ch: ubyte, style: ubyte): ubyte {
    if ((style & FontStyle.MONO8) != 0) return 8
    if ((style & FontStyle.MONO) != 0) return 6
    val idx: ubyte = if (ch >= GUI_FONT_FIRST && ch <= GUI_FONT_LAST) ch - GUI_FONT_FIRST else 0
    var adv: ubyte = GUI_FONT_WIDTHS[idx]
    if ((style & FontStyle.BOLD) != 0 && ch != 0x20 && adv < 8) {
        adv++
    }
    return adv
}

// Measure total pixel width of [buf][0..len-1] rendered under [style].
noinline fun guiMeasureText(buf: ubyte[], len: ubyte, style: ubyte): uword {
    var total: uword = 0
    var i: ubyte = 0
    while (i < len) {
        total = total + guiCharAdvance(buf[i], style).toUword()
        i++
    }
    return total
}

// Measure total pixel width of bytes at [bufAddr]..[bufAddr+len-1] (works with
// fixed-address transfer buffers like guiSysBatchBuf at $0300).
noinline fun guiMeasureTextAddr(bufAddr: uword, len: ubyte, style: ubyte): uword {
    var buf: ubyte[uword]^bufAddr
    var total: uword = 0
    var i: ubyte = 0
    while (i < len) {
        total = total + guiCharAdvance(buf[i.toUword()], style).toUword()
        i++
    }
    return total
}

// Render one scanline slice [glyphStartRow..glyphEndRow] (inclusive, 0..7) of a
// single character [ch] at pixel [x] into a single C64 cell-row buffer
// [rowBufAddr] (size `clipW / 8 * 8` bytes). [dstY0] is the starting scanline
// inside that cell row (0..7).
//
// Returns the character's pixel advance width.
noinline fun guiDrawGlyphSliceToRow(
    rowBufAddr: uword,
    clipW: uword,
    x: uword,
    dstY0: ubyte,
    ch: ubyte,
    style: ubyte,
    glyphStartRow: ubyte,
    glyphEndRow: ubyte
): ubyte {
    val adv: ubyte = guiCharAdvance(ch, style)
    if (x >= clipW) return adv

    val idx: ubyte = if (ch >= GUI_FONT_FIRST && ch <= GUI_FONT_LAST) ch - GUI_FONT_FIRST else 0
    val glyphBase: uword = idx.toUword() shl 3
    val bold: bool = (style & FontStyle.BOLD) != 0
    val invert: bool = (style & FontStyle.INVERT) != 0

    val cellX: uword = x ushr 3
    val shift: ubyte = (x & 7).toUbyte()
    val cellOff0: uword = cellX shl 3
    val hasRightCell: bool = shift != 0 && ((cellX + 1) shl 3) < clipW

    // Clip bits that extend past clipW (always a multiple of 8 for cell-aligned windows,
    // but safe for arbitrary clipW as well).
    var rowBuf: ubyte[uword]^rowBufAddr
    var gr: ubyte = glyphStartRow
    var dy: ubyte = dstY0
    while (gr <= glyphEndRow && dy < 8) {
        var bits: ubyte = GUI_FONT_GLYPHS[glyphBase + gr.toUword()]
        if (bold) {
            bits = bits | (bits ushr 1)
        }
        if (bits != 0) {
            val leftBits: ubyte = bits ushr shift
            val at0: uword = cellOff0 + dy.toUword()
            if (invert) {
                rowBuf[at0] = rowBuf[at0] & ~leftBits
            } else {
                rowBuf[at0] = rowBuf[at0] | leftBits
            }
            if (hasRightCell) {
                val rightBits: ubyte = bits shl (8 - shift)
                if (rightBits != 0) {
                    val at1: uword = cellOff0 + 8 + dy.toUword()
                    if (invert) {
                        rowBuf[at1] = rowBuf[at1] & ~rightBits
                    } else {
                        rowBuf[at1] = rowBuf[at1] | rightBits
                    }
                }
            }
        }
        gr++
        dy++
    }
    return adv
}

// Render an entire string [buf][0..len-1] aligned to a single C64 cell row
// [rowBufAddr] (ySub = 0, full 8 scanlines). Ideal for Top Menu Bar and window
// title bars directly in live VIC Bank 3 ($E000 + row * 320).
noinline fun guiDrawTextToCellRow(
    rowBufAddr: uword,
    clipW: uword,
    startX: uword,
    buf: ubyte[],
    len: ubyte,
    style: ubyte
): uword {
    var cx: uword = startX
    var i: ubyte = 0
    while (i < len && cx < clipW) {
        val adv: ubyte = guiDrawGlyphSliceToRow(rowBufAddr, clipW, cx, 0, buf[i], style, 0, 7)
        cx = cx + adv.toUword()
        i++
    }
    return cx
}
