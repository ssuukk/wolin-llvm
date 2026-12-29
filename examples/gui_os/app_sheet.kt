// examples/gui_os/app_sheet.kt - REU-backed 26x100 Spreadsheet (.wproc)
//
// Features:
//   - 26 columns (A..Z) x 100 rows (1..100) backed by private 64 KiB REU bank
//   - Integer-only 7-significant-digit decimal fixed-point arithmetic (fixdec.kt)
//   - Formulas with precedence, parentheses, unary minus, cell refs, ranges,
//     and SUM/AVG/MIN/MAX/COUNT aggregates with cycle & error detection
//   - Full-desktop window (320x168 client): formula bar, clipped 6x12 viewport,
//     vertical & horizontal scrollbars, keyboard & mouse navigation, status bar
//   - OS clipboard single-cell Cut/Copy/Paste and RFC4180 CSV IEC/Meatloaf Open/Save

package demo.app_sheet

import wolin.*
import wolin.gui.*
import wolin.os.*

// Window geometry: full desktop below the 2-row menu bar (40 x 23 cells -> 320 x 168 px client)
private const val WIN_COL: ubyte = 0
private const val WIN_ROW: ubyte = 2
private const val WIN_W_COLS: ubyte = 40
private const val WIN_H_ROWS: ubyte = 23
private const val WIN_W_PX: uword = 320

// Formula bar geometry (y = 0..15)
private const val REF_BOX_X: uword = 2
private const val REF_BOX_W: uword = 34
private const val FBAR_X: uword = 38
private const val FBAR_Y: ubyte = 1
private const val FBAR_W: uword = 280
private const val FBAR_H: ubyte = 13
private const val FBAR_INNER_W: uword = 270
private const val FBAR_SEP_Y: ubyte = 15

// Grid geometry (6 visible cols x 12 visible rows at 48x10 px cells)
private const val ROW_HDR_W: uword = 22
private const val COL_HDR_Y: ubyte = 16
private const val COL_HDR_H: ubyte = 11
private const val GRID_X: uword = 22
private const val GRID_Y: ubyte = 27
private const val CELL_W: uword = 48
private const val CELL_H: ubyte = 10
private const val CELL_TEXT_MAX_PX: uword = 44
private const val VIS_COLS: ubyte = 6
private const val VIS_ROWS: ubyte = 12
private const val GRID_W: uword = 288
private const val GRID_H: ubyte = 120

// Scrollbar & status bar geometry
private const val SB_V_X: uword = 310
private const val SB_V_Y: ubyte = 15
private const val SB_V_H: ubyte = 132
private const val SB_H_X: uword = 21
private const val SB_H_Y: ubyte = 146
private const val SB_H_W: uword = 290
private const val SB_H_H: ubyte = 10
private const val STATUS_Y: ubyte = 155

private const val EDIT_MAX: ubyte = 120
private const val FNAME_MAX: ubyte = 40

private const val SHEET_MENU: MenuEntry[14] = [
    [0, a"File"],
    [1, a"New"],
    [2, a"Open..."],
    [3, a"Save"],
    [4, a"Save As..."],
    [5, a"Close"],
    [0, a"Edit"],
    [10, a"Cut"],
    [11, a"Copy"],
    [12, a"Paste"],
    [13, a"Clear Cell"],
    [14, a"Recalc"],
    [0, a"Help"],
    [20, a"About"]
]

// --- Resident App State (.bss) ---

var win = GuiWindow()
var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 46)

@section(".bss") var curRow: ubyte = 0
@section(".bss") var curCol: ubyte = 0
@section(".bss") var scrollRow: ubyte = 0
@section(".bss") var scrollCol: ubyte = 0
@section(".bss") var editing: bool = false
@section(".bss") var showStatusMsg: bool = false

@section(".bss") var editBuf: ubyte[128]
var editLine = GuiLineState(maxLen = EDIT_MAX)
@section(".bss") private var cellTxtBuf: ubyte[48]
@section(".bss") private var refBuf: ubyte[8]

@section(".bss") var iecDevice: ubyte = 0
@section(".bss") var iecUtf8Probed: bool = false
@section(".bss") var iecUtf8Mode: bool = false
@section(".bss") var fnameBuf: ubyte[48]
@section(".bss") var fnameLen: ubyte = 0
@section(".bss") var hasSavedName: bool = false
@section(".bss") private var ioStatusBuf: ubyte[48]

// --- Small resident helpers ---

// Compact StatusBar text helpers delegating straight to guikit.wlib `guiBuf*`
// (avoids linking StatusBar inline/non-wlib methods from controls.kt).
private noinline fun sbClear() {
    sb.len = 0
    sb.buf[0] = 0
}

private noinline fun sbAddStr(s: string) {
    sb.len = guiBufAppendStr(sb.buf, sb.len, s, 46)
}

private noinline fun sbAddBytes(src: ubyte[], n: ubyte) {
    sb.len = guiBufAppendBytes(sb.buf, sb.len, src, n, 46)
}

private noinline fun sbAddDec(v: uword) {
    sb.len = guiBufAppendDec(sb.buf, sb.len, v, 46)
}

private noinline fun setStatusMsg(s: string) {
    sb.len = guiBufSetStr(sb.buf, s, 46)
    showStatusMsg = true
}

private noinline fun setStatusBytes(src: ubyte[], n: ubyte) {
    sbClear()
    sbAddBytes(src, n)
    showStatusMsg = true
}

private noinline fun clearStatusMsg() {
    showStatusMsg = false
}

private noinline fun formatCellRef(row: ubyte, col: ubyte, var dst: ubyte[]): ubyte {
    dst[0] = a'A' + col
    return guiBufAppendDec(dst, 1, (row + 1).toUword(), 5)
}

private noinline fun ensureSelectionVisible() {
    if (curRow < scrollRow) {
        scrollRow = curRow
    } else if (curRow >= scrollRow + VIS_ROWS) {
        scrollRow = curRow - VIS_ROWS + 1
    }
    if (scrollRow > SHEET_ROWS - VIS_ROWS) {
        scrollRow = SHEET_ROWS - VIS_ROWS
    }
    if (curCol < scrollCol) {
        scrollCol = curCol
    } else if (curCol >= scrollCol + VIS_COLS) {
        scrollCol = curCol - VIS_COLS + 1
    }
    if (scrollCol > SHEET_COLS - VIS_COLS) {
        scrollCol = SHEET_COLS - VIS_COLS
    }
}

// Load raw source of (curRow, curCol) into editBuf / editLine for preview or edit.
private noinline fun syncFormulaBarFromCell() {
    val kind: ubyte = sheetCellKind(curRow, curCol)
    var n: ubyte = 0
    if (kind == CELL_NUMBER) {
        var d: Dec
        sheetGetDec(curRow, curCol, d)
        n = decPlain(d, editBuf, EDIT_MAX)
    } else if (kind == CELL_TEXT || kind == CELL_FORMULA) {
        n = sheetGetPayload(curRow, curCol, editBuf, EDIT_MAX)
    } else if (kind == CELL_ERROR) {
        n = guiBufSetStr(editBuf, sheetErrorText(sheetCellError(curRow, curCol)), EDIT_MAX)
    } else {
        editBuf[0] = 0
    }
    editLine.len = n
    editLine.pos = n
    editLine.mark = GUI_NO_MARK
    editLine.dragging = false
    editLine.maxLen = EDIT_MAX
}

// Commit [src][0..srcLen-1] into (curRow, curCol) and recalculate.
// Returns true on success (or empty clear), false if formula syntax error (keeps editing).
@overlay(5)
private fun commitInputToCell(src: ubyte[], srcLen: ubyte): bool {
    if (srcLen == 0) {
        sheetClearCell(curRow, curCol)
        sheetMarkFormulaDirty()
        sheetRecalcAll()
        clearStatusMsg()
        return true
    }
    if (src[0] == a'=') {
        val ce: ubyte = sheetCompileFormula(src, srcLen, sheetBcScratch, 127)
        if (ce != SHEET_ERR_NONE) {
            sbClear()
            sbAddStr(a"Formula error: ")
            sbAddStr(sheetErrorText(ce))
            showStatusMsg = true
            return false
        }
        val st: ubyte = sheetSetFormulaSource(curRow, curCol, src, srcLen, sheetBcScratch, sheetCompiledLen)
        if (st == SHEET_ERR_FULL) {
            setStatusMsg(a"#FULL: text/formula pool full")
            return true
        }
        sheetMarkFormulaDirty()
        sheetRecalcAll()
        clearStatusMsg()
        return true
    }
    var d: Dec
    if (decParse(src, srcLen, d) == DEC_OK) {
        sheetSetNumber(curRow, curCol, d)
    } else {
        val st: ubyte = sheetSetText(curRow, curCol, src, srcLen)
        if (st == SHEET_ERR_FULL) {
            setStatusMsg(a"#FULL: text/formula pool full")
            return true
        }
    }
    sheetMarkFormulaDirty()
    sheetRecalcAll()
    clearStatusMsg()
    return true
}

// --- Rendering (Overlay 0) ---

@overlay(0)
private fun clipBytesToPx(buf: ubyte[], len: ubyte, maxPx: uword): ubyte {
    var px: uword = 0
    var i: ubyte = 0
    while (i < len) {
        val b: ubyte = buf[i]
        val adv: uword = guiUtf8CharAdvance(b).toUword()
        if (px + adv > maxPx) break
        px = px + adv
        val step: ubyte = guiUtf8CharStep(b)
        i = if (i + step <= len) i + step else len
    }
    return i
}

@overlay(0)
private fun computeFormulaViewStart(): ubyte {
    if (editLine.len == 0) return 0
    val target: ubyte = if (editing) editLine.pos else 0
    var start: ubyte = 0
    while (start < target && guiTextRangePx(editBuf, start, target) > FBAR_INNER_W - 12) {
        val step: ubyte = guiUtf8CharStep(editBuf[start])
        start = if (start + step <= target) start + step else target
    }
    return start
}

@overlay(0)
private fun drawFormulaBar(var b: DrawBatch^) {
    // Cell reference box (e.g. "A1")
    b.box(REF_BOX_X, FBAR_Y, REF_BOX_W, FBAR_H, GuiBoxStyle.SINGLE)
    val rlen: ubyte = formatCellRef(curRow, curCol, refBuf)
    b.textBytes(REF_BOX_X + 4, FBAR_Y + 3, refBuf, 0, rlen, FontStyle.BOLD)

    // Formula input box
    b.box(FBAR_X, FBAR_Y, FBAR_W, FBAR_H, GuiBoxStyle.SUNKEN)
    val viewStart: ubyte = computeFormulaViewStart()
    var viewLen: ubyte = 0
    var px: uword = 0
    var idx: ubyte = viewStart
    while (idx < editLine.len) {
        val ch: ubyte = editBuf[idx]
        val adv: uword = guiUtf8CharAdvance(ch).toUword()
        if (px + adv > FBAR_INNER_W) break
        px = px + adv
        val step: ubyte = guiUtf8CharStep(ch)
        val next: ubyte = if (idx + step <= editLine.len) idx + step else editLine.len
        viewLen = next - viewStart
        idx = next
    }
    if (editing) {
        b.textWithCursorSlice(FBAR_X + 4, FBAR_Y + 3, editBuf, viewStart, viewLen, editLine.pos, FontStyle.NORMAL)
    } else if (viewLen > 0) {
        b.textBytes(FBAR_X + 4, FBAR_Y + 3, editBuf, viewStart, viewLen, FontStyle.NORMAL)
    }
    b.line(0, FBAR_SEP_Y, WIN_W_PX - 1, FBAR_SEP_Y, GuiDrawMode.SET)
}

@overlay(0)
private fun drawHScrollBar(var b: DrawBatch^) {
    val x1: uword = SB_H_X + SB_H_W - 1
    val y1: ubyte = SB_H_Y + SB_H_H - 1
    // Classic Mac / GEOS 10px-tall horizontal scrollbar matching `scrollBar`:
    // 10x10 arrow boxes with pixel triangles, 50% stippled dither track,
    // white-filled black-framed proportional thumb, and 10x10 corner box.
    b.box(SB_H_X, SB_H_Y, SB_H_W, SB_H_H, GuiBoxStyle.SINGLE)
    b.line(SB_H_X + 9, SB_H_Y, SB_H_X + 9, y1, GuiDrawMode.SET)
    b.line(x1 - 9, SB_H_Y, x1 - 9, y1, GuiDrawMode.SET)
    // Symmetric left & right arrow triangles centered inside the 8x8 arrow interiors.
    var d: ubyte = 0
    while (d < 3) {
        val ty: ubyte = SB_H_Y + 4 - d
        val by: ubyte = SB_H_Y + 5 + d
        val d16: uword = d.toUword()
        b.line(SB_H_X + 3 + d16, ty, SB_H_X + 3 + d16, by, GuiDrawMode.SET)
        b.line(x1 - 3 - d16, ty, x1 - 3 - d16, by, GuiDrawMode.SET)
        d++
    }
    // Stippled 50% grey track between arrow boxes [SB_H_X+10 .. x1-10] (270 px).
    val trackX: uword = SB_H_X + 10
    val trackW: uword = SB_H_W - 20
    b.fillRect(trackX, SB_H_Y + 1, trackW, 8, GuiDrawMode.DITHER)
    // Proportional white-filled thumb (6/26 * 270 = 62 px; travel = 208 px over 20 steps).
    val thumbW: uword = 62
    val travel: uword = trackW - thumbW
    val maxS: ubyte = SHEET_COLS - VIS_COLS
    val thumbOff: uword = if (scrollCol >= maxS) {
        travel
    } else {
        // Exact floor(scrollCol * 208 / 20) = 10 * scrollCol + floor(2 * scrollCol / 5).
        val s: uword = scrollCol.toUword()
        var rem: ubyte = scrollCol shl 1
        var extra: uword = 0
        while (rem >= 5) {
            rem = rem - 5
            extra++
        }
        (s shl 3) + (s shl 1) + extra
    }
    val thumbX: uword = trackX + thumbOff
    b.fillRect(thumbX, SB_H_Y + 1, thumbW, 8, GuiDrawMode.CLEAR)
    b.line(thumbX, SB_H_Y + 1, thumbX, SB_H_Y + 8, GuiDrawMode.SET)
    b.line(thumbX + thumbW - 1, SB_H_Y + 1, thumbX + thumbW - 1, SB_H_Y + 8, GuiDrawMode.SET)
    // Classic Mac 10x10 corner box where vertical and horizontal scrollbars meet.
    b.box(SB_V_X, SB_H_Y, 10, SB_H_H, GuiBoxStyle.SINGLE)
}

@overlay(0)
private fun drawStatusBarOvl(var b: DrawBatch^) {
    if (!showStatusMsg) {
        sbClear()
        val rlen: ubyte = formatCellRef(curRow, curCol, refBuf)
        sbAddBytes(refBuf, rlen)
        if (editing) {
            sbAddStr(a"  EDIT  Ret=OK Esc=Cancel")
        } else {
            val flags: ubyte = sheetCellFlags(curRow, curCol)
            val kind: ubyte = flags & CELL_KIND_MASK
            if (kind == CELL_NUMBER) sbAddStr(a"  NUM")
            else if (kind == CELL_TEXT) sbAddStr(a"  TXT")
            else if (kind == CELL_FORMULA) sbAddStr(a"  FRM")
            else if (kind == CELL_ERROR) sbAddStr(a"  ERR")
            else sbAddStr(a"  ---")
            if ((flags & CELL_FLAG_ERROR) != 0) {
                sbAddStr(a" ")
                sbAddStr(sheetErrorText(sheetCellError(curRow, curCol)))
            }
            sbAddStr(a"  Pool:")
            sbAddDec(sheetPoolUsed())
            sbAddStr(a"/")
            sbAddDec(sheetPoolCapacity())
        }
    }
    sb.draw(b)
}

@overlay(0)
private fun redraw() {
    win.draw {
        clear(win.fgBg)
        drawFormulaBar(this)

        // Column header strip
        fillRect(0, COL_HDR_Y, GRID_X + GRID_W, COL_HDR_H, GuiDrawMode.CLEAR)
        line(0, GRID_Y - 1, GRID_X + GRID_W, GRID_Y - 1, GuiDrawMode.SET)
        line(GRID_X - 1, COL_HDR_Y, GRID_X - 1, GRID_Y + GRID_H, GuiDrawMode.SET)

        var vc: ubyte = 0
        while (vc < VIS_COLS) {
            val col: ubyte = scrollCol + vc
            val cx: uword = GRID_X + (vc.toUword() * CELL_W)
            val isCurCol: bool = col == curCol
            if (isCurCol) {
                fillRect(cx, COL_HDR_Y, CELL_W, COL_HDR_H - 1, GuiDrawMode.SET)
            }
            cellTxtBuf[0] = a'A' + col
            val hdrStyle: ubyte = if (isCurCol) (FontStyle.BOLD | FontStyle.INVERT) else FontStyle.BOLD
            textBytes(cx + 21, COL_HDR_Y + 2, cellTxtBuf, 0, 1, hdrStyle)
            line(cx + CELL_W - 1, COL_HDR_Y, cx + CELL_W - 1, GRID_Y + GRID_H, GuiDrawMode.SET)
            vc++
        }

        // Visible rows (one REU transfer per visible row; only visible cells formatted)
        var vr: ubyte = 0
        while (vr < VIS_ROWS) {
            val row: ubyte = scrollRow + vr
            val ry: ubyte = GRID_Y + (vr * CELL_H)
            val isCurRow: bool = row == curRow
            if (isCurRow) {
                fillRect(0, ry, ROW_HDR_W - 1, CELL_H - 1, GuiDrawMode.SET)
            }
            val rLen: ubyte = guiBufAppendDec(cellTxtBuf, 0, (row + 1).toUword(), 4)
            val rStyle: ubyte = if (isCurRow) FontStyle.INVERT else FontStyle.NORMAL
            textBytes(2, ry + 1, cellTxtBuf, 0, rLen, rStyle)

            sheetRowFetch(row, sheetRowScratch)
            vc = 0
            while (vc < VIS_COLS) {
                val col: ubyte = scrollCol + vc
                val cx: uword = GRID_X + (vc.toUword() * CELL_W)
                val isSel: bool = isCurRow && col == curCol
                if (isSel) {
                    fillRect(cx, ry, CELL_W - 1, CELL_H - 1, GuiDrawMode.SET)
                }
                val rawLen: ubyte = sheetFormatRowCell(sheetRowScratch, col, cellTxtBuf, 44)
                if (rawLen > 0) {
                    val fitLen: ubyte = clipBytesToPx(cellTxtBuf, rawLen, CELL_TEXT_MAX_PX)
                    if (fitLen > 0) {
                        val cStyle: ubyte = if (isSel) FontStyle.INVERT else FontStyle.NORMAL
                        textBytes(cx + 2, ry + 1, cellTxtBuf, 0, fitLen, cStyle)
                    }
                }
                vc++
            }
            line(0, ry + CELL_H - 1, GRID_X + GRID_W, ry + CELL_H - 1, GuiDrawMode.SET)
            vr++
        }

        scrollBar(SB_V_X, SB_V_Y, SB_V_H, SHEET_ROWS, VIS_ROWS, scrollRow)
        drawHScrollBar(this)
        drawStatusBarOvl(this)
    }
}

// --- Cold Menu / Clipboard / File Actions (Overlay 0 / Overlay 3) ---

@overlay(0)
private fun actionNewOvl() {
    editing = false
    sheetClear()
    curRow = 0
    curCol = 0
    scrollRow = 0
    scrollCol = 0
    fnameLen = guiBufSetStr(fnameBuf, a"SHEET.CSV", FNAME_MAX)
    hasSavedName = false
    syncFormulaBarFromCell()
    setStatusMsg(a"New spreadsheet")
    redraw()
}

@overlay(0)
private fun actionCopyOvl() {
    if (!editing) syncFormulaBarFromCell()
    if (editLine.len == 0) {
        guiClipClear()
        setStatusMsg(a"Copied empty cell")
    } else {
        guiClipWriteRange(editBuf, 0, editLine.len)
        setStatusMsg(a"Copied cell")
    }
    redraw()
}

@overlay(0)
private fun actionCutOvl() {
    if (!editing) syncFormulaBarFromCell()
    if (editLine.len > 0) {
        guiClipWriteRange(editBuf, 0, editLine.len)
    } else {
        guiClipClear()
    }
    editing = false
    sheetClearCell(curRow, curCol)
    sheetMarkFormulaDirty()
    sheetRecalcAll()
    syncFormulaBarFromCell()
    setStatusMsg(a"Cut cell")
    redraw()
}

@overlay(0)
private fun actionPasteOvl() {
    val n: ubyte = guiClipReadBytes(editBuf, EDIT_MAX, true)
    if (n == 0) {
        setStatusMsg(a"Clipboard empty")
        redraw()
        return
    }
    editBuf[n] = 0
    editLine.len = n
    editLine.pos = n
    editLine.mark = GUI_NO_MARK
    editing = false
    if (commitInputToCell(editBuf, n)) {
        syncFormulaBarFromCell()
        if (!showStatusMsg) setStatusMsg(a"Pasted cell")
    } else {
        editing = true
    }
    redraw()
}

@overlay(0)
private fun actionClearCellOvl() {
    editing = false
    sheetClearCell(curRow, curCol)
    sheetMarkFormulaDirty()
    sheetRecalcAll()
    syncFormulaBarFromCell()
    setStatusMsg(a"Cleared cell")
    redraw()
}

@overlay(3)
private fun probeUtf8Ovl() {
    if (iecUtf8Probed) return
    iecUtf8Probed = true
    iecUtf8Mode = iecEnableUtf8(iecDevice)
}

@overlay(3)
private fun doSaveCsvOvl(nameBuf: ubyte[], nameLen: ubyte) {
    if (nameLen == 0) return
    setStatusMsg(a"Saving CSV...")
    redraw()
    probeUtf8Ovl()
    val st: ubyte = sheetSaveCsv(iecDevice, nameBuf, nameLen, iecUtf8Mode, ioStatusBuf, 46)
    if (st == CSV_IO_OK) {
        fnameLen = guiBufAppendBytes(fnameBuf, 0, nameBuf, nameLen, FNAME_MAX)
        hasSavedName = true
        sbClear()
        sbAddStr(a"Saved ")
        sbAddBytes(fnameBuf, fnameLen)
        sbAddStr(a" (")
        sbAddDec(csvLastBytes)
        sbAddStr(a" B)")
        showStatusMsg = true
    } else if (st == CSV_IO_ERR_STATUS) {
        var l: ubyte = 0
        while (l < 46 && ioStatusBuf[l] != 0) l++
        setStatusBytes(ioStatusBuf, l)
    } else {
        setStatusMsg(a"Save error")
    }
    redraw()
}

@overlay(3)
private fun doOpenCsvOvl(nameBuf: ubyte[], nameLen: ubyte) {
    if (nameLen == 0) return
    setStatusMsg(a"Opening CSV...")
    redraw()
    probeUtf8Ovl()
    val st: ubyte = sheetLoadCsv(iecDevice, nameBuf, nameLen, iecUtf8Mode, ioStatusBuf, 46)
    if (st == CSV_IO_OK || st == CSV_IO_ERR_FULL) {
        fnameLen = guiBufAppendBytes(fnameBuf, 0, nameBuf, nameLen, FNAME_MAX)
        hasSavedName = true
        curRow = 0
        curCol = 0
        scrollRow = 0
        scrollCol = 0
        editing = false
        syncFormulaBarFromCell()
        if (st == CSV_IO_ERR_FULL) {
            setStatusMsg(a"Opened (#FULL: truncated)")
        } else {
            sbClear()
            sbAddStr(a"Opened ")
            sbAddBytes(fnameBuf, fnameLen)
            showStatusMsg = true
        }
    } else if (st == CSV_IO_ERR_STATUS) {
        var l: ubyte = 0
        while (l < 46 && ioStatusBuf[l] != 0) l++
        setStatusBytes(ioStatusBuf, l)
    } else {
        setStatusMsg(a"Open error")
    }
    redraw()
}

@overlay(3)
private fun runFilePickerOvl(mode: ubyte) {
    var picked: ubyte[48]
    val res: ubyte = filePickRun(mode, iecDevice, fnameBuf, fnameLen, guiBootDevice, picked, FNAME_MAX)
    if (res == FILE_REQ_ACCEPT && filePickLastLen > 0) {
        if (filePickLastDevice != iecDevice) {
            iecDevice = filePickLastDevice
            iecUtf8Probed = false
        }
        if (mode == FILE_REQ_OPEN) {
            doOpenCsvOvl(picked, filePickLastLen)
        } else {
            doSaveCsvOvl(picked, filePickLastLen)
        }
    } else if (res == FILE_REQ_ERROR) {
        setStatusMsg(a"Cannot launch PICKER")
        redraw()
    } else {
        setStatusMsg(a"Cancelled")
        redraw()
    }
}

// --- Input Handlers ---

@overlay(5)
private fun beginEditPrefilled() {
    syncFormulaBarFromCell()
    editing = true
    clearStatusMsg()
}

@overlay(5)
private fun navMoved(): bool {
    ensureSelectionVisible()
    syncFormulaBarFromCell()
    clearStatusMsg()
    return true
}

@overlay(5)
private fun handleKeyDown(ev: GuiEvent^): bool {
    val ch: ubyte = ev.keyChar()
    val code: ubyte = guiEventKeyCode(ev)
    val ctrl: ubyte = guiCtrlKeyLower(ev)

    if (editing) {
        if (guiLineHandleKey(editLine, editBuf, ev)) {
            clearStatusMsg()
            return true
        }
        if (code == GuiKey.ESC) {
            editing = false
            syncFormulaBarFromCell()
            clearStatusMsg()
            return true
        }
        if (code == GuiKey.RETURN) {
            if (commitInputToCell(editBuf, editLine.len)) {
                editing = false
                if (curRow + 1 < SHEET_ROWS) curRow++
                ensureSelectionVisible()
                syncFormulaBarFromCell()
            }
            return true
        }
        return false
    }

    if (ctrl != 0) {
        if (ctrl == a'c') { actionCopyOvl(); return false }
        if (ctrl == a'x') { actionCutOvl(); return false }
        if (ctrl == a'v') { actionPasteOvl(); return false }
        if (ctrl == a'n') { actionNewOvl(); return false }
        return false
    }

    if (code == GuiKey.UP) { if (curRow > 0) curRow--; return navMoved() }
    if (code == GuiKey.DOWN) { if (curRow + 1 < SHEET_ROWS) curRow++; return navMoved() }
    if (code == GuiKey.LEFT) { if (curCol > 0) curCol--; return navMoved() }
    if (code == GuiKey.RIGHT) { if (curCol + 1 < SHEET_COLS) curCol++; return navMoved() }
    if (ch == 0x09) {
        if ((ev.mods & GuiMod.SHIFT) != 0) { if (curCol > 0) curCol-- }
        else { if (curCol + 1 < SHEET_COLS) curCol++ }
        return navMoved()
    }
    if (code == GuiKey.HOME) { curRow = 0; curCol = 0; return navMoved() }
    if (code == GuiKey.F1) { curRow = if (curRow >= VIS_ROWS) curRow - VIS_ROWS else 0; return navMoved() }
    if (code == GuiKey.F3) { curRow = if (curRow + VIS_ROWS < SHEET_ROWS) curRow + VIS_ROWS else SHEET_ROWS - 1; return navMoved() }
    if (code == GuiKey.RETURN) { beginEditPrefilled(); return true }
    if (code == GuiKey.BACKSPACE) { actionClearCellOvl(); return false }

    val cp: uword = guiEventKeyChar(ev)
    if (cp != 0) {
        var enc: ubyte[3]
        val n: ubyte = guiUtf8Encode(cp, enc)
        var i: ubyte = 0
        while (i < n) { editBuf[i] = enc[i]; i++ }
        editBuf[n] = 0
        editLine.len = n
        editLine.pos = n
        editLine.mark = GUI_NO_MARK
        editLine.dragging = false
        editLine.maxLen = EDIT_MAX
        editing = true
        clearStatusMsg()
        return true
    }
    return false
}

@overlay(5)
private fun handleMouseDown(ev: GuiEvent^): bool {
    val mx: uword = ev.x
    val my: ubyte = ev.y

    // Click inside formula bar -> start/continue editing prefilled
    if (my >= FBAR_Y && my < FBAR_Y + FBAR_H && mx >= FBAR_X && mx < FBAR_X + FBAR_W) {
        if (!editing) {
            beginEditPrefilled()
        }
        return true
    }

    // Vertical scrollbar click
    if (mx >= SB_V_X && my >= SB_V_Y && my < SB_V_Y + SB_V_H) {
        val nextScroll: ubyte = guiScrollBarClick(mx, my, SB_V_X, SB_V_Y, SB_V_H, SHEET_ROWS, VIS_ROWS, scrollRow)
        if (nextScroll != scrollRow) {
            scrollRow = nextScroll
            return true
        }
        return false
    }

    // Horizontal scrollbar click
    if (my >= SB_H_Y && my < SB_H_Y + SB_H_H && mx >= SB_H_X && mx < SB_H_X + SB_H_W) {
        val maxS: ubyte = SHEET_COLS - VIS_COLS
        var nextC: ubyte = scrollCol
        if (mx < SB_H_X + 10) {
            if (nextC > 0) nextC--
        } else if (mx >= SB_H_X + SB_H_W - 10) {
            if (nextC < maxS) nextC++
        } else if (mx < SB_H_X + (SB_H_W ushr 1)) {
            nextC = if (nextC >= 5) nextC - 5 else 0
        } else {
            nextC = if (nextC + 5 < maxS) nextC + 5 else maxS
        }
        if (nextC != scrollCol) {
            scrollCol = nextC
            return true
        }
        return false
    }

    // Grid cell click
    if (mx >= GRID_X && mx < GRID_X + GRID_W && my >= GRID_Y && my < GRID_Y + GRID_H) {
        if (editing) {
            if (!commitInputToCell(editBuf, editLine.len)) {
                return true
            }
            editing = false
        }
        var relC: ubyte = 0
        var remX: uword = mx - GRID_X
        while (remX >= CELL_W && relC + 1 < VIS_COLS) {
            remX = remX - CELL_W
            relC++
        }
        var relR: ubyte = 0
        var remY: ubyte = my - GRID_Y
        while (remY >= CELL_H && relR + 1 < VIS_ROWS) {
            remY = remY - CELL_H
            relR++
        }
        val targetRow: ubyte = scrollRow + relR
        val targetCol: ubyte = scrollCol + relC
        if (targetRow == curRow && targetCol == curCol) {
            beginEditPrefilled()
        } else {
            curRow = targetRow
            curCol = targetCol
            syncFormulaBarFromCell()
            clearStatusMsg()
        }
        return true
    }
    return false
}

fun main() {
    val bd: ubyte = guiBootDevice
    iecDevice = if (bd >= 8 && bd <= 30) bd else 8
    fnameLen = guiBufSetStr(fnameBuf, a"SHEET.CSV", FNAME_MAX)

    if (!sheetInit()) {
        sysExit()
        while (true) {}
    }

    win.open(
        col = WIN_COL,
        row = WIN_ROW,
        wCols = WIN_W_COLS,
        hRows = WIN_H_ROWS,
        title = a"Sheet"
    )
    win.menuBarTable(SHEET_MENU, 14)
    syncFormulaBarFromCell()
    redraw()

    win.eventLoop {
        var dirty: bool = false
        if (isClose() || isMenu(5)) {
            win.close()
        } else if (isMenu(1)) {
            actionNewOvl()
        } else if (isMenu(2)) {
            runFilePickerOvl(FILE_REQ_OPEN)
        } else if (isMenu(3)) {
            if (hasSavedName && fnameLen > 0) {
                doSaveCsvOvl(fnameBuf, fnameLen)
            } else {
                runFilePickerOvl(FILE_REQ_SAVE)
            }
        } else if (isMenu(4)) {
            runFilePickerOvl(FILE_REQ_SAVE)
        } else if (isMenu(10)) {
            actionCutOvl()
        } else if (isMenu(11)) {
            actionCopyOvl()
        } else if (isMenu(12)) {
            actionPasteOvl()
        } else if (isMenu(13)) {
            actionClearCellOvl()
        } else if (isMenu(14)) {
            sheetMarkFormulaDirty()
            sheetRecalcAll()
            setStatusMsg(a"Recalculated")
            dirty = true
        } else if (isMenu(20)) {
            setStatusMsg(a"Sheet 26x100 REU Fixed-Dec")
            dirty = true
        } else if (isKeyDown()) {
            dirty = handleKeyDown(this)
        } else if (isMouseDown()) {
            dirty = handleMouseDown(this)
        }
        if (dirty && win.running) {
            redraw()
        }
    }

    sysExit()
    while (true) {}
}
