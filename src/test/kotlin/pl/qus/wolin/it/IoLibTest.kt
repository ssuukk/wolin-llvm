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
 * End-to-end 6502 execution tests for `stdlib/c64/io/stream.kt` and `stdlib/c64/io/file.kt` and the
 * `kopen(out err)` overload in `stdlib/c64/kernal.kt`.
 */
class IoLibTest {

    private fun runIoProgram(
        mainBody: String,
        declarations: String = "",
        extraImports: String = "",
        rangeStart: Int = 0xC000,
        rangeEnd: Int = 0xC0FF,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-iolib")
        val main = dir.resolve("main.kt")
        main.writeText(
            "package app\n" +
                "import c64.io.*\n" +
                "import c64.kernal.*\n" +
                "import wolin.*\n" +
                extraImports + "\n" +
                declarations + "\n" +
                "fun main() {\n" +
                mainBody + "\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val files = listOf(
            Path.of("stdlib/c64/kernal.kt"),
            Path.of("stdlib/wolin/mem.kt"),
            Path.of("stdlib/wolin/screen.kt"),
            Path.of("stdlib/wolin/string.kt"),
            Path.of("stdlib/c64/io/stream.kt"),
            Path.of("stdlib/c64/io/file.kt"),
            main,
        )
        files.forEach { check(it.exists()) { "$it is missing" } }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-iolib-ir")
        try {
            val linked = compileToPrgFile(files, output, sdk, workDir)
            check(linked != null) { "program with stream/file.kt failed to compile" }
            return ViceRunner().run(output, rangeStart, rangeEnd)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun byteAt(mem: ByteArray, offset: Int): Int = mem[offset].toInt() and 0xFF

    private fun wordAt(mem: ByteArray, offset: Int): Int =
        (mem[offset].toInt() and 0xFF) or ((mem[offset + 1].toInt() and 0xFF) shl 8)

    @Test fun `MemStream supports long strings above 255 bytes through Stream and copyStream`() {
        val longChunk = "a".repeat(310)
        val mem = runIoProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var srcBuf: ubyte[uword, 400]
                var dstBuf: ubyte[uword, 400]
                var copyScratch: ubyte[32]
                var readScratch: ubyte[uword, 400]
                var src: MemStream
                var dst: MemStream

                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }

                fun writeViaTrait(w: Stream): uword {
                    return writeString(w, "$longChunk")
                }

                fun readViaTrait(r: Stream, var buf: ubyte[], maxLen: uword): uword {
                    return readString(r, buf, maxLen)
                }
            """.trimIndent(),
            mainBody = """
                src.attach(addrOf(srcBuf), 400)
                dst.attach(addrOf(dstBuf), 400)
                val written: uword = writeViaTrait(src)
                src.rewind()
                val copied: uword = copyStream(src, dst, copyScratch, 32)
                dst.rewind()
                val readLen: uword = readViaTrait(dst, readScratch, 400)
                val io: Stream = dst
                out[0] = if (io.isOpen()) 1 else 0
                out[1] = if (io.isEof()) 1 else 0
                out[2] = if (hasError(io)) 1 else 0
                out[3] = readScratch[0]
                out[4] = readScratch[309]
                out[5] = readScratch[310]
                putWord(6, written)
                putWord(8, copied)
                putWord(10, readLen)
                out[12] = if (io.close()) 1 else 0
                out[13] = if (io.isOpen()) 1 else 0
            """.trimIndent(),
        )
        assertEquals(1, byteAt(mem, 0))
        assertEquals(1, byteAt(mem, 1))
        assertEquals(0, byteAt(mem, 2))
        assertEquals(0x41, byteAt(mem, 3)) // PETSCII 'a'
        assertEquals(0x41, byteAt(mem, 4))
        assertEquals(0, byteAt(mem, 5))    // NUL terminator
        assertEquals(310, wordAt(mem, 6))
        assertEquals(310, wordAt(mem, 8))
        assertEquals(310, wordAt(mem, 10))
        assertEquals(1, byteAt(mem, 12))
        assertEquals(0, byteAt(mem, 13))
    }

    @Test fun `Stream handles lines, delimiters, embedded NUL bytes, skip, and overflow`() {
        val mem = runIoProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var raw: ubyte[32]
                var lineBuf: ubyte[16]
                var ms: MemStream

                fun putWord(at: ubyte, v: uword) {
                    out[at] = v.lo
                    out[at + 1] = v.hi
                }
            """.trimIndent(),
            mainBody = """
                ms.attach(addrOf(raw), 16)
                val w1: uword = writeLine(ms, "k:val")
                val w2: uword = writeLine(ms, "xy", crLf = true)
                val okZero: bool = ms.writeByte(0)
                val okEnd: bool = ms.writeByte(42)
                ms.rewind()

                var r: Stream = ms
                val nKey: uword = readUntil(r, lineBuf, 16, ':')
                out[0] = lineBuf[0]
                out[1] = lineBuf[1]
                val nVal: uword = readLine(r, lineBuf, 16)
                out[2] = lineBuf[0]
                out[3] = lineBuf[2]
                out[4] = lineBuf[3]
                val nCrLf: uword = readLine(r, lineBuf, 16)
                val skippedLf: uword = skip(r, 1)
                val bZero: word = r.readByte()
                val bEnd: word = r.readByte()
                val bEof: word = r.readByte()

                putWord(6, w1)
                putWord(8, w2)
                putWord(10, nKey)
                putWord(12, nVal)
                putWord(14, nCrLf)
                putWord(16, skippedLf)
                out[18] = if (okZero && okEnd) 1 else 0
                out[19] = if (bZero == 0) 1 else 0
                out[20] = if (bEnd == 42) 1 else 0
                out[21] = if (bEof < 0) 1 else 0
                out[22] = if (r.isEof()) 1 else 0

                // Capacity overflow sets IoError.FULL and clearError clears it
                ms.reset()
                var fullCount: uword = writeString(ms, "0123456789abcdefX")
                putWord(23, fullCount)
                out[25] = ms.error()
                ms.clearError()
                out[26] = if (hasError(ms)) 1 else 0
            """.trimIndent(),
        )
        assertEquals(0x4B, byteAt(mem, 0)) // 'k'
        assertEquals(0, byteAt(mem, 1))
        assertEquals(0x56, byteAt(mem, 2)) // 'v'
        assertEquals(0x4C, byteAt(mem, 3)) // 'l'
        assertEquals(0, byteAt(mem, 4))
        assertEquals(6, wordAt(mem, 6))    // "k:val\r"
        assertEquals(4, wordAt(mem, 8))    // "xy\r\n"
        assertEquals(1, wordAt(mem, 10))   // "k"
        assertEquals(3, wordAt(mem, 12))   // "val"
        assertEquals(2, wordAt(mem, 14))   // "xy"
        assertEquals(1, wordAt(mem, 16))   // skipped '\n'
        assertEquals(1, byteAt(mem, 18))
        assertEquals(1, byteAt(mem, 19))   // valid 0x00 byte returned as 0
        assertEquals(1, byteAt(mem, 20))   // valid 42 byte
        assertEquals(1, byteAt(mem, 21))   // EOF returns -1
        assertEquals(1, byteAt(mem, 22))
        assertEquals(16, wordAt(mem, 23))  // filled 16 bytes before IoError.FULL
        assertEquals(17, byteAt(mem, 25))  // IoError.FULL
        assertEquals(0, byteAt(mem, 26))   // cleared
    }

    @Test fun `File errors map cleanly and screen output stays intact`() {
        val tooLongName = "x".repeat(260)
        val mem = runIoProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var screenMirror: ubyte[2]^0xC020
                var screenRam: ubyte[ubyte]^0x05E0
                var f: File
                var buf: ubyte[16]
            """.trimIndent(),
            mainBody = """
                // 1. Open on absent device 12 fails cleanly with IoError.DEV_NOT_PRESENT
                out[0] = if (f.open(12, SecondaryAddr.DATA, "test")) 1 else 0
                out[1] = if (f.isOpen()) 1 else 0
                out[2] = f.error()

                // 2. Oversized filename (>255 bytes) on non-IEC dev (<4) fails with IoError.NAME_TOO_LONG,
                //    while on IEC dev (>=4) it uses LISTEN/SECOND/CIOUT (so absent dev 12 yields IoError.DEV_NOT_PRESENT)
                f.clearError()
                out[3] = if (f.open(IoDevice.KEYBOARD, SecondaryAddr.DATA, "$tooLongName")) 1 else 0
                out[4] = f.error()
                f.clearError()
                val okLongIec: bool = f.open(12, SecondaryAddr.DATA, "$tooLongName")
                out[15] = if (okLongIec) 1 else 0
                out[16] = f.error()

                // 3. Explicit LFN 0 rejected
                f.clearError()
                out[5] = if (f.open(12, SecondaryAddr.DATA, "a", lfn = 0)) 1 else 0
                out[6] = f.error()

                // 4. Trait ops on closed File fail cleanly
                var io: Stream = f
                buf[0] = 99
                val b: word = io.readByte()
                val n: uword = readLine(io, buf, 16)
                out[7] = if (b < 0 && n == 0 && buf[0] == 0) 1 else 0
                out[8] = io.error()
                out[9] = if (io.writeByte(65)) 1 else 0
                out[10] = if (io.close()) 1 else 0

                // 5. Open missing file on VICE virtual drive 8 -> readByte detects EOF/error
                out[11] = if (f.open(IoDevice.DISK, SecondaryAddr.DATA, "no_such_file_xyz")) 1 else 0
                val missingByte: word = io.readByte()
                out[12] = if (missingByte < 0) 1 else 0
                out[13] = if (io.isEof()) 1 else 0
                out[14] = if (io.close()) 1 else 0

                // 6. Screen output still works after File ops (CLRCHN restored)
                print("ok")
                screenMirror[0] = screenRam[0]
                screenMirror[1] = screenRam[1]
            """.trimIndent(),
        )
        assertEquals(0, byteAt(mem, 0))
        assertEquals(0, byteAt(mem, 1))
        assertEquals(5, byteAt(mem, 2))  // IoError.DEV_NOT_PRESENT
        assertEquals(0, byteAt(mem, 3))
        assertEquals(11, byteAt(mem, 4)) // IoError.NAME_TOO_LONG
        assertEquals(0, byteAt(mem, 5))
        assertEquals(16, byteAt(mem, 6)) // IoError.BAD_ARG
        assertEquals(1, byteAt(mem, 7))
        assertEquals(3, byteAt(mem, 8))  // IoError.NOT_OPEN
        assertEquals(0, byteAt(mem, 9))
        assertEquals(1, byteAt(mem, 10)) // close() is idempotent
        assertEquals(1, byteAt(mem, 11)) // VICE autostart attaches dir as dev 8
        assertEquals(1, byteAt(mem, 12)) // missing file yields -1
        assertEquals(1, byteAt(mem, 13)) // isEof() latched
        assertEquals(1, byteAt(mem, 14)) // clean close
        assertEquals(15, byteAt(mem, 0x20)) // screen code 'o'
        assertEquals(11, byteAt(mem, 0x21)) // screen code 'k'
        assertEquals(0, byteAt(mem, 15))
        assertEquals(5, byteAt(mem, 16)) // >255-byte IEC name reached absent dev 12
    }

    @Test fun `File auto-allocates and recycles LFNs and supports ubyte array filenames`() {
        val mem = runIoProgram(
            declarations = """
                var out: ubyte[ubyte]^0xC000
                var nameBuf: ubyte[16] = "testfile"
                var f1: File
                var f2: File
            """.trimIndent(),
            mainBody = """
                // Open two files on VICE's idle drive 8 (distinct LFNs auto-allocated)
                val ok1: bool = f1.open(IoDevice.DISK, 2, nameBuf, 16)
                val ok2: bool = f2.open(IoDevice.DISK, 3, "second")
                out[0] = if (ok1 && ok2) 1 else 0
                out[1] = f1.lfn
                out[2] = f2.lfn
                out[3] = if (f1.isOpen() && f2.isOpen()) 1 else 0

                // Closing f1 frees LFN 1 so opening f1 again reuses LFN 1
                val c1: bool = f1.close()
                val ok1Again: bool = f1.open(IoDevice.DISK, 4, "reused")
                out[4] = if (c1 && ok1Again) 1 else 0
                out[5] = f1.lfn

                // Reading from empty drive 8 reports EOF / read error cleanly
                val b: word = f1.readByte()
                out[6] = if (b < 0 && f1.isEof()) 1 else 0
                out[7] = if (f1.close() && f2.close()) 1 else 0
                out[8] = if (!f1.isOpen() && !f2.isOpen()) 1 else 0
            """.trimIndent(),
        )
        assertEquals(1, byteAt(mem, 0))
        assertEquals(1, byteAt(mem, 1))
        assertEquals(2, byteAt(mem, 2))
        assertEquals(1, byteAt(mem, 3))
        assertEquals(1, byteAt(mem, 4))
        assertEquals(1, byteAt(mem, 5))
        assertEquals(1, byteAt(mem, 6))
        assertEquals(1, byteAt(mem, 7))
        assertEquals(1, byteAt(mem, 8))
    }
}
