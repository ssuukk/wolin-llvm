package wolin.gui

import c64.reu.*
import c64.vic.*

// Top Menu Bar (Row 0, y = 0..7) and server-driven dropdown menus.
//
// Each window stores its registered menu definition (up to 256 bytes) inside
// its own 16 KiB REU slot at offset +$2400 (zero per-window resident .bss).
// Only the currently active window's menu is cached in `guiActiveMenuBuf[256]`.
//
// Packed menu format in REU / guiSysBatchBuf ($0300):
//   [0]        numMenus (0..4)
//   repeat numMenus:
//     titleLen (1..12), titleBytes[titleLen], numItems (1..8)
//     repeat numItems:
//       itemId (ubyte), labelLen (1..16), labelBytes[labelLen]
//
// Menu 0 is always the built-in System Menu ("W") at the far left of Row 0.

const val GUI_MENU_MAX_BYTES: uword = 256
const val GUI_MENU_REU_OFFSET: uword = 0x2400
const val GUI_MENU_NONE: ubyte = 0xff
const val GUI_MENU_MAX_TITLES: ubyte = 5  // 1 system menu + up to 4 app menus
const val GUI_MENU_MAX_ITEMS: ubyte = 8

// Built-in System Menu ("W") definition:
//   id 1: "About"
//   id 3: "Task Info" (opens the server-owned task/memory popup)
//   id 4: "Launcher" (opens the server-owned demo launcher window)
//   id 2: "Close Win"
private const val SYS_MENU_TITLE: ubyte[1] = [0x57] // "W"
private const val SYS_ITEM0: ubyte[5] = [0x41, 0x62, 0x6f, 0x75, 0x74] // "About"
private const val SYS_ITEM_TASKS: ubyte[9] = [0x54, 0x61, 0x73, 0x6b, 0x20, 0x49, 0x6e, 0x66, 0x6f] // "Task Info"
private const val SYS_ITEM_LAUNCHER: ubyte[8] = [0x4c, 0x61, 0x75, 0x6e, 0x63, 0x68, 0x65, 0x72] // "Launcher"
private const val SYS_ITEM1: ubyte[9] = [0x43, 0x6c, 0x6f, 0x73, 0x65, 0x20, 0x57, 0x69, 0x6e] // "Close Win"

@section(".bss") internal var guiWinMenuLen: uword[12]
@section(".bss") internal var guiActiveMenuBuf: ubyte[256]
@section(".bss") internal var guiActiveMenuLen: uword = 0

// Parsed top-bar hit-test layout for up to 5 menus (0 = System, 1..4 = app).
@section(".bss") internal var guiMenuCount: ubyte = 0
@section(".bss") internal var guiMenuStartX: uword[5]
@section(".bss") internal var guiMenuEndX: uword[5]
@section(".bss") internal var guiMenuDataOff: ubyte[5] // offset into guiActiveMenuBuf (for idx >= 1)

// Open dropdown overlay state (snapped to 8x8 cells on rows 1..dropHRows).
@section(".bss") var guiOpenMenuIdx: ubyte = 0
@section(".bss") var guiDropCol: ubyte = 0
@section(".bss") var guiDropWCols: ubyte = 0
@section(".bss") var guiDropHRows: ubyte = 0
@section(".bss") var guiDropHover: ubyte = 0
@section(".bss") internal var guiDropItemCount: ubyte = 0
@section(".bss") internal var guiDropItemIds: ubyte[8]
@section(".bss") internal var guiDropItemOffs: ubyte[8]
@section(".bss") internal var guiDropItemLens: ubyte[8]

// Last selected system menu item (0 if none; read or handled by desktop kernel).
@section(".bss") var guiLastSysMenuAction: ubyte = 0

fun guiMenuInit() {
    var i: ubyte = 0
    while (i < GUI_MAX_WINDOWS) {
        guiWinMenuLen[i] = 0
        i++
    }
    guiActiveMenuLen = 0
    guiOpenMenuIdx = GUI_MENU_NONE
    guiDropCol = 0
    guiDropWCols = 0
    guiDropHRows = 0
    guiDropHover = GUI_MENU_NONE
    guiDropItemCount = 0
    guiLastSysMenuAction = 0
    guiMenuRebuildBarLayout()
}

// Store a packed menu definition from [bufAddr][0..len-1] into window [wid]'s
// REU slot (+$2400). If [wid] is currently active, refreshes the menu bar.
noinline fun guiMenuSetForWindow(wid: ubyte, bufAddr: uword, len: uword): bool {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return false
    if (len > GUI_MENU_MAX_BYTES) return false
    val bank: ubyte = guiWinReuBank(wid)
    val reuOff: uword = guiWinReuBase(wid) + GUI_MENU_REU_OFFSET
    if (len > 0) {
        swapOut(bufAddr, udword(bank.toUword(), reuOff), len)
    }
    guiWinMenuLen[wid] = len
    if (wid == guiActiveWin) {
        guiMenuLoadForActive()
    }
    return true
}

// Fetch the currently active window's menu definition from REU and rebuild row 0 layout.
noinline fun guiMenuLoadForActive() {
    guiMenuCloseDropdown()
    guiActiveMenuLen = 0
    val wid: ubyte = guiActiveWin
    if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid]) {
        val len: uword = guiWinMenuLen[wid]
        if (len > 0 && len <= GUI_MENU_MAX_BYTES) {
            val bank: ubyte = guiWinReuBank(wid)
            val reuOff: uword = guiWinReuBase(wid) + GUI_MENU_REU_OFFSET
            swapIn(addrOf(guiActiveMenuBuf), udword(bank.toUword(), reuOff), len)
            guiActiveMenuLen = len
        }
    }
    guiMenuRebuildBarLayout()
    guiMarkDirtyRect(0, 0, GUI_COLS, 1)
}

// Parse guiActiveMenuBuf to compute pixel X ranges on row 0 for each menu title.
noinline fun guiMenuRebuildBarLayout() {
    // Menu 0: built-in System Menu ("W") at x = 2..15.
    guiMenuStartX[0] = 2
    guiMenuEndX[0] = 16
    guiMenuDataOff[0] = 0
    guiMenuCount = 1

    if (guiActiveMenuLen == 0) return
    val total: ubyte = guiActiveMenuBuf[0]
    var pos: uword = 1
    var curX: uword = 20
    var m: ubyte = 0
    while (m < total && guiMenuCount < GUI_MENU_MAX_TITLES && pos < guiActiveMenuLen) {
        val slot: ubyte = guiMenuCount
        guiMenuDataOff[slot] = pos.toUbyte()
        val tlen: ubyte = guiActiveMenuBuf[pos.toUbyte()]
        pos++
        if (pos + tlen.toUword() >= guiActiveMenuLen) break
        var w: uword = 0
        var k: ubyte = 0
        while (k < tlen) {
            w = w + guiCharAdvance(guiActiveMenuBuf[(pos + k.toUword()).toUbyte()], FontStyle.NORMAL).toUword()
            k++
        }
        guiMenuStartX[slot] = curX
        guiMenuEndX[slot] = curX + w + 6
        curX = guiMenuEndX[slot] + 4
        pos = pos + tlen.toUword()
        // Skip over item records to find the next menu title.
        val nItems: ubyte = guiActiveMenuBuf[pos.toUbyte()]
        pos++
        var it: ubyte = 0
        while (it < nItems && pos + 2 <= guiActiveMenuLen) {
            pos++ // itemId
            val ilen: ubyte = guiActiveMenuBuf[pos.toUbyte()]
            pos = pos + 1 + ilen.toUword()
            it++
        }
        guiMenuCount++
        m++
    }
}

// True if 8x8 cell ([col], [row]) falls inside the currently open dropdown overlay.
fun guiDropdownContainsCell(col: ubyte, row: ubyte): bool {
    if (guiOpenMenuIdx == GUI_MENU_NONE) return false
    return row >= 1 && row < (1 + guiDropHRows) &&
        col >= guiDropCol && col < (guiDropCol + guiDropWCols)
}

// Close any open dropdown and mark its covered area + menu bar dirty.
noinline fun guiMenuCloseDropdown() {
    if (guiOpenMenuIdx == GUI_MENU_NONE) return
    val oldCol: ubyte = guiDropCol
    val oldW: ubyte = guiDropWCols
    val oldH: ubyte = guiDropHRows
    guiOpenMenuIdx = GUI_MENU_NONE
    guiDropHover = GUI_MENU_NONE
    guiDropItemCount = 0
    guiMarkDirtyRect(0, 0, GUI_COLS, 1)
    guiMarkDirtyRect(oldCol, 1, oldW, oldH)
}

// Open dropdown for top-bar menu [menuIdx] (0 = System, 1..4 = active app).
noinline fun guiMenuOpen(menuIdx: ubyte) {
    if (menuIdx >= guiMenuCount) return
    if (guiOpenMenuIdx == menuIdx) {
        guiMenuCloseDropdown()
        return
    }
    guiMenuCloseDropdown()

    var maxW: uword = 32
    guiDropItemCount = 0

    if (menuIdx == 0) {
        guiDropItemCount = 4
        guiDropItemIds[0] = 1
        guiDropItemIds[1] = 3
        guiDropItemIds[2] = 4
        guiDropItemIds[3] = 2
        maxW = 64
    } else {
        var pos: uword = guiMenuDataOff[menuIdx].toUword()
        if (pos >= guiActiveMenuLen) return
        val tlen: ubyte = guiActiveMenuBuf[pos.toUbyte()]
        pos = pos + 1 + tlen.toUword()
        if (pos >= guiActiveMenuLen) return
        val nItems: ubyte = guiActiveMenuBuf[pos.toUbyte()]
        pos++
        var it: ubyte = 0
        while (it < nItems && guiDropItemCount < GUI_MENU_MAX_ITEMS && pos + 2 <= guiActiveMenuLen) {
            val id: ubyte = guiActiveMenuBuf[pos.toUbyte()]
            pos++
            val ilen: ubyte = guiActiveMenuBuf[pos.toUbyte()]
            pos++
            if (pos + ilen.toUword() > guiActiveMenuLen) break
            guiDropItemIds[guiDropItemCount] = id
            guiDropItemOffs[guiDropItemCount] = pos.toUbyte()
            guiDropItemLens[guiDropItemCount] = ilen
            var lw: uword = 0
            var k: ubyte = 0
            while (k < ilen) {
                lw = lw + guiCharAdvance(guiActiveMenuBuf[(pos + k.toUword()).toUbyte()], FontStyle.NORMAL).toUword()
                k++
            }
            if (lw + 8 > maxW) maxW = lw + 8
            pos = pos + ilen.toUword()
            guiDropItemCount++
            it++
        }
    }
    if (guiDropItemCount == 0) return

    var wCols: ubyte = ((maxW + 7) ushr 3).toUbyte()
    if (wCols < 6) wCols = 6
    if (wCols > 20) wCols = 20
    var col: ubyte = (guiMenuStartX[menuIdx] ushr 3).toUbyte()
    if (col + wCols > GUI_COLS) col = GUI_COLS - wCols

    guiOpenMenuIdx = menuIdx
    guiDropCol = col
    guiDropWCols = wCols
    guiDropHRows = guiDropItemCount
    guiDropHover = GUI_MENU_NONE

    guiMarkDirtyRect(0, 0, GUI_COLS, 1)
    guiMarkDirtyRect(col, 1, wCols, guiDropHRows)
}

// Handle a click on Row 0 (Top Menu Bar) at pixel X.
noinline fun guiMenuHandleBarClick(x: uword) {
    var i: ubyte = 0
    while (i < guiMenuCount) {
        if (x >= guiMenuStartX[i] && x < guiMenuEndX[i]) {
            guiMenuOpen(i)
            return
        }
        i++
    }
    guiMenuCloseDropdown()
}

// Update dropdown hover highlight during MOUSE_MOVE.
noinline fun guiMenuHandleHover(x: uword, y: ubyte) {
    if (guiOpenMenuIdx == GUI_MENU_NONE) return
    val col: ubyte = (x ushr 3).toUbyte()
    val row: ubyte = y ushr 3
    var newHover: ubyte = GUI_MENU_NONE
    if (guiDropdownContainsCell(col, row)) {
        val idx: ubyte = row - 1
        if (idx < guiDropItemCount) newHover = idx
    }
    if (newHover != guiDropHover) {
        val oldHover: ubyte = guiDropHover
        guiDropHover = newHover
        if (oldHover != GUI_MENU_NONE) {
            guiMarkDirtyRect(guiDropCol, 1 + oldHover, guiDropWCols, 1)
        }
        if (newHover != GUI_MENU_NONE) {
            guiMarkDirtyRect(guiDropCol, 1 + newHover, guiDropWCols, 1)
        }
    }
}

// Handle a click while a dropdown is open. Selects an item (posting MENU_ACTION)
// or dismisses the dropdown.
noinline fun guiMenuHandleDropClick(x: uword, y: ubyte) {
    if (y < 8) {
        guiMenuHandleBarClick(x)
        return
    }
    val col: ubyte = (x ushr 3).toUbyte()
    val row: ubyte = y ushr 3
    if (guiDropdownContainsCell(col, row)) {
        val idx: ubyte = row - 1
        if (idx < guiDropItemCount) {
            val menuIdx: ubyte = guiOpenMenuIdx
            val itemId: ubyte = guiDropItemIds[idx]
            guiMenuCloseDropdown()
            if (menuIdx == 0) {
                guiLastSysMenuAction = itemId
                if (itemId == 3) {
                    guiTaskManagerOpen()
                } else if (itemId == 4) {
                    guiLauncherOpen()
                } else if (itemId == 2 && guiActiveWin != GUI_WIN_NONE) {
                    if (guiWinOwner[guiActiveWin] == GUI_OWNER_SYSTEM) {
                        guiCloseSystemWindow(guiActiveWin)
                    } else {
                        // Built-in "Close Win": send CLOSE event to active window owner.
                        var ev: GuiEvent
                        ev.type = GuiEventType.CLOSE
                        ev.winId = guiActiveWin
                        ev.x = 0
                        ev.y = 0
                        ev.mods = 0
                        ev.param = 0
                        guiServerSendToTask(guiWinOwner[guiActiveWin], ev)
                    }
                }
            } else if (guiActiveWin < GUI_MAX_WINDOWS && guiWinUsed[guiActiveWin]) {
                var ev: GuiEvent
                ev.type = GuiEventType.MENU_ACTION
                ev.winId = guiActiveWin
                ev.x = menuIdx.toUword()
                ev.y = itemId
                ev.mods = 0
                ev.param = uword(menuIdx, itemId)
                guiServerSendToTask(guiWinOwner[guiActiveWin], ev)
            }
            return
        }
    }
    guiMenuCloseDropdown()
}

// Render Row 0 (Top Menu Bar) into guiRowBuf and copy the visible dirty span
// [cStart..cStart+count-1] to live VIC Bank 3.
noinline fun guiCompositeMenuBarSpan(cStart: ubyte, count: ubyte) {
    guiRowInvalidate()
    // Clear 320-byte row with 1px bottom divider on scanline 7.
    var c: ubyte = 0
    while (c < GUI_COLS) {
        val off: uword = c.toUword() shl 3
        var y: ubyte = 0
        while (y < 7) {
            guiRowBuf[off + y.toUword()] = 0x00
            y++
        }
        guiRowBuf[off + 7] = 0xff
        c++
    }

    // Helper: highlight open menu title background on scanlines 0..6.
    if (guiOpenMenuIdx < guiMenuCount) {
        var hx: uword = guiMenuStartX[guiOpenMenuIdx]
        val hxEnd: uword = guiMenuEndX[guiOpenMenuIdx]
        while (hx < hxEnd && hx < GUI_WIDTH) {
            val bit: ubyte = 0x80 ushr (hx & 7).toUbyte()
            val cellOff: uword = hx & 0x1f8
            var y: ubyte = 0
            while (y < 7) {
                guiRowBuf[cellOff + y.toUword()] = guiRowBuf[cellOff + y.toUword()] | bit
                y++
            }
            hx++
        }
    }

    // Draw menu 0 ("W" bold).
    val sysStyle: ubyte = if (guiOpenMenuIdx == 0) (FontStyle.BOLD | FontStyle.INVERT) else FontStyle.BOLD
    guiDrawGlyphSliceToRow(GUI_ROW_BUF_ADDR, GUI_WIDTH, guiMenuStartX[0] + 3, 0, 0x57, sysStyle, 0, 6)

    // Draw active app's menu titles (1..guiMenuCount-1).
    var m: ubyte = 1
    while (m < guiMenuCount) {
        val pos: ubyte = guiMenuDataOff[m]
        val tlen: ubyte = guiActiveMenuBuf[pos]
        val st: ubyte = if (guiOpenMenuIdx == m) FontStyle.INVERT else FontStyle.NORMAL
        var cx: uword = guiMenuStartX[m] + 3
        var k: ubyte = 0
        while (k < tlen && cx < GUI_WIDTH) {
            val adv: ubyte = guiDrawGlyphSliceToRow(
                GUI_ROW_BUF_ADDR, GUI_WIDTH, cx, 0,
                guiActiveMenuBuf[pos + 1 + k], st, 0, 6
            )
            cx = cx + adv.toUword()
            k++
        }
        m++
    }

    // Copy only [cStart..cStart+count-1] to live VIC Bank 3.
    val barColor: ubyte = guiColorByte(Color.BLACK, Color.WHITE)
    val srcOff: uword = cStart.toUword() shl 3
    val copyBytes: uword = count.toUword() shl 3
    var p: uword = 0
    while (p < copyBytes) {
        guiBitmap[srcOff + p] = guiRowBuf[srcOff + p]
        p++
    }
    var i: ubyte = 0
    while (i < count) {
        guiScreen[cStart.toUword() + i.toUword()] = barColor
        i++
    }
}

// Render one row of the open dropdown overlay into guiRowBuf and copy the
// visible dirty span [cStart..cStart+count-1] to live VIC Bank 3.
noinline fun guiCompositeDropdownSpan(row: ubyte, cStart: ubyte, count: ubyte) {
    val itemIdx: ubyte = row - 1
    val wCols: ubyte = guiDropWCols
    val rowBytes: uword = wCols.toUword() shl 3
    val hovered: bool = (itemIdx == guiDropHover)
    val isLast: bool = (itemIdx + 1 >= guiDropItemCount)

    guiRowInvalidate()
    val fill: ubyte = if (hovered) 0xff else 0x00
    var b: uword = 0
    while (b < rowBytes) {
        guiRowBuf[b] = fill
        b++
    }
    // 1px left & right borders, plus bottom border on last item row.
    var y: ubyte = 0
    while (y < 8) {
        guiRowBuf[y.toUword()] = guiRowBuf[y.toUword()] | 0x80
        guiRowBuf[rowBytes - 8 + y.toUword()] = guiRowBuf[rowBytes - 8 + y.toUword()] | 0x01
        y++
    }
    if (isLast) {
        var c: ubyte = 0
        while (c < wCols) {
            guiRowBuf[(c.toUword() shl 3) + 7] = 0xff
            c++
        }
    }

    val style: ubyte = if (hovered) FontStyle.INVERT else FontStyle.NORMAL
    var cx: uword = 4
    if (guiOpenMenuIdx == 0) {
        if (itemIdx == 0) {
            guiDrawTextToCellRow(GUI_ROW_BUF_ADDR, rowBytes, cx, SYS_ITEM0, 5, style)
        } else if (itemIdx == 1) {
            guiDrawTextToCellRow(GUI_ROW_BUF_ADDR, rowBytes, cx, SYS_ITEM_TASKS, 9, style)
        } else if (itemIdx == 2) {
            guiDrawTextToCellRow(GUI_ROW_BUF_ADDR, rowBytes, cx, SYS_ITEM_LAUNCHER, 8, style)
        } else if (itemIdx == 3) {
            guiDrawTextToCellRow(GUI_ROW_BUF_ADDR, rowBytes, cx, SYS_ITEM1, 9, style)
        }
    } else if (itemIdx < guiDropItemCount) {
        val off: ubyte = guiDropItemOffs[itemIdx]
        val ilen: ubyte = guiDropItemLens[itemIdx]
        var k: ubyte = 0
        while (k < ilen && cx < rowBytes) {
            val adv: ubyte = guiDrawGlyphSliceToRow(
                GUI_ROW_BUF_ADDR, rowBytes, cx, 0,
                guiActiveMenuBuf[off + k], style, 0, 7
            )
            cx = cx + adv.toUword()
            k++
        }
    }

    val localCol: ubyte = cStart - guiDropCol
    val srcOff: uword = localCol.toUword() shl 3
    val dstBmp: uword = GUI_ROW_BITMAP_OFF[row] + (cStart.toUword() shl 3)
    val copyBytes: uword = count.toUword() shl 3
    var p: uword = 0
    while (p < copyBytes) {
        guiBitmap[dstBmp + p] = guiRowBuf[srcOff + p]
        p++
    }
    val dropColor: ubyte = guiColorByte(Color.BLACK, Color.WHITE)
    val dstSc: uword = GUI_ROW_CELL_OFF[row] + cStart.toUword()
    var i: ubyte = 0
    while (i < count) {
        guiScreen[dstSc + i.toUword()] = dropColor
        i++
    }
}
