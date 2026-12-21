package wolin.gui

// Compact UTF-8/ASCII URL normalization, relative URL resolution, and GET
// query-string encoding for Wolin OS `app_web` (zero heap, zero PETSCII).

private const val HEX_UPPER: ubyte[16] = [
    0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37,
    0x38, 0x39, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46
]

private noinline fun urlLower(c: ubyte): ubyte {
    if (c >= a'A' && c <= a'Z') return c + 32
    return c
}

noinline fun webStartsWithCaseAt(buf: ubyte[], off: ubyte, len: ubyte, prefix: string): bool {
    var i: ubyte = 0
    while (prefix[i] != 0) {
        if (i >= len) return false
        if (urlLower(buf[off + i]) != urlLower(prefix[i])) return false
        i++
    }
    return true
}

noinline fun webStartsWithCase(buf: ubyte[], len: ubyte, prefix: string): bool {
    return webStartsWithCaseAt(buf, 0, len, prefix)
}

private noinline fun isSpace(c: ubyte): bool {
    return c == a' ' || c == 0x09 || c == 0x0d || c == 0x0a
}

private noinline fun copyRange(
    var dst: ubyte[],
    dstStart: ubyte,
    src: ubyte[],
    srcStart: ubyte,
    count: ubyte,
    maxLen: ubyte
): ubyte {
    var p: ubyte = dstStart
    var i: ubyte = 0
    while (i < count && p < maxLen) {
        dst[p] = src[srcStart + i]
        p++; i++
    }
    return p
}

// Trim spaces and prepend `http://` if no `http://`, `https://`, or `about:` scheme is present.
noinline fun webNormalizeUrl(var buf: ubyte[], len: ubyte, maxLen: ubyte): ubyte {
    var s: ubyte = 0
    var e: ubyte = len
    while (s < e && isSpace(buf[s])) s++
    while (e > s && isSpace(buf[e - 1])) e--
    val trimmed: ubyte = e - s
    if (s > 0) {
        var i: ubyte = 0
        while (i < trimmed) {
            buf[i] = buf[s + i]
            i++
        }
    }
    buf[trimmed] = 0
    if (trimmed == 0) return 0
    if (webStartsWithCase(buf, trimmed, a"http://") ||
        webStartsWithCase(buf, trimmed, a"https://") ||
        webStartsWithCase(buf, trimmed, a"about:")
    ) {
        return trimmed
    }
    if (trimmed + 7 > maxLen) return trimmed
    var k: ubyte = trimmed
    while (k > 0) {
        k--
        buf[k + 7] = buf[k]
    }
    buf[0] = a'h'; buf[1] = a't'; buf[2] = a't'; buf[3] = a'p'
    buf[4] = a':'; buf[5] = a'/'; buf[6] = a'/'
    val outLen: ubyte = trimmed + 7
    buf[outLen] = 0
    return outLen
}

private noinline fun findAuthorityEnd(base: ubyte[], baseLen: ubyte): ubyte {
    var p: ubyte = 0
    var slashes: ubyte = 0
    while (p < baseLen) {
        val c: ubyte = base[p]
        if (c == a'/') {
            slashes++
            if (slashes == 3) return p
        } else if (slashes >= 2 && (c == a'?' || c == a'#')) {
            return p
        }
        p++
    }
    return baseLen
}

// Resolve `href` against `base` into `out` (max `maxLen` bytes + NUL).
// Strips `#fragment`. Returns 0 for empty, `#fragment`-only, or non-HTTP schemes.
noinline fun webResolveUrl(
    base: ubyte[],
    baseLen: ubyte,
    href: ubyte[],
    hrefLen: ubyte,
    var out: ubyte[],
    maxLen: ubyte
): ubyte {
    var hs: ubyte = 0
    var he: ubyte = hrefLen
    while (hs < he && isSpace(href[hs])) hs++
    while (he > hs && isSpace(href[he - 1])) he--

    var scan: ubyte = hs
    while (scan < he) {
        if (href[scan] == a'#') {
            he = scan
            break
        }
        scan++
    }
    val hLen: ubyte = he - hs
    if (hLen == 0) {
        out[0] = 0
        return 0
    }

    // Absolute http:// or https://
    if (webStartsWithCaseAt(href, hs, hLen, a"http://") ||
        webStartsWithCaseAt(href, hs, hLen, a"https://")
    ) {
        val p: ubyte = copyRange(out, 0, href, hs, hLen, maxLen)
        out[p] = 0
        return p
    }

    // Protocol-relative //host/path
    if (hLen >= 2 && href[hs] == a'/' && href[hs + 1] == a'/') {
        var cIdx: ubyte = 0
        while (cIdx < baseLen && base[cIdx] != a':' && base[cIdx] != a'/') cIdx++
        var p: ubyte = 0
        if (cIdx < baseLen && base[cIdx] == a':') {
            p = copyRange(out, 0, base, 0, cIdx + 1, maxLen)
        } else if (maxLen >= 5) {
            out[0] = a'h'; out[1] = a't'; out[2] = a't'; out[3] = a'p'; out[4] = a':'
            p = 5
        }
        p = copyRange(out, p, href, hs, hLen, maxLen)
        out[p] = 0
        return p
    }

    // Reject other schemes (colon before '/' or '?')
    scan = hs
    while (scan < he) {
        val c: ubyte = href[scan]
        if (c == a'/' || c == a'?') break
        if (c == a':') {
            out[0] = 0
            return 0
        }
        scan++
    }

    val authEnd: ubyte = findAuthorityEnd(base, baseLen)

    // Root-relative /path
    if (href[hs] == a'/') {
        var p: ubyte = copyRange(out, 0, base, 0, authEnd, maxLen)
        p = copyRange(out, p, href, hs, hLen, maxLen)
        out[p] = 0
        return p
    }

    // Query-relative ?query
    if (href[hs] == a'?') {
        var bEnd: ubyte = 0
        while (bEnd < baseLen && base[bEnd] != a'?' && base[bEnd] != a'#') bEnd++
        var p: ubyte = copyRange(out, 0, base, 0, bEnd, maxLen)
        p = copyRange(out, p, href, hs, hLen, maxLen)
        out[p] = 0
        return p
    }

    // Directory-relative path (supports ./ and ../ + optional ?query)
    var p: ubyte = copyRange(out, 0, base, 0, authEnd, maxLen)
    val rootSlashPos: ubyte = p
    if (p < maxLen) {
        out[p] = a'/'
        p++
    }
    var basePathEnd: ubyte = authEnd
    while (basePathEnd < baseLen && base[basePathEnd] != a'?' && base[basePathEnd] != a'#') basePathEnd++
    var lastSlash: ubyte = authEnd
    scan = authEnd
    while (scan < basePathEnd) {
        if (base[scan] == a'/') lastSlash = scan
        scan++
    }
    if (lastSlash > authEnd) {
        p = copyRange(out, p, base, authEnd + 1, lastSlash - authEnd, maxLen)
    }

    var qPos: ubyte = hs
    while (qPos < he && href[qPos] != a'?') qPos++

    var cur: ubyte = hs
    while (cur < qPos) {
        var segEnd: ubyte = cur
        while (segEnd < qPos && href[segEnd] != a'/') segEnd++
        val segLen: ubyte = segEnd - cur
        val hasSlash: bool = segEnd < qPos

        if (segLen == 1 && href[cur] == a'.') {
            // skip "./"
        } else if (segLen == 2 && href[cur] == a'.' && href[cur + 1] == a'.') {
            if (p > rootSlashPos + 1) {
                p--
                while (p > rootSlashPos + 1 && out[p - 1] != a'/') p--
            }
        } else {
            p = copyRange(out, p, href, cur, segLen, maxLen)
            if (hasSlash && p < maxLen) {
                out[p] = a'/'
                p++
            }
        }
        cur = if (hasSlash) segEnd + 1 else segEnd
    }

    p = copyRange(out, p, href, qPos, he - qPos, maxLen)
    out[p] = 0
    return p
}

// Build `<action>?<paramName>=<urlencoded(query)>`.
noinline fun webBuildSearchUrl(
    action: ubyte[],
    actionLen: ubyte,
    paramName: ubyte[],
    paramLen: ubyte,
    query: ubyte[],
    queryLen: ubyte,
    var out: ubyte[],
    maxLen: ubyte
): ubyte {
    var hasQ: bool = false
    var i: ubyte = 0
    while (i < actionLen) {
        if (action[i] == a'?') { hasQ = true; break }
        i++
    }
    var p: ubyte = copyRange(out, 0, action, 0, actionLen, maxLen)
    if (p < maxLen) { out[p] = if (hasQ) a'&' else a'?'; p++ }
    p = copyRange(out, p, paramName, 0, paramLen, maxLen)
    if (p < maxLen) { out[p] = a'='; p++ }
    i = 0
    while (i < queryLen && p < maxLen) {
        val c: ubyte = query[i]
        if (c == a' ') {
            out[p] = a'+'; p++
        } else if ((c >= a'a' && c <= a'z') || (c >= a'A' && c <= a'Z') ||
            (c >= a'0' && c <= a'9') || c == a'-' || c == a'_' || c == a'.' || c == a'~'
        ) {
            out[p] = c; p++
        } else if (p + 3 <= maxLen) {
            out[p] = a'%'
            out[p + 1] = HEX_UPPER[(c ushr 4) & 0x0f]
            out[p + 2] = HEX_UPPER[c & 0x0f]
            p = p + 3
        } else {
            break
        }
        i++
    }
    out[p] = 0
    return p
}
