package wolin.gui

import c64.reu.*

// Window descriptor table, 16 KiB REU window backing-store pool (Banks 2..4),
// dirty-cell bitmask, and 320-byte cell-row draw cache.
// Runs inside gui_server.wproc (REU Bank 5, $6000-$BFFF).

const val GUI_MAX_WINDOWS: ubyte = 12
const val GUI_WIN_TITLE_MAX: ubyte = 24
const val GUI_TASK_NONE: ubyte = 0xff
const val GUI_MENUBAR_ROWS: ubyte = 2
const val GUI_CHROME_ROWS: ubyte = 2

const val GUI_OWNER_DESKTOP: ubyte = 0xfe
const val GUI_OWNER_MENUBAR: ubyte = 0xfd
const val GUI_OWNER_DROPDOWN: ubyte = 0xfc
const val GUI_OWNER_SYSTEM: ubyte = 0xfb

// --- Window table (SoA for fast 6502 indexing) ---

@section(".bss") var guiWinUsed: bool[12]
@section(".bss") var guiWinOwner: ubyte[12]
@section(".bss") var guiWinCol: ubyte[12]
@section(".bss") var guiWinRow: ubyte[12]
@section(".bss") var guiWinWCols: ubyte[12]
@section(".bss") var guiWinHRows: ubyte[12]
@section(".bss") var guiWinFlags: ubyte[12]
@section(".bss") var guiWinColor: ubyte[12]
@section(".bss") var guiWinChromeColor: ubyte[12]
@section(".bss") var guiWinTitleLen: ubyte[12]
// Placed in free no-KERNAL low RAM ($0640-$075F, 288 B = 12 x 24 B titles).
var guiWinTitle: ubyte[uword, 288]^0x0640
@section(".bss") var guiWinZOrder: ubyte[12]        // bottom-to-top
@section(".bss") var guiWinZCount: ubyte = 0
@section(".bss") var guiActiveWin: ubyte = 0        // GUI_WIN_NONE when none

// --- Dirty-cell tracking in free no-KERNAL low RAM ($0760-$07DC, 125 B) ---
// 40 cells per row = exact 5 bytes per row.

var guiDirtyCells: ubyte[125]^0x0760
@section(".bss") var guiMenuBarEnabled: bool = false
@section(".bss") var guiDesktopColor: ubyte = 0
@section(".bss") var guiDesktopDitherEven: ubyte = 0
@section(".bss") var guiDesktopDitherOdd: ubyte = 0

// --- 320-byte resident cell-row draw cache in free no-KERNAL low RAM ($0500-$063F) ---

const val GUI_ROW_BUF_ADDR: uword = 0x0500
var guiRowBuf: ubyte[uword, 320]^0x0500
@section(".bss") internal var guiRowCacheWin: ubyte = 0
@section(".bss") internal var guiRowCacheRow: ubyte = 0
@section(".bss") internal var guiRowCacheDirty: bool = false
@section(".bss") private var guiReuFillByte: ubyte = 0

private var guiSurfIrqMask: bool^CPU.I

internal const val GUI_DIRTY_BIT: ubyte[8] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80]
internal const val GUI_ROW_DIRTY_OFF: ubyte[25] = { r -> r * 5 }

// --- REU slot address math (bit shifts only) ---

inline fun guiWinReuBank(winId: ubyte): ubyte {
    return 2 + (winId ushr 2)
}

inline fun guiWinReuBase(winId: ubyte): uword {
    return (winId & 3).toUword() shl 14
}

noinline fun guiWinClientRow0(winId: ubyte): ubyte {
    return if ((guiWinFlags[winId] & GuiWinFlag.CHROME) != 0) guiWinRow[winId] + GUI_CHROME_ROWS else guiWinRow[winId]
}

noinline fun guiWinClientHRows(winId: ubyte): ubyte {
    val h: ubyte = guiWinHRows[winId]
    if ((guiWinFlags[winId] & GuiWinFlag.CHROME) != 0) {
        return if (h > GUI_CHROME_ROWS) h - GUI_CHROME_ROWS else 0
    }
    return h
}

inline fun guiWinRowBytes(winId: ubyte): uword {
    return guiWinWCols[winId].toUword() shl 3
}

noinline fun guiWinBitmapRowReu(winId: ubyte, clientRow: ubyte): udword {
    val off: uword = guiWinReuBase(winId) + (clientRow.toUword() * guiWinRowBytes(winId))
    return udword(guiWinReuBank(winId).toUword(), off)
}

noinline fun guiWinColorRowReu(winId: ubyte, clientRow: ubyte): udword {
    val off: uword = guiWinReuBase(winId) + 0x2000 + (clientRow.toUword() * guiWinWCols[winId].toUword())
    return udword(guiWinReuBank(winId).toUword(), off)
}

// Fill [length] bytes in REU starting at [bank]:[offset] with [value] via 1 DMA op.
noinline fun guiReuFill(bank: ubyte, offset: uword, length: uword, value: ubyte) {
    if (length == 0) return
    val savedI: bool = guiSurfIrqMask
    guiSurfIrqMask = true
    defer { guiSurfIrqMask = savedI }
    guiReuFillByte = value
    asm("")
    reuAddressControl = ReuAddressControl.FIX_C64
    reuC64Base = addrOf(guiReuFillByte)
    reuBaseLow = offset.lo
    reuBaseHigh = offset.hi
    reuBaseBank = bank
    reuTransferLength = length
    reuCommand = ReuCommand.STASH
    reuAddressControl = ReuAddressControl.COUNT_BOTH
    asm("")
}

// --- Dirty-cell helpers ---

fun guiMarkCellDirty(col: ubyte, row: ubyte) {
    if (col >= GUI_COLS || row >= GUI_ROWS) return
    val idx: ubyte = GUI_ROW_DIRTY_OFF[row] + (col ushr 3)
    guiDirtyCells[idx] = guiDirtyCells[idx] | GUI_DIRTY_BIT[col & 7]
}

noinline fun guiMarkDirtyRect(col: ubyte, row: ubyte, wCols: ubyte, hRows: ubyte) {
    if (wCols == 0 || hRows == 0 || col >= GUI_COLS || row >= GUI_ROWS) return
    var endCol: ubyte = col + wCols
    if (endCol > GUI_COLS) endCol = GUI_COLS
    var endRow: ubyte = row + hRows
    if (endRow > GUI_ROWS) endRow = GUI_ROWS
    var r: ubyte = row
    while (r < endRow) {
        val rowOff: ubyte = GUI_ROW_DIRTY_OFF[r]
        var c: ubyte = col
        while (c < endCol) {
            val idx: ubyte = rowOff + (c ushr 3)
            guiDirtyCells[idx] = guiDirtyCells[idx] | GUI_DIRTY_BIT[c & 7]
            c++
        }
        r++
    }
}

noinline fun guiMarkWindowShadowDirty(col: ubyte, row: ubyte, wCols: ubyte, hRows: ubyte) {
    guiMarkDirtyRect(col, row, wCols + 1, hRows + 1)
}

noinline fun guiMarkAllDirty() {
    var i: ubyte = 0
    while (i < 125) {
        guiDirtyCells[i] = 0xff
        i++
    }
}

fun guiMarkWinClientRowDirty(winId: ubyte, clientRow: ubyte) {
    if (winId >= GUI_MAX_WINDOWS || !guiWinUsed[winId]) return
    val screenRow: ubyte = guiWinClientRow0(winId) + clientRow
    guiMarkDirtyRect(guiWinCol[winId], screenRow, guiWinWCols[winId], 1)
}

// --- 320-byte cell-row draw cache ---

noinline fun guiRowFlush() {
    if (guiRowCacheDirty && guiRowCacheWin < GUI_MAX_WINDOWS && guiWinUsed[guiRowCacheWin]) {
        val winId: ubyte = guiRowCacheWin
        val cRow: ubyte = guiRowCacheRow
        swapOut(GUI_ROW_BUF_ADDR, guiWinBitmapRowReu(winId, cRow), guiWinRowBytes(winId))
        guiMarkWinClientRowDirty(winId, cRow)
    }
    guiRowCacheDirty = false
}

fun guiRowInvalidate() {
    guiRowCacheWin = GUI_WIN_NONE
    guiRowCacheRow = 0
    guiRowCacheDirty = false
}

noinline fun guiRowLoad(winId: ubyte, clientRow: ubyte) {
    if (guiRowCacheWin == winId && guiRowCacheRow == clientRow) {
        return
    }
    guiRowFlush()
    swapIn(GUI_ROW_BUF_ADDR, guiWinBitmapRowReu(winId, clientRow), guiWinRowBytes(winId))
    guiRowCacheWin = winId
    guiRowCacheRow = clientRow
    guiRowCacheDirty = false
}

inline fun guiRowMarkDirty() {
    guiRowCacheDirty = true
}

// Clear a window's REU client bitmap to 0 and color cells to [fgBg].
noinline fun guiSurfaceClear(winId: ubyte, fgBg: ubyte) {
    if (winId >= GUI_MAX_WINDOWS || !guiWinUsed[winId]) return
    if (guiRowCacheWin == winId) {
        guiRowInvalidate()
    }
    val ch: ubyte = guiWinClientHRows(winId)
    val cells: uword = guiWinWCols[winId].toUword() * ch.toUword()
    val bank: ubyte = guiWinReuBank(winId)
    val base: uword = guiWinReuBase(winId)
    guiReuFill(bank, base, cells shl 3, 0)
    guiReuFill(bank, base + 0x2000, cells, fgBg)
    guiWinColor[winId] = fgBg
    guiMarkDirtyRect(guiWinCol[winId], guiWinClientRow0(winId), guiWinWCols[winId], ch)
}

// Set a rectangular region of cell colors inside a window's REU color surface.
noinline fun guiSurfaceSetColorRect(
    winId: ubyte,
    col: ubyte,
    row: ubyte,
    wCols: ubyte,
    hRows: ubyte,
    fgBg: ubyte
) {
    if (winId >= GUI_MAX_WINDOWS || !guiWinUsed[winId]) return
    val maxW: ubyte = guiWinWCols[winId]
    val maxH: ubyte = guiWinClientHRows(winId)
    if (col >= maxW || row >= maxH || wCols == 0 || hRows == 0) return
    var cw: ubyte = wCols
    if (col + cw > maxW) cw = maxW - col
    var ch: ubyte = hRows
    if (row + ch > maxH) ch = maxH - row
    val bank: ubyte = guiWinReuBank(winId)
    val colorBase: uword = guiWinReuBase(winId) + 0x2000
    var r: ubyte = 0
    while (r < ch) {
        val off: uword = colorBase + ((row + r).toUword() * maxW.toUword()) + col.toUword()
        guiReuFill(bank, off, cw.toUword(), fgBg)
        r++
    }
    guiMarkDirtyRect(guiWinCol[winId] + col, guiWinClientRow0(winId) + row, cw, ch)
}
