package wolin.gui

// Pixel-aligned, clipped UTF-8 character & string renderer backed by either:
//   - `font_reu.kt` (REU Bank 0 WFN1 UTF-8 font + 32-glyph RAM cache, used by gui_server)
//   - `font_data.kt` (resident 864-byte ASCII table, used by standalone non-REU tests)
//
// Targets any C64 cell-row-ordered hires bitmap row buffer (8 consecutive bytes
// per 8-pixel cell), so the same routines render directly into:
//   - live VIC Bank 3 ($E000 + row * 320) for Top Menu Bar and window title bars
//   - the Window Server's 320-byte REU cell-row working cache (`guiRowBuf`)

@section(".bss") var guiUtf8LastStep: ubyte = 0

// Decode one UTF-8 BMP codepoint from raw memory at [bufAddr + pos .. end - 1].
// Sets `guiUtf8LastStep` to the byte length consumed (1..3).
noinline fun guiUtf8DecodeAddr(bufAddr: uword, pos: uword, end: uword): uword {
    var buf: ubyte[uword]^bufAddr
    val b0: ubyte = buf[pos]
    if ((b0 & 0x80) == 0) {
        guiUtf8LastStep = 1
        return b0.toUword()
    }
    if ((b0 & 0xe0) == 0xc0 && pos + 1 < end) {
        val b1: ubyte = buf[pos + 1]
        guiUtf8LastStep = 2
        return ((b0 & 0x1f).toUword() shl 6) | (b1 & 0x3f).toUword()
    }
    if ((b0 & 0xf0) == 0xe0 && pos + 2 < end) {
        val b1: ubyte = buf[pos + 1]
        val b2: ubyte = buf[pos + 2]
        guiUtf8LastStep = 3
        return ((b0 & 0x0f).toUword() shl 12) |
            ((b1 & 0x3f).toUword() shl 6) |
            (b2 & 0x3f).toUword()
    }
    guiUtf8LastStep = 1
    return 0x003f
}

// Compute advance width of one Unicode codepoint [cp] under [style].
noinline fun guiCpAdvance(cp: uword, style: ubyte): ubyte {
    if ((style & FontStyle.MONO8) != 0) return 8
    if ((style & FontStyle.MONO) != 0) return 6
    val slot: ubyte = guiFontLoadSlot(cp)
    var adv: ubyte = guiFontSlotAdv(slot)
    if ((style & FontStyle.BOLD) != 0 && cp != 0x0020 && adv < 8) {
        adv++
    }
    return adv
}

// Compute advance width of one ASCII character under [style].
fun guiCharAdvance(ch: ubyte, style: ubyte): ubyte {
    return guiCpAdvance(ch.toUword(), style)
}

// Measure total pixel width of UTF-8 [buf][0..len-1] rendered under [style].
fun guiMeasureText(buf: ubyte[], len: ubyte, style: ubyte): uword {
    return guiMeasureTextAddr(addrOf(buf), len, style)
}

// Measure total pixel width of UTF-8 bytes at [bufAddr]..[bufAddr+len-1].
noinline fun guiMeasureTextAddr(bufAddr: uword, len: ubyte, style: ubyte): uword {
    var total: uword = 0
    var i: uword = 0
    val end: uword = len.toUword()
    while (i < end) {
        val cp: uword = guiUtf8DecodeAddr(bufAddr, i, end)
        total = total + guiCpAdvance(cp, style).toUword()
        i = i + guiUtf8LastStep.toUword()
    }
    return total
}

// Render one scanline slice [glyphStartRow..glyphEndRow] (inclusive, 0..7) of a
// single Unicode BMP codepoint [cp] at pixel [x] into a single C64 cell-row
// buffer [rowBufAddr]. [dstY0] is the starting scanline inside that cell row (0..7).
//
// Returns the character's pixel advance width.
noinline fun guiDrawCpSliceToRow(
    rowBufAddr: uword,
    clipW: uword,
    x: uword,
    dstY0: ubyte,
    cp: uword,
    style: ubyte,
    glyphStartRow: ubyte,
    glyphEndRow: ubyte
): ubyte {
    val adv: ubyte = guiCpAdvance(cp, style)
    if (x >= clipW) return adv
    val slot: ubyte = guiFontLoadSlot(cp)

    val bold: bool = (style & FontStyle.BOLD) != 0
    val invert: bool = (style & FontStyle.INVERT) != 0

    val cellX: uword = x ushr 3
    val shift: ubyte = (x & 7).toUbyte()
    val cellOff0: uword = cellX shl 3
    val hasRightCell: bool = shift != 0 && ((cellX + 1) shl 3) < clipW

    var rowBuf: ubyte[uword]^rowBufAddr
    var gr: ubyte = glyphStartRow
    var dy: ubyte = dstY0
    while (gr <= glyphEndRow && dy < 8) {
        var bits: ubyte = guiFontSlotRow(slot, gr)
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

// ASCII convenience wrapper for `guiDrawCpSliceToRow`.
fun guiDrawGlyphSliceToRow(
    rowBufAddr: uword,
    clipW: uword,
    x: uword,
    dstY0: ubyte,
    ch: ubyte,
    style: ubyte,
    glyphStartRow: ubyte,
    glyphEndRow: ubyte
): ubyte {
    return guiDrawCpSliceToRow(rowBufAddr, clipW, x, dstY0, ch.toUword(), style, glyphStartRow, glyphEndRow)
}

// Render a UTF-8 string slice [glyphStartRow..glyphEndRow] from raw memory
// [bufAddr + startOff .. + len - 1] at ([startX], [dstY0]) into [rowBufAddr].
noinline fun guiDrawUtf8SliceAddrToRow(
    rowBufAddr: uword,
    clipW: uword,
    startX: uword,
    dstY0: ubyte,
    bufAddr: uword,
    startOff: uword,
    len: ubyte,
    style: ubyte,
    glyphStartRow: ubyte,
    glyphEndRow: ubyte
): uword {
    var cx: uword = startX
    var i: uword = 0
    val end: uword = len.toUword()
    while (i < end && cx < clipW) {
        val cp: uword = guiUtf8DecodeAddr(bufAddr, startOff + i, startOff + end)
        val adv: ubyte = guiDrawCpSliceToRow(
            rowBufAddr, clipW, cx, dstY0, cp, style, glyphStartRow, glyphEndRow
        )
        cx = cx + adv.toUword()
        i = i + guiUtf8LastStep.toUword()
    }
    return cx
}

// Render an entire UTF-8 string [buf][0..len-1] aligned to a single C64 cell row
// [rowBufAddr] (ySub = 0, full 8 scanlines).
fun guiDrawTextToCellRow(
    rowBufAddr: uword,
    clipW: uword,
    startX: uword,
    buf: ubyte[],
    len: ubyte,
    style: ubyte
): uword {
    return guiDrawUtf8SliceAddrToRow(
        rowBufAddr, clipW, startX, 0, addrOf(buf), 0, len, style, 0, 7
    )
}
