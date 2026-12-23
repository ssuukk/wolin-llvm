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
const val GUI_MENU_WIN: ubyte = 0xfe       // right-aligned open-window switcher menu
const val GUI_MENU_MAX_TITLES: ubyte = 5   // 1 system menu + up to 4 app menus
const val GUI_MENU_MAX_ITEMS: ubyte = 12   // fits up to 12 open windows in Win menu
const val GUI_DROP_ITEM_H: ubyte = 12      // 12px pitch per item (2px pad + 8px glyph + 2px pad)

private const val GUI_WIN_MENU_X0: uword = 246
private const val GUI_WIN_MENU_X1: uword = 272
private const val GUI_OVL_MENUBAR: ubyte = 1

// Resident menu-bar titles (used by resident guiCompositeMenuBarSpan).
private const val SYS_MENU_TITLE: ubyte[5] = [0x57, 0x6f, 0x6c, 0x69, 0x6e] // "Wolin"
private const val WIN_MENU_TITLE: ubyte[3] = [0x57, 0x69, 0x6e]             // "Win"

// Built-in System Menu ("Wolin") items (placed in .ovl1 alongside dropdown code):
//   id 1: "About"
//   id 3: "Task Info" (opens the Task Manager app)
//   id 2: "Close Win"
@section(".ovl1")
private const val SYS_ITEMS_TEXT: ubyte[23] = [
    0x41, 0x62, 0x6f, 0x75, 0x74,                         // "About"     (0, 5)
    0x54, 0x61, 0x73, 0x6b, 0x20, 0x49, 0x6e, 0x66, 0x6f, // "Task Info" (5, 9)
    0x43, 0x6c, 0x6f, 0x73, 0x65, 0x20, 0x57, 0x69, 0x6e  // "Close Win" (14, 9)
]
@section(".ovl1")
private const val SYS_ITEM_OFF: ubyte[3] = [0, 5, 14]
@section(".ovl1")
private const val SYS_ITEM_LEN: ubyte[3] = [5, 9, 9]
@section(".ovl1")
private const val WIN_ACT_MARK: ubyte[1] = [0x3e] // '>' active window indicator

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
@section(".bss") internal var guiDropItemIds: ubyte[12]
@section(".bss") internal var guiDropItemOffs: ubyte[12]
@section(".bss") internal var guiDropItemLens: ubyte[12]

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
    guiClockLock = 0
    guiClockValid = 0
    guiClockBuf[0] = 0x30
    guiClockBuf[1] = 0x30
    guiClockBuf[2] = 0x3a
    guiClockBuf[3] = 0x30
    guiClockBuf[4] = 0x30
    guiMenuRebuildBarLayout()
}

// Advance the menu-bar clock once per second (50 ticks): wall time HH:MM when
// synced, otherwise uptime MM:SS. Refresh only the rightmost 6 menu-bar cells
// (cols 34..39, rows 0..1) when the 5-character string actually changes.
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
    var changed: bool = false
    if (guiClockTryLock()) {
        if (guiClockValid != 0) {
            guiClockTickSecond()
            changed = formatClockPair(guiClockHour, guiClockMinute)
        } else {
            changed = formatClockPair(guiClockMins, guiClockSecs)
        }
        guiClockUnlock()
    }
    if (changed) {
        guiMarkDirtyRect(34, 0, 6, GUI_MENUBAR_ROWS)
        guiCompositeDirty()
    }
}

// Store a packed menu definition from [bufAddr][0..len-1] into window [wid]'s
// REU slot (+$2400). If [wid] is currently active, refreshes the menu bar.
@section(".ovl1")
private fun guiMenuSetForWindowOvl(wid: ubyte, bufAddr: uword, len: uword): bool {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return false
    if (len > GUI_MENU_MAX_BYTES) return false
    val bank: ubyte = guiWinReuBank(wid)
    val reuOff: uword = guiWinReuBase(wid) + GUI_MENU_REU_OFFSET
    if (len > 0) {
        guiReuXfer(bufAddr, bank, reuOff, len, ReuCommand.STASH)
    }
    guiWinMenuLen[wid] = len
    if (wid == guiActiveWin) {
        guiMenuLoadForActiveOvl()
    }
    return true
}

noinline fun guiMenuSetForWindow(wid: ubyte, bufAddr: uword, len: uword): bool {
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    return guiMenuSetForWindowOvl(wid, bufAddr, len)
}

// Fetch the currently active window's menu definition from REU and rebuild bar layout.
@section(".ovl1")
private fun guiMenuLoadForActiveOvl() {
    guiMenuCloseDropdownOvl()
    guiActiveMenuLen = 0
    val wid: ubyte = guiActiveWin
    if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid]) {
        val len: uword = guiWinMenuLen[wid]
        if (len > 0 && len <= GUI_MENU_MAX_BYTES) {
            val bank: ubyte = guiWinReuBank(wid)
            val reuOff: uword = guiWinReuBase(wid) + GUI_MENU_REU_OFFSET
            guiReuXfer(addrOf(guiActiveMenuBuf), bank, reuOff, len, ReuCommand.FETCH)
            guiActiveMenuLen = len
        }
    }
    guiMenuRebuildBarLayoutOvl()
    guiMarkDirtyRect(0, 0, GUI_COLS, GUI_MENUBAR_ROWS)
}

noinline fun guiMenuLoadForActive() {
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    guiMenuLoadForActiveOvl()
}

// Parse guiActiveMenuBuf to compute pixel X ranges on the 16px top bar.
@section(".ovl1")
private fun guiMenuRebuildBarLayoutOvl() {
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
        if (curX + w + 10 > GUI_WIN_MENU_X0 - 4) break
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

noinline fun guiMenuRebuildBarLayout() {
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    guiMenuRebuildBarLayoutOvl()
}

// True if 8x8 cell ([col], [row]) falls inside the currently open dropdown overlay.
fun guiDropdownContainsCell(col: ubyte, row: ubyte): bool {
    if (guiOpenMenuIdx == GUI_MENU_NONE) return false
    return row >= GUI_MENUBAR_ROWS && row < (GUI_MENUBAR_ROWS + guiDropHRows) &&
        col >= guiDropCol && col < (guiDropCol + guiDropWCols)
}

// Close any open dropdown and mark its covered area + menu bar dirty.
@section(".ovl1")
private fun guiMenuCloseDropdownOvl() {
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

noinline fun guiMenuCloseDropdown() {
    if (guiOpenMenuIdx == GUI_MENU_NONE) return
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    guiMenuCloseDropdownOvl()
}

// Open dropdown for top-bar menu [menuIdx] (0 = System, 1..4 = active app, GUI_MENU_WIN = Windows).
@section(".ovl1")
private fun guiMenuOpenOvl(menuIdx: ubyte) {
    if (menuIdx != GUI_MENU_WIN && menuIdx >= guiMenuCount) return
    if (guiOpenMenuIdx == menuIdx) {
        guiMenuCloseDropdownOvl()
        return
    }
    guiMenuCloseDropdownOvl()

    var maxW: uword = 40
    guiDropItemCount = 0

    if (menuIdx == 0) {
        guiDropItemCount = 3
        guiDropItemIds[0] = 1
        guiDropItemIds[1] = 3
        guiDropItemIds[2] = 2
        maxW = 68
    } else if (menuIdx == GUI_MENU_WIN) {
        maxW = 64
        var zi: ubyte = guiWinZCount
        while (zi > 0 && guiDropItemCount < GUI_MENU_MAX_ITEMS) {
            zi--
            val wid: ubyte = guiWinZOrder[zi]
            if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid]) {
                guiDropItemIds[guiDropItemCount] = wid
                val tlen: ubyte = guiWinTitleLen[wid]
                if (tlen > 0) {
                    guiReuXfer(GUI_TITLE_TMP_ADDR, guiWinReuBank(wid), guiWinReuBase(wid) + GUI_TITLE_REU_OFFSET, tlen.toUword(), ReuCommand.FETCH)
                    val lw: uword = guiMeasureTextAddr(GUI_TITLE_TMP_ADDR, tlen, FontStyle.BOLD)
                    if (lw + 18 > maxW) maxW = lw + 18
                }
                guiDropItemCount++
            }
        }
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
            if (lw + 14 > maxW) maxW = lw + 14
            pos = pos + ilen.toUword()
            guiDropItemCount++
            it++
        }
    }
    if (guiDropItemCount == 0) return

    var wCols: ubyte = ((maxW + 7) ushr 3).toUbyte()
    if (wCols < 6) wCols = 6
    if (wCols > 20) wCols = 20
    var col: ubyte = if (menuIdx == GUI_MENU_WIN) {
        GUI_COLS - wCols
    } else {
        (guiMenuStartX[menuIdx] ushr 3).toUbyte()
    }
    if (col + wCols > GUI_COLS) col = GUI_COLS - wCols

    // Overall height is rounded up to a multiple of 8px cells (no color clash)
    // with symmetrical 2px (odd count) or 4px (even count) top & bottom padding.
    val contentH: ubyte = (guiDropItemCount shl 3) + (guiDropItemCount shl 2) // count * 12
    var hRows: ubyte = (contentH + 11) ushr 3
    if (hRows > GUI_ROWS - GUI_MENUBAR_ROWS) hRows = GUI_ROWS - GUI_MENUBAR_ROWS

    guiOpenMenuIdx = menuIdx
    guiDropCol = col
    guiDropWCols = wCols
    guiDropHRows = hRows
    guiDropHover = GUI_MENU_NONE

    guiMarkDirtyRect(0, 0, GUI_COLS, GUI_MENUBAR_ROWS)
    guiMarkDirtyRect(col, GUI_MENUBAR_ROWS, wCols, hRows)
}

// Handle a click on the 16px Top Menu Bar at pixel X.
@section(".ovl1")
private fun guiMenuHandleBarClickOvl(x: uword) {
    if (x >= GUI_WIN_MENU_X0 && x < GUI_WIN_MENU_X1) {
        guiMenuOpenOvl(GUI_MENU_WIN)
        return
    }
    var i: ubyte = 0
    while (i < guiMenuCount) {
        if (x >= guiMenuStartX[i] && x < guiMenuEndX[i]) {
            guiMenuOpenOvl(i)
            return
        }
        i++
    }
    guiMenuCloseDropdownOvl()
}

noinline fun guiMenuHandleBarClick(x: uword) {
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    guiMenuHandleBarClickOvl(x)
}

// Vertical top padding inside the open dropdown so items are symmetrically centered
// inside the 8px-cell-rounded box (2px for odd item counts, 4px for even counts).
private inline fun guiDropPadTop(): ubyte {
    return if ((guiDropItemCount & 1) == 0) 4 else 2
}

// Pixel-accurate hit-test returning the dropdown item index at ([x], [y]), or GUI_MENU_NONE.
@section(".ovl1")
private fun guiDropItemAt(x: uword, y: ubyte): ubyte {
    val col: ubyte = (x ushr 3).toUbyte()
    val row: ubyte = y ushr 3
    if (!guiDropdownContainsCell(col, row)) return GUI_MENU_NONE
    val localY: ubyte = y - (GUI_MENUBAR_ROWS shl 3)
    val padTop: ubyte = guiDropPadTop()
    if (localY < padTop) return GUI_MENU_NONE
    var rem: ubyte = localY - padTop
    var idx: ubyte = 0
    while (rem >= GUI_DROP_ITEM_H) {
        rem = rem - GUI_DROP_ITEM_H
        idx++
    }
    return if (idx < guiDropItemCount) idx else GUI_MENU_NONE
}

// Update dropdown hover highlight during MOUSE_MOVE.
@section(".ovl1")
private fun guiMenuHandleHoverOvl(x: uword, y: ubyte) {
    if (guiOpenMenuIdx == GUI_MENU_NONE) return
    val newHover: ubyte = guiDropItemAt(x, y)
    if (newHover != guiDropHover) {
        guiDropHover = newHover
        guiMarkDirtyRect(guiDropCol, GUI_MENUBAR_ROWS, guiDropWCols, guiDropHRows)
    }
}

noinline fun guiMenuHandleHover(x: uword, y: ubyte) {
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    guiMenuHandleHoverOvl(x, y)
}

// Handle a click while a dropdown is open. Selects an item (posting MENU_ACTION)
// or dismisses the dropdown.
@section(".ovl1")
private fun guiMenuHandleDropClickOvl(x: uword, y: ubyte) {
    if (y < (GUI_MENUBAR_ROWS shl 3)) {
        guiMenuHandleBarClickOvl(x)
        return
    }
    val idx: ubyte = guiDropItemAt(x, y)
    if (idx != GUI_MENU_NONE) {
        val menuIdx: ubyte = guiOpenMenuIdx
        val itemId: ubyte = guiDropItemIds[idx]
        guiMenuCloseDropdownOvl()
        if (menuIdx == 0) {
            guiLastSysMenuAction = itemId
            if (itemId == 3) {
                guiTaskManagerOpen()
            } else if (itemId == 2 && guiActiveWin != GUI_WIN_NONE) {
                postSimpleWinEvent(guiActiveWin, GuiEventType.CLOSE)
            }
        } else if (menuIdx == GUI_MENU_WIN) {
            guiFocusWindow(itemId)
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
    guiMenuCloseDropdownOvl()
}

noinline fun guiMenuHandleDropClick(x: uword, y: ubyte) {
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    guiMenuHandleDropClickOvl(x, y)
}

// Format two decimal bytes as "AA:BB" into guiClockBuf; return true if changed.
private fun formatClockPair(a: ubyte, b: ubyte): bool {
    var av: ubyte = a
    var a10: ubyte = 0
    while (av >= 10) {
        av = av - 10
        a10++
    }
    var bv: ubyte = b
    var b10: ubyte = 0
    while (bv >= 10) {
        bv = bv - 10
        b10++
    }
    val d0: ubyte = 0x30 + a10
    val d1: ubyte = 0x30 + av
    val d3: ubyte = 0x30 + b10
    val d4: ubyte = 0x30 + bv
    var changed: bool = false
    if (guiClockBuf[0] != d0) { guiClockBuf[0] = d0; changed = true }
    if (guiClockBuf[1] != d1) { guiClockBuf[1] = d1; changed = true }
    if (guiClockBuf[2] != 0x3a) { guiClockBuf[2] = 0x3a; changed = true }
    if (guiClockBuf[3] != d3) { guiClockBuf[3] = d3; changed = true }
    if (guiClockBuf[4] != d4) { guiClockBuf[4] = d4; changed = true }
    return changed
}

// Render one cell row (row = 0 or 1) of the 16px Top Menu Bar into guiRowBuf
// and copy the visible dirty span [cStart..cStart+count-1] to live VIC Bank 3.
// Kept resident so the 1 Hz uptime clock tick avoids overlay DMAs and `.ovl1`
// has generous room for dropdown menus.
noinline fun guiCompositeMenuBarSpan(row: ubyte, cStart: ubyte, count: ubyte) {
    guiRowZero(320)

    val dstY0: ubyte = if (row == 0) 4 else 0
    val gStart: ubyte = if (row == 0) 0 else 4
    val gEnd: ubyte = if (row == 0) 3 else 7

    // Highlight open menu title pill across y = 2..13 (row0: 2..7, row1: 0..5).
    val yLo: ubyte = if (row == 0) 2 else 0
    val yHi: ubyte = if (row == 0) 8 else 6
    if (guiOpenMenuIdx < guiMenuCount) {
        guiRowFillHoriz(GUI_WIDTH, guiMenuStartX[guiOpenMenuIdx], guiMenuEndX[guiOpenMenuIdx] - 1, yLo, yHi, true)
    } else if (guiOpenMenuIdx == GUI_MENU_WIN) {
        guiRowFillHoriz(GUI_WIDTH, GUI_WIN_MENU_X0, GUI_WIN_MENU_X1 - 1, yLo, yHi, true)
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

    // Right-aligned open-window switcher ("Win") just left of the clock.
    val winStyle: ubyte = if (guiOpenMenuIdx == GUI_MENU_WIN) FontStyle.INVERT else FontStyle.NORMAL
    guiDrawUtf8SliceAddrToRow(
        GUI_ROW_BUF_ADDR, GUI_WIDTH, GUI_WIN_MENU_X0 + 5, dstY0,
        addrOf(WIN_MENU_TITLE), 0, 3, winStyle, gStart, gEnd
    )

    // Right-aligned wall clock "HH:MM" or uptime "MM:SS" at x = 284.
    guiDrawUtf8SliceAddrToRow(
        GUI_ROW_BUF_ADDR, GUI_WIDTH, 284, dstY0,
        addrOf(guiClockBuf), 0, 5, FontStyle.NORMAL, gStart, gEnd
    )

    // Copy only [cStart..cStart+count-1] to live VIC Bank 3.
    guiBlitRowSpanToVic(row, cStart, cStart, count, guiColorByte(Color.BLACK, Color.WHITE))
}

@section(".ovl1")
private fun drawDropdownItemSlice(
    idx: ubyte,
    itemY0: ubyte,
    cellY0: ubyte,
    rowBytes: uword
) {
    val cellY1: ubyte = cellY0 + 7
    val itemY1: ubyte = itemY0 + GUI_DROP_ITEM_H - 1
    val hovered: bool = (idx == guiDropHover)
    if (hovered) {
        val hiLo: ubyte = if (itemY0 > cellY0) itemY0 - cellY0 else 0
        val hiHi: ubyte = (if (itemY1 < cellY1) itemY1 - cellY0 else 7) + 1
        guiRowFillHoriz(rowBytes, 1, rowBytes - 2, hiLo, hiHi, true)
    }
    val textY0: ubyte = itemY0 + 2
    val textY1: ubyte = textY0 + 7
    if (textY1 >= cellY0 && textY0 <= cellY1) {
        val dstY0: ubyte = if (textY0 > cellY0) textY0 - cellY0 else 0
        val gStart: ubyte = if (cellY0 > textY0) cellY0 - textY0 else 0
        val gEnd: ubyte = if (cellY1 < textY1) cellY1 - textY0 else 7
        val style: ubyte = if (hovered) FontStyle.INVERT else FontStyle.NORMAL
        if (guiOpenMenuIdx == 0) {
            guiDrawUtf8SliceAddrToRow(
                GUI_ROW_BUF_ADDR, rowBytes - 2, 7, dstY0,
                addrOf(SYS_ITEMS_TEXT), SYS_ITEM_OFF[idx].toUword(), SYS_ITEM_LEN[idx], style, gStart, gEnd
            )
        } else if (guiOpenMenuIdx == GUI_MENU_WIN) {
            val wid: ubyte = guiDropItemIds[idx]
            if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid]) {
                val isAct: bool = (wid == guiActiveWin)
                if (isAct) {
                    guiDrawUtf8SliceAddrToRow(
                        GUI_ROW_BUF_ADDR, rowBytes - 2, 4, dstY0,
                        addrOf(WIN_ACT_MARK), 0, 1, style, gStart, gEnd
                    )
                }
                val tlen: ubyte = guiWinTitleLen[wid]
                if (tlen > 0) {
                    guiReuXfer(GUI_TITLE_TMP_ADDR, guiWinReuBank(wid), guiWinReuBase(wid) + GUI_TITLE_REU_OFFSET, tlen.toUword(), ReuCommand.FETCH)
                    val wStyle: ubyte = if (isAct) (style | FontStyle.BOLD) else style
                    guiDrawUtf8SliceAddrToRow(
                        GUI_ROW_BUF_ADDR, rowBytes - 2, 11, dstY0,
                        GUI_TITLE_TMP_ADDR, 0, tlen, wStyle, gStart, gEnd
                    )
                }
            }
        } else {
            guiDrawUtf8SliceAddrToRow(
                GUI_ROW_BUF_ADDR, rowBytes - 2, 7, dstY0,
                addrOf(guiActiveMenuBuf), guiDropItemOffs[idx].toUword(), guiDropItemLens[idx], style, gStart, gEnd
            )
        }
    }
}

// Render one 8px cell row of the airy 12px-per-item dropdown overlay into
// guiRowBuf and copy the visible dirty span [cStart..cStart+count-1] to VIC Bank 3.
@section(".ovl1")
private fun guiCompositeDropdownSpanOvl(row: ubyte, cStart: ubyte, count: ubyte) {
    val localRow: ubyte = row - GUI_MENUBAR_ROWS
    val wCols: ubyte = guiDropWCols
    val rowBytes: uword = wCols.toUword() shl 3
    val cellY0: ubyte = localRow shl 3
    val cellY1: ubyte = cellY0 + 7

    guiRowZero(rowBytes)

    // Draw every 12px item band overlapping [cellY0..cellY1] (at most 2 items).
    var itemY0: ubyte = guiDropPadTop()
    var i: ubyte = 0
    while (i < guiDropItemCount) {
        if (itemY0 + GUI_DROP_ITEM_H - 1 >= cellY0 && itemY0 <= cellY1) {
            drawDropdownItemSlice(i, itemY0, cellY0, rowBytes)
        }
        itemY0 = itemY0 + GUI_DROP_ITEM_H
        i++
    }

    guiRowAddFrame(rowBytes, wCols, localRow == 0, localRow + 1 >= guiDropHRows)
    guiBlitRowSpanToVic(row, cStart - guiDropCol, cStart, count, guiColorByte(Color.BLACK, Color.WHITE))
}

noinline fun guiCompositeDropdownSpan(row: ubyte, cStart: ubyte, count: ubyte) {
    val prev: ubyte = procOvlEnter(GUI_OVL_MENUBAR)
    defer { procOvlLeave(prev) }
    guiCompositeDropdownSpanOvl(row, cStart, count)
}
