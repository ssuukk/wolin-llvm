package wolin.gui

import c64.reu.*
import c64.vic.*
import wolin.os.*

// 16px (Rows 0..1, y = 0..15) Top Menu Bar with right-aligned live uptime clock
// and server-driven dropdown menus (starting at Row 2).
//
// Each window stores its registered menu definition (up to 256 bytes) inside
// its own 16 KiB REU slot at offset +$2400 (zero per-window resident .bss).
// Only the currently active window's menu is cached in `guiActiveMenuBuf[256]`.
//
// Menu 0 is always the built-in System Menu ("Wolin") at the far left.

const val GUI_MENU_MAX_BYTES: uword = 256
const val GUI_MENU_REU_OFFSET: uword = 0x2400
const val GUI_MENU_NONE: ubyte = 0xff
const val GUI_MENU_MAX_TITLES: ubyte = 5  // 1 system menu + up to 4 app menus
const val GUI_MENU_MAX_ITEMS: ubyte = 8

// Built-in System Menu ("Wolin") definition:
//   id 1: "About"
//   id 3: "Task Info" (opens the server-owned task/memory popup)
//   id 2: "Close Win"
private const val SYS_MENU_TITLE: ubyte[5] = [0x57, 0x6f, 0x6c, 0x69, 0x6e] // "Wolin"
private const val SYS_ITEMS_TEXT: ubyte[23] = [
    0x41, 0x62, 0x6f, 0x75, 0x74,                         // "About"     (0, 5)
    0x54, 0x61, 0x73, 0x6b, 0x20, 0x49, 0x6e, 0x66, 0x6f, // "Task Info" (5, 9)
    0x43, 0x6c, 0x6f, 0x73, 0x65, 0x20, 0x57, 0x69, 0x6e  // "Close Win" (14, 9)
]
private const val SYS_ITEM_OFF: ubyte[3] = [0, 5, 14]
private const val SYS_ITEM_LEN: ubyte[3] = [5, 9, 9]

@section(".bss") internal var guiWinMenuLen: uword[12]
// Placed in unused VIC Bank 3 sprite RAM ($C580-$C67F, 256 B; cursor only uses $C400-$C57F).
internal var guiActiveMenuBuf: ubyte[256]^0xc580
@section(".bss") internal var guiActiveMenuLen: uword = 0

// Parsed top-bar hit-test layout for up to 5 menus (0 = System, 1..4 = app).
@section(".bss") internal var guiMenuCount: ubyte = 0
@section(".bss") internal var guiMenuStartX: uword[5]
@section(".bss") internal var guiMenuEndX: uword[5]
@section(".bss") internal var guiMenuDataOff: ubyte[5] // offset into guiActiveMenuBuf (for idx >= 1)

// Open dropdown overlay state (snapped to 8x8 cells starting at row GUI_MENUBAR_ROWS).
@section(".bss") var guiOpenMenuIdx: ubyte = 0
@section(".bss") var guiDropCol: ubyte = 0
@section(".bss") var guiDropWCols: ubyte = 0
@section(".bss") var guiDropHRows: ubyte = 0
@section(".bss") var guiDropHover: ubyte = 0
@section(".bss") internal var guiDropItemCount: ubyte = 0
@section(".bss") internal var guiDropItemIds: ubyte[8]
@section(".bss") internal var guiDropItemOffs: ubyte[8]
@section(".bss") internal var guiDropItemLens: ubyte[8]

// Right-aligned live uptime clock state (MM:SS, refreshed once per second).
@section(".bss") internal var guiClockLastTick: uword = 0
@section(".bss") internal var guiClockSecs: ubyte = 0
@section(".bss") internal var guiClockMins: ubyte = 0
@section(".bss") private var guiClockBuf: ubyte[5]

// Last selected system menu item (0 if none).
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
    guiClockLastTick = sysTicks()
    guiClockSecs = 0
    guiClockMins = 0
    guiMenuRebuildBarLayout()
}

// Advance the menu-bar uptime clock once per second (50 ticks) and refresh only
// the rightmost 6 menu-bar cells (cols 34..39, rows 0..1).
noinline fun guiMenuClockTick() {
    if (!guiMenuBarEnabled) return
    val now: uword = sysTicks()
    if (now - guiClockLastTick < 50) return
    guiClockLastTick = now
    guiClockSecs++
    if (guiClockSecs >= 60) {
        guiClockSecs = 0
        guiClockMins++
        if (guiClockMins >= 100) guiClockMins = 0
    }
    guiMarkDirtyRect(34, 0, 6, GUI_MENUBAR_ROWS)
    guiCompositeDirty()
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

// Fetch the currently active window's menu definition from REU and rebuild bar layout.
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
    guiMarkDirtyRect(0, 0, GUI_COLS, GUI_MENUBAR_ROWS)
}

// Parse guiActiveMenuBuf to compute pixel X ranges on the 16px top bar.
noinline fun guiMenuRebuildBarLayout() {
    // Menu 0: built-in System Menu ("Wolin" bold) at x = 6..44.
    guiMenuStartX[0] = 6
    guiMenuEndX[0] = 44
    guiMenuDataOff[0] = 0
    guiMenuCount = 1

    if (guiActiveMenuLen == 0) return
    val total: ubyte = guiActiveMenuBuf[0]
    var pos: uword = 1
    var curX: uword = 50
    var m: ubyte = 0
    while (m < total && guiMenuCount < GUI_MENU_MAX_TITLES && pos < guiActiveMenuLen) {
        val slot: ubyte = guiMenuCount
        guiMenuDataOff[slot] = pos.toUbyte()
        val tlen: ubyte = guiActiveMenuBuf[pos.toUbyte()]
        pos++
        if (pos + tlen.toUword() >= guiActiveMenuLen) break
        val w: uword = guiMeasureTextAddr(addrOf(guiActiveMenuBuf) + pos, tlen, FontStyle.NORMAL)
        guiMenuStartX[slot] = curX
        guiMenuEndX[slot] = curX + w + 10
        curX = guiMenuEndX[slot] + 4
        pos = pos + tlen.toUword()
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
    return row >= GUI_MENUBAR_ROWS && row < (GUI_MENUBAR_ROWS + guiDropHRows) &&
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
    guiMarkDirtyRect(0, 0, GUI_COLS, GUI_MENUBAR_ROWS)
    guiMarkDirtyRect(oldCol, GUI_MENUBAR_ROWS, oldW, oldH)
}

// Open dropdown for top-bar menu [menuIdx] (0 = System, 1..4 = active app).
noinline fun guiMenuOpen(menuIdx: ubyte) {
    if (menuIdx >= guiMenuCount) return
    if (guiOpenMenuIdx == menuIdx) {
        guiMenuCloseDropdown()
        return
    }
    guiMenuCloseDropdown()

    var maxW: uword = 40
    guiDropItemCount = 0

    if (menuIdx == 0) {
        guiDropItemCount = 3
        guiDropItemIds[0] = 1
        guiDropItemIds[1] = 3
        guiDropItemIds[2] = 2
        maxW = 68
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
            val lw: uword = guiMeasureTextAddr(addrOf(guiActiveMenuBuf) + pos, ilen, FontStyle.NORMAL)
            if (lw + 10 > maxW) maxW = lw + 10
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

    guiMarkDirtyRect(0, 0, GUI_COLS, GUI_MENUBAR_ROWS)
    guiMarkDirtyRect(col, GUI_MENUBAR_ROWS, wCols, guiDropHRows)
}

// Handle a click on the 16px Top Menu Bar at pixel X.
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
        val idx: ubyte = row - GUI_MENUBAR_ROWS
        if (idx < guiDropItemCount) newHover = idx
    }
    if (newHover != guiDropHover) {
        val oldHover: ubyte = guiDropHover
        guiDropHover = newHover
        if (oldHover != GUI_MENU_NONE) {
            guiMarkDirtyRect(guiDropCol, GUI_MENUBAR_ROWS + oldHover, guiDropWCols, 1)
        }
        if (newHover != GUI_MENU_NONE) {
            guiMarkDirtyRect(guiDropCol, GUI_MENUBAR_ROWS + newHover, guiDropWCols, 1)
        }
    }
}

// Handle a click while a dropdown is open. Selects an item (posting MENU_ACTION)
// or dismisses the dropdown.
noinline fun guiMenuHandleDropClick(x: uword, y: ubyte) {
    if (y < (GUI_MENUBAR_ROWS shl 3)) {
        guiMenuHandleBarClick(x)
        return
    }
    val col: ubyte = (x ushr 3).toUbyte()
    val row: ubyte = y ushr 3
    if (guiDropdownContainsCell(col, row)) {
        val idx: ubyte = row - GUI_MENUBAR_ROWS
        if (idx < guiDropItemCount) {
            val menuIdx: ubyte = guiOpenMenuIdx
            val itemId: ubyte = guiDropItemIds[idx]
            guiMenuCloseDropdown()
            if (menuIdx == 0) {
                guiLastSysMenuAction = itemId
                if (itemId == 3) {
                    guiTaskManagerOpen()
                } else if (itemId == 2 && guiActiveWin != GUI_WIN_NONE) {
                    if (guiWinOwner[guiActiveWin] == GUI_OWNER_SYSTEM) {
                        guiCloseSystemWindow(guiActiveWin)
                    } else {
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

private noinline fun formatClockDigits() {
    var m: ubyte = guiClockMins
    var m10: ubyte = 0
    while (m >= 10) {
        m = m - 10
        m10++
    }
    var s: ubyte = guiClockSecs
    var s10: ubyte = 0
    while (s >= 10) {
        s = s - 10
        s10++
    }
    guiClockBuf[0] = 0x30 + m10
    guiClockBuf[1] = 0x30 + m
    guiClockBuf[2] = 0x3a // ':'
    guiClockBuf[3] = 0x30 + s10
    guiClockBuf[4] = 0x30 + s
}

// Render one cell row (row = 0 or 1) of the 16px Top Menu Bar into guiRowBuf
// and copy the visible dirty span [cStart..cStart+count-1] to live VIC Bank 3.
noinline fun guiCompositeMenuBarSpan(row: ubyte, cStart: ubyte, count: ubyte) {
    guiRowInvalidate()
    // Pure white bar (zero bitmap bits, no bottom black rule so white meets cyan cleanly).
    var p0: uword = 0
    while (p0 < 320) {
        guiRowBuf[p0] = 0x00
        p0++
    }

    val dstY0: ubyte = if (row == 0) 4 else 0
    val gStart: ubyte = if (row == 0) 0 else 4
    val gEnd: ubyte = if (row == 0) 3 else 7

    // Highlight open menu title pill across y = 2..13 (row0: 2..7, row1: 0..5).
    if (guiOpenMenuIdx < guiMenuCount) {
        val yLo: ubyte = if (row == 0) 2 else 0
        val yHi: ubyte = if (row == 0) 8 else 6
        guiRowFillHoriz(GUI_WIDTH, guiMenuStartX[guiOpenMenuIdx], guiMenuEndX[guiOpenMenuIdx] - 1, yLo, yHi, true)
    }

    // Draw menu 0 ("Wolin" bold).
    val sysStyle: ubyte = if (guiOpenMenuIdx == 0) (FontStyle.BOLD | FontStyle.INVERT) else FontStyle.BOLD
    guiDrawUtf8SliceAddrToRow(
        GUI_ROW_BUF_ADDR, GUI_WIDTH, guiMenuStartX[0] + 4, dstY0,
        addrOf(SYS_MENU_TITLE), 0, 5, sysStyle, gStart, gEnd
    )

    // Draw active app's menu titles (1..guiMenuCount-1).
    var m: ubyte = 1
    while (m < guiMenuCount) {
        val pos: ubyte = guiMenuDataOff[m]
        val tlen: ubyte = guiActiveMenuBuf[pos]
        val st: ubyte = if (guiOpenMenuIdx == m) FontStyle.INVERT else FontStyle.NORMAL
        guiDrawUtf8SliceAddrToRow(
            GUI_ROW_BUF_ADDR, GUI_WIDTH, guiMenuStartX[m] + 5, dstY0,
            addrOf(guiActiveMenuBuf), (pos + 1).toUword(), tlen, st, gStart, gEnd
        )
        m++
    }

    // Right-aligned live uptime clock "MM:SS" at x = 284.
    formatClockDigits()
    guiDrawUtf8SliceAddrToRow(
        GUI_ROW_BUF_ADDR, GUI_WIDTH, 284, dstY0,
        addrOf(guiClockBuf), 0, 5, FontStyle.NORMAL, gStart, gEnd
    )

    // Copy only [cStart..cStart+count-1] to live VIC Bank 3.
    guiBlitRowSpanToVic(row, cStart, cStart, count, guiColorByte(Color.BLACK, Color.WHITE))
}

// Render one row of the open dropdown overlay into guiRowBuf and copy the
// visible dirty span [cStart..cStart+count-1] to live VIC Bank 3.
noinline fun guiCompositeDropdownSpan(row: ubyte, cStart: ubyte, count: ubyte) {
    val itemIdx: ubyte = row - GUI_MENUBAR_ROWS
    val wCols: ubyte = guiDropWCols
    val rowBytes: uword = wCols.toUword() shl 3
    val hovered: bool = (itemIdx == guiDropHover)
    val isFirst: bool = (itemIdx == 0)
    val isLast: bool = (itemIdx + 1 >= guiDropItemCount)

    guiRowInvalidate()
    val fill: ubyte = if (hovered) 0xff else 0x00
    var b: uword = 0
    while (b < rowBytes) {
        guiRowBuf[b] = fill
        b++
    }
    // 1px left & right borders, top border on row 0, bottom border on last item row.
    var y: ubyte = 0
    while (y < 8) {
        guiRowBuf[y.toUword()] = guiRowBuf[y.toUword()] | 0x80
        guiRowBuf[rowBytes - 8 + y.toUword()] = guiRowBuf[rowBytes - 8 + y.toUword()] | 0x01
        y++
    }
    if (isFirst) {
        var c: ubyte = 0
        while (c < wCols) {
            guiRowBuf[c.toUword() shl 3] = 0xff
            c++
        }
    }
    if (isLast) {
        var c: ubyte = 0
        while (c < wCols) {
            guiRowBuf[(c.toUword() shl 3) + 7] = 0xff
            c++
        }
    }

    val style: ubyte = if (hovered) FontStyle.INVERT else FontStyle.NORMAL
    if (guiOpenMenuIdx == 0 && itemIdx < 3) {
        guiDrawUtf8SliceAddrToRow(
            GUI_ROW_BUF_ADDR, rowBytes, 5, 0,
            addrOf(SYS_ITEMS_TEXT), SYS_ITEM_OFF[itemIdx].toUword(), SYS_ITEM_LEN[itemIdx], style, 0, 7
        )
    } else if (itemIdx < guiDropItemCount) {
        val off: ubyte = guiDropItemOffs[itemIdx]
        val ilen: ubyte = guiDropItemLens[itemIdx]
        guiDrawUtf8SliceAddrToRow(
            GUI_ROW_BUF_ADDR, rowBytes, 5, 0,
            addrOf(guiActiveMenuBuf), off.toUword(), ilen, style, 0, 7
        )
    }

    guiBlitRowSpanToVic(row, cStart - guiDropCol, cStart, count, guiColorByte(Color.BLACK, Color.WHITE))
}
