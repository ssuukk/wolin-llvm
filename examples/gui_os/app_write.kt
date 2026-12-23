// examples/gui_os/app_write.kt - Classic MacWrite-style Word Processor (.wproc)
//
// Features:
//   - Proportional word-wrapping document editor (`text_doc.kt` + `reu_buf.kt`:
//     12 KiB text + 12 KiB attributes + 2 KiB clipboard in the process's own REU bank!)
//   - Inline styles: Bold, Underline, Monospace (toolbar buttons, Format menu, Ctrl+B/U/M)
//   - Per-paragraph alignment: Left, Center, Right (toolbar buttons & Format menu)
//   - Click-to-place I-beam cursor, keyboard navigation (Arrows, Home, F1/F3 Page Up/Dn)
//   - Selection / Mark mode (Edit -> Mark / F7 / Shift+Click) with Cut, Copy, Paste
//   - Case-insensitive Find (Ctrl+F / F5 Find Next)
//   - Real no-KERNAL IEC / Meatloaf SEQ file Open & Save (auto plain text or WD1 rich format)
//   - Live status bar with Line, Column, Word count, and Character count

package demo.app_write

import wolin.gui.*
import wolin.os.*

// Window geometry: 32 x 22 cells -> 256 x 160 px client area (leaves right desktop icons visible)
private const val WIN_COL: ubyte = 2
private const val WIN_ROW: ubyte = 2
private const val WIN_W_COLS: ubyte = 32
private const val WIN_H_ROWS: ubyte = 22
private const val WIN_W_PX: uword = 256

// Document viewport geometry
private const val VIEW_X: uword = 6
private const val VIEW_Y: ubyte = 18
private const val VIEW_W: ubyte = 236
private const val LINE_H: ubyte = 10
private const val VISIBLE_LINES: ubyte = 13
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()

// Right-hand scrollbar geometry (right edge shares window's automatic 1px border at x=255)
private const val SB_X: uword = 246
private const val SB_Y: ubyte = 15
private const val SB_H: ubyte = 133

// Top toolbar button X positions (width = 15 px, y = 1..13)
private const val BTN_W: uword = 15
private const val BTN_BOLD_X: uword = 4
private const val BTN_UL_X: uword = 20
private const val BTN_MONO_X: uword = 36
private const val BTN_LEFT_X: uword = 58
private const val BTN_CTR_X: uword = 74
private const val BTN_RIGHT_X: uword = 90
private const val FNAME_BOX_X: uword = 110
private const val FNAME_BOX_W: uword = 142
private const val PROMPT_VIS_CHARS: ubyte = 21

// Inline top-bar prompt mode (Find only; Open/Save use the modal requester)
private const val PROMPT_NONE: ubyte = 0
private const val PROMPT_FIND: ubyte = 1
private const val REQ_PANEL_X: uword = 10
private const val REQ_PANEL_Y: ubyte = 8
private const val REQ_PANEL_W: uword = 236
private const val REQ_PANEL_H: ubyte = 144

private const val FNAME_MAX: ubyte = 40
private const val FIND_MAX: ubyte = 30

private const val POW10: uword[5] = [10000, 1000, 100, 10, 1]

// Wire-format menu bar blob (174 B, stored in process REU .reu_rodata!):
//   File   : 1 New, 2 Open..., 3 Save, 4 Save As..., 5 Close
//   Edit   : 10 Mark, 11 Cut, 12 Copy, 13 Paste, 14 Find..., 15 Select All
//   Format : 20 Bold, 21 Underline, 22 Mono, 23 Plain, 24 Align Left, 25 Align Center, 26 Align Right
@section(".reu_rodata")
private const val WRITE_MENU_BLOB: ubyte[174] = [
    3,
    4, 0x46,0x69,0x6c,0x65, 5,                                          // "File" (5)
      1, 3,  0x4e,0x65,0x77,                                            //   1: New
      2, 7,  0x4f,0x70,0x65,0x6e,0x2e,0x2e,0x2e,                        //   2: Open...
      3, 4,  0x53,0x61,0x76,0x65,                                       //   3: Save
      4, 10, 0x53,0x61,0x76,0x65,0x20,0x41,0x73,0x2e,0x2e,0x2e,         //   4: Save As...
      5, 5,  0x43,0x6c,0x6f,0x73,0x65,                                  //   5: Close
    4, 0x45,0x64,0x69,0x74, 6,                                          // "Edit" (6)
      10, 4,  0x4d,0x61,0x72,0x6b,                                      //  10: Mark
      11, 3,  0x43,0x75,0x74,                                           //  11: Cut
      12, 4,  0x43,0x6f,0x70,0x79,                                      //  12: Copy
      13, 5,  0x50,0x61,0x73,0x74,0x65,                                 //  13: Paste
      14, 7,  0x46,0x69,0x6e,0x64,0x2e,0x2e,0x2e,                       //  14: Find...
      15, 10, 0x53,0x65,0x6c,0x65,0x63,0x74,0x20,0x41,0x6c,0x6c,        //  15: Select All
    6, 0x46,0x6f,0x72,0x6d,0x61,0x74, 7,                                // "Format" (7)
      20, 4,  0x42,0x6f,0x6c,0x64,                                      //  20: Bold
      21, 9,  0x55,0x6e,0x64,0x65,0x72,0x6c,0x69,0x6e,0x65,             //  21: Underline
      22, 4,  0x4d,0x6f,0x6e,0x6f,                                      //  22: Mono
      23, 5,  0x50,0x6c,0x61,0x69,0x6e,                                 //  23: Plain
      24, 10, 0x41,0x6c,0x69,0x67,0x6e,0x20,0x4c,0x65,0x66,0x74,        //  24: Align Left
      25, 12, 0x41,0x6c,0x69,0x67,0x6e,0x20,0x43,0x65,0x6e,0x74,0x65,0x72, // 25: Align Center
      26, 11, 0x41,0x6c,0x69,0x67,0x6e,0x20,0x52,0x69,0x67,0x68,0x74    //  26: Align Right
]

// --- App state (.bss) ---

var win = GuiWindow()
var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 40)

@section(".bss") var iecDevice: ubyte = 0
@section(".bss") var iecUtf8Probed: bool = false
@section(".bss") var iecUtf8Mode: bool = false

@section(".bss") var scrollPos: ubyte = 0
@section(".bss") var desiredPx: ubyte = 0
@section(".bss") var hasDesiredPx: bool = false

@section(".bss") var fnameBuf: ubyte[48]
@section(".bss") var fnameLen: ubyte = 0
@section(".bss") var hasSavedName: bool = false

@section(".bss") var promptMode: ubyte = 0
@section(".bss") var promptBuf: ubyte[48]
@section(".bss") var promptLen: ubyte = 0
@section(".bss") var promptPos: ubyte = 0

@section(".bss") var findBuf: ubyte[32]
@section(".bss") var findLen: ubyte = 0

@section(".bss") var showStatusMsg: bool = false

@section(".bss") var runBuf: ubyte[64]
@section(".bss") var ioBuf: ubyte[64]

// Active text-run state for `flushRun()` (avoids 6502 register spills)
@section(".bss") private var runX: uword = 0
@section(".bss") private var runY: ubyte = 0
@section(".bss") private var runW: uword = 0
@section(".bss") private var runLen: ubyte = 0
@section(".bss") private var runStyle: ubyte = 0
@section(".bss") private var runUl: bool = false
@section(".bss") private var runSel: bool = false

// --- Compact string & number helpers (no 16-bit division!) ---

private noinline fun appendBufStr(var dst: ubyte[], start: ubyte, s: string, maxLen: ubyte): ubyte {
    var p: ubyte = start
    var i: ubyte = 0
    while (p < maxLen && s[i] != 0) {
        dst[p] = s[i]
        p++; i++
    }
    dst[p] = 0
    return p
}

private inline fun setBufStr(var dst: ubyte[], s: string, maxLen: ubyte): ubyte {
    return appendBufStr(dst, 0, s, maxLen)
}

private noinline fun appendBufDec(var dst: ubyte[], start: ubyte, value: uword, maxLen: ubyte): ubyte {
    var p: ubyte = start
    var v: uword = value
    var started: bool = false
    var i: ubyte = 0
    while (i < 5 && p < maxLen) {
        val d: uword = POW10[i]
        var digit: ubyte = 0
        while (v >= d) {
            v = v - d
            digit++
        }
        if (digit != 0 || started || i == 4) {
            dst[p] = a'0' + digit
            p++
            started = true
        }
        i++
    }
    dst[p] = 0
    return p
}

private noinline fun setStatusMsg(s: string) {
    sb.len = setBufStr(sb.buf, s, 46)
    showStatusMsg = true
}

private noinline fun setStatusCount(prefix: string, n: uword, suffix: string) {
    var p: ubyte = setBufStr(sb.buf, prefix, 46)
    p = appendBufDec(sb.buf, p, n, 46)
    sb.len = appendBufStr(sb.buf, p, suffix, 46)
    showStatusMsg = true
}

private noinline fun setActiveFilename(nameBuf: ubyte[], nameLen: ubyte) {
    var k: ubyte = 0
    while (k < nameLen && k < FNAME_MAX) {
        fnameBuf[k] = nameBuf[k]
        k++
    }
    fnameBuf[k] = 0
    fnameLen = k
    hasSavedName = true
}

private noinline fun showIoBufError(stLen: ubyte) {
    var sp: ubyte = 0
    while (sp < stLen && sp < 44) {
        sb.buf[sp] = ioBuf[sp]
        sp++
    }
    sb.buf[sp] = 0
    sb.len = sp
    showStatusMsg = true
}

private noinline fun clearStatusMsg() {
    showStatusMsg = false
}

private noinline fun drawStr(var b: DrawBatch^, x: uword, y: ubyte, s: string, style: ubyte) {
    val n: ubyte = setBufStr(runBuf, s, 60)
    b.textBytes(x, y, runBuf, 0, n, style)
}

private noinline fun ensureCursorVisible() {
    val curLine: ubyte = tdocCursorLine()
    if (tdocLineCount <= VISIBLE_LINES) {
        scrollPos = 0
        return
    }
    val maxS: ubyte = tdocLineCount - VISIBLE_LINES
    if (scrollPos > maxS) scrollPos = maxS
    if (curLine < scrollPos) {
        scrollPos = curLine
    } else if (curLine >= scrollPos + VISIBLE_LINES) {
        scrollPos = curLine - VISIBLE_LINES + 1
    }
}

// --- IEC / Meatloaf file I/O (1541-safe UTF-8 probe, SEQ read/write — Overlay 0) ---

private const val OVL_IO: ubyte = 0
private const val OVL_CMD: ubyte = 1
private const val OVL_DRAW: ubyte = 2

@section(".ovl0")
private fun asciiToPetscii(c: ubyte): ubyte {
    if (c >= 0x61 && c <= 0x7a) return c - 0x20
    if (c >= 0x41 && c <= 0x5a) return c + 0x80
    return c
}

@section(".ovl0")
private fun iecWriteCh15Str(s: string): ubyte {
    sysGuiBatchLock()
    var i: ubyte = 0
    while (s[i] != 0 && i < 16) {
        guiSysBatchBuf[i.toUword()] = s[i]
        i++
    }
    val err: ubyte = guiIecOpWrite(iecDevice, 15, i)
    sysGuiBatchUnlock()
    return err
}

@section(".ovl0")
private fun iecReadCh15Status(): ubyte {
    sysGuiBatchLock()
    val r: uword = guiIecOpRead(iecDevice, 15, 48)
    val n: ubyte = r.lo
    var i: ubyte = 0
    while (i < n && i < 46) {
        val b: ubyte = guiSysBatchBuf[i.toUword()]
        if (b == 0x0d || b == 0x0a) break
        var ch: ubyte = a' '
        if (b >= 0xc1 && b <= 0xda) ch = b - 0x80
        else if (b >= 0x20 && b <= 0x7e) ch = b
        ioBuf[i] = ch
        i++
    }
    ioBuf[i] = 0
    sysGuiBatchUnlock()
    return i
}

@section(".ovl0")
private fun probeMeatloafUtf8() {
    if (iecUtf8Probed) return
    iecUtf8Probed = true
    iecUtf8Mode = false
    if (iecWriteCh15Str(a"X?") != 0) return
    val n: ubyte = iecReadCh15Status()
    if (n < 3 || ioBuf[0] != a'0' || ioBuf[1] != a'9') return
    if (iecWriteCh15Str(a"UTF8:1") != 0) return
    val n2: ubyte = iecReadCh15Status()
    if (n2 >= 2 && ioBuf[0] == a'0' && ioBuf[1] == a'0') {
        iecUtf8Mode = true
    }
}

@section(".ovl0")
private fun stageFilename(nameBuf: ubyte[], nameLen: ubyte, suffix: string): ubyte {
    var p: ubyte = 0
    var i: ubyte = 0
    while (i < nameLen && p < 60) {
        val c: ubyte = nameBuf[i]
        guiSysBatchBuf[p.toUword()] = if (iecUtf8Mode) c else asciiToPetscii(c)
        p++; i++
    }
    var j: ubyte = 0
    while (suffix[j] != 0 && p < 68) {
        guiSysBatchBuf[p.toUword()] = suffix[j]
        p++; j++
    }
    return p
}

@section(".ovl0")
private fun doOpenFileOvl(nameBuf: ubyte[], nameLen: ubyte) {
    if (nameLen == 0) return
    setStatusMsg(a"Opening...")
    redraw()
    probeMeatloafUtf8()

    // Try "<name>,S,R" first (standard 1541/SD2IEC/Meatloaf SEQ read)
    sysGuiBatchLock()
    val openLen: ubyte = stageFilename(nameBuf, nameLen, a",S,R")
    val openErr: ubyte = guiIecOpOpen(iecDevice, 2, openLen)
    sysGuiBatchUnlock()
    if (openErr != 0) {
        setStatusMsg(a"IEC open error")
        redraw()
        return
    }

    tdocLoadBegin()
    var totalRead: uword = 0
    var err: ubyte = 0
    while (true) {
        sysGuiBatchLock()
        val r: uword = guiIecOpRead(iecDevice, 2, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi
        var i: ubyte = 0
        while (i < got) {
            ioBuf[i] = guiSysBatchBuf[i.toUword()]
            i++
        }
        sysGuiBatchUnlock()

        err = hi ushr 4
        val eof: bool = (hi & 1) != 0
        if (got > 0) {
            tdocLoadFeedChunk(ioBuf, got)
            totalRead = totalRead + got.toUword()
        }
        if (err != 0 || eof || got == 0) break
    }
    guiIecOpClose(iecDevice, 2)

    val stLen: ubyte = iecReadCh15Status()
    if (totalRead == 0 && stLen >= 2 && !(ioBuf[0] == a'0' && ioBuf[1] == a'0')) {
        tdocLoadFinish()
        scrollPos = 0
        showIoBufError(stLen)
        redraw()
        return
    }

    tdocLoadFinish()
    scrollPos = 0
    hasDesiredPx = false
    setActiveFilename(nameBuf, nameLen)
    setStatusCount(a"Opened (", tdocLen, a" B)")
    redraw()
}

@section(".ovl0")
private fun doSaveFileOvl(nameBuf: ubyte[], nameLen: ubyte) {
    if (nameLen == 0) return
    setStatusMsg(a"Saving...")
    redraw()
    probeMeatloafUtf8()

    // Scratch any existing file first (`S:<name>`) — avoids 1541 `@0:` save-replace bugs.
    sysGuiBatchLock()
    guiSysBatchBuf[0] = 0x53 // 'S'
    guiSysBatchBuf[1] = 0x3a // ':'
    var k: ubyte = 0
    while (k < nameLen && k < 60) {
        val c: ubyte = nameBuf[k]
        guiSysBatchBuf[(2 + k).toUword()] = if (iecUtf8Mode) c else asciiToPetscii(c)
        k++
    }
    guiIecOpWrite(iecDevice, 15, 2 + k)
    sysGuiBatchUnlock()
    iecReadCh15Status()

    // Open SEQ file for writing: "<name>,S,W"
    sysGuiBatchLock()
    val openLen: ubyte = stageFilename(nameBuf, nameLen, a",S,W")
    val openErr: ubyte = guiIecOpOpen(iecDevice, 2, openLen)
    sysGuiBatchUnlock()
    if (openErr != 0) {
        setStatusMsg(a"IEC save open error")
        redraw()
        return
    }

    tdocSaveBegin()
    var totalOut: uword = 0
    var writeErr: ubyte = 0
    while (true) {
        val n: ubyte = tdocSaveReadChunk(ioBuf, 64)
        if (n == 0) break
        sysGuiBatchLock()
        var i: ubyte = 0
        while (i < n) {
            guiSysBatchBuf[i.toUword()] = ioBuf[i]
            i++
        }
        writeErr = guiIecOpWrite(iecDevice, 2, n)
        sysGuiBatchUnlock()
        if (writeErr != 0) break
        totalOut = totalOut + n.toUword()
    }
    guiIecOpClose(iecDevice, 2)

    val stLen: ubyte = iecReadCh15Status()
    if (writeErr != 0) {
        setStatusMsg(a"IEC write error")
        redraw()
        return
    }
    if (stLen >= 2 && !(ioBuf[0] == a'0' && ioBuf[1] == a'0')) {
        showIoBufError(stLen)
        redraw()
        return
    }

    setActiveFilename(nameBuf, nameLen)
    tdocModified = false
    setStatusCount(a"Saved (", totalOut, a" B)")
    redraw()
}

private noinline fun doOpenFile(nameBuf: ubyte[], nameLen: ubyte) {
    val prev: ubyte = procOvlEnter(OVL_IO)
    defer { procOvlLeave(prev) }
    doOpenFileOvl(nameBuf, nameLen)
}

private noinline fun doSaveFile(nameBuf: ubyte[], nameLen: ubyte) {
    val prev: ubyte = procOvlEnter(OVL_IO)
    defer { procOvlLeave(prev) }
    doSaveFileOvl(nameBuf, nameLen)
}

// --- Modal IEC file requester (library in ovl6/ovl7) ---

private noinline fun beginFileReq(mode: ubyte) {
    promptMode = PROMPT_NONE
    clearStatusMsg()
    fileReqBegin(
        mode, iecDevice, fnameBuf, fnameLen,
        REQ_PANEL_X, REQ_PANEL_Y, REQ_PANEL_W, REQ_PANEL_H
    )
    redraw()
}

private noinline fun finishFileReq(res: ubyte) {
    if (res == FILE_REQ_ACCEPT) {
        val dev: ubyte = fileReqDevice()
        if (dev != iecDevice) {
            iecDevice = dev
            iecUtf8Probed = false
            iecUtf8Mode = false
        }
        val mode: ubyte = fileReqMode()
        val n: ubyte = fileReqCopyName(promptBuf, FNAME_MAX)
        fileReqEnd()
        if (n > 0) {
            if (mode == FILE_REQ_OPEN) doOpenFile(promptBuf, n)
            else doSaveFile(promptBuf, n)
        } else {
            redraw()
        }
    } else if (res == FILE_REQ_CANCEL) {
        fileReqEnd()
        clearStatusMsg()
        redraw()
    } else if (res == FILE_REQ_CHANGED) {
        redraw()
    }
}

private noinline fun handleFileReqKey(cp: uword, mods: ubyte) {
    finishFileReq(fileReqKey(cp, mods))
}

private noinline fun handleFileReqMouse(mx: uword, my: ubyte) {
    finishFileReq(fileReqMouse(mx, my))
}

// --- Rendering (Overlay 2: stays cached in $B000 while typing/scrolling!) ---

@section(".ovl2")
private fun drawToggleBtn(var b: DrawBatch^, x: uword, label: string, active: bool) {
    if (active) {
        b.fillRect(x, 1, BTN_W, 13, GuiDrawMode.SET)
        drawStr(b, x + 5, 4, label, FontStyle.BOLD | FontStyle.INVERT)
    } else {
        b.box(x, 1, BTN_W, 13, GuiBoxStyle.RAISED)
        drawStr(b, x + 5, 4, label, FontStyle.BOLD)
    }
}

@section(".ovl2")
private fun drawToolbar(var b: DrawBatch^) {
    b.line(1, 15, WIN_W_PX - 2, 15, GuiDrawMode.SET)

    drawToggleBtn(b, BTN_BOLD_X, a"B", (tdocCurStyle & TDOC_BOLD) != 0)
    drawToggleBtn(b, BTN_UL_X, a"U", (tdocCurStyle & TDOC_UNDERLINE) != 0)
    drawToggleBtn(b, BTN_MONO_X, a"M", (tdocCurStyle & TDOC_MONO) != 0)

    b.line(54, 2, 54, 13, GuiDrawMode.SET)

    drawToggleBtn(b, BTN_LEFT_X, a"L", tdocCurAlign == TDOC_ALIGN_LEFT)
    drawToggleBtn(b, BTN_CTR_X, a"C", tdocCurAlign == TDOC_ALIGN_CENTER)
    drawToggleBtn(b, BTN_RIGHT_X, a"R", tdocCurAlign == TDOC_ALIGN_RIGHT)

    if (promptMode != PROMPT_NONE) {
        b.box(FNAME_BOX_X, 1, FNAME_BOX_W, 13, GuiBoxStyle.SUNKEN)
        var p: ubyte = setBufStr(runBuf, a"F:", 60)
        var start: ubyte = if (promptPos > PROMPT_VIS_CHARS) promptPos - PROMPT_VIS_CHARS else 0
        var visLen: ubyte = promptLen - start
        if (visLen > PROMPT_VIS_CHARS) visLen = PROMPT_VIS_CHARS
        var i: ubyte = 0
        while (i < visLen && p < 60) {
            if (start + i == promptPos) { runBuf[p] = a'_'; p++ }
            runBuf[p] = promptBuf[start + i]
            p++; i++
        }
        if (promptPos >= start + visLen && p < 62) { runBuf[p] = a'_'; p++ }
        b.textBytes(FNAME_BOX_X + 3, 4, runBuf, 0, p, FontStyle.NORMAL)
    } else {
        b.box(FNAME_BOX_X, 1, FNAME_BOX_W, 13, GuiBoxStyle.SINGLE)
        var p: ubyte = 0
        var maxName: ubyte = if (fnameLen > 20) 20 else fnameLen
        while (p < maxName) {
            runBuf[p] = fnameBuf[p]
            p++
        }
        if (tdocModified && p < 22) {
            runBuf[p] = a' '; p++
            runBuf[p] = a'*'; p++
        }
        b.textBytes(FNAME_BOX_X + 4, 4, runBuf, 0, p, FontStyle.NORMAL)
    }
}

@section(".ovl2")
private fun flushRun(var b: DrawBatch^) {
    if (runLen == 0) return
    var st: ubyte = runStyle
    if (runSel) {
        b.fillRect(runX, runY, runW, 9, GuiDrawMode.SET)
        st = st | FontStyle.INVERT
    }
    b.textBytes(runX, runY, runBuf, 0, runLen, st)
    if (runUl && runW > 1) {
        val ulMode: ubyte = if (runSel) GuiDrawMode.CLEAR else GuiDrawMode.SET
        b.line(runX, runY + 7, runX + runW - 1, runY + 7, ulMode)
    }
    runX = runX + runW
    runLen = 0
    runW = 0
}

@section(".ovl2")
private fun drawDocLine(
    var b: DrawBatch^,
    idx: ubyte,
    ry: ubyte,
    curLine: ubyte,
    hasSel: bool,
    selS: uword,
    selE: uword
) {
    val start: uword = tdocLineStartAt(idx)
    val len: ubyte = tdocLineLenAt(idx)
    val end: uword = start + len.toUword()

    runX = VIEW_X + tdocLineOffsetX(idx).toUword()
    runY = ry
    runW = 0
    runLen = 0
    runStyle = FontStyle.NORMAL
    runUl = false
    runSel = false

    var p: uword = start
    while (p < end) {
        val ch: ubyte = tdocCharAt(p)
        val at: ubyte = tdocAttrAt(p)
        val nextStyle: ubyte = tdocFontStyle(at)
        val nextUl: bool = (at & TDOC_UNDERLINE) != 0
        val nextSel: bool = hasSel && p >= selS && p < selE
        val step: ubyte = tdocUtf8Step(ch)
        if (runLen > 0 &&
            (nextStyle != runStyle || nextUl != runUl || nextSel != runSel || runLen + step > 60)
        ) {
            flushRun(b)
        }
        runStyle = nextStyle
        runUl = nextUl
        runSel = nextSel
        val cw: ubyte = tdocCharAdvance(ch, at)
        var k: ubyte = 0
        while (k < step && p < end) {
            runBuf[runLen] = tdocCharAt(p)
            runLen++
            p++
            k++
        }
        runW = runW + cw.toUword()
    }
    flushRun(b)

    // Draw vertical 1px I-beam caret on the cursor's visual line.
    if (idx == curLine && promptMode == PROMPT_NONE && !hasSel) {
        var cx: uword = VIEW_X + tdocCursorPxX(idx).toUword()
        if (cx >= SB_X - 1) cx = SB_X - 2
        val cy0: ubyte = if (ry > 0) ry - 1 else 0
        b.line(cx, cy0, cx, ry + 8, GuiDrawMode.INVERT)
    }
}

@section(".ovl2")
private fun drawStatusBar(var b: DrawBatch^, curLine: ubyte) {
    if (!showStatusMsg) {
        val col: uword = (tdocCursor - tdocLineStartAt(curLine)) + 1
        val words: uword = tdocWordCount()
        var p: ubyte = setBufStr(sb.buf, a"Ln ", 46)
        p = appendBufDec(sb.buf, p, (curLine + 1).toUword(), 46)
        p = appendBufStr(sb.buf, p, a" Col ", 46)
        p = appendBufDec(sb.buf, p, col, 46)
        p = appendBufStr(sb.buf, p, a"  W:", 46)
        p = appendBufDec(sb.buf, p, words, 46)
        p = appendBufStr(sb.buf, p, a" Ch:", 46)
        p = appendBufDec(sb.buf, p, tdocLen, 46)
        if (tdocMark != TDOC_NONE) {
            p = appendBufStr(sb.buf, p, a" [SEL]", 46)
        }
        sb.len = p
    }
    sb.draw(b)
}

@section(".ovl2")
private fun redrawOvl() {
    val curLine: ubyte = tdocCursorLine()
    val hasSel: bool = tdocHasSelection()
    val selS: uword = tdocSelStart()
    val selE: uword = tdocSelEnd()

    win.draw {
        clear(win.fgBg)
        drawToolbar(this)
        var vis: ubyte = 0
        while (vis < VISIBLE_LINES) {
            val idx: ubyte = scrollPos + vis
            if (idx >= tdocLineCount) break
            drawDocLine(this, idx, VIEW_Y + (vis * LINE_H), curLine, hasSel, selS, selE)
            vis++
        }
        scrollBar(SB_X, SB_Y, SB_H, tdocLineCount, VISIBLE_LINES, scrollPos)
        drawStatusBar(this, curLine)
        if (fileReqActive()) fileReqDraw(this)
    }
}

private noinline fun redraw() {
    val prev: ubyte = procOvlEnter(OVL_DRAW)
    defer { procOvlLeave(prev) }
    redrawOvl()
}

// --- Inline Prompt Handling & Menu/Clipboard Actions (Overlay 1) ---

@section(".ovl1")
private fun beginPromptOvl() {
    promptMode = PROMPT_FIND
    var i: ubyte = 0
    while (i < findLen && i < FIND_MAX) {
        promptBuf[i] = findBuf[i]
        i++
    }
    setStatusMsg(a"Find text: Return=Go, Esc=Cancel")
    promptBuf[i] = 0
    promptLen = i
    promptPos = i
    redraw()
}

@section(".ovl1")
private fun submitPromptOvl() {
    promptMode = PROMPT_NONE
    if (promptLen == 0) {
        clearStatusMsg()
        redraw()
        return
    }
    var i: ubyte = 0
    while (i < promptLen && i < FIND_MAX) {
        findBuf[i] = promptBuf[i]
        i++
    }
    findBuf[i] = 0
    findLen = i
    if (tdocFindNext(findBuf, findLen)) {
        ensureCursorVisible()
        setStatusMsg(a"Found (F5=Next)")
    } else {
        setStatusMsg(a"Not found")
    }
    redraw()
}

@section(".ovl1")
private fun handlePromptKeyOvl(cp: uword): bool {
    val ch: ubyte = if (cp.hi == 0) cp.lo else 0
    if (ch == GuiKey.ESC) {
        promptMode = PROMPT_NONE
        clearStatusMsg()
        return true
    }
    if (ch == GuiKey.RETURN) {
        submitPromptOvl()
        return false
    }
    if (ch == GuiKey.LEFT && promptPos > 0) {
        promptPos--
        return true
    }
    if (ch == GuiKey.RIGHT && promptPos < promptLen) {
        promptPos++
        return true
    }
    if (ch == GuiKey.HOME) {
        promptPos = 0
        return true
    }
    if (ch == GuiKey.BACKSPACE && promptPos > 0) {
        var i: ubyte = promptPos - 1
        while (i + 1 < promptLen) {
            promptBuf[i] = promptBuf[i + 1]
            i++
        }
        promptLen--
        promptPos--
        promptBuf[promptLen] = 0
        return true
    }
    val maxCap: ubyte = FIND_MAX
    if (ch >= 0x20 && ch <= 0x7e && promptLen < maxCap) {
        var i: ubyte = promptLen
        while (i > promptPos) {
            promptBuf[i] = promptBuf[i - 1]
            i--
        }
        promptBuf[promptPos] = ch
        promptLen++
        promptPos++
        promptBuf[promptLen] = 0
        return true
    }
    return false
}

@section(".ovl1")
private fun actionNewOvl() {
    promptMode = PROMPT_NONE
    tdocClear(VIEW_W)
    fnameLen = setBufStr(fnameBuf, a"untitled.txt", FNAME_MAX)
    hasSavedName = false
    scrollPos = 0
    hasDesiredPx = false
    setStatusMsg(a"New document")
    redraw()
}

@section(".ovl1")
private fun actionSaveOvl() {
    if (hasSavedName && fnameLen > 0) {
        doSaveFile(fnameBuf, fnameLen)
    } else {
        beginFileReq(FILE_REQ_SAVE)
    }
}

@section(".ovl1")
private fun actionCopyOvl() {
    setStatusCount(a"Copied ", tdocCopy(), a" chars")
    redraw()
}

@section(".ovl1")
private fun actionCutOvl() {
    val n: uword = tdocCut()
    ensureCursorVisible()
    hasDesiredPx = false
    setStatusCount(a"Cut ", n, a" chars")
    redraw()
}

@section(".ovl1")
private fun actionPasteOvl() {
    val n: uword = tdocPaste()
    ensureCursorVisible()
    hasDesiredPx = false
    if (n > 0) setStatusCount(a"Pasted ", n, a" chars")
    else setStatusMsg(a"Clipboard empty")
    redraw()
}

@section(".ovl1")
private fun actionFindNextOvl() {
    if (findLen == 0) {
        beginPromptOvl()
        return
    }
    if (tdocFindNext(findBuf, findLen)) {
        ensureCursorVisible()
        setStatusMsg(a"Found (F5=Next)")
    } else {
        setStatusMsg(a"Not found")
    }
    redraw()
}

@section(".ovl1")
private fun handleMenuOvl(id: ubyte) {
    clearStatusMsg()
    if (id == 1) { actionNewOvl(); return }
    if (id == 2) { beginFileReq(FILE_REQ_OPEN); return }
    if (id == 3) { actionSaveOvl(); return }
    if (id == 4) { beginFileReq(FILE_REQ_SAVE); return }
    if (id == 5) { win.close(); return }
    if (id == 11) { actionCutOvl(); return }
    if (id == 12) { actionCopyOvl(); return }
    if (id == 13) { actionPasteOvl(); return }
    if (id == 14) { beginPromptOvl(); return }

    if (id == 10) {
        tdocToggleMark()
        setStatusMsg(if (tdocMark != TDOC_NONE) a"Mark set (Esc clears)" else a"Mark cleared")
    } else if (id == 15) {
        tdocSelectAll()
        ensureCursorVisible()
    } else if (id == 20) {
        tdocToggleStyle(TDOC_BOLD)
    } else if (id == 21) {
        tdocToggleStyle(TDOC_UNDERLINE)
    } else if (id == 22) {
        tdocToggleStyle(TDOC_MONO)
    } else if (id == 23) {
        tdocClearStyle()
    } else if (id == 24) {
        tdocSetAlign(TDOC_ALIGN_LEFT)
    } else if (id == 25) {
        tdocSetAlign(TDOC_ALIGN_CENTER)
    } else if (id == 26) {
        tdocSetAlign(TDOC_ALIGN_RIGHT)
    } else {
        return
    }
    redraw()
}

private noinline fun beginPrompt() {
    val prev: ubyte = procOvlEnter(OVL_CMD)
    defer { procOvlLeave(prev) }
    beginPromptOvl()
}

private noinline fun handlePromptKey(cp: uword): bool {
    val prev: ubyte = procOvlEnter(OVL_CMD)
    defer { procOvlLeave(prev) }
    return handlePromptKeyOvl(cp)
}

private noinline fun actionFindNext() {
    val prev: ubyte = procOvlEnter(OVL_CMD)
    defer { procOvlLeave(prev) }
    actionFindNextOvl()
}

private noinline fun handleMenu(id: ubyte) {
    val prev: ubyte = procOvlEnter(OVL_CMD)
    defer { procOvlLeave(prev) }
    handleMenuOvl(id)
}

private noinline fun handleKey(cp: uword, mods: ubyte) {
    if (promptMode != PROMPT_NONE) {
        if (handlePromptKey(cp)) redraw()
        return
    }
    val ch: ubyte = if (cp.hi == 0) cp.lo else 0
    clearStatusMsg()

    // Ctrl shortcuts
    if ((mods & GuiMod.CTRL) != 0) {
        val lc: ubyte = if (ch >= a'A' && ch <= a'Z') ch + 32 else ch
        if (lc == a'b') handleMenu(20)
        else if (lc == a'u') handleMenu(21)
        else if (lc == a'm') handleMenu(22)
        else if (lc == a'l') handleMenu(24)
        else if (lc == a'e') handleMenu(25)
        else if (lc == a'r') handleMenu(26)
        else if (lc == a'n') handleMenu(1)
        else if (lc == a'o') handleMenu(2)
        else if (lc == a's') handleMenu(3)
        else if (lc == a'f') handleMenu(14)
        else if (lc == a'a') handleMenu(15)
        else if (lc == a'x') handleMenu(11)
        else if (lc == a'c') handleMenu(12)
        else if (lc == a'v') handleMenu(13)
        return
    }

    if (ch == GuiKey.F5) { actionFindNext(); return }
    if (ch == GuiKey.F7) { handleMenu(10); return }
    if (ch == GuiKey.ESC) {
        if (tdocMark != TDOC_NONE) {
            tdocClearMark()
            redraw()
        }
        return
    }

    var dirty: bool = false
    if (ch == GuiKey.UP || ch == GuiKey.DOWN) {
        if (!hasDesiredPx) {
            desiredPx = tdocCursorPxX(tdocCursorLine())
            hasDesiredPx = true
        }
        if (ch == GuiKey.UP) tdocMoveUp(desiredPx) else tdocMoveDown(desiredPx)
        dirty = true
    } else if (ch == GuiKey.F1 || ch == GuiKey.F3) {
        val px: ubyte = tdocCursorPxX(tdocCursorLine())
        var step: ubyte = 0
        while (step < VISIBLE_LINES - 1) {
            if (ch == GuiKey.F1) tdocMoveUp(px) else tdocMoveDown(px)
            step++
        }
        hasDesiredPx = false
        dirty = true
    } else {
        hasDesiredPx = false
        if (ch == GuiKey.LEFT) { tdocMoveLeft(); dirty = true }
        else if (ch == GuiKey.RIGHT) { tdocMoveRight(); dirty = true }
        else if (ch == GuiKey.HOME) { tdocMoveHome(); dirty = true }
        else if (ch == GuiKey.BACKSPACE) { dirty = tdocBackspace() }
        else if (ch == GuiKey.RETURN) {
            if (!tdocInsertChar(0x0a)) setStatusMsg(a"Document full")
            dirty = true
        } else if (cp.hi != 0 || (cp.lo >= 0x20 && cp.lo <= 0x7e) || cp.lo >= 0xa0) {
            if (!tdocInsertCodepoint(cp)) setStatusMsg(a"Document full")
            dirty = true
        }
    }
    if (dirty) {
        ensureCursorVisible()
        redraw()
    }
}

private noinline fun handleMouse(mx: uword, my: ubyte, mods: ubyte) {
    clearStatusMsg()

    // Top toolbar (y = 0..14)
    if (my < 15) {
        if (mx >= BTN_BOLD_X && mx < BTN_BOLD_X + BTN_W) handleMenu(20)
        else if (mx >= BTN_UL_X && mx < BTN_UL_X + BTN_W) handleMenu(21)
        else if (mx >= BTN_MONO_X && mx < BTN_MONO_X + BTN_W) handleMenu(22)
        else if (mx >= BTN_LEFT_X && mx < BTN_LEFT_X + BTN_W) handleMenu(24)
        else if (mx >= BTN_CTR_X && mx < BTN_CTR_X + BTN_W) handleMenu(25)
        else if (mx >= BTN_RIGHT_X && mx < BTN_RIGHT_X + BTN_W) handleMenu(26)
        else if (mx >= FNAME_BOX_X && promptMode == PROMPT_NONE) beginFileReq(FILE_REQ_SAVE)
        return
    }

    if (promptMode != PROMPT_NONE) {
        promptMode = PROMPT_NONE
        redraw()
        return
    }

    // Right-hand scrollbar
    if (mx >= SB_X && my >= SB_Y && my < SB_Y + SB_H) {
        val next: ubyte = guiScrollBarClick(
            mx, my, SB_X, SB_Y, SB_H, tdocLineCount, VISIBLE_LINES, scrollPos
        )
        if (next != scrollPos) {
            scrollPos = next
            redraw()
        }
        return
    }

    // Document canvas click -> place I-beam cursor (Shift+Click extends selection!)
    if (my >= VIEW_Y && my < STATUS_Y && mx < SB_X) {
        var visRow: ubyte = 0
        var remY: ubyte = my - VIEW_Y
        while (remY >= LINE_H) {
            remY = remY - LINE_H
            visRow++
        }
        var targetLine: ubyte = scrollPos + visRow
        if (targetLine >= tdocLineCount) targetLine = tdocLineCount - 1
        val localPx: ubyte = if (mx > VIEW_X) {
            val d: uword = mx - VIEW_X
            if (d > 255) 255 else d.toUbyte()
        } else {
            0
        }
        if ((mods & GuiMod.SHIFT) != 0) {
            if (tdocMark == TDOC_NONE) tdocMark = tdocCursor
        } else if (tdocMark != TDOC_NONE) {
            tdocClearMark()
        }
        tdocCursor = tdocHitTestLine(targetLine, localPx)
        tdocSyncStyleFromCursor()
        hasDesiredPx = false
        redraw()
    }
}

@section(".ovl0")
private fun loadStarterDocOvl() {
    tdocClear(VIEW_W)
    tdocInsertString(a"Wolin Write\n", TDOC_BOLD, TDOC_ALIGN_CENTER)
    tdocInsertString(a"\n", 0, TDOC_ALIGN_LEFT)
    tdocInsertString(a"Welcome to ", 0, TDOC_ALIGN_LEFT)
    tdocInsertString(a"Wolin Write", TDOC_UNDERLINE, TDOC_ALIGN_LEFT)
    tdocInsertString(
        a" - use the toolbar, menus, or Ctrl+B/U/M/S/O/F to format and edit.\n",
        0, TDOC_ALIGN_LEFT
    )
    tdocModified = false
    tdocCursor = tdocLen
    tdocCurStyle = 0
    tdocCurAlign = TDOC_ALIGN_LEFT
    tdocRelayout()
}

private noinline fun loadStarterDoc() {
    val prev: ubyte = procOvlEnter(OVL_IO)
    defer { procOvlLeave(prev) }
    loadStarterDocOvl()
}

private noinline fun registerMenu() {
    sysGuiBatchLock()
    procReuRead(addrOf(WRITE_MENU_BLOB), addrOf(guiSysBatchBuf), 174)
    sysGuiSetMenu(win.id, 174)
    sysGuiBatchUnlock()
}

fun main() {
    val bd: ubyte = guiBootDevice
    iecDevice = if (bd >= 8 && bd <= 30) bd else 8
    fnameLen = setBufStr(fnameBuf, a"untitled.txt", FNAME_MAX)
    hasSavedName = false

    win.openColors(
        col = WIN_COL, row = WIN_ROW, wCols = WIN_W_COLS, hRows = WIN_H_ROWS,
        title = a"Write",
        lead = GuiColor.BLACK, bg = GuiColor.WHITE,
        chromeLead = GuiColor.BLACK, chromeBg = GuiColor.WHITE
    )
    registerMenu()
    loadStarterDoc()
    redraw()

    win.eventLoop {
        if (isClose()) {
            win.close()
        } else if (fileReqActive()) {
            if (isKeyDown()) handleFileReqKey(this.param, this.mods)
            else if (isMouseDown()) handleFileReqMouse(this.x, this.y)
        } else if (this.type == GuiEventType.MENU_ACTION) {
            handleMenu(this.y)
        } else if (isKeyDown()) {
            handleKey(this.param, this.mods)
        } else if (isMouseDown()) {
            handleMouse(this.x, this.y, this.mods)
        }
    }
    sysExit()
    while (true) {}
}
