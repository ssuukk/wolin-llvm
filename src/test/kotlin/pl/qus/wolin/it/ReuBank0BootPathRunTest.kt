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
 * End-to-end guard for REU Bank 0 persistence:
 * BOOT stores the resolved boot URL at Bank 0:$7F80, then SYSFONT, KEYMAP_US
 * and M1351 are loaded into the rest of Bank 0. Loading those bytes must not
 * overwrite the boot path, and the kernel's guiIecOpBootPath syscall must
 * return the original URL byte-for-byte.
 */
class ReuBank0BootPathRunTest {

    private fun c1541(): Path? = listOf(
        Path.of(System.getProperty("user.home"), ".local/bin/c1541"),
        Path.of("/usr/bin/c1541"),
        Path.of("/usr/local/bin/c1541"),
    ).firstOrNull { Files.isExecutable(it) }

    @Test fun `boot URL survives loading SYSFONT KEYMAP_US and M1351 into REU Bank 0`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")
        val c1541 = c1541()
        assumeTrue(c1541 != null, "c1541 tool not installed")

        val dir = Files.createTempDirectory("wolinc-reu-bank0-it")
        val stdlib = Path.of("stdlib")
        val bootUrl = "https://amaimon.meatloaf.cc/"
        val bootUrlBytes = bootUrl.toByteArray(Charsets.US_ASCII)
        val expectedBootUrl = bootUrlBytes.map { it.toInt() and 0xff }.toIntArray()
        try {
            // Small GUI app that asks the kernel for the boot path and copies it
            // to shared page-2 output at $0210.
            val appSrc = dir.resolve("bootpath_app.kt")
            appSrc.writeText(
                """
                package test.reu_boot_path_app
                import wolin.gui.*
                import wolin.os.*

                var out: ubyte[64]^0x0210
                var batch: ubyte[96]^0x0300

                fun main() {
                    val n: ubyte = guiIecOpBootPath(0)
                    out[0] = n
                    var i: ubyte = 0
                    while (i < n && i < 60) {
                        out[1 + i] = batch[i]
                        i++
                    }
                    out[63] = 0x55
                    sysSend(7, uword(0, 0x55))
                    sysExit()
                    while (true) {}
                }
                """.trimIndent(),
            )
            val appPrg = dir.resolve("pathapp.prg")
            val appRc = runCli(
                listOf(
                    "--os-gui-proc",
                    "-o", appPrg.toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    appSrc.toString(),
                ),
            )
            assertEquals(0, appRc, "failed to compile boot-path test app")

            val mousePrg = Path.of("examples/gui_os/drv_1351.prg").readBytes()
            val mousePayload = dir.resolve("m1351.bin")
            mousePayload.writeBytes(mousePrg.copyOfRange(2, mousePrg.size))

            val d64 = dir.resolve("bank0.d64")
            val c1541Proc = ProcessBuilder(
                c1541.toString(),
                "-format", "wolin,01", "d64", d64.toString(),
                "-attach", d64.toString(),
                "-write", Path.of("examples/gui_os/sysfont.bin").toAbsolutePath().toString(), "sysfont,s",
                "-write", Path.of("examples/gui_os/keymap_us.bin").toAbsolutePath().toString(), "keymap_us,s",
                "-write", mousePayload.toAbsolutePath().toString(), "m1351,s",
                "-write", appPrg.toAbsolutePath().toString(), "pathapp,p",
            ).redirectErrorStream(true).start()
            val c1541Out = c1541Proc.inputStream.readBytes().toString(Charsets.UTF_8)
            assertEquals(0, c1541Proc.waitFor(), "c1541 failed:\n$c1541Out")

            val kernelSrc = dir.resolve("bootpath_kernel.kt")
            kernelSrc.writeText(
                """
                package test.reu_boot_path
                import c64.reu.*
                import wolin.gui.*
                import wolin.os.*

                var report: ubyte[16]^0x0200
                private var bootPath: ubyte[96] = a"$bootUrl"
                private var fnFont: ubyte[12] = a"SYSFONT,S,R"
                private var fnKeymap: ubyte[15] = a"KEYMAP_US,S,R"
                private var fnMouse: ubyte[11] = a"M1351,S,R"
                private var fnApp: ubyte[8] = a"PATHAPP"

                private fun loadAsset(nameAddr: uword, nameLen: ubyte, reuOff: uword): ubyte {
                    val openErr: ubyte = guiIecOpen(8, 2, nameAddr, nameLen)
                    if (openErr != 0) return 1
                    var dst: uword = reuOff
                    var result: ubyte = 0
                    while (true) {
                        val got: uword = guiIecRead(8, 2, 0x6000, 64)
                        if (guiIecLastError != 0) {
                            result = 2
                            break
                        }
                        if (got == 0) break
                        swapOut(0x6000, udword(0, dst), got)
                        dst = dst + got
                        if (guiIecLastEof()) break
                    }
                    guiIecClose(8, 2)
                    return result
                }

                private fun loaderTask(arg: uword) {
                    guiIecInit()
                    // BOOT stores the PWD result at Bank 0:$7F80 before loading assets.
                    swapOut(addrOf(bootPath), udword(0, 0x7f80), 96)
                    report[4] = loadAsset(addrOf(fnFont), 11, 0x8000)
                    report[5] = loadAsset(addrOf(fnKeymap), 13, 0x9a00)
                    report[6] = loadAsset(addrOf(fnMouse), 9, 0x9d00)

                    val tid: ubyte = osLoadGuiProcessFromIec(8, addrOf(fnApp), 7, 2)
                    report[0] = tid
                    report[7] = guiIecLastError
                    report[8] = osLoadLastError
                    if (tid != TASK_NONE) {
                        var m: uword = 0
                        if (sysRecv(7, m)) {
                            report[1] = m.lo
                        }
                    }
                    report[2] = 0xaa
                    while (true) {
                        osSleep(10)
                    }
                }

                fun main() {
                    if (osInit(useKernalIrq = false)) {
                        osSpawn(loaderTask, 0, 2)
                        osStart()
                    }
                    while (true) {}
                }
                """.trimIndent(),
            )

            val kernelPrg = dir.resolve("bootpath_kernel.prg").toAbsolutePath()
            val sdk = SdkLocator.locate(
                explicit = null,
                env = System.getenv(),
                globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
            )
            val workDir = Files.createTempDirectory("wolinc-reu-bank0-ir")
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
                assertTrue(linked != null && linked.isNotEmpty(), "failed to compile REU Bank 0 test kernel")

                val mem = ViceRunner().run(
                    kernelPrg,
                    0x0200,
                    0x024f,
                    25_000L,
                    listOf(
                        "-autostartprgmode", "1",
                        "-drive8type", "1541",
                        "-drive8truedrive",
                        "-8", d64.toString(),
                        "-reu", "-reusize", "512",
                    ),
                ).map { it.toInt() and 0xff }.toIntArray()

                assertEquals(0, mem[4], "loading SYSFONT failed; report=${mem.take(9)}")
                assertEquals(0, mem[5], "loading KEYMAP_US failed; report=${mem.take(9)}")
                assertEquals(0, mem[6], "loading M1351 failed; report=${mem.take(9)}")
                assertTrue(mem[0] != 0xff && mem[0] > 0, "PATHAPP should load and spawn; report=${mem.take(9)}")
                assertEquals(0x55, mem[1], "PATHAPP should finish and signal mailbox 7; report=${mem.take(9)}")
                assertEquals(0xaa, mem[2], "kernel completion sentinel missing; report=${mem.take(9)}")

                val appOut = 0x10
                assertEquals(bootUrlBytes.size, mem[appOut], "guiIecOpBootPath returned wrong length")
                assertTrue(
                    mem.copyOfRange(appOut + 1, appOut + 1 + bootUrlBytes.size).contentEquals(expectedBootUrl),
                    "boot path was corrupted after loading SYSFONT/KEYMAP_US/M1351; " +
                        "got=${mem.copyOfRange(appOut + 1, appOut + 1 + bootUrlBytes.size)}",
                )
                assertEquals(0x55, mem[appOut + 63], "PATHAPP output sentinel missing")
            } finally {
                workDir.toFile().deleteRecursively()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
