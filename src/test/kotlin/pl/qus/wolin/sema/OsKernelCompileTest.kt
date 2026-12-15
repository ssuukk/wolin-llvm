package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OsKernelCompileTest {

    @Test fun `wolin-os kernel compiles and links with c64-os-ld`() {
        val dir = Files.createTempDirectory("wolinc-os-kernel-compile")
        val app = dir.resolve("app.kt")
        app.writeText(
            """
            package demo.os

            import wolin.os.*

            var counter: ubyte^0x0400

            fun worker(arg: uword) {
                while (true) {
                    counter = arg.lo
                    osYield()
                }
            }

            fun main() {
                if (osInit()) {
                    osSpawn(worker, 1, 2)
                    osStart()
                }
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("app.prg")
        val rc = runCli(
            listOf(
                "--os",
                "--keep-ir",
                "-o",
                prg.toString(),
                Path.of("stdlib/c64/cia.kt").toString(),
                Path.of("stdlib/c64/reu.kt").toString(),
                Path.of("stdlib/c64/ultimate.kt").toString(),
                Path.of("stdlib/wolin/os/kernel.kt").toString(),
                app.toString(),
            ),
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("app.prg.map").readText()
        assertTrue(map.contains("wolin.os.kernel.osSchedule\$"), map)
        assertTrue(map.contains("wolin.os.kernel.__osSoftSwitch"), map)
        assertTrue(map.contains("wolin.os.kernel.__osTickIrqKernal"), map)
        assertTrue(map.contains("wolin.os.kernel.__osTickIrqHw"), map)
        assertTrue(map.contains("wolin.os.kernel.__osStartFirst"), map)
        assertTrue(map.contains("__basic_zp_end = 0x0090"), map)
        val kernelIr = dir.resolve("wolin.os.kernel.ll").readText()
        // Verify osInit writes TurboEnableWrite.MENU (1) to $D030 (53296) and calls setTurbo(15, 128) -> $D031.
        assertTrue(kernelIr.contains("53296"), kernelIr)
        assertTrue(kernelIr.contains("c64.ultimate.ultimate.setTurbo\$u8\$u8\"(i8 15, i8 128)"), kernelIr)
    }
}
