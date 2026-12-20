package wolin.gui

import c64.reu.*
import wolin.os.*

// Clickable desktop icon grid for Wolin GUI OS.
//
// 6 crisp 24x16 line-art icons stored in REU Bank 0 at $9000 (appended to
// `sysfont.bin` at offset $1000, 6 x 48 B = 288 B -> zero .rodata in gui_server).
//
// Layout (4 cols x 3 rows = 32x24 px per tile):
//   Left margin (Apps, col 0..3):     Hello (row 3), Notes (row 7), Calc (row 11), Clock (row 15)
//   Right margin (System, col 35..38): Volumes (row 3), Tasks (row 7)

const val GUI_ICON_COUNT: ubyte = 6
const val GUI_ICON_NONE: ubyte = 0xff
const val GUI_ICON_W: ubyte = 4
const val GUI_ICON_H: ubyte = 3
const val GUI_ICON_REU_BASE: uword = 0x9800
const val GUI_DBLCLICK_TICKS: uword = 32 // ~0.64 s at 50 Hz

// Icon tables indexed by 0..5:
//   0 = Volumes (REU Bank 10), 1 = Hello (Bank 6), 2 = Notes (Bank 8),
//   3 = Calc (Bank 9), 4 = Clock (Bank 7), 5 = Tasks (system Task Info popup).
private const val ICON_COL: ubyte[6] = [35, 0, 0, 0, 0, 35]
private const val ICON_ROW: ubyte[6] = [3, 3, 7, 11, 15, 7]
private const val ICON_BANK: ubyte[6] = [10, 6, 8, 9, 7, 11]

// Packed ASCII labels + start offsets + lengths ("FilesHelloNotesCalcClockTasks")
private const val ICON_LABELS: ubyte[29] = [
    0x46, 0x69, 0x6c, 0x65, 0x73,             // "Files" (0, 5)
    0x48, 0x65, 0x6c, 0x6c, 0x6f,             // "Hello" (5, 5)
    0x4e, 0x6f, 0x74, 0x65, 0x73,             // "Notes" (10, 5)
    0x43, 0x61, 0x6c, 0x63,                   // "Calc"  (15, 4)
    0x43, 0x6c, 0x6f, 0x63, 0x6b,             // "Clock" (19, 5)
    0x54, 0x61, 0x73, 0x6b, 0x73              // "Tasks" (24, 5)
]
private const val ICON_LBL_OFF: ubyte[6] = [0, 5, 10, 15, 19, 24]
private const val ICON_LBL_LEN: ubyte[6] = [5, 5, 5, 4, 5, 5]

// 24-byte REU fetch buffer in free VIC Bank 3 gap ($FF80-$FF97; $FF40-$FF7F is font ranges).
private var guiIconRowTmp: ubyte[24]^0xff80

@section(".bss") var guiSelectedIcon: ubyte = 0
@section(".bss") private var guiLastIconClickTick: uword = 0

fun guiDesktopInit() {
    guiSelectedIcon = GUI_ICON_NONE
    guiLastIconClickTick = 0
}

// Return icon index (0..5) covering cell ([col], [row]), or GUI_ICON_NONE.
noinline fun guiDesktopIconAt(col: ubyte, row: ubyte): ubyte {
    var i: ubyte = 0
    while (i < GUI_ICON_COUNT) {
        val c0: ubyte = ICON_COL[i]
        val r0: ubyte = ICON_ROW[i]
        if (col >= c0 && col < c0 + GUI_ICON_W &&
            row >= r0 && row < r0 + GUI_ICON_H
        ) {
            return i
        }
        i++
    }
    return GUI_ICON_NONE
}

private noinline fun markIconDirty(idx: ubyte) {
    if (idx < GUI_ICON_COUNT) {
        guiMarkDirtyRect(ICON_COL[idx], ICON_ROW[idx], GUI_ICON_W, GUI_ICON_H)
    }
}

// Render desktop icon pixels (if any) into live VIC Bank 3 bitmap cell at
// [bmpOff] for desktop cell ([col], [row]). Called before drop shadow overlay.
noinline fun guiDesktopCompositeCell(col: ubyte, row: ubyte, bmpOff: uword) {
    val idx: ubyte = guiDesktopIconAt(col, row)
    if (idx == GUI_ICON_NONE) return
    val lCol: ubyte = col - ICON_COL[idx]
    val lRow: ubyte = row - ICON_ROW[idx]

    if (lRow < 2) {
        // Fetch 24 bytes (3 cells x 8 scanlines) of the 24x16 icon row from REU Bank 0.
        var reuOff: uword = GUI_ICON_REU_BASE + (idx.toUword() * 48)
        if (lRow != 0) reuOff = reuOff + 24
        swapIn(0xff80, udword(0, reuOff), 24)
        var y: ubyte = 0
        while (y < 8) {
            val lo: ubyte = if (lCol > 0) guiIconRowTmp[((lCol - 1) shl 3) + y] shl 4 else 0
            val hi: ubyte = if (lCol < 3) guiIconRowTmp[(lCol shl 3) + y] ushr 4 else 0
            guiBitmap[bmpOff + y.toUword()] = lo | hi
            y++
        }
    } else {
        // Row 2: centered 32px-wide label (inverted pill when selected).
        val sel: bool = (idx == guiSelectedIcon)
        guiRowInvalidate()
        val fill: ubyte = if (sel) 0xff else 0x00
        var p: ubyte = 0
        while (p < 32) {
            guiRowBuf[p.toUword()] = fill
            p++
        }
        val off: ubyte = ICON_LBL_OFF[idx]
        val len: ubyte = ICON_LBL_LEN[idx]
        val w: uword = guiMeasureTextAddr(addrOf(ICON_LABELS) + off.toUword(), len, FontStyle.NORMAL)
        val sx: uword = if (w < 32) (32 - w) ushr 1 else 0
        val st: ubyte = if (sel) FontStyle.INVERT else FontStyle.NORMAL
        guiDrawUtf8SliceAddrToRow(
            GUI_ROW_BUF_ADDR, 32, sx, 0,
            addrOf(ICON_LABELS), off.toUword(), len, st, 0, 7
        )
        val srcOff: uword = lCol.toUword() shl 3
        var y: ubyte = 0
        while (y < 8) {
            guiBitmap[bmpOff + y.toUword()] = guiRowBuf[srcOff + y.toUword()]
            y++
        }
    }
}

// Handle a left-click on an uncovered desktop cell ([col], [row]).
// Single-click selects the icon; double-click launches/focuses its app.
noinline fun guiDesktopHandleClick(col: ubyte, row: ubyte) {
    val idx: ubyte = guiDesktopIconAt(col, row)
    val now: uword = sysTicks()
    if (idx == GUI_ICON_NONE) {
        if (guiSelectedIcon != GUI_ICON_NONE) {
            val prev: ubyte = guiSelectedIcon
            guiSelectedIcon = GUI_ICON_NONE
            markIconDirty(prev)
        }
        return
    }
    if (idx == guiSelectedIcon && (now - guiLastIconClickTick) <= GUI_DBLCLICK_TICKS) {
        guiSelectedIcon = GUI_ICON_NONE
        markIconDirty(idx)
        guiActivateAppBank(ICON_BANK[idx])
        return
    }
    val prev: ubyte = guiSelectedIcon
    guiSelectedIcon = idx
    guiLastIconClickTick = now
    if (prev != GUI_ICON_NONE && prev != idx) {
        markIconDirty(prev)
    }
    markIconDirty(idx)
}
