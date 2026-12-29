package pl.qus.wolin.ir

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OverlayCollapseIrTest {

    private fun sdk() = SdkLocator.locate(
        env = System.getenv(),
        globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
    )

    @Test fun `overlay and ovl section collapse to plain text in non-os-gui-proc builds and run in VICE`() {
        val dir = Files.createTempDirectory("wolinc-ovl-collapse")
        val workDir = Files.createTempDirectory("wolinc-ovl-collapse-ll")
        try {
            val src = dir.resolve("app.kt")
            src.writeText(
                """
                package ovltest

                var out: ubyte[4]^0xC000

                @section(".ovl2")
                const val TBL: ubyte[4] = [10, 20, 30, 40]

                @overlay(1)
                fun helperA(x: ubyte): ubyte {
                    return x + 5
                }

                @overlay(1)
                fun foo(x: ubyte): ubyte {
                    return helperA(x) + 1
                }

                @section(".ovl2")
                fun bar(i: ubyte): ubyte {
                    return TBL[i]
                }

                fun main() {
                    out[0] = foo(10)
                    out[1] = bar(2)
                    out[2] = 0xAA
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("app.prg").toAbsolutePath()
            val llFiles = compileToPrgFile(listOf(src), prg, sdk(), workDir)
            assertNotNull(llFiles, "Plain C64 build with @overlay/@section(.ovlN) should succeed without overlay.kt")

            val combinedIr = llFiles.joinToString("\n") { it.readText() }
            assertFalse(combinedIr.contains("section \".ovl1\""), "IR must not emit .ovl1 section:\n$combinedIr")
            assertFalse(combinedIr.contains("section \".ovl2\""), "IR must not emit .ovl2 section:\n$combinedIr")
            assertFalse(combinedIr.contains("procOvlEnter"), "IR must not reference procOvlEnter:\n$combinedIr")
            assertFalse(combinedIr.contains("procOvlLeave"), "IR must not reference procOvlLeave:\n$combinedIr")
            assertFalse(combinedIr.contains("__ovl_body"), "IR must not emit __ovl_body thunks:\n$combinedIr")

            val mem = ViceRunner().run(prg, 0xC000, 0xC002, 2_000L)
            assertEquals(16, mem[0].toInt() and 0xFF, "foo(10) = 10 + 5 + 1 = 16")
            assertEquals(30, mem[1].toInt() and 0xFF, "bar(2) = TBL[2] = 30")
            assertEquals(0xAA, mem[2].toInt() and 0xFF, "sentinel byte")
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `os-gui-proc without overlay runtime still rejects overlay functions`() {
        val dir = Files.createTempDirectory("wolinc-ovl-proc-reject")
        val origErr = System.err
        val errBuf = ByteArrayOutputStream()
        try {
            val src = dir.resolve("app.kt")
            src.writeText(
                """
                @overlay(1)
                fun foo(): ubyte = 7
                fun main() {
                    val x = foo()
                }
                """.trimIndent(),
            )
            val out = dir.resolve("app.prg")
            System.setErr(PrintStream(errBuf))
            val rc = runCli(listOf("--os-gui-proc", "-o", out.toString(), src.toString()))
            assertEquals(1, rc, "--os-gui-proc without overlay.kt must fail")
            val errText = errBuf.toString()
            assertTrue(errText.contains("procOvlEnter"), "Expected procOvlEnter diagnostic, got:\n$errText")
        } finally {
            System.setErr(origErr)
            dir.toFile().deleteRecursively()
        }
    }
}
