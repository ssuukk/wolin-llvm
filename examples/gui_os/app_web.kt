// examples/gui_os/app_web.kt - Minimal Read-Only Web Browser for Wolin GUI OS (.wproc)
//
// Features:
//   - Interactive URL bar (click or F1 to edit up to 127 chars, Return = Go, Esc = Cancel/Stop)
//   - Stock Meatloaf HTTP transport over no-KERNAL `sysGuiIec`:
//       * Primary: Full-mode HTTP client on channel 2 (`m get`, headers, `s`, `status`,
//         `r-h` redirect + Content-Type sniffing, `r-b` chunked streaming)
//       * Optional: Direct GET on channel 0 (switchable in Mode menu)
//   - Single-pass streaming HTML stripper (`html_strip.kt`): skips `<head>`/`<script>`/
//     `<style>`/`<svg>`, decodes HTML entities into UTF-8, extracts `<title>`, headings
//     (`<h1>`..`<h6>`), bold (`<b>`/`<strong>`), bullets (`<li>`), rules (`<hr>`), and
//     monospace (`<code>`/`<pre>`) into an 8 KiB `.bss` document buffer.
//   - Fast local proportional word-wrap + O(1) ScrollBar & keyboard navigation.

package demo.app_web

import wolin.gui.*
import wolin.os.*

private const val PAL_WHITE: ubyte = 0x01 // BLACK on WHITE

// Window geometry: 34 x 22 cells -> 272 x 160 px client area (leaves right icons visible!)
private const val WIN_COL: ubyte = 1
private const val WIN_ROW: ubyte = 2
private const val WIN_W_COLS: ubyte = 34
private const val WIN_H_ROWS: ubyte = 22
private const val WIN_W_PX: uword = 272

private const val URL_MAX: ubyte = 127
private const val URL_VIS_CHARS: ubyte = 42
private const val GO_BTN_X: uword = 244

private const val VIEW_X: uword = 6
private const val VIEW_Y: ubyte = 18
private const val VIEW_W: uword = 248
private const val LINE_H: ubyte = 10
private const val VISIBLE_LINES: ubyte = 13
private const val MAX_LINES: ubyte = 180

private const val STATUS_Y: ubyte = 147

// Per-line style flags stored in `lineFlags[]`
private const val LF_BOLD: ubyte = 0x01
private const val LF_H1: ubyte = 0x02
private const val LF_H2: ubyte = 0x04
private const val LF_HR: ubyte = 0x08
private const val LF_MONO: ubyte = 0x10

// Exact ASCII 0x20..0x7F proportional advance widths matching `tools/gen_sysfont.py`
private const val WEB_FONT_WIDTHS: ubyte[96] = [
    4, 2, 4, 6, 6, 6, 6, 2, 3, 3, 6, 6, 3, 5, 2, 5,
    6, 4, 6, 6, 6, 6, 6, 6, 6, 6, 2, 3, 5, 5, 5, 6,
    7, 6, 6, 6, 6, 5, 5, 6, 6, 4, 5, 6, 5, 6, 6, 6,
    6, 6, 6, 6, 6, 6, 6, 8, 6, 6, 6, 3, 5, 3, 6, 6,
    3, 6, 6, 5, 6, 6, 4, 6, 6, 2, 3, 5, 2, 6, 6, 6,
    6, 6, 5, 5, 4, 6, 6, 6, 5, 6, 5, 4, 2, 4, 6, 6
]

// Built-in offline welcome page (rendered through the same streaming HTML parser!)
private val WELCOME_HTML: string = a"<html><head><title>Wolin Web</title></head><body><h1>Wolin Web</h1><p>Minimal HTML browser for <b>Wolin OS</b> + <b>Meatloaf</b>.</p><h2>Controls</h2><ul><li><b>URL bar</b> / <b>F1</b>: enter address</li><li><b>Sites</b> menu: presets; <b>Esc</b>: stop</li><li><b>Up/Down</b>, <b>Space/B</b>, <b>Home</b>: scroll</li></ul><hr><p>Streams HTML in 128B IEC chunks &mdash; strips scripts &amp; styles into <code>UTF-8</code> text (&copy;).</p></body></html>"

// --- App state ---

var win = GuiWindow()
var scrollBar = ScrollBar(x = 261, y = 15, h = 133, total = 0, visible = VISIBLE_LINES, scrollPos = 0)

@section(".bss") var iecDevice: ubyte = 0
@section(".bss") var iecUtf8Mode: bool = false
@section(".bss") var iecUtf8Probed: bool = false
@section(".bss") var useDirectGet: bool = false
@section(".bss") var isLoading: bool = false
@section(".bss") var stopRequested: bool = false

// Active URL & inline editor buffers (ASCII)
@section(".bss") var urlBuf: ubyte[128]
@section(".bss") var urlLen: ubyte = 0
@section(".bss") var editingUrl: bool = false
@section(".bss") var editBuf: ubyte[128]
@section(".bss") var editLen: ubyte = 0
@section(".bss") var editPos: ubyte = 0

// Redirect / streaming scratch buffers (editBuf doubles as header line buffer during fetch)
@section(".bss") var redirBuf: ubyte[128]
@section(".bss") var redirLen: ubyte = 0
@section(".bss") var chunkBuf: ubyte[64]
@section(".bss") var runBuf: ubyte[64]
@section(".bss") var statusBuf: ubyte[64]
@section(".bss") var statusLen: ubyte = 0
@section(".bss") var lastHttpStatus: word = 0

// Wrapped visual line index (O(1) scrolling)
@section(".bss") var lineStart: uword[180]
@section(".bss") var lineLen: ubyte[180]
@section(".bss") var lineFlags: ubyte[180]
@section(".bss") var lineCount: ubyte = 0

// --- Compact ASCII buffer helpers ---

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

private noinline fun appendBufBytes(var dst: ubyte[], start: ubyte, src: ubyte[], srcLen: ubyte, maxLen: ubyte): ubyte {
    var p: ubyte = start
    var i: ubyte = 0
    while (p < maxLen && i < srcLen) {
        dst[p] = src[i]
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

private noinline fun appendBufSigned(var dst: ubyte[], start: ubyte, value: word, maxLen: ubyte): ubyte {
    var p: ubyte = start
    if (value < 0) {
        if (p < maxLen) {
            dst[p] = a'-'
            p++
        }
        return appendBufDec(dst, p, (0 - value).toUword(), maxLen)
    }
    return appendBufDec(dst, p, value.toUword(), maxLen)
}

private noinline fun setStatusStr(s: string) {
    statusLen = setBufStr(statusBuf, s, 60)
}

private noinline fun setUrlStr(s: string) {
    urlLen = setBufStr(urlBuf, s, URL_MAX)
}

private noinline fun asciiToPetscii(c: ubyte): ubyte {
    if (c >= 0x61 && c <= 0x7a) return c - 0x20
    if (c >= 0x41 && c <= 0x5a) return c + 0x80
    return c
}

private noinline fun toLowerAscii(c: ubyte): ubyte {
    if (c >= a'A' && c <= a'Z') return c + 32
    return c
}

private noinline fun startsWithCase(buf: ubyte[], len: ubyte, prefix: string): bool {
    var i: ubyte = 0
    while (prefix[i] != 0) {
        if (i >= len) return false
        if (toLowerAscii(buf[i]) != toLowerAscii(prefix[i])) return false
        i++
    }
    return true
}

private noinline fun parseSignedDec(buf: ubyte[], len: ubyte): word {
    var i: ubyte = 0
    while (i < len && (buf[i] == a' ' || buf[i] == 0x09)) i++
    if (i >= len) return -100
    var neg: bool = false
    if (buf[i] == a'-') {
        neg = true
        i++
    } else if (buf[i] == a'+') {
        i++
    }
    var acc: uword = 0
    var digits: ubyte = 0
    while (i < len && buf[i] >= a'0' && buf[i] <= a'9') {
        acc = (acc * 10) + (buf[i] - a'0').toUword()
        digits++
        i++
    }
    if (digits == 0) return -100
    val v: word = acc.toWord()
    return if (neg) 0 - v else v
}

// --- Proportional word-wrapping layout engine ---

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
        if ((style & FontStyle.BOLD) != 0 && b0 != 0x20 && adv < 8) {
            adv++
        }
        return adv
    }
    if ((b0 & 0xc0) == 0x80) return 0
    return if ((style & FontStyle.BOLD) != 0) 7 else 6
}

private noinline fun applyTokenFlags(flags: ubyte, tok: ubyte): ubyte {
    if (tok == HTML_TOK_BOLD_ON) return flags | LF_BOLD
    if (tok == HTML_TOK_BOLD_OFF) return flags & ~(LF_BOLD | LF_H1 | LF_H2)
    if (tok == HTML_TOK_H1) return (flags & ~LF_H2) | LF_H1
    if (tok == HTML_TOK_H2) return (flags & ~LF_H1) | LF_H2
    if (tok == HTML_TOK_MONO_ON) return flags | LF_MONO
    if (tok == HTML_TOK_MONO_OFF) return flags & ~LF_MONO
    return flags
}

// Wrap `htmlDocBuf[0..htmlDocLen-1]` into `lineStart/lineEnd/lineFlags[0..lineCount-1]`.
private noinline fun layoutDocument() {
    lineCount = 0
    var pos: uword = 0
    var curFlags: ubyte = 0

    while (pos < htmlDocLen && lineCount < MAX_LINES) {
        // Consume leading style tokens before recording lineStart so the line gets
        // the right initial flags (e.g. H1 underline & bold) right from x=0.
        while (pos < htmlDocLen) {
            val b: ubyte = htmlDocBuf[pos]
            if (b >= 0x20 || b == HTML_TOK_NL || b == HTML_TOK_HR) break
            curFlags = applyTokenFlags(curFlags, b)
            pos++
        }
        if (pos >= htmlDocLen) break

        // Horizontal rule line
        if (htmlDocBuf[pos] == HTML_TOK_HR) {
            lineStart[lineCount] = pos
            lineLen[lineCount] = 0
            lineFlags[lineCount] = LF_HR
            lineCount++
            pos++
            if (pos < htmlDocLen && htmlDocBuf[pos] == HTML_TOK_NL) pos++
            continue
        }

        // Empty paragraph-break line
        if (htmlDocBuf[pos] == HTML_TOK_NL) {
            lineStart[lineCount] = pos
            lineLen[lineCount] = 0
            lineFlags[lineCount] = 0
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

        while (pos < htmlDocLen) {
            if (pos - startPos >= 240) {
                endPos = pos
                wrapped = true
                break
            }
            val b: ubyte = htmlDocBuf[pos]
            if (b == HTML_TOK_NL) {
                endPos = pos
                pos++
                curFlags = curFlags & ~(LF_H1 | LF_H2)
                wrapped = true
                break
            }
            if (b == HTML_TOK_HR) {
                endPos = pos
                wrapped = true
                break
            }
            if (b < 0x20) {
                curFlags = applyTokenFlags(curFlags, b)
                pos++
                continue
            }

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
                wrapped = true
                break
            }

            if (b == a' ') {
                lastSpacePos = pos
                lastSpaceFlags = curFlags
            }
            curW = curW + cw.toUword()
            if (pos + step.toUword() <= htmlDocLen) {
                pos = pos + step.toUword()
            } else {
                pos = htmlDocLen
            }
            endPos = pos
        }

        lineStart[lineCount] = startPos
        lineLen[lineCount] = (endPos - startPos).toUbyte()
        lineFlags[lineCount] = startFlags
        lineCount++
        if (!wrapped) break
    }

    scrollBar.total = lineCount
    if (lineCount <= VISIBLE_LINES) {
        scrollBar.scrollPos = 0
    } else {
        val maxScroll: ubyte = lineCount - VISIBLE_LINES
        if (scrollBar.scrollPos > maxScroll) scrollBar.scrollPos = maxScroll
    }
}

// --- Rendering ---

private noinline fun drawUrlBar(var b: DrawBatch^) {
    b.line(1, 15, WIN_W_PX - 2, 15, GuiDrawMode.SET)
    if (editingUrl) {
        b.box(2, 1, 240, 13, GuiBoxStyle.SUNKEN)
        var start: ubyte = 0
        if (editPos > URL_VIS_CHARS) {
            start = editPos - URL_VIS_CHARS
        }
        var visLen: ubyte = editLen - start
        if (visLen > URL_VIS_CHARS) visLen = URL_VIS_CHARS
        b.textWithCursorSlice(5, 4, editBuf, start, visLen, editPos, FontStyle.NORMAL)
    } else {
        b.box(2, 1, 240, 13, GuiBoxStyle.SINGLE)
        var visLen: ubyte = urlLen
        if (visLen > URL_VIS_CHARS) visLen = URL_VIS_CHARS
        if (visLen > 0) {
            b.textBytes(5, 4, urlBuf, 0, visLen, FontStyle.NORMAL)
        } else {
            b.text(5, 4, a"http://...", FontStyle.NORMAL)
        }
    }
    b.box(GO_BTN_X, 1, 26, 13, GuiBoxStyle.RAISED)
    if (isLoading) {
        b.text(GO_BTN_X + 9, 4, a"X", FontStyle.BOLD)
    } else {
        b.text(GO_BTN_X + 6, 4, a"Go", FontStyle.BOLD)
    }
}

private noinline fun drawDocLine(var b: DrawBatch^, idx: ubyte, ry: ubyte) {
    val flags0: ubyte = lineFlags[idx]
    if ((flags0 & LF_HR) != 0) {
        b.line(VIEW_X, ry + 4, VIEW_X + VIEW_W - 2, ry + 4, GuiDrawMode.SET)
        return
    }
    val start: uword = lineStart[idx]
    val len: ubyte = lineLen[idx]
    if (len == 0) return
    val end: uword = start + len.toUword()

    var x: uword = VIEW_X
    var flags: ubyte = flags0
    var curStyle: ubyte = styleFromFlags(flags)
    var runLen: ubyte = 0
    var runW: uword = 0
    var p: uword = start

    while (p < end) {
        val ch: ubyte = htmlDocBuf[p]
        if (ch < 0x20) {
            val nextFlags: ubyte = applyTokenFlags(flags, ch)
            val nextStyle: ubyte = styleFromFlags(nextFlags)
            if (nextStyle != curStyle && runLen > 0) {
                b.textBytes(x, ry, runBuf, 0, runLen, curStyle)
                x = x + runW
                runLen = 0
                runW = 0
            }
            flags = nextFlags
            curStyle = nextStyle
            p++
            continue
        }
        val step: ubyte = utf8Step(ch)
        if (runLen + step > 62) {
            b.textBytes(x, ry, runBuf, 0, runLen, curStyle)
            x = x + runW
            runLen = 0
            runW = 0
        }
        val cw: ubyte = charAdvancePx(ch, curStyle)
        var k: ubyte = 0
        while (k < step && p < end) {
            runBuf[runLen] = htmlDocBuf[p]
            runLen++
            p++
            k++
        }
        runW = runW + cw.toUword()
    }

    if (runLen > 0) {
        b.textBytes(x, ry, runBuf, 0, runLen, curStyle)
    }
    // Subtle full-width rule under <h1>..<h3> headings
    if ((flags0 & LF_H1) != 0) {
        b.line(VIEW_X, ry + 8, VIEW_X + VIEW_W - 2, ry + 8, GuiDrawMode.SET)
    }
}

private noinline fun drawStatusBar(var b: DrawBatch^) {
    b.line(1, STATUS_Y, WIN_W_PX - 2, STATUS_Y, GuiDrawMode.SET)
    var visLen: ubyte = statusLen
    if (visLen > 44) visLen = 44
    b.textBytes(6, STATUS_Y + 3, statusBuf, 0, visLen, FontStyle.NORMAL)
    val gx: uword = WIN_W_PX - 4
    b.line(gx - 4, 156, gx, 152, GuiDrawMode.SET)
    b.line(gx - 2, 156, gx, 154, GuiDrawMode.SET)
}

private noinline fun drawScrollBarWrap(var b: DrawBatch^) {
    scrollBar.draw(b)
}

private noinline fun redraw() {
    win.draw {
        clear(PAL_WHITE)
        drawUrlBar(this)
        var vis: ubyte = 0
        while (vis < VISIBLE_LINES) {
            val idx: ubyte = scrollBar.scrollPos + vis
            if (idx >= lineCount) break
            drawDocLine(this, idx, VIEW_Y + (vis * LINE_H))
            vis++
        }
        drawScrollBarWrap(this)
        drawStatusBar(this)
    }
}

// --- Meatloaf IEC / HTTP transport (no-KERNAL `sysGuiIec`) ---

private noinline fun iecWriteCh15(s: string): ubyte {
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

private noinline fun iecReadChunk(channel: ubyte, maxLen: ubyte): uword {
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

private noinline fun probeMeatloafUtf8() {
    if (iecUtf8Probed) return
    iecUtf8Probed = true
    iecUtf8Mode = false

    // 1541-safe `X?` probe before attempting `UTF8:1`.
    if (iecWriteCh15(a"X?") != 0) return
    val r1: uword = iecReadChunk(15, 32)
    if (r1.lo < 2 || chunkBuf[0] != a'0' || chunkBuf[1] != a'9') return

    if (iecWriteCh15(a"UTF8:1") != 0) return
    val r2: uword = iecReadChunk(15, 32)
    val n2: ubyte = r2.lo
    if (n2 >= 6 && chunkBuf[0] == a'0' && chunkBuf[1] == a'0') {
        var i: ubyte = 2
        while (i + 3 < n2) {
            if (toLowerAscii(chunkBuf[i]) == a'u' &&
                toLowerAscii(chunkBuf[i + 1]) == a't' &&
                toLowerAscii(chunkBuf[i + 2]) == a'f' &&
                chunkBuf[i + 3] == a'8'
            ) {
                iecUtf8Mode = true
                return
            }
            i++
        }
    }
}

// Write a PETSCII command line (with trailing CR $0D) to Meatloaf HTTP ch 2.
// Note: Meatloaf's SA 2 HTTP command parser ALWAYS expects PETSCII even when
// `UTF8:1` is enabled (unlike OPEN URLs, which use raw UTF-8/ASCII in UTF8:1).
// Retries on `IecStatus.NOT_PRESENT` (1) while Meatloaf is busy doing DNS/TLS
// connect or flash save after OPEN.
private noinline fun mlWriteCmd(s: string): ubyte {
    var tries: ubyte = 0
    while (tries < 60 && !stopRequested) {
        sysGuiBatchLock()
        var i: ubyte = 0
        while (s[i] != 0 && i < 240) {
            guiSysBatchBuf[i.toUword()] = asciiToPetscii(s[i])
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

private noinline fun mlOpenUrl(channel: ubyte, src: ubyte[], len: ubyte): ubyte {
    sysGuiBatchLock()
    var i: ubyte = 0
    while (i < len && i < 250) {
        val ch: ubyte = src[i]
        guiSysBatchBuf[i.toUword()] = if (iecUtf8Mode) ch else asciiToPetscii(ch)
        i++
    }
    val err: ubyte = guiIecOpOpen(iecDevice, channel, i)
    sysGuiBatchUnlock()
    return err
}

private noinline fun mlReadStatus(): word {
    if (mlWriteCmd(a"status") != 0) return -100
    var tries: ubyte = 0
    while (tries < 60 && !stopRequested) {
        val r: uword = iecReadChunk(2, 16)
        val n: ubyte = r.lo
        val err: ubyte = r.hi ushr 4
        if (err == 0 && n > 0) {
            return parseSignedDec(chunkBuf, n)
        }
        if (err != 1 && err != 2) return -100
        checkCancelEvents()
        sysSleep(5)
        tries++
    }
    return -100
}

// Inspect response headers (`r-h`): extract `Location:` for redirects and
// detect `Content-Type: text/plain`.
private noinline fun mlReadHeaders(wantLocation: bool): bool {
    redirLen = 0
    redirBuf[0] = 0
    var isPlain: bool = false
    if (mlWriteCmd(a"r-h") != 0) return false

    var lineLen: ubyte = 0
    while (true) {
        val r: uword = iecReadChunk(2, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi
        val err: ubyte = hi ushr 4
        val eof: bool = (hi & 1) != 0
        var k: ubyte = 0
        while (k < got) {
            val ch: ubyte = chunkBuf[k]
            if (ch == 0x0d || ch == 0x0a) {
                if (lineLen > 0) {
                    if (wantLocation && startsWithCase(editBuf, lineLen, a"location:")) {
                        var s: ubyte = 9
                        while (s < lineLen && editBuf[s] == a' ') s++
                        var d: ubyte = 0
                        while (s < lineLen && d < URL_MAX) {
                            redirBuf[d] = editBuf[s]
                            d++; s++
                        }
                        redirBuf[d] = 0
                        redirLen = d
                    } else if (startsWithCase(editBuf, lineLen, a"content-type:")) {
                        var s: ubyte = 13
                        while (s < lineLen && editBuf[s] == a' ') s++
                        if (s + 10 <= lineLen && startsWithCase(slice(editBuf, s.toUword()), lineLen - s, a"text/plain")) {
                            isPlain = true
                        }
                    }
                    lineLen = 0
                }
            } else if (lineLen < 126) {
                editBuf[lineLen] = ch
                lineLen++
            }
            k++
        }
        if (err != 0 || eof || got == 0) break
    }
    return isPlain
}

// Poll for Esc key / Stop button / Close during a long IEC download.
private noinline fun checkCancelEvents() {
    while (sysGuiPollEventRaw()) {
        val t: ubyte = guiSysEventBuf.type
        if (t == GuiEventType.CLOSE) {
            stopRequested = true
            win.close()
            return
        }
        if (t == GuiEventType.KEY_DOWN && guiSysEventBuf.param.lo == GuiKey.ESC) {
            stopRequested = true
            return
        }
        if (t == GuiEventType.MOUSE_DOWN && guiSysEventBuf.y < 15 && guiSysEventBuf.x >= GO_BTN_X) {
            stopRequested = true
            return
        }
    }
}

private noinline fun updateLoadingStatus() {
    var p: ubyte = setBufStr(statusBuf, a"RX ", 60)
    if (htmlRxKb > 0) {
        p = appendBufDec(statusBuf, p, htmlRxKb, 60)
        p = appendBufStr(statusBuf, p, a"KB", 60)
    } else {
        p = appendBufDec(statusBuf, p, htmlRxRem, 60)
        p = appendBufStr(statusBuf, p, a"B", 60)
    }
    p = appendBufStr(statusBuf, p, a" -> ", 60)
    p = appendBufDec(statusBuf, p, htmlDocLen, 60)
    p = appendBufStr(statusBuf, p, a"B (Esc)", 60)
    statusLen = p
}

private noinline fun updateDoneStatus() {
    var p: ubyte = 0
    if (htmlTitleLen > 0) {
        p = appendBufBytes(statusBuf, 0, htmlTitleBuf, htmlTitleLen, 28)
        p = appendBufStr(statusBuf, p, a"  ", 60)
    } else if (lastHttpStatus > 0) {
        p = setBufStr(statusBuf, a"HTTP ", 60)
        p = appendBufSigned(statusBuf, p, lastHttpStatus, 60)
        p = appendBufStr(statusBuf, p, a"  ", 60)
    }
    p = appendBufDec(statusBuf, p, lineCount.toUword(), 60)
    p = appendBufStr(statusBuf, p, a"L", 60)
    if (htmlDocTruncated) {
        p = appendBufStr(statusBuf, p, a" (4K cap)", 60)
    } else if (stopRequested) {
        p = appendBufStr(statusBuf, p, a" (stopped)", 60)
    }
    statusLen = p
}

// Stream body bytes from already-open IEC [channel] (0 or 2) into `html_strip`.
private noinline fun streamBodyFromChannel(channel: ubyte, plainMode: bool) {
    htmlReset(plainMode)
    lineCount = 0
    scrollBar.total = 0
    scrollBar.scrollPos = 0

    var nextUiKb: uword = 1
    var paintedFirst: bool = false
    var busyTries: ubyte = 0

    while (!stopRequested && !htmlIsFull()) {
        val r: uword = iecReadChunk(channel, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi

        val err: ubyte = hi ushr 4
        val eof: bool = (hi & 1) != 0
        if (got == 0 && err == 1 && busyTries < 50) {
            busyTries++
            checkCancelEvents()
            sysSleep(5)
            continue
        }
        busyTries = 0
        if (got > 0) {
            htmlFeedChunk(chunkBuf, got)
        }
        checkCancelEvents()

        if (!paintedFirst && htmlDocLen >= 512) {
            paintedFirst = true
            layoutDocument()
            updateLoadingStatus()
            redraw()
            nextUiKb = htmlRxKb + 2
        } else if (htmlRxKb >= nextUiKb) {
            updateLoadingStatus()
            redraw()
            nextUiKb = htmlRxKb + 2
        }

        if (err != 0 || eof || got == 0) break
    }
    htmlFinish()
    layoutDocument()
}

// Resolve a redirect `Location:` (handles absolute `http://`/`https://` and root-relative `/path`).
private noinline fun applyRedirectLocation(): bool {
    if (redirLen == 0) return false
    if (startsWithCase(redirBuf, redirLen, a"http://") ||
        startsWithCase(redirBuf, redirLen, a"https://")
    ) {
        var i: ubyte = 0
        while (i < redirLen && i < URL_MAX) {
            urlBuf[i] = redirBuf[i]
            i++
        }
        urlBuf[i] = 0
        urlLen = i
        return true
    }
    if (redirBuf[0] == a'/') {
        // Keep scheme://host[:port] from current urlBuf, replace path with redirBuf.
        var p: ubyte = 0
        var slashes: ubyte = 0
        while (p < urlLen) {
            if (urlBuf[p] == a'/') {
                slashes++
                if (slashes == 3) break
            }
            p++
        }
        if (slashes >= 2) {
            var k: ubyte = 0
            while (k < redirLen && p < URL_MAX) {
                urlBuf[p] = redirBuf[k]
                p++; k++
            }
            urlBuf[p] = 0
            urlLen = p
            return true
        }
    }
    return false
}

// Ensure URL has an `http://` or `https://` scheme (prepends `http://` if missing).
private noinline fun normalizeUrl() {
    if (urlLen == 0) return
    if (startsWithCase(urlBuf, urlLen, a"http://") ||
        startsWithCase(urlBuf, urlLen, a"https://")
    ) {
        return
    }
    val prefixLen: ubyte = 7 // "http://"
    if (urlLen + prefixLen > URL_MAX) return
    var i: ubyte = urlLen
    while (i > 0) {
        i--
        urlBuf[i + prefixLen] = urlBuf[i]
    }
    urlBuf[0] = a'h'
    urlBuf[1] = a't'
    urlBuf[2] = a't'
    urlBuf[3] = a'p'
    urlBuf[4] = a':'
    urlBuf[5] = a'/'
    urlBuf[6] = a'/'
    urlLen = urlLen + prefixLen
    urlBuf[urlLen] = 0
}

private noinline fun loadBuiltInWelcome() {
    setUrlStr(a"about:wolin")
    htmlReset(false)
    var i: uword = 0
    while (WELCOME_HTML[i] != 0) {
        htmlFeedByte(WELCOME_HTML[i])
        i++
    }
    htmlFinish()
    layoutDocument()
    lastHttpStatus = 0
    setStatusStr(a"Ready  (F1=URL, Sites=presets)")
}

private noinline fun iecCloseChan(ch: ubyte) {
    guiIecOpClose(iecDevice, ch)
}

private noinline fun finishLoadErr(msg: string) {
    isLoading = false
    setStatusStr(msg)
    redraw()
}

private noinline fun finishIecErr(step: ubyte, code: ubyte) {
    var p: ubyte = setBufStr(statusBuf, a"IEC err ", 60)
    p = appendBufDec(statusBuf, p, code.toUword(), 60)
    p = appendBufStr(statusBuf, p, a" at step ", 60)
    statusLen = appendBufDec(statusBuf, p, step.toUword(), 60)
    isLoading = false
    redraw()
}

private noinline fun fetchCurrentUrl() {
    editingUrl = false
    if (urlLen == 0) return
    if (startsWithCase(urlBuf, urlLen, a"about:")) {
        loadBuiltInWelcome()
        redraw()
        return
    }
    normalizeUrl()
    isLoading = true
    stopRequested = false
    lastHttpStatus = 0
    setStatusStr(a"Connecting...")
    redraw()

    probeMeatloafUtf8()

    if (useDirectGet) {
        val openErr: ubyte = mlOpenUrl(0, urlBuf, urlLen)
        if (openErr != 0) {
            finishIecErr(1, openErr)
            return
        }
        streamBodyFromChannel(0, false)
        iecCloseChan(0)
        isLoading = false
        updateDoneStatus()
        redraw()
        return
    }

    // Full-mode HTTP client on Meatloaf channel 2 (follows up to 3 redirects).
    var hops: ubyte = 0
    while (hops < 4 && !stopRequested) {
        val openErr: ubyte = mlOpenUrl(2, urlBuf, urlLen)
        if (openErr != 0) {
            finishIecErr(1, openErr)
            return
        }
        var wErr: ubyte = mlWriteCmd(a"m get")
        if (wErr == 0) wErr = mlWriteCmd(a"h accept: text/html, text/plain;q=0.9")
        if (wErr == 0) wErr = mlWriteCmd(a"h accept-encoding: identity")
        if (wErr == 0) wErr = mlWriteCmd(a"h user-agent: WolinWeb/0.1")
        if (wErr == 0) wErr = mlWriteCmd(a"s")
        if (wErr != 0) {
            iecCloseChan(2)
            finishIecErr(2, wErr)
            return
        }

        val st: word = mlReadStatus()
        lastHttpStatus = st

        if (st == 301 || st == 302 || st == 303 || st == 307 || st == 308) {
            mlReadHeaders(true)
            iecCloseChan(2)
            if (!applyRedirectLocation()) {
                finishLoadErr(a"Redirect missing Location")
                return
            }
            setStatusStr(a"Redirecting...")
            redraw()
            hops++
            continue
        }

        if (st == 200) {
            val isPlain: bool = mlReadHeaders(false)
            if (mlWriteCmd(a"r-b") == 0) {
                streamBodyFromChannel(2, isPlain)
            } else {
                setStatusStr(a"r-b failed")
            }
            iecCloseChan(2)
            isLoading = false
            updateDoneStatus()
            redraw()
            return
        }

        if (st > 0 && mlWriteCmd(a"r-b") == 0) {
            streamBodyFromChannel(2, false)
        }
        iecCloseChan(2)
        if (st == -1) {
            finishLoadErr(a"Connection refused (-1)")
        } else if (st == -2) {
            finishLoadErr(a"DNS lookup failed (-2)")
        } else if (st == -100) {
            finishLoadErr(a"Meatloaf HTTP I/O error")
        } else {
            val p: ubyte = setBufStr(statusBuf, a"HTTP status ", 60)
            statusLen = appendBufSigned(statusBuf, p, st, 60)
            isLoading = false
            redraw()
        }
        return
    }

    finishLoadErr(a"Too many redirects")
}

// --- URL editor & scrolling helpers ---

private noinline fun enterEditUrl() {
    var i: ubyte = 0
    while (i < urlLen && i < URL_MAX) {
        editBuf[i] = urlBuf[i]
        i++
    }
    editBuf[i] = 0
    editLen = i
    editPos = i
    editingUrl = true
    setStatusStr(a"Enter URL, Return=Go, Esc=Cancel")
    redraw()
}

private noinline fun submitEditUrl() {
    var s: ubyte = 0
    var e: ubyte = editLen
    while (s < e && editBuf[s] == a' ') s++
    while (e > s && editBuf[e - 1] == a' ') e--
    val trimmed: ubyte = e - s
    if (trimmed == 0) {
        editingUrl = false
        updateDoneStatus()
        redraw()
        return
    }
    var k: ubyte = 0
    while (k < trimmed && k < URL_MAX) {
        urlBuf[k] = editBuf[s + k]
        k++
    }
    urlBuf[k] = 0
    urlLen = k
    fetchCurrentUrl()
}

private noinline fun handleEditKey(ch: ubyte): bool {
    if (ch == GuiKey.ESC) {
        editingUrl = false
        updateDoneStatus()
        return true
    }
    if (ch == GuiKey.RETURN) {
        submitEditUrl()
        return false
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
    if (ch >= 0x20 && ch <= 0x7e && editLen < URL_MAX) {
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

private noinline fun scrollBy(delta: word): bool {
    if (lineCount <= VISIBLE_LINES) return false
    val maxScroll: ubyte = lineCount - VISIBLE_LINES
    var next: word = scrollBar.scrollPos.toWord() + delta
    if (next < 0) next = 0
    if (next > maxScroll.toWord()) next = maxScroll.toWord()
    if (next.toUbyte() == scrollBar.scrollPos) return false
    scrollBar.scrollPos = next.toUbyte()
    return true
}

private noinline fun openPreset(url: string) {
    setUrlStr(url)
    fetchCurrentUrl()
}

private noinline fun handleEvent(ev: GuiEvent^) {
    // Menu & close
    if (ev.isMenu(4) || ev.isClose()) {
        win.close()
        return
    }
    if (ev.isMenu(1)) { enterEditUrl(); return }
    if (ev.isMenu(2)) { fetchCurrentUrl(); return }
    if (ev.isMenu(3)) { loadBuiltInWelcome(); redraw(); return }

    // Sites menu presets
    if (ev.isMenu(10)) { openPreset(a"http://example.com"); return }
    if (ev.isMenu(11)) { openPreset(a"http://68k.news"); return }
    if (ev.isMenu(12)) { openPreset(a"http://frogfind.com"); return }
    if (ev.isMenu(13)) { openPreset(a"https://text.npr.org"); return }
    if (ev.isMenu(14)) { openPreset(a"https://lite.duckduckgo.com/lite/"); return }

    // Mode menu
    if (ev.isMenu(20)) {
        useDirectGet = false
        setStatusStr(a"Mode: Meatloaf Full HTTP (SA 2)")
        redraw()
        return
    }
    if (ev.isMenu(21)) {
        useDirectGet = true
        setStatusStr(a"Mode: Direct GET (SA 0)")
        redraw()
        return
    }

    // Keyboard
    if (ev.isKeyDown()) {
        val ch: ubyte = ev.keyChar()
        if (editingUrl) {
            if (handleEditKey(ch)) redraw()
            return
        }
        if (ch == GuiKey.F1) {
            enterEditUrl()
        } else if (ch == GuiKey.F5) {
            fetchCurrentUrl()
        } else if (ch == GuiKey.UP) {
            if (scrollBy(-1)) redraw()
        } else if (ch == GuiKey.DOWN) {
            if (scrollBy(1)) redraw()
        } else if (ch == GuiKey.RIGHT || ch == a' ') {
            if (scrollBy((VISIBLE_LINES - 1).toWord())) redraw()
        } else if (ch == GuiKey.LEFT || ch == a'b' || ch == a'B') {
            if (scrollBy(0 - (VISIBLE_LINES - 1).toWord())) redraw()
        } else if (ch == GuiKey.HOME) {
            if (scrollBar.scrollPos != 0) {
                scrollBar.scrollPos = 0
                redraw()
            }
        }
        return
    }

    // Mouse
    if (ev.isMouseDown()) {
        if (ev.y < 15) {
            if (ev.x >= GO_BTN_X) {
                if (editingUrl) submitEditUrl() else fetchCurrentUrl()
            } else if (!editingUrl) {
                enterEditUrl()
            }
            return
        }
        if (editingUrl) {
            editingUrl = false
            updateDoneStatus()
            redraw()
            return
        }
        if (scrollBar.onEvent(ev)) {
            redraw()
            return
        }
        // Track click on ScrollBar -> Page Up / Page Down
        if (ev.x >= scrollBar.x && ev.x < scrollBar.x + 10 &&
            ev.y >= scrollBar.y + 10 && ev.y < scrollBar.y + scrollBar.h - 10
        ) {
            val midY: ubyte = scrollBar.y + (scrollBar.h ushr 1)
            val delta: word = if (ev.y < midY) 0 - (VISIBLE_LINES - 1).toWord() else (VISIBLE_LINES - 1).toWord()
            if (scrollBy(delta)) redraw()
        }
    }
}

fun main() {
    win.open(
        col = WIN_COL,
        row = WIN_ROW,
        wCols = WIN_W_COLS,
        hRows = WIN_H_ROWS,
        title = a"Web",
        fgBg = PAL_WHITE,
        chrome = PAL_WHITE
    )
    win.menuBar {
        menu(a"File") {
            item(1, a"Open URL (F1)")
            item(2, a"Reload (F5)")
            item(3, a"Welcome")
            item(4, a"Close")
        }
        menu(a"Sites") {
            item(10, a"example.com")
            item(11, a"68k.news")
            item(12, a"frogfind.com")
            item(13, a"text.npr.org")
            item(14, a"DuckDuckGo Lite")
        }
        menu(a"Mode") {
            item(20, a"Full HTTP (SA 2)")
            item(21, a"Direct GET (SA 0)")
        }
    }

    val bd: ubyte = guiBootDevice
    iecDevice = if (bd >= 8 && bd <= 30) bd else 8

    loadBuiltInWelcome()
    redraw()

    win.eventLoop {
        handleEvent(this)
    }
    sysExit()
    while (true) {}
}
