package wolin

// Safe, bounded operations for NUL-terminated PETSCII strings (`string` and
// mutable `ubyte[]` buffers). Every function that scans or writes a string
// takes an explicit length or buffer-capacity bound (`uword`) so missing NUL
// terminators or small destination buffers cannot walk past bounds or overflow.

const val STR_NOT_FOUND: uword = 0xffff

// --- Character classification and PETSCII case conversion ---

fun isDigit(ch: ubyte): bool {
    return ch >= '0' && ch <= '9'
}

fun isLower(ch: ubyte): bool {
    return ch >= 'a' && ch <= 'z'
}

fun isUpper(ch: ubyte): bool {
    return ch >= 'A' && ch <= 'Z'
}

fun isAlpha(ch: ubyte): bool {
    return isLower(ch) || isUpper(ch)
}

fun isAlnum(ch: ubyte): bool {
    return isAlpha(ch) || isDigit(ch)
}

fun isSpace(ch: ubyte): bool {
    return ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'
}

fun isHexDigit(ch: ubyte): bool {
    if (isDigit(ch)) {
        return true
    }
    if (ch >= 'a' && ch <= 'f') {
        return true
    }
    return ch >= 'A' && ch <= 'F'
}

// Convert PETSCII lowercase ('a'..'z', $41..$5A) to uppercase ('A'..'Z', $C1..$DA).
fun toUpperChar(ch: ubyte): ubyte {
    if (isLower(ch)) {
        return ch + 0x80
    }
    return ch
}

// Convert PETSCII uppercase ('A'..'Z', $C1..$DA) to lowercase ('a'..'z', $41..$5A).
fun toLowerChar(ch: ubyte): ubyte {
    if (isUpper(ch)) {
        return ch - 0x80
    }
    return ch
}

// --- Length and emptiness ---

// Return the number of bytes before the first NUL, scanning at most [maxLen] bytes.
fun strLen(s: string, maxLen: uword = 0xffff): uword {
    var i: uword = 0
    while (i < maxLen && s[i] != 0) {
        i++
    }
    return i
}

fun strLen(s: ubyte[], maxLen: uword): uword {
    var i: uword = 0
    while (i < maxLen && s[i] != 0) {
        i++
    }
    return i
}

fun strIsEmpty(s: string): bool {
    return s[0] == 0
}

fun strIsEmpty(s: ubyte[]): bool {
    return s[0] == 0
}

// --- Safe copy and concatenation ---

// Copy NUL-terminated [src] into [dst] of capacity [dstSize] bytes.
// Always writes a NUL terminator when [dstSize] > 0. Returns the resulting
// string length in [dst] (at most [dstSize] - 1).
fun strCopy(dst: ubyte[], src: string, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    val limit: uword = dstSize - 1
    var i: uword = 0
    while (i < limit && src[i] != 0) {
        dst[i] = src[i]
        i++
    }
    dst[i] = 0
    return i
}

fun strCopy(dst: ubyte[], src: ubyte[], dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    val limit: uword = dstSize - 1
    var i: uword = 0
    while (i < limit && src[i] != 0) {
        dst[i] = src[i]
        i++
    }
    dst[i] = 0
    return i
}

// Copy at most [count] bytes from [src] (stopping at NUL) into [dst] of
// capacity [dstSize] bytes, always NUL-terminating when [dstSize] > 0.
fun strCopyN(dst: ubyte[], src: string, count: uword, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    var limit: uword = dstSize - 1
    if (count < limit) {
        limit = count
    }
    var i: uword = 0
    while (i < limit && src[i] != 0) {
        dst[i] = src[i]
        i++
    }
    dst[i] = 0
    return i
}

fun strCopyN(dst: ubyte[], src: ubyte[], count: uword, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    var limit: uword = dstSize - 1
    if (count < limit) {
        limit = count
    }
    var i: uword = 0
    while (i < limit && src[i] != 0) {
        dst[i] = src[i]
        i++
    }
    dst[i] = 0
    return i
}

// Append NUL-terminated [src] onto [dst], where [dstSize] is the total
// capacity of [dst]. Returns the resulting length of [dst] (or [dstSize] if
// [dst] was not NUL-terminated within [dstSize]).
fun strCat(dst: ubyte[], src: string, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    val dstLen: uword = strLen(dst, dstSize)
    if (dstLen >= dstSize) {
        return dstLen
    }
    val limit: uword = dstSize - 1
    var i: uword = dstLen
    var j: uword = 0
    while (i < limit && src[j] != 0) {
        dst[i] = src[j]
        i++
        j++
    }
    dst[i] = 0
    return i
}

fun strCat(dst: ubyte[], src: ubyte[], dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    val dstLen: uword = strLen(dst, dstSize)
    if (dstLen >= dstSize) {
        return dstLen
    }
    val limit: uword = dstSize - 1
    var i: uword = dstLen
    var j: uword = 0
    while (i < limit && src[j] != 0) {
        dst[i] = src[j]
        i++
        j++
    }
    dst[i] = 0
    return i
}

// Copy up to [count] bytes starting at [start] from [src] into [dst] of
// capacity [dstSize], stopping early if [src] ends before [start] or mid-slice.
fun strSub(dst: ubyte[], src: string, start: uword, count: uword, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    if (strLen(src, start) < start) {
        dst[0] = 0
        return 0
    }
    var limit: uword = dstSize - 1
    if (count < limit) {
        limit = count
    }
    val maxCopy: uword = 0xffff - start
    if (limit > maxCopy) {
        limit = maxCopy
    }
    var j: uword = 0
    while (j < limit && src[start + j] != 0) {
        dst[j] = src[start + j]
        j++
    }
    dst[j] = 0
    return j
}

fun strSub(dst: ubyte[], src: ubyte[], start: uword, count: uword, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    if (strLen(src, start) < start) {
        dst[0] = 0
        return 0
    }
    var limit: uword = dstSize - 1
    if (count < limit) {
        limit = count
    }
    val maxCopy: uword = 0xffff - start
    if (limit > maxCopy) {
        limit = maxCopy
    }
    var j: uword = 0
    while (j < limit && src[start + j] != 0) {
        dst[j] = src[start + j]
        j++
    }
    dst[j] = 0
    return j
}

// --- Comparison and equality ---

// Compare up to [maxLen] bytes of [a] and [b]. Returns -1, 0, or 1.
fun strCmp(a: string, b: string, maxLen: uword = 0xffff): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = a[i]
        val cb: ubyte = b[i]
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strCmp(a: string, b: ubyte[], maxLen: uword): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = a[i]
        val cb: ubyte = b[i]
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strCmp(a: ubyte[], b: string, maxLen: uword): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = a[i]
        val cb: ubyte = b[i]
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strCmp(a: ubyte[], b: ubyte[], maxLen: uword): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = a[i]
        val cb: ubyte = b[i]
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strEq(a: string, b: string, maxLen: uword = 0xffff): bool {
    return strCmp(a, b, maxLen) == 0
}

fun strEq(a: string, b: ubyte[], maxLen: uword): bool {
    return strCmp(a, b, maxLen) == 0
}

fun strEq(a: ubyte[], b: string, maxLen: uword): bool {
    return strCmp(a, b, maxLen) == 0
}

fun strEq(a: ubyte[], b: ubyte[], maxLen: uword): bool {
    return strCmp(a, b, maxLen) == 0
}

// Case-insensitive PETSCII comparison up to [maxLen] bytes. Returns -1, 0, or 1.
fun strCaseCmp(a: string, b: string, maxLen: uword = 0xffff): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = toLowerChar(a[i])
        val cb: ubyte = toLowerChar(b[i])
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strCaseCmp(a: string, b: ubyte[], maxLen: uword): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = toLowerChar(a[i])
        val cb: ubyte = toLowerChar(b[i])
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strCaseCmp(a: ubyte[], b: string, maxLen: uword): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = toLowerChar(a[i])
        val cb: ubyte = toLowerChar(b[i])
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strCaseCmp(a: ubyte[], b: ubyte[], maxLen: uword): byte {
    var i: uword = 0
    while (i < maxLen) {
        val ca: ubyte = toLowerChar(a[i])
        val cb: ubyte = toLowerChar(b[i])
        if (ca != cb) {
            return if (ca < cb) -1 else 1
        }
        if (ca == 0) {
            return 0
        }
        i++
    }
    return 0
}

fun strCaseEq(a: string, b: string, maxLen: uword = 0xffff): bool {
    return strCaseCmp(a, b, maxLen) == 0
}

fun strCaseEq(a: string, b: ubyte[], maxLen: uword): bool {
    return strCaseCmp(a, b, maxLen) == 0
}

fun strCaseEq(a: ubyte[], b: string, maxLen: uword): bool {
    return strCaseCmp(a, b, maxLen) == 0
}

fun strCaseEq(a: ubyte[], b: ubyte[], maxLen: uword): bool {
    return strCaseCmp(a, b, maxLen) == 0
}

// --- Searching, prefix, and suffix ---

// Return the index of the first [ch] within [maxLen] bytes (stopping after
// NUL), or STR_NOT_FOUND if absent.
fun strChr(s: string, ch: ubyte, maxLen: uword = 0xffff): uword {
    var i: uword = 0
    while (i < maxLen) {
        val c: ubyte = s[i]
        if (c == ch) {
            return i
        }
        if (c == 0) {
            break
        }
        i++
    }
    return STR_NOT_FOUND
}

fun strChr(s: ubyte[], ch: ubyte, maxLen: uword): uword {
    var i: uword = 0
    while (i < maxLen) {
        val c: ubyte = s[i]
        if (c == ch) {
            return i
        }
        if (c == 0) {
            break
        }
        i++
    }
    return STR_NOT_FOUND
}

// Return the index of the last [ch] within [maxLen] bytes (stopping after
// NUL), or STR_NOT_FOUND if absent.
fun strRChr(s: string, ch: ubyte, maxLen: uword = 0xffff): uword {
    var found: uword = STR_NOT_FOUND
    var i: uword = 0
    while (i < maxLen) {
        val c: ubyte = s[i]
        if (c == ch) {
            found = i
        }
        if (c == 0) {
            break
        }
        i++
    }
    return found
}

fun strRChr(s: ubyte[], ch: ubyte, maxLen: uword): uword {
    var found: uword = STR_NOT_FOUND
    var i: uword = 0
    while (i < maxLen) {
        val c: ubyte = s[i]
        if (c == ch) {
            found = i
        }
        if (c == 0) {
            break
        }
        i++
    }
    return found
}

// Return the index of the first occurrence of [needle] in [haystack] within
// [maxLen] bytes, or STR_NOT_FOUND if absent. An empty [needle] returns 0.
fun strStr(haystack: string, needle: string, maxLen: uword = 0xffff): uword {
    if (needle[0] == 0) {
        return 0
    }
    var i: uword = 0
    while (i < maxLen && haystack[i] != 0) {
        var j: uword = 0
        while (true) {
            val nc: ubyte = needle[j]
            if (nc == 0) {
                return i
            }
            if (j >= maxLen - i) {
                break
            }
            val hc: ubyte = haystack[i + j]
            if (hc == 0 || hc != nc) {
                break
            }
            j++
        }
        i++
    }
    return STR_NOT_FOUND
}

fun strStr(haystack: string, needle: ubyte[], maxLen: uword): uword {
    if (needle[0] == 0) {
        return 0
    }
    var i: uword = 0
    while (i < maxLen && haystack[i] != 0) {
        var j: uword = 0
        while (true) {
            val nc: ubyte = needle[j]
            if (nc == 0) {
                return i
            }
            if (j >= maxLen - i) {
                break
            }
            val hc: ubyte = haystack[i + j]
            if (hc == 0 || hc != nc) {
                break
            }
            j++
        }
        i++
    }
    return STR_NOT_FOUND
}

fun strStr(haystack: ubyte[], needle: string, maxLen: uword): uword {
    if (needle[0] == 0) {
        return 0
    }
    var i: uword = 0
    while (i < maxLen && haystack[i] != 0) {
        var j: uword = 0
        while (true) {
            val nc: ubyte = needle[j]
            if (nc == 0) {
                return i
            }
            if (j >= maxLen - i) {
                break
            }
            val hc: ubyte = haystack[i + j]
            if (hc == 0 || hc != nc) {
                break
            }
            j++
        }
        i++
    }
    return STR_NOT_FOUND
}

fun strStr(haystack: ubyte[], needle: ubyte[], maxLen: uword): uword {
    if (needle[0] == 0) {
        return 0
    }
    var i: uword = 0
    while (i < maxLen && haystack[i] != 0) {
        var j: uword = 0
        while (true) {
            val nc: ubyte = needle[j]
            if (nc == 0) {
                return i
            }
            if (j >= maxLen - i) {
                break
            }
            val hc: ubyte = haystack[i + j]
            if (hc == 0 || hc != nc) {
                break
            }
            j++
        }
        i++
    }
    return STR_NOT_FOUND
}

fun strContains(haystack: string, needle: string, maxLen: uword = 0xffff): bool {
    return strStr(haystack, needle, maxLen) != STR_NOT_FOUND
}

fun strContains(haystack: string, needle: ubyte[], maxLen: uword): bool {
    return strStr(haystack, needle, maxLen) != STR_NOT_FOUND
}

fun strContains(haystack: ubyte[], needle: string, maxLen: uword): bool {
    return strStr(haystack, needle, maxLen) != STR_NOT_FOUND
}

fun strContains(haystack: ubyte[], needle: ubyte[], maxLen: uword): bool {
    return strStr(haystack, needle, maxLen) != STR_NOT_FOUND
}

fun strStartsWith(s: string, prefix: string, maxLen: uword = 0xffff): bool {
    var i: uword = 0
    while (true) {
        val pc: ubyte = prefix[i]
        if (pc == 0) {
            return true
        }
        if (i >= maxLen) {
            return false
        }
        val sc: ubyte = s[i]
        if (sc == 0 || sc != pc) {
            return false
        }
        i++
    }
    return false
}

fun strStartsWith(s: string, prefix: ubyte[], maxLen: uword): bool {
    var i: uword = 0
    while (true) {
        val pc: ubyte = prefix[i]
        if (pc == 0) {
            return true
        }
        if (i >= maxLen) {
            return false
        }
        val sc: ubyte = s[i]
        if (sc == 0 || sc != pc) {
            return false
        }
        i++
    }
    return false
}

fun strStartsWith(s: ubyte[], prefix: string, maxLen: uword): bool {
    var i: uword = 0
    while (true) {
        val pc: ubyte = prefix[i]
        if (pc == 0) {
            return true
        }
        if (i >= maxLen) {
            return false
        }
        val sc: ubyte = s[i]
        if (sc == 0 || sc != pc) {
            return false
        }
        i++
    }
    return false
}

fun strStartsWith(s: ubyte[], prefix: ubyte[], maxLen: uword): bool {
    var i: uword = 0
    while (true) {
        val pc: ubyte = prefix[i]
        if (pc == 0) {
            return true
        }
        if (i >= maxLen) {
            return false
        }
        val sc: ubyte = s[i]
        if (sc == 0 || sc != pc) {
            return false
        }
        i++
    }
    return false
}

fun strEndsWith(s: string, suffix: string, maxLen: uword = 0xffff): bool {
    val sLen: uword = strLen(s, maxLen)
    val sufLen: uword = strLen(suffix, maxLen)
    if (sufLen > sLen) {
        return false
    }
    val offset: uword = sLen - sufLen
    var i: uword = 0
    while (i < sufLen) {
        if (s[offset + i] != suffix[i]) {
            return false
        }
        i++
    }
    return true
}

fun strEndsWith(s: string, suffix: ubyte[], maxLen: uword): bool {
    val sLen: uword = strLen(s, maxLen)
    val sufLen: uword = strLen(suffix, maxLen)
    if (sufLen > sLen) {
        return false
    }
    val offset: uword = sLen - sufLen
    var i: uword = 0
    while (i < sufLen) {
        if (s[offset + i] != suffix[i]) {
            return false
        }
        i++
    }
    return true
}

fun strEndsWith(s: ubyte[], suffix: string, maxLen: uword): bool {
    val sLen: uword = strLen(s, maxLen)
    val sufLen: uword = strLen(suffix, maxLen)
    if (sufLen > sLen) {
        return false
    }
    val offset: uword = sLen - sufLen
    var i: uword = 0
    while (i < sufLen) {
        if (s[offset + i] != suffix[i]) {
            return false
        }
        i++
    }
    return true
}

fun strEndsWith(s: ubyte[], suffix: ubyte[], maxLen: uword): bool {
    val sLen: uword = strLen(s, maxLen)
    val sufLen: uword = strLen(suffix, maxLen)
    if (sufLen > sLen) {
        return false
    }
    val offset: uword = sLen - sufLen
    var i: uword = 0
    while (i < sufLen) {
        if (s[offset + i] != suffix[i]) {
            return false
        }
        i++
    }
    return true
}

// --- In-place buffer manipulation ---

fun strClear(dst: ubyte[], dstSize: uword) {
    if (dstSize > 0) {
        dst[0] = 0
    }
}

// Fill [dst] (capacity [dstSize]) with up to [count] copies of [ch] and
// NUL-terminate when [dstSize] > 0. Returns the number of [ch] bytes written.
fun strFill(dst: ubyte[], ch: ubyte, count: uword, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    var limit: uword = dstSize - 1
    if (count < limit) {
        limit = count
    }
    var i: uword = 0
    while (i < limit) {
        dst[i] = ch
        i++
    }
    dst[i] = 0
    return i
}

fun strToUpper(buf: ubyte[], maxLen: uword) {
    var i: uword = 0
    while (i < maxLen && buf[i] != 0) {
        buf[i] = toUpperChar(buf[i])
        i++
    }
}

fun strToLower(buf: ubyte[], maxLen: uword) {
    var i: uword = 0
    while (i < maxLen && buf[i] != 0) {
        buf[i] = toLowerChar(buf[i])
        i++
    }
}

fun strReverse(buf: ubyte[], maxLen: uword) {
    val len: uword = strLen(buf, maxLen)
    if (len < 2) {
        return
    }
    var left: uword = 0
    var right: uword = len - 1
    while (left < right) {
        val tmp: ubyte = buf[left]
        buf[left] = buf[right]
        buf[right] = tmp
        left++
        right--
    }
}

fun strTrimRight(buf: ubyte[], maxLen: uword): uword {
    val len: uword = strLen(buf, maxLen)
    var end: uword = len
    while (end > 0 && isSpace(buf[end - 1])) {
        end--
    }
    if (end < maxLen) {
        buf[end] = 0
    }
    return end
}

fun strTrimLeft(buf: ubyte[], maxLen: uword): uword {
    val len: uword = strLen(buf, maxLen)
    var start: uword = 0
    while (start < len && isSpace(buf[start])) {
        start++
    }
    if (start == 0) {
        return len
    }
    val newLen: uword = len - start
    var i: uword = 0
    while (i < newLen) {
        buf[i] = buf[start + i]
        i++
    }
    buf[newLen] = 0
    return newLen
}

fun strTrim(buf: ubyte[], maxLen: uword): uword {
    val len: uword = strTrimRight(buf, maxLen)
    return strTrimLeft(buf, len)
}

// --- Number formatting and parsing ---

fun hexDigitChar(nibble: ubyte): ubyte {
    val v: ubyte = nibble & 0x0f
    return if (v < 10) '0' + v else 'A' + (v - 10)
}

// Format unsigned [value] in decimal into [dst] of capacity [dstSize] bytes.
fun uwordToStr(dst: ubyte[], value: uword, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    if (dstSize == 1) {
        dst[0] = 0
        return 0
    }
    var tmp: ubyte[6]
    var n: uword = value
    var digits: uword = 0
    if (n == 0) {
        tmp[0] = '0'
        digits = 1
    } else {
        while (n > 0) {
            tmp[digits] = '0' + (n % 10).toUbyte()
            n = n / 10
            digits++
        }
    }
    var limit: uword = dstSize - 1
    if (digits < limit) {
        limit = digits
    }
    var i: uword = 0
    while (i < limit) {
        dst[i] = tmp[digits - 1 - i]
        i++
    }
    dst[i] = 0
    return i
}

// Format signed [value] in decimal into [dst] of capacity [dstSize] bytes.
fun wordToStr(dst: ubyte[], value: word, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    if (dstSize == 1) {
        dst[0] = 0
        return 0
    }
    if (value < 0) {
        dst[0] = '-'
        val mag: uword = 0 - value.toUword()
        return 1 + uwordToStr(slice(dst, 1), mag, dstSize - 1)
    }
    return uwordToStr(dst, value.toUword(), dstSize)
}

// Format [value] as 2 uppercase PETSCII hex digits into [dst] (capacity [dstSize]).
fun ubyteToHex(dst: ubyte[], value: ubyte, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    val limit: uword = dstSize - 1
    if (limit == 0) {
        dst[0] = 0
        return 0
    }
    dst[0] = hexDigitChar(value ushr 4)
    if (limit == 1) {
        dst[1] = 0
        return 1
    }
    dst[1] = hexDigitChar(value)
    dst[2] = 0
    return 2
}

// Format [value] as 4 uppercase PETSCII hex digits into [dst] (capacity [dstSize]).
fun uwordToHex(dst: ubyte[], value: uword, dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    val limit: uword = dstSize - 1
    if (limit == 0) {
        dst[0] = 0
        return 0
    }
    var written: uword = 0
    var shift: uword = 12
    while (written < 4 && written < limit) {
        dst[written] = hexDigitChar((value ushr shift).toUbyte())
        written++
        if (shift > 0) {
            shift -= 4
        }
    }
    dst[written] = 0
    return written
}

// Parse an unsigned decimal integer from [s] (scanning at most [maxLen] bytes),
// skipping leading whitespace and stopping at the first non-digit or NUL.
fun strToUword(s: string, maxLen: uword = 0xffff): uword {
    var i: uword = 0
    while (i < maxLen && isSpace(s[i])) {
        i++
    }
    var acc: uword = 0
    while (i < maxLen && isDigit(s[i])) {
        acc = acc * 10 + (s[i] - '0').toUword()
        i++
    }
    return acc
}

fun strToUword(s: ubyte[], maxLen: uword): uword {
    var i: uword = 0
    while (i < maxLen && isSpace(s[i])) {
        i++
    }
    var acc: uword = 0
    while (i < maxLen && isDigit(s[i])) {
        acc = acc * 10 + (s[i] - '0').toUword()
        i++
    }
    return acc
}

// Parse a signed decimal integer from [s] (scanning at most [maxLen] bytes),
// skipping leading whitespace, handling optional '+'/'-', and stopping at the
// first non-digit or NUL.
fun strToWord(s: string, maxLen: uword = 0xffff): word {
    var i: uword = 0
    while (i < maxLen && isSpace(s[i])) {
        i++
    }
    var negative: bool = false
    if (i < maxLen) {
        val sign: ubyte = s[i]
        if (sign == '-') {
            negative = true
            i++
        } else if (sign == '+') {
            i++
        }
    }
    var acc: uword = 0
    while (i < maxLen && isDigit(s[i])) {
        acc = acc * 10 + (s[i] - '0').toUword()
        i++
    }
    if (negative) {
        return (0 - acc).toWord()
    }
    return acc.toWord()
}

fun strToWord(s: ubyte[], maxLen: uword): word {
    var i: uword = 0
    while (i < maxLen && isSpace(s[i])) {
        i++
    }
    var negative: bool = false
    if (i < maxLen) {
        val sign: ubyte = s[i]
        if (sign == '-') {
            negative = true
            i++
        } else if (sign == '+') {
            i++
        }
    }
    var acc: uword = 0
    while (i < maxLen && isDigit(s[i])) {
        acc = acc * 10 + (s[i] - '0').toUword()
        i++
    }
    if (negative) {
        return (0 - acc).toWord()
    }
    return acc.toWord()
}
