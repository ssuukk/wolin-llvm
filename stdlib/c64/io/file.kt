package c64.io

import c64.kernal.*
import wolin.peek
import wolin.strLen

// C64 KERNAL logical file stream and its internal helpers.
//
// Link order: `kernal.kt mem.kt string.kt c64/io/stream.kt c64/io/file.kt`
//
// Example (file usage):
//   var f: File
//   if (f.open(IoDevice.DISK, SecondaryAddr.DATA, "data.txt,s,r")) {
//       var line: ubyte[300]
//       while (!f.isEof() && !hasError(f)) {
//           val n: uword = readLine(f, line, 300)
//           ...
//       }
//       f.close()
//   }

// --- Internal KERNAL helpers ---

// Clear the sticky KERNAL STATUS byte ($0090) before starting a channel call so
// EOI or error bits from another logical file cannot bleed into this operation.
private inline fun ioClearKernalStatus() {
    var kernalSt: ubyte^0x0090 = 0
}

// Pick the first unused logical file number (1..127) from KERNAL LDTND ($0098)
// and LAT ($0259..$0262). Returns 0 if all 10 KERNAL slots are occupied.
private fun ioAllocLfn(): ubyte {
    var ldtnd: ubyte^0x0098
    var lat: ubyte[10]^0x0259
    val openCount: ubyte = ldtnd
    if (openCount >= 10) {
        return 0
    }
    var cand: ubyte = 1
    while (cand <= 127) {
        var inUse: bool = false
        var i: ubyte = 0
        while (i < openCount) {
            if (lat[i] == cand) {
                inUse = true
                break
            }
            i++
        }
        if (!inUse) {
            return cand
        }
        cand++
    }
    return 0
}

// Declared capability for a secondary address. SA 0 is the LOAD channel, SA 1
// the SAVE channel; other SAs (2 data/HTTP, 15 command) are bidirectional.
private fun modeForSa(sa: SecondaryAddr): StreamMode {
    if (sa == SecondaryAddr.READ) {
        return StreamMode.READ
    }
    if (sa == SecondaryAddr.WRITE) {
        return StreamMode.WRITE
    }
    return StreamMode.UPDATE
}

// --- File: C64 KERNAL logical file stream ---

// Wraps a C64 KERNAL logical file (`lfn`, `dev`, `sa`) with open/EOF/error/status
// tracking. Every I/O call temporarily selects this file with `chkin`/`chkout`
// and restores default channels with `clrchn()` on return so screen output via
// `wolin.print()` never accidentally goes to the serial bus.
// One open channel per File; use another File for a second channel.
struct File {
    var lfn: ubyte = 0                      // Assigned KERNAL logical file number (1..127)
    internal var dev: IoDevice = IoDevice.KEYBOARD   // Device number (e.g. IoDevice.DISK = 8)
    internal var sa: SecondaryAddr = SecondaryAddr.READ // Secondary address (0=load, 1=save, 2=data/HTTP, 15=cmd)
    internal var opened: bool = false                // True while KERNAL LFN is open
    internal var eofReached: bool = false            // Latched when EOI (bit 6) or read error occurs
    internal var lastStatus: IoStatus = IoStatus.OK  // Last KERNAL READST ($FFB7) byte
    internal var lastErr: IoError = IoError.OK       // Last IoError code
    internal var streamMode: StreamMode = StreamMode.READ // Declared capability of this channel
}

impl File {
    private fun failOpen(err: IoError): bool {
        this.lastErr = err
        this.opened = false
        this.eofReached = false
        this.lfn = 0
        return false
    }

    private fun allocLfnForOpen(): ubyte {
        if (this.opened) {
            this.lastErr = IoError.ALREADY_OPEN
            return 0
        }
        val freeLfn: ubyte = ioAllocLfn()
        if (freeLfn == 0) {
            this.lastErr = IoError.NO_FREE_LFN
            return 0
        }
        return freeLfn
    }

    // Read one byte via KERNAL CHRIN and update `lastStatus`, `eofReached`, and `lastErr`.
    // Returns `0..255` for a valid byte (even when EOI is latched), or `-1` on error.
    private fun readKernalByte(): word {
        val b: ubyte = chrin()
        val st: IoStatus = readst()
        this.lastStatus = st
        if ((st & IoStatus.ERR_MASK) != 0) {
            this.eofReached = true
            this.lastErr = IoError.READ
            return -1
        }
        if ((st & IoStatus.EOI) != 0) {
            this.eofReached = true
        }
        return b.toUword().toWord()
    }

    // Write one byte via KERNAL CHROUT and update `lastStatus` and `lastErr`.
    private fun writeKernalByte(b: ubyte): bool {
        chrout(b)
        val st: IoStatus = readst()
        this.lastStatus = st
        if ((st & IoStatus.ERR_MASK) != 0) {
            this.lastErr = IoError.WRITE
            return false
        }
        return true
    }

    // Low-level open using explicit `lfn`, `dev`, `sa`, and raw pointer `nameAddr`
    // of `len` bytes. Uses KERNAL SETNAM + KOPEN for `len <= 255`. For IEC
    // devices (`dev >= 4`) with names > 255 bytes (such as long Meatloaf URLs),
    // allocates the LFN with SETNAM(0, 0) + KOPEN and streams the full filename
    // directly over IEC using LISTEN / SECOND($F0|sa) / CIOUT / UNLSN.
    private fun openAddr(lfn: ubyte, dev: IoDevice, sa: SecondaryAddr, nameAddr: uword, len: uword): bool {
        if (this.opened) {
            this.lastErr = IoError.ALREADY_OPEN
            return false
        }
        if (lfn == 0) {
            this.lastErr = IoError.BAD_ARG
            return false
        }
        if (len > 255 && dev < 4) {
            this.lastErr = IoError.NAME_TOO_LONG
            return false
        }
        ioClearKernalStatus()
        setlfs(lfn, dev, sa)
        if (len == 0 || len > 255) {
            setnam(0, 0)
        } else {
            setnam(len.toUbyte(), nameAddr)
        }
        var kErr: bool = false
        val code: ubyte = kopen(kErr)
        if (kErr) {
            this.lastStatus = readst()
            return this.failOpen(if (code != 0) code else IoError.DEV_NOT_PRESENT)
        }
        if (len > 255) {
            ioClearKernalStatus()
            listen(dev)
            second(0xf0 | (sa & 0x0f))
            var st: IoStatus = readst()
            if ((st & IoStatus.DEV_NOT_PRESENT) == 0) {
                var i: uword = 0
                while (i < len) {
                    ciout(peek(nameAddr + i))
                    st = readst()
                    if ((st & IoStatus.ERR_MASK) != 0) {
                        break
                    }
                    i++
                }
            }
            unlsn()
            if ((st & IoStatus.ERR_MASK) != 0) {
                close(lfn)
                this.lastStatus = st
                return this.failOpen(if ((st & IoStatus.DEV_NOT_PRESENT) != 0) IoError.DEV_NOT_PRESENT else IoError.WRITE)
            }
        }
        this.lfn = lfn
        this.dev = dev
        this.sa = sa
        this.opened = true
        this.eofReached = false
        this.lastStatus = IoStatus.OK
        this.lastErr = IoError.OK
        this.streamMode = modeForSa(sa)
        return true
    }

    // Open a file or URL with an explicit logical file number `lfn` (1..127).
    fun open(lfn: ubyte, dev: IoDevice, sa: SecondaryAddr, name: string): bool {
        val len: uword = strLen(name, 0xffff)
        return this.openAddr(lfn, dev, sa, addrOf(name), len)
    }

    // Open a file or URL, automatically choosing a free LFN from KERNAL tables.
    fun open(dev: IoDevice, sa: SecondaryAddr, name: string): bool {
        val freeLfn: ubyte = this.allocLfnForOpen()
        if (freeLfn == 0) {
            return false
        }
        return this.open(freeLfn, dev, sa, name)
    }

    // Open using a mutable `ubyte[]` filename/URL buffer (explicit `lfn`).
    fun open(lfn: ubyte, dev: IoDevice, sa: SecondaryAddr, name: ubyte[], maxLen: uword): bool {
        val len: uword = strLen(name, maxLen)
        return this.openAddr(lfn, dev, sa, addrOf(name), len)
    }

    // Open using a mutable `ubyte[]` filename/URL buffer (auto-allocated LFN).
    fun open(dev: IoDevice, sa: SecondaryAddr, name: ubyte[], maxLen: uword): bool {
        val freeLfn: ubyte = this.allocLfnForOpen()
        if (freeLfn == 0) {
            return false
        }
        return this.open(freeLfn, dev, sa, name, maxLen)
    }

    // Prepare this file as the active KERNAL input channel; caller must call `clrchn()`.
    private fun beginInput(): bool {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        if (this.eofReached) {
            return false
        }
        ioClearKernalStatus()
        var chErr: bool = false
        val kErr: ubyte = chkin(this.lfn, chErr)
        if (chErr) {
            clrchn()
            this.lastStatus = readst()
            this.lastErr = if (kErr != 0) kErr else IoError.READ
            return false
        }
        return true
    }

    // Prepare this file as the active KERNAL output channel; caller must call `clrchn()`.
    private fun beginOutput(): bool {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        ioClearKernalStatus()
        var chErr: bool = false
        val kErr: ubyte = chkout(this.lfn, chErr)
        if (chErr) {
            clrchn()
            this.lastStatus = readst()
            this.lastErr = if (kErr != 0) kErr else IoError.WRITE
            return false
        }
        return true
    }

    // --- Batched helpers: hold CHKIN/CHKOUT for the whole call ---

    private fun checkReadable(): bool {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        if (this.streamMode == StreamMode.WRITE) {
            this.lastErr = IoError.NOT_INPUT
            return false
        }
        return true
    }

    private fun checkWritable(): bool {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        if (this.streamMode == StreamMode.READ) {
            this.lastErr = IoError.NOT_OUTPUT
            return false
        }
        return true
    }

    private fun emptyWriteResult(): uword {
        this.eofReached = false
        return 0
    }

    private fun readFileDelimited(buf: ubyte[], maxLen: uword, stopCrLf: bool, hasDelim: bool, delim: ubyte): uword {
        if (maxLen == 0) {
            return 0
        }
        if (!this.checkReadable()) {
            buf[0] = 0
            return 0
        }
        if (!this.beginInput()) {
            buf[0] = 0
            return 0
        }
        val limit: uword = maxLen - 1
        var count: uword = 0
        while (count < limit) {
            val ch: word = this.readKernalByte()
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
            if (this.eofReached) {
                break
            }
        }
        clrchn()
        buf[count] = 0
        return count
    }

    private fun finishKernalLine(startCount: uword, ok: bool, appendLf: bool): uword {
        var count: uword = startCount
        if (ok && this.writeKernalByte(0x0d)) {
            count++
            if (appendLf) {
                if (this.writeKernalByte(0x0a)) {
                    count++
                    this.eofReached = false
                }
            } else {
                this.eofReached = false
            }
        }
        clrchn()
        return count
    }

    private fun writeKernalLineStr(text: string, appendLf: bool): uword {
        if (!this.beginOutput()) {
            return 0
        }
        var count: uword = 0
        var ok: bool = true
        while (count < 0xffff && text[count] != 0) {
            if (!this.writeKernalByte(text[count])) {
                ok = false
                break
            }
            count++
        }
        return this.finishKernalLine(count, ok, appendLf)
    }

    fun readBytes(buf: ubyte[], maxLen: uword): uword {
        if (maxLen == 0 || !this.checkReadable()) {
            return 0
        }
        if (!this.beginInput()) {
            return 0
        }
        var count: uword = 0
        while (count < maxLen) {
            val ch: word = this.readKernalByte()
            if (ch < 0) {
                break
            }
            buf[count] = ch.toUbyte()
            count++
            if (this.eofReached) {
                break
            }
        }
        clrchn()
        return count
    }

    fun readString(buf: ubyte[], maxLen: uword): uword {
        if (maxLen == 0) {
            return 0
        }
        if (maxLen == 1 || !this.checkReadable() || this.eofReached) {
            buf[0] = 0
            return 0
        }
        val count: uword = this.readBytes(buf, maxLen - 1)
        buf[count] = 0
        return count
    }

    fun readLine(buf: ubyte[], maxLen: uword): uword {
        return this.readFileDelimited(buf, maxLen, true, false, 0)
    }

    fun readUntil(buf: ubyte[], maxLen: uword, delim: ubyte): uword {
        return this.readFileDelimited(buf, maxLen, false, true, delim)
    }

    fun skip(count: uword): uword {
        if (count == 0 || !this.checkReadable()) {
            return 0
        }
        if (!this.beginInput()) {
            return 0
        }
        var skipped: uword = 0
        while (skipped < count) {
            if (this.readKernalByte() < 0) {
                break
            }
            skipped++
            if (this.eofReached) {
                break
            }
        }
        clrchn()
        return skipped
    }

    fun drain(): uword {
        if (!this.checkReadable()) {
            return 0
        }
        if (!this.beginInput()) {
            return 0
        }
        var count: uword = 0
        while (true) {
            if (this.readKernalByte() < 0) {
                break
            }
            count++
            if (this.eofReached) {
                break
            }
        }
        clrchn()
        return count
    }

    fun writeBytes(buf: ubyte[], len: uword): uword {
        if (!this.checkWritable()) {
            return 0
        }
        if (len == 0) {
            return this.emptyWriteResult()
        }
        if (!this.beginOutput()) {
            return 0
        }
        var count: uword = 0
        while (count < len) {
            if (!this.writeKernalByte(buf[count])) {
                break
            }
            count++
        }
        clrchn()
        if (count > 0) {
            this.eofReached = false
        }
        return count
    }

    fun writeString(text: string): uword {
        if (!this.checkWritable()) {
            return 0
        }
        if (text[0] == 0) {
            return this.emptyWriteResult()
        }
        if (!this.beginOutput()) {
            return 0
        }
        var count: uword = 0
        while (count < 0xffff && text[count] != 0) {
            if (!this.writeKernalByte(text[count])) {
                break
            }
            count++
        }
        clrchn()
        if (count > 0) {
            this.eofReached = false
        }
        return count
    }

    fun writeString(buf: ubyte[], maxLen: uword): uword {
        if (!this.checkWritable()) {
            return 0
        }
        if (maxLen == 0 || buf[0] == 0) {
            return this.emptyWriteResult()
        }
        if (!this.beginOutput()) {
            return 0
        }
        var count: uword = 0
        while (count < maxLen && buf[count] != 0) {
            if (!this.writeKernalByte(buf[count])) {
                break
            }
            count++
        }
        clrchn()
        if (count > 0) {
            this.eofReached = false
        }
        return count
    }

    fun writeLine(text: string): uword {
        if (!this.checkWritable()) {
            return 0
        }
        return this.writeKernalLineStr(text, false)
    }

    fun writeLine(buf: ubyte[], maxLen: uword): uword {
        if (!this.checkWritable()) {
            return 0
        }
        if (!this.beginOutput()) {
            return 0
        }
        var count: uword = 0
        var ok: bool = true
        while (count < maxLen && buf[count] != 0) {
            if (!this.writeKernalByte(buf[count])) {
                ok = false
                break
            }
            count++
        }
        return this.finishKernalLine(count, ok, false)
    }

    fun writeCrLf(text: string): uword {
        if (!this.checkWritable()) {
            return 0
        }
        return this.writeKernalLineStr(text, true)
    }
}

impl File : Stream {
    fun close(): bool {
        if (!this.opened) {
            return true
        }
        clrchn()
        val cErr: bool = close(this.lfn)
        this.opened = false
        this.lfn = 0
        if (cErr) {
            this.lastStatus = readst()
            this.lastErr = IoError.CLOSE
            return false
        }
        return true
    }

    fun isOpen(): bool {
        return this.opened
    }

    fun isEof(): bool {
        return this.eofReached
    }

    fun status(): IoStatus {
        return this.lastStatus
    }

    fun error(): IoError {
        return this.lastErr
    }

    fun clearError() {
        this.lastErr = IoError.OK
        this.lastStatus = IoStatus.OK
    }

    fun resetEof() {
        this.eofReached = false
    }

    fun readByte(): word {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return -1
        }
        if (this.streamMode == StreamMode.WRITE) {
            this.lastErr = IoError.NOT_INPUT
            return -1
        }
        if (!this.beginInput()) {
            return -1
        }
        val ch: word = this.readKernalByte()
        clrchn()
        return ch
    }

    fun writeByte(b: ubyte): bool {
        if (!this.opened) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        if (this.streamMode == StreamMode.READ) {
            this.lastErr = IoError.NOT_OUTPUT
            return false
        }
        if (!this.beginOutput()) {
            return false
        }
        val ok: bool = this.writeKernalByte(b)
        clrchn()
        if (!ok) {
            return false
        }
        // Writing on a bidirectional channel starts a new response phase.
        this.eofReached = false
        return true
    }

    fun mode(): StreamMode {
        return this.streamMode
    }
}

