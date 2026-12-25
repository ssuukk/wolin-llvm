package wolin.gui

import wolin.os.*

// Reusable modal IEC/Meatloaf file requester for `--os-gui-proc` apps.
//
// Draws inside the caller's window client area (no extra process/window):
//   - IEC device selector 8..30 (typed 2-digit field + F2/F3 / - / + steps)
//   - 9-row scrollable directory listing (row 0 = `..` parent, dirs get `/`)
//   - Open mode: select a file and accept
//   - Save mode: editable name field (prefilled) + select existing name
//   - Open/Save and Cancel buttons, keyboard and double-click activation
//
// Directory parsing, UTF-8 probing and CD helpers come from `iec_dir.kt`.
// Code is split across `.ovl6` (requester directory I/O) and `.ovl7`
// (UI input/rendering) to fit overlays; callers must leave both free.
// Used by the standalone `PICKER` app (own 64 KiB REU bank). Directory entries
// are held in that bank via `ReuSlotTable` (240 entries x 64 B = 15 KiB).
// Link `reu.kt`, `reu_buf.kt`, `overlay.kt`, `batch.kt`,
// `widget.kt`, `controls.kt`, `iec_dir.kt`, `file_pick.kt`, then this file.


private const val FREQ_CORE_OVL: ubyte = 6
private const val FREQ_UI_OVL: ubyte = 7
private const val FREQ_MAX_ENTRIES: ubyte = IEC_DIR_MAX_ENTRIES
private const val FREQ_STRIDE: ubyte = IEC_ENTRY_STRIDE
private const val FREQ_VIS_ROWS: ubyte = 9
private const val FREQ_ROW_H: ubyte = 9
private const val FREQ_NAME_MAX: ubyte = 48
private const val FREQ_DEV_MIN: ubyte = 8
private const val FREQ_DEV_MAX: ubyte = 30
private const val FREQ_PATH_MAX: ubyte = 63
private const val FREQ_PATH_VIS: ubyte = 30

// Records use the shared `iec_dir.kt` layout (name 0..55, len@56, kind@57).
private const val REC_NAME_LEN: ubyte = IEC_REC_OFF_NAMELEN
private const val REC_KIND: ubyte = IEC_REC_OFF_KIND

// --- Resident state (.bss) ---

@section(".bss") private var freqIsActive: bool
@section(".bss") private var freqMode: ubyte
@section(".bss") private var freqDevice: ubyte
@section(".bss") private var freqX: uword
@section(".bss") private var freqY: ubyte
@section(".bss") private var freqW: uword
@section(".bss") private var freqH: ubyte
@section(".bss") private var freqSel: ubyte
@section(".bss") private var freqScroll: ubyte
@section(".bss") private var freqName: ubyte[56]
private var freqNameLine = GuiLineState(maxLen = FREQ_NAME_MAX)
@section(".bss") private var freqDevEdit: bool
@section(".bss") private var freqDevDigits: ubyte
@section(".bss") private var freqDevVal: ubyte
@section(".bss") private var freqErr: ubyte
@section(".bss") private var freqLastTick: uword
@section(".bss") private var freqLastIdx: ubyte
@section(".bss") private var freqRec: ubyte[64]
@section(".bss") private var freqPath: ubyte[64]
@section(".bss") private var freqPathLen: ubyte
@section(".bss") private var freqPathEdit: bool
@section(".bss") private var freqEditBuf: ubyte[64]
private var freqEditLine = GuiLineState(maxLen = FREQ_PATH_MAX)

// --- Overlay 6 core + Overlay 7 UI ---

@section(".ovl6")
private noinline fun freqClampDevice(d: ubyte): ubyte {
    if (d < FREQ_DEV_MIN || d > FREQ_DEV_MAX) return 8
    return d
}

@section(".ovl6")
private noinline fun freqLoadDir(dev: ubyte) {
    freqPathEdit = false
    freqErr = 0
    freqSel = 0
    freqScroll = 0
    iecUtf8ProbedDev = 0
    val err: ubyte = iecDirLoad(dev, FREQ_MAX_ENTRIES, true)
    if (err != 0) {
        freqErr = 1
    }
}

@section(".ovl6")
private noinline fun freqSetRootPath(dev: ubyte) {
    freqPath[0] = a'/'
    freqPath[1] = 0
    freqPathLen = 1
}

@section(".ovl6")
private noinline fun freqPathSetFromEdit(dev: ubyte, src: ubyte[], n: ubyte) {
    var p: ubyte = 0
    while (p < n && p < FREQ_PATH_MAX) {
        freqPath[p] = src[p]
        p++
    }
    freqPath[p] = 0
    freqPathLen = p
}

@section(".ovl6")
private noinline fun freqPathAppend(src: ubyte[], n: ubyte) {
    if (freqPathLen > 0 && freqPath[freqPathLen - 1] != a'/' && freqPathLen < FREQ_PATH_MAX) {
        freqPath[freqPathLen] = a'/'
        freqPathLen++
    }
    var i: ubyte = 0
    while (i < n && freqPathLen < FREQ_PATH_MAX) {
        freqPath[freqPathLen] = src[i]
        freqPathLen++
        i++
    }
    freqPath[freqPathLen] = 0
}

@section(".ovl6")
private noinline fun freqPathTrimParent() {
    if (freqPathLen <= 1) return
    var lastSlash: ubyte = 0xff
    var i: ubyte = 0
    while (i < freqPathLen) {
        if (freqPath[i] == a'/') lastSlash = i
        i++
    }
    if (lastSlash == 0xff || lastSlash == 0) {
        freqPath[0] = a'/'
        freqPath[1] = 0
        freqPathLen = 1
    } else {
        freqPathLen = lastSlash
        freqPath[lastSlash] = 0
    }
}

@section(".ovl6")
private noinline fun freqGoParent() {
    val we: ubyte = iecCdParent(freqDevice)
    if (we == 0) {
        freqPathTrimParent()
        freqLoadDir(freqDevice)
    } else {
        freqErr = 3
    }
}

@section(".ovl6")
private noinline fun freqOpenDevice(d: ubyte) {
    freqDevice = freqClampDevice(d)
    freqNameLine.len = 0
    freqNameLine.pos = 0
    freqNameLine.mark = GUI_NO_MARK
    freqDevEdit = false
    freqSetRootPath(freqDevice)
    freqLoadDir(freqDevice)
}

@section(".ovl6")
private noinline fun freqSubmitManualPath() {
    freqPathEdit = false
    freqEditLine.dragging = false
    var s: ubyte = 0
    var e: ubyte = freqEditLine.len
    while (s < e && freqEditBuf[s] == a' ') s++
    while (e > s && freqEditBuf[e - 1] == a' ') e--
    if (e == s) {
        freqSetRootPath(freqDevice)
        freqLoadDir(freqDevice)
        return
    }
    if (s > 0) {
        var k: ubyte = 0
        while (k < e - s) {
            freqEditBuf[k] = freqEditBuf[s + k]
            k++
        }
        freqEditBuf[e - s] = 0
    }
    val trimmedLen: ubyte = e - s
    var off: ubyte = 0
    var newDev: ubyte = freqDevice
    if (trimmedLen >= 2 && freqEditBuf[0] >= a'8' && freqEditBuf[0] <= a'9' && freqEditBuf[1] == a':') {
        newDev = freqEditBuf[0] - a'0'
        off = 2
    } else if (trimmedLen >= 3 &&
        freqEditBuf[0] >= a'1' && freqEditBuf[0] <= a'3' &&
        freqEditBuf[1] >= a'0' && freqEditBuf[1] <= a'9' &&
        freqEditBuf[2] == a':'
    ) {
        val parsedDev: ubyte = ((freqEditBuf[0] - a'0') * 10) + (freqEditBuf[1] - a'0')
        if (parsedDev >= FREQ_DEV_MIN && parsedDev <= FREQ_DEV_MAX) {
            newDev = parsedDev
            off = 3
        }
    }
    if (trimmedLen >= off + 3 &&
        (freqEditBuf[off] == a'c' || freqEditBuf[off] == a'C') &&
        (freqEditBuf[off + 1] == a'd' || freqEditBuf[off + 1] == a'D') &&
        freqEditBuf[off + 2] == a':'
    ) {
        off = off + 3
    }
    if (newDev != freqDevice) {
        if (guiIecDevValid != 0 && iecDeviceCount() > 0 && !iecDevicePresent(newDev)) {
            freqErr = 1
            return
        }
        freqDevice = newDev
        freqNameLine.len = 0
        freqNameLine.pos = 0
        freqNameLine.mark = GUI_NO_MARK
        freqDevEdit = false
    }
    val remLen: ubyte = trimmedLen - off
    if (off > 0) {
        var k: ubyte = 0
        while (k < remLen) {
            freqEditBuf[k] = freqEditBuf[off + k]
            k++
        }
        freqEditBuf[remLen] = 0
    }
    if (remLen == 0) {
        freqSetRootPath(freqDevice)
        freqLoadDir(freqDevice)
        return
    }
    if (remLen == 1 && freqEditBuf[0] == a'/') {
        iecCdAsciiPath(freqDevice, freqEditBuf, 1)
        freqSetRootPath(freqDevice)
        freqLoadDir(freqDevice)
        return
    }
    val err: ubyte = iecCdAsciiPath(freqDevice, freqEditBuf, remLen)
    freqPathSetFromEdit(freqDevice, freqEditBuf, remLen)
    freqLoadDir(freqDevice)
    if (err != 0) freqErr = 3
}

private noinline fun freqDecodeUi(var buf: ubyte[], n: ubyte): ubyte {
    var shifted: bool = false
    if (!iecDirUtf8Mode) {
        var k: ubyte = 0
        while (k < n) {
            val b: ubyte = buf[k]
            if (b >= 0xc1 && b <= 0xda) { shifted = true; break }
            k++
        }
    }
    var i: ubyte = 0
    while (i < n) {
        val b: ubyte = buf[i]
        var c: ubyte = b
        if (!iecDirUtf8Mode) {
            if (b >= 0xc1 && b <= 0xda) c = b - 0x80
            else if (b >= 0x41 && b <= 0x5a) c = if (shifted) b + 0x20 else b
            else if (b == 0xa0) c = a' '
            else if (b < 0x20 || b > 0x7e) c = a'?'
        }
        buf[i] = c
        i++
    }
    return n
}

private noinline fun freqSetNameFromSelected() {
    if (freqSel >= iecDirCount) return
    iecDirTable.readSlot(freqSel, freqRec, FREQ_STRIDE)
    val kind: ubyte = freqRec[REC_KIND]
    if (kind != IecEntryKind.PRG && kind != IecEntryKind.FILE) return
    val rawLen: ubyte = freqRec[REC_NAME_LEN]
    var i: ubyte = 0
    while (i < rawLen && i < FREQ_NAME_MAX) {
        freqName[i] = freqRec[i]
        i++
    }
    val n: ubyte = freqDecodeUi(freqName, i)
    freqNameLine.len = n
    freqNameLine.pos = n
    freqNameLine.mark = GUI_NO_MARK
    freqName[n] = 0
}

@section(".ovl6")
private noinline fun freqChangeDevice(up: bool) {
    var d: ubyte = freqDevice
    if (guiIecDevValid != 0 && iecDeviceCount() > 0) {
        d = iecStepDevice(d, up)
    } else if (up) {
        if (d >= FREQ_DEV_MAX) d = FREQ_DEV_MIN else d++
    } else {
        if (d <= FREQ_DEV_MIN) d = FREQ_DEV_MAX else d--
    }
    freqOpenDevice(d)
}

@section(".ovl6")
private noinline fun freqActivateSelected(): ubyte {
    if (freqSel >= iecDirCount) return FILE_REQ_NONE
    iecDirTable.readSlot(freqSel, freqRec, FREQ_STRIDE)
    val kind: ubyte = freqRec[REC_KIND]
    if (kind == IecEntryKind.PARENT) {
        freqGoParent()
        return FILE_REQ_CHANGED
    }
    if (kind == IecEntryKind.DIR) {
        val n: ubyte = iecEntryNameToAscii(freqSel, freqName, FREQ_NAME_MAX)
        freqNameLine.len = n
        freqNameLine.pos = n
        freqNameLine.mark = GUI_NO_MARK
        freqName[n] = 0
        val we: ubyte = iecCdEntry(freqDevice, freqSel)
        if (we == 0) {
            freqPathAppend(freqName, n)
            freqLoadDir(freqDevice)
        } else {
            freqErr = 3
        }
        return FILE_REQ_CHANGED
    }
    if (kind != IecEntryKind.PRG && kind != IecEntryKind.FILE) return FILE_REQ_NONE
    // File entry: accept in Open or Save (selected existing name).
    val n: ubyte = iecEntryNameToAscii(freqSel, freqName, FREQ_NAME_MAX)
    freqNameLine.len = n
    freqNameLine.pos = n
    freqNameLine.mark = GUI_NO_MARK
    freqName[n] = 0
    if (n == 0) return FILE_REQ_NONE
    freqIsActive = false
    return FILE_REQ_ACCEPT
}

private noinline fun freqAccept(): ubyte {
    if (freqNameLine.len == 0) return FILE_REQ_NONE
    freqIsActive = false
    return FILE_REQ_ACCEPT
}

private noinline fun freqEnsureSelVisible() {
    if (freqSel < freqScroll) freqScroll = freqSel
    if (freqSel >= (freqScroll + FREQ_VIS_ROWS).toUbyte()) freqScroll = (freqSel - FREQ_VIS_ROWS + 1).toUbyte()
    if (iecDirCount <= FREQ_VIS_ROWS) freqScroll = 0
}

@section(".ovl7")
private noinline fun freqDrawOvl(var b: DrawBatch^) {
    val px: uword = freqX
    val py: ubyte = freqY
    val pw: uword = freqW
    val ph: ubyte = freqH

    // Path / URL bar (same interaction as the file browser).
    if (freqPathEdit) {
        b.box(px, py, pw, 13, GuiBoxStyle.SUNKEN)
        var pstart: ubyte = 0
        if (freqEditLine.pos > FREQ_PATH_VIS) pstart = freqEditLine.pos - FREQ_PATH_VIS
        var pvis: ubyte = freqEditLine.len - pstart
        if (pvis > FREQ_PATH_VIS) pvis = FREQ_PATH_VIS
        guiDrawEditableSlice(
            b, px + 3, py + 3, px + pw - 2,
            freqEditBuf, pstart, pvis, freqEditLine.pos, freqEditLine.mark, true
        )
    } else {
        b.box(px, py, 15, 13, GuiBoxStyle.RAISED)
        b.text(px + 5, py + 3, a"<", FontStyle.BOLD)
        var pstart: ubyte = 0
        var plen: ubyte = freqPathLen
        if (plen > FREQ_PATH_VIS) {
            pstart = plen - FREQ_PATH_VIS
            plen = FREQ_PATH_VIS
        }
        b.textBytes(px + 18, py + 3, freqPath, pstart, plen, FontStyle.NORMAL)
    }
    b.line(px, py + 15, px + pw - 1, py + 15, GuiDrawMode.SET)

    // Device row.
    val dy: ubyte = py + 18
    b.text(px + 4, dy + 3, a"Dev:", FontStyle.BOLD)
    val dbx: uword = px + 28
    val dby: ubyte = dy
    b.box(dbx, dby, 18, 13, GuiBoxStyle.SUNKEN)
    if (freqDevEdit) {
        if (freqDevDigits == 0) {
            b.text(dbx + 4, dby + 3, a"_", FontStyle.NORMAL)
        } else {
            var v: ubyte = freqDevVal
            var d: ubyte[4]
            var n: ubyte = 0
            if (freqDevDigits >= 2) {
                var t: ubyte = 0
                while (v >= 10) { v = v - 10; t++ }
                d[0] = a'0' + t
                d[1] = a'0' + v
                n = 2
            } else {
                d[0] = a'0' + v
                n = 1
            }
            d[n] = 0
            b.textBytes(dbx + 4, dby + 3, d, 0, n, FontStyle.NORMAL)
        }
    } else {
        var d: ubyte[4]
        var t: ubyte = freqDevice
        var tens: ubyte = 0
        while (t >= 10) { t = t - 10; tens++ }
        d[0] = a'0' + tens
        d[1] = a'0' + t
        d[2] = 0
        b.textBytes(dbx + 4, dby + 3, d, 0, 2, FontStyle.NORMAL)
    }
    b.box(dbx + 20, dby, 13, 13, GuiBoxStyle.RAISED)
    b.text(dbx + 25, dby + 3, a"-", FontStyle.BOLD)
    b.box(dbx + 34, dby, 13, 13, GuiBoxStyle.RAISED)
    b.text(dbx + 39, dby + 3, a"+", FontStyle.BOLD)
    b.text(px + 82, dy + 3, a"Dev F3/F5 (8-30)", FontStyle.NORMAL)

    // List box + rows, with the shared 10px GUI ScrollBar on the right.
    val lx: uword = px
    val ly: ubyte = py + 34
    val lw: uword = pw - 14
    val lh: ubyte = 84
    b.box(lx, ly, lw, lh, GuiBoxStyle.SUNKEN)
    if (freqErr != 0 && iecDirCount <= 1) {
        b.text(lx + 8, ly + 10, a"No directory / drive error", FontStyle.BOLD)
    } else {
        var row: ubyte = 0
        while (row < FREQ_VIS_ROWS) {
            val idx: ubyte = freqScroll + row
            if (idx >= iecDirCount) break
            val ry: ubyte = (ly + 4 + row * FREQ_ROW_H).toUbyte()
            val isSel: bool = idx == freqSel
            if (isSel) {
                b.fillRect(lx + 2, ry - 1, lw - 4, 9, GuiDrawMode.SET)
            }
            iecDirTable.readSlot(idx, freqRec, FREQ_STRIDE)
            var nlen: ubyte = freqRec[REC_NAME_LEN]
            nlen = freqDecodeUi(freqRec, nlen)
            if (freqRec[REC_KIND] == IecEntryKind.DIR && nlen < IEC_NAME_MAX) {
                freqRec[nlen] = a'/'
                nlen++
            }
            b.textBytes(lx + 5, ry, freqRec, 0, nlen, if (isSel) FontStyle.NORMAL | FontStyle.INVERT else FontStyle.NORMAL)
            row++
        }
    }
    b.scrollBar(px + pw - 10, ly, lh, iecDirCount, FREQ_VIS_ROWS, freqScroll)

    // Name row.
    val ny: ubyte = ly + lh + 4
    b.text(px + 4, ny + 3, a"Name:", FontStyle.BOLD)
    val nx: uword = px + 36
    val nw: uword = pw - 42
    b.box(nx, ny, nw, 13, GuiBoxStyle.SUNKEN)
    val maxVis: ubyte = 26
    val start: ubyte = if (freqNameLine.pos > maxVis) freqNameLine.pos - maxVis else 0
    var vlen: ubyte = freqNameLine.len - start
    if (vlen > maxVis) vlen = maxVis
    guiDrawEditableSlice(
        b, nx + 4, ny + 3, px + pw - 2,
        freqName, start, vlen, freqNameLine.pos, freqNameLine.mark,
        freqMode == FILE_REQ_SAVE && !freqPathEdit && !freqDevEdit
    )

    // Buttons.
    val by: ubyte = ny + 17
    val okW: uword = 48
    val okX: uword = px + pw - 98
    b.box(okX, by, okW, 14, GuiBoxStyle.RAISED)
    if (freqMode == FILE_REQ_SAVE) b.text(okX + 10, by + 4, a"Save", FontStyle.BOLD)
    else b.text(okX + 8, by + 4, a"Open", FontStyle.BOLD)
    val cnX: uword = px + pw - 46
    b.box(cnX, by, 42, 14, GuiBoxStyle.RAISED)
    b.text(cnX + 5, by + 4, a"Cancel", FontStyle.BOLD)
}

private noinline fun freqPathBeginEdit() {
    var i: ubyte = 0
    while (i < freqPathLen && i < FREQ_PATH_MAX) {
        freqEditBuf[i] = freqPath[i]
        i++
    }
    freqEditBuf[i] = 0
    freqEditLine.len = i
    freqEditLine.pos = i
    freqEditLine.mark = GUI_NO_MARK
    freqEditLine.dragging = false
    freqEditLine.maxLen = FREQ_PATH_MAX
    freqDevEdit = false
    freqPathEdit = true
}

private noinline fun freqPathKeyOvl(ev: GuiEvent^): ubyte {
    if (guiLineHandleKey(freqEditLine, freqEditBuf, ev)) return FILE_REQ_CHANGED
    val ch: ubyte = ev.keyChar()
    if (ch == GuiKey.ESC) {
        freqPathEdit = false
        freqEditLine.dragging = false
        return FILE_REQ_CHANGED
    }
    if (ch == GuiKey.RETURN) {
        freqBridgeSubmitPath()
        return FILE_REQ_CHANGED
    }
    return FILE_REQ_NONE
}

private noinline fun freqKeyOvl(cp: uword, mods: ubyte): ubyte {
    var keyEv: GuiEvent
    keyEv.type = GuiEventType.KEY_DOWN
    keyEv.winId = 0
    keyEv.x = 0
    keyEv.y = 0
    keyEv.mods = mods
    keyEv.param = cp
    val ch: ubyte = if (cp.hi == 0) cp.lo else 0
    if (freqPathEdit) return freqPathKeyOvl(keyEv)
    if (ch == GuiKey.F1) {
        freqPathBeginEdit()
        return FILE_REQ_CHANGED
    }
    if (freqDevEdit) {
        if (ch == GuiKey.ESC) {
            freqDevEdit = false
            return FILE_REQ_CHANGED
        }
        if (ch == GuiKey.RETURN) {
            if (freqDevDigits > 0 && freqDevVal >= FREQ_DEV_MIN && freqDevVal <= FREQ_DEV_MAX) {
                val d: ubyte = freqDevVal
                freqDevEdit = false
                if (guiIecDevValid == 0 || iecDeviceCount() == 0 || iecDevicePresent(d)) {
                    freqBridgeSetDevice(d)
                }
                return FILE_REQ_CHANGED
            }
            freqDevEdit = false
            return FILE_REQ_CHANGED
        }
        if (ch == GuiKey.BACKSPACE) {
            if (freqDevDigits == 2) {
                freqDevVal = (freqDevVal / 10).toUbyte()
                freqDevDigits = 1
            } else {
                freqDevDigits = 0
                freqDevVal = 0
            }
            return FILE_REQ_CHANGED
        }
        if (ch >= a'0' && ch <= a'9') {
            if (freqDevDigits == 0) {
                freqDevVal = (ch - a'0').toUbyte()
                freqDevDigits = 1
            } else if (freqDevDigits == 1) {
                freqDevVal = (freqDevVal * 10 + (ch - a'0')).toUbyte()
                freqDevDigits = 2
            }
            return FILE_REQ_CHANGED
        }
        return FILE_REQ_NONE
    }
    if (ch == GuiKey.ESC) {
        freqIsActive = false
        return FILE_REQ_CANCEL
    }
    if (ch == GuiKey.F3) {
        freqBridgeChangeDevice(false)
        return FILE_REQ_CHANGED
    }
    if (ch == GuiKey.F5) {
        freqBridgeChangeDevice(true)
        return FILE_REQ_CHANGED
    }
    if (ch == GuiKey.UP) {
        if (freqSel > 0) freqSel--
        freqEnsureSelVisible()
        return FILE_REQ_CHANGED
    }
    if (ch == GuiKey.DOWN) {
        if ((freqSel + 1).toUbyte() < iecDirCount) freqSel++
        freqEnsureSelVisible()
        return FILE_REQ_CHANGED
    }
    if (ch == GuiKey.HOME) {
        freqSel = 0
        freqEnsureSelVisible()
        return FILE_REQ_CHANGED
    }
    if (ch == GuiKey.F7) {
        if ((freqSel + FREQ_VIS_ROWS).toUbyte() < iecDirCount) freqSel = (freqSel + FREQ_VIS_ROWS).toUbyte()
        else if (iecDirCount > 0) freqSel = (iecDirCount - 1).toUbyte()
        freqEnsureSelVisible()
        return FILE_REQ_CHANGED
    }
    if (ch == GuiKey.RETURN) {
        return freqBridgeActivateSelected()
    }
    if (freqMode == FILE_REQ_SAVE && !freqDevEdit) {
        if (guiLineHandleKey(freqNameLine, freqName, keyEv)) {
            return FILE_REQ_CHANGED
        }
    }
    return FILE_REQ_NONE
}

@section(".ovl7")
private noinline fun freqMouseEvOvl(ev: GuiEvent^): ubyte {
    val px: uword = freqX
    val py: ubyte = freqY
    val pw: uword = freqW
    if (freqPathEdit) {
        var pstart: ubyte = 0
        if (freqEditLine.pos > FREQ_PATH_VIS) pstart = freqEditLine.pos - FREQ_PATH_VIS
        var pvis: ubyte = freqEditLine.len - pstart
        if (pvis > FREQ_PATH_VIS) pvis = FREQ_PATH_VIS
        if (guiLineHandleMouse(
                freqEditLine, freqEditBuf, ev,
                px + 3, px, py, pw, 13,
                pstart, pstart + pvis
            )
        ) {
            return FILE_REQ_CHANGED
        }
        if (ev.isMouseDown() && ev.y >= py + 17) {
            freqPathEdit = false
            freqEditLine.dragging = false
            return FILE_REQ_CHANGED
        }
        return FILE_REQ_NONE
    }
    if (freqMode == FILE_REQ_SAVE && !freqDevEdit) {
        val ny: ubyte = (py + 34 + 84 + 4).toUbyte()
        val nx: uword = px + 36
        val maxVis: ubyte = 26
        val nstart: ubyte = if (freqNameLine.pos > maxVis) freqNameLine.pos - maxVis else 0
        var nvlen: ubyte = freqNameLine.len - nstart
        if (nvlen > maxVis) nvlen = maxVis
        if (guiLineHandleMouse(
                freqNameLine, freqName, ev,
                nx + 4, nx, ny, pw - 36, 13,
                nstart, nstart + nvlen
            )
        ) {
            return FILE_REQ_CHANGED
        }
    }
    if (!ev.isMouseDown()) return FILE_REQ_NONE
    return freqMouseOvl(ev.x, ev.y)
}

@section(".ovl7")
private noinline fun freqMouseOvl(mx: uword, my: ubyte): ubyte {
    val px: uword = freqX
    val py: ubyte = freqY
    val pw: uword = freqW
    // Path / URL bar.
    if (my < py + 17) {
        if (!freqPathEdit) {
            if (mx < px + 15) {
                freqBridgeGoParent()
                return FILE_REQ_CHANGED
            }
            freqPathBeginEdit()
            return FILE_REQ_CHANGED
        }
        return FILE_REQ_NONE
    }
    if (freqPathEdit) {
        freqPathEdit = false
        return FILE_REQ_CHANGED
    }
    // Device controls.
    val dbx: uword = px + 28
    val dby: ubyte = py + 18
    if (my >= dby && my < dby + 13) {
        if (mx >= dbx && mx < dbx + 18) {
            freqDevEdit = true
            freqDevDigits = 0
            freqDevVal = 0
            return FILE_REQ_CHANGED
        }
        if (mx >= dbx + 20 && mx < dbx + 33) {
            freqDevEdit = false
            freqBridgeChangeDevice(false)
            return FILE_REQ_CHANGED
        }
        if (mx >= dbx + 34 && mx < dbx + 47) {
            freqDevEdit = false
            freqBridgeChangeDevice(true)
            return FILE_REQ_CHANGED
        }
    }
    // List box, scrollbar and buttons geometry.
    val lx: uword = px
    val ly: ubyte = py + 34
    val lw: uword = pw - 14
    val lh: ubyte = 84
    val sbx: uword = px + pw - 10
    val nextScr: ubyte = guiScrollBarClick(
        mx, my, sbx, ly, lh, iecDirCount, FREQ_VIS_ROWS, freqScroll
    )
    if (nextScr != freqScroll) {
        freqScroll = nextScr
        if (freqSel < freqScroll) {
            freqSel = freqScroll
        } else if (iecDirCount > 0 && freqSel >= (freqScroll + FREQ_VIS_ROWS).toUbyte()) {
            freqSel = (freqScroll + FREQ_VIS_ROWS - 1).toUbyte()
        }
        return FILE_REQ_CHANGED
    }
    // Buttons.
    val by: ubyte = (ly + lh + 21).toUbyte()
    if (my >= by && my < by + 14) {
        val okX: uword = px + pw - 98
        if (mx >= okX && mx < okX + 48) {
            return freqAccept()
        }
        val cnX: uword = px + pw - 46
        if (mx >= cnX && mx < cnX + 42) {
            freqIsActive = false
            return FILE_REQ_CANCEL
        }
    }
    // List rows.
    val listEnd: ubyte = (ly + 3 + FREQ_VIS_ROWS * FREQ_ROW_H).toUbyte()
    if (mx >= lx && mx < lx + lw && my >= (ly + 3).toUbyte() && my < listEnd) {
        var row: ubyte = ((my - (ly + 3)) / FREQ_ROW_H).toUbyte()
        val idx: ubyte = freqScroll + row
        if (idx < iecDirCount) {
            freqDevEdit = false
            val now: uword = sysTicks()
            if (idx == freqSel && idx == freqLastIdx && (now - freqLastTick) <= 32) {
                freqLastIdx = 0xff
                return freqBridgeActivateSelected()
            }
            freqSel = idx
            freqLastIdx = idx
            freqLastTick = now
            freqEnsureSelVisible()
            if (freqMode == FILE_REQ_OPEN || freqMode == FILE_REQ_SAVE) {
                if (iecDirTable.readSlot(idx, freqRec, FREQ_STRIDE) != 0) {
                    val kind: ubyte = freqRec[REC_KIND]
                    if (kind == IecEntryKind.PRG || kind == IecEntryKind.FILE) freqSetNameFromSelected()
                }
            }
            return FILE_REQ_CHANGED
        }
    }
    return FILE_REQ_NONE
}

@section(".ovl6")
private noinline fun freqBeginOvl(
    mode: ubyte,
    device: ubyte,
    nameBuf: ubyte[],
    nameLen: ubyte,
    x: uword,
    y: ubyte,
    w: uword,
    h: ubyte
) {
    freqMode = mode
    if (guiIecDevValid == 0) {
        iecScanDevices()
    }
    var dev: ubyte = freqClampDevice(device)
    if (iecDeviceCount() > 0 && !iecDevicePresent(dev)) {
        dev = iecDeviceAt(0)
    }
    freqDevice = dev
    freqX = x
    freqY = y
    freqW = w
    freqH = h
    freqIsActive = true
    freqDevEdit = false
    freqDevDigits = 0
    freqDevVal = 0
    freqErr = 0
    freqNameLine.len = 0
    freqNameLine.pos = 0
    freqNameLine.mark = GUI_NO_MARK
    freqNameLine.dragging = false
    freqNameLine.maxLen = FREQ_NAME_MAX
    freqName[0] = 0
    freqPathEdit = false
    freqEditLine.len = 0
    freqEditLine.pos = 0
    freqEditLine.mark = GUI_NO_MARK
    freqEditLine.dragging = false
    freqEditLine.maxLen = FREQ_PATH_MAX
    freqSetRootPath(freqDevice)
    if (mode == FILE_REQ_SAVE) {
        var i: ubyte = 0
        while (i < nameLen && i < FREQ_NAME_MAX) {
            freqName[i] = nameBuf[i]
            i++
        }
        freqNameLine.len = i
        freqNameLine.pos = i
        freqName[i] = 0
    }
    freqLoadDir(freqDevice)
}

// --- Resident overlay bridges (UI overlay -> core overlay) ---

noinline fun freqBridgeSetDevice(d: ubyte) {
    val prev: ubyte = procOvlEnter(FREQ_CORE_OVL)
    defer { procOvlLeave(prev) }
    freqOpenDevice(d)
}

noinline fun freqBridgeGoParent() {
    val prev: ubyte = procOvlEnter(FREQ_CORE_OVL)
    defer { procOvlLeave(prev) }
    freqGoParent()
}

noinline fun freqBridgeSubmitPath() {
    val prev: ubyte = procOvlEnter(FREQ_CORE_OVL)
    defer { procOvlLeave(prev) }
    freqSubmitManualPath()
}

noinline fun freqBridgeChangeDevice(up: bool) {
    val prev: ubyte = procOvlEnter(FREQ_CORE_OVL)
    defer { procOvlLeave(prev) }
    freqChangeDevice(up)
}

noinline fun freqBridgeActivateSelected(): ubyte {
    val prev: ubyte = procOvlEnter(FREQ_CORE_OVL)
    defer { procOvlLeave(prev) }
    return freqActivateSelected()
}

// --- Resident public API wrappers ---

noinline fun fileReqBegin(
    mode: ubyte,
    device: ubyte,
    nameBuf: ubyte[],
    nameLen: ubyte,
    x: uword,
    y: ubyte,
    w: uword,
    h: ubyte
) {
    val prev: ubyte = procOvlEnter(FREQ_CORE_OVL)
    defer { procOvlLeave(prev) }
    freqBeginOvl(mode, device, nameBuf, nameLen, x, y, w, h)
}

noinline fun fileReqActive(): bool {
    return freqIsActive
}

noinline fun fileReqMode(): ubyte {
    return freqMode
}

noinline fun fileReqDevice(): ubyte {
    return freqDevice
}

noinline fun fileReqCopyName(var dst: ubyte[], maxLen: ubyte): ubyte {
    var i: ubyte = 0
    while (i < freqNameLine.len && i < maxLen) {
        dst[i] = freqName[i]
        i++
    }
    if (i < maxLen) dst[i] = 0
    return i
}

noinline fun fileReqDraw(var b: DrawBatch^) {
    if (!freqIsActive) return
    val prev: ubyte = procOvlEnter(FREQ_UI_OVL)
    defer { procOvlLeave(prev) }
    freqDrawOvl(b)
}

noinline fun fileReqKey(cp: uword, mods: ubyte): ubyte {
    if (!freqIsActive) return FILE_REQ_NONE
    val prev: ubyte = procOvlEnter(FREQ_UI_OVL)
    defer { procOvlLeave(prev) }
    return freqKeyOvl(cp, mods)
}

noinline fun fileReqMouse(x: uword, y: ubyte): ubyte {
    if (!freqIsActive) return FILE_REQ_NONE
    val prev: ubyte = procOvlEnter(FREQ_UI_OVL)
    defer { procOvlLeave(prev) }
    return freqMouseOvl(x, y)
}

noinline fun fileReqMouseEvent(ev: GuiEvent^): ubyte {
    if (!freqIsActive) return FILE_REQ_NONE
    val prev: ubyte = procOvlEnter(FREQ_UI_OVL)
    defer { procOvlLeave(prev) }
    return freqMouseEvOvl(ev)
}

noinline fun fileReqEnd() {
    freqIsActive = false
    freqDevEdit = false
}
