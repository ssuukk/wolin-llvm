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

private const val WIN_W_PX: uword = 232
private const val WIN_H_ROWS: ubyte = 20
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()
private const val VISIBLE_ROWS: ubyte = 7
private const val ROW_H: ubyte = 12
private const val LIST_X: uword = 1
private const val LIST_Y: ubyte = 34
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
    RESCAN = 5,
    CLOSE = 3,
    ROOT = 10,
    ENTER_PATH = 14,
    CAST = 11,
    MDNS = 12,
    CUT = 20,
    COPY = 21,
    PASTE = 22,
    SELECT_ALL = 23
}

// --- App state ---

var win = GuiWindow()
var scrollBar = ScrollBar(x = 222, y = 32, h = 98, total = 0, visible = VISIBLE_ROWS, scrollPos = 0)
var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 34)

@section(".bss") var bootDevice: ubyte = 0
@section(".bss") var iecDevice: ubyte = 0
@section(".bss") var iecDepth: ubyte = 0
@section(".bss") var iecInUrl: bool = false
@section(".bss") var iecRootLen: ubyte = 0
@section(".bss") var totalRows: ubyte = 0
@section(".bss") var selected: ubyte = 0

// Displayed current path (ASCII, NUL-terminated)
@section(".bss") var pathBuf: ubyte[64]
@section(".bss") var pathLen: ubyte = 0

// Inline manual Path / URL editor state
@section(".bss") var editingPath: bool = false
@section(".bss") var editBuf: ubyte[64]
var editLine = GuiLineState(maxLen = PATH_MAX)

// Temporary row render buffers
@section(".bss") var customStatus: bool = false
@section(".bss") var rowDispBuf: ubyte[56]
@section(".bss") var rowSubBuf: ubyte[16]

// --- Small ASCII buffer helpers ---

private noinline fun setPathStr(s: string) {
    pathLen = guiBufSetStr(pathBuf, s, PATH_MAX)
}

private noinline fun setIecRootPath() {
    setPathStr(a"/")
}

@section(".ovl2") private noinline fun refreshDefaultStatus() {
    customStatus = false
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

@section(".ovl2") private noinline fun syncAttachedDevice() {
    if (guiIecDevValid == 0) {
        iecScanDevices()
    }
    if (iecDeviceCount() == 0) {
        iecDevice = 0
        return
    }
    if (!iecDevicePresent(iecDevice)) {
        iecDevice = if (iecDevicePresent(bootDevice)) bootDevice else iecDeviceAt(0)
    }
}

@section(".ovl2") private noinline fun openCurrentAttachedDrive() {
    syncAttachedDevice()
    if (iecDevice == 0) {
        totalRows = 0
        syncSelectionAndScroll()
        setIecRootPath()
        sb.setText(a"No IEC drives attached")
        customStatus = true
        redraw()
        return
    }
    openIecDrive(iecDevice)
    redraw()
}

@section(".ovl2") private noinline fun stepAttachedDrive(up: bool) {
    syncAttachedDevice()
    if (iecDevice == 0) {
        sb.setText(a"No IEC drives attached")
        customStatus = true
        redraw()
        return
    }
    val next: ubyte = iecStepDevice(iecDevice, up)
    iecDevice = next
    openIecDrive(iecDevice)
    redraw()
}

@section(".ovl2") private noinline fun reloadIecDir() {
    editingPath = false
    if (iecDevice == 0) {
        totalRows = 0
        syncSelectionAndScroll()
        sb.setText(a"No IEC drives attached")
        customStatus = true
        redraw()
        return
    }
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

@section(".ovl2") private noinline fun openIecDrive(dev: ubyte) {
    iecDevice = dev
    iecDepth = 0
    iecUtf8ProbedDev = 0
    if (iecInUrl) {
        editBuf[0] = a'/'
        editBuf[1] = 0
        iecCdAsciiPath(dev, editBuf, 1)
        iecInUrl = false
    }
    setIecRootPath()
    iecRootLen = pathLen
    reloadIecDir()
}

@section(".ovl2") private noinline fun openIecUrl(url: string) {
    syncAttachedDevice()
    if (iecDevice == 0) {
        sb.setText(a"No IEC drives attached")
        customStatus = true
        redraw()
        return
    }
    iecDepth = 0
    iecInUrl = true
    iecUtf8ProbedDev = 0
    val ulen: ubyte = guiBufSetStr(editBuf, url, PATH_MAX)
    iecCdAsciiPath(iecDevice, editBuf, ulen)
    pathLen = guiBufSetStr(pathBuf, url, PATH_MAX)
    iecRootLen = pathLen
    reloadIecDir()
    redraw()
}

// --- Drawing helpers (noinline to keep redraw() compact) ---

// Packed 7x7 icon line segments: [x0, y0, x1, y1] (pixel-identical to original drawRowIcon).
private const val ICON_SEG_OFF: ubyte[4] = [0, 24, 44, 64]
private const val ICON_SEG_CNT: ubyte[4] = [6, 5, 5, 5]
private const val ICON_SEGS: ubyte[84] = [
    // VOLUME (kind 1 -> idx 0): 6 segments (last is 1px dot at +4,+4)
    0, 0, 6, 0,  0, 6, 6, 6,  0, 0, 0, 6,  6, 0, 6, 6,  2, 2, 4, 2,  4, 4, 4, 4,
    // FOLDER (kind 2 -> idx 1): 5 segments
    0, 0, 3, 0,  0, 1, 6, 1,  0, 6, 6, 6,  0, 0, 0, 6,  6, 1, 6, 6,
    // APP    (kind 3 -> idx 2): 5 segments
    1, 0, 5, 0,  1, 6, 5, 6,  1, 0, 1, 6,  5, 0, 5, 6,  2, 2, 4, 2,
    // FILE   (kind 4 -> idx 3): 5 segments
    1, 0, 4, 0,  1, 6, 5, 6,  1, 0, 1, 6,  5, 2, 5, 6,  4, 0, 5, 1
]

private noinline fun drawRowIcon(var b: DrawBatch^, x: uword, y: ubyte, kind: ubyte, mode: ubyte) {
    if (kind == 0 || kind > 4) return
    val idx: ubyte = kind - 1
    var off: ubyte = ICON_SEG_OFF[idx]
    var n: ubyte = ICON_SEG_CNT[idx]
    while (n > 0) {
        b.line(
            x + ICON_SEGS[off].toUword(),
            y + ICON_SEGS[off + 1],
            x + ICON_SEGS[off + 2].toUword(),
            y + ICON_SEGS[off + 3],
            mode
        )
        off = off + 4
        n--
    }
}

private noinline fun drawTopPathBar(var b: DrawBatch^) {
    b.line(1, 15, WIN_W_PX - 2, 15, GuiDrawMode.SET)
    if (editingPath) {
        b.box(2, 1, WIN_W_PX - 4, 13, GuiBoxStyle.SUNKEN)
        var start: ubyte = 0
        if (editLine.pos > PATH_VIS_CHARS) {
            start = editLine.pos - PATH_VIS_CHARS
        }
        var visLen: ubyte = editLine.len - start
        if (visLen > PATH_VIS_CHARS) visLen = PATH_VIS_CHARS
        guiDrawEditableSlice(
            b, 5, 4, WIN_W_PX - 4,
            editBuf, start, visLen, editLine.pos, editLine.mark, true
        )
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
    // Device selector row (y = 16..31), matching PICKER's Dev: [08] [-] [+] bar
    b.text(4, 20, a"Dev:", FontStyle.BOLD)
    b.box(28, 17, 18, 13, GuiBoxStyle.SUNKEN)
    if (iecDevice >= GUI_IEC_DEV_MIN && iecDevice <= GUI_IEC_DEV_MAX) {
        var t: ubyte = iecDevice
        var tens: ubyte = 0
        while (t >= 10) { t = t - 10; tens++ }
        rowSubBuf[0] = a'0' + tens
        rowSubBuf[1] = a'0' + t
        rowSubBuf[2] = 0
        b.textBytes(32, 20, rowSubBuf, 0, 2, FontStyle.NORMAL)
    } else {
        b.text(32, 20, a"--", FontStyle.NORMAL)
    }
    b.box(48, 17, 13, 13, GuiBoxStyle.RAISED)
    b.text(53, 20, a"-", FontStyle.BOLD)
    b.box(62, 17, 13, 13, GuiBoxStyle.RAISED)
    b.text(67, 20, a"+", FontStyle.BOLD)
    b.text(82, 20, a"Dev F3/F5", FontStyle.NORMAL)
    b.line(1, 31, WIN_W_PX - 2, 31, GuiDrawMode.SET)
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
            drawIecRow(this, rowIdx, ry, sel)
            vis++
        }
        scrollBar.draw(this)
        sb.draw(this)
    }
}

// --- Path & Directory Navigation ---

@section(".ovl2") private noinline fun goParent() {
    editingPath = false
    if (iecDevice == 0) return
    iecCdParent(iecDevice)
    if (iecDepth > 0) {
        iecDepth--
        // Trim last path segment from displayed path if possible.
        var lastSlash: ubyte = 0xff
        for (i: ubyte in 0 until pathLen) {
            if (pathBuf[i] == a'/') lastSlash = i
        }
        if (iecDepth == 0) {
            if (iecInUrl && iecRootLen > 0 && iecRootLen <= PATH_MAX) {
                pathLen = iecRootLen
                pathBuf[pathLen] = 0
            } else {
                setIecRootPath()
            }
        } else if (lastSlash == 0xff || lastSlash < 1) {
            setIecRootPath()
        } else {
            pathLen = lastSlash
            pathBuf[pathLen] = 0
        }
    } else {
        iecInUrl = false
        setIecRootPath()
    }
    reloadIecDir()
    redraw()
}

@section(".ovl2") private noinline fun enterEditPath() {
    var i: ubyte = 0
    while (i < pathLen && i < PATH_MAX) {
        editBuf[i] = pathBuf[i]
        i++
    }
    editBuf[i] = 0
    editLine.len = i
    editLine.pos = i
    editLine.mark = GUI_NO_MARK
    editLine.dragging = false
    editLine.maxLen = PATH_MAX
    editingPath = true
    sb.setText(a"Enter path/URL, Return=Go, Esc=Cancel")
    customStatus = true
    redraw()
}

@section(".ovl0") private noinline fun submitManualPath() {
    editingPath = false
    editLine.dragging = false
    // Trim leading/trailing spaces.
    var s: ubyte = 0
    var e: ubyte = editLine.len
    while (s < e && editBuf[s] == a' ') s++
    while (e > s && editBuf[e - 1] == a' ') e--
    val trimmedLen: ubyte = e - s
    if (trimmedLen == 0) {
        openCurrentAttachedDrive()
        return
    }
    // Copy trimmed text down to editBuf[0..trimmedLen-1].
    if (s > 0) {
        for (k: ubyte in 0 until trimmedLen) {
            editBuf[k] = editBuf[s + k]
        }
        editBuf[trimmedLen] = 0
    }

    // Optional leading device prefix: "8:".."30:"
    var off: ubyte = 0
    var reqDev: ubyte = iecDevice
    if (trimmedLen >= 2 && editBuf[0] >= a'8' && editBuf[0] <= a'9' && editBuf[1] == a':') {
        reqDev = editBuf[0] - a'0'
        off = 2
    } else if (trimmedLen >= 3 &&
        editBuf[0] >= a'1' && editBuf[0] <= a'3' &&
        editBuf[1] >= a'0' && editBuf[1] <= a'9' &&
        editBuf[2] == a':'
    ) {
        val parsedDev: ubyte = ((editBuf[0] - a'0') * 10) + (editBuf[1] - a'0')
        if (parsedDev >= 8 && parsedDev <= 30) {
            reqDev = parsedDev
            off = 3
        }
    }
    if (guiIecDevValid == 0) iecScanDevices()
    if (iecDeviceCount() == 0 || !iecDevicePresent(reqDev)) {
        sb.setText(a"Drive not attached")
        customStatus = true
        redraw()
        return
    }
    iecDevice = reqDev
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
        var p: ubyte = 0
        while (p < remLen && p < PATH_MAX) {
            pathBuf[p] = editBuf[p]
            p++
        }
        pathBuf[p] = 0
        pathLen = p
    }
    reloadIecDir()
    redraw()
}

@section(".ovl0") private noinline fun activateSelected() {
    val idx: ubyte = selected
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

@section(".ovl2") private noinline fun copyCurrentSelectionOrPath() {
    if (selected > 0) {
        val idx: ubyte = selected - 1
        if (idx < iecDirCount) {
            val n: ubyte = iecEntryNameToAscii(idx, rowDispBuf, 55)
            if (n > 0) {
                var off: uword = 0
                if (pathLen > 0) {
                    guiClipWriteChunk(0, pathBuf, pathLen)
                    off = pathLen.toUword()
                    if (pathBuf[pathLen - 1] != a'/') {
                        rowSubBuf[0] = a'/'
                        guiClipWriteChunk(off, rowSubBuf, 1)
                        off++
                    }
                }
                guiClipWriteChunk(off, rowDispBuf, n)
                off = off + n.toUword()
                guiClipCommit(off)
                sb.setText(a"Copied file path")
                customStatus = true
                redraw()
                return
            }
        }
    }
    if (pathLen > 0) {
        guiClipWriteBytes(pathBuf, pathLen.toUword())
        sb.setText(a"Copied path")
        customStatus = true
        redraw()
    }
}

@section(".ovl2") private noinline fun handleEditKey(ev: GuiEvent^): bool {
    if (guiLineHandleKey(editLine, editBuf, ev)) return true
    val ch: ubyte = ev.keyChar()
    if (ch == GuiKey.ESC) {
        editingPath = false
        editLine.dragging = false
        refreshDefaultStatus()
        return true
    }
    if (ch == GuiKey.RETURN) {
        submitManualPath()
        return false // submitManualPath already redrew
    }
    return false
}

@section(".ovl0") private noinline fun handleMenuEvent(ev: GuiEvent^): bool {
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
            reloadIecDir()
            redraw()
        }
        FilesMenuId.RESCAN -> {
            sb.setText(a"Scanning IEC bus...")
            customStatus = true
            redraw()
            iecScanDevices()
            openCurrentAttachedDrive()
        }
        FilesMenuId.ROOT -> openCurrentAttachedDrive()
        FilesMenuId.ENTER_PATH -> enterEditPath()
        FilesMenuId.CAST -> openIecUrl(a"cast://")
        FilesMenuId.MDNS -> openIecUrl(a"mdns://")
        FilesMenuId.CUT -> {
            if (editingPath && guiLineCut(editLine, editBuf)) redraw()
        }
        FilesMenuId.COPY -> {
            if (editingPath) guiLineCopy(editLine, editBuf)
            else copyCurrentSelectionOrPath()
        }
        FilesMenuId.PASTE -> {
            if (!editingPath) {
                enterEditPath()
                guiLineSelectAll(editLine)
            }
            if (guiLinePaste(editLine, editBuf)) redraw()
        }
        FilesMenuId.SELECT_ALL -> {
            if (editingPath && guiLineSelectAll(editLine)) redraw()
        }
    }
    return true
}

@section(".ovl0") private noinline fun handleKeyEvent(ev: GuiEvent^): bool {
    if (!ev.isKeyDown()) return false
    if (editingPath) {
        if (handleEditKey(ev)) redraw()
        return true
    }
    val ctrl: ubyte = guiCtrlKeyLower(ev)
    if (ctrl != 0) {
        if (ctrl == a'c') copyCurrentSelectionOrPath()
        else if (ctrl == a'v') {
            enterEditPath()
            guiLineSelectAll(editLine)
            if (guiLinePaste(editLine, editBuf)) redraw()
        }
        return true
    }
    val ch: ubyte = ev.keyChar()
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
    } else if (ch == GuiKey.F3) {
        stepAttachedDrive(false)
    } else if (ch == GuiKey.F5) {
        stepAttachedDrive(true)
    }
    return true
}

@section(".ovl0") private noinline fun handleMouseEvent(ev: GuiEvent^) {
    if (editingPath) {
        var start: ubyte = 0
        if (editLine.pos > PATH_VIS_CHARS) start = editLine.pos - PATH_VIS_CHARS
        var visLen: ubyte = editLine.len - start
        if (visLen > PATH_VIS_CHARS) visLen = PATH_VIS_CHARS
        if (guiLineHandleMouse(
                editLine, editBuf, ev,
                5, 2, 1, WIN_W_PX - 4, 13,
                start, start + visLen
            )
        ) {
            redraw()
            return
        }
        if (ev.isMouseDown() && ev.y >= 15) {
            editingPath = false
            editLine.dragging = false
            refreshDefaultStatus()
            redraw()
        }
        return
    }
    if (!ev.isMouseDown()) return
    // Top PathBar region (y = 0..14)
    if (ev.y < 15) {
        if (ev.x < 19) {
            goParent()
        } else {
            enterEditPath()
        }
        return
    }
    // Device selector bar (y = 16..31): [Dev] [-] [+]
    if (ev.y < 32) {
        if (ev.x >= 28 && ev.x < 46) {
            openCurrentAttachedDrive()
        } else if (ev.x >= 48 && ev.x < 61) {
            stepAttachedDrive(false)
        } else if (ev.x >= 62 && ev.x < 75) {
            stepAttachedDrive(true)
        }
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

private const val FILES_MENU: MenuEntry[16] = [
    [0, a"File"],
    [FilesMenuId.OPEN, a"Open"],
    [FilesMenuId.PARENT, a"Parent"],
    [FilesMenuId.REFRESH, a"Refresh"],
    [FilesMenuId.RESCAN, a"Rescan Bus"],
    [FilesMenuId.CLOSE, a"Close"],
    [0, a"Edit"],
    [FilesMenuId.CUT, a"Cut"],
    [FilesMenuId.COPY, a"Copy"],
    [FilesMenuId.PASTE, a"Paste"],
    [FilesMenuId.SELECT_ALL, a"Select All"],
    [0, a"Go"],
    [FilesMenuId.ROOT, a"Root /"],
    [FilesMenuId.ENTER_PATH, a"Enter Path"],
    [FilesMenuId.CAST, a"cast://"],
    [FilesMenuId.MDNS, a"mdns://"]
]

fun main() {
    // Centered on the 40x25 desktop: cols 5..33, rows 2..21 (leaves left & right icons visible!)
    win.openColors(col = 5, row = 2, wCols = 29, hRows = WIN_H_ROWS, title = a"Volumes")
    win.menuBarTable(FILES_MENU, 16)
    val bd: ubyte = guiBootDevice
    bootDevice = if (bd >= 8 && bd <= 30) bd else 8
    iecDevice = bootDevice
    iecDepth = 0
    openCurrentAttachedDrive()

    win.eventLoop {
        handleEvent(this)
    }
    sysExit()
    while (true) {}
}
