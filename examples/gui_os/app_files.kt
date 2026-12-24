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
private const val WIN_H_ROWS: ubyte = 18
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()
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

enum FilesMenuId : ubyte {
    OPEN = 1,
    PARENT = 2,
    REFRESH = 4,
    CLOSE = 3,
    VOLUMES = 10,
    IEC_DRIVE = 13,
    ENTER_PATH = 14,
    APPS = 11,
    REU_RAM = 12
}

// --- App state ---

var win = GuiWindow()
var scrollBar = ScrollBar(x = 222, y = 15, h = 100, total = 4, visible = VISIBLE_ROWS, scrollPos = 0)
var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 34)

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

// Temporary row render buffers
@section(".bss") var customStatus: bool = false
@section(".bss") var rowDispBuf: ubyte[56]
@section(".bss") var rowSubBuf: ubyte[16]

// --- Small ASCII buffer helpers ---

private noinline fun setPathStr(s: string) {
    pathLen = guiBufSetStr(pathBuf, s, PATH_MAX)
}

private noinline fun setIecRootPath() {
    var p: ubyte = guiBufAppendDec(pathBuf, 0, iecDevice.toUword(), PATH_MAX)
    p = guiBufAppendStr(pathBuf, p, a":/", PATH_MAX)
    pathLen = p
}

private noinline fun refreshDefaultStatus() {
    customStatus = false
    if (currentView == VIEW_IEC) {
        // If a long filename is selected, show its full name in the status bar.
        if (selected > 0) {
            val idx: ubyte = selected - 1
            if (idx < iecDirCount && iecEntryNameLen(idx) > NAME_VIS_CHARS) {
                val n: ubyte = iecEntryNameToAscii(idx, rowDispBuf, 44)
                sb.setTextBytes(rowDispBuf, n)
                return
            }
        }
        sb.clear()
        sb.appendDec(iecDirTotalSeen)
        sb.appendText(a" files")
        if (iecDirHasFreeBlocks) {
            sb.appendText(a"  ")
            sb.appendDec(iecDirFreeBlocks)
            sb.appendText(a" free")
        }
    } else {
        sb.clear()
        sb.appendDec(totalRows.toUword())
        sb.appendText(a" items")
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
        totalRows = 1 + GUI_APP_COUNT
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
    sb.setText(a"Reading directory...")
    customStatus = true
    redraw()

    val err: ubyte = iecDirLoad(iecDevice)
    selected = 0
    scrollBar.scrollPos = 0
    totalRows = 1 + iecDirCount // Row 0 is always ".." parent
    syncSelectionAndScroll()
    if (err != 0) {
        val n: ubyte = iecFormatStatusMessage(rowDispBuf, 50, iecDevice, err)
        sb.setTextBytes(rowDispBuf, n)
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
            var p: ubyte = guiBufSetStr(rowDispBuf, a"Drive ", 16)
            p = guiBufAppendDec(rowDispBuf, p, bootDevice.toUword(), 16)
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
        } else {
            val appIdx: ubyte = rowIdx - 1
            if (appIdx < GUI_APP_COUNT) {
                name = GUI_APPS[appIdx].label
                sub = if (GUI_APPS[appIdx].system != 0) a"-- System" else a"-- App"
                icon = ListIcon.APP
            }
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
        sp = guiBufAppendDec(rowSubBuf, sp, iecEntryBlocks(idx), 14)
    }
    b.textBytes(LIST_X + SUB_COL_X, ry + 2, rowSubBuf, 0, sp, textSt)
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
        sb.draw(this)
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
        for (i: ubyte in 0 until pathLen) {
            if (pathBuf[i] == a'/') lastSlash = i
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
    sb.setText(a"Enter path/URL, Return=Go, Esc=Cancel")
    customStatus = true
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
        for (k: ubyte in 0 until trimmedLen) {
            editBuf[k] = editBuf[s + k]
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
        var p: ubyte = guiBufAppendDec(pathBuf, 0, iecDevice.toUword(), PATH_MAX)
        p = guiBufAppendStr(pathBuf, p, a":", PATH_MAX)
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
    sb.setText(a"Loading ")
    sb.appendText(appName)
    sb.appendText(a"...")
    customStatus = true
    redraw()

    var nlen: ubyte = 0
    while (nlen < 120 && appName[nlen] != 0) nlen++
    val res: ubyte = guiLaunchApp(bootDevice, appName, 0, nlen, reuFallbackBank)

    if (res == GUI_LAUNCH_OK) {
        sb.setText(a"Started ")
        sb.appendText(appName)
        customStatus = true
    } else if (res == GUI_LAUNCH_NO_TASK) {
        sb.setText(a"No free REU bank/task")
        customStatus = true
    } else {
        sb.setText(appName)
        sb.appendText(a" load failed")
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
        } else {
            val appIdx: ubyte = idx - 1
            if (appIdx < GUI_APP_COUNT) {
                launchBootApp(GUI_APPS[appIdx].target, GUI_APPS[appIdx].bank)
            }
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
                sb.setText(a"CD failed")
                customStatus = true
            }
            redraw()
        } else if (kind == IecEntryKind.PRG) {
            sb.setText(a"Loading app...")
            customStatus = true
            redraw()
            val res: uword = iecExecEntry(iecDevice, dIdx, 2)
            val tid: ubyte = res.lo
            val iecErr: ubyte = res.hi ushr 4
            val loadErr: ubyte = res.hi & 0x0f
            if (tid != 0xff) {
                val dispLen: ubyte = iecEntryNameToAscii(dIdx, rowDispBuf, 20)
                sb.setText(a"Started ")
                sb.appendBytes(rowDispBuf, dispLen)
                customStatus = true
            } else if (iecErr != 0) {
                val n: ubyte = iecFormatStatusMessage(rowDispBuf, 50, iecDevice, iecErr)
                sb.setTextBytes(rowDispBuf, n)
                customStatus = true
            } else {
                sb.setText(iecLoadErrorText(loadErr))
                customStatus = true
            }
            redraw()
        } else {
            val n: ubyte = iecEntryNameToAscii(dIdx, rowDispBuf, 44)
            sb.setTextBytes(rowDispBuf, n)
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

private noinline fun handleMenuEvent(ev: GuiEvent^): bool {
    if (ev.isClose()) {
        win.close()
        return true
    }
    if (ev.type != GuiEventType.MENU_ACTION) return false
    val id: FilesMenuId = ev.y
    when (id) {
        FilesMenuId.CLOSE -> win.close()
        FilesMenuId.OPEN -> {
            if (editingPath) submitManualPath() else activateSelected()
        }
        FilesMenuId.PARENT -> goParent()
        FilesMenuId.REFRESH -> {
            if (currentView == VIEW_IEC) {
                reloadIecDir()
            } else {
                redraw()
            }
        }
        FilesMenuId.VOLUMES -> {
            loadVirtualView(VIEW_ROOT)
            redraw()
        }
        FilesMenuId.IEC_DRIVE -> {
            openIecDrive(bootDevice)
            redraw()
        }
        FilesMenuId.ENTER_PATH -> enterEditPath()
        FilesMenuId.APPS -> {
            loadVirtualView(VIEW_APPS)
            redraw()
        }
        FilesMenuId.REU_RAM -> {
            loadVirtualView(VIEW_REU)
            redraw()
        }
    }
    return true
}

private noinline fun handleKeyEvent(ev: GuiEvent^): bool {
    if (!ev.isKeyDown()) return false
    val ch: ubyte = ev.keyChar()
    if (editingPath) {
        if (handleEditKey(ch)) redraw()
        return true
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
    return true
}

private noinline fun handleMouseEvent(ev: GuiEvent^) {
    if (!ev.isMouseDown()) return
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

private noinline fun handleEvent(ev: GuiEvent^) {
    if (handleMenuEvent(ev)) return
    if (handleKeyEvent(ev)) return
    handleMouseEvent(ev)
}

private const val FILES_MENU: MenuEntry[11] = [
    [0, a"File"],
    [FilesMenuId.OPEN, a"Open"],
    [FilesMenuId.PARENT, a"Parent"],
    [FilesMenuId.REFRESH, a"Refresh"],
    [FilesMenuId.CLOSE, a"Close"],
    [0, a"Go"],
    [FilesMenuId.VOLUMES, a"Volumes /"],
    [FilesMenuId.IEC_DRIVE, a"IEC Drive"],
    [FilesMenuId.ENTER_PATH, a"Enter Path"],
    [FilesMenuId.APPS, a"Apps"],
    [FilesMenuId.REU_RAM, a"REU RAM"]
]

fun main() {
    // Centered on the 40x25 desktop: cols 5..33, rows 3..20 (leaves left & right icons visible!)
        win.openColors(col = 5, row = 3, wCols = 29, hRows = WIN_H_ROWS, title = a"Volumes")
    win.menuBarTable(FILES_MENU, 11)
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
