package wolin

import c64.io.Stream
import c64.io.hasError

// JSON string-escaping helpers for Meatloaf request bodies, built on the
// `Stream` trait (`stdlib/c64/io/stream.kt`).
//
// Link order: `kernal.kt mem.kt string.kt c64/io/stream.kt util/json.kt`

// Write one PETSCII byte to `dst` escaped for a JSON string literal.
// Returns the number of bytes written (`0..2`).
fun jsonWriteEscapedByte(dst: Stream, b: ubyte): uword {
    var esc: ubyte = 0
    when (b) {
        '"' -> esc = '"'
        '\\' -> esc = '\\'
        0x08 -> esc = 'b'
        0x09 -> esc = 't'
        0x0a -> esc = 'n'
        0x0d -> esc = 'r'
        else -> {
            if (b < 0x20) {
                return 0
            }
            val outByte: ubyte = if (b == 0xa0) ' ' else b
            return if (dst.writeByte(outByte)) 1 else 0
        }
    }
    if (!dst.writeByte('\\')) {
        return 0
    }
    if (!dst.writeByte(esc)) {
        return 1
    }
    return 2
}

// Write NUL-terminated `text` to `dst` with JSON string escaping (without
// surrounding quotes). Returns total bytes written.
fun jsonWriteEscaped(dst: Stream, text: string): uword {
    var written: uword = 0
    var i: uword = 0
    while (i < 0xffff && text[i] != 0) {
        written += jsonWriteEscapedByte(dst, text[i])
        if (hasError(dst)) {
            break
        }
        i++
    }
    return written
}

// Write NUL-terminated `buf` (up to `maxLen` bytes) to `dst` with JSON
// string escaping (without surrounding quotes). Returns total bytes written.
fun jsonWriteEscaped(dst: Stream, buf: ubyte[], maxLen: uword): uword {
    var written: uword = 0
    var i: uword = 0
    while (i < maxLen && buf[i] != 0) {
        written += jsonWriteEscapedByte(dst, buf[i])
        if (hasError(dst)) {
            break
        }
        i++
    }
    return written
}
