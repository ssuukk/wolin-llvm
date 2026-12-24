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
import kotlin.test.assertTrue

class TupleReturnRunTest {

    private val sdk = SdkLocator.locate(
        env = System.getenv(),
        globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
    )

    private fun build(source: String, label: String): Path {
        val dir = Files.createTempDirectory("wolinc-tuple-$label")
        val main = dir.resolve("main.kt")
        main.writeText(source.trimIndent())
        val output = dir.resolve("out.prg").toAbsolutePath()
        val workDir = Files.createTempDirectory("wolinc-tuple-ir-$label")
        try {
            val linked = compileToPrgFile(listOf(main), output, sdk!!, workDir)
            check(linked != null) { "tuple program failed to compile" }
        } finally {
            workDir.toFile().deleteRecursively()
        }
        return output
    }

    @Test fun `tuple returns and destructuring run on 6502`() {
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")
        val output = build(
            """
            package app
            var out: ubyte[32]^0xC000

            fun read2(a: ubyte): (ubyte, ubyte) {
                var n: ubyte = a + 1
                var flags: ubyte = 0x80
                return (n, flags)
            }

            fun pick(c: bool): (uword, ubyte) {
                if (c) {
                    return (0x1234, 7)
                }
                return (0xABCD, 9)
            }

            fun main() {
                val (n, f) = read2(4)
                val (w, q) = pick(true)
                val (w2, q2) = pick(false)
                out[0] = n
                out[1] = f
                out[2] = w.lo
                out[3] = w.hi
                out[4] = q
                out[5] = w2.lo
                out[6] = w2.hi
                out[7] = q2
                while (true) {}
            }
            """,
            "tuple",
        )
        val mem = ViceRunner().run(output, 0xC000, 0xC01F)
        assertEquals(5, mem[0].toInt() and 0xFF, "ubyte component")
        assertEquals(0x80, mem[1].toInt() and 0xFF, "second ubyte component")
        assertEquals(0x34, mem[2].toInt() and 0xFF, "true branch word low")
        assertEquals(0x12, mem[3].toInt() and 0xFF, "true branch word high")
        assertEquals(7, mem[4].toInt() and 0xFF, "true branch trailing byte")
        assertEquals(0xCD, mem[5].toInt() and 0xFF, "false branch word low")
        assertEquals(0xAB, mem[6].toInt() and 0xFF, "false branch word high")
        assertEquals(9, mem[7].toInt() and 0xFF, "false branch trailing byte")
    }

    @Test fun `tuple ABI stays within size budget versus packed uword baseline`() {
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")
        val tuplePrg = build(
            """
            package app
            var out: ubyte[8]^0xC000
            fun read2(a: ubyte): (ubyte, ubyte) {
                var n: ubyte = a + 1
                var flags: ubyte = 0x80
                return (n, flags)
            }
            fun main() {
                val (n, f) = read2(4)
                out[0] = n
                out[1] = f
                while (true) {}
            }
            """,
            "tuple-size",
        )
        val packedPrg = build(
            """
            package app
            var out: ubyte[8]^0xC000
            fun read2(a: ubyte): uword {
                var n: ubyte = a + 1
                var flags: ubyte = 0x80
                return n.toUword() + flags.toUword() * 256
            }
            fun main() {
                val w: uword = read2(4)
                out[0] = w.lo
                out[1] = w.hi
                while (true) {}
            }
            """,
            "packed-size",
        )
        val tupleSize = Files.size(tuplePrg)
        val packedSize = Files.size(packedPrg)
        val delta = tupleSize - packedSize
        assertTrue(delta <= 64, "tuple ABI delta ${delta}B exceeds budget (tuple=${tupleSize}B, packed=${packedSize}B)")
    }
}
