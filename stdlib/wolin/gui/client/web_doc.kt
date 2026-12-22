package wolin.gui

// Streaming UTF-8 document & clickable link-span builder for Meatloaf `hq`
// responses (`examples/gui_os/app_web.kt`), backed by the process's private
// REU arena (`reu_buf.kt`).
//
// Operates strictly in native UTF-8 end-to-end (Meatloaf `UTF8:1`, Wolin OS
// `WFN1` system font — zero PETSCII conversion).

const val WEB_DOC_CAP: uword = 16384
const val WEB_TITLE_CAP: ubyte = 47
const val WEB_MAX_BLOCKS: ubyte = 250
const val WEB_MAX_LINKS: ubyte = 128
const val WEB_LINK_NONE: ubyte = 0xff

// Inline formatting tokens stored inside `webDocBuf` (< 0x20):
const val WEB_TOK_BOLD_ON: ubyte = 0x01
const val WEB_TOK_BOLD_OFF: ubyte = 0x02
const val WEB_TOK_H1: ubyte = 0x03       // <h1>..<h3> heading (bold + rule)
const val WEB_TOK_H2: ubyte = 0x04       // <h4>..<h6> subheading (bold)
const val WEB_TOK_HR: ubyte = 0x05       // <hr> divider
const val WEB_TOK_MONO_ON: ubyte = 0x06  // <pre> / <code> monospace start
const val WEB_TOK_MONO_OFF: ubyte = 0x07 // <pre> / <code> monospace end
const val WEB_TOK_NL: ubyte = 0x0a       // line break

// Block tag kinds captured from `hq[*]:tag`
const val WEB_BLK_P: ubyte = 0
const val WEB_BLK_H1: ubyte = 1
const val WEB_BLK_H2: ubyte = 2
const val WEB_BLK_LI: ubyte = 3
const val WEB_BLK_PRE: ubyte = 4
const val WEB_BLK_HR: ubyte = 5

// Line-stream mode IDs (shared CR/LF line splitter)
private const val LM_TAGS: ubyte = 0
private const val LM_LINKS: ubyte = 1
private const val LM_LINKS_ONLY: ubyte = 2

// --- Output document (REU-backed 16 KiB) & link-span storage (.bss) ---

@section(".bss") var webDocBuf: ReuByteBuf
@section(".bss") var webDocLen: uword = 0
@section(".bss") var webDocTruncated: bool = false
@section(".bss") var webTitleBuf: ubyte[48]
@section(".bss") var webTitleLen: ubyte = 0

@section(".bss") var webTagsBuf: ReuByteBuf
@section(".bss") var webBlockTagCount: ubyte = 0

@section(".bss") var webLinkTable: ReuSlotTable
@section(".bss") private var linkRec: ubyte[6]
@section(".bss") var webLinkCount: ubyte = 0

// --- Streaming pass state (.bss) ---

@section(".bss") private var lineBuf: ubyte[64]
@section(".bss") private var lineLen: ubyte = 0
@section(".bss") private var lastWasCr: bool = false

@section(".bss") private var curBlockIdx: ubyte = 0
@section(".bss") private var blockStarted: bool = false
@section(".bss") private var blockEntryDocLen: uword = 0
@section(".bss") private var blockEntryNlCount: ubyte = 0
@section(".bss") private var curTextStart: uword = 0
@section(".bss") private var prevTextStart: uword = 0
@section(".bss") private var prevTextLen: uword = 0
@section(".bss") private var nlCount: ubyte = 0

@section(".bss") private var linkDomIdx: uword = 0
@section(".bss") private var linkMatchCursor: uword = 0

noinline fun webDocByteAt(pos: uword): ubyte {
    return webDocBuf.get(pos)
}

private noinline fun storeLinkRec(idx: ubyte, start: uword, end: uword, domIdx: uword) {
    webLinkTable.ensureAlloc(WEB_MAX_LINKS, 6)
    linkRec[0] = start.lo; linkRec[1] = start.hi
    linkRec[2] = end.lo; linkRec[3] = end.hi
    linkRec[4] = domIdx.lo; linkRec[5] = domIdx.hi
    webLinkTable.writeSlot(idx, linkRec, 6)
}

noinline fun webLinkGetStart(idx: ubyte): uword {
    webLinkTable.readSlot(idx, linkRec, 6)
    return uword(linkRec[1], linkRec[0])
}

noinline fun webLinkGetEnd(idx: ubyte): uword {
    webLinkTable.readSlot(idx, linkRec, 6)
    return uword(linkRec[3], linkRec[2])
}

noinline fun webLinkGetDomIdx(idx: ubyte): uword {
    webLinkTable.readSlot(idx, linkRec, 6)
    return uword(linkRec[5], linkRec[4])
}

noinline fun webDocReset() {
    webDocBuf.ensureAlloc(WEB_DOC_CAP)
    webLinkTable.ensureAlloc(WEB_MAX_LINKS, 6)
    webDocLen = 0
    webDocTruncated = false
    webTitleLen = 0
    webTitleBuf[0] = 0
    webBlockTagCount = 0
    webLinkCount = 0
    lineLen = 0
    lastWasCr = false
    curBlockIdx = 0
    blockStarted = false
    prevTextStart = 0
    prevTextLen = 0
    nlCount = 2
    linkDomIdx = 0
    linkMatchCursor = 0
}

private noinline fun emitRaw(b: ubyte) {
    if (!webDocBuf.append(b)) {
        webDocTruncated = true
        return
    }
    webDocLen = webDocBuf.len
}

private noinline fun emitBullet() {
    emitRaw(0xe2); emitRaw(0x80); emitRaw(0xa2); emitRaw(a' ')
}

private noinline fun emitNl() {
    if (nlCount >= 1) return
    emitRaw(WEB_TOK_NL)
    nlCount = 1
}

private noinline fun emitBlank() {
    while (nlCount < 2) {
        emitRaw(WEB_TOK_NL)
        nlCount++
    }
}

private noinline fun trimUtf8Tail() {
    if (webDocTruncated && webDocLen > 0) {
        // Drop any trailing UTF-8 continuation bytes & orphan lead byte safely
        while (webDocLen > 0 && (webDocByteAt(webDocLen - 1) & 0xc0) == 0x80) webDocLen--
        if (webDocLen > 0 && (webDocByteAt(webDocLen - 1) & 0x80) != 0) webDocLen--
    }
    while (webDocLen > 0 && webDocByteAt(webDocLen - 1) == WEB_TOK_NL) {
        webDocLen--
    }
    webDocBuf.len = webDocLen
}

private noinline fun asciiLower(c: ubyte): ubyte {
    if (c >= a'A' && c <= a'Z') return c + 32
    return c
}

// --- Title streaming (`hq title`) ---

noinline fun webDocFeedTitleChunk(buf: ubyte[], len: ubyte) {
    var i: ubyte = 0
    while (i < len) {
        val b: ubyte = buf[i]
        if (b <= a' ') {
            if (webTitleLen > 0 && webTitleBuf[webTitleLen - 1] != a' ' && webTitleLen < WEB_TITLE_CAP) {
                webTitleBuf[webTitleLen] = a' '
                webTitleLen++
            }
        } else if (webTitleLen < WEB_TITLE_CAP) {
            webTitleBuf[webTitleLen] = b
            webTitleLen++
        }
        i++
    }
}

noinline fun webDocFinishTitle() {
    while (webTitleLen > 0 && webTitleBuf[webTitleLen - 1] == a' ') webTitleLen--
    webTitleBuf[webTitleLen] = 0
}

// --- Shared CR/LF line splitter for Tags, Links, and Links-Only passes ---

private noinline fun isWordBoundary(c: ubyte): bool {
    if (c <= a' ') return true
    if ((c >= a'a' && c <= a'z') || (c >= a'A' && c <= a'Z') ||
        (c >= a'0' && c <= a'9') || (c & 0x80) != 0
    ) return false
    return true
}

private noinline fun matchLinkLabelInDoc(len: ubyte) {
    if (len == 0 || webLinkCount >= WEB_MAX_LINKS || linkMatchCursor >= webDocLen) return
    val needBound: bool = len <= 3
    if (webDocLen < len.toUword()) return
    val limit: uword = webDocLen - len.toUword()
    val first: ubyte = lineBuf[0]
    var p: uword = linkMatchCursor
    while (p <= limit) {
        if (webDocByteAt(p) == first) {
            var ok: bool = !needBound || p == 0 || isWordBoundary(webDocByteAt(p - 1))
            var q: uword = p + 1
            var j: ubyte = 1
            while (ok && j < len) {
                if (webDocByteAt(q) != lineBuf[j]) ok = false
                q++; j++
            }
            if (ok && (!needBound || q >= webDocLen || isWordBoundary(webDocByteAt(q)))) {
                storeLinkRec(webLinkCount, p, q, linkDomIdx)
                webLinkCount++
                linkMatchCursor = q
                return
            }
        }
        p++
    }
}

private noinline fun commitLine(mode: ubyte) {
    while (lineLen > 0 && lineBuf[lineLen - 1] == a' ') lineLen--
    if (mode == LM_TAGS) {
        if (lineLen > 0 && webBlockTagCount < WEB_MAX_BLOCKS) {
            var k: ubyte = WEB_BLK_P
            val c0: ubyte = asciiLower(lineBuf[0])
            if (lineLen == 2) {
                val c1: ubyte = asciiLower(lineBuf[1])
                if (c0 == a'h' && c1 >= a'1' && c1 <= a'3') k = WEB_BLK_H1
                else if (c0 == a'h' && c1 >= a'4' && c1 <= a'6') k = WEB_BLK_H2
                else if (c0 == a'l' && c1 == a'i') k = WEB_BLK_LI
                else if (c0 == a'h' && c1 == a'r') k = WEB_BLK_HR
            } else if (lineLen == 3 && c0 == a'p' && asciiLower(lineBuf[1]) == a'r' && asciiLower(lineBuf[2]) == a'e') {
                k = WEB_BLK_PRE
            }
            webTagsBuf.set(webBlockTagCount.toUword(), k)
            webBlockTagCount++
        }
    } else if (mode == LM_LINKS) {
        if (lineLen > 0) matchLinkLabelInDoc(lineLen)
        linkDomIdx++
    } else {
        if (lineLen > 0 && !webDocTruncated && webLinkCount < WEB_MAX_LINKS) {
            if (webDocLen > 0) emitRaw(WEB_TOK_NL)
            emitBullet()
            val start: uword = webDocLen
            var i: ubyte = 0
            while (i < lineLen && !webDocTruncated) {
                emitRaw(lineBuf[i])
                i++
            }
            if (webDocLen > start) {
                storeLinkRec(webLinkCount, start, webDocLen, linkDomIdx)
                webLinkCount++
            }
        }
        linkDomIdx++
    }
    lineLen = 0
}

private noinline fun feedLineChunk(mode: ubyte, buf: ubyte[], len: ubyte): bool {
    val maxLine: ubyte = if (mode == LM_TAGS) 12 else 64
    var i: ubyte = 0
    while (i < len) {
        if (mode == LM_LINKS_ONLY && webDocTruncated) return false
        val b: ubyte = buf[i]
        if (b == 0x0d) {
            commitLine(mode)
            lastWasCr = true
        } else if (b == 0x0a) {
            if (!lastWasCr) commitLine(mode)
            lastWasCr = false
        } else {
            lastWasCr = false
            if (b >= 0x20 && !(lineLen == 0 && b == a' ') && lineLen < maxLine) {
                lineBuf[lineLen] = b
                lineLen++
            }
        }
        i++
    }
    return !webDocTruncated
}

// --- Public Pass 1 (Tags) ---

noinline fun webDocBeginTags() {
    webTagsBuf.ensureAlloc(256)
    webBlockTagCount = 0
    lineLen = 0
    lastWasCr = false
}

fun webDocFeedTagsChunk(buf: ubyte[], len: ubyte) {
    feedLineChunk(LM_TAGS, buf, len)
}

fun webDocFinishTags() {
    if (lineLen > 0) commitLine(LM_TAGS)
}

// --- Public Pass 2 (Blocks) ---

private noinline fun currentBlockTag(): ubyte {
    return if (curBlockIdx < webBlockTagCount) webTagsBuf.get(curBlockIdx.toUword()) else WEB_BLK_P
}

private noinline fun endCurrentBlock() {
    val tag: ubyte = currentBlockTag()
    if (tag == WEB_BLK_HR) {
        if (!blockStarted) {
            emitNl()
            emitRaw(WEB_TOK_HR)
            emitRaw(WEB_TOK_NL)
            nlCount = 2
        }
        blockStarted = false
        if (curBlockIdx < 255) curBlockIdx++
        return
    }
    if (blockStarted) {
        while (webDocLen > curTextStart && webDocByteAt(webDocLen - 1) == a' ') webDocLen--
        webDocBuf.len = webDocLen
        val curLen: uword = webDocLen - curTextStart
        var dup: bool = curLen == 0
        if (!dup && curLen == prevTextLen) {
            dup = true
            var a: uword = curTextStart
            var b: uword = prevTextStart
            while (a < webDocLen) {
                if (webDocByteAt(a) != webDocByteAt(b)) {
                    dup = false
                    break
                }
                a++; b++
            }
        }
        if (dup) {
            webDocLen = blockEntryDocLen
            webDocBuf.len = webDocLen
            nlCount = blockEntryNlCount
        } else {
            prevTextStart = curTextStart
            prevTextLen = curLen
            if (tag == WEB_BLK_PRE) emitRaw(WEB_TOK_MONO_OFF)
            nlCount = 0
            if (tag == WEB_BLK_H1 || tag == WEB_BLK_P || tag == WEB_BLK_PRE) emitBlank() else emitNl()
        }
        blockStarted = false
    }
    if (curBlockIdx < 255) curBlockIdx++
}

noinline fun webDocBeginBlocks() {
    webDocBuf.ensureAlloc(WEB_DOC_CAP)
    webDocLen = 0
    webDocTruncated = false
    curBlockIdx = 0
    blockStarted = false
    prevTextStart = 0
    prevTextLen = 0
    nlCount = 2
    lastWasCr = false
}

noinline fun webDocFeedBlocksChunk(buf: ubyte[], len: ubyte): bool {
    var i: ubyte = 0
    while (i < len) {
        if (webDocTruncated) return false
        val b: ubyte = buf[i]
        if (b == 0x0d) {
            endCurrentBlock()
            lastWasCr = true
        } else if (b == 0x0a) {
            if (!lastWasCr) endCurrentBlock()
            lastWasCr = false
        } else {
            lastWasCr = false
            if (b >= 0x20) {
                if (!blockStarted) {
                    if (b == a' ') { i++; continue }
                    blockStarted = true
                    blockEntryDocLen = webDocLen
                    blockEntryNlCount = nlCount
                    val tag: ubyte = currentBlockTag()
                    if (tag == WEB_BLK_H1) { emitBlank(); emitRaw(WEB_TOK_H1) }
                    else if (tag == WEB_BLK_H2) { emitNl(); emitRaw(WEB_TOK_H2) }
                    else if (tag == WEB_BLK_LI) { emitNl(); emitBullet() }
                    else if (tag == WEB_BLK_PRE) { emitBlank(); emitRaw(WEB_TOK_MONO_ON) }
                    else emitBlank()
                    curTextStart = webDocLen
                }
                emitRaw(b)
            }
        }
        i++
    }
    return !webDocTruncated
}

noinline fun webDocFinishBlocks() {
    if (blockStarted || (currentBlockTag() == WEB_BLK_HR && curBlockIdx < webBlockTagCount)) {
        endCurrentBlock()
    }
    trimUtf8Tail()
}

// --- Public Pass 3 (Links) & Links-Only Mode ---

noinline fun webDocBeginLinks() {
    webLinkCount = 0
    linkDomIdx = 0
    linkMatchCursor = 0
    lineLen = 0
    lastWasCr = false
}

fun webDocFeedLinksChunk(buf: ubyte[], len: ubyte) {
    feedLineChunk(LM_LINKS, buf, len)
}

fun webDocFinishLinks() {
    if (lineLen > 0) commitLine(LM_LINKS)
}

noinline fun webDocBeginLinksOnly() {
    webDocBuf.ensureAlloc(WEB_DOC_CAP)
    webDocLen = 0
    webDocTruncated = false
    webLinkCount = 0
    linkDomIdx = 0
    lineLen = 0
    lastWasCr = false
}

fun webDocFeedLinksOnlyChunk(buf: ubyte[], len: ubyte): bool {
    return feedLineChunk(LM_LINKS_ONLY, buf, len)
}

noinline fun webDocFinishLinksOnly() {
    if (lineLen > 0) commitLine(LM_LINKS_ONLY)
    trimUtf8Tail()
}

// --- Plain-text mode (`r-b`) ---

noinline fun webDocBeginPlain() {
    webDocBuf.ensureAlloc(WEB_DOC_CAP)
    webDocLen = 0
    webDocTruncated = false
    webLinkCount = 0
}

noinline fun webDocFeedPlainChunk(buf: ubyte[], len: ubyte): bool {
    var i: ubyte = 0
    while (i < len) {
        if (webDocTruncated) return false
        val b: ubyte = buf[i]
        if (b == 0x0a) emitRaw(WEB_TOK_NL)
        else if (b == 0x09) { emitRaw(a' '); emitRaw(a' ') }
        else if (b >= 0x20) emitRaw(b)
        i++
    }
    return !webDocTruncated
}

noinline fun webDocFinishPlain() {
    trimUtf8Tail()
}

// --- Static/welcome helpers & sorted link hit-test ---

noinline fun webDocAppendTok(tok: ubyte) {
    emitRaw(tok)
}

noinline fun webDocAppendStr(s: string) {
    var i: uword = 0
    while (s[i] != 0 && !webDocTruncated) {
        emitRaw(s[i])
        i++
    }
}

noinline fun webDocAddLink(start: uword, end: uword, domIdx: uword) {
    if (webLinkCount >= WEB_MAX_LINKS || end <= start) return
    storeLinkRec(webLinkCount, start, end, domIdx)
    webLinkCount++
}

noinline fun webLinkAtOffset(pos: uword): ubyte {
    var k: ubyte = 0
    while (k < webLinkCount) {
        webLinkTable.readSlot(k, linkRec, 6)
        val s: uword = uword(linkRec[1], linkRec[0])
        if (pos < s) return WEB_LINK_NONE
        if (pos < uword(linkRec[3], linkRec[2])) return k
        k++
    }
    return WEB_LINK_NONE
}
