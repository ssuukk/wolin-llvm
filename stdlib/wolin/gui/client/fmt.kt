package wolin.gui

// Bounded ASCII buffer formatting helpers shared by GUI apps.
//
// Every helper writes a trailing NUL and never stores past maxLen (the maximum
// number of data bytes; the caller's buffer must have room for maxLen + 1).
// Decimal formatting uses subtraction only, avoiding 16-bit division helpers.

private const val FMT_POW10: uword[5] = [10000, 1000, 100, 10, 1]

// Scoped batch lock helper for short staging sections. Sections that keep the
// lock across several syscalls (or return early on error) unlock explicitly.
inline fun withBatch(body: () -> unit) {
    sysGuiBatchLock()
    defer { sysGuiBatchUnlock() }
    body()
}

noinline fun guiBufSetStr(var dst: ubyte[], s: string, maxLen: ubyte): ubyte {
    var p: ubyte = 0
    while (p < maxLen && s[p] != 0) {
        dst[p] = s[p]
        p++
    }
    dst[p] = 0
    return p
}

noinline fun guiBufAppendStr(var dst: ubyte[], start: ubyte, s: string, maxLen: ubyte): ubyte {
    var p: ubyte = start
    if (p > maxLen) p = maxLen
    var i: ubyte = 0
    while (p < maxLen && s[i] != 0) {
        dst[p] = s[i]
        p++
        i++
    }
    dst[p] = 0
    return p
}

noinline fun guiBufAppendBytes(
    var dst: ubyte[],
    start: ubyte,
    src: ubyte[],
    srcLen: ubyte,
    maxLen: ubyte
): ubyte {
    var p: ubyte = start
    if (p > maxLen) p = maxLen
    var i: ubyte = 0
    while (p < maxLen && i < srcLen) {
        dst[p] = src[i]
        p++
        i++
    }
    dst[p] = 0
    return p
}

noinline fun guiBufAppendDec(var dst: ubyte[], start: ubyte, value: uword, maxLen: ubyte): ubyte {
    var p: ubyte = start
    if (p > maxLen) p = maxLen
    var v: uword = value
    var started: bool = false
    var i: ubyte = 0
    while (i < 5 && p < maxLen) {
        val d: uword = FMT_POW10[i]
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

// Write exactly two zero-padded decimal digits at dst[off..off+1].
noinline fun guiBufPut2(var dst: ubyte[], off: ubyte, value: ubyte) {
    var t: ubyte = value
    var tens: ubyte = 0
    while (t >= 10) {
        t = t - 10
        tens++
    }
    dst[off] = a'0' + tens
    dst[off + 1] = a'0' + t
}

// Write "YYYY-MM-DD" at dst[off..off+9]; returns the next offset.
noinline fun guiWriteDate(var dst: ubyte[], off: ubyte, year: uword, month: ubyte, day: ubyte): ubyte {
    var rem: uword = year
    var hi: ubyte = 0
    while (rem >= 1000) {
        rem = rem - 1000
        hi = hi + 10
    }
    while (rem >= 100) {
        rem = rem - 100
        hi++
    }
    val lo: ubyte = rem.toUbyte()
    guiBufPut2(dst, off, hi)
    guiBufPut2(dst, off + 2, lo)
    dst[off + 4] = a'-'
    guiBufPut2(dst, off + 5, month)
    dst[off + 7] = a'-'
    guiBufPut2(dst, off + 8, day)
    return off + 10
}

// Write "HH:MM:SS" at dst[off..off+7]; returns the next offset.
noinline fun guiWriteTime(var dst: ubyte[], off: ubyte, hour: ubyte, minute: ubyte, second: ubyte): ubyte {
    guiBufPut2(dst, off, hour)
    dst[off + 2] = a':'
    guiBufPut2(dst, off + 3, minute)
    dst[off + 5] = a':'
    guiBufPut2(dst, off + 6, second)
    return off + 8
}

// Format a GuiClock into "YYYY-MM-DD HH:MM:SS" (19 bytes); returns length.
noinline fun guiWriteClockDateTime(var dst: ubyte[], clock: GuiClock): ubyte {
    var p: ubyte = guiWriteDate(dst, 0, clock.year, clock.month, clock.day)
    dst[p] = a' '
    p++
    p = guiWriteTime(dst, p, clock.hour, clock.minute, clock.second)
    dst[p] = 0
    return p
}
