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

class ConstTableRunTest {

    @Test fun `const string and struct tables run on 6502`() {
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")
        val dir = Files.createTempDirectory("wolinc-const-table")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app

            var out: ubyte[32]^0xC000

            struct Inner { var x: ubyte; var y: uword }
            struct Outer { @offset(3) var inner: Inner; var name: string }
            struct App { var name: string; var bank: ubyte }

            const val LABELS: string[2] = [a"AB", a"CD"]
            const val APPS: App[2] = [[a"HELLO", 15], [a"WEB", 12]]
            const val OUTER: Outer[1] = [[[7, 300], a"ok"]]

            fun main() {
                out[0] = APPS[0].bank
                out[1] = APPS[1].bank
                out[2] = APPS[0].name[0]
                out[3] = APPS[1].name[2]
                out[4] = LABELS[0][0]
                out[5] = LABELS[1][1]
                out[6] = OUTER[0].inner.x
                out[7] = OUTER[0].inner.y.lo
                out[8] = OUTER[0].inner.y.hi
                out[9] = OUTER[0].name[1]
                while (true) {}
            }
            """.trimIndent(),
        )
        val output = dir.resolve("out.prg").toAbsolutePath()
        val workDir = Files.createTempDirectory("wolinc-const-table-ir")
        try {
            val linked = compileToPrgFile(listOf(main), output, sdk!!, workDir)
            check(linked != null) { "const table program failed to compile" }
            val mem = ViceRunner().run(output, 0xC000, 0xC01F)
            assertEquals(15, mem[0].toInt() and 0xFF, "APPS[0].bank")
            assertEquals(12, mem[1].toInt() and 0xFF, "APPS[1].bank")
            assertEquals('H'.code, mem[2].toInt() and 0xFF, "APPS[0].name[0]")
            assertEquals('B'.code, mem[3].toInt() and 0xFF, "APPS[1].name[2]")
            assertEquals('A'.code, mem[4].toInt() and 0xFF, "LABELS[0][0]")
            assertEquals('D'.code, mem[5].toInt() and 0xFF, "LABELS[1][1]")
            assertEquals(7, mem[6].toInt() and 0xFF, "OUTER[0].inner.x")
            assertEquals(44, mem[7].toInt() and 0xFF, "OUTER[0].inner.y.lo")
            assertEquals(1, mem[8].toInt() and 0xFF, "OUTER[0].inner.y.hi")
            assertEquals('k'.code, mem[9].toInt() and 0xFF, "OUTER[0].name[1]")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
