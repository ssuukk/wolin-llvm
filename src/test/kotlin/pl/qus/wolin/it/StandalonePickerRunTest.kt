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
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end test of the standalone picker IPC path:
 * parent app -> filePickRun -> launches PICKER from D64 -> PICKER reads the
 * Bank 0 request, publishes a result, exits -> parent consumes the result.
 */
class StandalonePickerRunTest {

    private fun c1541(): Path? = listOf(
        Path.of(System.getProperty("user.home"), ".local/bin/c1541"),
        Path.of("/usr/bin/c1541"),
        Path.of("/usr/local/bin/c1541"),
    ).firstOrNull { Files.isExecutable(it) }

    @Test fun `filePickRun launches picker app and receives the published result`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")
        val c1541 = c1541()
        assumeTrue(c1541 != null, "c1541 tool not installed")

        val dir = Files.createTempDirectory("wolinc-picker-ipc-it")
        val stdlib = Path.of("stdlib")
        try {
            val parentSrc = dir.resolve("picker_parent.kt")
            parentSrc.writeText(
                """
                package test.picker_parent
                import wolin.gui.*
                import wolin.os.*

                var out: ubyte[32]^0x0210
                private var initName: ubyte[16] = a"INIT.TXT"
                private var picked: ubyte[48]

                fun main() {
                    val res: ubyte = filePickRun(FILE_REQ_SAVE, 8, initName, 8, 8, picked, 40)
                    out[0] = res
                    out[1] = filePickLastDevice
                    out[2] = filePickLastLen
                    out[3] = picked[0]
                    out[4] = picked[1]
                    out[5] = picked[2]
                    sysSend(5, uword(0, 0x55))
                    sysExit()
                    while (true) {}
                }
                """.trimIndent(),
            )
            val pickerSrc = dir.resolve("picker_stub.kt")
            pickerSrc.writeText(
                """
                package test.picker_stub
                import wolin.gui.*
                import wolin.os.*

                private var picked: ubyte[16] = a"PICKED.TXT"

                fun main() {
                    var block: ubyte[64]
                    val e: ubyte = filePickLoadBlock(FILE_PICK_BLOCK_REQ, block, 64)
                    if (e == 0 && block[0] == 0x46 && block[1] == 0x50 &&
                        block[2] == FILE_REQ_SAVE && block[3] == 8) {
                        filePickPublishResult(FILE_REQ_ACCEPT, 9, picked, 10)
                    } else {
                        filePickPublishResult(FILE_REQ_CANCEL, 8, picked, 0)
                    }
                    sysExit()
                    while (true) {}
                }
                """.trimIndent(),
            )

            fun compileApp(src: Path, out: Path): Int = runCli(
                listOf(
                    "--os-gui-proc",
                    "-o", out.toString(),
                    stdlib.resolve("c64/reu.kt").toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/file_pick.kt").toString(),
                    stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                    stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                    src.toString(),
                ),
            )
            val parentPrg = dir.resolve("parapp.prg")
            val pickerPrg = dir.resolve("picker.prg")
            assertEquals(0, compileApp(parentSrc, parentPrg), "failed to compile parent test app")
            assertEquals(0, compileApp(pickerSrc, pickerPrg), "failed to compile picker stub")

            val d64 = dir.resolve("picker.d64")
            val c1541Proc = ProcessBuilder(
                c1541.toString(),
                "-format", "picker,01", "d64", d64.toString(),
                "-attach", d64.toString(),
                "-write", parentPrg.toAbsolutePath().toString(), "parapp,p",
                "-write", pickerPrg.toAbsolutePath().toString(), "picker,p",
            ).redirectErrorStream(true).start()
            val c1541Out = c1541Proc.inputStream.readBytes().toString(Charsets.UTF_8)
            assertEquals(0, c1541Proc.waitFor(), "c1541 failed:\n$c1541Out")

            val kernelSrc = dir.resolve("picker_kernel.kt")
            kernelSrc.writeText(
                """
                package test.picker_ipc
                import c64.reu.*
                import wolin.gui.*
                import wolin.os.*

                var report: ubyte[8]^0x0200
                private var fnParent: ubyte[8] = a"PARAPP"
                private var zeroByte: ubyte

                private fun loaderTask(arg: uword) {
                    guiIecInit()
                    // Disk boot: empty boot path -> relative PICKER lookup on device 8.
                    swapOut(addrOf(zeroByte), udword(0, 0x7f80), 1)
                    val tid: ubyte = osLoadGuiProcessFromIec(8, addrOf(fnParent), 6, 2)
                    report[0] = tid
                    if (tid != TASK_NONE) {
                        var m: uword = 0
                        if (sysRecv(5, m)) report[1] = m.lo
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

            val kernelPrg = dir.resolve("picker_kernel.prg").toAbsolutePath()
            val sdk = SdkLocator.locate(
                explicit = null,
                env = System.getenv(),
                globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
            )
            val workDir = Files.createTempDirectory("wolinc-picker-ipc-ir")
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
                assertTrue(linked != null && linked.isNotEmpty(), "failed to compile picker IPC kernel")

                val mem = ViceRunner().run(
                    kernelPrg,
                    0x0200,
                    0x023f,
                    20_000L,
                    listOf(
                        "-autostartprgmode", "1",
                        "-drive8type", "1541",
                        "-drive8truedrive",
                        "-8", d64.toString(),
                        "-reu", "-reusize", "512",
                    ),
                ).map { it.toInt() and 0xff }.toIntArray()

                val dump = mem.toList()
                assertEquals(0xaa, mem[2], "kernel completion sentinel missing; dump=$dump")
                assertEquals(0x55, mem[1], "parent app did not finish; dump=$dump")
                assertTrue(mem[0] != 0xff && mem[0] > 0, "parent app did not spawn; dump=$dump")
                assertEquals(2, mem[0x10], "filePickRun should return FILE_REQ_ACCEPT; dump=$dump")
                assertEquals(9, mem[0x11], "result device should be 9; dump=$dump")
                assertEquals(10, mem[0x12], "result name length should be 10; dump=$dump")
                assertEquals('P'.code, mem[0x13], "result name byte 0; dump=$dump")
                assertEquals('I'.code, mem[0x14], "result name byte 1; dump=$dump")
                assertEquals('C'.code, mem[0x15], "result name byte 2; dump=$dump")
            } finally {
                workDir.toFile().deleteRecursively()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
