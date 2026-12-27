package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** `Rc<RcStr>` immutable strings: copy semantics, bounds, sharing, and heap cleanup. */
class RcStrTest {

    @Test fun `rcstr copies bounds shares and frees backing bytes`() {
        val sdk = runCatching {
            SdkLocator.locate(
                env = System.getenv(),
                globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
            )
        }.getOrNull()
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")

        val dir = Files.createTempDirectory("wolinc-rcstr")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import wolin.*

            var out: ubyte[32]^0x0400

            fun copyDemo(): ubyte {
                val s: Rc<RcStr> = rcStrNew(a"Hello")
                val t: Rc<RcStr> = s
                var dst: ubyte[8]
                val n: uword = rcStrCopyTo(t, dst, 4)
                out[0] = n.toUbyte()
                out[1] = dst[0]
                out[2] = dst[1]
                out[3] = dst[2]
                out[4] = dst[3]
                out[5] = if (rcStrEq(s, t)) 1 else 0
                return rcStrLen(s).toUbyte()
            }

            fun tryDemo(): ubyte {
                val t: Rc<RcStr>? = rcStrTryNew(a"XY")
                if (t == null) return 0
                val x: Rc<RcStr> = t
                return rcStrLen(x).toUbyte()
            }

            fun bytesDemo() {
                var src: ubyte[7] = a"ABCDEF"
                val e: Rc<RcStr> = rcStrNewBytes(src, 3)
                val f: Rc<RcStr> = rcStrNew(a"ABC")
                val empty: Rc<RcStr> = rcStrNew(a"")
                out[12] = rcStrLen(e).toUbyte()
                out[13] = rcStrByteAt(e, 2)
                out[14] = rcStrByteAt(e, 3)
                out[15] = if (rcStrEq(e, f)) 1 else 0
                var small: ubyte[2]
                small[0] = 0xAA
                out[16] = rcStrCopyTo(e, small, 1).toUbyte()
                out[17] = small[0]
                small[0] = 0x55
                out[22] = rcStrCopyTo(e, small, 0).toUbyte()
                out[23] = small[0]
                out[18] = rcStrLen(empty).toUbyte()
            }

            fun main() {
                heapInit()
                out[6] = copyDemo()
                out[7] = heapBytesUsed().lo
                out[8] = heapBytesUsed().hi
                out[9] = tryDemo()
                out[10] = heapBytesUsed().lo
                out[11] = heapBytesUsed().hi
                bytesDemo()
                out[19] = heapBytesUsed().lo
                out[20] = heapBytesUsed().hi
                out[24] = 0x77
                while (true) {}
            }
            """.trimIndent(),
        )

        val output = dir.resolve("out.prg").toAbsolutePath()
        val workDir = Files.createTempDirectory("wolinc-rcstr-ir")
        val stdlib = Path.of("stdlib")
        try {
            val linked = compileToPrgFile(
                listOf(
                    stdlib.resolve("wolin/heap.kt"),
                    stdlib.resolve("wolin/rcstr.kt"),
                    main,
                ),
                output,
                sdk!!,
                workDir,
            )
            check(linked != null) { "RcStr test failed to compile" }
            val mem = ViceRunner().run(output, 0x0400, 0x041F, 5_000L)
            val b = mem.map { it.toInt() and 0xff }

            assertEquals(3, b[0], "copyTo(dstSize=4) copies 3 bytes")
            assertEquals('H'.code, b[1], "copied byte 0")
            assertEquals('e'.code, b[2], "copied byte 1")
            assertEquals('l'.code, b[3], "copied byte 2")
            assertEquals(0, b[4], "copyTo NUL-terminates")
            assertEquals(1, b[5], "shared handles compare equal")
            assertEquals(5, b[6], "source length")
            assertEquals(0, b[7] or (b[8] shl 8), "heap clean after shared release")
            assertEquals(2, b[9], "rcStrTryNew length")
            assertEquals(0, b[10] or (b[11] shl 8), "heap clean after try release")

            assertEquals(3, b[12], "explicit count length")
            assertEquals('C'.code, b[13], "byteAt(2)")
            assertEquals(0, b[14], "byteAt out of range")
            assertEquals(1, b[15], "explicit bytes equal string")
            assertEquals(0, b[16], "dstSize=1 copies zero data bytes")
            assertEquals(0, b[17], "dstSize=1 writes NUL")
            assertEquals(0, b[18], "empty string length")
            assertEquals(0, b[19] or (b[20] shl 8), "heap clean after bytesDemo")
            assertEquals(0, b[22], "dstSize=0 copies zero bytes")
            assertEquals(0x55, b[23], "dstSize=0 writes nothing")
            assertEquals(0x77, b[24], "sentinel reached")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
