package c64.io

import wolin.strToWord

// Meatloaf ESP32 IEC HTTP client built on `Stream` (`stdlib/c64/io/stream.kt`,
// `stdlib/c64/io/file.kt`)
// and bounded string helpers (`stdlib/wolin/string.kt`).
//
// The JSON request helpers live in `stdlib/util/json.kt`.
//
// Link order: `kernal.kt mem.kt string.kt c64/io/stream.kt c64/io/file.kt c64/io/meatloaf.kt`
//
// Example (HTTP POST + RFC 6901 JSON Pointer query):
//   var http: HttpClient
//   var out: ubyte[128]
//   if (http.open(IoDevice.DISK, "https://example.com/api")) {
//       http.method("post")
//       http.header("content-type", "application/json")
//       http.body("{\"query\":\"hello\"}")
//       if (http.send() == 200) {
//           val n: uword = http.json("/reply/text", out, 128)
//           ...
//       }
//       http.close()
//   }

const val ML_HTTP_IO_ERR: word = -100  // Local channel/IEC failure in send()/readStatus()
const val ML_JSON_ERR: word = -99      // Meatloaf status code on JSON parse/pointer error

// --- Full-mode Meatloaf HTTP client (secondary address SecondaryAddr.DATA = 2) ---

// Drives Meatloaf's line-oriented HTTP client protocol (`m`, `h`, `h+`, `b`,
// `b+`, `s`, `status`, `r-h`, `r-b`, `j`, `c`) over one `File`.
// Call `open(dev, url)` for direct IEC access.
struct HttpClient {
    internal var file: File
    internal var statusCode: word = 0
    internal var lastErr: IoError = IoError.OK
}

impl HttpClient {
    private fun finishOpen(ok: bool): bool {
        if (!ok) {
            this.lastErr = this.file.error()
            return false
        }
        this.statusCode = 0
        this.lastErr = IoError.OK
        return true
    }

    private noinline fun finishIo(): bool {
        if (this.file.hasError()) {
            this.lastErr = this.file.error()
            return false
        }
        this.lastErr = IoError.OK
        return true
    }

    private noinline fun sendCmd(cmd: ubyte[], maxLen: uword = 0xffff): bool {
        this.file.clearError()
        this.file.writeLine(cmd, maxLen)
        return this.finishIo()
    }

    private noinline fun sendArgCmd(prefix: ubyte[], arg: ubyte[], maxLen: uword = 0xffff): bool {
        this.file.clearError()
        this.file.writeString(prefix)
        if (!this.file.hasError()) {
            this.file.writeLine(arg, maxLen)
        }
        return this.finishIo()
    }

    private noinline fun sendPairCmd(prefix: ubyte[], name: ubyte[], value: ubyte[], maxLen: uword = 0xffff): bool {
        this.file.clearError()
        this.file.writeString(prefix)
        if (!this.file.hasError()) {
            this.file.writeString(name)
        }
        if (!this.file.hasError()) {
            this.file.writeString(": ")
        }
        if (!this.file.hasError()) {
            this.file.writeLine(value, maxLen)
        }
        return this.finishIo()
    }

    private noinline fun sendBufCmd(prefix: ubyte[], buf: ubyte[], len: uword): bool {
        this.file.clearError()
        this.file.writeString(prefix)
        if (!this.file.hasError() && len > 0) {
            this.file.writeBytes(buf, len)
        }
        if (!this.file.hasError()) {
            this.file.writeByte(0x0d)
        }
        return this.finishIo()
    }

    private noinline fun beginResponse(cmd: ubyte[]): bool {
        if (!this.sendCmd(cmd)) {
            return false
        }
        this.file.resetEof()
        return true
    }

    private noinline fun beginArgResponse(prefix: ubyte[], arg: ubyte[], maxLen: uword = 0xffff): bool {
        if (!this.sendArgCmd(prefix, arg, maxLen)) {
            return false
        }
        this.file.resetEof()
        return true
    }

    private fun failStatus(err: IoError): word {
        this.lastErr = err
        this.statusCode = ML_HTTP_IO_ERR
        return ML_HTTP_IO_ERR
    }

    private noinline fun readStringChunk(var buf: ubyte[], maxLen: uword): uword {
        if (maxLen == 0) {
            return 0
        }
        val n: uword = this.file.readString(buf, maxLen)
        this.lastErr = this.file.error()
        return n
    }

    // Open `url` (`string` or NUL-terminated `ubyte[]` view) on IEC device `dev`
    // using secondary address `SecondaryAddr.DATA` (2).
    fun open(dev: IoDevice, url: ubyte[], maxLen: uword = 0xffff): bool {
        return this.finishOpen(this.file.open(dev, SecondaryAddr.DATA, url, maxLen))
    }

    // Close the underlying file.
    fun close(): bool {
        if (!this.file.isOpen()) {
            return true
        }
        val ok: bool = this.file.close()
        if (!ok) {
            this.lastErr = this.file.error()
        }
        return ok
    }

    // Return true while the underlying file is open.
    fun isOpen(): bool {
        return this.file.isOpen()
    }

    // Return true when closed or when the underlying stream reached EOI/EOF.
    fun isEof(): bool {
        return !this.file.isOpen() || this.file.isEof()
    }

    // Return the last `IoError` code.
    fun error(): IoError {
        return this.lastErr
    }

    // Return true if the last operation recorded an `IoError`.
    fun hasError(): bool {
        return this.lastErr != IoError.OK
    }

    // Return the most recently read HTTP/Meatloaf status code (`200`, `404`,
    // `-1` connection refused, `-2` DNS error, `-99` JSON error, `-100` I/O error).
    fun httpStatus(): word {
        return this.statusCode
    }

    // Send `c` to reset queued method, headers, and body while keeping the
    // channel and TCP/TLS connection open for another request.
    fun clear(): bool {
        if (!this.sendCmd("c")) {
            return false
        }
        this.statusCode = 0
        return true
    }

    // Set HTTP method (`"get"`, `"post"`, `"put"`, `"head"`).
    fun method(m: ubyte[], maxLen: uword = 0xffff): bool {
        return this.sendArgCmd("m ", m, maxLen)
    }

    // Set/replace (`append = false`) or append (`append = true`, allowing duplicate names)
    // a request header using a NUL-terminated `"name: value"` line.
    fun header(line: ubyte[], maxLen: uword = 0xffff, append: bool = false): bool {
        return this.sendArgCmd(if (append) "h+ " else "h ", line, maxLen)
    }

    // Set/replace or append a request header from separate `name` and NUL-terminated `value`.
    fun header(name: ubyte[], value: ubyte[], maxLen: uword = 0xffff, append: bool = false): bool {
        return this.sendPairCmd(if (append) "h+ " else "h ", name, value, maxLen)
    }

    // Set/replace (`append = false`) or append (`append = true`) a NUL-terminated
    // text request body (`b` / `b+`), supporting strings longer than 255 bytes.
    fun body(text: ubyte[], maxLen: uword = 0xffff, append: bool = false): bool {
        return this.sendArgCmd(if (append) "b+ " else "b ", text, maxLen)
    }

    // Set/replace or append `len` raw bytes from `buf` to the request body (`b` / `b+`).
    fun bodyBytes(buf: ubyte[], len: uword, append: bool = false): bool {
        return this.sendBufCmd(if (append) "b+ " else "b ", buf, len)
    }

    // Query Meatloaf's `status` view, parse the signed integer code, store it in
    // `statusCode`, and return it (or `ML_HTTP_IO_ERR` on local stream failure).
    noinline fun readStatus(): word {
        if (!this.beginResponse("status")) {
            this.statusCode = ML_HTTP_IO_ERR
            return ML_HTTP_IO_ERR
        }
        var buf: ubyte[16]
        val n: uword = this.file.readLine(buf, 16)
        if (this.file.hasError() || n == 0) {
            return this.failStatus(if (this.file.hasError()) this.file.error() else IoError.READ)
        }
        this.statusCode = strToWord(buf, 16)
        this.lastErr = IoError.OK
        return this.statusCode
    }

    // Send the queued HTTP request (`s`) and immediately read/return `readStatus()`.
    noinline fun send(): word {
        if (!this.sendCmd("s")) {
            this.statusCode = ML_HTTP_IO_ERR
            return ML_HTTP_IO_ERR
        }
        return this.readStatus()
    }

    // Read the next raw byte (`0..255`) from the active response view (`r-h`,
    // `r-b`, or `j`), or `-1` on EOI/EOF or error.
    noinline fun readByte(): word {
        val ch: word = this.file.readByte()
        this.lastErr = this.file.error()
        return ch
    }

    // Position the read cursor on response headers (`r-h`).
    noinline fun beginHeaders(): bool {
        return this.beginResponse("r-h")
    }

    // Read the next CR-terminated response header line after `beginHeaders()`.
    noinline fun readHeaderLine(var buf: ubyte[], maxLen: uword): uword {
        val n: uword = this.file.readLine(buf, maxLen)
        this.lastErr = this.file.error()
        return n
    }

    // Position the read cursor on the raw response body (`r-b`).
    noinline fun beginBody(): bool {
        return this.beginResponse("r-b")
    }

    // Read up to `maxLen` raw response body bytes after `beginBody()`.
    noinline fun readBody(var buf: ubyte[], maxLen: uword): uword {
        val n: uword = this.file.readBytes(buf, maxLen)
        this.lastErr = this.file.error()
        return n
    }

    // Read up to `maxLen - 1` response body bytes into `buf` and NUL-terminate.
    // Call repeatedly while `!isEof()` for larger bodies.
    noinline fun readBodyString(var buf: ubyte[], maxLen: uword): uword {
        return this.readStringChunk(buf, maxLen)
    }

    // Run an RFC 6901 JSON Pointer query (`j <pointer>`) and position the read
    // cursor on the PETSCII-transcoded result for chunked reading via `readJsonString`.
    noinline fun beginJson(pointer: ubyte[], pointerMaxLen: uword = 0xffff): bool {
        return this.beginArgResponse("j ", pointer, pointerMaxLen)
    }

    // Read up to `maxLen - 1` PETSCII bytes from an active `beginJson()` query and
    // NUL-terminate. Call repeatedly while `!isEof() && !hasError()` for long values.
    noinline fun readJsonString(var buf: ubyte[], maxLen: uword): uword {
        return this.readStringChunk(buf, maxLen)
    }

    // Query an RFC 6901 JSON Pointer (`j <pointer>`) on the buffered response
    // and read the PETSCII-transcoded value into `buf` (up to `maxLen - 1` bytes,
    // NUL-terminated). Call `readStatus()` to check for `-99` parse/path errors,
    // or read remaining chunks via `readJsonString()` while `!isEof()`.
    noinline fun json(pointer: ubyte[], var buf: ubyte[], maxLen: uword, pointerMaxLen: uword = 0xffff): uword {
        if (maxLen == 0) {
            return 0
        }
        if (!this.beginJson(pointer, pointerMaxLen)) {
            buf[0] = 0
            return 0
        }
        return this.readStringChunk(buf, maxLen)
    }
}
