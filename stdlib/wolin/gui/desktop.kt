package wolin.gui

import c64.reu.*
import wolin.os.*

// Minimal desktop icon grid for Wolin GUI OS.
//
// Only Core OS system icons live on the desktop; all user applications are
// loaded on demand from the filesystem via Volumes (Files).
//
// 24x16 line-art icon bitmaps live in REU Bank 0 at $9800 (appended to
// `sysfont.bin`, 48 B per glyph -> zero .rodata in gui_server).
//
// Layout (4 cols x 3 rows = 32x24 px per tile, right margin):
//   0 = Files (col 35, row 3, glyph 0)
//   1 = Tasks (col 35, row 7, glyph 5)
//   2 = Web   (col 35, row 11, glyph 6)

const val GUI_ICON_COUNT: ubyte = 3
const val GUI_ICON_NONE: ubyte = 0xff
const val GUI_ICON_W: ubyte = 4
const val GUI_ICON_H: ubyte = 3
const val GUI_ICON_REU_BASE: uword = 0x9800
const val GUI_DBLCLICK_TICKS: uword = 32 // ~0.64 s at 50 Hz

private const val GUI_OVL_DESKTOP: ubyte = 2

// Icon tables indexed by 0..2 (0 = Files, 1 = Tasks, 2 = Web; stored in .ovl2).
@section(".ovl2")
private const val ICON_COL: ubyte[3] = [35, 35, 35]
@section(".ovl2")
private const val ICON_ROW: ubyte[3] = [3, 7, 11]
@section(".ovl2")
private const val ICON_GLYPH: ubyte[3] = [0, 5, 6]

// Packed ASCII labels + start offsets + lengths ("FilesTasksWeb")
@section(".ovl2")
private const val ICON_LABELS: ubyte[13] = [
    0x46, 0x69, 0x6c, 0x65, 0x73,             // "Files" (0, 5)
    0x54, 0x61, 0x73, 0x6b, 0x73,             // "Tasks" (5, 5)
    0x57, 0x65, 0x62                          // "Web"   (10, 3)
]
@section(".ovl2")
private const val ICON_LBL_OFF: ubyte[3] = [0, 5, 10]
@section(".ovl2")
private const val ICON_LBL_LEN: ubyte[3] = [5, 5, 3]

// 24-byte REU fetch buffer in free VIC Bank 3 gap ($FF80-$FF97; $FF40-$FF7F is font ranges).
private var guiIconRowTmp: ubyte[24]^0xff80

@section(".bss") var guiSelectedIcon: ubyte = 0
@section(".bss") private var guiLastIconClickTick: uword = 0

fun guiDesktopInit() {
    guiSelectedIcon = GUI_ICON_NONE
    guiLastIconClickTick = 0
}

// Return icon index (0..2) covering cell ([col], [row]), or GUI_ICON_NONE.
@section(".ovl2")
private fun guiDesktopIconAtOvl(col: ubyte, row: ubyte): ubyte {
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

@section(".ovl2")
private fun markIconDirty(idx: ubyte) {
    if (idx < GUI_ICON_COUNT) {
        guiMarkDirtyRect(ICON_COL[idx], ICON_ROW[idx], GUI_ICON_W, GUI_ICON_H)
    }
}

// Render desktop icon pixels (if any) into live VIC Bank 3 bitmap cell at
// [bmpOff] for desktop cell ([col], [row]). Called before drop shadow overlay.
@section(".ovl2")
private fun guiDesktopCompositeCellOvl(col: ubyte, row: ubyte, bmpOff: uword) {
    val idx: ubyte = guiDesktopIconAtOvl(col, row)
    if (idx == GUI_ICON_NONE) return
    val lCol: ubyte = col - ICON_COL[idx]
    val lRow: ubyte = row - ICON_ROW[idx]

    if (lRow < 2) {
        // Fetch 24 bytes (3 cells x 8 scanlines) of the 24x16 icon row from REU Bank 0.
        var reuOff: uword = GUI_ICON_REU_BASE + (ICON_GLYPH[idx].toUword() * 48)
        if (lRow != 0) reuOff = reuOff + 24
        guiReuXfer(0xff80, 0, reuOff, 24, ReuCommand.FETCH)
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

noinline fun guiDesktopCompositeCell(col: ubyte, row: ubyte, bmpOff: uword) {
    // Fast resident reject: all desktop icons live in cols 35..38, rows 3..13.
    if (col < 35 || col > 38 || row < 3 || row > 13) return
    val prev: ubyte = procOvlEnter(GUI_OVL_DESKTOP)
    defer { procOvlLeave(prev) }
    guiDesktopCompositeCellOvl(col, row, bmpOff)
}

// Handle a left-click on an uncovered desktop cell ([col], [row]).
// Single-click selects the icon; double-click launches/focuses its app.
@section(".ovl2")
private fun guiDesktopHandleClickOvl(col: ubyte, row: ubyte) {
    val idx: ubyte = guiDesktopIconAtOvl(col, row)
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
        guiActivateSystemApp(idx)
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

noinline fun guiDesktopHandleClick(col: ubyte, row: ubyte) {
    val prev: ubyte = procOvlEnter(GUI_OVL_DESKTOP)
    defer { procOvlLeave(prev) }
    guiDesktopHandleClickOvl(col, row)
}
