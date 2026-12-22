package wolin.gui

import c64.reu.*
import c64.vic.*

// Zero-copy 8x8 cell-aligned REU span compositor and window lifecycle core.
//
// Features:
//   - 16px (Rows 0..1) white Top Menu Bar
//   - Flat BLACK-on-CYAN desktop with +2px/+2px solid black window drop shadows
//   - 16px Classic Mac/GEOS monochrome title bars (active pinstripes, 9x9 close
//     box, centered title; plain muted inactive header)
//   - Automatic 1px left/right/bottom window border overlaid onto client edges

@section(".bss") var guiMenuBarDrawHook: uword = 0

fun guiCompositorInit(
    desktopFg: ubyte = Color.BLACK,
    desktopBg: ubyte = Color.LIGHT_BLUE,
    enableMenuBar: bool = true
) {
    guiFontInit()
    guiDesktopColor = guiColorByte(desktopFg, desktopBg)
    guiDesktopDitherEven = 0x00
    guiDesktopDitherOdd = 0x00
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
    guiDesktopInit()
    guiMarkAllDirty()
}

// Compute the topmost owner of 8x8 cell ([col], [row]) by scanning z-order top-down.
noinline fun guiCellOwnerAt(col: ubyte, row: ubyte): ubyte {
    if (guiMenuBarEnabled && row < GUI_MENUBAR_ROWS) {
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
    titleAddr: uword,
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

    var rStart: ubyte = row
    if (guiMenuBarEnabled && rStart < GUI_MENUBAR_ROWS) rStart = GUI_MENUBAR_ROWS
    var cw: ubyte = wCols
    if (col + cw > GUI_COLS) cw = GUI_COLS - col
    var ch: ubyte = hRows
    if (rStart + ch > GUI_ROWS) ch = GUI_ROWS - rStart

    guiWinUsed[wid] = true
    guiWinOwner[wid] = ownerTid
    guiWinCol[wid] = col
    guiWinRow[wid] = rStart
    guiWinWCols[wid] = cw
    guiWinHRows[wid] = ch
    guiWinFlags[wid] = flags | GuiWinFlag.VISIBLE
    guiWinColor[wid] = fgBg
    guiWinChromeColor[wid] = chromeFgBg

    val tlen: ubyte = if (titleLen > GUI_WIN_TITLE_MAX) GUI_WIN_TITLE_MAX else titleLen
    guiWinTitleLen[wid] = tlen
    if (tlen > 0) {
        guiReuXfer(titleAddr, guiWinReuBank(wid), guiWinReuBase(wid) + GUI_TITLE_REU_OFFSET, tlen.toUword(), ReuCommand.STASH)
    }

    val prevActive: ubyte = guiActiveWin
    guiWinZOrder[guiWinZCount] = wid
    guiWinZCount++
    guiActiveWin = wid

    guiSurfaceClear(wid, fgBg)
    if (prevActive != GUI_WIN_NONE && prevActive != wid && guiWinUsed[prevActive]) {
        guiMarkDirtyRect(guiWinCol[prevActive], guiWinRow[prevActive], guiWinWCols[prevActive], GUI_CHROME_ROWS)
    }
    guiMarkWindowShadowDirty(col, rStart, cw, ch)
    return wid
}

// Destroy window [wid] and mark its former footprint + drop shadow dirty.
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
    if (guiActiveWin < GUI_MAX_WINDOWS && guiWinUsed[guiActiveWin]) {
        guiMarkDirtyRect(guiWinCol[guiActiveWin], guiWinRow[guiActiveWin], guiWinWCols[guiActiveWin], GUI_CHROME_ROWS)
    }
    guiMenuLoadForActive()

    guiMarkWindowShadowDirty(oldCol, oldRow, oldW, oldH)
}

// Move window [wid] to new 8x8 cell origin ([newCol], [newRow]), marking both
// old and new footprints + shadows dirty.
noinline fun guiMoveWindow(wid: ubyte, newCol: ubyte, newRow: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    val minRow: ubyte = if (guiMenuBarEnabled) GUI_MENUBAR_ROWS else 0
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
    guiMarkWindowShadowDirty(oldCol, oldRow, w, h)
    guiMarkWindowShadowDirty(nc, nr, w, h)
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
        guiMarkDirtyRect(guiWinCol[prevActive], guiWinRow[prevActive], guiWinWCols[prevActive], GUI_CHROME_ROWS)
    }
    guiMarkWindowShadowDirty(guiWinCol[wid], guiWinRow[wid], guiWinWCols[wid], guiWinHRows[wid])
}

// Send the current top-most window to the bottom of z-order so the window
// directly underneath becomes active (reverse Alt-Tab cycle).
noinline fun guiDemoteTopWindow(): ubyte {
    if (guiWinZCount < 2) return guiActiveWin
    val topIdx: ubyte = guiWinZCount - 1
    val oldTop: ubyte = guiWinZOrder[topIdx]
    var i: ubyte = topIdx
    while (i > 0) {
        guiWinZOrder[i] = guiWinZOrder[i - 1]
        i--
    }
    guiWinZOrder[0] = oldTop
    val newTop: ubyte = guiWinZOrder[topIdx]
    guiActiveWin = newTop
    if (oldTop < GUI_MAX_WINDOWS && guiWinUsed[oldTop]) {
        guiMarkWindowShadowDirty(guiWinCol[oldTop], guiWinRow[oldTop], guiWinWCols[oldTop], guiWinHRows[oldTop])
    }
    if (newTop < GUI_MAX_WINDOWS && guiWinUsed[newTop]) {
        guiMarkWindowShadowDirty(guiWinCol[newTop], guiWinRow[newTop], guiWinWCols[newTop], guiWinHRows[newTop])
    }
    return newTop
}

// Set or clear pixels [x0..x1] across scanlines [yLo..yHi-1] inside guiRowBuf.
noinline fun guiRowFillHoriz(rowBytes: uword, x0: uword, x1: uword, yLo: ubyte, yHi: ubyte, setBits: bool) {
    var x: uword = x0
    while (x <= x1 && x < rowBytes) {
        val bit: ubyte = 0x80 ushr (x & 7).toUbyte()
        val cellAddr: uword = GUI_ROW_BUF_ADDR + (x & 0x1f8)
        var cell: ubyte[8]^cellAddr
        var y: ubyte = yLo
        while (y < yHi) {
            if (setBits) {
                cell[y] = cell[y] | bit
            } else {
                cell[y] = cell[y] & ~bit
            }
            y++
        }
        x++
    }
}

// Copy [count] cells starting at [srcCol] in `guiRowBuf` to live VIC Bank 3
// at ([dstCol], [row]) and fill screen attributes with [colorByte].
noinline fun guiBlitRowSpanToVic(row: ubyte, srcCol: ubyte, dstCol: ubyte, count: ubyte, colorByte: ubyte) {
    val srcOff: uword = srcCol.toUword() shl 3
    val dstBmp: uword = GUI_ROW_BITMAP_OFF[row] + (dstCol.toUword() shl 3)
    val copyBytes: uword = count.toUword() shl 3
    var p: uword = 0
    while (p < copyBytes) {
        guiBitmap[dstBmp + p] = guiRowBuf[srcOff + p]
        p++
    }
    val scOff: uword = GUI_ROW_CELL_OFF[row] + dstCol.toUword()
    var i: ubyte = 0
    while (i < count) {
        guiScreen[scOff + i.toUword()] = colorByte
        i++
    }
}

// Render a desktop span directly into VIC Bank 3: flat cyan background,
// desktop icons (if any), and +2px/+2px solid black window drop shadows.
private noinline fun compositeDesktopSpan(row: ubyte, cStart: ubyte, count: ubyte) {
    var screenOff: uword = GUI_ROW_CELL_OFF[row] + cStart.toUword()
    var bmpOff: uword = GUI_ROW_BITMAP_OFF[row] + (cStart.toUword() shl 3)
    var i: ubyte = 0
    while (i < count) {
        val col: ubyte = cStart + i
        guiScreen[screenOff] = guiDesktopColor
        var y: ubyte = 0
        while (y < 8) {
            guiBitmap[bmpOff + y.toUword()] = if ((y & 1) == 0) guiDesktopDitherEven else guiDesktopDitherOdd
            y++
        }
        guiDesktopCompositeCell(col, row, bmpOff)

        // +2px right / +2px bottom solid black drop shadow from adjacent windows.
        val oLeft: ubyte = if (col > 0) guiCellOwnerAt(col - 1, row) else GUI_OWNER_DESKTOP
        val oAbove: ubyte = if (row > 0) guiCellOwnerAt(col, row - 1) else GUI_OWNER_DESKTOP
        val oDiag: ubyte = if (col > 0 && row > 0) guiCellOwnerAt(col - 1, row - 1) else GUI_OWNER_DESKTOP
        val hasLeft: bool = oLeft < GUI_MAX_WINDOWS
        val hasAbove: bool = oAbove < GUI_MAX_WINDOWS

        if (hasLeft) {
            var sy: ubyte = if (row == guiWinRow[oLeft]) 2 else 0
            while (sy < 8) {
                guiBitmap[bmpOff + sy.toUword()] = guiBitmap[bmpOff + sy.toUword()] | 0xc0
                sy++
            }
        }
        if (hasAbove) {
            val topMask: ubyte = if (col == guiWinCol[oAbove]) 0x3f else 0xff
            guiBitmap[bmpOff] = guiBitmap[bmpOff] | topMask
            guiBitmap[bmpOff + 1] = guiBitmap[bmpOff + 1] | topMask
        } else if (!hasLeft && oDiag < GUI_MAX_WINDOWS) {
            guiBitmap[bmpOff] = guiBitmap[bmpOff] | 0xc0
            guiBitmap[bmpOff + 1] = guiBitmap[bmpOff + 1] | 0xc0
        }

        screenOff++
        bmpOff = bmpOff + 8
        i++
    }
}

// Render one row (localRow = 0 or 1) of a window's 16px Classic Mac/GEOS title bar
// into guiRowBuf and copy the visible dirty span [cStart..cStart+count-1] to VIC Bank 3.
private noinline fun compositeTitleBarSpan(
    wid: ubyte,
    row: ubyte,
    localRow: ubyte,
    cStart: ubyte,
    count: ubyte
) {
    val winCol: ubyte = guiWinCol[wid]
    val winW: ubyte = guiWinWCols[wid]
    val rowBytes: uword = winW.toUword() shl 3
    val active: bool = (wid == guiActiveWin)

    guiRowZero(rowBytes)

    val yLo: ubyte = if (localRow == 0) 2 else 0
    val yHi: ubyte = if (localRow == 0) 8 else 6
    val dstY0: ubyte = if (localRow == 0) 4 else 0
    val gStart: ubyte = if (localRow == 0) 0 else 4
    val gEnd: ubyte = if (localRow == 0) 3 else 7

    if (active) {
        // Classic Mac horizontal pinstripes inside [x = 2 .. rowBytes - 3].
        var cell: ubyte = 0
        while (cell < winW) {
            val off: uword = cell.toUword() shl 3
            var pat: ubyte = 0xff
            if (cell == 0) pat = 0x3f
            if (cell + 1 == winW) pat = pat & 0xfc
            var py: ubyte = if (localRow == 0) 3 else 1
            while (py < yHi) {
                guiRowBuf[off + py.toUword()] = pat
                py = py + 2
            }
            cell++
        }

        // White-haloed 9x9 close box at x = 5..13, y = 3..11 (cells 0 and 1).
        if (winW >= 2) {
            var y: ubyte = yLo
            while (y < yHi) {
                guiRowBuf[y.toUword()] = guiRowBuf[y.toUword()] & 0xe0
                guiRowBuf[8 + y.toUword()] = 0x00
                y++
            }
            val boxH: ubyte = 3
            guiRowBuf[boxH.toUword()] = guiRowBuf[boxH.toUword()] | 0x07
            guiRowBuf[8 + boxH.toUword()] = 0xfc
            var sy: ubyte = if (localRow == 0) 4 else 0
            val syEnd: ubyte = if (localRow == 0) 8 else 3
            while (sy < syEnd) {
                guiRowBuf[sy.toUword()] = guiRowBuf[sy.toUword()] | 0x04
                guiRowBuf[8 + sy.toUword()] = 0x04
                sy++
            }
        }
    }

    // Centered UTF-8 title with clean 4px white halo interrupting pinstripes.
    val tlen: ubyte = guiWinTitleLen[wid]
    if (tlen > 0) {
        guiReuXfer(GUI_TITLE_TMP_ADDR, guiWinReuBank(wid), guiWinReuBase(wid) + GUI_TITLE_REU_OFFSET, tlen.toUword(), ReuCommand.FETCH)
        val titleW: uword = guiMeasureTextAddr(GUI_TITLE_TMP_ADDR, tlen, FontStyle.NORMAL)
        val titleX: uword = if (rowBytes > titleW + 24) (rowBytes - titleW) ushr 1 else 18
        if (active) {
            val h0: uword = if (titleX >= 4) titleX - 4 else 2
            var h1: uword = titleX + titleW + 3
            if (h1 + 2 >= rowBytes) h1 = rowBytes - 3
            guiRowFillHoriz(rowBytes, h0, h1, yLo, yHi, false)
        }
        guiDrawUtf8SliceAddrToRow(
            GUI_ROW_BUF_ADDR, rowBytes - 2, titleX, dstY0,
            GUI_TITLE_TMP_ADDR, 0, tlen, FontStyle.NORMAL, gStart, gEnd
        )
    }

    // Crisp 1px outer frame: left (x=0), right (x=w-1), top (localRow=0, y=0),
    // bottom title divider (localRow=1, y=7).
    guiRowAddFrame(rowBytes, winW, localRow == 0, localRow != 0)

    val rawChrome: ubyte = guiWinChromeColor[wid]
    val cBg: ubyte = rawChrome & 0x0f
    val chromeCol: ubyte = if (!active && cBg != Color.MEDIUM_GRAY) guiColorByte(Color.MEDIUM_GRAY, cBg) else rawChrome
    guiBlitRowSpanToVic(row, cStart - winCol, cStart, count, chromeCol)
}

private noinline fun compositeWindowClientSpan(
    owner: ubyte,
    row: ubyte,
    cStart: ubyte,
    count: ubyte,
    clientRow: ubyte
) {
    val localCol: ubyte = cStart - guiWinCol[owner]
    val bank: ubyte = guiWinReuBank(owner)
    val reuBmp: uword = guiWinBitmapRowOff(owner, clientRow) + (localCol.toUword() shl 3)
    val reuCol: uword = guiWinColorRowOff(owner, clientRow) + localCol.toUword()
    val bmpOff: uword = GUI_ROW_BITMAP_OFF[row] + (cStart.toUword() shl 3)
    guiReuXfer(GUI_BITMAP_ADDR + bmpOff, bank, reuBmp, count.toUword() shl 3, ReuCommand.FETCH)
    guiReuXfer(GUI_SCREEN_ADDR + GUI_ROW_CELL_OFF[row] + cStart.toUword(), bank, reuCol, count.toUword(), ReuCommand.FETCH)

    // Overlay crisp 1px outer frame along client left, right, and bottom edges.
    if ((guiWinFlags[owner] & GuiWinFlag.CHROME) != 0) {
        if (localCol == 0) {
            var y: ubyte = 0
            while (y < 8) {
                guiBitmap[bmpOff + y.toUword()] = guiBitmap[bmpOff + y.toUword()] | 0x80
                y++
            }
        }
        if (localCol + count == guiWinWCols[owner]) {
            val rOff: uword = bmpOff + ((count - 1).toUword() shl 3)
            var y: ubyte = 0
            while (y < 8) {
                guiBitmap[rOff + y.toUword()] = guiBitmap[rOff + y.toUword()] | 0x01
                y++
            }
        }
        if (clientRow + 1 == guiWinClientHRows(owner)) {
            var c: ubyte = 0
            while (c < count) {
                guiBitmap[bmpOff + (c.toUword() shl 3) + 7] = 0xff
                c++
            }
        }
    }
}

// Composite all dirty cells onto VIC Bank 3 ($E000 bitmap + $C000 colors).
noinline fun guiCompositeDirty() {
    guiRowFlush()

    var row: ubyte = 0
    while (row < GUI_ROWS) {
        val dBase: ubyte = GUI_ROW_DIRTY_OFF[row]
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
                    guiCompositeMenuBarSpan(row, cStart, count)
                } else if (owner == GUI_OWNER_DROPDOWN) {
                    guiCompositeDropdownSpan(row, cStart, count)
                } else if (owner < GUI_MAX_WINDOWS && guiWinUsed[owner]) {
                    val localRow: ubyte = row - guiWinRow[owner]
                    val hasChrome: bool = (guiWinFlags[owner] & GuiWinFlag.CHROME) != 0
                    if (hasChrome && localRow < GUI_CHROME_ROWS) {
                        compositeTitleBarSpan(owner, row, localRow, cStart, count)
                    } else {
                        val clientRow: ubyte = if (hasChrome) localRow - GUI_CHROME_ROWS else localRow
                        compositeWindowClientSpan(owner, row, cStart, count, clientRow)
                    }
                }
            }
        }
        row++
    }
}
