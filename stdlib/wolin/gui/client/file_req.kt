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
// Code is split across `.ovl6` (shared directory core + requester device I/O)
// and `.ovl7` (UI input/rendering) to fit overlays; callers must leave both
// free. Compile `iec_dir.kt` into `.ovl6` for apps with this requester:
//   --file-section iec_dir.kt=.ovl6
// Directory entries are held in the app's private REU via `ReuSlotTable`
// (64 entries x 64 B). Link `reu.kt`, `reu_buf.kt`, `overlay.kt`, `batch.kt`,
// `widget.kt`, `controls.kt`, `iec_dir.kt`, then this file.

const val FILE_REQ_OPEN: ubyte = 0
const val FILE_REQ_SAVE: ubyte = 1

const val FILE_REQ_NONE: ubyte = 0
const val FILE_REQ_CHANGED: ubyte = 1
const val FILE_REQ_ACCEPT: ubyte = 2
const val FILE_REQ_CANCEL: ubyte = 3

private const val FREQ_CORE_OVL: ubyte = 6
private const val FREQ_UI_OVL: ubyte = 7
private const val FREQ_MAX_ENTRIES: ubyte = 64
private const val FREQ_STRIDE: ubyte = 64
private const val FREQ_VIS_ROWS: ubyte = 9
private const val FREQ_ROW_H: ubyte = 9
private const val FREQ_NAME_MAX: ubyte = 48
private const val FREQ_DEV_MIN: ubyte = 8
private const val FREQ_DEV_MAX: ubyte = 30

// Records use the shared `iec_dir.kt` layout (name 0..55, len@56, kind@57).
private const val REC_NAME_LEN: ubyte = IEC_REC_OFF_NAMELEN
private const val REC_KIND: ubyte = IEC_REC_OFF_KIND
private const val FREQ_STRIDE: ubyte = IEC_ENTRY_STRIDE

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
@section(".bss") private var freqNameLen: ubyte
@section(".bss") private var freqNamePos: ubyte
@section(".bss") private var freqDevEdit: bool
@section(".bss") private var freqDevDigits: ubyte
@section(".bss") private var freqDevVal: ubyte
@section(".bss") private var freqErr: ubyte
@section(".bss") private var freqLastTick: uword
@section(".bss") private var freqLastIdx: ubyte
@section(".bss") private var freqRec: ubyte[64]

// --- Overlay 6 core + Overlay 7 UI ---

@section(".ovl6")
private noinline fun freqClampDevice(d: ubyte): ubyte {
    if (d < FREQ_DEV_MIN || d > FREQ_DEV_MAX) return 8
    return d
}

@section(".ovl6")
private noinline fun freqLoadDir(dev: ubyte) {
    freqErr = 0
    freqSel = 0
    freqScroll = 0
    iecUtf8ProbedDev = 0
    val err: ubyte = iecDirLoad(dev, FREQ_MAX_ENTRIES, true)
    if (err != 0) {
        freqErr = 1
    }
}

@section(".ovl7")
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

@section(".ovl7")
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
    freqNameLen = n
    freqNamePos = n
    freqName[n] = 0
}

@section(".ovl6")
private noinline fun freqChangeDevice(up: bool) {
    var d: ubyte = freqDevice
    if (up) {
        if (d >= FREQ_DEV_MAX) d = FREQ_DEV_MIN else d++
    } else {
        if (d <= FREQ_DEV_MIN) d = FREQ_DEV_MAX else d--
    }
    freqDevice = d
    freqNameLen = 0
    freqNamePos = 0
    freqDevEdit = false
    freqLoadDir(d)
}

@section(".ovl6")
private noinline fun freqActivateSelected(): ubyte {
    if (freqSel >= iecDirCount) return FILE_REQ_NONE
    iecDirTable.readSlot(freqSel, freqRec, FREQ_STRIDE)
    val kind: ubyte = freqRec[REC_KIND]
    if (kind == IecEntryKind.PARENT) {
        val we: ubyte = iecCdParent(freqDevice)
        if (we == 0) {
            freqLoadDir(freqDevice)
        } else {
            freqErr = 3
        }
        return FILE_REQ_CHANGED
    }
    if (kind == IecEntryKind.DIR) {
        val n: ubyte = iecEntryNameToAscii(freqSel, freqName, FREQ_NAME_MAX)
        freqNameLen = n
        freqNamePos = n
        freqName[n] = 0
        val we: ubyte = iecCdEntry(freqDevice, freqSel)
        if (we == 0) {
            freqLoadDir(freqDevice)
        } else {
            freqErr = 3
        }
        return FILE_REQ_CHANGED
    }
    if (kind != IecEntryKind.PRG && kind != IecEntryKind.FILE) return FILE_REQ_NONE
    // File entry: accept in Open or Save (selected existing name).
    val n: ubyte = iecEntryNameToAscii(freqSel, freqName, FREQ_NAME_MAX)
    freqNameLen = n
    freqNamePos = n
    freqName[n] = 0
    if (n == 0) return FILE_REQ_NONE
    freqIsActive = false
    return FILE_REQ_ACCEPT
}

@section(".ovl7")
private noinline fun freqAccept(): ubyte {
    if (freqNameLen == 0) return FILE_REQ_NONE
    freqIsActive = false
    return FILE_REQ_ACCEPT
}

@section(".ovl7")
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
    // Panel background + raised border.
    b.fillRect(px, py, pw, ph, GuiDrawMode.CLEAR)
    b.box(px, py, pw, ph, GuiBoxStyle.RAISED)

    // Device row.
    b.text(px + 4, py + 4, a"Dev:", FontStyle.BOLD)
    val dbx: uword = px + 28
    val dby: ubyte = py + 2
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
    b.text(px + 82, py + 4, a"Dev F3/F5 (8-30)", FontStyle.NORMAL)

    // List box + rows.
    val lx: uword = px + 4
    val ly: ubyte = py + 19
    val lw: uword = pw - 8
    val lh: ubyte = 83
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
        if (iecDirCount > FREQ_VIS_ROWS) {
            val trackX: uword = lx + lw - 4
            val trackY: ubyte = ly + 3
            val trackH: ubyte = 77
            var thumbH: ubyte = (trackH.toUword() * FREQ_VIS_ROWS.toUword() / iecDirCount.toUword()).toUbyte()
            if (thumbH < 4) thumbH = 4
            var thumbY: ubyte = trackY
            if (iecDirCount > FREQ_VIS_ROWS) {
                val span: ubyte = trackH - thumbH
                thumbY = (trackY.toUword() + (span.toUword() * freqScroll.toUword() / (iecDirCount - FREQ_VIS_ROWS).toUword())).toUbyte()
            }
            b.fillRect(trackX, thumbY, 2, thumbH, GuiDrawMode.SET)
        }
    }

    // Name row.
    val ny: ubyte = py + 106
    b.text(px + 4, py + 109, a"Name:", FontStyle.BOLD)
    val nx: uword = px + 36
    val nw: uword = pw - 42
    b.box(nx, ny, nw, 13, GuiBoxStyle.SUNKEN)
    var vis: ubyte = 0
    val maxVis: ubyte = 26
    var start: ubyte = if (freqNamePos > maxVis) freqNamePos - maxVis else 0
    var vlen: ubyte = freqNameLen - start
    if (vlen > maxVis) vlen = maxVis
    var out: ubyte[32]
    var oi: ubyte = 0
    var j: ubyte = 0
    while (j < vlen) {
        if (start + j == freqNamePos && freqMode == FILE_REQ_SAVE) {
            out[oi] = a'_'
            oi++
        }
        out[oi] = freqName[start + j]
        oi++
        j++
    }
    if (freqNamePos >= (start + vlen).toUbyte() && freqMode == FILE_REQ_SAVE && oi < 30) {
        out[oi] = a'_'
        oi++
    }
    b.textBytes(nx + 4, ny + 3, out, 0, oi, FontStyle.NORMAL)

    // Buttons.
    val by: ubyte = py + 123
    val okW: uword = 48
    val okX: uword = px + pw - 98
    b.box(okX, by, okW, 14, GuiBoxStyle.RAISED)
    if (freqMode == FILE_REQ_SAVE) b.text(okX + 10, by + 4, a"Save", FontStyle.BOLD)
    else b.text(okX + 8, by + 4, a"Open", FontStyle.BOLD)
    val cnX: uword = px + pw - 46
    b.box(cnX, by, 42, 14, GuiBoxStyle.RAISED)
    b.text(cnX + 5, by + 4, a"Cancel", FontStyle.BOLD)
}

@section(".ovl7")
private noinline fun freqKeyOvl(cp: uword, mods: ubyte): ubyte {
    val ch: ubyte = if (cp.hi == 0) cp.lo else 0
    if (freqDevEdit) {
        if (ch == GuiKey.ESC) {
            freqDevEdit = false
            return FILE_REQ_CHANGED
        }
        if (ch == GuiKey.RETURN) {
            if (freqDevDigits > 0 && freqDevVal >= FREQ_DEV_MIN && freqDevVal <= FREQ_DEV_MAX) {
                val d: ubyte = freqDevVal
                freqDevEdit = false
                freqBridgeSetDevice(d)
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
    if (ch == GuiKey.F1) {
        if (freqSel > FREQ_VIS_ROWS) freqSel = (freqSel - FREQ_VIS_ROWS).toUbyte()
        else freqSel = 0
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
        if (ch == GuiKey.LEFT && freqNamePos > 0) {
            freqNamePos--
            return FILE_REQ_CHANGED
        }
        if (ch == GuiKey.RIGHT && freqNamePos < freqNameLen) {
            freqNamePos++
            return FILE_REQ_CHANGED
        }
        if (ch == GuiKey.HOME) {
            freqNamePos = 0
            return FILE_REQ_CHANGED
        }
        if (ch == GuiKey.BACKSPACE && freqNamePos > 0) {
            var i: ubyte = freqNamePos - 1
            while (i + 1 < freqNameLen) {
                freqName[i] = freqName[i + 1]
                i++
            }
            freqNameLen--
            freqNamePos--
            freqName[freqNameLen] = 0
            return FILE_REQ_CHANGED
        }
        if (ch >= 0x20 && ch <= 0x7e && freqNameLen < FREQ_NAME_MAX) {
            var i: ubyte = freqNameLen
            while (i > freqNamePos) {
                freqName[i] = freqName[i - 1]
                i--
            }
            freqName[freqNamePos] = ch
            freqNameLen++
            freqNamePos++
            freqName[freqNameLen] = 0
            return FILE_REQ_CHANGED
        }
    }
    return FILE_REQ_NONE
}

@section(".ovl7")
private noinline fun freqMouseOvl(mx: uword, my: ubyte): ubyte {
    val px: uword = freqX
    val py: ubyte = freqY
    val pw: uword = freqW
    // Device controls.
    val dbx: uword = px + 28
    val dby: ubyte = py + 2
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
    // Buttons.
    val by: ubyte = py + 123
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
    val lx: uword = px + 4
    val ly: ubyte = py + 19
    val lw: uword = pw - 8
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
    freqDevice = freqClampDevice(device)
    freqX = x
    freqY = y
    freqW = w
    freqH = h
    freqIsActive = true
    freqDevEdit = false
    freqDevDigits = 0
    freqDevVal = 0
    freqErr = 0
    freqNameLen = 0
    freqNamePos = 0
    freqName[0] = 0
    if (mode == FILE_REQ_SAVE) {
        var i: ubyte = 0
        while (i < nameLen && i < FREQ_NAME_MAX) {
            freqName[i] = nameBuf[i]
            i++
        }
        freqNameLen = i
        freqNamePos = i
        freqName[i] = 0
    }
    freqLoadDir(freqDevice)
}

// --- Resident overlay bridges (UI overlay -> core overlay) ---

noinline fun freqBridgeSetDevice(d: ubyte) {
    val prev: ubyte = procOvlEnter(FREQ_CORE_OVL)
    defer { procOvlLeave(prev) }
    freqDevice = freqClampDevice(d)
    freqNameLen = 0
    freqNamePos = 0
    freqDevEdit = false
    freqLoadDir(freqDevice)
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
    while (i < freqNameLen && i < maxLen) {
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

noinline fun fileReqEnd() {
    freqIsActive = false
    freqDevEdit = false
}
