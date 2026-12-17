package wolin.gui

import c64.reu.*
import c64.vic.*

// Zero-copy 8x8 cell-aligned REU span compositor and window lifecycle core.
//
// Because C64 hires stores 8 vertical bytes per cell sequentially across each
// character row, every contiguous visible horizontal span of a window's client
// area copies directly via REU FETCH from the window's 16 KiB REU backing store
// straight into live VIC Bank 3 ($E000 bitmap and $C000 screen matrix) with
// zero intermediate buffering and zero color-attribute clash.

// Optional Phase 3 menu bar row renderer callback address (0 = built-in blank bar).
@section(".bss") var guiMenuBarDrawHook: uword = 0

fun guiCompositorInit(
    desktopFg: ubyte = Color.MEDIUM_GRAY,
    desktopBg: ubyte = Color.DARK_GRAY,
    enableMenuBar: bool = true
) {
    guiDesktopColor = guiColorByte(desktopFg, desktopBg)
    guiDesktopDitherEven = 0x55
    guiDesktopDitherOdd = 0xaa
    guiMenuBarEnabled = enableMenuBar
    guiWinZCount = 0
    guiActiveWin = GUI_WIN_NONE
    guiRowInvalidate()

    var i: ubyte = 0
    while (i < GUI_MAX_WINDOWS) {
        guiWinUsed[i] = false
        guiWinOwner[i] = GUI_TASK_NONE
        guiWinZOrder[i] = GUI_WIN_NONE
        i++
    }
    guiMenuInit()
    guiMarkAllDirty()
}

// Compute the topmost owner of 8x8 cell ([col], [row]) by scanning the small
// z-order list (<= 12 windows) top-to-bottom. Saves 1 KiB of resident .bss.
noinline fun guiCellOwnerAt(col: ubyte, row: ubyte): ubyte {
    if (guiMenuBarEnabled && row == 0) {
        return GUI_OWNER_MENUBAR
    }
    if (guiDropdownContainsCell(col, row)) {
        return GUI_OWNER_DROPDOWN
    }
    var i: ubyte = guiWinZCount
    while (i > 0) {
        i--
        val wid: ubyte = guiWinZOrder[i]
        if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid] &&
            (guiWinFlags[wid] & GuiWinFlag.VISIBLE) != 0
        ) {
            val c0: ubyte = guiWinCol[wid]
            val r0: ubyte = guiWinRow[wid]
            if (col >= c0 && col < c0 + guiWinWCols[wid] &&
                row >= r0 && row < r0 + guiWinHRows[wid]
            ) {
                return wid
            }
        }
    }
    return GUI_OWNER_DESKTOP
}

// Allocate and show a new window, clearing its REU backing store and raising it to front.
noinline fun guiCreateWindow(
    ownerTid: ubyte,
    col: ubyte,
    row: ubyte,
    wCols: ubyte,
    hRows: ubyte,
    fgBg: ubyte,
    chromeFgBg: ubyte,
    flags: ubyte,
    title: ubyte[],
    titleLen: ubyte
): ubyte {
    if (wCols == 0 || hRows == 0 || col >= GUI_COLS || row >= GUI_ROWS) return GUI_WIN_NONE
    var wid: ubyte = GUI_WIN_NONE
    var i: ubyte = 0
    while (i < GUI_MAX_WINDOWS) {
        if (!guiWinUsed[i]) {
            wid = i
            break
        }
        i++
    }
    if (wid == GUI_WIN_NONE) return GUI_WIN_NONE

    var cw: ubyte = wCols
    if (col + cw > GUI_COLS) cw = GUI_COLS - col
    var ch: ubyte = hRows
    if (row + ch > GUI_ROWS) ch = GUI_ROWS - row

    guiWinUsed[wid] = true
    guiWinOwner[wid] = ownerTid
    guiWinCol[wid] = col
    guiWinRow[wid] = row
    guiWinWCols[wid] = cw
    guiWinHRows[wid] = ch
    guiWinFlags[wid] = flags | GuiWinFlag.VISIBLE
    guiWinColor[wid] = fgBg
    guiWinChromeColor[wid] = chromeFgBg

    val tlen: ubyte = if (titleLen > GUI_WIN_TITLE_MAX) GUI_WIN_TITLE_MAX else titleLen
    guiWinTitleLen[wid] = tlen
    val tBase: uword = wid.toUword() * GUI_WIN_TITLE_MAX.toUword()
    var k: ubyte = 0
    while (k < tlen) {
        guiWinTitle[tBase + k.toUword()] = title[k]
        k++
    }

    val prevActive: ubyte = guiActiveWin
    guiWinZOrder[guiWinZCount] = wid
    guiWinZCount++
    guiActiveWin = wid

    guiSurfaceClear(wid, fgBg)
    if (prevActive != GUI_WIN_NONE && prevActive != wid && guiWinUsed[prevActive]) {
        guiMarkDirtyRect(guiWinCol[prevActive], guiWinRow[prevActive], guiWinWCols[prevActive], 1)
    }
    guiMarkDirtyRect(col, row, cw, ch)
    return wid
}

// Destroy window [wid] and mark its former footprint dirty so covered windows re-reveal.
noinline fun guiDestroyWindow(wid: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    if (guiRowCacheWin == wid) {
        guiRowInvalidate()
    }
    val oldCol: ubyte = guiWinCol[wid]
    val oldRow: ubyte = guiWinRow[wid]
    val oldW: ubyte = guiWinWCols[wid]
    val oldH: ubyte = guiWinHRows[wid]

    guiWinUsed[wid] = false
    guiWinOwner[wid] = GUI_TASK_NONE
    guiWinMenuLen[wid] = 0

    var found: bool = false
    var i: ubyte = 0
    while (i < guiWinZCount) {
        if (guiWinZOrder[i] == wid) {
            found = true
        }
        if (found && (i + 1) < guiWinZCount) {
            guiWinZOrder[i] = guiWinZOrder[i + 1]
        }
        i++
    }
    if (found && guiWinZCount > 0) {
        guiWinZCount--
    }
    guiActiveWin = if (guiWinZCount > 0) guiWinZOrder[guiWinZCount - 1] else GUI_WIN_NONE
    guiMenuLoadForActive()

    guiMarkDirtyRect(oldCol, oldRow, oldW, oldH)
}

// Move window [wid] to new 8x8 cell origin ([newCol], [newRow]), marking both
// old and new footprints dirty so revealed background windows re-composite from REU.
noinline fun guiMoveWindow(wid: ubyte, newCol: ubyte, newRow: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    val minRow: ubyte = if (guiMenuBarEnabled) 1 else 0
    var nr: ubyte = if (newRow < minRow) minRow else newRow
    var nc: ubyte = newCol
    val w: ubyte = guiWinWCols[wid]
    val h: ubyte = guiWinHRows[wid]
    if (nc + w > GUI_COLS) nc = GUI_COLS - w
    if (nr + h > GUI_ROWS) nr = GUI_ROWS - h
    if (nc == guiWinCol[wid] && nr == guiWinRow[wid]) return

    val oldCol: ubyte = guiWinCol[wid]
    val oldRow: ubyte = guiWinRow[wid]
    guiWinCol[wid] = nc
    guiWinRow[wid] = nr
    guiMarkDirtyRect(oldCol, oldRow, w, h)
    guiMarkDirtyRect(nc, nr, w, h)
}

// Raise [wid] to the top of z-order and update active window focus.
noinline fun guiRaiseWindow(wid: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    val prevActive: ubyte = guiActiveWin
    var pos: ubyte = GUI_WIN_NONE
    var i: ubyte = 0
    while (i < guiWinZCount) {
        if (guiWinZOrder[i] == wid) {
            pos = i
            break
        }
        i++
    }
    if (pos != GUI_WIN_NONE && (pos + 1) < guiWinZCount) {
        var j: ubyte = pos
        while ((j + 1) < guiWinZCount) {
            guiWinZOrder[j] = guiWinZOrder[j + 1]
            j++
        }
        guiWinZOrder[guiWinZCount - 1] = wid
    }
    guiActiveWin = wid
    if (prevActive != GUI_WIN_NONE && prevActive != wid && guiWinUsed[prevActive]) {
        // Redraw previous active title bar to inactive style.
        guiMarkDirtyRect(guiWinCol[prevActive], guiWinRow[prevActive], guiWinWCols[prevActive], 1)
    }
    guiMarkDirtyRect(guiWinCol[wid], guiWinRow[wid], guiWinWCols[wid], guiWinHRows[wid])
}

// Render a desktop dither span directly into VIC Bank 3.
private noinline fun compositeDesktopSpan(row: ubyte, cStart: ubyte, count: ubyte) {
    var screenOff: uword = GUI_ROW_CELL_OFF[row] + cStart.toUword()
    var bmpOff: uword = GUI_ROW_BITMAP_OFF[row] + (cStart.toUword() shl 3)
    var i: ubyte = 0
    while (i < count) {
        guiScreen[screenOff] = guiDesktopColor
        var y: ubyte = 0
        while (y < 8) {
            guiBitmap[bmpOff + y.toUword()] = if ((y & 1) == 0) guiDesktopDitherEven else guiDesktopDitherOdd
            y++
        }
        screenOff++
        bmpOff = bmpOff + 8
        i++
    }
}

// Render a window's title bar row directly into VIC Bank 3 (masked to the
// visible dirty span [cStart..cStart+count-1] by rendering into guiRowBuf first
// and copying only the visible cells!).
private noinline fun compositeTitleBarSpan(wid: ubyte, row: ubyte, cStart: ubyte, count: ubyte) {
    val winCol: ubyte = guiWinCol[wid]
    val winW: ubyte = guiWinWCols[wid]
    val rowBytes: uword = winW.toUword() shl 3
    val active: bool = (wid == guiActiveWin)

    // Render full title bar into guiRowBuf (guaranteed flushed at start of guiCompositeDirty).
    guiRowInvalidate()
    val fillByte: ubyte = if (active) 0xff else 0x00
    var b: uword = 0
    while (b < rowBytes) {
        guiRowBuf[b] = fillByte
        b++
    }
    if (!active) {
        // Inactive title bar: crisp top/bottom 1px frame lines.
        var cell: ubyte = 0
        while (cell < winW) {
            val off: uword = cell.toUword() shl 3
            guiRowBuf[off] = 0xff
            guiRowBuf[off + 7] = 0xff
            cell++
        }
    }

    val style: ubyte = if (active) (FontStyle.BOLD | FontStyle.INVERT) else FontStyle.NORMAL
    // Close gadget glyph (0x7F) on left of title bar.
    guiDrawGlyphSliceToRow(GUI_ROW_BUF_ADDR, rowBytes, 1, 0, 0x7f, style, 0, 7)

    // Title text starting at x = 10.
    val tlen: ubyte = guiWinTitleLen[wid]
    val tBase: uword = wid.toUword() * GUI_WIN_TITLE_MAX.toUword()
    var cx: uword = 10
    var k: ubyte = 0
    while (k < tlen && cx < rowBytes) {
        val adv: ubyte = guiDrawGlyphSliceToRow(
            GUI_ROW_BUF_ADDR, rowBytes, cx, 0,
            guiWinTitle[tBase + k.toUword()], style, 0, 7
        )
        cx = cx + adv.toUword()
        k++
    }

    // Copy only the visible dirty span [cStart..cStart+count-1] to live VIC Bank 3.
    val localCol: ubyte = cStart - winCol
    val srcOff: uword = localCol.toUword() shl 3
    val dstBmp: uword = GUI_ROW_BITMAP_OFF[row] + (cStart.toUword() shl 3)
    val copyBytes: uword = count.toUword() shl 3
    var p: uword = 0
    while (p < copyBytes) {
        guiBitmap[dstBmp + p] = guiRowBuf[srcOff + p]
        p++
    }
    var scOff: uword = GUI_ROW_CELL_OFF[row] + cStart.toUword()
    val chromeCol: ubyte = guiWinChromeColor[wid]
    var c: ubyte = 0
    while (c < count) {
        guiScreen[scOff + c.toUword()] = chromeCol
        c++
    }
}

private noinline fun compositeWindowClientSpan(
    owner: ubyte,
    row: ubyte,
    cStart: ubyte,
    count: ubyte,
    clientRow: ubyte
) {
    val localCol: ubyte = cStart - guiWinCol[owner]
    val reuBmp: udword = guiWinBitmapRowReu(owner, clientRow) + (localCol.toUdword() shl 3)
    val reuCol: udword = guiWinColorRowReu(owner, clientRow) + localCol.toUdword()
    val vicBmp: uword = GUI_BITMAP_ADDR + GUI_ROW_BITMAP_OFF[row] + (cStart.toUword() shl 3)
    val vicCol: uword = GUI_SCREEN_ADDR + GUI_ROW_CELL_OFF[row] + cStart.toUword()
    swapIn(vicBmp, reuBmp, count.toUword() shl 3)
    swapIn(vicCol, reuCol, count.toUword())
}

// Composite all dirty cells onto VIC Bank 3 ($E000 bitmap + $C000 colors) using
// direct zero-copy REU FETCH for every visible horizontal window client span.
noinline fun guiCompositeDirty() {
    guiRowFlush()

    var row: ubyte = 0
    while (row < GUI_ROWS) {
        val dBase: ubyte = GUI_ROW_DIRTY_OFF[row]
        // Quick-skip clean rows in 5 byte reads.
        val rowAny: ubyte = guiDirtyCells[dBase] |
            guiDirtyCells[dBase + 1] |
            guiDirtyCells[dBase + 2] |
            guiDirtyCells[dBase + 3] |
            guiDirtyCells[dBase + 4]
        if (rowAny != 0) {
            var col: ubyte = 0
            while (col < GUI_COLS) {
                val dIdx: ubyte = dBase + (col ushr 3)
                val dBit: ubyte = GUI_DIRTY_BIT[col & 7]
                if ((guiDirtyCells[dIdx] & dBit) == 0) {
                    col++
                    continue
                }
                val owner: ubyte = guiCellOwnerAt(col, row)
                val cStart: ubyte = col
                var count: ubyte = 0
                while (col < GUI_COLS) {
                    val idx2: ubyte = dBase + (col ushr 3)
                    val bit2: ubyte = GUI_DIRTY_BIT[col & 7]
                    if ((guiDirtyCells[idx2] & bit2) == 0) break
                    if (guiCellOwnerAt(col, row) != owner) break
                    guiDirtyCells[idx2] = guiDirtyCells[idx2] & ~bit2
                    count++
                    col++
                }

                if (owner == GUI_OWNER_DESKTOP) {
                    compositeDesktopSpan(row, cStart, count)
                } else if (owner == GUI_OWNER_MENUBAR) {
                    guiCompositeMenuBarSpan(cStart, count)
                } else if (owner == GUI_OWNER_DROPDOWN) {
                    guiCompositeDropdownSpan(row, cStart, count)
                } else if (owner < GUI_MAX_WINDOWS && guiWinUsed[owner]) {
                    val localRow: ubyte = row - guiWinRow[owner]
                    val hasChrome: bool = (guiWinFlags[owner] & GuiWinFlag.CHROME) != 0
                    if (hasChrome && localRow == 0) {
                        compositeTitleBarSpan(owner, row, cStart, count)
                    } else {
                        val clientRow: ubyte = if (hasChrome) localRow - 1 else localRow
                        compositeWindowClientSpan(owner, row, cStart, count, clientRow)
                    }
                }
            }
        }
        row++
    }
}
