package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Boots a minimal no-KERNAL GUI kernel on a real D64, loads the headless
 * `START` script runner from disk, and verifies it reads `STARTUP` (comments
 * and blank lines included) and launches both `LAUNCH` commands.
 */
class BootScriptRunTest {

    private fun c1541(): Path? = listOf(
        Path.of(System.getProperty("user.home"), ".local/bin/c1541"),
        Path.of("/usr/bin/c1541"),
        Path.of("/usr/local/bin/c1541"),
    ).firstOrNull { Files.isExecutable(it) }

    @Test fun `START reads STARTUP and launches chained apps from D64`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")
        val c1541 = c1541()
        assumeTrue(c1541 != null, "c1541 tool not installed")

        val dir = Files.createTempDirectory("wolinc-bootscript-it")
        val stdlib = Path.of("stdlib")

        // MARKER1 writes 0x11, MARKER2 writes 0x22 to the free $FF40 gap.
        fun buildMarker(name: String, addr: Int, value: Int): Path {
            val src = dir.resolve("$name.kt")
            src.writeText(
                """
                package marker.$name
                import wolin.os.*
                var out: ubyte^${addr}
                fun main() {
                    out = ${value}
                    sysExit()
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("$name.prg")
            val rc = runCli(
                listOf(
                    "--os-gui-proc",
                    "-o", prg.toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    src.toString(),
                ),
            )
            assertEquals(0, rc, "failed to compile $name")
            return prg
        }
        val marker2 = buildMarker("hello", 0xff41, 0x22)
        val marker3 = buildMarker("launcher", 0xff42, 0x33)

        // Build the real TIMESYNC utility (probes X?/T-RI on channel 15, exits).
        val timesyncPrg = dir.resolve("timesync.prg")
        val tsRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", timesyncPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                Path.of("examples/gui_os/app_timesync.kt").toString(),
            ),
        )
        assertEquals(0, tsRc, "failed to compile app_timesync")

        // Build the real START runner.
        val startPrg = dir.resolve("start.prg")
        val startRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", startPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                Path.of("examples/gui_os/app_bootrun.kt").toString(),
            ),
        )
        assertEquals(0, startRc, "failed to compile app_bootrun")

        val script = dir.resolve("startup.txt")
        script.writeText(
            "# Wolin OS startup commands\nTIMESYNC\nHELLO\nLAUNCHER\n",
        )

        val d64 = dir.resolve("boot.d64")
        val c1541Proc = ProcessBuilder(
            c1541.toString(),
            "-format", "wolin,01", "d64", d64.toString(),
            "-attach", d64.toString(),
            "-write", startPrg.toString(), "start,p",
            "-write", timesyncPrg.toString(), "timesync,p",
            "-write", marker2.toString(), "hello,p",
            "-write", marker3.toString(), "launcher,p",
            "-write", script.toString(), "startup,s",
        ).redirectErrorStream(true).start()
        val c1541Out = c1541Proc.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, c1541Proc.waitFor(), "c1541 failed:\n$c1541Out")

        val kernelSrc = dir.resolve("boot_kernel.kt")
        kernelSrc.writeText(
            """
            package test.bootscript
            import c64.reu.*
            import wolin.gui.*
            import wolin.os.*

            var report: ubyte[8]^0x0200
            var marker: ubyte[3]^0xff40
            private var fnStart: ubyte[6] = a"START"
            private var pathZero: ubyte[2] = [0, 0]

            private fun loaderTask(arg: uword) {
                guiIecInit()
                guiBootDevice = 8
                osLock()
                swapOut(addrOf(pathZero), udword(0, 0x7F80), 2)
                osUnlock()
                val tid: ubyte = osLoadGuiProcessFromIec(8, addrOf(fnStart), 5, 2)
                report[0] = tid
                osSleep(150)
                report[1] = marker[0]
                report[2] = marker[1]
                report[3] = marker[2]
                report[4] = 0xaa
                while (true) {
                    osSleep(10)
                }
            }

            fun main() {
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    osSpawn(loaderTask, 0, 2)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val kernelPrg = dir.resolve("boot_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-bootscript-ir")
        try {
            val inputs = listOf(
                stdlib.resolve("c64/cia.kt"),
                stdlib.resolve("c64/vic.kt"),
                stdlib.resolve("c64/sid.kt"),
                stdlib.resolve("c64/reu.kt"),
                stdlib.resolve("c64/ultimate.kt"),
                stdlib.resolve("wolin/os/kernel.kt"),
                stdlib.resolve("wolin/os/sync.kt"),
                stdlib.resolve("wolin/os/mailbox.kt"),
                stdlib.resolve("wolin/os/loader.kt"),
                stdlib.resolve("wolin/os/syscall_impl.kt"),
                stdlib.resolve("wolin/os/syscalls.kt"),
                stdlib.resolve("wolin/gui/vic_bank3.kt"),
                stdlib.resolve("wolin/gui/cursor_sprites.kt"),
                stdlib.resolve("wolin/gui/syscalls.kt"),
                stdlib.resolve("wolin/gui/events.kt"),
                stdlib.resolve("wolin/gui/input_driver.kt"),
                stdlib.resolve("wolin/gui/syscall_impl.kt"),
                stdlib.resolve("wolin/gui/iec_io.kt"),
                kernelSrc,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = kernelPrg,
                sdk = sdk,
                workDir = workDir,
                rustArchives = listOf(archive),
                rustMap = rustMap,
                osGuiKernel = true,
            )
            assertTrue(linked != null && linked.isNotEmpty(), "failed to compile boot script kernel")

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x0207,
                12_000L,
                listOf(
                    "-autostartprgmode", "1",
                    "-drive8type", "1541",
                    "-drive8truedrive",
                    "-8", d64.toString(),
                    "-reu", "-reusize", "512",
                ),
            ).map { it.toInt() and 0xff }
            assertTrue(mem[0] != 0xff && mem[0] > 0, "START should load and spawn; report=$mem")
            assertEquals(0xff, mem[1], "TIMESYNC must not write marker; report=$mem")
            assertEquals(0x22, mem[2], "HELLO after TIMESYNC did not run; report=$mem")
            assertEquals(0x33, mem[3], "LAUNCHER after HELLO did not run; report=$mem")
            assertEquals(0xaa, mem[4], "kernel completion sentinel missing; report=$mem")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
