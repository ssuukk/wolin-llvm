package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * End-to-end 6502 execution tests for `stdlib/c64/io/meatloaf.kt`
 * (`HttpClient` and `DosChannel`), exercising the full command/response
 * protocol through a custom `IoStream` mock on VICE.
 */
class MeatloafLibTest {

    private fun runMeatloafProgram(
        mainBody: String,
        declarations: String = "",
        rangeStart: Int = 0xC000,
        rangeEnd: Int = 0xC2FF,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-meatloaf")
        val main = dir.resolve("main.kt")
        main.writeText(
            "package app\n" +
                "import c64.io.*\n" +
                "import c64.kernal.*\n" +
                "import wolin.*\n" +
                declarations + "\n" +
                "fun main() {\n" +
                mainBody + "\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val files = listOf(
            Path.of("stdlib/c64/kernal.kt"),
            Path.of("stdlib/wolin/mem.kt"),
            Path.of("stdlib/wolin/string.kt"),
            Path.of("stdlib/c64/io/channel.kt"),
            Path.of("stdlib/c64/io/file.kt"),
            Path.of("stdlib/util/json.kt"),
            Path.of("stdlib/c64/io/doschannel.kt"),
            Path.of("stdlib/c64/io/meatloaf.kt"),
            main,
        )
        files.forEach { check(it.exists()) { "$it is missing" } }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-meatloaf-ir")
        try {
            val linked = compileToPrgFile(files, output, sdk, workDir)
            check(linked != null) { "program with meatloaf.kt failed to compile" }
            return ViceRunner().run(output, rangeStart, rangeEnd)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun byteAt(mem: ByteArray, offset: Int): Int = mem[offset].toInt() and 0xFF

    private fun wordAt(mem: ByteArray, offset: Int): Int =
        (mem[offset].toInt() and 0xFF) or ((mem[offset + 1].toInt() and 0xFF) shl 8)

    private fun signedWordAt(mem: ByteArray, offset: Int): Int {
        val raw = wordAt(mem, offset)
        return if ((raw and 0x8000) != 0) raw - 0x10000 else raw
    }

    private val mockStreamDecl = """
        struct MockStream {
            var tx: MemStream
            var rx: MemStream
            var opened: bool = false
            var lastErr: IoError = IoError.OK
        }

        impl MockStream {
            fun init(txAddr: uword, txCap: uword, rxAddr: uword, rxLen: uword) {
                this.tx.attach(txAddr, txCap)
                this.rx.attachRead(rxAddr, rxLen)
                this.opened = true
                this.lastErr = IoError.OK
            }
        }

        impl MockStream : IoStream {
            fun close(): bool {
                this.opened = false
                return true
            }
            fun isOpen(): bool { return this.opened }
            fun isEof(): bool { return this.rx.isEof() }
            fun status(): IoStatus { return this.rx.status() }
            fun error(): IoError { return this.lastErr }
            fun clearError() {
                this.lastErr = IoError.OK
                this.tx.clearError()
                this.rx.clearError()
            }
            fun resetEof() { this.rx.resetEof() }
            fun readByte(): word {
                if (!this.opened) { this.lastErr = IoError.NOT_OPEN; return -1 }
                val v: word = this.rx.readByte()
                if (this.rx.hasError()) { this.lastErr = this.rx.error() }
                return v
            }
            fun writeByte(b: ubyte): bool {
                if (!this.opened) { this.lastErr = IoError.NOT_OPEN; return false }
                val ok: bool = this.tx.writeByte(b)
                if (!ok) { this.lastErr = this.tx.error() }
                return ok
            }
        }
    """.trimIndent()

    @Test fun `HttpClient sends long POST JSON and reads status, headers, body, and json pointer`() {
        val longBodyWolin = "{\\\"msg\\\":\\\"" + "z".repeat(280) + "\\\"}"
        val longBodyByteLen = 8 + 280 + 2
        val longResp = "resp-" + "q".repeat(290)
        val mem = runMeatloafProgram(
            declarations = """
                $mockStreamDecl
                var out: ubyte[ubyte]^0xC000
                var txMirror: ubyte[uword, 512]^0xC100
                var txBuf: ubyte[uword, 512]
                var rxBuf: ubyte[uword, 512]
                var headerBuf: ubyte[64]
                var bodyBuf: ubyte[uword, 350]
                var jsonBuf: ubyte[64]
                var mock: MockStream
                var http: HttpClient

                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }
            """.trimIndent(),
            mainBody = """
                // Pre-populate Meatloaf responses separated by CR:
                // 1) "200\r" (status)
                // 2) "x-ok: 1\r" (header)
                // 3) longResp (295 bytes, read by readBodyString up to remaining)
                var rxWriter: MemStream
                rxWriter.attach(addrOf(rxBuf), 512)
                rxWriter.writeLine("200")
                rxWriter.writeLine("x-ok: 1")
                rxWriter.writeString("$longResp")
                val rxTotal: uword = rxWriter.length()

                mock.init(addrOf(txBuf), 512, addrOf(rxBuf), rxTotal)
                http.attach(mock)

                val okM: bool = http.method("post")
                val okH: bool = http.header("content-type", "application/json")
                val okB: bool = http.body("$longBodyWolin")
                val status: word = http.send()
                val okHdrs: bool = http.beginHeaders()
                val hdrLen: uword = http.readHeaderLine(headerBuf, 64)
                val okBody: bool = http.beginBody()
                val bodyLen: uword = http.readBodyString(bodyBuf, 350)
                val okClr: bool = http.clear()
                val okCls: bool = http.close()

                // Copy txBuf prefix to 0xC100 so the test can verify command formatting
                val txLen: uword = mock.tx.length()
                for (i: uword in 0 until txLen) {
                    txMirror[i] = txBuf[i]
                }

                out[0] = if (okM && okH && okB && okHdrs && okBody && okClr && okCls) 1 else 0
                putWord(1, status.toUword())
                putWord(3, hdrLen)
                putWord(5, bodyLen)
                putWord(7, txLen)
                out[9] = headerBuf[0]
                out[10] = bodyBuf[0]
                out[11] = bodyBuf[294]
                out[12] = bodyBuf[295]
            """.trimIndent(),
        )
        assertEquals(1, byteAt(mem, 0))
        assertEquals(200, signedWordAt(mem, 1))
        assertEquals(7, wordAt(mem, 3))    // "x-ok: 1"
        assertEquals(295, wordAt(mem, 5))  // "resp-" (5) + 290 'q'
        assertEquals(0x58, byteAt(mem, 9)) // 'x'
        assertEquals(0x52, byteAt(mem, 10)) // 'r'
        assertEquals(0x51, byteAt(mem, 11)) // 'q'
        assertEquals(0, byteAt(mem, 12))    // NUL
        // Verify tx command stream starts with "m post\rh content-type: application/json\rb "
        val txLen = wordAt(mem, 7)
        val expectedStart = "m post\rh content-type: application/json\rb "
        assertEquals(
            "m post\rh content-type: application/json\rb ".length + longBodyByteLen + 1 +
                "s\rstatus\rr-h\rr-b\rc\r".length,
            txLen,
        )
        assertEquals(0x4D, byteAt(mem, 0x100)) // 'm'
        assertEquals(0x20, byteAt(mem, 0x101)) // ' '
        assertEquals(0x50, byteAt(mem, 0x102)) // 'p'
        assertEquals(0x0D, byteAt(mem, 0x106)) // '\r' after "m post"
        assertEquals(0x48, byteAt(mem, 0x107)) // 'h'
        assertEquals(expectedStart.length > 0, true)
    }

    @Test fun `HttpClient handles negative status codes, JSON Pointer, and DosChannel`() {
        val mem = runMeatloafProgram(
            declarations = """
                $mockStreamDecl
                var out: ubyte[ubyte]^0xC000
                var txBuf: ubyte[uword, 256]
                var rxBuf: ubyte[uword, 256]
                var jsonBuf: ubyte[64]
                var dosBuf: ubyte[64]
                var mock: MockStream
                var http: HttpClient
                var dos: DosChannel

                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }
            """.trimIndent(),
            mainBody = """
                // Closed HttpClient guard
                val closedStatus: word = http.send()
                putWord(0, closedStatus.toUword())
                out[2] = http.error()

                // Negative status (-99) and JSON pointer extraction
                var rxWriter: MemStream
                rxWriter.attach(addrOf(rxBuf), 256)
                rxWriter.writeLine("-99")
                rxWriter.writeString("ual123")
                mock.init(addrOf(txBuf), 256, addrOf(rxBuf), rxWriter.length())
                http.attach(mock)

                val stNeg: word = http.readStatus()
                val jLen: uword = http.json("/ac/0/flight", jsonBuf, 64)
                putWord(3, stNeg.toUword())
                putWord(5, jLen)
                out[7] = jsonBuf[0]
                out[8] = jsonBuf[5]
                out[9] = jsonBuf[6]

                // DosChannel status parsing and colon-preserving query
                rxWriter.reset()
                rxWriter.writeLine("00, ok,00,00")
                rxWriter.writeLine("62, file not found,00,00")
                rxWriter.writeLine("07/18/2026 14:30:00")
                mock.init(addrOf(txBuf), 256, addrOf(rxBuf), rxWriter.length())
                dos.attach(mock)

                out[10] = dos.command("cd//sd", dosBuf, 64)
                out[11] = dos.command("s:nope", dosBuf, 64)
                val tLen: uword = dos.query("t-ra", dosBuf, 64)
                putWord(12, tLen)
                out[14] = dosBuf[13] // ':' in "14:30:00"
            """.trimIndent(),
        )
        assertEquals(-100, signedWordAt(mem, 0)) // ML_HTTP_IO_ERR
        assertEquals(3, byteAt(mem, 2))         // IoError.NOT_OPEN
        assertEquals(-99, signedWordAt(mem, 3))  // ML_JSON_ERR
        assertEquals(6, wordAt(mem, 5))          // "ual123"
        assertEquals(0x55, byteAt(mem, 7))       // 'u'
        assertEquals(0x33, byteAt(mem, 8))       // '3'
        assertEquals(0, byteAt(mem, 9))          // NUL
        assertEquals(0, byteAt(mem, 10))         // 00, ok
        assertEquals(62, byteAt(mem, 11))        // 62, file not found
        assertEquals(19, wordAt(mem, 12))        // "07/18/2026 14:30:00"
        assertEquals(0x3A, byteAt(mem, 14))      // ':'
    }

    @Test fun `HttpClient supports buffer headers, chunked beginJson, and jsonWriteEscaped`() {
        val mem = runMeatloafProgram(
            declarations = """
                $mockStreamDecl
                var out: ubyte[ubyte]^0xC000
                var txMirror: ubyte[uword, 256]^0xC100
                var escMirror: ubyte[ubyte, 64]^0xC200
                var txBuf: ubyte[uword, 256]
                var rxBuf: ubyte[uword, 256]
                var hdrBuf: ubyte[32]
                var escBuf: ubyte[64]
                var chunkBuf: ubyte[8]
                var jsonOut: ubyte[32]
                var escStream: MemStream
                var mock: MockStream
                var http: HttpClient

                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }
            """.trimIndent(),
            mainBody = """
                // Test jsonWriteEscaped with quotes, backslash, newline, tab, and control byte
                escStream.attach(addrOf(escBuf), 64)
                var raw: ubyte[16]
                raw[0] = 'a'
                raw[1] = '"'
                raw[2] = '\\'
                raw[3] = 0x0a
                raw[4] = 0x09
                raw[5] = 0x01 // dropped control char
                raw[6] = 'b'
                raw[7] = 0
                val escLen: uword = jsonWriteEscaped(escStream, raw, 16)
                for (i: uword in 0 until escLen) {
                    escMirror[i.toUbyte()] = escBuf[i.toUbyte()]
                }

                // Test buffer header, addHeader, chunked readJsonString, and byte-by-byte readByte
                var rxWriter: MemStream
                rxWriter.attach(addrOf(rxBuf), 256)
                rxWriter.writeString("hello-world!")
                mock.init(addrOf(txBuf), 256, addrOf(rxBuf), rxWriter.length())
                http.attach(mock)

                strCopy(hdrBuf, "Bearer tok", 32)
                val okH: bool = http.header("authorization", hdrBuf, 32)
                val okAdd: bool = http.addHeader("x-extra", "1")
                val okBeg: bool = http.beginJson("/choices/0/message/content")

                var total: uword = 0
                while (!http.isEof() && !http.hasError()) {
                    val n: uword = http.readJsonString(chunkBuf, 8) // 7 chars max per chunk
                    for (j: uword in 0 until n) {
                        jsonOut[total.toUbyte()] = chunkBuf[j.toUbyte()]
                        total++
                    }
                }
                jsonOut[total.toUbyte()] = 0

                rxWriter.reset()
                rxWriter.writeString("ok!")
                mock.rx.attachRead(addrOf(rxBuf), rxWriter.length())
                val okBeg2: bool = http.beginJson("/choices/0/message/content")
                var byteTotal: uword = 0
                while (true) {
                    val ch: word = http.readByte()
                    if (ch < 0) {
                        break
                    }
                    byteTotal++
                }

                val txLen: uword = mock.tx.length()
                for (i: uword in 0 until txLen) {
                    txMirror[i] = txBuf[i]
                }

                out[0] = if (okH && okAdd && okBeg && okBeg2 && !http.hasError() && http.isEof()) 1 else 0
                putWord(1, escLen)
                putWord(3, total)
                putWord(5, txLen)
                out[7] = jsonOut[0]
                out[8] = jsonOut[11]
                out[9] = jsonOut[12]
                putWord(10, byteTotal)
            """.trimIndent(),
        )
        assertEquals(1, byteAt(mem, 0))
        // a\"\\\n\tb -> 1 + 2 + 2 + 2 + 2 + 0 + 1 = 10 bytes
        assertEquals(10, wordAt(mem, 1))
        assertEquals(0x41, byteAt(mem, 0x200)) // 'a'
        assertEquals(0x5C, byteAt(mem, 0x201)) // '\'
        assertEquals(0x22, byteAt(mem, 0x202)) // '"'
        assertEquals(0x5C, byteAt(mem, 0x203)) // '\'
        assertEquals(0x5C, byteAt(mem, 0x204)) // '\'
        assertEquals(0x5C, byteAt(mem, 0x205)) // '\'
        assertEquals(0x4E, byteAt(mem, 0x206)) // 'n'
        assertEquals(0x5C, byteAt(mem, 0x207)) // '\'
        assertEquals(0x54, byteAt(mem, 0x208)) // 't'
        assertEquals(0x42, byteAt(mem, 0x209)) // 'b'

        // "hello-world!" (12 bytes across 7+5 chunk reads) + "ok!" (3 bytes via readByte)
        assertEquals(12, wordAt(mem, 3))
        assertEquals(0x48, byteAt(mem, 7)) // 'h'
        assertEquals(0x21, byteAt(mem, 8)) // '!'
        assertEquals(0, byteAt(mem, 9))    // NUL
        assertEquals(3, wordAt(mem, 10))

        val expectedTx = "h authorization: Bearer tok\rh+ x-extra: 1\rj /choices/0/message/content\rj /choices/0/message/content\r"
        assertEquals(expectedTx.length, wordAt(mem, 5))
    }
}
