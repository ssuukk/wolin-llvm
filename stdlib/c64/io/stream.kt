package c64.io

import wolin.peek
import wolin.poke

// Byte streams and RAM-backed streams: one `Stream` trait for read, write, and
// read/write channels, with default buffer, line, and delimited helpers built
// on `readByte`/`writeByte` (implementations such as `File` override them with
// fast bulk paths).
// The C64 KERNAL logical file stream lives in `c64/io/file.kt`.
//
// Link order: `kernal.kt mem.kt string.kt c64/io/stream.kt c64/io/file.kt`
//
// Example (RAM stream + copyStream):
//   var buf: ubyte[512]
//   var ms: MemStream
//   ms.attach(addrOf(buf), 512)
//   ms.writeLine("hello")
//   ms.rewind()
//   copyStream(ms, dst, scratch, 64)

// --- KERNAL READST ($FFB7) status bit masks ---

enum IoStatus {
    OK = 0x00,
    WRITE_TIMEOUT = 0x01,
    READ_TIMEOUT = 0x02,
    SHORT_BLOCK = 0x04,
    LONG_BLOCK = 0x08,
    READ_ERROR = 0x10,
    CHECKSUM_ERR = 0x20,
    EOI = 0x40,              // Last valid byte in stream/chunk
    DEV_NOT_PRESENT = 0x80,
    ERR_MASK = 0xbf          // All non-EOI bits (error mask)
}

// --- Library error codes (1..9 match KERNAL OPEN/CHKIN/CHKOUT codes) ---

enum IoError {
    OK = 0,
    TOO_MANY_FILES = 1,      // KERNAL: >10 open logical files
    LFN_IN_USE = 2,          // KERNAL: logical file already open
    NOT_OPEN = 3,            // File not open
    FILE_NOT_FOUND = 4,      // KERNAL: file not found
    DEV_NOT_PRESENT = 5,     // IEC device did not respond
    NOT_INPUT = 6,           // KERNAL: channel not opened for input
    NOT_OUTPUT = 7,          // KERNAL: channel not opened for output
    MISSING_NAME = 8,        // KERNAL: missing filename
    ILLEGAL_DEV = 9,         // KERNAL: illegal device number
    ALREADY_OPEN = 10,       // `open` called on an already-open File
    NAME_TOO_LONG = 11,      // Non-IEC device (<4) filename > 255 bytes
    NO_FREE_LFN = 12,        // No free logical file slot (1..127)
    READ = 13,               // Read error (inspect `status()` bits)
    WRITE = 14,              // Write error (inspect `status()` bits)
    CLOSE = 15,              // KERNAL CLOSE returned Carry set
    BAD_ARG = 16,            // Invalid argument (e.g. `lfn == 0`)
    FULL = 17                // MemStream buffer capacity exhausted
}

// --- Standard C64 device numbers and secondary addresses ---

enum IoDevice {
    KEYBOARD = 0,
    TAPE = 1,
    RS232 = 2,
    SCREEN = 3,
    PRINTER = 4,
    PRINTER2 = 5,
    PLOTTER = 6,
    RAMDISK = 7,
    DISK = 8
}

enum SecondaryAddr {
    READ = 0,                // Standard LOAD channel
    WRITE = 1,               // Standard SAVE channel
    DATA = 2,                // Sequential data / Meatloaf HTTP mode
    CMD = 15                 // DOS command & error/status channel
}

// Declared capability of an open stream. The device may report a narrower
// capability through KERNAL; this only gates local calls.
enum StreamMode {
    READ = 0,
    WRITE = 1,
    UPDATE = 2
}

// --- One stream trait: state, one-byte primitives, and default bulk helpers ---

// Any openable/closable byte stream. Holds status, EOF, and error state.
// Implementors supply the 10 core primitives and inherit default buffer, line,
// and delimited operations (or override them with faster bulk implementations).
trait Stream {
    // Close the stream. Safe/idempotent if already closed; returns true on success.
    fun close(): bool

    // Return true while the stream is open.
    fun isOpen(): bool

    // Return true once end-of-stream (EOI) or a fatal read error has been reached.
    fun isEof(): bool

    // Return the raw device/KERNAL READST byte from the last operation.
    fun status(): IoStatus

    // Return `IoError.OK` (0) or an `IoError.*` code from the last operation.
    fun error(): IoError

    // Clear sticky error and status flags before retrying or starting a new command.
    fun clearError()

    // Clear the EOF latch without closing the stream (used between multi-phase
    // responses on bidirectional streams such as Meatloaf SA=2 or DOS SA=15).
    fun resetEof()

    // Read one byte (`0..255`), or `-1` on EOF, closed stream, wrong direction, or error.
    fun readByte(): word

    // Write one byte; returns true on success, false on error or wrong direction.
    fun writeByte(b: ubyte): bool

    // Return the declared capability of this open stream.
    fun mode(): StreamMode

    // Return true if `this.error() != IoError.OK`.
    fun hasError(): bool {
        return this.error() != IoError.OK
    }

    // --- Default read helpers ---

    // Read up to `maxLen` raw bytes into `buf` (does not NUL-terminate or stop on NUL/CR).
    noinline fun readBytes(var buf: ubyte[], maxLen: uword): uword {
        var count: uword = 0
        while (count < maxLen) {
            val ch: word = this.readByte()
            if (ch < 0) {
                break
            }
            buf[count] = ch.toUbyte()
            count++
        }
        return count
    }

    // Shared bounded delimited read helper for `readString`, `readLine`, and `readUntil`.
    noinline fun readDelimited(
        var buf: ubyte[],
        maxLen: uword,
        stopCrLf: bool = false,
        hasDelim: bool = false,
        delim: ubyte = 0
    ): uword {
        if (maxLen == 0) {
            return 0
        }
        val limit: uword = maxLen - 1
        var count: uword = 0
        while (count < limit) {
            val ch: word = this.readByte()
            if (ch < 0) {
                break
            }
            val b: ubyte = ch.toUbyte()
            if (stopCrLf && (b == 0x0d || b == 0x0a)) {
                break
            }
            if (hasDelim && b == delim) {
                break
            }
            buf[count] = b
            count++
        }
        buf[count] = 0
        return count
    }

    // Read up to `maxLen - 1` bytes until EOF/error, always NUL-terminating when `maxLen > 0`.
    // Returns bytes stored (excluding NUL). If `!isEof()`, call again for the next chunk.
    fun readString(var buf: ubyte[], maxLen: uword): uword {
        return this.readDelimited(buf, maxLen)
    }

    // Read up to `maxLen - 1` bytes stopping at CR (`0x0D`), LF (`0x0A`), EOF, or error.
    // Consumes the CR/LF terminator without storing it and always NUL-terminates.
    fun readLine(var buf: ubyte[], maxLen: uword): uword {
        return this.readDelimited(buf, maxLen, stopCrLf = true)
    }

    // Read up to `maxLen - 1` bytes stopping at `delim` (consuming `delim`), EOF, or error.
    fun readUntil(var buf: ubyte[], maxLen: uword, delim: ubyte): uword {
        return this.readDelimited(buf, maxLen, hasDelim = true, delim = delim)
    }

    // Discard up to `count` bytes and return the actual number of bytes skipped.
    fun skip(count: uword): uword {
        var skipped: uword = 0
        while (skipped < count) {
            if (this.readByte() < 0) {
                break
            }
            skipped++
        }
        return skipped
    }

    // Discard all remaining bytes until EOF or error; returns bytes drained.
    fun drain(): uword {
        var count: uword = 0
        while (this.readByte() >= 0) {
            count++
        }
        return count
    }

    // --- Default write helpers ---

    // Write `len` raw bytes from `buf` (does not stop on NUL); returns bytes written.
    noinline fun writeBytes(buf: ubyte[], len: uword): uword {
        var count: uword = 0
        while (count < len) {
            if (!this.writeByte(buf[count])) {
                break
            }
            count++
        }
        return count
    }

    // Write NUL-terminated `text` (a `string` or `ubyte[]` view) up to `maxLen` bytes;
    // returns bytes written.
    noinline fun writeString(text: ubyte[], maxLen: uword = 0xffff): uword {
        var count: uword = 0
        while (count < maxLen && text[count] != 0) {
            if (!this.writeByte(text[count])) {
                break
            }
            count++
        }
        return count
    }

    // Write NUL-terminated `text` followed by CR (`0x0D`), or CRLF (`0x0D`, `0x0A`) when
    // `crLf = true`; returns total bytes written.
    fun writeLine(text: ubyte[], maxLen: uword = 0xffff, crLf: bool = false): uword {
        val count: uword = this.writeString(text, maxLen)
        if ((count < maxLen && text[count] != 0) || !this.writeByte(0x0d)) {
            return count
        }
        var total: uword = count + 1
        if (crLf && this.writeByte(0x0a)) {
            total++
        }
        return total
    }
}

// --- MemStream: RAM-backed Stream ---

// Exposes an existing RAM buffer (`addrOf(buf)` + capacity) as a `Stream`.
// Useful for staging large HTTP/JSON payloads before sending, or buffering
// responses in memory and passing them to any `Stream` helper.
struct MemStream {
    internal var baseAddr: uword = 0
    internal var capacity: uword = 0
    internal var readPos: uword = 0
    internal var writePos: uword = 0
    internal var opened: bool = false
    internal var eofReached: bool = false
    internal var lastErr: IoError = IoError.OK
    internal var streamMode: StreamMode = StreamMode.UPDATE
}

impl MemStream {
    // Attach an empty writable/readable buffer of `cap` bytes at `addr`.
    fun attach(addr: uword, cap: uword) {
        this.baseAddr = addr
        this.capacity = cap
        this.readPos = 0
        this.writePos = 0
        this.opened = true
        this.eofReached = false
        this.lastErr = IoError.OK
        this.streamMode = StreamMode.UPDATE
    }

    // Attach a pre-filled read-only view of `len` bytes at `addr`.
    fun attachRead(addr: uword, len: uword) {
        this.baseAddr = addr
        this.capacity = len
        this.readPos = 0
        this.writePos = len
        this.opened = true
        this.eofReached = len == 0
        this.lastErr = IoError.OK
        this.streamMode = StreamMode.READ
    }

    // Clear read and write cursors back to 0 without detaching the buffer.
    fun reset() {
        this.readPos = 0
        this.writePos = 0
        this.eofReached = false
        this.lastErr = IoError.OK
        this.streamMode = StreamMode.UPDATE
    }

    // Rewind the read cursor to 0 so already-written bytes can be read back.
    fun rewind() {
        this.readPos = 0
        this.eofReached = this.writePos == 0
        this.lastErr = IoError.OK
    }

    // Number of bytes currently written in the buffer.
    fun length(): uword {
        return this.writePos
    }

    // Number of unread bytes remaining between `readPos` and `writePos`.
    fun remaining(): uword {
        if (this.readPos >= this.writePos) {
            return 0
        }
        return this.writePos - this.readPos
    }
}

impl MemStream : Stream {
    fun close(): bool {
        this.opened = false
        return true
    }

    fun isOpen(): bool {
        return this.opened
    }

    fun isEof(): bool {
        return this.eofReached
    }

    fun status(): IoStatus {
        if (this.eofReached) {
            return IoStatus.EOI
        }
        return IoStatus.OK
    }

    fun error(): IoError {
        return this.lastErr
    }

    fun clearError() {
        this.lastErr = IoError.OK
    }

    fun resetEof() {
        this.eofReached = this.readPos >= this.writePos
    }

    noinline fun readByte(): word {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return -1
        }
        if (this.streamMode == StreamMode.WRITE) {
            this.lastErr = IoError.NOT_INPUT
            return -1
        }
        if (this.eofReached || this.readPos >= this.writePos) {
            this.eofReached = true
            return -1
        }
        val b: ubyte = peek(this.baseAddr + this.readPos)
        this.readPos++
        if (this.readPos >= this.writePos) {
            this.eofReached = true
        }
        return b.toUword().toWord()
    }

    noinline fun writeByte(b: ubyte): bool {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        if (this.streamMode == StreamMode.READ) {
            this.lastErr = IoError.NOT_OUTPUT
            return false
        }
        if (this.writePos >= this.capacity) {
            this.lastErr = IoError.FULL
            return false
        }
        poke(this.baseAddr + this.writePos, b)
        this.writePos++
        this.eofReached = false
        return true
    }

    fun mode(): StreamMode {
        return this.streamMode
    }
}

// --- Stream utilities ---

// Copy all available bytes from `src` to `dst` using caller-owned scratch
// buffer `buf` (of `bufSize` bytes). Returns total bytes copied.
fun copyStream(src: Stream, dst: Stream, var buf: ubyte[], bufSize: uword): uword {
    if (bufSize == 0) {
        return 0
    }
    var total: uword = 0
    while (true) {
        val n: uword = src.readBytes(buf, bufSize)
        if (n == 0) {
            break
        }
        val w: uword = dst.writeBytes(buf, n)
        total += w
        if (w < n) {
            break
        }
        if (src.isEof() || src.hasError()) {
            break
        }
    }
    return total
}
