// examples/gui_os/app_files.kt - "Volumes" IEC / Meatloaf File & App Browser (.wproc, REU Bank 10)
//
// Primary showcase window on boot: airy Classic Mac / Cult64 browser layout with:
//   - Interactive Path / URL bar (`[<]` parent button + click-to-edit / F1 manual
//     Meatloaf URL & path entry up to 63 chars with horizontal cursor scrolling)
//   - Real no-KERNAL IEC / Meatloaf directory browser (`$`, `CD:<path>`, `CD←`,
//     long quote-delimited filenames > 16 chars, `NFO` header skipping, block sizes)
//   - Dynamic `.wproc` launching straight off IEC/Meatloaf (`sysGuiIec` EXEC)
//     plus instant REU bank launching for built-in `/Apps` and `Tasks`
//   - Full 240-entry scrollable list (REU-backed via `ReuSlotTable`) wired to
//     `ScrollBar` (with arrow + track page scrolling) and bottom `StatusBar`

package demo.app_files

import wolin.gui.*
import wolin.os.*

private const val PAL_WHITE: ubyte = 0x01 // BLACK on WHITE
private const val VIEW_ROOT: ubyte = 0
private const val VIEW_APPS: ubyte = 1
private const val VIEW_REU: ubyte = 2
private const val VIEW_IEC: ubyte = 3

private const val WIN_W_PX: uword = 232
private const val VISIBLE_ROWS: ubyte = 7
private const val ROW_H: ubyte = 12
private const val LIST_X: uword = 1
private const val LIST_Y: ubyte = 18
private const val LIST_W: uword = 219
private const val SUB_COL_X: uword = 158
private const val PATH_MAX: ubyte = 63
private const val PATH_VIS_CHARS: ubyte = 31
private const val NAME_VIS_CHARS: ubyte = 22

private const val ICON_FILE: ubyte = 4

// --- App state ---

var win = GuiWindow()
var scrollBar = ScrollBar(x = 221, y = 15, h = 98, total = 4, visible = VISIBLE_ROWS, scrollPos = 0)

@section(".bss") var currentView: ubyte = 0
@section(".bss") var bootDevice: ubyte = 0
@section(".bss") var iecDevice: ubyte = 0
@section(".bss") var iecDepth: ubyte = 0
@section(".bss") var totalRows: ubyte = 0
@section(".bss") var selected: ubyte = 0

// Displayed current path (ASCII, NUL-terminated)
@section(".bss") var pathBuf: ubyte[64]
@section(".bss") var pathLen: ubyte = 0

// Inline manual Path / URL editor state
@section(".bss") var editingPath: bool = false
@section(".bss") var editBuf: ubyte[64]
@section(".bss") var editLen: ubyte = 0
@section(".bss") var editPos: ubyte = 0

// Dynamic status line (ASCII) & temporary row render buffers
@section(".bss") var statusBuf: ubyte[64]
@section(".bss") var statusLen: ubyte = 0
@section(".bss") var customStatus: bool = false
@section(".bss") var rowDispBuf: ubyte[56]
@section(".bss") var rowSubBuf: ubyte[16]

// --- Small ASCII buffer helpers ---

private noinline fun setBufStr(var dst: ubyte[], s: string, maxLen: ubyte): ubyte {
    var i: ubyte = 0
    while (i < maxLen && s[i] != 0) {
        dst[i] = s[i]
        i++
    }
    dst[i] = 0
    return i
}

private noinline fun appendBufStr(var dst: ubyte[], start: ubyte, s: string, maxLen: ubyte): ubyte {
    var p: ubyte = start
    var i: ubyte = 0
    while (p < maxLen && s[i] != 0) {
        dst[p] = s[i]
        p++
        i++
    }
    dst[p] = 0
    return p
}

private noinline fun appendBufDec(var dst: ubyte[], start: ubyte, value: uword, maxLen: ubyte): ubyte {
    var tmp: ubyte[6]
    var n: ubyte = 0
    var v: uword = value
    if (v == 0) {
        tmp[0] = a'0'
        n = 1
    } else {
        while (v > 0 && n < 5) {
            tmp[n] = a'0' + (v % 10).toUbyte()
            v = v / 10
            n++
        }
    }
    var p: ubyte = start
    while (n > 0 && p < maxLen) {
        n--
        dst[p] = tmp[n]
        p++
    }
    dst[p] = 0
    return p
}

private noinline fun setStatusStr(s: string) {
    statusLen = setBufStr(statusBuf, s, 60)
    customStatus = true
}

private noinline fun setPathStr(s: string) {
    pathLen = setBufStr(pathBuf, s, PATH_MAX)
}

private noinline fun setIecRootPath() {
    var p: ubyte = appendBufDec(pathBuf, 0, iecDevice.toUword(), PATH_MAX)
    p = appendBufStr(pathBuf, p, a":/", PATH_MAX)
    pathLen = p
}

private noinline fun refreshDefaultStatus() {
    customStatus = false
    if (currentView == VIEW_IEC) {
        // If a long filename is selected, show its full name in the status bar.
        if (selected > 0) {
            val idx: ubyte = selected - 1
            if (idx < iecDirCount && iecEntryNameLen(idx) > NAME_VIS_CHARS) {
                statusLen = iecEntryNameToAscii(idx, statusBuf, 44)
                return
            }
        }
        var p: ubyte = appendBufDec(statusBuf, 0, iecDirTotalSeen, 60)
        p = appendBufStr(statusBuf, p, a" files", 60)
        if (iecDirHasFreeBlocks) {
            p = appendBufStr(statusBuf, p, a"  ", 60)
            p = appendBufDec(statusBuf, p, iecDirFreeBlocks, 60)
            p = appendBufStr(statusBuf, p, a" free", 60)
        }
        statusLen = p
    } else {
        var p: ubyte = appendBufDec(statusBuf, 0, totalRows.toUword(), 60)
        p = appendBufStr(statusBuf, p, a" items", 60)
        statusLen = p
    }
}

private noinline fun syncSelectionAndScroll() {
    if (totalRows == 0) {
        selected = 0
        scrollBar.total = 0
        scrollBar.scrollPos = 0
        return
    }
    if (selected >= totalRows) selected = totalRows - 1
    scrollBar.total = totalRows
    if (totalRows <= VISIBLE_ROWS) {
        scrollBar.scrollPos = 0
    } else {
        val maxScroll: ubyte = totalRows - VISIBLE_ROWS
        if (scrollBar.scrollPos > maxScroll) scrollBar.scrollPos = maxScroll
        if (selected < scrollBar.scrollPos) {
            scrollBar.scrollPos = selected
        } else if (selected >= scrollBar.scrollPos + VISIBLE_ROWS) {
            scrollBar.scrollPos = selected - VISIBLE_ROWS + 1
        }
    }
}

// --- View loaders ---

private noinline fun loadVirtualView(view: ubyte) {
    editingPath = false
    currentView = view
    selected = 0
    scrollBar.scrollPos = 0
    if (view == VIEW_ROOT) {
        setPathStr(a"/")
        totalRows = 3
    } else if (view == VIEW_APPS) {
        setPathStr(a"/Apps")
        totalRows = 9
    } else {
        setPathStr(a"/REU")
        totalRows = 4
    }
    syncSelectionAndScroll()
    refreshDefaultStatus()
}

private noinline fun reloadIecDir() {
    editingPath = false
    currentView = VIEW_IEC
    setStatusStr(a"Reading directory...")
    redraw()

    val err: ubyte = iecDirLoad(iecDevice)
    selected = 0
    scrollBar.scrollPos = 0
    totalRows = 1 + iecDirCount // Row 0 is always ".." parent
    syncSelectionAndScroll()
    if (err != 0) {
        var p: ubyte = setBufStr(statusBuf, a"IEC ", 60)
        p = appendBufDec(statusBuf, p, iecDevice.toUword(), 60)
        if (err == 1) {
            p = appendBufStr(statusBuf, p, a": not present", 60)
        } else if (err == 2) {
            p = appendBufStr(statusBuf, p, a": timeout", 60)
        } else {
            p = appendBufStr(statusBuf, p, a": error ", 60)
            p = appendBufDec(statusBuf, p, err.toUword(), 60)
        }
        statusLen = p
        customStatus = true
    } else {
        refreshDefaultStatus()
    }
}

private noinline fun openIecDrive(dev: ubyte) {
    iecDevice = dev
    iecDepth = 0
    iecUtf8ProbedDev = 0
    setIecRootPath()
    reloadIecDir()
}

// --- Drawing helpers (noinline to keep redraw() compact) ---

private noinline fun drawRowIcon(var b: DrawBatch^, x: uword, y: ubyte, kind: ubyte, mode: ubyte) {
    if (kind == ListIcon.VOLUME) {
        b.line(x, y, x + 6, y, mode)
        b.line(x, y + 6, x + 6, y + 6, mode)
        b.line(x, y, x, y + 6, mode)
        b.line(x + 6, y, x + 6, y + 6, mode)
        b.line(x + 2, y + 2, x + 4, y + 2, mode)
        b.fillRect(x + 4, y + 4, 1, 1, mode)
    } else if (kind == ListIcon.FOLDER) {
        b.line(x, y, x + 3, y, mode)
        b.line(x, y + 1, x + 6, y + 1, mode)
        b.line(x, y + 6, x + 6, y + 6, mode)
        b.line(x, y, x, y + 6, mode)
        b.line(x + 6, y + 1, x + 6, y + 6, mode)
    } else if (kind == ListIcon.APP) {
        b.line(x + 1, y, x + 5, y, mode)
        b.line(x + 1, y + 6, x + 5, y + 6, mode)
        b.line(x + 1, y, x + 1, y + 6, mode)
        b.line(x + 5, y, x + 5, y + 6, mode)
        b.line(x + 2, y + 2, x + 4, y + 2, mode)
    } else if (kind == ICON_FILE) {
        b.line(x + 1, y, x + 4, y, mode)
        b.line(x + 1, y + 6, x + 5, y + 6, mode)
        b.line(x + 1, y, x + 1, y + 6, mode)
        b.line(x + 5, y + 2, x + 5, y + 6, mode)
        b.line(x + 4, y, x + 5, y + 1, mode)
    }
}

private noinline fun drawTopPathBar(var b: DrawBatch^) {
    b.line(1, 15, WIN_W_PX - 2, 15, GuiDrawMode.SET)
    if (editingPath) {
        b.box(2, 1, WIN_W_PX - 4, 13, GuiBoxStyle.SUNKEN)
        var start: ubyte = 0
        if (editPos > PATH_VIS_CHARS) {
            start = editPos - PATH_VIS_CHARS
        }
        var visLen: ubyte = editLen - start
        if (visLen > PATH_VIS_CHARS) visLen = PATH_VIS_CHARS
        b.textWithCursorSlice(5, 4, editBuf, start, visLen, editPos, FontStyle.NORMAL)
    } else {
        // Left "[<]" Up button
        b.box(2, 1, 15, 13, GuiBoxStyle.RAISED)
        b.text(7, 4, a"<", FontStyle.BOLD)
        // Path display (tail-aligned when longer than visible width)
        var start: ubyte = 0
        var len: ubyte = pathLen
        if (len > PATH_VIS_CHARS) {
            start = len - PATH_VIS_CHARS
            len = PATH_VIS_CHARS
        }
        b.textBytes(22, 4, pathBuf, start, len, FontStyle.NORMAL)
    }
}

private noinline fun drawVirtualRow(var b: DrawBatch^, rowIdx: ubyte, ry: ubyte, sel: bool) {
    val textSt: ubyte = if (sel) FontStyle.INVERT else FontStyle.NORMAL
    val iconMode: ubyte = if (sel) GuiDrawMode.CLEAR else GuiDrawMode.SET
    var name: string = a""
    var sub: string = a""
    var icon: ubyte = ListIcon.APP
    if (currentView == VIEW_ROOT) {
        if (rowIdx == 0) {
            drawRowIcon(b, LIST_X + 6, ry + 2, ListIcon.VOLUME, iconMode)
            var p: ubyte = setBufStr(rowDispBuf, a"Drive ", 16)
            p = appendBufDec(rowDispBuf, p, bootDevice.toUword(), 16)
            b.textBytes(LIST_X + 17, ry + 2, rowDispBuf, 0, p, textSt)
            b.text(LIST_X + SUB_COL_X, ry + 2, a"-- IEC", textSt)
            return
        } else if (rowIdx == 1) {
            name = a"Apps"; sub = a"-- Folder"; icon = ListIcon.FOLDER
        } else {
            name = a"REU RAM"; sub = a"-- Volume"; icon = ListIcon.VOLUME
        }
    } else if (currentView == VIEW_APPS) {
        if (rowIdx == 0) {
            name = a".."; sub = a"-- Parent"; icon = ListIcon.FOLDER
        } else if (rowIdx == 1) {
            name = a"Hello"; sub = a"-- App"; icon = ListIcon.APP
        } else if (rowIdx == 2) {
            name = a"Clock"; sub = a"-- App"; icon = ListIcon.APP
        } else if (rowIdx == 3) {
            name = a"Notes"; sub = a"-- App"; icon = ListIcon.APP
        } else if (rowIdx == 4) {
            name = a"Calc"; sub = a"-- App"; icon = ListIcon.APP
        } else if (rowIdx == 5) {
            name = a"Web"; sub = a"-- App"; icon = ListIcon.APP
        } else if (rowIdx == 6) {
            name = a"Write"; sub = a"-- App"; icon = ListIcon.APP
        } else if (rowIdx == 7) {
            name = a"Input Prefs"; sub = a"-- System"; icon = ListIcon.APP
        } else {
            name = a"Tasks"; sub = a"-- System"; icon = ListIcon.APP
        }
    } else {
        if (rowIdx == 0) {
            name = a".."; sub = a"-- Parent"; icon = ListIcon.FOLDER
        } else if (rowIdx == 1) {
            name = a"System Font"; sub = a"WFN1 UTF8"; icon = ListIcon.APP
        } else if (rowIdx == 2) {
            name = a"GUI Server"; sub = a"Bank 5"; icon = ListIcon.APP
        } else {
            name = a"Process RAM"; sub = a"Banks 6+"; icon = ListIcon.VOLUME
        }
    }
    drawRowIcon(b, LIST_X + 6, ry + 2, icon, iconMode)
    b.text(LIST_X + 17, ry + 2, name, textSt)
    b.text(LIST_X + SUB_COL_X, ry + 2, sub, textSt)
}

private noinline fun drawIecRow(var b: DrawBatch^, rowIdx: ubyte, ry: ubyte, sel: bool) {
    val textSt: ubyte = if (sel) FontStyle.INVERT else FontStyle.NORMAL
    val iconMode: ubyte = if (sel) GuiDrawMode.CLEAR else GuiDrawMode.SET
    if (rowIdx == 0) {
        drawRowIcon(b, LIST_X + 6, ry + 2, ListIcon.FOLDER, iconMode)
        b.text(LIST_X + 17, ry + 2, a"..", textSt)
        b.text(LIST_X + SUB_COL_X, ry + 2, a"-- Parent", textSt)
        return
    }
    val idx: ubyte = rowIdx - 1
    if (idx >= iecDirCount) return

    val kind: ubyte = iecEntryKind(idx)
    var icon: ubyte = ICON_FILE
    if (kind == IecEntryKind.DIR) icon = ListIcon.FOLDER
    else if (kind == IecEntryKind.PRG) icon = ListIcon.APP
    drawRowIcon(b, LIST_X + 6, ry + 2, icon, iconMode)

    // Convert raw name to display UTF-8/ASCII; truncate cleanly with ".." if > NAME_VIS_CHARS.
    var dispLen: ubyte = iecEntryNameToAscii(idx, rowDispBuf, IEC_NAME_MAX)
    if (dispLen > NAME_VIS_CHARS) {
        var cut: ubyte = NAME_VIS_CHARS - 2
        // Don't split a multi-byte UTF-8 sequence when truncating.
        while (cut > 0 && (rowDispBuf[cut] & 0xc0) == 0x80) {
            cut--
        }
        rowDispBuf[cut] = a'.'
        rowDispBuf[cut + 1] = a'.'
        dispLen = cut + 2
    }
    b.textBytes(LIST_X + 17, ry + 2, rowDispBuf, 0, dispLen, textSt)

    // Build right-hand type + blocks column (e.g. "PRG 18", "DIR", "D64 664").
    var sp: ubyte = 0
    var ti: ubyte = 0
    while (ti < 3) {
        val tc: ubyte = iecEntryTypeChar(idx, ti)
        if (tc == 0) break
        rowSubBuf[sp] = tc
        sp++
        ti++
    }
    if (kind != IecEntryKind.DIR) {
        rowSubBuf[sp] = a' '; sp++
        sp = appendBufDec(rowSubBuf, sp, iecEntryBlocks(idx), 14)
    }
    b.textBytes(LIST_X + SUB_COL_X, ry + 2, rowSubBuf, 0, sp, textSt)
}

private noinline fun drawBottomStatusBar(var b: DrawBatch^) {
    b.line(1, 113, WIN_W_PX - 2, 113, GuiDrawMode.SET)
    var visLen: ubyte = statusLen
    if (visLen > 34) visLen = 34
    b.textBytes(8, 117, statusBuf, 0, visLen, FontStyle.NORMAL)
    // Classic 3-dot diagonal resize grip in bottom-right corner.
    val gx: uword = WIN_W_PX - 4
    val gy: ubyte = 124
    b.fillRect(gx, gy, 1, 1, GuiDrawMode.SET)
    b.fillRect(gx - 2, gy, 1, 1, GuiDrawMode.SET)
    b.fillRect(gx - 4, gy, 1, 1, GuiDrawMode.SET)
    b.fillRect(gx, gy - 2, 1, 1, GuiDrawMode.SET)
    b.fillRect(gx - 2, gy - 2, 1, 1, GuiDrawMode.SET)
    b.fillRect(gx, gy - 4, 1, 1, GuiDrawMode.SET)
}

private noinline fun redraw() {
    var totalKb: uword = 0
    var freeBanks: uword = 0
    if (currentView == VIEW_REU) {
        totalKb = sysGuiMemInfo(0) shl 6
        freeBanks = sysGuiMemInfo(2)
    }
    win.draw {
        clear(win.fgBg)
        drawTopPathBar(this)
        var vis: ubyte = 0
        while (vis < VISIBLE_ROWS) {
            val rowIdx: ubyte = scrollBar.scrollPos + vis
            if (rowIdx >= totalRows) break
            val ry: ubyte = LIST_Y + (vis * ROW_H)
            val sel: bool = (rowIdx == selected)
            if (sel) {
                fillRect(LIST_X + 2, ry, LIST_W - 4, ROW_H - 1, GuiDrawMode.SET)
            }
            if (currentView == VIEW_IEC) {
                drawIecRow(this, rowIdx, ry, sel)
            } else {
                drawVirtualRow(this, rowIdx, ry, sel)
            }
            vis++
        }
        scrollBar.draw(this)
        if (currentView == VIEW_REU) {
            text(12, 74, a"Total REU: $totalKb KB  Free banks: $freeBanks")
        }
        drawBottomStatusBar(this)
    }
}

// --- Path & Directory Navigation ---

private noinline fun goParent() {
    editingPath = false
    if (currentView == VIEW_ROOT) return
    if (currentView == VIEW_APPS || currentView == VIEW_REU) {
        loadVirtualView(VIEW_ROOT)
        redraw()
        return
    }
    // VIEW_IEC: ascend via CD<- if inside a subdirectory/image/URL, else return to "/".
    if (iecDepth > 0) {
        iecCdParent(iecDevice)
        iecDepth--
        // Trim last path segment from displayed path if possible.
        var lastSlash: ubyte = 0xff
        var i: ubyte = 0
        while (i < pathLen) {
            if (pathBuf[i] == a'/') lastSlash = i
            i++
        }
        if (iecDepth == 0 || lastSlash == 0xff || lastSlash < 2) {
            setIecRootPath()
        } else {
            pathLen = lastSlash
            pathBuf[pathLen] = 0
        }
        reloadIecDir()
        redraw()
    } else {
        loadVirtualView(VIEW_ROOT)
        redraw()
    }
}

private noinline fun enterEditPath() {
    var i: ubyte = 0
    while (i < pathLen && i < PATH_MAX) {
        editBuf[i] = pathBuf[i]
        i++
    }
    editBuf[i] = 0
    editLen = i
    editPos = i
    editingPath = true
    setStatusStr(a"Enter path/URL, Return=Go, Esc=Cancel")
    redraw()
}

private fun matchIgnoreCase(buf: ubyte[], len: ubyte, target: string): bool {
    var i: ubyte = 0
    while (i < len) {
        val t: ubyte = target[i]
        if (t == 0) return false
        var c: ubyte = buf[i]
        if (c >= a'A' && c <= a'Z') c = c + 32
        var tl: ubyte = t
        if (tl >= a'A' && tl <= a'Z') tl = tl + 32
        if (c != tl) return false
        i++
    }
    return target[len] == 0
}

private noinline fun submitManualPath() {
    editingPath = false
    // Trim leading/trailing spaces.
    var s: ubyte = 0
    var e: ubyte = editLen
    while (s < e && editBuf[s] == a' ') s++
    while (e > s && editBuf[e - 1] == a' ') e--
    val trimmedLen: ubyte = e - s
    if (trimmedLen == 0) {
        loadVirtualView(VIEW_ROOT)
        redraw()
        return
    }
    // Copy trimmed text down to editBuf[0..trimmedLen-1].
    if (s > 0) {
        var k: ubyte = 0
        while (k < trimmedLen) {
            editBuf[k] = editBuf[s + k]
            k++
        }
        editBuf[trimmedLen] = 0
    }

    // Built-in virtual paths
    if (matchIgnoreCase(editBuf, trimmedLen, a"/")) {
        loadVirtualView(VIEW_ROOT)
        redraw()
        return
    }
    if (matchIgnoreCase(editBuf, trimmedLen, a"/apps")) {
        loadVirtualView(VIEW_APPS)
        redraw()
        return
    }
    if (matchIgnoreCase(editBuf, trimmedLen, a"/reu")) {
        loadVirtualView(VIEW_REU)
        redraw()
        return
    }

    // Optional leading device prefix: "8:".."30:"
    var off: ubyte = 0
    if (trimmedLen >= 2 && editBuf[0] >= a'8' && editBuf[0] <= a'9' && editBuf[1] == a':') {
        iecDevice = editBuf[0] - a'0'
        off = 2
    } else if (trimmedLen >= 3 &&
        editBuf[0] >= a'1' && editBuf[0] <= a'3' &&
        editBuf[1] >= a'0' && editBuf[1] <= a'9' &&
        editBuf[2] == a':'
    ) {
        val parsedDev: ubyte = ((editBuf[0] - a'0') * 10) + (editBuf[1] - a'0')
        if (parsedDev >= 8 && parsedDev <= 30) {
            iecDevice = parsedDev
            off = 3
        }
    }
    // Optional leading "cd:" / "CD:" prefix
    if (trimmedLen >= off + 3 &&
        (editBuf[off] == a'c' || editBuf[off] == a'C') &&
        (editBuf[off + 1] == a'd' || editBuf[off + 1] == a'D') &&
        editBuf[off + 2] == a':'
    ) {
        off = off + 3
    }

    val remLen: ubyte = trimmedLen - off
    if (remLen == 0) {
        openIecDrive(iecDevice)
        redraw()
        return
    }
    // Compact remaining path/URL into editBuf[0..remLen-1].
    if (off > 0) {
        var k: ubyte = 0
        while (k < remLen) {
            editBuf[k] = editBuf[off + k]
            k++
        }
        editBuf[remLen] = 0
    }

    // Send CD:<path/URL> on channel 15, update displayed path, and reload "$".
    if (remLen == 1 && editBuf[0] == a'/') {
        // Root of device
        iecCdAsciiPath(iecDevice, editBuf, 1)
        iecDepth = 0
        setIecRootPath()
    } else {
        iecCdAsciiPath(iecDevice, editBuf, remLen)
        iecDepth = 1
        var p: ubyte = appendBufDec(pathBuf, 0, iecDevice.toUword(), PATH_MAX)
        p = appendBufStr(pathBuf, p, a":", PATH_MAX)
        var k: ubyte = 0
        while (k < remLen && p < PATH_MAX) {
            pathBuf[p] = editBuf[k]
            p++
            k++
        }
        pathBuf[p] = 0
        pathLen = p
    }
    reloadIecDir()
    redraw()
}

private noinline fun launchBootApp(appName: string, reuFallbackBank: ubyte) {
    if (reuFallbackBank != 0 && sysExecReu(reuFallbackBank, 2) != 0xff) return
    var sp: ubyte = setBufStr(statusBuf, a"Loading ", 60)
    sp = appendBufStr(statusBuf, sp, appName, 60)
    sp = appendBufStr(statusBuf, sp, a"...", 60)
    statusLen = sp
    customStatus = true
    redraw()

    sysGuiBatchLock()
    val blen: ubyte = guiIecOpBootPath(0)
    // If booted from a Meatloaf URL/subdir, save the drive's current CWD via PWD
    // so launching an app from /Apps does not disturb where the user browsed.
    var savedCwdLen: ubyte = 0
    if (blen > 0) {
        guiSysBatchBuf[0] = 0x50 // P
        guiSysBatchBuf[1] = 0x57 // W
        guiSysBatchBuf[2] = 0x44 // D
        if (guiIecOpWrite(bootDevice, 15, 3) == 0) {
            val r: uword = guiIecOpRead(bootDevice, 15, 63)
            var n: ubyte = r.lo
            while (n > 0 && (guiSysBatchBuf[(n - 1).toUword()] == 13 || guiSysBatchBuf[(n - 1).toUword()] == 10)) {
                n--
            }
            if (n > 0 && !(n >= 3 && guiSysBatchBuf[2] == a',' && guiSysBatchBuf[0] >= a'0' && guiSysBatchBuf[0] <= a'9')) {
                var k: ubyte = 0
                while (k < n) {
                    editBuf[k] = guiSysBatchBuf[k.toUword()]
                    k++
                }
                savedCwdLen = n
            }
        }
        // Reload boot path into guiSysBatchBuf[0..blen-1]
        guiIecOpBootPath(0)
    }
    var nlen: ubyte = 0
    while (appName[nlen] != 0 && blen + nlen < 120) {
        guiSysBatchBuf[(blen + nlen).toUword()] = appName[nlen]
        nlen++
    }
    val res: uword = guiIecOpExec(bootDevice, 2, blen + nlen)
    if (savedCwdLen > 0) {
        guiSysBatchBuf[0] = 0x43 // C
        guiSysBatchBuf[1] = 0x44 // D
        guiSysBatchBuf[2] = 0x3a // :
        var k: ubyte = 0
        while (k < savedCwdLen) {
            guiSysBatchBuf[(3 + k).toUword()] = editBuf[k]
            k++
        }
        guiIecOpWrite(bootDevice, 15, 3 + savedCwdLen)
    }
    sysGuiBatchUnlock()

    val tid: ubyte = res.lo
    val loadErr: ubyte = res.hi & 0x0f
    if (tid != 0xff) {
        sp = setBufStr(statusBuf, a"Started ", 60)
        statusLen = appendBufStr(statusBuf, sp, appName, 60)
        customStatus = true
    } else if (loadErr == 1 || loadErr == 6) {
        setStatusStr(a"No free REU bank/task")
    } else {
        sp = setBufStr(statusBuf, appName, 60)
        statusLen = appendBufStr(statusBuf, sp, a" load failed", 60)
        customStatus = true
    }
    redraw()
}

private noinline fun activateSelected() {
    val idx: ubyte = selected
    if (currentView == VIEW_ROOT) {
        if (idx == 0) {
            openIecDrive(bootDevice)
            redraw()
        } else if (idx == 1) {
            loadVirtualView(VIEW_APPS)
            redraw()
        } else if (idx == 2) {
            loadVirtualView(VIEW_REU)
            redraw()
        }
    } else if (currentView == VIEW_APPS) {
        if (idx == 0) {
            loadVirtualView(VIEW_ROOT)
            redraw()
        } else if (idx == 1) {
            launchBootApp(a"HELLO", 0)
        } else if (idx == 2) {
            launchBootApp(a"CLOCK", 0)
        } else if (idx == 3) {
            launchBootApp(a"NOTES", 0)
        } else if (idx == 4) {
            launchBootApp(a"CALC", 0)
        } else if (idx == 5) {
            launchBootApp(a"WEB", 12)
        } else if (idx == 6) {
            launchBootApp(a"WRITE", 13)
        } else if (idx == 7) {
            launchBootApp(a"PREFS", 14)
        } else if (idx == 8) {
            launchBootApp(a"TASKS", 11)
        }
    } else if (currentView == VIEW_REU) {
        if (idx == 0) {
            loadVirtualView(VIEW_ROOT)
            redraw()
        }
    } else {
        // VIEW_IEC
        if (idx == 0) {
            goParent()
            return
        }
        val dIdx: ubyte = idx - 1
        if (dIdx >= iecDirCount) return
        val kind: ubyte = iecEntryKind(dIdx)
        if (kind == IecEntryKind.DIR) {
            val dispLen: ubyte = iecEntryNameToAscii(dIdx, rowDispBuf, 32)
            val err: ubyte = iecCdEntry(iecDevice, dIdx)
            if (err == 0) {
                if (pathLen > 0 && pathBuf[pathLen - 1] != a'/' && pathLen < PATH_MAX) {
                    pathBuf[pathLen] = a'/'
                    pathLen++
                }
                var k: ubyte = 0
                while (k < dispLen && pathLen < PATH_MAX) {
                    pathBuf[pathLen] = rowDispBuf[k]
                    pathLen++
                    k++
                }
                pathBuf[pathLen] = 0
                iecDepth++
                reloadIecDir()
            } else {
                setStatusStr(a"CD failed")
            }
            redraw()
        } else if (kind == IecEntryKind.PRG) {
            setStatusStr(a"Loading app...")
            redraw()
            val res: uword = iecExecEntry(iecDevice, dIdx, 2)
            val tid: ubyte = res.lo
            val iecErr: ubyte = res.hi ushr 4
            val loadErr: ubyte = res.hi & 0x0f
            if (tid != 0xff) {
                val dispLen: ubyte = iecEntryNameToAscii(dIdx, rowDispBuf, 20)
                var p: ubyte = setBufStr(statusBuf, a"Started ", 60)
                var k: ubyte = 0
                while (k < dispLen && p < 60) {
                    statusBuf[p] = rowDispBuf[k]
                    p++; k++
                }
                statusBuf[p] = 0
                statusLen = p
                customStatus = true
            } else if (iecErr != 0) {
                setStatusStr(a"IEC load error")
            } else if (loadErr == 4) {
                setStatusStr(a"Not a Wolin .wproc app")
            } else if (loadErr == 1 || loadErr == 6) {
                setStatusStr(a"No free REU bank/task")
            } else {
                setStatusStr(a"Load failed")
            }
            redraw()
        } else {
            statusLen = iecEntryNameToAscii(dIdx, statusBuf, 40)
            customStatus = true
            redraw()
        }
    }
}

private noinline fun handleEditKey(ch: ubyte): bool {
    if (ch == GuiKey.ESC) {
        editingPath = false
        refreshDefaultStatus()
        return true
    }
    if (ch == GuiKey.RETURN) {
        submitManualPath()
        return false // submitManualPath already redrew
    }
    if (ch == GuiKey.LEFT && editPos > 0) {
        editPos--
        return true
    }
    if (ch == GuiKey.RIGHT && editPos < editLen) {
        editPos++
        return true
    }
    if (ch == GuiKey.HOME) {
        editPos = 0
        return true
    }
    if (ch == GuiKey.BACKSPACE && editPos > 0) {
        var i: ubyte = editPos - 1
        while (i + 1 < editLen) {
            editBuf[i] = editBuf[i + 1]
            i++
        }
        editLen--
        editPos--
        editBuf[editLen] = 0
        return true
    }
    if (ch >= 0x20 && ch <= 0x7e && editLen < PATH_MAX) {
        var i: ubyte = editLen
        while (i > editPos) {
            editBuf[i] = editBuf[i - 1]
            i--
        }
        editBuf[editPos] = ch
        editLen++
        editPos++
        editBuf[editLen] = 0
        return true
    }
    return false
}

private noinline fun handleEvent(ev: GuiEvent^) {
    // Menu & close events always take priority.
    if (ev.isMenu(3) || ev.isClose()) {
        win.close()
        return
    }
    if (ev.isMenu(1)) {
        if (editingPath) submitManualPath() else activateSelected()
        return
    }
    if (ev.isMenu(2)) {
        goParent()
        return
    }
    if (ev.isMenu(4)) {
        if (currentView == VIEW_IEC) {
            reloadIecDir()
            redraw()
        } else {
            redraw()
        }
        return
    }
    if (ev.isMenu(10)) {
        loadVirtualView(VIEW_ROOT)
        redraw()
        return
    }
    if (ev.isMenu(11)) {
        loadVirtualView(VIEW_APPS)
        redraw()
        return
    }
    if (ev.isMenu(12)) {
        loadVirtualView(VIEW_REU)
        redraw()
        return
    }
    if (ev.isMenu(13)) {
        openIecDrive(bootDevice)
        redraw()
        return
    }
    if (ev.isMenu(14)) {
        enterEditPath()
        return
    }

    // Keyboard input
    if (ev.isKeyDown()) {
        val ch: ubyte = ev.keyChar()
        if (editingPath) {
            if (handleEditKey(ch)) redraw()
            return
        }
        if (ch == GuiKey.UP && selected > 0) {
            selected--
            syncSelectionAndScroll()
            refreshDefaultStatus()
            redraw()
        } else if (ch == GuiKey.DOWN && selected + 1 < totalRows) {
            selected++
            syncSelectionAndScroll()
            refreshDefaultStatus()
            redraw()
        } else if (ch == GuiKey.RETURN) {
            activateSelected()
        } else if (ch == GuiKey.BACKSPACE) {
            goParent()
        } else if (ch == GuiKey.F1) {
            enterEditPath()
        } else if (ch == GuiKey.F5 && currentView == VIEW_IEC) {
            reloadIecDir()
            redraw()
        }
        return
    }

    // Mouse clicks
    if (ev.isMouseDown()) {
        // Top PathBar region (y = 0..14)
        if (ev.y < 15) {
            if (!editingPath && ev.x < 19) {
                goParent()
            } else if (!editingPath) {
                enterEditPath()
            }
            return
        }
        if (editingPath) {
            editingPath = false
            refreshDefaultStatus()
            redraw()
            return
        }
        // Right-hand ScrollBar
        if (scrollBar.onEvent(ev)) {
            if (selected < scrollBar.scrollPos) {
                selected = scrollBar.scrollPos
            } else if (selected >= scrollBar.scrollPos + VISIBLE_ROWS) {
                selected = scrollBar.scrollPos + VISIBLE_ROWS - 1
            }
            refreshDefaultStatus()
            redraw()
            return
        }
        // List rows
        val listH: ubyte = VISIBLE_ROWS * ROW_H
        if (ev.x >= LIST_X + 2 && ev.x < LIST_X + LIST_W - 2 &&
            ev.y >= LIST_Y && ev.y < LIST_Y + listH
        ) {
            val vis: ubyte = (ev.y - LIST_Y) / ROW_H
            val rowIdx: ubyte = scrollBar.scrollPos + vis
            if (rowIdx < totalRows) {
                if (rowIdx == selected) {
                    activateSelected()
                } else {
                    selected = rowIdx
                    refreshDefaultStatus()
                    redraw()
                }
            }
        }
    }
}

fun main() {
    // Centered on the 40x25 desktop: cols 5..33, rows 3..20 (leaves left & right icons visible!)
    win.openColors(col = 5, row = 3, wCols = 29, hRows = 18, title = a"Volumes")
    win.menuBar {
        menu(a"File") {
            item(1, a"Open")
            item(2, a"Parent")
            item(4, a"Refresh")
            item(3, a"Close")
        }
        menu(a"Go") {
            item(10, a"Volumes /")
            item(13, a"IEC Drive")
            item(14, a"Enter Path")
            item(11, a"Apps")
            item(12, a"REU RAM")
        }
    }
    val bd: ubyte = guiBootDevice
    bootDevice = if (bd >= 8 && bd <= 30) bd else 8
    iecDevice = bootDevice
    iecDepth = 0
    loadVirtualView(VIEW_ROOT)
    redraw()

    win.eventLoop {
        handleEvent(this)
    }
    sysExit()
    while (true) {}
}
