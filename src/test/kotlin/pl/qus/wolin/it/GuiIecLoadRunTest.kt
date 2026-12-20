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
 * Phase 4 integration test: boots a no-KERNAL (`$01 = $35`) `--os-gui-kernel`
 * linked against `tools/c64-iec-bridge/libc64_iec_bridge.a` (selectively adapted
 * from `c64-nokernal`) with VIC Bank 3 hires + `gui_server.wproc` running,
 * attaches a real `.d64` image on VICE true-drive 1541 device 8, and verifies:
 *   1. `guiIecAnyDevice()` detects device 8 without KERNAL ROM.
 *   2. `guiIecReadStatus(8, ...)` reads the 1541 channel 15 status string.
 *   3. `guiIecOpen`/`guiIecRead`/`guiIecClose` reads a SEQ file (`HELLO.TXT`) with EOI.
 *   4. `osLoadGuiProcessFromIec(8, "DISKAPP", ...)` streams a standalone
 *      `--os-gui-proc` `.wproc` off the `.d64` straight into REU Bank 6 and
 *      spawns it; the loaded app creates a GUI window and draws to VIC Bank 3.
 *   5. CPU port `$01` stays `$35` throughout (zero KERNAL ROM usage).
 */
class GuiIecLoadRunTest {

    private fun locateC1541(): Path? {
        val candidates = listOf(
            Path.of(System.getProperty("user.home"), ".local/bin/c1541"),
            Path.of("/usr/bin/c1541"),
            Path.of("/usr/local/bin/c1541"),
        )
        return candidates.firstOrNull { Files.isExecutable(it) }
    }

    private fun buildGuiServer(dir: Path, stdlib: Path): ByteArray {
        val srvSrc = dir.resolve("gui_server.kt")
        srvSrc.writeText(
            """
            package wolin.gui.server_app
            import wolin.gui.*

            fun main() {
                guiServerRun()
            }
            """.trimIndent(),
        )
        val srvPrg = dir.resolve("gui_server.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", srvPrg.toString(),
                stdlib.resolve("c64/cia.kt").toString(),
                stdlib.resolve("c64/vic.kt").toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/vic_bank3.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/font_reu.kt").toString(),
                stdlib.resolve("wolin/gui/font_render.kt").toString(),
                stdlib.resolve("wolin/gui/surface.kt").toString(),
                stdlib.resolve("wolin/gui/draw2d.kt").toString(),
                stdlib.resolve("wolin/gui/compositor.kt").toString(),
                stdlib.resolve("wolin/gui/desktop.kt").toString(),
                stdlib.resolve("wolin/gui/menubar.kt").toString(),
                stdlib.resolve("wolin/gui/window_manager.kt").toString(),
                srvSrc.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile gui_server.wproc")
        val bytes = srvPrg.readBytes()
        return bytes.copyOfRange(2, bytes.size)
    }

    @Test fun `no-KERNAL IEC reads file and loads wproc from real D64 disk in VICE`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")
        val c1541 = locateC1541()
        assumeTrue(c1541 != null, "c1541 tool not installed")

        val dir = Files.createTempDirectory("wolinc-gui-iec-it")
        val stdlib = Path.of("stdlib")

        // 1. Build gui_server.wproc and pack into REU Bank 5 (Bank 6 left empty for disk load!).
        val srvPayload = buildGuiServer(dir, stdlib)
        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        srvPayload.copyInto(reuImage, destinationOffset = (5 shl 16) + 0x6000)
        val reuFile = dir.resolve("gui_p4_reu.bin")
        reuFile.writeBytes(reuImage)

        // 2. Build a standalone --os-gui-proc app that will live ONLY on the .d64 disk!
        val appSrc = dir.resolve("diskapp.kt")
        appSrc.writeText(
            """
            package app.diskapp
            import wolin.gui.*
            import wolin.os.*

            var aout: ubyte[16]^0x0220

            fun main() {
                // Create window at col=6, row=4, wCols=12, hRows=6, WHITE on BLUE (0x16)
                guiSysBatchBuf[0] = 6
                guiSysBatchBuf[1] = 4
                guiSysBatchBuf[2] = 12
                guiSysBatchBuf[3] = 6
                guiSysBatchBuf[4] = 0x16
                guiSysBatchBuf[5] = 0x03
                guiSysBatchBuf[6] = 4
                guiSysBatchBuf[7] = 0x44 // 'D'
                guiSysBatchBuf[8] = 0x69 // 'i'
                guiSysBatchBuf[9] = 0x73 // 's'
                guiSysBatchBuf[10] = 0x6b // 'k'
                val wid: ubyte = sysGuiCreateWindow(0, GuiWinFlag.CHROME)

                var p: uword = 0
                guiSysBatchBuf[p] = GuiDrawOp.CLEAR; p++
                guiSysBatchBuf[p] = 0x16; p++
                sysGuiDraw(wid, p)

                aout[0] = wid
                aout[1] = 0x5a
                sysSend(5, uword(0, wid))
                while (true) {
                    var ev: GuiEvent
                    guiWaitEvent(ev, 0)
                }
            }
            """.trimIndent(),
        )
        val appPrg = dir.resolve("diskapp.prg")
        val appRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", appPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                appSrc.toString(),
            ),
        )
        assertEquals(0, appRc, "failed to compile diskapp.wproc")

        // 3. Create real .d64 disk image containing HELLO.TXT (SEQ) and DISKAPP (PRG).
        val helloHost = dir.resolve("hello.txt")
        helloHost.writeBytes("WOLIN-IEC!".toByteArray(Charsets.US_ASCII))
        val d64File = dir.resolve("gui_p4.d64")
        val c1541Proc = ProcessBuilder(
            c1541!!.toString(),
            "-format", "wolin,01", "d64", d64File.toString(),
            "-attach", d64File.toString(),
            "-write", helloHost.toString(), "hello.txt,s",
            "-write", appPrg.toString(), "diskapp,p",
        ).redirectErrorStream(true).start()
        val c1541Out = c1541Proc.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, c1541Proc.waitFor(), "c1541 failed:\n$c1541Out")

        // 4. Compile no-KERNAL --os-gui-kernel with c64-iec-bridge archive.
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_iec
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[32]^0x0200
            var cpuPort: ubyte^0x0001

            // PETSCII uppercase strings for 1541 DOS
            private var fnameSeq: ubyte[13] = [
                0x48, 0x45, 0x4c, 0x4c, 0x4f, 0x2e, 0x54, 0x58, 0x54, 0x2c, 0x53, 0x2c, 0x52
            ] // "HELLO.TXT,S,R"
            private var fnameApp: ubyte[7] = [
                0x44, 0x49, 0x53, 0x4b, 0x41, 0x50, 0x50
            ] // "DISKAPP"

            @section(".bss") private var statusBuf: ubyte[32]
            @section(".bss") private var fileBuf: ubyte[16]

            fun loaderTask(arg: uword) {
                guiIecInit()
                // (a) Probe bus presence
                kout[0] = if (guiIecAnyDevice()) 1 else 0

                // (b) Read 1541 channel 15 status (e.g. "73,CBM DOS..." or "00, OK,00,00")
                val stLen: uword = guiIecReadStatus(8, addrOf(statusBuf), 32)
                kout[1] = stLen.lo
                kout[2] = statusBuf[0]
                kout[3] = statusBuf[1]

                // (c) Open & read HELLO.TXT (SEQ) on channel 2
                val openErr: ubyte = guiIecOpen(8, 2, addrOf(fnameSeq), 13)
                kout[4] = openErr
                val fLen: uword = guiIecRead(8, 2, addrOf(fileBuf), 16)
                val fEof: bool = guiIecLastEof()
                guiIecClose(8, 2)
                kout[5] = fLen.lo
                kout[6] = if (fEof) 1 else 0
                // Copy first 10 bytes of HELLO.TXT into kout[16..25]
                var i: ubyte = 0
                while (i < 10) {
                    kout[16 + i] = fileBuf[i]
                    i++
                }

                // (d) Load & spawn DISKAPP (.wproc) straight off .d64 into REU Bank 6!
                val tid: ubyte = osLoadGuiProcessFromIec(8, addrOf(fnameApp), 7, 2)
                kout[7] = tid
                kout[8] = guiIecLastError
                kout[9] = osLoadLastError

                // (e) Wait for DISKAPP to create its window & draw to VIC Bank 3
                var msg: uword = 0
                if (tid != TASK_NONE && sysRecv(5, msg)) {
                    osSleep(2)
                    kout[10] = msg.lo
                    kout[11] = guiScreen[guiCellOffset(6, 6)] // WHITE on BLUE == 0x16 (row 4+2=6)
                    kout[12] = cpuPort                        // must still be $35!
                    kout[15] = 0xaa
                }
                while (true) {
                    osSleep(10)
                }
            }

            fun main() {
                guiInitVideo()
                guiCursorInit()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank() // Bank 5
                    if (srvBank == 5) {
                        osLoadProcessFromReu(srvBank, 5)
                    }
                    osSpawn(loaderTask, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_p4_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-p4-ir")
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
            ) ?: error("wolinc failed to compile Phase 4 IEC microkernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x022F,
                15_000L,
                listOf(
                    "-autostartprgmode", "1",
                    "-drive8type", "1541",
                    "-drive8truedrive",
                    "-8", d64File.toString(),
                    "-reu", "-reusize", "1024", "-reuimage", reuFile.toString(),
                ),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(1, dump[0], "guiIecAnyDevice() should detect 1541 on bus; dump=$dump")
            assertTrue(dump[1] >= 10, "channel 15 status should have >= 10 bytes; dump=$dump")
            assertEquals(0, dump[4], "guiIecOpen(HELLO.TXT) should return OK; dump=$dump")
            assertEquals(10, dump[5], "HELLO.TXT length should be 10; dump=$dump")
            assertEquals(1, dump[6], "HELLO.TXT read should hit EOI; dump=$dump")
            val text = dump.subList(16, 26).map { it.toChar() }.joinToString("")
            assertEquals("WOLIN-IEC!", text, "HELLO.TXT contents mismatch; dump=$dump")
            assertTrue(dump[7] != 0xff && dump[7] > 0, "osLoadGuiProcessFromIec should spawn a valid tid; dump=$dump")
            assertEquals(0, dump[8], "guiIecLastError should be 0; dump=$dump")
            assertEquals(0, dump[9], "osLoadLastError should be 0; dump=$dump")
            assertEquals(0xaa, dump[15], "kernel completion sentinel missing; dump=$dump")
            assertEquals(0, dump[10], "DISKAPP window id should be 0; dump=$dump")
            assertEquals(0x16, dump[11], "live VIC Bank 3 screen cell (6,6) should be 0x16 (WHITE on BLUE); dump=$dump")
            assertEquals(0x35, dump[12], "CPU port $01 must remain $35 (no KERNAL ROM); dump=$dump")
            assertEquals(0x5a, dump[32 + 1], "DISKAPP sentinel $5A missing; dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
