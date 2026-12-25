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

private const val FNAME_MAX: ubyte = 40
private const val FIND_MAX: ubyte = 30

private const val WRITE_MENU: MenuEntry[21] = [
    [0, a"File"],
    [1, a"New"],
    [2, a"Open..."],
    [3, a"Save"],
    [4, a"Save As..."],
    [5, a"Close"],
    [0, a"Edit"],
    [10, a"Mark"],
    [11, a"Cut"],
    [12, a"Copy"],
    [13, a"Paste"],
    [14, a"Find..."],
    [15, a"Select All"],
    [0, a"Format"],
    [20, a"Bold"],
    [21, a"Underline"],
    [22, a"Mono"],
    [23, a"Plain"],
    [24, a"Align Left"],
    [25, a"Align Center"],
    [26, a"Align Right"]
]

// --- App state (.bss) ---
// Deliberate file-scope globals: 6502 absolute addressing is cheaper and
// smaller than struct-pointer indirection, and these are touched in render,
// layout, and event hot paths. Group only cold state if size/ZP stays neutral.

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
var promptLine = GuiLineState(maxLen = FIND_MAX)
@section(".bss") var docDragging: bool = false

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

private noinline fun setStatusMsg(s: string) {
    sb.setStatusMsg(s)
    showStatusMsg = true
}

private noinline fun setStatusCount(prefix: string, n: uword, suffix: string) {
    sb.clear()
    sb.appendText(prefix)
    sb.appendDec(n)
    sb.appendText(suffix)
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
    sb.setTextBytes(ioBuf, stLen)
    showStatusMsg = true
}

private noinline fun clearStatusMsg() {
    showStatusMsg = false
}

private noinline fun drawStr(var b: DrawBatch^, x: uword, y: ubyte, s: string, style: ubyte) {
    val n: ubyte = guiBufSetStr(runBuf, s, 60)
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

@section(".ovl0")
private fun probeMeatloafUtf8() {
    if (iecUtf8Probed) return
    iecUtf8Probed = true
    iecUtf8Mode = iecEnableUtf8(iecDevice)
}

@section(".ovl0")
private fun stageFilename(var dst: ubyte[], nameBuf: ubyte[], nameLen: ubyte, suffix: string): ubyte {
    var p: ubyte = 0
    var i: ubyte = 0
    while (i < nameLen && p < 60) {
        val c: ubyte = nameBuf[i]
        dst[p] = if (iecUtf8Mode) c else iecAsciiToPetscii(c)
        p++; i++
    }
    var j: ubyte = 0
    while (suffix[j] != 0 && p < 63) {
        dst[p] = suffix[j]
        p++; j++
    }
    dst[p] = 0
    return p
}

@section(".ovl0")
private fun doOpenFileOvl(nameBuf: ubyte[], nameLen: ubyte) {
    if (nameLen == 0) return
    setStatusMsg(a"Opening...")
    redraw()
    probeMeatloafUtf8()

    // Try "<name>,S,R" first (standard 1541/SD2IEC/Meatloaf SEQ read)
    val openLen: ubyte = stageFilename(ioBuf, nameBuf, nameLen, a",S,R")
    val openErr: ubyte = iecStageOpen(iecDevice, 2, ioBuf, openLen)
    if (openErr != 0) {
        setStatusMsg(a"IEC open error")
        redraw()
        return
    }

    tdocLoadBegin()
    var totalRead: uword = 0
    var err: ubyte = 0
    while (true) {
        val r: uword = iecReadChunk(iecDevice, 2, 64, ioBuf, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi

        err = hi ushr 4
        val eof: bool = (hi & 1) != 0
        if (got > 0) {
            tdocLoadFeedChunk(ioBuf, got)
            totalRead = totalRead + got.toUword()
        }
        if (err != 0 || eof || got == 0) break
    }
    guiIecOpClose(iecDevice, 2)

    val (stErr, stLen) = iecReadCh15Status(iecDevice, ioBuf, 46)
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
    ioBuf[0] = a'S'
    ioBuf[1] = a':'
    var k: ubyte = 0
    while (k < nameLen && k < 60) {
        val c: ubyte = nameBuf[k]
        ioBuf[(2 + k).toUword()] = if (iecUtf8Mode) c else iecAsciiToPetscii(c)
        k++
    }
    iecWriteCh15Bytes(iecDevice, ioBuf, 2 + k)
    val (scratchErr, scratchLen) = iecReadCh15Status(iecDevice, ioBuf, 46)

    // Open SEQ file for writing: "<name>,S,W"
    val openLen: ubyte = stageFilename(ioBuf, nameBuf, nameLen, a",S,W")
    val openErr: ubyte = iecStageOpen(iecDevice, 2, ioBuf, openLen)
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
        writeErr = iecStageWrite(iecDevice, 2, ioBuf, n)
        if (writeErr != 0) break
        totalOut = totalOut + n.toUword()
    }
    guiIecOpClose(iecDevice, 2)

    val (stErr, stLen) = iecReadCh15Status(iecDevice, ioBuf, 46)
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
    doOpenFileOvl(nameBuf, nameLen)
}

private noinline fun doSaveFile(nameBuf: ubyte[], nameLen: ubyte) {
    doSaveFileOvl(nameBuf, nameLen)
}

// --- Modal IEC file requester (library in ovl6/ovl7) ---

private noinline fun beginFileReq(mode: ubyte) {
    promptMode = PROMPT_NONE
    clearStatusMsg()
    val res: ubyte = filePickRun(
        mode, iecDevice, fnameBuf, fnameLen, guiBootDevice,
        promptBuf, FNAME_MAX
    )
    if (res == FILE_REQ_ACCEPT) {
        val dev: ubyte = filePickLastDevice
        if (dev != iecDevice) {
            iecDevice = dev
            iecUtf8Probed = false
            iecUtf8Mode = false
        }
        val n: ubyte = filePickLastLen
        if (n > 0) {
            if (mode == FILE_REQ_OPEN) doOpenFile(promptBuf, n)
            else doSaveFile(promptBuf, n)
        } else {
            redraw()
        }
    } else if (res == FILE_REQ_ERROR) {
        setStatusMsg(a"File picker launch failed")
        redraw()
    } else {
        clearStatusMsg()
        redraw()
    }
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
        drawStr(b, FNAME_BOX_X + 3, 4, a"F:", FontStyle.NORMAL)
        val start: ubyte = if (promptLine.pos > PROMPT_VIS_CHARS) promptLine.pos - PROMPT_VIS_CHARS else 0
        var visLen: ubyte = promptLine.len - start
        if (visLen > PROMPT_VIS_CHARS) visLen = PROMPT_VIS_CHARS
        guiDrawEditableSlice(
            b, FNAME_BOX_X + 14, 4, FNAME_BOX_X + FNAME_BOX_W - 2,
            promptBuf, start, visLen, promptLine.pos, promptLine.mark, true
        )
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
        sb.clear()
        sb.appendText(a"Ln ")
        sb.appendDec((curLine + 1).toUword())
        sb.appendText(a" Col ")
        sb.appendDec(col)
        sb.appendText(a"  W:")
        sb.appendDec(words)
        sb.appendText(a" Ch:")
        sb.appendDec(tdocLen)
        if (tdocMark != TDOC_NONE) {
            sb.appendText(a" [SEL]")
        }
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
    }
}

private noinline fun redraw() {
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
    promptLine.len = i
    promptLine.pos = i
    promptLine.mark = GUI_NO_MARK
    promptLine.dragging = false
    promptLine.maxLen = FIND_MAX
    redraw()
}

@section(".ovl1")
private fun submitPromptOvl() {
    promptMode = PROMPT_NONE
    if (promptLine.len == 0) {
        clearStatusMsg()
        redraw()
        return
    }
    var i: ubyte = 0
    while (i < promptLine.len && i < FIND_MAX) {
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
private fun handlePromptKeyOvl(ev: GuiEvent^): bool {
    if (guiLineHandleKey(promptLine, promptBuf, ev)) return true
    val ch: ubyte = ev.keyChar()
    if (ch == GuiKey.ESC) {
        promptMode = PROMPT_NONE
        clearStatusMsg()
        return true
    }
    if (ch == GuiKey.RETURN) {
        submitPromptOvl()
        return false
    }
    return false
}

@section(".ovl1")
private fun actionNewOvl() {
    promptMode = PROMPT_NONE
    tdocClear(VIEW_W)
    fnameLen = guiBufSetStr(fnameBuf, a"untitled.txt", FNAME_MAX)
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
    if (promptMode != PROMPT_NONE) {
        if (id == 11) { if (guiLineCut(promptLine, promptBuf)) redraw(); return }
        if (id == 12) { guiLineCopy(promptLine, promptBuf); return }
        if (id == 13) { if (guiLinePaste(promptLine, promptBuf)) redraw(); return }
        if (id == 15) { if (guiLineSelectAll(promptLine)) redraw(); return }
    }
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
    beginPromptOvl()
}

private noinline fun handlePromptKey(ev: GuiEvent^): bool {
    return handlePromptKeyOvl(ev)
}

private noinline fun actionFindNext() {
    actionFindNextOvl()
}

private noinline fun handleMenu(id: ubyte) {
    handleMenuOvl(id)
}

@section(".ovl3")
private fun handleKey(ev: GuiEvent^) {
    if (promptMode != PROMPT_NONE) {
        if (handlePromptKey(ev)) redraw()
        return
    }
    val cp: uword = ev.param
    val mods: ubyte = ev.mods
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

@section(".ovl3")
private fun hitTestDocPoint(mx: uword, my: ubyte): uword {
    var clampedY: ubyte = my
    if (clampedY < VIEW_Y) clampedY = VIEW_Y
    if (clampedY >= STATUS_Y) clampedY = STATUS_Y - 1
    var visRow: ubyte = 0
    var remY: ubyte = clampedY - VIEW_Y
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
    return tdocHitTestLine(targetLine, localPx)
}

@section(".ovl3")
private fun handleMouseEvent(ev: GuiEvent^) {
    val mx: uword = ev.x
    val my: ubyte = ev.y
    val mods: ubyte = ev.mods

    if (promptMode != PROMPT_NONE) {
        val start: ubyte = if (promptLine.pos > PROMPT_VIS_CHARS) promptLine.pos - PROMPT_VIS_CHARS else 0
        var visLen: ubyte = promptLine.len - start
        if (visLen > PROMPT_VIS_CHARS) visLen = PROMPT_VIS_CHARS
        if (guiLineHandleMouse(
                promptLine, promptBuf, ev,
                FNAME_BOX_X + 14, FNAME_BOX_X, 1, FNAME_BOX_W, 13,
                start, start + visLen
            )
        ) {
            redraw()
            return
        }
        if (ev.isMouseDown() && (my >= 15 || mx < FNAME_BOX_X)) {
            promptMode = PROMPT_NONE
            promptLine.dragging = false
            redraw()
        }
        return
    }

    if (ev.type == GuiEventType.MOUSE_MOVE) {
        if (!docDragging) return
        val hit: uword = hitTestDocPoint(mx, my)
        if (hit != tdocCursor) {
            tdocCursor = hit
            tdocSyncStyleFromCursor()
            hasDesiredPx = false
            ensureCursorVisible()
            redraw()
        }
        return
    }
    if (ev.isMouseUp()) {
        if (docDragging) {
            docDragging = false
            if (tdocMark == tdocCursor) {
                tdocClearMark()
            }
        }
        return
    }
    if (!ev.isMouseDown()) return

    clearStatusMsg()

    // Top toolbar (y = 0..14)
    if (my < 15) {
        if (mx >= BTN_BOLD_X && mx < BTN_BOLD_X + BTN_W) handleMenu(20)
        else if (mx >= BTN_UL_X && mx < BTN_UL_X + BTN_W) handleMenu(21)
        else if (mx >= BTN_MONO_X && mx < BTN_MONO_X + BTN_W) handleMenu(22)
        else if (mx >= BTN_LEFT_X && mx < BTN_LEFT_X + BTN_W) handleMenu(24)
        else if (mx >= BTN_CTR_X && mx < BTN_CTR_X + BTN_W) handleMenu(25)
        else if (mx >= BTN_RIGHT_X && mx < BTN_RIGHT_X + BTN_W) handleMenu(26)
        else if (mx >= FNAME_BOX_X) beginFileReq(FILE_REQ_SAVE)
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

    // Document canvas click -> place I-beam cursor & start drag selection (Shift+Click extends)
    if (my >= VIEW_Y && my < STATUS_Y && mx < SB_X) {
        val hit: uword = hitTestDocPoint(mx, my)
        if ((mods & GuiMod.SHIFT) != 0) {
            if (tdocMark == TDOC_NONE) tdocMark = tdocCursor
        } else {
            tdocMark = hit
        }
        tdocCursor = hit
        docDragging = true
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
    loadStarterDocOvl()
}

private noinline fun registerMenu() {
    win.menuBarTable(WRITE_MENU, 21)
}

fun main() {
    val bd: ubyte = guiBootDevice
    iecDevice = if (bd >= 8 && bd <= 30) bd else 8
    fnameLen = guiBufSetStr(fnameBuf, a"untitled.txt", FNAME_MAX)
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
        } else if (this.type == GuiEventType.MENU_ACTION) {
            handleMenu(this.y)
        } else if (isKeyDown()) {
            handleKey(this)
        } else if (isMouseDown() || this.type == GuiEventType.MOUSE_MOVE || isMouseUp()) {
            handleMouseEvent(this)
        }
    }
    sysExit()
    while (true) {}
}
