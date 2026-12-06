package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A global of another file, brought in by an import.
 */
class MultiFileImportTest {

    @Test fun `an imported global of another package is visible`() {
        val bytes = runProgramFiles(
            listOf(
                SourceFile("lib.wtk", "package lib\nvar shared: ubyte = 7"),
                SourceFile(
                    "app.wtk",
                    "package app\nimport lib.shared\nfun main() {\n" +
                        "    var out: ubyte^0x400 = 0\n" +
                        "    out = shared\n" +
                        "    while (true) {}\n" +
                        "}",
                ),
            )
        )
        assertEquals(7, bytes[0].toInt() and 0xFF)
    }

    @Test fun `an imported struct type is visible`() {
        val bytes = runProgramFiles(
            listOf(
                SourceFile("lib.wtk", "package lib\nstruct P { var x: ubyte; var y: ubyte }"),
                SourceFile(
                    "app.wtk",
                    "package app\nimport lib.P\n" +
                        "var p: P\n" +
                        "fun main() {\n" +
                        "    p.y = 42\n" +
                        "    var out: ubyte^0x400 = 0\n" +
                        "    out = p.y\n" +
                        "    while (true) {}\n" +
                        "}",
                ),
            )
        )
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }

    @Test fun `an imported named enum works in struct field initialiser and trait signature`() {
        val bytes = runProgramFiles(
            listOf(
                SourceFile(
                    "lib.wtk",
                    """
                    package lib
                    enum IoErr { OK, NOT_OPEN = 3 }
                    enum VicReg : uword { BORDER = 0xd020, BG0 }
                    """.trimIndent(),
                ),
                SourceFile(
                    "app.wtk",
                    """
                    package app
                    import lib.IoErr
                    import lib.VicReg
                    trait Dev {
                        fun err(): IoErr
                        fun reg(): VicReg
                    }
                    struct Handle {
                        var lastErr: IoErr = IoErr.NOT_OPEN
                        var lastReg: VicReg = VicReg.BG0
                    }
                    impl Handle : Dev {
                        fun err(): IoErr { return this.lastErr }
                        fun reg(): VicReg { return this.lastReg }
                    }
                    var h: Handle
                    fun main() {
                        var d: Dev = h
                        var out0: ubyte^0x400 = 0
                        var out1: uword^0x401 = 0
                        out0 = d.err()
                        out1 = d.reg()
                        while (true) {}
                    }
                    """.trimIndent(),
                ),
            ),
        )
        assertEquals(3, bytes[0].toInt() and 0xFF)
        val lo = bytes[1].toInt() and 0xFF
        val hi = bytes[2].toInt() and 0xFF
        assertEquals(0xd021, lo or (hi shl 8))
    }

    /** Compiles [files] into one `.prg`, runs it under VICE, returns $0400-$040F. */
    private fun runProgramFiles(files: List<SourceFile>): ByteArray {
        val dir = Files.createTempDirectory("wolinc-multi")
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
        val workDir = Files.createTempDirectory("wolinc-multi-ir")
        try {
            val linked = compileToPrgFile(inputs, output, sdk, workDir)
            check(linked != null) { "the program did not compile" }
            return ViceRunner().run(output, 0x0400, 0x040F)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
