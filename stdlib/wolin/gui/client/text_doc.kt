package wolin.gui

// Reusable proportional word-wrapping rich-text document engine for Wolin GUI OS
// (`examples/gui_os/app_write.kt`).
//
// Operates strictly in native UTF-8/ASCII (matching the REU `WFN1` system font).
// Parallel `tdocBuf` + `tdocAttr` arrays keep cursor indexing, selection, word
// wrapping, hit-testing, and editing simple and bug-free with zero invisible
// control tokens inside the text stream.

const val TDOC_CAP: uword = 1792
const val TDOC_MAX_LINES: ubyte = 96
const val TDOC_CLIP_CAP: uword = 128
const val TDOC_NONE: uword = 0xffff

// Per-character attribute bits stored in `tdocAttr[]`:
const val TDOC_BOLD: ubyte = 0x01
const val TDOC_UNDERLINE: ubyte = 0x02
const val TDOC_MONO: ubyte = 0x04
const val TDOC_STYLE_MASK: ubyte = 0x07

// Paragraph alignment stored in bits 4..5 of `tdocAttr[]`:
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

// --- Document storage & layout tables (.bss: zero .prg disk overhead) ---

@section(".bss") var tdocBuf: ubyte[uword, 1792]
@section(".bss") var tdocAttr: ubyte[uword, 1792]
@section(".bss") var tdocLen: uword = 0
@section(".bss") var tdocCursor: uword = 0
@section(".bss") var tdocMark: uword = 0
@section(".bss") var tdocCurStyle: ubyte = 0
@section(".bss") var tdocCurAlign: ubyte = 0
@section(".bss") var tdocModified: bool = false
@section(".bss") var tdocViewW: ubyte = 0

@section(".bss") var tdocLineStart: uword[96]
@section(".bss") var tdocLineLen: ubyte[96]
@section(".bss") var tdocLinePxW: ubyte[96]
@section(".bss") var tdocLineAlign: ubyte[96]
@section(".bss") var tdocLineCount: ubyte = 0

@section(".bss") var tdocClipBuf: ubyte[uword, 128]
@section(".bss") var tdocClipAttr: ubyte[uword, 128]
@section(".bss") var tdocClipLen: uword = 0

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
    while (p > 0 && tdocBuf[p - 1] != 0x0a) {
        p--
    }
    return p
}

noinline fun tdocParagraphEnd(pos: uword): uword {
    var p: uword = pos
    if (p > tdocLen) p = tdocLen
    while (p < tdocLen && tdocBuf[p] != 0x0a) {
        p++
    }
    return p
}

noinline fun tdocSyncStyleFromCursor() {
    if (tdocLen == 0) return
    val pStart: uword = tdocParagraphStart(tdocCursor)
    if (pStart < tdocLen) {
        tdocCurAlign = tdocAttr[pStart] & TDOC_ALIGN_MASK
    }
    if (tdocCursor > pStart) {
        tdocCurStyle = tdocAttr[tdocCursor - 1] & TDOC_STYLE_MASK
    } else if (tdocCursor < tdocLen && tdocBuf[tdocCursor] != 0x0a) {
        tdocCurStyle = tdocAttr[tdocCursor] & TDOC_STYLE_MASK
    }
}

noinline fun tdocRelayout() {
    if (tdocViewW == 0) tdocViewW = 236
    tdocLineCount = 0
    if (tdocLen == 0) {
        tdocLineStart[0] = 0
        tdocLineLen[0] = 0
        tdocLinePxW[0] = 0
        tdocLineAlign[0] = tdocCurAlign
        tdocLineCount = 1
        return
    }

    var pos: uword = 0
    while (pos < tdocLen && tdocLineCount < TDOC_MAX_LINES) {
        val startPos: uword = pos
        val align: ubyte = tdocAttr[pos] & TDOC_ALIGN_MASK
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
            val b: ubyte = tdocBuf[pos]
            if (b == 0x0a) {
                endPos = pos
                linePx = curW
                pos++
                endedByNl = true
                break
            }
            val step: ubyte = tdocUtf8Step(b)
            val cw: ubyte = tdocCharAdvance(b, tdocAttr[pos])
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

        // Trim trailing space width on soft-wrapped lines for crisp right/center align.
        if (!endedByNl && endPos > startPos && tdocBuf[endPos - 1] == a' ' && lastSpaceEnd == endPos) {
            linePx = lastSpaceTrimW
        }

        val li: ubyte = tdocLineCount
        tdocLineStart[li] = startPos
        tdocLineLen[li] = (endPos - startPos).toUbyte()
        tdocLinePxW[li] = if (linePx > 255) 255 else linePx.toUbyte()
        tdocLineAlign[li] = align
        tdocLineCount++

        if (endedByNl && pos == tdocLen && tdocLineCount < TDOC_MAX_LINES) {
            val ti: ubyte = tdocLineCount
            tdocLineStart[ti] = tdocLen
            tdocLineLen[ti] = 0
            tdocLinePxW[ti] = 0
            tdocLineAlign[ti] = tdocCurAlign
            tdocLineCount++
        }
    }

    if (tdocLineCount == 0) {
        tdocLineStart[0] = 0
        tdocLineLen[0] = 0
        tdocLinePxW[0] = 0
        tdocLineAlign[0] = tdocCurAlign
        tdocLineCount = 1
    }
}

noinline fun tdocClear(viewW: ubyte = 236) {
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
    val align: ubyte = tdocLineAlign[lineIdx]
    val w: ubyte = tdocLinePxW[lineIdx]
    if (w >= tdocViewW) return 0
    if (align == TDOC_ALIGN_CENTER) return (tdocViewW - w) ushr 1
    if (align == TDOC_ALIGN_RIGHT) return tdocViewW - w
    return 0
}

noinline fun tdocCursorLine(): ubyte {
    var i: ubyte = 0
    while (i + 1 < tdocLineCount) {
        if (tdocCursor < tdocLineStart[i + 1]) return i
        i++
    }
    return if (tdocLineCount > 0) tdocLineCount - 1 else 0
}

noinline fun tdocCursorPxX(lineIdx: ubyte): ubyte {
    if (lineIdx >= tdocLineCount) return 0
    var x: uword = tdocLineOffsetX(lineIdx).toUword()
    var p: uword = tdocLineStart[lineIdx]
    val end: uword = p + tdocLineLen[lineIdx].toUword()
    val stop: uword = if (tdocCursor < end) tdocCursor else end
    while (p < stop) {
        val b: ubyte = tdocBuf[p]
        val step: ubyte = tdocUtf8Step(b)
        x = x + tdocCharAdvance(b, tdocAttr[p]).toUword()
        p = if (p + step.toUword() <= stop) p + step.toUword() else stop
    }
    return if (x > 255) 255 else x.toUbyte()
}

// Map a visual line index and document-area-relative pixel X to a character offset.
noinline fun tdocHitTestLine(lineIdx: ubyte, localPx: ubyte): uword {
    if (lineIdx >= tdocLineCount) return tdocLen
    val start: uword = tdocLineStart[lineIdx]
    val end: uword = start + tdocLineLen[lineIdx].toUword()
    var x: uword = tdocLineOffsetX(lineIdx).toUword()
    if (localPx.toUword() <= x) return start

    var p: uword = start
    while (p < end) {
        val b: ubyte = tdocBuf[p]
        val step: ubyte = tdocUtf8Step(b)
        val cw: ubyte = tdocCharAdvance(b, tdocAttr[p])
        val mid: uword = x + (cw ushr 1).toUword()
        if (localPx.toUword() < mid) return p
        x = x + cw.toUword()
        p = if (p + step.toUword() <= end) p + step.toUword() else end
    }

    // If this line was soft-wrapped (next line starts right at `end`), clamp
    // one char back so clicking the right margin stays on the clicked line.
    if (lineIdx + 1 < tdocLineCount && tdocLineStart[lineIdx + 1] == end && end > start) {
        var prev: uword = end - 1
        while (prev > start && (tdocBuf[prev] & 0xc0) == 0x80) prev--
        return prev
    }
    return end
}

// --- Editing primitives ---

noinline fun tdocDeleteRange(start: uword, end: uword) {
    if (start >= end || end > tdocLen) return
    val count: uword = end - start
    var i: uword = start
    while (i + count < tdocLen) {
        tdocBuf[i] = tdocBuf[i + count]
        tdocAttr[i] = tdocAttr[i + count]
        i++
    }
    tdocLen = tdocLen - count
    tdocCursor = start
    tdocMark = TDOC_NONE
    tdocModified = true
    tdocRelayout()
    tdocSyncStyleFromCursor()
}

private noinline fun shiftRightAt(pos: uword, n: uword) {
    var i: uword = tdocLen
    while (i > pos) {
        i--
        tdocBuf[i + n] = tdocBuf[i]
        tdocAttr[i + n] = tdocAttr[i]
    }
}

noinline fun tdocInsertRaw(ch: ubyte, attr: ubyte): bool {
    if (tdocHasSelection()) {
        tdocDeleteRange(tdocSelStart(), tdocSelEnd())
    }
    if (tdocLen >= TDOC_CAP) return false
    shiftRightAt(tdocCursor, 1)
    tdocBuf[tdocCursor] = ch
    tdocAttr[tdocCursor] = attr
    tdocLen++
    tdocCursor++
    tdocMark = TDOC_NONE
    tdocModified = true
    tdocRelayout()
    return true
}

noinline fun tdocInsertChar(ch: ubyte): bool {
    var align: ubyte = tdocCurAlign
    if (tdocLen > 0) {
        val pStart: uword = tdocParagraphStart(tdocCursor)
        if (pStart < tdocLen) {
            align = tdocAttr[pStart] & TDOC_ALIGN_MASK
        }
    }
    tdocCurAlign = align
    return tdocInsertRaw(ch, (tdocCurStyle & TDOC_STYLE_MASK) | align)
}

noinline fun tdocInsertString(s: string, style: ubyte, align: ubyte) {
    val attr: ubyte = (style & TDOC_STYLE_MASK) | (align & TDOC_ALIGN_MASK)
    var slen: uword = 0
    while (s[slen] != 0 && tdocLen + slen < TDOC_CAP) slen++
    if (slen > 0) {
        shiftRightAt(tdocCursor, slen)
        var i: uword = 0
        while (i < slen) {
            tdocBuf[tdocCursor + i] = s[i]
            tdocAttr[tdocCursor + i] = attr
            i++
        }
        tdocLen = tdocLen + slen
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
    while (prev > 0 && (tdocBuf[prev] & 0xc0) == 0x80) prev--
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
            if (tdocBuf[i] != 0x0a && (tdocAttr[i] & mask) == 0) {
                allSet = false
                break
            }
            i++
        }
        i = s
        while (i < e) {
            if (allSet) {
                tdocAttr[i] = tdocAttr[i] & ~mask
            } else {
                tdocAttr[i] = tdocAttr[i] | mask
            }
            i++
        }
        if (allSet) {
            tdocCurStyle = tdocCurStyle & ~mask
        } else {
            tdocCurStyle = tdocCurStyle | mask
        }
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
            tdocAttr[i] = tdocAttr[i] & ~TDOC_STYLE_MASK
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
        if (pEnd < tdocLen && tdocBuf[pEnd] == 0x0a) pEnd++
        var i: uword = pStart
        while (i < pEnd) {
            tdocAttr[i] = (tdocAttr[i] & ~TDOC_ALIGN_MASK) | clean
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
    while (p > 0 && (tdocBuf[p] & 0xc0) == 0x80) p--
    tdocCursor = p
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveRight() {
    if (tdocCursor >= tdocLen) return
    val step: ubyte = tdocUtf8Step(tdocBuf[tdocCursor])
    tdocCursor = if (tdocCursor + step.toUword() <= tdocLen) tdocCursor + step.toUword() else tdocLen
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveUp(desiredPx: ubyte) {
    val line: ubyte = tdocCursorLine()
    if (line == 0) {
        tdocCursor = 0
    } else {
        tdocCursor = tdocHitTestLine(line - 1, desiredPx)
    }
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveDown(desiredPx: ubyte) {
    val line: ubyte = tdocCursorLine()
    if (line + 1 >= tdocLineCount) {
        tdocCursor = tdocLen
    } else {
        tdocCursor = tdocHitTestLine(line + 1, desiredPx)
    }
    tdocSyncStyleFromCursor()
}

noinline fun tdocMoveHome() {
    val line: ubyte = tdocCursorLine()
    val start: uword = tdocLineStart[line]
    if (tdocCursor == start) {
        tdocCursor = 0
    } else {
        tdocCursor = start
    }
    tdocSyncStyleFromCursor()
}

// --- Clipboard (Copy / Cut / Paste) ---

@section(".bss") private var clipRangeS: uword = 0
@section(".bss") private var clipRangeE: uword = 0

private noinline fun computeClipRange() {
    if (tdocHasSelection()) {
        clipRangeS = tdocSelStart()
        clipRangeE = tdocSelEnd()
    } else {
        val line: ubyte = tdocCursorLine()
        clipRangeS = tdocLineStart[line]
        var e: uword = clipRangeS + tdocLineLen[line].toUword()
        if (e < tdocLen && tdocBuf[e] == 0x0a) e++
        clipRangeE = e
    }
}

noinline fun tdocCopy(): uword {
    computeClipRange()
    var n: uword = clipRangeE - clipRangeS
    if (n > TDOC_CLIP_CAP) n = TDOC_CLIP_CAP
    var i: uword = 0
    while (i < n) {
        tdocClipBuf[i] = tdocBuf[clipRangeS + i]
        tdocClipAttr[i] = tdocAttr[clipRangeS + i]
        i++
    }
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

    shiftRightAt(tdocCursor, n)
    var k: uword = 0
    while (k < n) {
        tdocBuf[tdocCursor + k] = tdocClipBuf[k]
        tdocAttr[tdocCursor + k] = tdocClipAttr[k]
        k++
    }
    tdocLen = tdocLen + n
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
        if (toLowerAscii(tdocBuf[pos + i.toUword()]) != toLowerAscii(needle[i])) return false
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
    // Wrap around from start of document.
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
        val c: ubyte = tdocBuf[i]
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
        if (tdocAttr[i] != 0) return true
        i++
    }
    return false
}

// --- Streaming Save & Load (Plain UTF-8/ASCII + WD1 Rich Format) ---
//
// Format rule:
//   - If document has zero formatting attributes, saves pure plain text.
//   - If document uses Bold / Underline / Mono / Center / Right, writes a
//     4-byte header `0x1b, 'W', '1', 0x00` followed by `0x1b, attrByte`
//     whenever attributes change (escaping literal 0x1b as `0x1b, 0xff`).
//   - Loader auto-detects the 4-byte `WD1` header vs arbitrary plain text files.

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
        val ch: ubyte = tdocBuf[savePos]
        val at: ubyte = tdocAttr[savePos]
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

private noinline fun loadEmitPlainByte(b: ubyte) {
    if (b == 0x0d) {
        if (tdocLen < TDOC_CAP) {
            tdocBuf[tdocLen] = 0x0a
            tdocAttr[tdocLen] = 0
            tdocLen++
        }
        loadLastCr = true
        return
    }
    if (b == 0x0a) {
        if (loadLastCr) {
            loadLastCr = false
            return
        }
        if (tdocLen < TDOC_CAP) {
            tdocBuf[tdocLen] = 0x0a
            tdocAttr[tdocLen] = 0
            tdocLen++
        }
        return
    }
    loadLastCr = false
    if (b == 0x09) {
        var sp: ubyte = 0
        while (sp < 2 && tdocLen < TDOC_CAP) {
            tdocBuf[tdocLen] = a' '
            tdocAttr[tdocLen] = 0
            tdocLen++
            sp++
        }
        return
    }
    if (b >= 0x20 && tdocLen < TDOC_CAP) {
        tdocBuf[tdocLen] = b
        tdocAttr[tdocLen] = 0
        tdocLen++
    }
}

private noinline fun loadEmitRichByte(b: ubyte) {
    if (loadRichEsc) {
        loadRichEsc = false
        if (b == 0xff) {
            if (tdocLen < TDOC_CAP) {
                tdocBuf[tdocLen] = 0x1b
                tdocAttr[tdocLen] = loadCurAttr
                tdocLen++
            }
        } else {
            loadCurAttr = b & (TDOC_STYLE_MASK | TDOC_ALIGN_MASK)
        }
        return
    }
    if (b == 0x1b) {
        loadRichEsc = true
        return
    }
    if (tdocLen < TDOC_CAP) {
        tdocBuf[tdocLen] = b
        tdocAttr[tdocLen] = loadCurAttr
        tdocLen++
    }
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
    tdocCursor = 0
    tdocMark = TDOC_NONE
    tdocModified = false
    tdocRelayout()
    tdocSyncStyleFromCursor()
}
