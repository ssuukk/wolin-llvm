// examples/gui_os/app_web.kt - Meatloaf `hq` HTML5 Web Browser for Wolin GUI OS (.wproc)
//
// Operates strictly in native UTF-8 end-to-end (WFN1 system font + Meatloaf
// `UTF8:1` mode — zero PETSCII conversion).
//
// Features:
//   - Meatloaf full-mode HTTP + `hq` (Gumbo HTML5 + CSS selectors on ESP32):
//       * Handles real-world pages up to 512 KB in ESP32 PSRAM without sending
//         `<head>`, `<script>`, `<style>`, or raw HTML tags over IEC.
//       * Auto Reader Mode (`article` / `main` / `body`), Full Page, and Links
//         Only views — instant view switching using the cached ESP32 DOM!
//       * Persistent channel 2 with lazy `hq[<domIdx>]@href` lookup on click or
//         focus (zero full-URL table bloat in C64 RAM).
//       * Plain-text (`text/plain`) passthrough via `r-b`.
//   - Clickable inline underlined links + keyboard link focus (`N`/`P`/`F3`,
//     `Return` to follow) + RFC-style relative URL resolution (`web_url.kt`).
//   - Back history (`<` toolbar button, `Backspace`, `File -> Back`).
//   - GET Search Form support (`/` or `File -> Search`) for FrogFind & DDG Lite.

package demo.app_web

import wolin.gui.*
import wolin.os.*

private const val PAL_WHITE: ubyte = 0x01 // BLACK on WHITE

// Window geometry: 34 x 22 cells -> 272 x 160 px client area
private const val WIN_COL: ubyte = 1
private const val WIN_ROW: ubyte = 2
private const val WIN_W_COLS: ubyte = 34
private const val WIN_H_ROWS: ubyte = 22
private const val WIN_W_PX: uword = 272

// Top toolbar geometry (y = 1..13)
private const val BACK_BTN_X: uword = 2
private const val BACK_BTN_W: uword = 15
private const val URL_BOX_X: uword = 19
private const val URL_BOX_W: uword = 223
private const val URL_BOX_W_FIND: uword = 197
private const val URL_VIS_CHARS: ubyte = 38
private const val URL_VIS_CHARS_FIND: ubyte = 32
private const val FIND_BTN_X: uword = 217
private const val FIND_BTN_W: uword = 24
private const val GO_BTN_X: uword = 244

private const val URL_MAX: ubyte = 127
private const val HIST_MAX: ubyte = 16

private const val VIEW_X: uword = 6
private const val VIEW_Y: ubyte = 18
private const val VIEW_W: uword = 248
private const val LINE_H: ubyte = 10
private const val VISIBLE_LINES: ubyte = 13
private const val MAX_LINES: ubyte = 250
private const val STATUS_Y: ubyte = 147

// Scrollbar geometry (10px wide, flush with right window border at x=271)
private const val SB_X: uword = 262
private const val SB_Y: ubyte = 15
private const val SB_H: ubyte = 133

// View modes
private const val VIEW_READER: ubyte = 0
private const val VIEW_FULL: ubyte = 1
private const val VIEW_LINKS: ubyte = 2

// Active `a[href]` selector scope (matched to Pass 3 so `hq[N]@href` hits ESP32 cache!)
private const val SCOPE_ALL: ubyte = 0
private const val SCOPE_ARTICLE: ubyte = 1
private const val SCOPE_MAIN: ubyte = 2

// Inline top-bar editor mode
private const val EDIT_NONE: ubyte = 0
private const val EDIT_URL: ubyte = 1
private const val EDIT_SEARCH: ubyte = 2

// Per-line style flags stored in `lineFlags[]`
private const val LF_BOLD: ubyte = 0x01
private const val LF_H1: ubyte = 0x02
private const val LF_H2: ubyte = 0x04
private const val LF_HR: ubyte = 0x08
private const val LF_MONO: ubyte = 0x10

private const val MAX_VIS_LINKS: ubyte = 16

private const val POW10: uword[5] = [10000, 1000, 100, 10, 1]

// Packed selector tags for `sendScopedBlockCmd`: [len, ascii...] terminated by 0 (lives in .ovl0!)
@section(".ovl0")
private const val BLK_SEL_TAGS: ubyte[23] = [
    2, 0x68, 0x31,       // h1
    2, 0x68, 0x32,       // h2
    2, 0x68, 0x33,       // h3
    1, 0x70,             // p
    2, 0x6c, 0x69,       // li
    3, 0x70, 0x72, 0x65, // pre
    2, 0x68, 0x72,       // hr
    0
]

// Wire-format menu bar blob for `sysGuiSetMenu` (stored in process REU .reu_rodata!):
//   [menuCount, titleLen, title..., itemCount, (id, labelLen, label...)...]
@section(".reu_rodata")
private const val WEB_MENU_BLOB: ubyte[185] = [
    3,
    4, 0x46,0x69,0x6c,0x65, 6,                                          // "File" (6 items)
      1, 9,  0x4f,0x70,0x65,0x6e,0x20,0x28,0x46,0x31,0x29,              //   1: Open (F1)
      2, 10, 0x53,0x65,0x61,0x72,0x63,0x68,0x20,0x28,0x2f,0x29,         //   2: Search (/)
      3, 9,  0x42,0x61,0x63,0x6b,0x20,0x28,0x42,0x53,0x29,              //   3: Back (BS)
      4, 11, 0x52,0x65,0x6c,0x6f,0x61,0x64,0x20,0x28,0x46,0x35,0x29,    //   4: Reload (F5)
      5, 7,  0x57,0x65,0x6c,0x63,0x6f,0x6d,0x65,                        //   5: Welcome
      6, 5,  0x43,0x6c,0x6f,0x73,0x65,                                  //   6: Close
    4, 0x56,0x69,0x65,0x77, 4,                                          // "View" (4 items)
      20, 6, 0x52,0x65,0x61,0x64,0x65,0x72,                             //  20: Reader
      21, 9, 0x46,0x75,0x6c,0x6c,0x20,0x50,0x61,0x67,0x65,              //  21: Full Page
      22, 9, 0x4c,0x69,0x6e,0x6b,0x73,0x20,0x28,0x4c,0x29,              //  22: Links (L)
      23, 9, 0x4e,0x65,0x78,0x74,0x20,0x4c,0x69,0x6e,0x6b,              //  23: Next Link
    5, 0x53,0x69,0x74,0x65,0x73, 5,                                     // "Sites" (5 items)
      10, 11, 0x65,0x78,0x61,0x6d,0x70,0x6c,0x65,0x2e,0x63,0x6f,0x6d,   //  10: example.com
      11, 8,  0x36,0x38,0x6b,0x2e,0x6e,0x65,0x77,0x73,                  //  11: 68k.news
      12, 12, 0x66,0x72,0x6f,0x67,0x66,0x69,0x6e,0x64,0x2e,0x63,0x6f,0x6d, // 12: frogfind.com
      13, 12, 0x74,0x65,0x78,0x74,0x2e,0x6e,0x70,0x72,0x2e,0x6f,0x72,0x67, // 13: text.npr.org
      14, 8,  0x44,0x44,0x47,0x20,0x4c,0x69,0x74,0x65                   //  14: DDG Lite
]

// Exact ASCII 0x20..0x7F proportional advance widths matching `tools/gen_sysfont.py`
private const val WEB_FONT_WIDTHS: ubyte[96] = [
    4, 2, 4, 6, 6, 6, 6, 2, 3, 3, 6, 6, 3, 5, 2, 5,
    6, 4, 6, 6, 6, 6, 6, 6, 6, 6, 2, 3, 5, 5, 5, 6,
    7, 6, 6, 6, 6, 5, 5, 6, 6, 4, 5, 6, 5, 6, 6, 6,
    6, 6, 6, 6, 6, 6, 6, 8, 6, 6, 6, 3, 5, 3, 6, 6,
    3, 6, 6, 5, 6, 6, 4, 6, 6, 2, 3, 5, 2, 6, 6, 6,
    6, 6, 5, 5, 4, 6, 6, 6, 5, 6, 5, 4, 2, 4, 6, 6
]

// --- App state (.bss) ---

var win = GuiWindow()

@section(".bss") var iecDevice: ubyte = 0
@section(".bss") var iecUtf8Probed: bool = false
@section(".bss") var chan2Open: bool = false
@section(".bss") var isWelcomePage: bool = false
@section(".bss") var isPlainPage: bool = false
@section(".bss") var isLoading: bool = false
@section(".bss") var stopRequested: bool = false

@section(".bss") var viewMode: ubyte = 0
@section(".bss") var activeLinkScope: ubyte = 0
@section(".bss") var focusedLink: ubyte = 0
@section(".bss") var editMode: ubyte = 0
@section(".bss") var scrollPos: ubyte = 0

// Active URL & inline editor buffers (UTF-8/ASCII)
@section(".bss") var urlBuf: ubyte[128]
@section(".bss") var urlLen: ubyte = 0
@section(".bss") var editBuf: ubyte[128]
@section(".bss") var editLen: ubyte = 0
@section(".bss") var editPos: ubyte = 0

// 16-slot circular Back history in the process's REU bank (2 KiB REU, 0 B .bss!)
@section(".bss") var histTable: ReuSlotTable
@section(".bss") var histLens: ubyte[16]
@section(".bss") var histHead: ubyte = 0
@section(".bss") var histCount: ubyte = 0

// Detected GET search form on current page
@section(".bss") var hasSearchForm: bool = false
@section(".bss") var formActionBuf: ubyte[48]
@section(".bss") var formActionLen: ubyte = 0
@section(".bss") var formParamBuf: ubyte[20]
@section(".bss") var formParamLen: ubyte = 0

// Scratch & I/O buffers
@section(".bss") var redirBuf: ubyte[128]
@section(".bss") var redirLen: ubyte = 0
@section(".bss") var hrefBuf: ubyte[128]
@section(".bss") var hrefLen: ubyte = 0
@section(".bss") var cmdBuf: ubyte[80]
@section(".bss") var chunkBuf: ubyte[64]
@section(".bss") var runBuf: ubyte[64]
@section(".bss") var statusBuf: ubyte[48]
@section(".bss") var statusLen: ubyte = 0
@section(".bss") var lastHttpStatus: word = 0

// Wrapped visual line index in REU: 250 x 4 B ([startLo, startHi, len, flags]) = 1 KiB REU, 0 B .bss!
@section(".bss") var lineTable: ReuSlotTable
@section(".bss") var lineRec: ubyte[4]
@section(".bss") var lineCount: ubyte = 0

// On-screen visible link hitboxes populated during `redraw()` (zero hit-test re-walk!)
@section(".bss") var visLinkIdx: ubyte[16]
@section(".bss") var visLinkY: ubyte[16]
@section(".bss") var visLinkX0: uword[16]
@section(".bss") var visLinkX1: uword[16]
@section(".bss") var visLinkCount: ubyte = 0

// Active text-run state for `flushRun()` (avoids 7-arg 6502 register spills)
@section(".bss") private var runX: uword = 0
@section(".bss") private var runY: ubyte = 0
@section(".bss") private var runW: uword = 0
@section(".bss") private var runLen: ubyte = 0
@section(".bss") private var runStyle: ubyte = 0
@section(".bss") private var runLink: ubyte = 0

// --- Compact UTF-8/ASCII buffer helpers (zero 16-bit hardware division!) ---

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

private noinline fun appendBufBytes(var dst: ubyte[], start: ubyte, src: ubyte[], srcLen: ubyte, maxLen: ubyte): ubyte {
    var p: ubyte = start
    var i: ubyte = 0
    while (p < maxLen && i < srcLen) {
        dst[p] = src[i]
        p++; i++
    }
    dst[p] = 0
    return p
}

// POW10 subtraction formatter — avoids pulling in 444 B of `__udivmodhi4`/`__udivhi3`!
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

private noinline fun setStatusStr(s: string) {
    statusLen = setBufStr(statusBuf, s, 46)
}

private noinline fun parseSignedDec(buf: ubyte[], len: ubyte): word {
    var i: ubyte = 0
    while (i < len && (buf[i] == a' ' || buf[i] == 0x09)) i++
    if (i >= len) return -100
    var neg: bool = false
    if (buf[i] == a'-') { neg = true; i++ }
    else if (buf[i] == a'+') i++
    var acc: uword = 0
    var digits: ubyte = 0
    while (i < len && buf[i] >= a'0' && buf[i] <= a'9') {
        acc = (acc shl 3) + (acc shl 1) + (buf[i] - a'0').toUword()
        digits++
        i++
    }
    if (digits == 0) return -100
    val v: word = acc.toWord()
    return if (neg) 0 - v else v
}

// --- 3-slot circular Back history ---

private noinline fun histSlot(idx: ubyte): ubyte {
    var s: ubyte = histHead + idx
    if (s >= HIST_MAX) s = s - HIST_MAX
    return s
}

private noinline fun pushHistory() {
    if (urlLen == 0) return
    histTable.ensureAlloc(HIST_MAX, 128)
    var slot: ubyte = 0
    if (histCount < HIST_MAX) {
        slot = histSlot(histCount)
        histCount++
    } else {
        slot = histHead
        histHead++
        if (histHead >= HIST_MAX) histHead = 0
    }
    val n: ubyte = if (urlLen < URL_MAX) urlLen else URL_MAX
    histTable.writeSlot(slot, urlBuf, n)
    histLens[slot] = n
}

private noinline fun popHistoryToUrl(): bool {
    if (histCount == 0) return false
    histCount--
    val slot: ubyte = histSlot(histCount)
    val len: ubyte = histLens[slot]
    val n: ubyte = if (len < URL_MAX) len else URL_MAX
    if (n > 0) {
        histTable.readSlot(slot, urlBuf, n)
    }
    urlBuf[n] = 0
    urlLen = n
    return true
}

// --- Proportional word-wrapping layout (Overlay 3) & rendering (Overlay 2) ---

private const val OVL_NET: ubyte = 0
private const val OVL_NAV: ubyte = 1
private const val OVL_DRAW: ubyte = 2
private const val OVL_LAYOUT: ubyte = 3

private noinline fun utf8Step(b0: ubyte): ubyte {
    if ((b0 & 0x80) == 0) return 1
    if ((b0 & 0xe0) == 0xc0) return 2
    if ((b0 & 0xf0) == 0xe0) return 3
    return 1
}

private noinline fun styleFromFlags(flags: ubyte): ubyte {
    if ((flags & LF_MONO) != 0) return FontStyle.MONO
    if ((flags & (LF_BOLD | LF_H1 | LF_H2)) != 0) return FontStyle.BOLD
    return FontStyle.NORMAL
}

private noinline fun charAdvancePx(b0: ubyte, style: ubyte): ubyte {
    if ((style & FontStyle.MONO) != 0) return 6
    if (b0 >= 0x20 && b0 <= 0x7f) {
        var adv: ubyte = WEB_FONT_WIDTHS[b0 - 0x20]
        if ((style & FontStyle.BOLD) != 0 && b0 != 0x20 && adv < 8) adv++
        return adv
    }
    if ((b0 & 0xc0) == 0x80) return 0
    return if ((style & FontStyle.BOLD) != 0) 7 else 6
}

private noinline fun applyTokenFlags(flags: ubyte, tok: ubyte): ubyte {
    if (tok == WEB_TOK_H1) return (flags & ~LF_H2) | LF_H1
    if (tok == WEB_TOK_H2) return (flags & ~LF_H1) | LF_H2
    if (tok == WEB_TOK_MONO_ON) return flags | LF_MONO
    if (tok == WEB_TOK_MONO_OFF) return flags & ~LF_MONO
    return flags
}

@section(".ovl3")
private fun writeLineRec(idx: ubyte, start: uword, len: ubyte, flags: ubyte) {
    lineRec[0] = start.lo
    lineRec[1] = start.hi
    lineRec[2] = len
    lineRec[3] = flags
    lineTable.writeSlot(idx, lineRec, 4)
}

@section(".ovl3")
private fun layoutDocumentOvl() {
    lineTable.ensureAlloc(MAX_LINES, 4)
    lineCount = 0
    var pos: uword = 0
    var curFlags: ubyte = 0

    while (pos < webDocLen && lineCount < MAX_LINES) {
        while (pos < webDocLen) {
            val b: ubyte = webDocByteAt(pos)
            if (b >= 0x20 || b == WEB_TOK_NL || b == WEB_TOK_HR) break
            curFlags = applyTokenFlags(curFlags, b)
            pos++
        }
        if (pos >= webDocLen) break

        if (webDocByteAt(pos) == WEB_TOK_HR) {
            writeLineRec(lineCount, pos, 0, LF_HR)
            lineCount++
            pos++
            if (pos < webDocLen && webDocByteAt(pos) == WEB_TOK_NL) pos++
            continue
        }

        if (webDocByteAt(pos) == WEB_TOK_NL) {
            writeLineRec(lineCount, pos, 0, 0)
            lineCount++
            pos++
            curFlags = curFlags & ~(LF_H1 | LF_H2)
            continue
        }

        val startPos: uword = pos
        val startFlags: ubyte = curFlags
        var curW: uword = 0
        var lastSpacePos: uword = 0xffff
        var lastSpaceFlags: ubyte = 0
        var endPos: uword = pos
        var wrapped: bool = false

        while (pos < webDocLen) {
            if (pos - startPos >= 240) { endPos = pos; wrapped = true; break }
            val b: ubyte = webDocByteAt(pos)
            if (b == WEB_TOK_NL) {
                endPos = pos; pos++
                curFlags = curFlags & ~(LF_H1 | LF_H2)
                wrapped = true; break
            }
            if (b == WEB_TOK_HR) { endPos = pos; wrapped = true; break }
            if (b < 0x20) { curFlags = applyTokenFlags(curFlags, b); pos++; continue }

            val step: ubyte = utf8Step(b)
            val cw: ubyte = charAdvancePx(b, styleFromFlags(curFlags))
            if (curW + cw.toUword() > VIEW_W && pos > startPos) {
                if (lastSpacePos != 0xffff) {
                    endPos = lastSpacePos
                    pos = lastSpacePos + 1
                    curFlags = lastSpaceFlags
                } else {
                    endPos = pos
                }
                wrapped = true; break
            }

            if (b == a' ') { lastSpacePos = pos; lastSpaceFlags = curFlags }
            curW = curW + cw.toUword()
            pos = if (pos + step.toUword() <= webDocLen) pos + step.toUword() else webDocLen
            endPos = pos
        }

        writeLineRec(lineCount, startPos, (endPos - startPos).toUbyte(), startFlags)
        lineCount++
        if (!wrapped) break
    }

    if (lineCount <= VISIBLE_LINES) {
        scrollPos = 0
    } else if (scrollPos > lineCount - VISIBLE_LINES) {
        scrollPos = lineCount - VISIBLE_LINES
    }
}

private noinline fun layoutDocument() {
    val prev: ubyte = procOvlEnter(OVL_LAYOUT)
    defer { procOvlLeave(prev) }
    layoutDocumentOvl()
}

// --- Rendering & on-screen hitbox capture (Overlay 2) ---

// Helper replacing `DrawBatch.text` (370 B) with single `textBytes` path.
@section(".ovl2")
private fun drawStr(var b: DrawBatch^, x: uword, y: ubyte, s: string, style: ubyte) {
    val n: ubyte = setBufStr(runBuf, s, 60)
    b.textBytes(x, y, runBuf, 0, n, style)
}

@section(".ovl2")
private fun drawUrlBar(var b: DrawBatch^) {
    b.line(1, 15, WIN_W_PX - 2, 15, GuiDrawMode.SET)
    b.box(BACK_BTN_X, 1, BACK_BTN_W, 13, if (histCount > 0) GuiBoxStyle.RAISED else GuiBoxStyle.SINGLE)
    drawStr(b, BACK_BTN_X + 5, 4, a"<", if (histCount > 0) FontStyle.BOLD else FontStyle.NORMAL)

    val boxW: uword = if (hasSearchForm) URL_BOX_W_FIND else URL_BOX_W
    val visChars: ubyte = if (hasSearchForm) URL_VIS_CHARS_FIND else URL_VIS_CHARS
    if (editMode != EDIT_NONE) {
        b.box(URL_BOX_X, 1, boxW, 13, GuiBoxStyle.SUNKEN)
        var start: ubyte = if (editPos > visChars) editPos - visChars else 0
        var visLen: ubyte = editLen - start
        if (visLen > visChars) visLen = visChars
        // Build cursor-injected slice in runBuf (eliminates 347 B textWithCursorSlice!)
        var p: ubyte = 0
        var i: ubyte = 0
        while (i < visLen) {
            if (start + i == editPos) { runBuf[p] = a'_'; p++ }
            runBuf[p] = editBuf[start + i]
            p++; i++
        }
        if (editPos >= start + visLen) { runBuf[p] = a'_'; p++ }
        b.textBytes(URL_BOX_X + 3, 4, runBuf, 0, p, FontStyle.NORMAL)
    } else {
        b.box(URL_BOX_X, 1, boxW, 13, GuiBoxStyle.SINGLE)
        if (urlLen > visChars) {
            val tailChars: ubyte = visChars - 3
            val start: ubyte = urlLen - tailChars
            drawStr(b, URL_BOX_X + 3, 4, a"...", FontStyle.NORMAL)
            b.textBytes(URL_BOX_X + 3 + 9, 4, urlBuf, start, tailChars, FontStyle.NORMAL)
        } else if (urlLen > 0) {
            b.textBytes(URL_BOX_X + 3, 4, urlBuf, 0, urlLen, FontStyle.NORMAL)
        } else {
            drawStr(b, URL_BOX_X + 3, 4, a"http://...", FontStyle.NORMAL)
        }
    }

    if (hasSearchForm) {
        b.box(FIND_BTN_X, 1, FIND_BTN_W, 13, GuiBoxStyle.RAISED)
        drawStr(b, FIND_BTN_X + 3, 4, a"Find", FontStyle.NORMAL)
    }

    b.box(GO_BTN_X, 1, 26, 13, GuiBoxStyle.RAISED)
    var gx: uword = GO_BTN_X + 6
    var gl: string = a"Go"
    if (isLoading) { gx = GO_BTN_X + 9; gl = a"X" }
    else if (editMode == EDIT_SEARCH) { gx = GO_BTN_X + 7; gl = a"?" }
    drawStr(b, gx, 4, gl, FontStyle.BOLD)
}

@section(".ovl2")
private fun flushRun(var b: DrawBatch^) {
    if (runLen == 0) return
    var st: ubyte = runStyle
    if (runLink != WEB_LINK_NONE) {
        if (visLinkCount < MAX_VIS_LINKS) {
            visLinkIdx[visLinkCount] = runLink
            visLinkY[visLinkCount] = runY
            visLinkX0[visLinkCount] = runX
            visLinkX1[visLinkCount] = runX + runW
            visLinkCount++
        }
        if (runLink == focusedLink) {
            b.fillRect(runX, runY, runW, 8, GuiDrawMode.SET)
            st = st | FontStyle.INVERT
        } else if (runW > 1) {
            b.line(runX, runY + 7, runX + runW - 1, runY + 7, GuiDrawMode.SET)
        }
    }
    b.textBytes(runX, runY, runBuf, 0, runLen, st)
    runX = runX + runW
    runLen = 0
    runW = 0
}

@section(".ovl2")
private fun drawDocLine(var b: DrawBatch^, idx: ubyte, ry: ubyte) {
    lineTable.readSlot(idx, lineRec, 4)
    val start: uword = uword(lineRec[1], lineRec[0])
    val len: ubyte = lineRec[2]
    val flags0: ubyte = lineRec[3]
    if ((flags0 & LF_HR) != 0) {
        b.line(VIEW_X, ry + 4, VIEW_X + VIEW_W - 2, ry + 4, GuiDrawMode.SET)
        return
    }
    if (len == 0) return
    val end: uword = start + len.toUword()

    runX = VIEW_X
    runY = ry
    runW = 0
    runLen = 0
    var flags: ubyte = flags0
    runStyle = styleFromFlags(flags)
    runLink = WEB_LINK_NONE
    var p: uword = start

    while (p < end) {
        val ch: ubyte = webDocByteAt(p)
        if (ch < 0x20) {
            val nextFlags: ubyte = applyTokenFlags(flags, ch)
            val nextStyle: ubyte = styleFromFlags(nextFlags)
            if (nextStyle != runStyle) flushRun(b)
            flags = nextFlags
            runStyle = nextStyle
            p++
            continue
        }
        val nextLink: ubyte = webLinkAtOffset(p)
        val step: ubyte = utf8Step(ch)
        if (nextLink != runLink || runLen + step > 62) flushRun(b)
        runLink = nextLink
        val cw: ubyte = charAdvancePx(ch, runStyle)
        var k: ubyte = 0
        while (k < step && p < end) {
            runBuf[runLen] = webDocByteAt(p)
            runLen++
            p++
            k++
        }
        runW = runW + cw.toUword()
    }
    flushRun(b)

    if ((flags0 & LF_H1) != 0) {
        b.line(VIEW_X, ry + 8, VIEW_X + VIEW_W - 2, ry + 8, GuiDrawMode.SET)
    }
}

@section(".ovl2")
private fun drawStatusBar(var b: DrawBatch^) {
    b.line(1, STATUS_Y, WIN_W_PX - 2, STATUS_Y, GuiDrawMode.SET)
    var visLen: ubyte = if (statusLen > 44) 44 else statusLen
    b.textBytes(6, STATUS_Y + 3, statusBuf, 0, visLen, FontStyle.NORMAL)
    val gx: uword = WIN_W_PX - 4
    b.line(gx - 4, 156, gx, 152, GuiDrawMode.SET)
    b.line(gx - 2, 156, gx, 154, GuiDrawMode.SET)
}

@section(".ovl2")
private fun redrawOvl() {
    visLinkCount = 0
    win.draw {
        clear(win.fgBg)
        cellColor(0, 0, WIN_W_COLS, 2, guiColor(GuiColor.BLUE, GuiColor.WHITE))
        drawUrlBar(this)
        var vis: ubyte = 0
        while (vis < VISIBLE_LINES) {
            val idx: ubyte = scrollPos + vis
            if (idx >= lineCount) break
            drawDocLine(this, idx, VIEW_Y + (vis * LINE_H))
            vis++
        }
        scrollBar(SB_X, SB_Y, SB_H, lineCount, VISIBLE_LINES, scrollPos)
        drawStatusBar(this)
    }
}

private noinline fun redraw() {
    val prev: ubyte = procOvlEnter(OVL_DRAW)
    defer { procOvlLeave(prev) }
    redrawOvl()
}

private noinline fun hitTestLink(clickX: uword, clickY: ubyte): ubyte {
    var i: ubyte = 0
    while (i < visLinkCount) {
        val y0: ubyte = visLinkY[i]
        if (clickY >= y0 && clickY < y0 + LINE_H &&
            clickX >= visLinkX0[i] && clickX < visLinkX1[i]
        ) {
            return visLinkIdx[i]
        }
        i++
    }
    return WEB_LINK_NONE
}

private noinline fun scrollToLink(linkIdx: ubyte) {
    if (linkIdx >= webLinkCount || lineCount <= VISIBLE_LINES) return
    val targetOff: uword = webLinkGetStart(linkIdx)
    var i: ubyte = 0
    while (i < lineCount) {
        lineTable.readSlot(i, lineRec, 4)
        val s: uword = uword(lineRec[1], lineRec[0])
        if (targetOff >= s && targetOff < s + lineRec[2].toUword()) {
            if (i < scrollPos) {
                scrollPos = i
            } else if (i >= scrollPos + VISIBLE_LINES) {
                var nextPos: ubyte = i - VISIBLE_LINES + 1
                if (nextPos > lineCount - VISIBLE_LINES) nextPos = lineCount - VISIBLE_LINES
                scrollPos = nextPos
            }
            return
        }
        i++
    }
}

// --- Meatloaf IEC / UTF-8 HTTP + `hq` transport (Overlay 0) ---

private noinline fun closeChannel2() {
    if (chan2Open) {
        guiIecOpClose(iecDevice, 2)
        chan2Open = false
    }
}

private noinline fun checkCancelEvents() {
    while (sysGuiPollEventRaw()) {
        val t: ubyte = guiSysEventBuf.type
        if (t == GuiEventType.CLOSE) {
            stopRequested = true
            closeChannel2()
            win.close()
            return
        }
        if ((t == GuiEventType.KEY_DOWN && guiSysEventBuf.param.lo == GuiKey.ESC) ||
            (t == GuiEventType.MOUSE_DOWN && guiSysEventBuf.y < 15 && guiSysEventBuf.x >= GO_BTN_X)
        ) {
            stopRequested = true
            return
        }
    }
}

@section(".ovl0")
private fun iecWriteCh15(s: string): ubyte {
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
private fun iecReadChunk(channel: ubyte, maxLen: ubyte): uword {
    sysGuiBatchLock()
    val r: uword = guiIecOpRead(iecDevice, channel, maxLen)
    val got: ubyte = r.lo
    var i: ubyte = 0
    while (i < got && i < 64) {
        chunkBuf[i] = guiSysBatchBuf[i.toUword()]
        i++
    }
    sysGuiBatchUnlock()
    return r
}

@section(".ovl0")
private fun probeMeatloafUtf8() {
    if (iecUtf8Probed) return
    iecUtf8Probed = true
    if (iecWriteCh15(a"X?") != 0) return
    val r1: uword = iecReadChunk(15, 32)
    if (r1.lo < 2 || chunkBuf[0] != a'0' || chunkBuf[1] != a'9') return
    if (iecWriteCh15(a"UTF8:1") != 0) return
    iecReadChunk(15, 32)
}

// Write a raw UTF-8/ASCII command + CR ($0D) to Meatloaf HTTP ch 2.
@section(".ovl0")
private fun mlWriteCmdBytes(src: ubyte[], len: ubyte): ubyte {
    var tries: ubyte = 0
    while (tries < 60 && !stopRequested) {
        sysGuiBatchLock()
        var i: ubyte = 0
        while (i < len && i < 240) {
            guiSysBatchBuf[i.toUword()] = src[i]
            i++
        }
        guiSysBatchBuf[i.toUword()] = 0x0d
        val err: ubyte = guiIecOpWrite(iecDevice, 2, i + 1)
        sysGuiBatchUnlock()
        if (err == 0) return 0
        if (err != 1) return err
        checkCancelEvents()
        sysSleep(5)
        tries++
    }
    return if (stopRequested) 3 else 1
}

@section(".ovl0")
private fun mlWriteCmd(s: string): ubyte {
    val len: ubyte = setBufStr(cmdBuf, s, 78)
    return mlWriteCmdBytes(cmdBuf, len)
}

@section(".ovl0")
private fun mlOpenUrl(src: ubyte[], len: ubyte): ubyte {
    sysGuiBatchLock()
    var i: ubyte = 0
    while (i < len && i < 250) {
        guiSysBatchBuf[i.toUword()] = src[i]
        i++
    }
    val err: ubyte = guiIecOpOpen(iecDevice, 2, i)
    sysGuiBatchUnlock()
    if (err == 0) chan2Open = true
    return err
}

// Read up to 64 bytes from ch 2, retrying on busy/timeout while polling cancel events.
@section(".ovl0")
private fun iecReadCh2Retry(): uword {
    var tries: ubyte = 0
    while (!stopRequested) {
        val r: uword = iecReadChunk(2, 64)
        val err: ubyte = r.hi ushr 4
        if (r.lo == 0 && (err == 1 || err == 2) && tries < 60) {
            tries++
            checkCancelEvents()
            sysSleep(5)
            continue
        }
        return r
    }
    return uword(0x30, 0)
}

@section(".ovl0")
private fun mlReadShortVal(var dst: ubyte[], maxLen: ubyte): ubyte {
    var outLen: ubyte = 0
    while (!stopRequested) {
        val r: uword = iecReadCh2Retry()
        val got: ubyte = r.lo
        var i: ubyte = 0
        while (i < got) {
            val c: ubyte = chunkBuf[i]
            if (c == 0x0d || c == 0x0a) {
                if (outLen > 0) break
            } else if (outLen < maxLen) {
                dst[outLen] = c
                outLen++
            }
            i++
        }
        if ((r.hi ushr 4) != 0 || (r.hi & 1) != 0 || got == 0) break
    }
    dst[outLen] = 0
    return outLen
}

@section(".ovl0")
private fun mlReadIntCmd(cmd: string): word {
    if (mlWriteCmd(cmd) != 0) return -100
    val n: ubyte = mlReadShortVal(redirBuf, 16)
    if (n == 0) return -100
    return parseSignedDec(redirBuf, n)
}

@section(".ovl0")
private fun mlReadHeaders(wantLocation: bool): bool {
    redirLen = 0
    redirBuf[0] = 0
    var isPlain: bool = false
    if (mlWriteCmd(a"r-h") != 0) return false

    var hdrLen: ubyte = 0
    while (!stopRequested) {
        val r: uword = iecReadChunk(2, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi
        var k: ubyte = 0
        while (k < got) {
            val ch: ubyte = chunkBuf[k]
            if (ch == 0x0d || ch == 0x0a) {
                if (hdrLen > 0) {
                    if (wantLocation && webStartsWithCase(editBuf, hdrLen, a"location:")) {
                        var s: ubyte = 9
                        while (s < hdrLen && editBuf[s] == a' ') s++
                        var d: ubyte = 0
                        while (s < hdrLen && d < URL_MAX) { redirBuf[d] = editBuf[s]; d++; s++ }
                        redirBuf[d] = 0; redirLen = d
                    } else if (webStartsWithCase(editBuf, hdrLen, a"content-type:")) {
                        var s: ubyte = 13
                        while (s < hdrLen && editBuf[s] == a' ') s++
                        if (webStartsWithCaseAt(editBuf, s, hdrLen - s, a"text/plain")) isPlain = true
                    }
                    hdrLen = 0
                }
            } else if (hdrLen < 126) {
                editBuf[hdrLen] = ch
                hdrLen++
            }
            k++
        }
        if ((hi ushr 4) != 0 || (hi & 1) != 0 || got == 0) break
    }
    return isPlain
}

// Stream active ch 2 view into `web_doc` (0=title, 1=tags, 2=blocks, 3=links, 4=linksOnly, 5=plain).
@section(".ovl0")
private fun streamCh2IntoDoc(kind: ubyte) {
    while (!stopRequested) {
        val r: uword = iecReadCh2Retry()
        val got: ubyte = r.lo
        if (got > 0) {
            if (kind == 0) webDocFeedTitleChunk(chunkBuf, got)
            else if (kind == 1) webDocFeedTagsChunk(chunkBuf, got)
            else if (kind == 2) webDocFeedBlocksChunk(chunkBuf, got)
            else if (kind == 3) webDocFeedLinksChunk(chunkBuf, got)
            else if (kind == 4) webDocFeedLinksOnlyChunk(chunkBuf, got)
            else if (!webDocFeedPlainChunk(chunkBuf, got)) break
        }
        checkCancelEvents()
        if ((r.hi ushr 4) != 0 || (r.hi & 1) != 0 || got == 0) break
    }
}

@section(".ovl0")
private fun appendScopePrefix(start: ubyte, scope: ubyte): ubyte {
    if (scope == SCOPE_ARTICLE) return appendBufStr(cmdBuf, start, a"article ", 78)
    if (scope == SCOPE_MAIN) return appendBufStr(cmdBuf, start, a"main ", 78)
    return start
}

// Dynamically build `hq[*]:tag <scope> h1,...` or `hq[*] <scope> h1,...` in `cmdBuf`.
@section(".ovl0")
private fun sendScopedBlockCmd(isTag: bool, scope: ubyte): ubyte {
    var p: ubyte = setBufStr(cmdBuf, if (isTag) a"hq[*]:tag " else a"hq[*] ", 78)
    var ti: ubyte = 0
    while (BLK_SEL_TAGS[ti] != 0) {
        if (ti > 0 && p < 78) { cmdBuf[p] = a','; p++ }
        p = appendScopePrefix(p, scope)
        val tlen: ubyte = BLK_SEL_TAGS[ti]
        ti++
        var k: ubyte = 0
        while (k < tlen && p < 78) { cmdBuf[p] = BLK_SEL_TAGS[ti + k]; p++; k++ }
        ti = ti + tlen
    }
    return mlWriteCmdBytes(cmdBuf, p)
}

@section(".ovl1")
private fun setPresetUrlOvl(var dst: ubyte[], idx: ubyte): ubyte {
    if (idx == 0) return setBufStr(dst, a"http://example.com", URL_MAX)
    if (idx == 1) return setBufStr(dst, a"http://68k.news", URL_MAX)
    if (idx == 2) return setBufStr(dst, a"http://frogfind.com", URL_MAX)
    if (idx == 3) return setBufStr(dst, a"https://text.npr.org", URL_MAX)
    return setBufStr(dst, a"https://lite.duckduckgo.com/lite/", URL_MAX)
}

private noinline fun setPresetUrl(var dst: ubyte[], idx: ubyte): ubyte {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    return setPresetUrlOvl(dst, idx)
}

private noinline fun updateDoneStatus() {
    var p: ubyte = 0
    if (webTitleLen > 0) {
        p = appendBufBytes(statusBuf, 0, webTitleBuf, webTitleLen, 22)
        p = appendBufStr(statusBuf, p, a" ", 46)
    }
    p = appendBufDec(statusBuf, p, lineCount.toUword(), 46)
    p = appendBufStr(statusBuf, p, a"L", 46)
    if (webLinkCount > 0) {
        p = appendBufStr(statusBuf, p, a" ", 46)
        p = appendBufDec(statusBuf, p, webLinkCount.toUword(), 46)
        p = appendBufStr(statusBuf, p, a"lnk", 46)
    }
    if (hasSearchForm) p = appendBufStr(statusBuf, p, a" /:Find", 46)
    statusLen = p
}

@section(".ovl0")
private fun probeSearchForm() {
    hasSearchForm = false
    formActionLen = 0
    formParamLen = 0
    if (mlWriteCmd(a"hq@name form input[type=search],form input[type=text],form input[name=q]") != 0) return
    formParamLen = mlReadShortVal(formParamBuf, 19)
    if (formParamLen == 0) return
    if (mlWriteCmd(a"hq@action form") == 0) {
        formActionLen = mlReadShortVal(formActionBuf, 47)
    }
    hasSearchForm = true
}

@section(".ovl0")
private fun extractHtmlViaHqOvl(probeTitleAndForm: bool) {
    focusedLink = WEB_LINK_NONE
    scrollPos = 0

    if (probeTitleAndForm) {
        webDocReset()
        setStatusStr(a"Parsing DOM...")
        redraw()
        if (mlWriteCmd(a"hq title") == 0) {
            streamCh2IntoDoc(0)
            webDocFinishTitle()
        }
        probeSearchForm()
    }

    if (viewMode == VIEW_LINKS) {
        activeLinkScope = SCOPE_ALL
        setStatusStr(a"Loading links...")
        redraw()
        webDocBeginLinksOnly()
        if (mlWriteCmd(a"hq[*] a[href]") == 0) streamCh2IntoDoc(4)
        webDocFinishLinksOnly()
        layoutDocument()
        return
    }

    var scope: ubyte = SCOPE_ALL
    if (viewMode == VIEW_READER) {
        if (mlReadIntCmd(a"hq? article") > 0) scope = SCOPE_ARTICLE
        else if (mlReadIntCmd(a"hq? main") > 0) scope = SCOPE_MAIN
    }

    setStatusStr(a"Extracting...")
    redraw()

    webDocBeginTags()
    if (sendScopedBlockCmd(true, scope) == 0) streamCh2IntoDoc(1)
    webDocFinishTags()

    webDocBeginBlocks()
    if (sendScopedBlockCmd(false, scope) == 0) streamCh2IntoDoc(2)
    webDocFinishBlocks()

    // Fallback for link/table-only pages (DuckDuckGo Lite, FrogFind, etc.)
    if (webDocLen < 48) {
        activeLinkScope = SCOPE_ALL
        webDocBeginLinksOnly()
        if (mlWriteCmd(a"hq[*] a[href]") == 0) streamCh2IntoDoc(4)
        webDocFinishLinksOnly()
        layoutDocument()
        return
    }

    activeLinkScope = scope
    webDocBeginLinks()
    var lp: ubyte = setBufStr(cmdBuf, a"hq[*] ", 78)
    lp = appendScopePrefix(lp, scope)
    lp = appendBufStr(cmdBuf, lp, a"a[href]", 78)
    if (mlWriteCmdBytes(cmdBuf, lp) == 0) streamCh2IntoDoc(3)
    webDocFinishLinks()

    layoutDocument()
}

private noinline fun extractHtmlViaHq(probeTitleAndForm: bool) {
    val prev: ubyte = procOvlEnter(OVL_NET)
    defer { procOvlLeave(prev) }
    extractHtmlViaHqOvl(probeTitleAndForm)
}

@section(".ovl0")
private fun queryLinkHrefOvl(linkIdx: ubyte): bool {
    hrefLen = 0
    hrefBuf[0] = 0
    if (linkIdx >= webLinkCount) return false

    if (isWelcomePage) {
        hrefLen = setPresetUrl(hrefBuf, webLinkGetDomIdx(linkIdx).lo)
        return hrefLen > 0
    }

    if (!chan2Open) return false
    var p: ubyte = setBufStr(cmdBuf, a"hq[", 78)
    p = appendBufDec(cmdBuf, p, webLinkGetDomIdx(linkIdx), 78)
    p = appendBufStr(cmdBuf, p, a"]@href ", 78)
    p = appendScopePrefix(p, activeLinkScope)
    p = appendBufStr(cmdBuf, p, a"a[href]", 78)
    if (mlWriteCmdBytes(cmdBuf, p) != 0) return false
    hrefLen = mlReadShortVal(hrefBuf, URL_MAX)
    return hrefLen > 0
}

private noinline fun queryLinkHref(linkIdx: ubyte): bool {
    val prev: ubyte = procOvlEnter(OVL_NET)
    defer { procOvlLeave(prev) }
    return queryLinkHrefOvl(linkIdx)
}

// --- Built-in offline welcome page with clickable preset links (Overlay 1) ---

@section(".ovl1")
private fun appendWelcomeLink(label: string, idx: uword) {
    webDocAppendStr(u"• ")
    val s: uword = webDocLen
    webDocAppendStr(label)
    webDocAddLink(s, webDocLen, idx)
    webDocAppendTok(WEB_TOK_NL)
}

@section(".ovl1")
private fun loadBuiltInWelcomeOvl() {
    closeChannel2()
    isWelcomePage = true
    isPlainPage = false
    hasSearchForm = false
    focusedLink = WEB_LINK_NONE
    urlLen = setBufStr(urlBuf, a"about:wolin", URL_MAX)

    webDocReset()
    webTitleLen = setBufStr(webTitleBuf, a"Wolin Web", WEB_TITLE_CAP)

    webDocAppendTok(WEB_TOK_H1)
    webDocAppendStr(a"Wolin Web\n\n")
    webDocAppendStr(a"Meatloaf hq HTML5 browser (UTF-8).\n\n")
    webDocAppendTok(WEB_TOK_H2)
    webDocAppendStr(a"Quick Links\n")
    appendWelcomeLink(a"Example Domain", 0)
    appendWelcomeLink(a"68k.news", 1)
    appendWelcomeLink(a"FrogFind Search", 2)
    appendWelcomeLink(a"NPR Text", 3)
    appendWelcomeLink(a"DuckDuckGo Lite", 4)
    webDocAppendTok(WEB_TOK_HR)
    webDocAppendTok(WEB_TOK_NL)
    webDocAppendStr(u"Click links or N/P+Ret; <:Back F1:URL /:Find")

    layoutDocument()
    scrollPos = 0
    lastHttpStatus = 0
    setStatusStr(a"Ready  (click a link or press F1)")
}

private noinline fun loadBuiltInWelcome() {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    loadBuiltInWelcomeOvl()
}

@section(".ovl0")
private fun finishLoadErr(msg: string) {
    closeChannel2()
    isLoading = false
    setStatusStr(msg)
    redraw()
}

@section(".ovl0")
private fun fetchCurrentUrlOvl() {
    editMode = EDIT_NONE
    if (urlLen == 0) return
    if (webStartsWithCase(urlBuf, urlLen, a"about:")) {
        loadBuiltInWelcome()
        redraw()
        return
    }
    urlLen = webNormalizeUrl(urlBuf, urlLen, URL_MAX)
    if (urlLen == 0) return

    closeChannel2()
    isWelcomePage = false
    isPlainPage = false
    hasSearchForm = false
    isLoading = true
    stopRequested = false
    lastHttpStatus = 0
    setStatusStr(a"Connecting...")
    redraw()

    probeMeatloafUtf8()

    var hops: ubyte = 0
    while (hops < 4 && !stopRequested) {
        if (mlOpenUrl(urlBuf, urlLen) != 0) {
            finishLoadErr(a"IEC open error")
            return
        }
        var wErr: ubyte = mlWriteCmd(a"m get")
        if (wErr == 0) wErr = mlWriteCmd(a"h accept: text/html,text/plain;q=0.9")
        if (wErr == 0) wErr = mlWriteCmd(a"h accept-encoding: identity")
        if (wErr == 0) wErr = mlWriteCmd(a"h user-agent: WolinWeb/0.2")
        if (wErr == 0) wErr = mlWriteCmd(a"s")
        if (wErr != 0) {
            finishLoadErr(a"IEC send error")
            return
        }

        val st: word = mlReadIntCmd(a"status")
        lastHttpStatus = st

        if (st == 301 || st == 302 || st == 303 || st == 307 || st == 308) {
            mlReadHeaders(true)
            closeChannel2()
            val resolved: ubyte = webResolveUrl(urlBuf, urlLen, redirBuf, redirLen, hrefBuf, URL_MAX)
            if (resolved == 0) {
                finishLoadErr(a"Bad redirect")
                return
            }
            urlLen = appendBufBytes(urlBuf, 0, hrefBuf, resolved, URL_MAX)
            setStatusStr(a"Redirecting...")
            redraw()
            hops++
            continue
        }

        if (st == 200) {
            isPlainPage = mlReadHeaders(false)
            if (isPlainPage) {
                webDocReset()
                webDocBeginPlain()
                if (mlWriteCmd(a"r-b") == 0) streamCh2IntoDoc(5)
                webDocFinishPlain()
                closeChannel2()
                layoutDocument()
            } else {
                extractHtmlViaHqOvl(true)
            }
            isLoading = false
            updateDoneStatus()
            redraw()
            return
        }

        closeChannel2()
        var p: ubyte = setBufStr(statusBuf, a"HTTP/Err ", 46)
        if (st < 0) {
            statusBuf[p] = a'-'; p++
            statusLen = appendBufDec(statusBuf, p, (0 - st).toUword(), 46)
        } else {
            statusLen = appendBufDec(statusBuf, p, st.toUword(), 46)
        }
        isLoading = false
        redraw()
        return
    }

    finishLoadErr(a"Too many redirects")
}

private noinline fun fetchCurrentUrl() {
    val prev: ubyte = procOvlEnter(OVL_NET)
    defer { procOvlLeave(prev) }
    fetchCurrentUrlOvl()
}

private noinline fun navigateToUrl(newUrl: ubyte[], newLen: ubyte) {
    if (newLen == 0) return
    pushHistory()
    urlLen = appendBufBytes(urlBuf, 0, newUrl, newLen, URL_MAX)
    fetchCurrentUrl()
}

@section(".ovl1")
private fun followLinkOvl(linkIdx: ubyte) {
    if (linkIdx >= webLinkCount) return
    focusedLink = linkIdx
    setStatusStr(a"Following link...")
    redraw()

    if (!queryLinkHref(linkIdx)) {
        setStatusStr(a"No href")
        redraw()
        return
    }

    var resolved: ubyte = 0
    if (isWelcomePage) {
        resolved = appendBufBytes(redirBuf, 0, hrefBuf, hrefLen, URL_MAX)
    } else {
        resolved = webResolveUrl(urlBuf, urlLen, hrefBuf, hrefLen, redirBuf, URL_MAX)
    }
    if (resolved == 0) {
        setStatusStr(a"Unsupported link")
        redraw()
        return
    }
    navigateToUrl(redirBuf, resolved)
}

@section(".ovl1")
private fun focusNextLinkOvl(delta: word) {
    if (webLinkCount == 0) {
        setStatusStr(a"No links")
        redraw()
        return
    }
    var next: word = 0
    if (focusedLink == WEB_LINK_NONE) {
        next = if (delta >= 0) 0 else (webLinkCount - 1).toWord()
    } else {
        next = focusedLink.toWord() + delta
    }
    if (next < 0) next = (webLinkCount - 1).toWord()
    if (next >= webLinkCount.toWord()) next = 0
    focusedLink = next.toUbyte()
    scrollToLink(focusedLink)

    if (queryLinkHref(focusedLink)) {
        val p: ubyte = setBufStr(statusBuf, a"-> ", 46)
        statusLen = appendBufBytes(statusBuf, p, hrefBuf, hrefLen, 46)
    }
    redraw()
}

private noinline fun followLink(linkIdx: ubyte) {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    followLinkOvl(linkIdx)
}

private noinline fun focusNextLink(delta: word) {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    focusNextLinkOvl(delta)
}

private noinline fun switchViewMode(newMode: ubyte) {
    viewMode = newMode
    if (chan2Open && !isPlainPage && !isWelcomePage) {
        extractHtmlViaHq(false)
        updateDoneStatus()
    } else {
        setStatusStr(if (newMode == VIEW_LINKS) a"View: Links" else a"View updated")
    }
    redraw()
}

// --- Top bar editor (URL & Search — Overlay 1) ---

@section(".ovl1")
private fun enterEditUrlOvl() {
    editLen = appendBufBytes(editBuf, 0, urlBuf, urlLen, URL_MAX)
    editPos = editLen
    editMode = EDIT_URL
    setStatusStr(a"URL: Return=Go Esc=Cancel")
    redraw()
}

@section(".ovl1")
private fun enterEditSearchOvl() {
    if (!hasSearchForm) {
        setStatusStr(a"No search form")
        redraw()
        return
    }
    editBuf[0] = 0
    editLen = 0
    editPos = 0
    editMode = EDIT_SEARCH
    setStatusStr(a"Find: Return=Go Esc=Cancel")
    redraw()
}

@section(".ovl1")
private fun submitEditorOvl() {
    val wasSearch: bool = editMode == EDIT_SEARCH
    editMode = EDIT_NONE
    if (editLen == 0) {
        updateDoneStatus()
        redraw()
        return
    }
    if (wasSearch) {
        var actLen: ubyte = 0
        if (formActionLen > 0) {
            actLen = webResolveUrl(urlBuf, urlLen, formActionBuf, formActionLen, redirBuf, URL_MAX)
        }
        if (actLen == 0) {
            actLen = appendBufBytes(redirBuf, 0, urlBuf, urlLen, URL_MAX)
        }
        val built: ubyte = webBuildSearchUrl(
            redirBuf, actLen, formParamBuf, formParamLen, editBuf, editLen, hrefBuf, URL_MAX
        )
        if (built > 0) navigateToUrl(hrefBuf, built)
        return
    }
    val normLen: ubyte = webNormalizeUrl(editBuf, editLen, URL_MAX)
    if (normLen > 0) navigateToUrl(editBuf, normLen)
}

@section(".ovl1")
private fun handleEditKeyOvl(ch: ubyte): bool {
    if (ch == GuiKey.ESC) { editMode = EDIT_NONE; updateDoneStatus(); return true }
    if (ch == GuiKey.RETURN) { submitEditorOvl(); return false }
    if (ch == GuiKey.LEFT && editPos > 0) { editPos--; return true }
    if (ch == GuiKey.RIGHT && editPos < editLen) { editPos++; return true }
    if (ch == GuiKey.HOME) { editPos = 0; return true }
    if (ch == GuiKey.BACKSPACE && editPos > 0) {
        var i: ubyte = editPos - 1
        while (i + 1 < editLen) { editBuf[i] = editBuf[i + 1]; i++ }
        editLen--; editPos--; editBuf[editLen] = 0
        return true
    }
    if (ch >= 0x20 && ch <= 0x7e && editLen < URL_MAX) {
        var i: ubyte = editLen
        while (i > editPos) { editBuf[i] = editBuf[i - 1]; i-- }
        editBuf[editPos] = ch
        editLen++; editPos++; editBuf[editLen] = 0
        return true
    }
    return false
}

private noinline fun enterEditUrl() {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    enterEditUrlOvl()
}

private noinline fun enterEditSearch() {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    enterEditSearchOvl()
}

private noinline fun submitEditor() {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    submitEditorOvl()
}

private noinline fun handleEditKey(ch: ubyte): bool {
    val prev: ubyte = procOvlEnter(OVL_NAV)
    defer { procOvlLeave(prev) }
    return handleEditKeyOvl(ch)
}

private noinline fun scrollBy(delta: word): bool {
    if (lineCount <= VISIBLE_LINES) return false
    val maxScroll: ubyte = lineCount - VISIBLE_LINES
    var next: word = scrollPos.toWord() + delta
    if (next < 0) next = 0
    if (next > maxScroll.toWord()) next = maxScroll.toWord()
    if (next.toUbyte() == scrollPos) return false
    scrollPos = next.toUbyte()
    return true
}

private noinline fun openPresetIdx(idx: ubyte) {
    val len: ubyte = setPresetUrl(redirBuf, idx)
    navigateToUrl(redirBuf, len)
}

private noinline fun goBack() {
    if (!popHistoryToUrl()) {
        setStatusStr(a"No previous page")
        redraw()
        return
    }
    fetchCurrentUrl()
}

private noinline fun handleEvent(ev: GuiEvent^) {
    if (ev.type == GuiEventType.MENU_ACTION) {
        val m: ubyte = ev.y
        if (m == 6) { closeChannel2(); win.close() }
        else if (m == 1) enterEditUrl()
        else if (m == 2) enterEditSearch()
        else if (m == 3) goBack()
        else if (m == 4) fetchCurrentUrl()
        else if (m == 5) { if (!isWelcomePage) pushHistory(); loadBuiltInWelcome(); redraw() }
        else if (m >= 10 && m <= 14) openPresetIdx(m - 10)
        else if (m >= 20 && m <= 22) switchViewMode(m - 20)
        else if (m == 23) focusNextLink(1)
        return
    }
    if (ev.isClose()) {
        closeChannel2()
        win.close()
        return
    }

    if (ev.isKeyDown()) {
        val ch: ubyte = ev.keyChar()
        if (editMode != EDIT_NONE) {
            if (handleEditKey(ch)) redraw()
            return
        }
        if (ch == GuiKey.F1) enterEditUrl()
        else if (ch == GuiKey.F3 || ch == a'n' || ch == a'N') focusNextLink(1)
        else if (ch == a'p' || ch == a'P') focusNextLink(-1)
        else if (ch == GuiKey.F5) fetchCurrentUrl()
        else if (ch == a'/') enterEditSearch()
        else if (ch == GuiKey.BACKSPACE) goBack()
        else if (ch == GuiKey.RETURN) { if (focusedLink != WEB_LINK_NONE) followLink(focusedLink) }
        else if (ch == a'l' || ch == a'L') switchViewMode(if (viewMode == VIEW_LINKS) VIEW_READER else VIEW_LINKS)
        else if (ch == GuiKey.UP) { if (scrollBy(-1)) redraw() }
        else if (ch == GuiKey.DOWN) { if (scrollBy(1)) redraw() }
        else if (ch == GuiKey.RIGHT || ch == a' ') { if (scrollBy((VISIBLE_LINES - 1).toWord())) redraw() }
        else if (ch == GuiKey.LEFT || ch == a'b' || ch == a'B') { if (scrollBy(0 - (VISIBLE_LINES - 1).toWord())) redraw() }
        else if (ch == GuiKey.HOME && scrollPos != 0) { scrollPos = 0; redraw() }
        return
    }

    if (ev.isMouseDown()) {
        if (ev.y < 15) {
            if (ev.x < URL_BOX_X) goBack()
            else if (ev.x >= GO_BTN_X) { if (editMode != EDIT_NONE) submitEditor() else fetchCurrentUrl() }
            else if (hasSearchForm && ev.x >= FIND_BTN_X) { if (editMode == EDIT_NONE) enterEditSearch() }
            else if (editMode == EDIT_NONE) enterEditUrl()
            return
        }
        if (editMode != EDIT_NONE) {
            editMode = EDIT_NONE
            updateDoneStatus()
            redraw()
            return
        }
        // Scrollbar click
        if (ev.x >= SB_X && ev.y >= SB_Y && ev.y < SB_Y + SB_H) {
            val next: ubyte = guiScrollBarClick(
                ev.x, ev.y, SB_X, SB_Y, SB_H, lineCount, VISIBLE_LINES, scrollPos
            )
            if (next != scrollPos) {
                scrollPos = next
                redraw()
            }
            return
        }
        val hit: ubyte = hitTestLink(ev.x, ev.y)
        if (hit != WEB_LINK_NONE) followLink(hit)
    }
}

fun main() {
    win.openColors(
        col = WIN_COL,
        row = WIN_ROW,
        wCols = WIN_W_COLS,
        hRows = WIN_H_ROWS,
        title = a"Web",
        lead = GuiColor.BLACK,
        bg = GuiColor.WHITE,
        chromeLead = GuiColor.WHITE,
        chromeBg = GuiColor.BLUE
    )
    // Install menu bar directly from REU .reu_rodata wire-format blob
    sysGuiBatchLock()
    procReuRead(addrOf(WEB_MENU_BLOB), addrOf(guiSysBatchBuf), 185)
    sysGuiSetMenu(win.id, 185)
    sysGuiBatchUnlock()

    val bd: ubyte = guiBootDevice
    iecDevice = if (bd >= 8 && bd <= 30) bd else 8

    loadBuiltInWelcome()
    redraw()

    win.eventLoop {
        handleEvent(this)
    }
    closeChannel2()
    sysExit()
    while (true) {}
}
