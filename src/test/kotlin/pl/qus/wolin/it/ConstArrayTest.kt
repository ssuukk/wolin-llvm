package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** `const val` and computed arrays on the real 6502. */
class ConstArrayTest {

    @Test fun `const val computed uword array indexes at runtime`() {
        val bytes = runProgram("""
            const val rowTable: uword[ubyte, 200] = { y ->
                (y.toUword() / 8) * 320 + (y.toUword() % 8)
            }
            fun main() {
                var out: uword^0x400 = 0
                var out1: uword^0x402 = 0
                var out2: uword^0x404 = 0
                var y0: ubyte = 0
                var y8: ubyte = 8
                var y199: ubyte = 199
                out = rowTable[y0]
                out1 = rowTable[y8]
                out2 = rowTable[y199]
                while (true) {}
            }
        """)
        assertEquals(0, (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8))
        assertEquals(320, (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8))
        assertEquals(0x1e07, (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8))
    }

    @Test fun `const val array with while loop and earlier const val runs on 6502`() {
        val bytes = runProgram("""
            const val BASE: ubyte = 0x80
            const val rightMask: ubyte[8] = { k ->
                var m: ubyte = BASE
                var i: ubyte = 0
                while (i < k) {
                    m = (m shr 1) | BASE
                    i++
                }
                m
            }
            fun main() {
                var out: ubyte[4]^0x400
                var k: ubyte = 0
                while (k < 4) {
                    out[k] = rightMask[k]
                    k++
                }
                while (true) {}
            }
        """)
        assertEquals(0x80, bytes[0].toInt() and 0xFF)
        assertEquals(0xc0, bytes[1].toInt() and 0xFF)
        assertEquals(0xe0, bytes[2].toInt() and 0xFF)
        assertEquals(0xf0, bytes[3].toInt() and 0xFF)
    }

    @Test fun `var global computed array is mutable at runtime`() {
        val bytes = runProgram("""
            var lut: ubyte[4] = { i -> i * 3 + 1 }
            fun main() {
                var out: ubyte[2]^0x400
                lut[1] = 99
                out[0] = lut[0]
                out[1] = lut[1]
                while (true) {}
            }
        """)
        assertEquals(1, bytes[0].toInt() and 0xFF)
        assertEquals(99, bytes[1].toInt() and 0xFF)
    }

    @Test fun `const val computed array imported across files runs on 6502`() {
        val bytes = runProgramFiles(
            listOf(
                SourceFile("lib.wtk", "package lib\nconst val bitMask: ubyte[8] = { x -> 0x80 shr x }"),
                SourceFile(
                    "app.wtk",
                    "package app\nimport lib.bitMask\n" +
                        "fun main() {\n" +
                        "    var out: ubyte[2]^0x400\n" +
                        "    var i: ubyte = 2\n" +
                        "    out[0] = bitMask[0]\n" +
                        "    out[1] = bitMask[i]\n" +
                        "    while (true) {}\n" +
                        "}",
                ),
            )
        )
        assertEquals(0x80, bytes[0].toInt() and 0xFF)
        assertEquals(0x20, bytes[1].toInt() and 0xFF)
    }

    private fun runProgramFiles(files: List<SourceFile>): ByteArray {
        val dir = Files.createTempDirectory("wolinc-const-arr")
        val inputs = files.map { file ->
            val path = dir.resolve(file.fileName)
            path.writeText(file.source)
            path
        }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-const-arr-ir")
        try {
            val linked = compileToPrgFile(inputs, output, sdk, workDir)
            check(linked != null) { "the program did not compile" }
            return ViceRunner().run(output, 0x0400, 0x040F)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
