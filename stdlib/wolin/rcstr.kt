package wolin

// Immutable reference-counted byte string: `Rc<RcStr>`.
//
// The Rc payload stores the byte length and a raw pointer to a separate
// `heapAlloc(len + 1)` block containing the bytes plus a trailing NUL. The
// last release calls `RcStr.drop`, which frees the byte block; the compiler
// then frees the Rc header block. There is no GC and no cycle collection.

const val RC_STR_MAX_BYTES: uword = 65529

struct RcStr {
    var len: uword
    var data: uword
}

impl RcStr : Drop {
    fun drop() {
        if (this.data != 0) {
            heapFree(this.data)
        }
    }
}

private noinline fun rcStrScanLen(s: ubyte[]): uword {
    var n: uword = 0
    while (s[n] != 0) {
        n++
    }
    return n
}

private noinline fun rcStrAllocBytes(src: ubyte[], count: uword): uword {
    if (count > RC_STR_MAX_BYTES) {
        return 0
    }
    val data: uword = heapAlloc(count + 1)
    if (data == 0) {
        return 0
    }
    var i: uword = 0
    while (i < count) {
        wrByte(data + i, src[i])
        i++
    }
    wrByte(data + count, 0)
    return data
}

fun rcStrTryNewBytes(src: ubyte[], count: uword): Rc<RcStr>? {
    val data: uword = rcStrAllocBytes(src, count)
    if (data == 0) {
        return null
    }
    val rc: Rc<RcStr>? = rcTryNew<RcStr> { v ->
        v.len = count
        v.data = data
    }
    if (rc == null) {
        heapFree(data)
    }
    return rc
}

fun rcStrTryNew(s: ubyte[]): Rc<RcStr>? {
    return rcStrTryNewBytes(s, rcStrScanLen(s))
}

fun rcStrNewBytes(src: ubyte[], count: uword): Rc<RcStr> {
    val rc: Rc<RcStr>? = rcStrTryNewBytes(src, count)
    if (rc == null) {
        return __rcFromUword<RcStr>(0)
    }
    return rc
}

fun rcStrNew(s: ubyte[]): Rc<RcStr> {
    val rc: Rc<RcStr>? = rcStrTryNew(s)
    if (rc == null) {
        return __rcFromUword<RcStr>(0)
    }
    return rc
}

fun rcStrLen(s: Rc<RcStr>): uword {
    return s.len
}

fun rcStrByteAt(s: Rc<RcStr>, idx: uword): ubyte {
    if (idx >= s.len) {
        return 0
    }
    return rdByte(s.data + idx)
}

fun rcStrCopyTo(s: Rc<RcStr>, var dst: ubyte[], dstSize: uword): uword {
    if (dstSize == 0) {
        return 0
    }
    val limit: uword = dstSize - 1
    var n: uword = s.len
    if (n > limit) {
        n = limit
    }
    var i: uword = 0
    while (i < n) {
        dst[i] = rdByte(s.data + i)
        i++
    }
    dst[n] = 0
    return n
}

fun rcStrEq(a: Rc<RcStr>, b: Rc<RcStr>): bool {
    if (a.len != b.len) {
        return false
    }
    var i: uword = 0
    while (i < a.len) {
        if (rdByte(a.data + i) != rdByte(b.data + i)) {
            return false
        }
        i++
    }
    return true
}
