package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** REU-swapped process window and process ZP integration tests. */
class OsProcRunTest {

    private fun runKernelProgram(
        source: String,
        settleMillis: Long = 3_500L,
        readEnd: Int = 0x041F,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-os-proc-it")
        val main = dir.resolve("main.kt")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val inputs = listOf(
            stdlib.resolve("c64/cia.kt"),
            stdlib.resolve("c64/reu.kt"),
            stdlib.resolve("c64/ultimate.kt"),
            stdlib.resolve("wolin/os/kernel.kt"),
            stdlib.resolve("wolin/os/sync.kt"),
            stdlib.resolve("wolin/os/mailbox.kt"),
            main,
        )
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-os-proc-it-ir")
        try {
            val linked = compileToPrgFile(
                inputs = inputs,
                output = output,
                sdk = sdk,
                workDir = workDir,
                osKernel = true,
            ) ?: error("wolinc failed to compile OS kernel test")
            assertTrue(linked.isNotEmpty())
            return ViceRunner().run(
                output,
                0x0400,
                readEnd,
                settleMillis,
                listOf("-reu", "-reusize", "512"),
            )
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `process ZP is swapped with procBank and restored after resident task`() {
        val mem = runKernelProgram(
            """
            package app
            import c64.reu.*
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var zpFirst: ubyte^0x0050
            var zpLast: ubyte^0x008F
            var procWin: ubyte[uword]^0x8000

            fun procTaskA(arg: uword) {
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 6) {
                    zpFirst = 0x10 + i
                    zpLast = 0x90 + i
                    procWin[0] = 0x10 + i
                    osYield()
                    if (zpFirst == (0x10 + i) && zpLast == (0x90 + i) && procWin[0] == (0x10 + i)) {
                        ok++
                    }
                    i++
                }
                out[0] = ok
            }

            fun procTaskB(arg: uword) {
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 6) {
                    zpFirst = 0x20 + i
                    zpLast = 0xa0 + i
                    procWin[0] = 0x20 + i
                    osYield()
                    if (zpFirst == (0x20 + i) && zpLast == (0xa0 + i) && procWin[0] == (0x20 + i)) {
                        ok++
                    }
                    i++
                }
                out[1] = ok
            }

            fun residentTask(arg: uword) {
                var i: ubyte = 0
                while (i < 6) {
                    zpFirst = 0x55
                    zpLast = 0xaa
                    osYield()
                    i++
                }
                out[2] = 1
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    fill(0x0050, 64, 0)
                    swapOut(0x0050, 0x020120, 64)
                    swapOut(0x0050, 0x030120, 64)
                    fill(0x8000, 512, 0)
                    swapOut(0x8000, 0x028000, 512)
                    swapOut(0x8000, 0x038000, 512)

                    val tidA: ubyte = osSpawn(procTaskA, 0, 2)
                    val tidB: ubyte = osSpawn(procTaskB, 0, 2)
                    val tidR: ubyte = osSpawn(residentTask, 0, 2)
                    val okA: bool = osSetTaskProcess(tidA, 2, 0x80, 2)
                    val okB: bool = osSetTaskProcess(tidB, 3, 0x80, 2)
                    out[3] = if (okA && okB) 1 else 0
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(6.toByte(), mem[0], "procTaskA kept its ZP and window across switches")
        assertEquals(6.toByte(), mem[1], "procTaskB kept its ZP and window across switches")
        assertEquals(1.toByte(), mem[2], "resident task completed")
        assertEquals(1.toByte(), mem[3], "osSetTaskProcess succeeded for both tasks")
    }
}
