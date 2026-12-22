package wolin.gui

// Reusable proportional word-wrapping rich-text document engine for Wolin GUI OS
// (`examples/gui_os/app_write.kt`), backed by the process's private REU arena
// (`reu_buf.kt`).
//
// REU allocation inside the calling `.wproc`'s 64 KiB REU bank (~25.6 KiB total):
//   - tdocBuf       : 10,240 B (10 KiB UTF-8/ASCII text)
//   - tdocAttr      : 10,240 B (10 KiB per-char style + paragraph alignment)
//   - tdocClipBuf   :  2,048 B (2 KiB clipboard text)
//   - tdocLineTable :  1,000 B (200 x 5 B wrapped-line index)
//   - tdocClipAttr  :  2,048 B (2 KiB clipboard attributes, Region B)
//
// C64 `.bss` holds only small scalars + a 5-byte staging record, keeping the
// swapped `.wproc` window lean and leaving ~14 KiB of Region B for overlays.

const val TDOC_CAP: uword = 10240
const val TDOC_MAX_LINES: ubyte = 200
const val TDOC_CLIP_CAP: uword = 2048
const val TDOC_NONE: uword = 0xffff

// Per-character attribute bits stored in `tdocAttr`:
const val TDOC_BOLD: ubyte = 0x01
const val TDOC_UNDERLINE: ubyte = 0x02
const val TDOC_MONO: ubyte = 0x04
const val TDOC_STYLE_MASK: ubyte = 0x07

// Paragraph alignment stored in bits 4..5 of `tdocAttr`:
const val TDOC_ALIGN_LEFT: ubyte = 0x00
const val TDOC_ALIGN_CENTER: ubyte = 0x10
const val TDOC_ALIGN_RIGHT: ubyte = 0x20
const val TDOC_ALIGN_MASK: ubyte = 0x30

// Exact ASCII 0x20..0x7F proportional advance widths matching `tools/gen_sysfont.py`.
const val TDOC_FONT_WIDTHS: ubyte[96] = [
    4, 2, 4, 6, 6, 6, 6, 2, 3, 3, 6, 6, 3, 5, 2, 5,
    6, 4, 6, 6, 6, 6, 6, 6, 6, 6, 2, 3, 5, 5, 5, 6,
    7, 6, 6, 6, 6, 5, 5, 6, 6, 4, 5, 6, 5, 6, 6, 6,
    6, 6, 6, 6, 6, 6, 6, 8, 6, 6, 6, 3, 5, 3, 6, 6,
    3, 6, 6, 5, 6, 6, 4, 6, 6, 2, 3, 5, 2, 6, 6, 6,
    6, 6, 5, 5, 4, 6, 6, 6, 5, 6, 5, 4, 2, 4, 6, 6
]

// --- REU-backed document & clipboard handles + C64 layout index (.bss) ---

@section(".bss") var tdocBuf: ReuByteBuf
@section(".bss") var tdocAttr: ReuByteBuf
@section(".bss") var tdocClipBuf: ReuByteBuf
@section(".bss") var tdocClipAttr: ReuByteBuf

@section(".bss") var tdocLen: uword = 0
@section(".bss") var tdocCursor: uword = 0
@section(".bss") var tdocMark: uword = 0
@section(".bss") var tdocCurStyle: ubyte = 0
@section(".bss") var tdocCurAlign: ubyte = 0
@section(".bss") var tdocModified: bool = false
@section(".bss") var tdocViewW: ubyte = 0
@section(".bss") var tdocClipLen: uword = 0

// Wrapped-line index in process REU: 200 x 5 B ([startLo, startHi, len, pxW, align]) = 1,000 B REU, 5 B .bss!
@section(".bss") var tdocLineTable: ReuSlotTable
@section(".bss") private var tdocLineRec: ubyte[5]
@section(".bss") var tdocLineCount: ubyte = 0

@section(".bss") private var clipRangeS: uword = 0
@section(".bss") private var clipRangeE: uword = 0

// Streaming save / load state
@section(".bss") private var saveRich: bool = false
@section(".bss") private var saveStage: ubyte = 0
@section(".bss") private var savePos: uword = 0
@section(".bss") private var saveLastAttr: ubyte = 0
@section(".bss") private var savePendingByte: ubyte = 0
@section(".bss") private var saveHasPending: bool = false

@section(".bss") private var loadHeaderBuf: ubyte[4]
@section(".bss") private var loadHeaderLen: ubyte = 0
@section(".bss") private var loadMode: ubyte = 0 // 0=detect, 1=plain, 2=rich
@section(".bss") private var loadRichEsc: bool = false
@section(".bss") private var loadCurAttr: ubyte = 0
@section(".bss") private var loadLastCr: bool = false

private noinline fun tdocEnsureBuffers() {
    tdocBuf.ensureAlloc(TDOC_CAP)
    tdocAttr.ensureAlloc(TDOC_CAP)
    tdocClipBuf.ensureAlloc(TDOC_CLIP_CAP)
    tdocLineTable.ensureAlloc(TDOC_MAX_LINES, 5)
    tdocClipAttr.ensureAlloc(TDOC_CLIP_CAP)
}

private noinline fun tdocStoreLine(idx: ubyte, start: uword, len: ubyte, pxW: ubyte, align: ubyte) {
    tdocLineRec[0] = start.lo
    tdocLineRec[1] = start.hi
    tdocLineRec[2] = len
    tdocLineRec[3] = pxW
    tdocLineRec[4] = align
    tdocLineTable.writeSlot(idx, tdocLineRec, 5)
}

private noinline fun tdocLoadLine(idx: ubyte) {
    tdocLineTable.readSlot(idx, tdocLineRec, 5)
}

noinline fun tdocLineStartAt(idx: ubyte): uword {
    tdocLoadLine(idx)
    return uword(tdocLineRec[1], tdocLineRec[0])
}

noinline fun tdocLineLenAt(idx: ubyte): ubyte {
    tdocLoadLine(idx)
    return tdocLineRec[2]
}

noinline fun tdocLinePxWAt(idx: ubyte): ubyte {
    tdocLoadLine(idx)
    return tdocLineRec[3]
}

noinline fun tdocLineAlignAt(idx: ubyte): ubyte {
    tdocLoadLine(idx)
    return tdocLineRec[4]
}

noinline fun tdocCharAt(pos: uword): ubyte {
    return tdocBuf.get(pos)
}

noinline fun tdocAttrAt(pos: uword): ubyte {
    return tdocAttr.get(pos)
}

private noinline fun tdocSetAttrAt(pos: uword, v: ubyte) {
    tdocAttr.set(pos, v)
}

// --- Character & UTF-8 metrics ---

noinline fun tdocUtf8Step(b0: ubyte): ubyte {
    if ((b0 & 0x80) == 0) return 1
    if ((b0 & 0xe0) == 0xc0) return 2
    if ((b0 & 0xf0) == 0xe0) return 3
    return 1
}

noinline fun tdocFontStyle(attr: ubyte): ubyte {
    var st: ubyte = FontStyle.NORMAL
    if ((attr & TDOC_MONO) != 0) st = st | FontStyle.MONO
    if ((attr & TDOC_BOLD) != 0) st = st | FontStyle.BOLD
    return st
}

noinline fun tdocCharAdvance(b0: ubyte, attr: ubyte): ubyte {
    if ((b0 & 0xc0) == 0x80) return 0
    if ((attr & TDOC_MONO) != 0) return 6
    if (b0 >= 0x20 && b0 <= 0x7f) {
        var adv: ubyte = TDOC_FONT_WIDTHS[b0 - 0x20]
        if ((attr & TDOC_BOLD) != 0 && b0 != 0x20 && adv < 8) adv++
        return adv
    }
    return if ((attr & TDOC_BOLD) != 0) 7 else 6
}

// --- Selection helpers ---

fun tdocHasSelection(): bool {
    return tdocMark != TDOC_NONE && tdocMark != tdocCursor
}

fun tdocSelStart(): uword {
    if (tdocMark == TDOC_NONE) return tdocCursor
    return if (tdocMark < tdocCursor) tdocMark else tdocCursor
}

fun tdocSelEnd(): uword {
    if (tdocMark == TDOC_NONE) return tdocCursor
    return if (tdocMark > tdocCursor) tdocMark else tdocCursor
}

fun tdocClearMark() {
    tdocMark = TDOC_NONE
}

fun tdocToggleMark() {
    if (tdocMark == TDOC_NONE) {
        tdocMark = tdocCursor
    } else {
        tdocMark = TDOC_NONE
    }
}

fun tdocSelectAll() {
    if (tdocLen > 0) {
        tdocMark = 0
        tdocCursor = tdocLen
    }
}

// --- Paragraph & layout helpers ---

noinline fun tdocParagraphStart(pos: uword): uword {
    var p: uword = pos
    if (p > tdocLen) p = tdocLen
    while (p > 0 && tdocCharAt(p - 1) != 0x0a) {
        p--
    }
    return p
}

noinline fun tdocParagraphEnd(pos: uword): uword {
    var p: uword = pos
    if (p > tdocLen) p = tdocLen
    while (p < tdocLen && tdocCharAt(p) != 0x0a) {
        p++
    }
    return p
}

noinline fun tdocSyncStyleFromCursor() {
    if (tdocLen == 0) return
    val pStart: uword = tdocParagraphStart(tdocCursor)
    if (pStart < tdocLen) {
        tdocCurAlign = tdocAttrAt(pStart) & TDOC_ALIGN_MASK
    }
    if (tdocCursor > pStart) {
        tdocCurStyle = tdocAttrAt(tdocCursor - 1) & TDOC_STYLE_MASK
    } else if (tdocCursor < tdocLen && tdocCharAt(tdocCursor) != 0x0a) {
        tdocCurStyle = tdocAttrAt(tdocCursor) & TDOC_STYLE_MASK
    }
}

noinline fun tdocRelayout() {
    tdocLineTable.ensureAlloc(TDOC_MAX_LINES, 5)
    if (tdocViewW == 0) tdocViewW = 236
    tdocLineCount = 0
    if (tdocLen == 0) {
        tdocStoreLine(0, 0, 0, 0, tdocCurAlign)
        tdocLineCount = 1
        return
    }

    var pos: uword = 0
    while (pos < tdocLen && tdocLineCount < TDOC_MAX_LINES) {
        val startPos: uword = pos
        val align: ubyte = tdocAttrAt(pos) & TDOC_ALIGN_MASK
        var curW: uword = 0
        var lastSpaceEnd: uword = TDOC_NONE
        var lastSpaceTrimW: uword = 0
        var endPos: uword = pos
        var linePx: uword = 0
        var endedByNl: bool = false

        while (pos < tdocLen) {
            if (pos - startPos >= 240) {
                endPos = pos
                linePx = curW
                break
            }
            val b: ubyte = tdocCharAt(pos)
            if (b == 0x0a) {
                endPos = pos
                linePx = curW
                pos++
                endedByNl = true
                break
            }
            val step: ubyte = tdocUtf8Step(b)
            val cw: ubyte = tdocCharAdvance(b, tdocAttrAt(pos))
            if (curW + cw.toUword() > tdocViewW.toUword() && pos > startPos) {
                if (lastSpaceEnd != TDOC_NONE) {
                    endPos = lastSpaceEnd
                    linePx = lastSpaceTrimW
                    pos = lastSpaceEnd
                } else {
                    endPos = pos
                    linePx = curW
                }
                break
            }
            if (b == a' ') {
                lastSpaceTrimW = curW
                lastSpaceEnd = pos + 1
            }
            curW = curW + cw.toUword()
            pos = if (pos + step.toUword() <= tdocLen) pos + step.toUword() else tdocLen
            endPos = pos
            linePx = curW
        }

        if (!endedByNl && endPos > startPos && tdocCharAt(endPos - 1) == a' ' && lastSpaceEnd == endPos) {
            linePx = lastSpaceTrimW
        }

        val li: ubyte = tdocLineCount
        tdocStoreLine(
            li,
            startPos,
            (endPos - startPos).toUbyte(),
            if (linePx > 255) 255 else linePx.toUbyte(),
            align
        )
        tdocLineCount++

        if (endedByNl && pos == tdocLen && tdocLineCount < TDOC_MAX_LINES) {
            val ti: ubyte = tdocLineCount
            tdocStoreLine(ti, tdocLen, 0, 0, tdocCurAlign)
            tdocLineCount++
        }
    }

    if (tdocLineCount == 0) {
        tdocStoreLine(0, 0, 0, 0, tdocCurAlign)
        tdocLineCount = 1
    }
}

noinline fun tdocClear(viewW: ubyte = 236) {
    tdocEnsureBuffers()
    tdocBuf.clear()
    tdocAttr.clear()
    tdocLen = 0
    tdocCursor = 0
    tdocMark = TDOC_NONE
    tdocCurStyle = 0
    tdocCurAlign = TDOC_ALIGN_LEFT
    tdocModified = false
    tdocViewW = viewW
    tdocRelayout()
}

// --- Line geometry & cursor hit-testing ---

noinline fun tdocLineOffsetX(lineIdx: ubyte): ubyte {
    if (lineIdx >= tdocLineCount) return 0
    tdocLoadLine(lineIdx)
    val align: ubyte = tdocLineRec[4]
    val w: ubyte = tdocLineRec[3]
    if (w >= tdocViewW) return 0
    if (align == TDOC_ALIGN_CENTER) return (tdocViewW - w) ushr 1
    if (align == TDOC_ALIGN_RIGHT) return tdocViewW - w
    return 0
}

noinline fun tdocCursorLine(): ubyte {
    var i: ubyte = 0
    while (i + 1 < tdocLineCount) {
        if (tdocCursor < tdocLineStartAt(i + 1)) return i
        i++
    }
    return if (tdocLineCount > 0) tdocLineCount - 1 else 0
}

noinline fun tdocCursorPxX(lineIdx: ubyte): ubyte {
    if (lineIdx >= tdocLineCount) return 0
    var x: uword = tdocLineOffsetX(lineIdx).toUword()
    var p: uword = uword(tdocLineRec[1], tdocLineRec[0])
    val end: uword = p + tdocLineRec[2].toUword()
    val stop: uword = if (tdocCursor < end) tdocCursor else end
    while (p < stop) {
        val b: ubyte = tdocCharAt(p)
        val step: ubyte = tdocUtf8Step(b)
        x = x + tdocCharAdvance(b, tdocAttrAt(p)).toUword()
        p = if (p + step.toUword() <= stop) p + step.toUword() else stop
    }
    return if (x > 255) 255 else x.toUbyte()
}

noinline fun tdocHitTestLine(lineIdx: ubyte, localPx: ubyte): uword {
    if (lineIdx >= tdocLineCount) return tdocLen
    var x: uword = tdocLineOffsetX(lineIdx).toUword()
    val start: uword = uword(tdocLineRec[1], tdocLineRec[0])
    val end: uword = start + tdocLineRec[2].toUword()
    if (localPx.toUword() <= x) return start

    var p: uword = start
    while (p < end) {
        val b: ubyte = tdocCharAt(p)
        val step: ubyte = tdocUtf8Step(b)
        val cw: ubyte = tdocCharAdvance(b, tdocAttrAt(p))
        val mid: uword = x + (cw ushr 1).toUword()
        if (localPx.toUword() < mid) return p
        x = x + cw.toUword()
        p = if (p + step.toUword() <= end) p + step.toUword() else end
    }

    if (lineIdx + 1 < tdocLineCount && tdocLineStartAt(lineIdx + 1) == end && end > start) {
        var prev: uword = end - 1
        while (prev > start && (tdocCharAt(prev) & 0xc0) == 0x80) prev--
        return prev
    }
    return end
}

// --- Editing primitives ---

noinline fun tdocDeleteRange(start: uword, end: uword) {
    if (start >= end || end > tdocLen) return
    tdocBuf.deleteRange(start, end)
    tdocAttr.deleteRange(start, end)
    tdocLen = tdocBuf.len
    tdocCursor = start
    tdocMark = TDOC_NONE
    tdocModified = true
    tdocRelayout()
    tdocSyncStyleFromCursor()
}

private noinline fun tdocInsertBytes(src: ubyte[], n: ubyte, attr: ubyte): bool {
    if (tdocHasSelection()) {
        tdocDeleteRange(tdocSelStart(), tdocSelEnd())
    }
    val nW: uword = n.toUword()
    if (!tdocBuf.insertGap(tdocCursor, nW)) return false
    tdocAttr.insertGap(tdocCursor, nW)
    tdocAttr.fillRange(tdocCursor, nW, attr)
    var k: ubyte = 0
    while (k < n) {
        tdocBuf.set(tdocCursor + k.toUword(), src[k])
        k++
    }
    tdocLen = tdocBuf.len
    tdocCursor = tdocCursor + nW
    tdocMark = TDOC_NONE
    tdocModified = true
    tdocRelayout()
    return true
}

noinline fun tdocInsertRaw(ch: ubyte, attr: ubyte): bool {
    var one: ubyte[1]
    one[0] = ch
    return tdocInsertBytes(one, 1, attr)
}

private noinline fun tdocResolveAlign(): ubyte {
    var align: ubyte = tdocCurAlign
    if (tdocLen > 0) {
        val pStart: uword = tdocParagraphStart(tdocCursor)
        if (pStart < tdocLen) {
            align = tdocAttrAt(pStart) & TDOC_ALIGN_MASK
        }
    }
    tdocCurAlign = align
    return align
}

noinline fun tdocInsertChar(ch: ubyte): bool {
    return tdocInsertRaw(ch, (tdocCurStyle & TDOC_STYLE_MASK) | tdocResolveAlign())
}

noinline fun tdocInsertCodepoint(cp: uword): bool {
    var enc: ubyte[3]
    val n: ubyte = guiUtf8Encode(cp, enc)
    return tdocInsertBytes(enc, n, (tdocCurStyle & TDOC_STYLE_MASK) | tdocResolveAlign())
}

noinline fun tdocInsertString(s: string, style: ubyte, align: ubyte) {
    val attr: ubyte = (style & TDOC_STYLE_MASK) | (align & TDOC_ALIGN_MASK)
    var slen: uword = 0
    while (s[slen] != 0 && tdocLen + slen < TDOC_CAP) slen++
    if (slen > 0 && tdocBuf.insertGap(tdocCursor, slen)) {
        tdocAttr.insertGap(tdocCursor, slen)
        tdocAttr.fillRange(tdocCursor, slen, attr)
        var i: uword = 0
        while (i < slen) {
            tdocBuf.set(tdocCursor + i, s[i])
            i++
        }
        tdocLen = tdocBuf.len
        tdocCursor = tdocCursor + slen
    }
    tdocCurStyle = style & TDOC_STYLE_MASK
    tdocCurAlign = align & TDOC_ALIGN_MASK
    tdocRelayout()
}

noinline fun tdocBackspace(): bool {
    if (tdocHasSelection()) {
        tdocDeleteRange(tdocSelStart(), tdocSelEnd())
        return true
    }
    if (tdocCursor == 0) return false
    var prev: uword = tdocCursor - 1
    while (prev > 0 && (tdocCharAt(prev) & 0xc0) == 0x80) prev--
    tdocDeleteRange(prev, tdocCursor)
    return true
}

// --- Formatting operations ---

noinline fun tdocToggleStyle(mask: ubyte) {
    if (tdocHasSelection()) {
        val s: uword = tdocSelStart()
        val e: uword = tdocSelEnd()
        var allSet: bool = true
        var i: uword = s
        while (i < e) {
            if (tdocCharAt(i) != 0x0a && (tdocAttrAt(i) & mask) == 0) {
                allSet = false
                break
            }
            i++
        }
        i = s
        while (i < e) {
            val cur: ubyte = tdocAttrAt(i)
            tdocSetAttrAt(i, if (allSet) (cur & ~mask) else (cur | mask))
            i++
        }
        tdocCurStyle = if (allSet) (tdocCurStyle & ~mask) else (tdocCurStyle | mask)
        tdocModified = true
        tdocRelayout()
    } else {
        tdocCurStyle = tdocCurStyle xor mask
    }
}

noinline fun tdocClearStyle() {
    if (tdocHasSelection()) {
        val s: uword = tdocSelStart()
        val e: uword = tdocSelEnd()
        var i: uword = s
        while (i < e) {
            tdocSetAttrAt(i, tdocAttrAt(i) & ~TDOC_STYLE_MASK)
            i++
        }
        tdocModified = true
        tdocRelayout()
    }
    tdocCurStyle = 0
}

noinline fun tdocSetAlign(align: ubyte) {
    val clean: ubyte = align & TDOC_ALIGN_MASK
    tdocCurAlign = clean
    if (tdocLen > 0) {
        val rangeStart: uword = if (tdocHasSelection()) tdocSelStart() else tdocCursor
        val rangeEnd: uword = if (tdocHasSelection()) tdocSelEnd() else tdocCursor
        val pStart: uword = tdocParagraphStart(rangeStart)
        var pEnd: uword = tdocParagraphEnd(rangeEnd)
        if (pEnd < tdocLen && tdocCharAt(pEnd) == 0x0a) pEnd++
        var i: uword = pStart
        while (i < pEnd) {
            tdocSetAttrAt(i, (tdocAttrAt(i) & ~TDOC_ALIGN_MASK) | clean)
            i++
        }
        tdocModified = true
    }
    tdocRelayout()
}

// --- Cursor navigation ---

noinline fun tdocMoveLeft() {
    if (tdocCursor == 0) return
    var p: uword = tdocCursor - 1
    while (p > 0 && (tdocCharAt(p) & 0xc0) == 0x80) p--
    tdocCursor = p
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveRight() {
    if (tdocCursor >= tdocLen) return
    val step: ubyte = tdocUtf8Step(tdocCharAt(tdocCursor))
    tdocCursor = if (tdocCursor + step.toUword() <= tdocLen) tdocCursor + step.toUword() else tdocLen
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveUp(desiredPx: ubyte) {
    val line: ubyte = tdocCursorLine()
    tdocCursor = if (line == 0) 0 else tdocHitTestLine(line - 1, desiredPx)
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveDown(desiredPx: ubyte) {
    val line: ubyte = tdocCursorLine()
    tdocCursor = if (line + 1 >= tdocLineCount) tdocLen else tdocHitTestLine(line + 1, desiredPx)
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveHome() {
    val line: ubyte = tdocCursorLine()
    val start: uword = tdocLineStartAt(line)
    tdocCursor = if (tdocCursor == start) 0 else start
    tdocSyncStyleFromCursor()
}

// --- Fast REU-DMA Clipboard (Copy / Cut / Paste, up to 2 KiB) ---

private noinline fun computeClipRange() {
    if (tdocHasSelection()) {
        clipRangeS = tdocSelStart()
        clipRangeE = tdocSelEnd()
    } else {
        val line: ubyte = tdocCursorLine()
        tdocLoadLine(line)
        clipRangeS = uword(tdocLineRec[1], tdocLineRec[0])
        var e: uword = clipRangeS + tdocLineRec[2].toUword()
        if (e < tdocLen && tdocCharAt(e) == 0x0a) e++
        clipRangeE = e
    }
}

noinline fun tdocCopy(): uword {
    computeClipRange()
    var n: uword = clipRangeE - clipRangeS
    if (n > TDOC_CLIP_CAP) n = TDOC_CLIP_CAP
    if (n > 0) {
        procReuMove(tdocClipBuf.base, tdocBuf.base + clipRangeS, n)
        procReuMove(tdocClipAttr.base, tdocAttr.base + clipRangeS, n)
    }
    tdocClipBuf.len = n
    tdocClipAttr.len = n
    tdocClipLen = n
    return n
}

noinline fun tdocCut(): uword {
    val copied: uword = tdocCopy()
    if (clipRangeS >= clipRangeE) return 0
    tdocDeleteRange(clipRangeS, clipRangeE)
    return copied
}

noinline fun tdocPaste(): uword {
    if (tdocClipLen == 0) return 0
    if (tdocHasSelection()) {
        tdocDeleteRange(tdocSelStart(), tdocSelEnd())
    }
    val avail: uword = TDOC_CAP - tdocLen
    val n: uword = if (tdocClipLen < avail) tdocClipLen else avail
    if (n == 0) return 0

    if (!tdocBuf.insertGap(tdocCursor, n)) return 0
    tdocAttr.insertGap(tdocCursor, n)
    procReuMove(tdocBuf.base + tdocCursor, tdocClipBuf.base, n)
    procReuMove(tdocAttr.base + tdocCursor, tdocClipAttr.base, n)
    tdocLen = tdocBuf.len
    tdocCursor = tdocCursor + n
    tdocMark = TDOC_NONE
    tdocModified = true
    tdocRelayout()
    tdocSyncStyleFromCursor()
    return n
}

// --- Case-insensitive Find ---

private fun toLowerAscii(c: ubyte): ubyte {
    return if (c >= a'A' && c <= a'Z') c + 32 else c
}

private noinline fun matchAt(pos: uword, needle: ubyte[], needleLen: ubyte): bool {
    if (pos + needleLen.toUword() > tdocLen) return false
    var i: ubyte = 0
    while (i < needleLen) {
        if (toLowerAscii(tdocCharAt(pos + i.toUword())) != toLowerAscii(needle[i])) return false
        i++
    }
    return true
}

noinline fun tdocFindNext(needle: ubyte[], needleLen: ubyte): bool {
    if (needleLen == 0 || needleLen.toUword() > tdocLen) return false
    val maxStart: uword = tdocLen - needleLen.toUword()
    val startFrom: uword = if (tdocCursor < tdocLen) tdocCursor else 0
    var p: uword = startFrom
    while (p <= maxStart) {
        if (matchAt(p, needle, needleLen)) {
            tdocMark = p
            tdocCursor = p + needleLen.toUword()
            tdocSyncStyleFromCursor()
            return true
        }
        p++
    }
    p = 0
    while (p < startFrom && p <= maxStart) {
        if (matchAt(p, needle, needleLen)) {
            tdocMark = p
            tdocCursor = p + needleLen.toUword()
            tdocSyncStyleFromCursor()
            return true
        }
        p++
    }
    return false
}

// --- Statistics ---

noinline fun tdocWordCount(): uword {
    var words: uword = 0
    var inWord: bool = false
    var i: uword = 0
    while (i < tdocLen) {
        val c: ubyte = tdocCharAt(i)
        val isWs: bool = (c == a' ' || c == 0x0a || c == 0x0d || c == 0x09)
        if (isWs) {
            inWord = false
        } else if (!inWord) {
            inWord = true
            words++
        }
        i++
    }
    return words
}

noinline fun tdocHasFormatting(): bool {
    var i: uword = 0
    while (i < tdocLen) {
        if (tdocAttrAt(i) != 0) return true
        i++
    }
    return false
}

// --- Streaming Save & Load (Plain UTF-8/ASCII + WD1 Rich Format) ---

noinline fun tdocSaveBegin() {
    saveRich = tdocHasFormatting()
    saveStage = if (saveRich) 0 else 4
    savePos = 0
    saveLastAttr = 0
    saveHasPending = false
}

noinline fun tdocSaveReadChunk(var dst: ubyte[], maxLen: ubyte): ubyte {
    var out: ubyte = 0
    while (out < maxLen) {
        if (saveHasPending) {
            dst[out] = savePendingByte
            out++
            saveHasPending = false
            continue
        }
        if (saveStage < 4) {
            var hb: ubyte = 0x1b
            if (saveStage == 1) hb = a'W'
            else if (saveStage == 2) hb = a'1'
            else if (saveStage == 3) hb = 0x00
            dst[out] = hb
            out++
            saveStage++
            continue
        }
        if (savePos >= tdocLen) break
        val ch: ubyte = tdocCharAt(savePos)
        val at: ubyte = tdocAttrAt(savePos)
        if (saveRich && at != saveLastAttr) {
            saveLastAttr = at
            dst[out] = 0x1b
            out++
            if (out < maxLen) {
                dst[out] = at
                out++
            } else {
                savePendingByte = at
                saveHasPending = true
                break
            }
            continue
        }
        savePos++
        if (saveRich && ch == 0x1b) {
            dst[out] = 0x1b
            out++
            if (out < maxLen) {
                dst[out] = 0xff
                out++
            } else {
                savePendingByte = 0xff
                saveHasPending = true
                break
            }
        } else {
            dst[out] = ch
            out++
        }
    }
    return out
}

noinline fun tdocLoadBegin() {
    tdocEnsureBuffers()
    tdocBuf.clear()
    tdocAttr.clear()
    tdocLen = 0
    tdocCursor = 0
    tdocMark = TDOC_NONE
    tdocCurStyle = 0
    tdocCurAlign = TDOC_ALIGN_LEFT
    tdocModified = false
    loadHeaderLen = 0
    loadMode = 0
    loadRichEsc = false
    loadCurAttr = 0
    loadLastCr = false
}

private noinline fun loadAppendPair(ch: ubyte, attr: ubyte) {
    if (tdocBuf.len < TDOC_CAP) {
        tdocBuf.append(ch)
        tdocAttr.append(attr)
        tdocLen = tdocBuf.len
    }
}

private noinline fun loadEmitPlainByte(b: ubyte) {
    if (b == 0x0d) {
        loadAppendPair(0x0a, 0)
        loadLastCr = true
        return
    }
    if (b == 0x0a) {
        if (loadLastCr) {
            loadLastCr = false
            return
        }
        loadAppendPair(0x0a, 0)
        return
    }
    loadLastCr = false
    if (b == 0x09) {
        loadAppendPair(a' ', 0)
        loadAppendPair(a' ', 0)
        return
    }
    if (b >= 0x20) {
        loadAppendPair(b, 0)
    }
}

private noinline fun loadEmitRichByte(b: ubyte) {
    if (loadRichEsc) {
        loadRichEsc = false
        if (b == 0xff) {
            loadAppendPair(0x1b, loadCurAttr)
        } else {
            loadCurAttr = b & (TDOC_STYLE_MASK | TDOC_ALIGN_MASK)
        }
        return
    }
    if (b == 0x1b) {
        loadRichEsc = true
        return
    }
    loadAppendPair(b, loadCurAttr)
}

noinline fun tdocLoadFeedChunk(src: ubyte[], len: ubyte) {
    var i: ubyte = 0
    while (i < len) {
        val b: ubyte = src[i]
        i++
        if (loadMode == 0) {
            loadHeaderBuf[loadHeaderLen] = b
            loadHeaderLen++
            if (loadHeaderLen == 4) {
                if (loadHeaderBuf[0] == 0x1b && loadHeaderBuf[1] == a'W' &&
                    loadHeaderBuf[2] == a'1' && loadHeaderBuf[3] == 0x00
                ) {
                    loadMode = 2
                } else {
                    loadMode = 1
                    var k: ubyte = 0
                    while (k < 4) {
                        loadEmitPlainByte(loadHeaderBuf[k])
                        k++
                    }
                }
            }
        } else if (loadMode == 1) {
            loadEmitPlainByte(b)
        } else {
            loadEmitRichByte(b)
        }
    }
}

noinline fun tdocLoadFinish() {
    if (loadMode == 0 && loadHeaderLen > 0) {
        var k: ubyte = 0
        while (k < loadHeaderLen) {
            loadEmitPlainByte(loadHeaderBuf[k])
            k++
        }
    }
    tdocLen = tdocBuf.len
    tdocCursor = 0
    tdocMark = TDOC_NONE
    tdocModified = false
    tdocRelayout()
    tdocSyncStyleFromCursor()
}
