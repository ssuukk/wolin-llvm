package wolin.gui

// Single-pass streaming HTML-to-styled-UTF8 stripper for Wolin OS (`app_web`).
//
// Designed for tight 6502 RAM: raw HTML is NEVER buffered. Incoming chunks
// (64-255 bytes from Meatloaf IEC) are fed byte-by-byte through a compact FSM:
//   - Suppresses `<head>` (while capturing `<title>`) and skips `<script>`,
//     `<style>`, `<svg>`, `<noscript>`, `<template>`, `<iframe>`, `<!-- ... -->`.
//   - Collapses whitespace and emits 1-byte style tokens (< 0x20) alongside
//     verbatim UTF-8 text into `htmlDocBuf` in `.bss`.
//   - Table-driven tag and entity decoders (`&amp;`..`&rdquo;`, `&#NNN;`, `&#xHH;`)
//     keep 6502 code footprint tiny while decoding straight to WFN1 UTF-8.

const val HTML_DOC_CAP: uword = 4096
const val HTML_TITLE_CAP: ubyte = 47

// Inline formatting tokens stored inside `htmlDocBuf` (< 0x20):
const val HTML_TOK_BOLD_ON: ubyte = 0x01
const val HTML_TOK_BOLD_OFF: ubyte = 0x02
const val HTML_TOK_H1: ubyte = 0x03       // <h1>..<h3> heading line (bold + rule)
const val HTML_TOK_H2: ubyte = 0x04       // <h4>..<h6> subheading line (bold)
const val HTML_TOK_HR: ubyte = 0x05       // <hr> horizontal divider
const val HTML_TOK_MONO_ON: ubyte = 0x06  // <code> / <pre> monospace start
const val HTML_TOK_MONO_OFF: ubyte = 0x07 // <code> / <pre> monospace end
const val HTML_TOK_NL: ubyte = 0x0a       // line break

// --- Output document storage (.bss: zero PRG disk size) ---

@section(".bss") var htmlDocBuf: ubyte[uword, 4096]
@section(".bss") var htmlDocLen: uword = 0
@section(".bss") var htmlDocTruncated: bool = false
@section(".bss") var htmlTitleBuf: ubyte[48]
@section(".bss") var htmlTitleLen: ubyte = 0
@section(".bss") var htmlRxKb: uword = 0
@section(".bss") var htmlRxRem: uword = 0
@section(".bss") var htmlPlainMode: bool = false

// --- Compact packed lookup tables (.rodata) ---

// Tag action codes returned by `lookupTag()`
private const val TA_NONE: ubyte = 0
private const val TA_HEAD: ubyte = 1
private const val TA_TITLE: ubyte = 2
private const val TA_BODY: ubyte = 3
private const val TA_HTML: ubyte = 4
private const val TA_SKIP: ubyte = 5
private const val TA_BOLD: ubyte = 6
private const val TA_PRE: ubyte = 7
private const val TA_CODE: ubyte = 8
private const val TA_BR: ubyte = 9
private const val TA_HR: ubyte = 10
private const val TA_LI: ubyte = 11
private const val TA_PARA: ubyte = 12
private const val TA_BLOCK: ubyte = 13
private const val TA_CELL: ubyte = 14

// Packed tag table: [action, len, ascii_lowercase_name...], terminated by 0.
private const val TAG_TABLE: ubyte[221] = [
    TA_HEAD,  4, 0x68,0x65,0x61,0x64,                               // head
    TA_TITLE, 5, 0x74,0x69,0x74,0x6c,0x65,                          // title
    TA_BODY,  4, 0x62,0x6f,0x64,0x79,                               // body
    TA_HTML,  4, 0x68,0x74,0x6d,0x6c,                               // html
    TA_SKIP,  6, 0x73,0x63,0x72,0x69,0x70,0x74,                     // script
    TA_SKIP,  5, 0x73,0x74,0x79,0x6c,0x65,                          // style
    TA_SKIP,  3, 0x73,0x76,0x67,                                    // svg
    TA_SKIP,  8, 0x6e,0x6f,0x73,0x63,0x72,0x69,0x70,0x74,           // noscript
    TA_SKIP,  8, 0x74,0x65,0x6d,0x70,0x6c,0x61,0x74,0x65,           // template
    TA_SKIP,  6, 0x69,0x66,0x72,0x61,0x6d,0x65,                     // iframe
    TA_BOLD,  1, 0x62,                                              // b
    TA_BOLD,  6, 0x73,0x74,0x72,0x6f,0x6e,0x67,                     // strong
    TA_PRE,   3, 0x70,0x72,0x65,                                    // pre
    TA_CODE,  4, 0x63,0x6f,0x64,0x65,                               // code
    TA_CODE,  2, 0x74,0x74,                                         // tt
    TA_CODE,  3, 0x6b,0x62,0x64,                                    // kbd
    TA_BR,    2, 0x62,0x72,                                         // br
    TA_HR,    2, 0x68,0x72,                                         // hr
    TA_LI,    2, 0x6c,0x69,                                         // li
    TA_PARA,  1, 0x70,                                              // p
    TA_PARA,  10,0x62,0x6c,0x6f,0x63,0x6b,0x71,0x75,0x6f,0x74,0x65, // blockquote
    TA_PARA,  2, 0x75,0x6c,                                         // ul
    TA_PARA,  2, 0x6f,0x6c,                                         // ol
    TA_PARA,  2, 0x64,0x6c,                                         // dl
    TA_BLOCK, 3, 0x64,0x69,0x76,                                    // div
    TA_BLOCK, 2, 0x74,0x72,                                         // tr
    TA_BLOCK, 2, 0x64,0x74,                                         // dt
    TA_BLOCK, 2, 0x64,0x64,                                         // dd
    TA_BLOCK, 7, 0x73,0x65,0x63,0x74,0x69,0x6f,0x6e,                // section
    TA_BLOCK, 7, 0x61,0x72,0x74,0x69,0x63,0x6c,0x65,                // article
    TA_BLOCK, 6, 0x68,0x65,0x61,0x64,0x65,0x72,                     // header
    TA_BLOCK, 6, 0x66,0x6f,0x6f,0x74,0x65,0x72,                     // footer
    TA_BLOCK, 4, 0x6d,0x61,0x69,0x6e,                               // main
    TA_BLOCK, 3, 0x6e,0x61,0x76,                                    // nav
    TA_BLOCK, 5, 0x74,0x61,0x62,0x6c,0x65,                          // table
    TA_CELL,  2, 0x74,0x64,                                         // td
    TA_CELL,  2, 0x74,0x68,                                         // th
    0
]

// Packed entity table: [len, cpLo, cpHi, ascii_name...], terminated by 0.
private const val ENT_TABLE: ubyte[131] = [
    3, 0x26, 0x00, 0x61,0x6d,0x70,                  // amp   &
    2, 0x3c, 0x00, 0x6c,0x74,                       // lt    <
    2, 0x3e, 0x00, 0x67,0x74,                       // gt    >
    4, 0x22, 0x00, 0x71,0x75,0x6f,0x74,             // quot  "
    4, 0x27, 0x00, 0x61,0x70,0x6f,0x73,             // apos  '
    4, 0x20, 0x00, 0x6e,0x62,0x73,0x70,             // nbsp  ' '
    5, 0x14, 0x20, 0x6d,0x64,0x61,0x73,0x68,        // mdash U+2014
    5, 0x13, 0x20, 0x6e,0x64,0x61,0x73,0x68,        // ndash U+2013
    6, 0x26, 0x20, 0x68,0x65,0x6c,0x6c,0x69,0x70,   // hellip U+2026
    4, 0x22, 0x20, 0x62,0x75,0x6c,0x6c,             // bull  U+2022
    5, 0x18, 0x20, 0x6c,0x73,0x71,0x75,0x6f,        // lsquo U+2018
    5, 0x19, 0x20, 0x72,0x73,0x71,0x75,0x6f,        // rsquo U+2019
    5, 0x1c, 0x20, 0x6c,0x64,0x71,0x75,0x6f,        // ldquo U+201C
    5, 0x1d, 0x20, 0x72,0x64,0x71,0x75,0x6f,        // rdquo U+201D
    4, 0xa9, 0x00, 0x63,0x6f,0x70,0x79,             // copy  U+00A9
    3, 0xae, 0x00, 0x72,0x65,0x67,                  // reg   U+00AE
    5, 0xab, 0x00, 0x6c,0x61,0x71,0x75,0x6f,        // laquo U+00AB
    5, 0xbb, 0x00, 0x72,0x61,0x71,0x75,0x6f,        // raquo U+00BB
    0
]

// --- Streaming FSM state ---

private const val ST_TEXT: ubyte = 0
private const val ST_TAG_START: ubyte = 1
private const val ST_TAG_NAME: ubyte = 2
private const val ST_TAG_ATTR: ubyte = 3
private const val ST_BANG: ubyte = 4
private const val ST_COMMENT: ubyte = 5
private const val ST_SKIP_BODY: ubyte = 6
private const val ST_SKIP_CLOSE_LT: ubyte = 7
private const val ST_SKIP_CLOSE_NAME: ubyte = 8
private const val ST_ENTITY: ubyte = 9

@section(".bss") private var st: ubyte = 0
@section(".bss") private var tagClosing: bool = false
@section(".bss") private var tagNameBuf: ubyte[12]
@section(".bss") private var tagNameLen: ubyte = 0
@section(".bss") private var attrQuote: ubyte = 0
@section(".bss") private var dashCount: ubyte = 0
@section(".bss") private var skipTagBuf: ubyte[10]
@section(".bss") private var skipTagLen: ubyte = 0
@section(".bss") private var skipCloseBuf: ubyte[10]
@section(".bss") private var skipCloseLen: ubyte = 0
@section(".bss") private var entBuf: ubyte[10]
@section(".bss") private var entLen: ubyte = 0

@section(".bss") private var inHead: bool = false
@section(".bss") private var inTitle: bool = false
@section(".bss") private var docDone: bool = false
@section(".bss") private var atLineStart: bool = false
@section(".bss") private var nlCount: ubyte = 0
@section(".bss") private var pendingSpace: bool = false
@section(".bss") private var boldDepth: ubyte = 0
@section(".bss") private var headingLevel: ubyte = 0
@section(".bss") private var monoDepth: ubyte = 0
@section(".bss") private var inPre: bool = false

noinline fun htmlReset(plainMode: bool = false) {
    htmlDocLen = 0
    htmlDocTruncated = false
    htmlTitleLen = 0
    htmlTitleBuf[0] = 0
    htmlRxKb = 0
    htmlRxRem = 0
    htmlPlainMode = plainMode

    st = ST_TEXT
    tagClosing = false
    tagNameLen = 0
    attrQuote = 0
    dashCount = 0
    skipTagLen = 0
    skipCloseLen = 0
    entLen = 0

    inHead = false
    inTitle = false
    docDone = false
    atLineStart = true
    nlCount = 2
    pendingSpace = false
    boldDepth = 0
    headingLevel = 0
    monoDepth = 0
    inPre = false
}

fun htmlIsFull(): bool {
    return htmlDocTruncated || docDone
}

// --- Low-level document emission ---

private noinline fun emitRaw(b: ubyte) {
    if (htmlDocLen >= HTML_DOC_CAP) {
        htmlDocTruncated = true
        return
    }
    htmlDocBuf[htmlDocLen] = b
    htmlDocLen++
}

private noinline fun emitNewline() {
    if (inHead || inTitle || docDone) return
    pendingSpace = false
    if (!inPre && nlCount >= 2) return
    emitRaw(HTML_TOK_NL)
    atLineStart = true
    if (nlCount < 2) nlCount++
}

private noinline fun emitBlankLine() {
    emitNewline()
    emitNewline()
}

private noinline fun emitTitleChar(b: ubyte) {
    if (b == 0x20 || b == 0x09 || b == 0x0a || b == 0x0d) {
        if (htmlTitleLen > 0 && htmlTitleBuf[htmlTitleLen - 1] != a' ' && htmlTitleLen < HTML_TITLE_CAP) {
            htmlTitleBuf[htmlTitleLen] = a' '
            htmlTitleLen++
        }
        return
    }
    if (b >= 0x20 && htmlTitleLen < HTML_TITLE_CAP) {
        htmlTitleBuf[htmlTitleLen] = b
        htmlTitleLen++
    }
}

private noinline fun flushPendingSpace() {
    if (pendingSpace) {
        emitRaw(a' ')
        pendingSpace = false
    }
}

private noinline fun emitTextByte(b: ubyte) {
    if (inTitle) {
        emitTitleChar(b)
        return
    }
    if (inHead || docDone || htmlDocTruncated) return

    if (inPre) {
        if (b == 0x0d) return
        if (b == 0x0a) {
            emitRaw(HTML_TOK_NL)
            atLineStart = true
            nlCount = 1
            return
        }
        if (b == 0x09) {
            emitRaw(a' ')
            emitRaw(a' ')
            atLineStart = false
            nlCount = 0
            return
        }
        if (b >= 0x20) {
            emitRaw(b)
            atLineStart = false
            nlCount = 0
        }
        return
    }

    if (b == 0x20 || b == 0x09 || b == 0x0a || b == 0x0d) {
        if (!atLineStart) {
            pendingSpace = true
        }
        return
    }
    if (b < 0x20) return

    if (pendingSpace) {
        emitRaw(a' ')
        pendingSpace = false
    }
    emitRaw(b)
    atLineStart = false
    nlCount = 0
}

private noinline fun emitCodepoint(cp: uword) {
    if (cp < 0x0020) {
        if (cp == 0x000a || cp == 0x0009) emitTextByte(a' ')
        return
    }
    if (cp < 0x0080) {
        emitTextByte(cp.lo)
    } else if (cp < 0x0800) {
        emitTextByte(0xc0 | (cp ushr 6).toUbyte())
        emitTextByte(0x80 | (cp.lo & 0x3f))
    } else {
        emitTextByte(0xe0 | (cp ushr 12).toUbyte())
        emitTextByte(0x80 | ((cp ushr 6).toUbyte() & 0x3f))
        emitTextByte(0x80 | (cp.lo & 0x3f))
    }
}

// --- Tag & entity table lookups ---

private noinline fun toLowerAscii(c: ubyte): ubyte {
    if (c >= a'A' && c <= a'Z') return c + 32
    return c
}

private noinline fun isTagChar(c: ubyte): bool {
    return (c >= a'a' && c <= a'z') ||
        (c >= a'A' && c <= a'Z') ||
        (c >= a'0' && c <= a'9') ||
        c == a'-' || c == a'_' || c == a':'
}

private noinline fun lookupTag(): ubyte {
    var p: ubyte = 0
    while (true) {
        val action: ubyte = TAG_TABLE[p]
        if (action == 0) return TA_NONE
        val len: ubyte = TAG_TABLE[p + 1]
        p = p + 2
        if (len == tagNameLen) {
            var eq: bool = true
            var i: ubyte = 0
            while (i < len) {
                if (TAG_TABLE[p + i] != tagNameBuf[i]) {
                    eq = false
                    break
                }
                i++
            }
            if (eq) return action
        }
        p = p + len
    }
    return TA_NONE
}

private noinline fun beginSkipTag() {
    var n: ubyte = tagNameLen
    if (n > 10) n = 10
    var i: ubyte = 0
    while (i < n) {
        skipTagBuf[i] = tagNameBuf[i]
        i++
    }
    skipTagLen = n
    st = ST_SKIP_BODY
}

// --- Tag action dispatch (called when '>' closes a tag) ---

private noinline fun applyTag() {
    if (tagNameLen == 0) return

    // Headings <h1>..<h6> handled directly (2 chars)
    if (tagNameLen == 2 && tagNameBuf[0] == a'h' &&
        tagNameBuf[1] >= a'1' && tagNameBuf[1] <= a'6'
    ) {
        if (inHead || docDone) return
        if (!tagClosing) {
            val lvl: ubyte = if (tagNameBuf[1] <= a'3') 1 else 2
            if (lvl == 1) emitBlankLine() else emitNewline()
            headingLevel = lvl
            emitRaw(if (lvl == 1) HTML_TOK_H1 else HTML_TOK_H2)
        } else if (headingLevel != 0) {
            val wasH1: bool = headingLevel == 1
            headingLevel = 0
            if (boldDepth == 0) emitRaw(HTML_TOK_BOLD_OFF)
            if (wasH1) emitBlankLine() else emitNewline()
        }
        return
    }

    val act: ubyte = lookupTag()
    if (act == TA_NONE) return

    if (act == TA_HEAD) {
        inHead = !tagClosing
        return
    }
    if (act == TA_TITLE) {
        inTitle = !tagClosing
        if (tagClosing) {
            while (htmlTitleLen > 0 && htmlTitleBuf[htmlTitleLen - 1] == a' ') {
                htmlTitleLen--
            }
            htmlTitleBuf[htmlTitleLen] = 0
        }
        return
    }
    if (act == TA_BODY) {
        if (!tagClosing) {
            inHead = false
            inTitle = false
        } else {
            docDone = true
        }
        return
    }
    if (act == TA_HTML) {
        if (tagClosing) docDone = true
        return
    }
    if (act == TA_SKIP) {
        if (!tagClosing) beginSkipTag()
        return
    }

    if (inHead || docDone) return

    if (act == TA_BOLD) {
        if (!tagClosing) {
            if (boldDepth == 0 && headingLevel == 0) {
                flushPendingSpace()
                emitRaw(HTML_TOK_BOLD_ON)
            }
            if (boldDepth < 16) boldDepth++
        } else if (boldDepth > 0) {
            boldDepth--
            if (boldDepth == 0 && headingLevel == 0) emitRaw(HTML_TOK_BOLD_OFF)
        }
    } else if (act == TA_PRE) {
        if (!tagClosing) {
            emitBlankLine()
            inPre = true
            if (monoDepth == 0) emitRaw(HTML_TOK_MONO_ON)
            if (monoDepth < 16) monoDepth++
        } else {
            inPre = false
            if (monoDepth > 0) {
                monoDepth--
                if (monoDepth == 0) emitRaw(HTML_TOK_MONO_OFF)
            }
            emitBlankLine()
        }
    } else if (act == TA_CODE) {
        if (!tagClosing) {
            if (monoDepth == 0) {
                flushPendingSpace()
                emitRaw(HTML_TOK_MONO_ON)
            }
            if (monoDepth < 16) monoDepth++
        } else if (monoDepth > 0) {
            monoDepth--
            if (monoDepth == 0) emitRaw(HTML_TOK_MONO_OFF)
        }
    } else if (act == TA_BR) {
        if (!tagClosing) {
            pendingSpace = false
            emitRaw(HTML_TOK_NL)
            atLineStart = true
            if (nlCount < 2) nlCount++
        }
    } else if (act == TA_HR) {
        if (!tagClosing) {
            emitNewline()
            emitRaw(HTML_TOK_HR)
            emitRaw(HTML_TOK_NL)
            atLineStart = true
            nlCount = 1
        }
    } else if (act == TA_LI) {
        if (!tagClosing) {
            emitNewline()
            emitCodepoint(0x2022)
            emitTextByte(a' ')
        } else {
            emitNewline()
        }
    } else if (act == TA_PARA) {
        emitBlankLine()
    } else if (act == TA_BLOCK) {
        emitNewline()
    } else if (act == TA_CELL && tagClosing) {
        emitTextByte(a' ')
        emitTextByte(a'|')
        emitTextByte(a' ')
    }
}

// --- Entity decoder (&...;) ---

private noinline fun flushLiteralEntity() {
    emitTextByte(a'&')
    var i: ubyte = 0
    while (i < entLen) {
        emitTextByte(entBuf[i])
        i++
    }
}

private noinline fun decodeEntity() {
    if (entLen == 0) {
        emitTextByte(a'&')
        emitTextByte(a';')
        return
    }
    // Numeric character reference: &#NNN; or &#xHH;
    if (entBuf[0] == a'#' && entLen >= 2) {
        var cp: uword = 0
        var ok: bool = true
        if (entBuf[1] == a'x' || entBuf[1] == a'X') {
            if (entLen < 3) ok = false
            var i: ubyte = 2
            while (i < entLen && ok) {
                val c: ubyte = entBuf[i]
                var d: ubyte = 0
                if (c >= a'0' && c <= a'9') d = c - a'0'
                else if (c >= a'a' && c <= a'f') d = 10 + (c - a'a')
                else if (c >= a'A' && c <= a'F') d = 10 + (c - a'A')
                else ok = false
                cp = (cp shl 4) | d.toUword()
                i++
            }
        } else {
            var i: ubyte = 1
            while (i < entLen && ok) {
                val c: ubyte = entBuf[i]
                if (c >= a'0' && c <= a'9') {
                    cp = (cp * 10) + (c - a'0').toUword()
                } else {
                    ok = false
                }
                i++
            }
        }
        if (ok && cp > 0) {
            emitCodepoint(cp)
            return
        }
    }

    // Named HTML entity table scan
    var p: ubyte = 0
    while (true) {
        val len: ubyte = ENT_TABLE[p]
        if (len == 0) break
        val cpLo: ubyte = ENT_TABLE[p + 1]
        val cpHi: ubyte = ENT_TABLE[p + 2]
        p = p + 3
        if (len == entLen) {
            var eq: bool = true
            var i: ubyte = 0
            while (i < len) {
                if (ENT_TABLE[p + i] != entBuf[i]) {
                    eq = false
                    break
                }
                i++
            }
            if (eq) {
                emitCodepoint(uword(cpHi, cpLo))
                return
            }
        }
        p = p + len
    }

    // Unknown entity: emit verbatim
    flushLiteralEntity()
    emitTextByte(a';')
}

// --- Public streaming entry points ---

noinline fun htmlFeedByte(b: ubyte) {
    htmlRxRem++
    if (htmlRxRem >= 1024) {
        htmlRxRem = 0
        htmlRxKb++
    }
    if (htmlDocTruncated || docDone) return

    if (htmlPlainMode) {
        if (b == 0x0d) return
        if (b == 0x0a) {
            emitRaw(HTML_TOK_NL)
        } else if (b == 0x09) {
            emitRaw(a' ')
            emitRaw(a' ')
        } else if (b >= 0x20) {
            emitRaw(b)
        }
        return
    }

    if (st == ST_TEXT) {
        if (b == a'<') {
            st = ST_TAG_START
            tagClosing = false
            tagNameLen = 0
        } else if (b == a'&') {
            st = ST_ENTITY
            entLen = 0
        } else {
            emitTextByte(b)
        }
    } else if (st == ST_TAG_START) {
        if (b == a'/') {
            tagClosing = true
            st = ST_TAG_NAME
        } else if (b == a'!') {
            dashCount = 0
            st = ST_BANG
        } else if (b == a'?') {
            attrQuote = 0
            st = ST_TAG_ATTR
        } else if (isTagChar(b)) {
            tagNameBuf[0] = toLowerAscii(b)
            tagNameLen = 1
            st = ST_TAG_NAME
        } else {
            emitTextByte(a'<')
            st = ST_TEXT
            if (b == a'<') {
                st = ST_TAG_START
            } else {
                emitTextByte(b)
            }
        }
    } else if (st == ST_TAG_NAME) {
        if (isTagChar(b)) {
            if (tagNameLen < 12) {
                tagNameBuf[tagNameLen] = toLowerAscii(b)
                tagNameLen++
            }
        } else if (b == a'>') {
            st = ST_TEXT
            applyTag()
        } else {
            attrQuote = 0
            st = ST_TAG_ATTR
        }
    } else if (st == ST_TAG_ATTR) {
        if (attrQuote != 0) {
            if (b == attrQuote) attrQuote = 0
        } else if (b == a'"' || b == a'\'') {
            attrQuote = b
        } else if (b == a'>') {
            st = ST_TEXT
            applyTag()
        }
    } else if (st == ST_BANG) {
        if (b == a'-') {
            dashCount++
            if (dashCount >= 2) {
                dashCount = 0
                st = ST_COMMENT
            }
        } else if (b == a'>') {
            st = ST_TEXT
        } else {
            attrQuote = 0
            tagNameLen = 0
            st = ST_TAG_ATTR
        }
    } else if (st == ST_COMMENT) {
        if (b == a'-') {
            if (dashCount < 2) dashCount++
        } else if (b == a'>' && dashCount >= 2) {
            st = ST_TEXT
        } else {
            dashCount = 0
        }
    } else if (st == ST_SKIP_BODY) {
        if (b == a'<') {
            st = ST_SKIP_CLOSE_LT
        }
    } else if (st == ST_SKIP_CLOSE_LT) {
        if (b == a'/') {
            skipCloseLen = 0
            st = ST_SKIP_CLOSE_NAME
        } else if (b != a'<') {
            st = ST_SKIP_BODY
        }
    } else if (st == ST_SKIP_CLOSE_NAME) {
        if (isTagChar(b)) {
            if (skipCloseLen < 10) {
                skipCloseBuf[skipCloseLen] = toLowerAscii(b)
                skipCloseLen++
            }
        } else {
            var matched: bool = (skipCloseLen == skipTagLen)
            var i: ubyte = 0
            while (matched && i < skipTagLen) {
                if (skipCloseBuf[i] != skipTagBuf[i]) matched = false
                i++
            }
            if (matched) {
                if (b == a'>') {
                    st = ST_TEXT
                } else {
                    tagNameLen = 0
                    attrQuote = 0
                    st = ST_TAG_ATTR
                }
            } else {
                st = if (b == a'<') ST_SKIP_CLOSE_LT else ST_SKIP_BODY
            }
        }
    } else if (st == ST_ENTITY) {
        if (b == a';') {
            st = ST_TEXT
            decodeEntity()
        } else if (entLen < 10 &&
            ((b >= a'a' && b <= a'z') ||
             (b >= a'A' && b <= a'Z') ||
             (b >= a'0' && b <= a'9') ||
             b == a'#')
        ) {
            entBuf[entLen] = b
            entLen++
        } else {
            st = ST_TEXT
            flushLiteralEntity()
            if (b == a'<') {
                st = ST_TAG_START
                tagClosing = false
                tagNameLen = 0
            } else if (b == a'&') {
                st = ST_ENTITY
                entLen = 0
            } else {
                emitTextByte(b)
            }
        }
    }
}

noinline fun htmlFeedChunk(buf: ubyte[], len: ubyte): bool {
    var i: ubyte = 0
    while (i < len) {
        htmlFeedByte(buf[i])
        if (htmlDocTruncated || docDone) return false
        i++
    }
    return true
}

// Finalize document after EOF: strip trailing blank lines & partial UTF-8 sequence.
noinline fun htmlFinish() {
    if (st == ST_ENTITY) {
        flushLiteralEntity()
        st = ST_TEXT
    }
    while (htmlTitleLen > 0 && htmlTitleBuf[htmlTitleLen - 1] == a' ') {
        htmlTitleLen--
    }
    htmlTitleBuf[htmlTitleLen] = 0
    if (htmlDocTruncated && htmlDocLen > 0) {
        // Drop any trailing incomplete UTF-8 sequence safely.
        var p: uword = htmlDocLen
        while (p > 0 && (htmlDocBuf[p - 1] & 0xc0) == 0x80) p--
        if (p > 0 && (htmlDocBuf[p - 1] & 0x80) != 0) {
            val lead: ubyte = htmlDocBuf[p - 1]
            val cont: uword = htmlDocLen - p
            val need: uword = if ((lead & 0xf0) == 0xe0) 2 else if ((lead & 0xe0) == 0xc0) 1 else 3
            if (cont < need) htmlDocLen = p - 1
        }
    }
    while (htmlDocLen > 0 && htmlDocBuf[htmlDocLen - 1] == HTML_TOK_NL) {
        htmlDocLen--
    }
}
