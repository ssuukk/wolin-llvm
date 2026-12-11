package c64.io

import wolin.isDigit
import wolin.strToUword

// Meatloaf / CBM DOS command channel commands built on `IoStream`
// (`stdlib/c64/io/channel.kt`, `stdlib/c64/io/file.kt`) and bounded string helpers
// (`stdlib/wolin/string.kt`).
//
// Link order: `kernal.kt mem.kt string.kt c64/io/channel.kt c64/io/file.kt c64/io/doschannel.kt`

const val ML_DOS_IO_ERR: ubyte = 255   // Local channel/parse failure in DosChannel

// --- Meatloaf / CBM DOS command channel (secondary address SecondaryAddr.CMD = 15) ---

// Drives CBM DOS / SD2IEC / Meatloaf drive commands (`cd`, `pwd`, `md:`, `rd:`,
// `s:`, `r:`, `auth:`, `t-ra`, `t-ri`, `vd+`, etc.) over any `IoStream`.
struct DosChannel {
    internal var file: File
    internal var io: IoStream
    internal var attached: bool = false
    internal var lastCode: ubyte = 0
    internal var lastErr: IoError = IoError.OK
}

impl DosChannel {

    // Open the command channel (`SecondaryAddr.CMD = 15`, empty filename) on IEC device `dev`.
    fun open(dev: IoDevice): bool {
        if (this.attached && this.io.isOpen()) {
            this.lastErr = IoError.ALREADY_OPEN
            return false
        }
        if (!this.file.open(dev, SecondaryAddr.CMD, "")) {
            this.lastErr = this.file.error()
            this.attached = false
            return false
        }
        this.io = this.file
        this.attached = true
        this.lastCode = 0
        this.lastErr = IoError.OK
        return true
    }

    // Attach an already-open `IoStream` instead of calling `open()`.
    fun attach(stream: IoStream) {
        this.io = stream
        this.attached = true
        this.lastCode = 0
        this.lastErr = IoError.OK
    }

    // Close the command channel.
    fun close(): bool {
        if (!this.attached) {
            return true
        }
        val ok: bool = this.io.close()
        if (!ok) {
            this.lastErr = this.io.error()
        }
        this.attached = false
        return ok
    }

    // Return true while attached to an open channel.
    fun isOpen(): bool {
        return this.attached && this.io.isOpen()
    }

    // Return the last `IoError` code.
    fun error(): IoError {
        return this.lastErr
    }

    // Return the last parsed CBM DOS status code (e.g. `0` for `00, ok`).
    fun code(): ubyte {
        return this.lastCode
    }

    // Return the underlying `IoStream`.
    fun stream(): IoStream {
        return this.io
    }

    // Send a DOS command line without reading back a status response.
    noinline fun send(cmd: string): bool {
        if (!this.ensureOpen()) {
            return false
        }
        this.io.writeLine(cmd)
        if (this.io.hasError()) {
            this.lastErr = this.io.error()
            return false
        }
        this.lastErr = IoError.OK
        return true
    }

    // Read a `CODE,MESSAGE,TRACK,SECTOR` status line into `buf`, parse and
    // return the leading numeric DOS status code (or `ML_DOS_IO_ERR` on error).
    noinline fun readStatus(buf: ubyte[], maxLen: uword): ubyte {
        if (maxLen == 0) {
            return this.failStatus(IoError.BAD_ARG)
        }
        if (!this.ensureOpen()) {
            buf[0] = 0
            this.lastCode = ML_DOS_IO_ERR
            return ML_DOS_IO_ERR
        }
        this.io.resetEof()
        val n: uword = this.io.readLine(buf, maxLen)
        if (this.io.hasError() || n == 0 || !isDigit(buf[0])) {
            return this.failStatus(if (this.io.hasError()) this.io.error() else IoError.READ)
        }
        val parsed: uword = strToUword(buf, maxLen)
        this.lastCode = if (parsed > 254) 254 else parsed.toUbyte()
        this.lastErr = IoError.OK
        return this.lastCode
    }

    // Send `cmd` and immediately read/parse the `CODE,MESSAGE,TRACK,SECTOR` response.
    noinline fun command(cmd: string, buf: ubyte[], maxLen: uword): ubyte {
        if (!this.send(cmd)) {
            if (maxLen > 0) {
                buf[0] = 0
            }
            this.lastCode = ML_DOS_IO_ERR
            return ML_DOS_IO_ERR
        }
        return this.readStatus(buf, maxLen)
    }

    // Send `cmd` and read a raw text line into `buf` (preserves `:` in outputs
    // such as `t-ra`, `t-ri`, and `pwd`, unlike BASIC `INPUT#`).
    noinline fun query(cmd: string, buf: ubyte[], maxLen: uword): uword {
        if (maxLen == 0) {
            return 0
        }
        if (!this.send(cmd)) {
            buf[0] = 0
            return 0
        }
        this.io.resetEof()
        val n: uword = this.io.readLine(buf, maxLen)
        this.lastErr = this.io.error()
        return n
    }

    private noinline fun ensureOpen(): bool {
        if (!this.attached || !this.io.isOpen()) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        this.io.clearError()
        return true
    }

    private fun failStatus(err: IoError): ubyte {
        this.lastErr = err
        this.lastCode = ML_DOS_IO_ERR
        return ML_DOS_IO_ERR
    }
}
