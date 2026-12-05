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

/** `const val` on the real 6502. */
class ConstTest {

    @Test fun `a constant global is inlined`() {
        val bytes = runProgram("""
            const val MAX: ubyte = 5
            fun main() {
                var out: ubyte^0x400 = 0
                out = MAX
                while (true) {}
            }
        """)
        assertEquals(5, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a constant local is inlined`() {
        val bytes = runProgram("""
            fun main() {
                const val LOCAL: ubyte = 7
                var out: ubyte^0x400 = 0
                out = LOCAL
                while (true) {}
            }
        """)
        assertEquals(7, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a constant drives a branch`() {
        val bytes = runProgram("""
            const val LIMIT: ubyte = 10
            fun main() {
                var out: ubyte^0x400 = 0
                var i: ubyte = 0
                while (i < LIMIT) {
                    i++
                }
                out = i
                while (true) {}
            }
        """)
        assertEquals(10, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a constant of another file is inlined`() {
        val bytes = runProgramFiles(
            listOf(
                SourceFile("lib.wtk", "package lib\nconst val MAX: ubyte = 9"),
                SourceFile(
                    "app.wtk",
                    "package app\nimport lib.MAX\n" +
                        "fun main() {\n" +
                        "    var out: ubyte^0x400 = 0\n" +
                        "    out = MAX\n" +
                        "    while (true) {}\n" +
                        "}",
                ),
            )
        )
        assertEquals(9, bytes[0].toInt() and 0xFF)
    }

    @Test fun `const val expressions fold across files regardless of order`() {
        val bytes = runProgramFiles(
            listOf(
                SourceFile(
                    "app.wtk",
                    """
                    package app
                    import lib.BORDER
                    const val BG0 = BORDER + 1
                    fun main() {
                        const val LOCAL_OFF: uword = 1
                        const val BG1 = BG0 + LOCAL_OFF
                        var out: uword^0x400 = 0
                        out = BG1
                        while (true) {}
                    }
                    """.trimIndent(),
                ),
                SourceFile(
                    "lib.wtk",
                    "package lib\nconst val VIC_BASE: uword = 0xd000\nconst val BORDER = VIC_BASE + 0x20",
                ),
            ),
        )
        val lo = bytes[0].toInt() and 0xFF
        val hi = bytes[1].toInt() and 0xFF
        assertEquals(0xd022, lo or (hi shl 8))
    }

    /** Compiles [files] into one `.prg`, runs it under VICE, returns $0400-$040F. */
    private fun runProgramFiles(files: List<SourceFile>): ByteArray {
        val dir = Files.createTempDirectory("wolinc-const")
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
        val workDir = Files.createTempDirectory("wolinc-const-ir")
        try {
            val linked = compileToPrgFile(inputs, output, sdk, workDir)
            check(linked != null) { "the program did not compile" }
            return ViceRunner().run(output, 0x0400, 0x040F)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
