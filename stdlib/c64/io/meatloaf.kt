package c64.io

import wolin.strLen
import wolin.strToWord

// Meatloaf ESP32 IEC HTTP client built on `IoStream` (`stdlib/c64/io/channel.kt`,
// `stdlib/c64/io/file.kt`)
// and bounded string helpers (`stdlib/wolin/string.kt`).
//
// The JSON request helpers live in `stdlib/util/json.kt`; the CBM DOS command
// channel (`DosChannel`) lives in `stdlib/c64/io/doschannel.kt`.
//
// Link order: `kernal.kt mem.kt string.kt c64/io/channel.kt c64/io/file.kt c64/io/meatloaf.kt`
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
// `b+`, `s`, `status`, `r-h`, `r-b`, `j`, `c`) over any `IoStream`.
// Call `open(dev, url)` for direct IEC access via the embedded `File`, or
// `attach(stream)` to run over a custom `IoStream` (e.g. `MemStream` in tests).
struct HttpClient {
    internal var file: File
    internal var io: IoStream
    internal var attached: bool = false
    internal var statusCode: word = 0
    internal var lastErr: IoError = IoError.OK
}

impl HttpClient {
    private fun prepareOpen(): bool {
        if (this.attached && this.io.isOpen()) {
            this.lastErr = IoError.ALREADY_OPEN
            return false
        }
        return true
    }

    private fun finishOpen(ok: bool): bool {
        if (!ok) {
            this.lastErr = this.file.error()
            this.attached = false
            return false
        }
        this.io = this.file
        this.attached = true
        this.statusCode = 0
        this.lastErr = IoError.OK
        return true
    }

    private noinline fun checkOpen(): bool {
        if (!this.attached || !this.io.isOpen()) {
            this.lastErr = IoError.NOT_OPEN
            return false
        }
        return true
    }

    private noinline fun ensureOpen(): bool {
        if (!this.checkOpen()) {
            return false
        }
        this.io.clearError()
        return true
    }

    private noinline fun finishIo(): bool {
        if (this.io.hasError()) {
            this.lastErr = this.io.error()
            return false
        }
        this.lastErr = IoError.OK
        return true
    }

    private noinline fun sendCmd(cmd: string): bool {
        if (!this.ensureOpen()) {
            return false
        }
        this.io.writeLine(cmd)
        return this.finishIo()
    }

    private noinline fun sendArgCmd(prefix: string, arg: string): bool {
        if (!this.ensureOpen()) {
            return false
        }
        this.io.writeString(prefix)
        if (!this.io.hasError()) {
            this.io.writeLine(arg)
        }
        return this.finishIo()
    }

    private noinline fun sendBufLineCmd(prefix: string, buf: ubyte[], maxLen: uword): bool {
        if (!this.ensureOpen()) {
            return false
        }
        this.io.writeString(prefix)
        if (!this.io.hasError()) {
            this.io.writeLine(buf, maxLen)
        }
        return this.finishIo()
    }

    private noinline fun sendPairCmd(prefix: string, name: string, value: string): bool {
        if (!this.ensureOpen()) {
            return false
        }
        this.io.writeString(prefix)
        if (!this.io.hasError()) {
            this.io.writeString(name)
        }
        if (!this.io.hasError()) {
            this.io.writeString(": ")
        }
        if (!this.io.hasError()) {
            this.io.writeLine(value)
        }
        return this.finishIo()
    }

    private noinline fun sendPairBufCmd(prefix: string, name: string, value: ubyte[], maxLen: uword): bool {
        if (!this.ensureOpen()) {
            return false
        }
        this.io.writeString(prefix)
        if (!this.io.hasError()) {
            this.io.writeString(name)
        }
        if (!this.io.hasError()) {
            this.io.writeString(": ")
        }
        if (!this.io.hasError()) {
            this.io.writeLine(value, maxLen)
        }
        return this.finishIo()
    }

    private noinline fun sendBufCmd(prefix: string, buf: ubyte[], len: uword): bool {
        if (!this.ensureOpen()) {
            return false
        }
        this.io.writeString(prefix)
        if (!this.io.hasError() && len > 0) {
            this.io.writeBytes(buf, len)
        }
        if (!this.io.hasError()) {
            this.io.writeByte(0x0d)
        }
        return this.finishIo()
    }

    private noinline fun beginResponse(cmd: string): bool {
        if (!this.sendCmd(cmd)) {
            return false
        }
        this.io.resetEof()
        return true
    }

    private noinline fun beginArgResponse(prefix: string, arg: string): bool {
        if (!this.sendArgCmd(prefix, arg)) {
            return false
        }
        this.io.resetEof()
        return true
    }

    private noinline fun beginBufResponse(prefix: string, buf: ubyte[], maxLen: uword): bool {
        if (!this.sendBufLineCmd(prefix, buf, maxLen)) {
            return false
        }
        this.io.resetEof()
        return true
    }

    private fun failStatus(err: IoError): word {
        this.lastErr = err
        this.statusCode = ML_HTTP_IO_ERR
        return ML_HTTP_IO_ERR
    }

    private noinline fun readStringChunk(buf: ubyte[], maxLen: uword): uword {
        if (maxLen == 0) {
            return 0
        }
        if (!this.checkOpen()) {
            buf[0] = 0
            return 0
        }
        val n: uword = this.io.readString(buf, maxLen)
        this.lastErr = this.io.error()
        return n
    }

    // Open `url` on IEC device `dev` using secondary address `SecondaryAddr.DATA` (2).
    fun open(dev: IoDevice, url: string): bool {
        if (!this.prepareOpen()) {
            return false
        }
        return this.finishOpen(this.file.open(dev, SecondaryAddr.DATA, url))
    }

    // Open a URL stored in a mutable `ubyte[]` buffer (up to `maxLen` bytes).
    fun open(dev: IoDevice, url: ubyte[], maxLen: uword): bool {
        if (!this.prepareOpen()) {
            return false
        }
        return this.finishOpen(this.file.open(dev, SecondaryAddr.DATA, url, maxLen))
    }

    // Attach an already-open `IoStream` instead of calling `open()`.
    fun attach(stream: IoStream) {
        this.io = stream
        this.attached = true
        this.statusCode = 0
        this.lastErr = IoError.OK
    }

    // Close the underlying stream and detach it.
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

    // Return true while attached to an open stream.
    fun isOpen(): bool {
        return this.attached && this.io.isOpen()
    }

    // Return true when detached or when the underlying stream reached EOI/EOF.
    fun isEof(): bool {
        return !this.attached || this.io.isEof()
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

    // Return the underlying `IoStream` for direct `Reader`/`Writer`/`copyStream` use.
    // Requires `isOpen()` (or `attach()`).
    fun stream(): IoStream {
        return this.io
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
    fun method(m: string): bool {
        return this.sendArgCmd("m ", m)
    }

    // Set/replace a request header using a `"name: value"` line.
    fun header(line: string): bool {
        return this.sendArgCmd("h ", line)
    }

    // Set/replace a request header using a NUL-terminated `"name: value"` buffer.
    fun header(line: ubyte[], maxLen: uword): bool {
        return this.sendBufLineCmd("h ", line, maxLen)
    }

    // Set/replace a request header from separate `name` and `value` strings.
    fun header(name: string, value: string): bool {
        return this.sendPairCmd("h ", name, value)
    }

    // Set/replace a request header from `name` and a NUL-terminated `value` buffer.
    fun header(name: string, value: ubyte[], maxLen: uword): bool {
        return this.sendPairBufCmd("h ", name, value, maxLen)
    }

    // Append a request header (`h+`), allowing duplicate header names.
    fun addHeader(line: string): bool {
        return this.sendArgCmd("h+ ", line)
    }

    // Append a request header (`h+`) from a NUL-terminated buffer.
    fun addHeader(line: ubyte[], maxLen: uword): bool {
        return this.sendBufLineCmd("h+ ", line, maxLen)
    }

    // Append a request header (`h+`) from separate `name` and `value` strings.
    fun addHeader(name: string, value: string): bool {
        return this.sendPairCmd("h+ ", name, value)
    }

    // Append a request header (`h+`) from `name` and a NUL-terminated `value` buffer.
    fun addHeader(name: string, value: ubyte[], maxLen: uword): bool {
        return this.sendPairBufCmd("h+ ", name, value, maxLen)
    }

    // Set/replace the request body (`b`), supporting strings longer than 255 bytes.
    fun body(text: string): bool {
        return this.sendArgCmd("b ", text)
    }

    // Set/replace the request body from `len` raw bytes in `buf`.
    fun body(buf: ubyte[], len: uword): bool {
        return this.sendBufCmd("b ", buf, len)
    }

    // Set/replace the request body from a NUL-terminated `buf` (up to `maxLen`).
    fun bodyString(buf: ubyte[], maxLen: uword): bool {
        return this.body(buf, strLen(buf, maxLen))
    }

    // Append text to the queued request body (`b+`) for chunked payload building.
    fun appendBody(text: string): bool {
        return this.sendArgCmd("b+ ", text)
    }

    // Append `len` raw bytes from `buf` to the queued request body (`b+`).
    fun appendBody(buf: ubyte[], len: uword): bool {
        return this.sendBufCmd("b+ ", buf, len)
    }

    // Append a NUL-terminated `buf` (up to `maxLen`) to the queued request body (`b+`).
    fun appendBodyString(buf: ubyte[], maxLen: uword): bool {
        return this.appendBody(buf, strLen(buf, maxLen))
    }

    // Query Meatloaf's `status` view, parse the signed integer code, store it in
    // `statusCode`, and return it (or `ML_HTTP_IO_ERR` on local stream failure).
    noinline fun readStatus(): word {
        if (!this.beginResponse("status")) {
            this.statusCode = ML_HTTP_IO_ERR
            return ML_HTTP_IO_ERR
        }
        var buf: ubyte[16]
        val n: uword = this.io.readLine(buf, 16)
        if (this.io.hasError() || n == 0) {
            return this.failStatus(if (this.io.hasError()) this.io.error() else IoError.READ)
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
        if (!this.checkOpen()) {
            return -1
        }
        val ch: word = this.io.readByte()
        this.lastErr = this.io.error()
        return ch
    }

    // Position the read cursor on response headers (`r-h`).
    noinline fun beginHeaders(): bool {
        return this.beginResponse("r-h")
    }

    // Read the next CR-terminated response header line after `beginHeaders()`.
    noinline fun readHeaderLine(buf: ubyte[], maxLen: uword): uword {
        if (!this.checkOpen()) {
            if (maxLen > 0) {
                buf[0] = 0
            }
            return 0
        }
        val n: uword = this.io.readLine(buf, maxLen)
        this.lastErr = this.io.error()
        return n
    }

    // Position the read cursor on the raw response body (`r-b`).
    noinline fun beginBody(): bool {
        return this.beginResponse("r-b")
    }

    // Read up to `maxLen` raw response body bytes after `beginBody()`.
    noinline fun readBody(buf: ubyte[], maxLen: uword): uword {
        if (!this.checkOpen()) {
            return 0
        }
        val n: uword = this.io.readBytes(buf, maxLen)
        this.lastErr = this.io.error()
        return n
    }

    // Read up to `maxLen - 1` response body bytes into `buf` and NUL-terminate.
    // Call repeatedly (or via `stream()`) while `!isEof()` for larger bodies.
    noinline fun readBodyString(buf: ubyte[], maxLen: uword): uword {
        return this.readStringChunk(buf, maxLen)
    }

    // Run an RFC 6901 JSON Pointer query (`j <pointer>`) and position the read
    // cursor on the PETSCII-transcoded result for chunked reading via `readJsonString`.
    noinline fun beginJson(pointer: string): bool {
        return this.beginArgResponse("j ", pointer)
    }

    // Run an RFC 6901 JSON Pointer query (`j <pointer>`) from a mutable `ubyte[]` buffer.
    noinline fun beginJson(pointer: ubyte[], pointerMaxLen: uword): bool {
        return this.beginBufResponse("j ", pointer, pointerMaxLen)
    }

    // Read up to `maxLen - 1` PETSCII bytes from an active `beginJson()` query and
    // NUL-terminate. Call repeatedly while `!isEof() && !hasError()` for long values.
    noinline fun readJsonString(buf: ubyte[], maxLen: uword): uword {
        return this.readStringChunk(buf, maxLen)
    }

    // Query an RFC 6901 JSON Pointer (`j <pointer>`) on the buffered response
    // and read the PETSCII-transcoded value into `buf` (up to `maxLen - 1` bytes,
    // NUL-terminated). Call `readStatus()` to check for `-99` parse/path errors,
    // or read remaining chunks via `readJsonString()` while `!isEof()`.
    noinline fun json(pointer: string, buf: ubyte[], maxLen: uword): uword {
        if (maxLen == 0) {
            return 0
        }
        if (!this.beginJson(pointer)) {
            buf[0] = 0
            return 0
        }
        return this.readStringChunk(buf, maxLen)
    }

    // Query a JSON Pointer stored in a mutable `ubyte[]` buffer.
    noinline fun json(pointer: ubyte[], pointerMaxLen: uword, buf: ubyte[], maxLen: uword): uword {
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
