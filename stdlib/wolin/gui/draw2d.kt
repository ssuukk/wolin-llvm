package wolin.gui

import c64.reu.*

// Shared 2D hires draw-command batch engine targeting window REU backing stores
// through the 320-byte resident cell-row cache (`guiRowBuf`).
//
// All coordinates are window-client-relative pixels (0..wCols*8-1, 0..clientHRows*8-1)
// and are strictly clipped before writing.

private const val GUI_OVL_DRAW2D: ubyte = 0
private const val GUI_OVL_BLIT: ubyte = 3

@section(".ovl0")
private const val PIX_BIT: ubyte[8] = [0x80, 0x40, 0x20, 0x10, 0x08, 0x04, 0x02, 0x01]
@section(".ovl0")
private const val LEFT_MASK: ubyte[8] = [0xff, 0x7f, 0x3f, 0x1f, 0x0f, 0x07, 0x03, 0x01]
@section(".ovl0")
private const val RIGHT_MASK: ubyte[8] = [0x80, 0xc0, 0xe0, 0xf0, 0xf8, 0xfc, 0xfe, 0xff]

// Apply [mask] onto byte [idx] of guiRowBuf using [mode] and scanline [y].
@section(".ovl0")
private fun applyMask(idx: uword, mask: ubyte, mode: ubyte, y: ubyte) {
    if (mode == GuiDrawMode.SET) {
        guiRowBuf[idx] = guiRowBuf[idx] | mask
    } else if (mode == GuiDrawMode.CLEAR) {
        guiRowBuf[idx] = guiRowBuf[idx] & ~mask
    } else if (mode == GuiDrawMode.INVERT) {
        guiRowBuf[idx] = guiRowBuf[idx] xor mask
    } else {
        val pat: ubyte = if ((y & 1) == 0) 0x55 else 0xaa
        guiRowBuf[idx] = (guiRowBuf[idx] & ~mask) | (pat & mask)
    }
}

// Clipped single pixel plot into window [winId]'s client surface.
@section(".ovl0")
private fun guiSurfPlot(winId: ubyte, x: uword, y: ubyte, mode: ubyte) {
    val clipW: uword = guiWinRowBytes(winId)
    val clipH: ubyte = guiWinClientHRows(winId) shl 3
    if (x >= clipW || y >= clipH) return
    guiRowLoad(winId, y ushr 3)
    val idx: uword = (x & 0x1f8) + (y & 7).toUword()
    applyMask(idx, PIX_BIT[(x & 7).toUbyte()], mode, y)
    guiRowMarkDirty()
}

// Fast byte-span horizontal line [x0..x1] inclusive at scanline [y].
@section(".ovl0")
private fun guiSurfHLine(winId: ubyte, x0: uword, x1: uword, y: ubyte, mode: ubyte) {
    val clipW: uword = guiWinRowBytes(winId)
    val clipH: ubyte = guiWinClientHRows(winId) shl 3
    if (clipW == 0 || y >= clipH) return
    var a: uword = x0
    var b: uword = x1
    if (a > b) {
        a = x1
        b = x0
    }
    if (a >= clipW) return
    if (b >= clipW) b = clipW - 1

    guiRowLoad(winId, y ushr 3)
    val yOff: uword = (y & 7).toUword()
    val firstCell: ubyte = (a ushr 3).toUbyte()
    val lastCell: ubyte = (b ushr 3).toUbyte()
    val firstIdx: uword = (firstCell.toUword() shl 3) + yOff

    if (firstCell == lastCell) {
        val mask: ubyte = LEFT_MASK[(a & 7).toUbyte()] & RIGHT_MASK[(b & 7).toUbyte()]
        applyMask(firstIdx, mask, mode, y)
        guiRowMarkDirty()
        return
    }
    applyMask(firstIdx, LEFT_MASK[(a & 7).toUbyte()], mode, y)
    var c: ubyte = firstCell + 1
    while (c < lastCell) {
        val idx: uword = (c.toUword() shl 3) + yOff
        applyMask(idx, 0xff, mode, y)
        c++
    }
    val lastIdx: uword = (lastCell.toUword() shl 3) + yOff
    applyMask(lastIdx, RIGHT_MASK[(b & 7).toUbyte()], mode, y)
    guiRowMarkDirty()
}

// Clipped vertical line [y0..y1] inclusive at column [x].
@section(".ovl0")
private fun guiSurfVLine(winId: ubyte, x: uword, y0: ubyte, y1: ubyte, mode: ubyte) {
    val clipW: uword = guiWinRowBytes(winId)
    val clipH: ubyte = guiWinClientHRows(winId) shl 3
    if (x >= clipW || clipH == 0) return
    var a: ubyte = y0
    var b: ubyte = y1
    if (a > b) {
        a = y1
        b = y0
    }
    if (a >= clipH) return
    if (b >= clipH) b = clipH - 1

    val cellOff: uword = x & 0x1f8
    val mask: ubyte = PIX_BIT[(x & 7).toUbyte()]
    var curY: ubyte = a
    while (curY <= b) {
        val cr: ubyte = curY ushr 3
        guiRowLoad(winId, cr)
        var endSub: ubyte = 7
        val rowEndY: ubyte = (cr shl 3) + 7
        if (b < rowEndY) endSub = b & 7
        var sub: ubyte = curY & 7
        while (sub <= endSub) {
            applyMask(cellOff + sub.toUword(), mask, mode, (cr shl 3) + sub)
            sub++
        }
        guiRowMarkDirty()
        if (rowEndY >= b || rowEndY == 255) break
        curY = rowEndY + 1
    }
}

// Clipped filled rectangle [x..x+w-1, y..y+h-1].
@section(".ovl0")
private fun guiSurfFillRect(winId: ubyte, x: uword, y: ubyte, w: uword, h: ubyte, mode: ubyte) {
    if (w == 0 || h == 0) return
    val clipW: uword = guiWinRowBytes(winId)
    val clipH: ubyte = guiWinClientHRows(winId) shl 3
    if (x >= clipW || y >= clipH) return
    var x1: uword = x + w - 1
    if (x1 >= clipW) x1 = clipW - 1
    var remH: ubyte = h
    if (y.toUword() + remH.toUword() > clipH.toUword()) {
        remH = clipH - y
    }
    var r: ubyte = 0
    while (r < remH) {
        guiSurfHLine(winId, x, x1, y + r, mode)
        r++
    }
}

// Clipped outline / beveled box [x..x+w-1, y..y+h-1].
@section(".ovl0")
private fun guiSurfDrawBox(winId: ubyte, x: uword, y: ubyte, w: uword, h: ubyte, style: ubyte) {
    if (w < 2 || h < 2) return
    val x1: uword = x + w - 1
    val y1: ubyte = y + h - 1
    guiSurfHLine(winId, x, x1, y, GuiDrawMode.SET)
    guiSurfHLine(winId, x, x1, y1, GuiDrawMode.SET)
    guiSurfVLine(winId, x, y, y1, GuiDrawMode.SET)
    guiSurfVLine(winId, x1, y, y1, GuiDrawMode.SET)
    if (style == GuiBoxStyle.RAISED && w >= 4 && h >= 4) {
        // Subtle 1px drop-shadow accent along bottom and right.
        guiSurfHLine(winId, x + 1, x1 + 1, y1 + 1, GuiDrawMode.SET)
        guiSurfVLine(winId, x1 + 1, y + 1, y1 + 1, GuiDrawMode.SET)
    } else if (style == GuiBoxStyle.SUNKEN && w >= 4 && h >= 4) {
        guiSurfHLine(winId, x + 1, x1 - 1, y + 1, GuiDrawMode.SET)
        guiSurfVLine(winId, x + 1, y + 1, y1 - 1, GuiDrawMode.SET)
    }
}

// Clipped general line (axis-aligned fast paths + Bresenham).
@section(".ovl0")
private fun guiSurfDrawLine(
    winId: ubyte,
    x0: uword,
    y0: ubyte,
    x1: uword,
    y1: ubyte,
    mode: ubyte
) {
    if (y0 == y1) {
        guiSurfHLine(winId, x0, x1, y0, mode)
        return
    }
    if (x0 == x1) {
        guiSurfVLine(winId, x0, y0, y1, mode)
        return
    }
    var x: word = x0.toWord()
    var y: word = y0.toWord()
    val tx: word = x1.toWord()
    val ty: word = y1.toWord()
    var dx: word = tx - x
    var dy: word = ty - y
    var sx: word = 1
    var sy: word = 1
    if (dx < 0) {
        sx = -1
        dx = -dx
    }
    if (dy < 0) {
        sy = -1
        dy = -dy
    }
    val ndy: word = -dy
    var err: word = dx - dy
    while (true) {
        if (x >= 0 && y >= 0 && y < 256) {
            guiSurfPlot(winId, x.toUword(), y.toUbyte(), mode)
        }
        if (x == tx && y == ty) break
        val e2: word = err shl 1
        if (e2 >= ndy) {
            err = err + ndy
            x = x + sx
        }
        if (e2 <= dx) {
            err = err + dx
            y = y + sy
        }
    }
}

// Render a string at [bufAddr + startOff .. +len-1] into window [winId]'s client
// REU surface at arbitrary pixel ([x], [y]), automatically handling 1 or 2
// straddled 8px cell rows through `guiRowBuf`. Kept resident so `DRAW_TEXT`
// batches run without overlay contention and `.ovl0` stays comfortably under 4 KiB.
private fun guiSurfDrawTextAddr(
    winId: ubyte,
    x: uword,
    y: ubyte,
    style: ubyte,
    bufAddr: uword,
    startOff: uword,
    len: ubyte
) {
    val clipW: uword = guiWinRowBytes(winId)
    val clientHRows: ubyte = guiWinClientHRows(winId)
    val clipH: ubyte = clientHRows shl 3
    if (len == 0 || x >= clipW || y >= clipH) return

    val row0: ubyte = y ushr 3
    val ySub: ubyte = y & 7
    val topCount: ubyte = 8 - ySub // scanlines drawn in row0 (1..8)

    // Pass 1: top slice in cell row `row0` (UTF-8 aware).
    guiRowLoad(winId, row0)
    guiDrawUtf8SliceAddrToRow(
        GUI_ROW_BUF_ADDR, clipW, x, ySub,
        bufAddr, startOff, len, style, 0, topCount - 1
    )
    guiRowMarkDirty()

    // Pass 2: bottom slice in cell row `row0 + 1` if straddling an 8px boundary.
    if (ySub != 0 && (row0 + 1) < clientHRows) {
        guiRowLoad(winId, row0 + 1)
        guiDrawUtf8SliceAddrToRow(
            GUI_ROW_BUF_ADDR, clipW, x, 0,
            bufAddr, startOff, len, style, topCount, 7
        )
        guiRowMarkDirty()
    }
}

// Compute floor((num * scale) / den) for 0 <= num <= den (1..255) without
// pulling in 16-bit hardware multiply/divide runtime helpers.
@section(".ovl0")
private fun guiScrollScale(num: ubyte, scale: ubyte, den: ubyte): ubyte {
    if (den == 0 || num == 0 || scale == 0) return 0
    var prod: uword = 0
    var step: uword = scale.toUword()
    var i: ubyte = num
    while (i > 0) {
        prod = prod + step
        i--
    }
    var q: ubyte = 0
    val d: uword = den.toUword()
    while (prod >= d && q < 255) {
        prod = prod - d
        q++
    }
    return q
}

// Classic Mac / GEOS 10px-wide vertical scrollbar ([x..x+9], flush with right
// window border) with pixel arrow triangles, 50% stippled dither track, and
// white-filled black-framed proportional thumb.
@section(".ovl0")
private fun guiSurfDrawScrollBar(
    winId: ubyte,
    x: uword,
    y: ubyte,
    h: ubyte,
    total: ubyte,
    visible: ubyte,
    scrollPos: ubyte
) {
    if (h < 22) return
    val x1: uword = x + 9
    val y1: ubyte = y + h - 1
    // Clear interior so standalone scrollbar repaints leave no artifacts, then
    // draw the 10px outer frame and top/bottom 10px arrow box dividers.
    guiSurfFillRect(winId, x, y, 10, h, GuiDrawMode.CLEAR)
    guiSurfDrawBox(winId, x, y, 10, h, GuiBoxStyle.SINGLE)
    guiSurfHLine(winId, x, x1, y + 9, GuiDrawMode.SET)
    guiSurfHLine(winId, x, x1, y1 - 9, GuiDrawMode.SET)
    // Symmetric up & down arrow triangles centered inside the 8x8 arrow interiors.
    var d: ubyte = 0
    while (d < 3) {
        val lx: uword = x + (4 - d).toUword()
        val rx: uword = x + (5 + d).toUword()
        guiSurfHLine(winId, lx, rx, y + 3 + d, GuiDrawMode.SET)
        guiSurfHLine(winId, lx, rx, y1 - 3 - d, GuiDrawMode.SET)
        d++
    }

    if (total > visible && h > 28) {
        val trackY: ubyte = y + 10
        val trackH: ubyte = h - 20
        // Stippled 50% grey track between arrow boxes.
        guiSurfFillRect(winId, x + 1, trackY, 8, trackH, GuiDrawMode.DITHER)
        // Proportional Classic Mac thumb (white fill with top/bottom 1px borders).
        var thumbH: ubyte = guiScrollScale(visible, trackH, total)
        if (thumbH < 8) thumbH = 8
        if (thumbH > trackH) thumbH = trackH
        val maxScroll: ubyte = total - visible
        val clampedPos: ubyte = if (scrollPos <= maxScroll) scrollPos else maxScroll
        val thumbOff: ubyte = guiScrollScale(clampedPos, trackH - thumbH, maxScroll)
        val thumbY: ubyte = trackY + thumbOff
        guiSurfFillRect(winId, x + 1, thumbY, 8, thumbH, GuiDrawMode.CLEAR)
        guiSurfHLine(winId, x + 1, x + 8, thumbY, GuiDrawMode.SET)
        guiSurfHLine(winId, x + 1, x + 8, thumbY + thumbH - 1, GuiDrawMode.SET)
    }
}

// Blit raw cell-aligned bitmap bytes from [bufAddr + startOff] directly into
// window [winId]'s REU surface (Overlay 3).
@section(".ovl3")
private fun guiSurfBlitCellsAddrOvl(
    winId: ubyte,
    col: ubyte,
    row: ubyte,
    wCols: ubyte,
    hRows: ubyte,
    bufAddr: uword,
    startOff: uword
) {
    val maxW: ubyte = guiWinWCols[winId]
    val maxH: ubyte = guiWinClientHRows(winId)
    if (col >= maxW || row >= maxH || wCols == 0 || hRows == 0) return
    var buf: ubyte[uword]^bufAddr
    val srcRowBytes: uword = wCols.toUword() shl 3
    var cw: ubyte = wCols
    if (col + cw > maxW) cw = maxW - col
    var ch: ubyte = hRows
    if (row + ch > maxH) ch = maxH - row
    val copyBytes: uword = cw.toUword() shl 3
    val dstColOff: uword = col.toUword() shl 3

    var r: ubyte = 0
    while (r < ch) {
        guiRowLoad(winId, row + r)
        val srcBase: uword = startOff + (r.toUword() * srcRowBytes)
        var b: uword = 0
        while (b < copyBytes) {
            guiRowBuf[dstColOff + b] = buf[srcBase + b]
            b++
        }
        guiRowMarkDirty()
        r++
    }
}

private noinline fun guiSurfBlitCellsAddr(
    winId: ubyte,
    col: ubyte,
    row: ubyte,
    wCols: ubyte,
    hRows: ubyte,
    bufAddr: uword,
    startOff: uword
) {
    val prev: ubyte = procOvlEnter(GUI_OVL_BLIT)
    defer { procOvlLeave(prev) }
    guiSurfBlitCellsAddrOvl(winId, col, row, wCols, hRows, bufAddr, startOff)
}

// Execute a packed draw-command batch at [bufAddr][0..len-1] against [winId] and
// flush the cell-row cache back to REU.
noinline fun guiExecDrawBatchAddr(winId: ubyte, bufAddr: uword, len: uword): bool {
    if (winId >= GUI_MAX_WINDOWS || !guiWinUsed[winId]) return false
    val prev: ubyte = procOvlEnter(GUI_OVL_DRAW2D)
    defer { procOvlLeave(prev) }
    var buf: ubyte[uword]^bufAddr
    var pos: uword = 0
    while (pos < len) {
        val op: ubyte = buf[pos]
        pos++
        if (op == GuiDrawOp.CLEAR) {
            if (pos + 1 > len) break
            guiSurfaceClear(winId, buf[pos])
            pos++
        } else if (op == GuiDrawOp.SET_CELL_COLOR) {
            if (pos + 5 > len) break
            guiSurfaceSetColorRect(
                winId, buf[pos], buf[pos + 1], buf[pos + 2], buf[pos + 3], buf[pos + 4]
            )
            pos = pos + 5
        } else if (op == GuiDrawOp.FILL_RECT) {
            if (pos + 7 > len) break
            val x: uword = uword(buf[pos + 1], buf[pos])
            val y: ubyte = buf[pos + 2]
            val w: uword = uword(buf[pos + 4], buf[pos + 3])
            val h: ubyte = buf[pos + 5]
            val mode: ubyte = buf[pos + 6]
            guiSurfFillRect(winId, x, y, w, h, mode)
            pos = pos + 7
        } else if (op == GuiDrawOp.DRAW_BOX) {
            if (pos + 7 > len) break
            val x: uword = uword(buf[pos + 1], buf[pos])
            val y: ubyte = buf[pos + 2]
            val w: uword = uword(buf[pos + 4], buf[pos + 3])
            val h: ubyte = buf[pos + 5]
            val style: ubyte = buf[pos + 6]
            guiSurfDrawBox(winId, x, y, w, h, style)
            pos = pos + 7
        } else if (op == GuiDrawOp.DRAW_LINE) {
            if (pos + 7 > len) break
            val x0: uword = uword(buf[pos + 1], buf[pos])
            val y0: ubyte = buf[pos + 2]
            val x1: uword = uword(buf[pos + 4], buf[pos + 3])
            val y1: ubyte = buf[pos + 5]
            val mode: ubyte = buf[pos + 6]
            guiSurfDrawLine(winId, x0, y0, x1, y1, mode)
            pos = pos + 7
        } else if (op == GuiDrawOp.DRAW_TEXT) {
            if (pos + 5 > len) break
            val x: uword = uword(buf[pos + 1], buf[pos])
            val y: ubyte = buf[pos + 2]
            val style: ubyte = buf[pos + 3]
            val tlen: ubyte = buf[pos + 4]
            pos = pos + 5
            if (pos + tlen.toUword() > len) break
            guiSurfDrawTextAddr(winId, x, y, style, bufAddr, pos, tlen)
            pos = pos + tlen.toUword()
        } else if (op == GuiDrawOp.BLIT_CELLS) {
            if (pos + 4 > len) break
            val col: ubyte = buf[pos]
            val row: ubyte = buf[pos + 1]
            val wCols: ubyte = buf[pos + 2]
            val hRows: ubyte = buf[pos + 3]
            pos = pos + 4
            val bytes: uword = (wCols.toUword() * hRows.toUword()) shl 3
            if (pos + bytes > len) break
            guiSurfBlitCellsAddr(winId, col, row, wCols, hRows, bufAddr, pos)
            pos = pos + bytes
        } else if (op == GuiDrawOp.DRAW_SCROLLBAR) {
            if (pos + 7 > len) break
            val x: uword = uword(buf[pos + 1], buf[pos])
            guiSurfDrawScrollBar(
                winId, x, buf[pos + 2], buf[pos + 3], buf[pos + 4], buf[pos + 5], buf[pos + 6]
            )
            pos = pos + 7
        } else {
            break
        }
    }
    guiRowFlush()
    return true
}
