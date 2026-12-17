package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 2 integration test on the microkernel + gui_server.wproc (Bank 5) +
 * user app (Bank 6) architecture: resident 864-byte proportional/mono font,
 * sysGuiMeasureText, 2D draw-command batch engine, overlapping 8x8 colored
 * windows backed by 16 KiB REU surfaces (Banks 2..4), and zero-copy REU span
 * compositing with instant background window re-reveal on drag.
 */
class GuiPhase2RunTest {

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
                stdlib.resolve("wolin/gui/font_data.kt").toString(),
                stdlib.resolve("wolin/gui/font_render.kt").toString(),
                stdlib.resolve("wolin/gui/surface.kt").toString(),
                stdlib.resolve("wolin/gui/draw2d.kt").toString(),
                stdlib.resolve("wolin/gui/compositor.kt").toString(),
                stdlib.resolve("wolin/gui/menubar.kt").toString(),
                stdlib.resolve("wolin/gui/window_manager.kt").toString(),
                srvSrc.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile gui_server.wproc")
        val bytes = srvPrg.readBytes()
        return bytes.copyOfRange(2, bytes.size)
    }

    @Test fun `microkernel + gui_server wproc renders proportional font, overlapping colored windows, and REU re-reveal in VICE`() {
        val dir = Files.createTempDirectory("wolinc-gui-phase2-it")
        val stdlib = Path.of("stdlib")

        // 1. Build gui_server.wproc -> Bank 5 ($6000)
        val srvPayload = buildGuiServer(dir, stdlib)

        // 2. Build win_a.wproc -> Bank 6 ($6000)
        val procSrc = dir.resolve("win_a.kt")
        procSrc.writeText(
            """
            package app.win_a
            import wolin.gui.*
            import wolin.os.*

            var aout: ubyte[16]^0x0210

            fun main() {
                // Measure "Hi!" (0x48, 0x69, 0x21) in NORMAL, BOLD, and MONO styles.
                guiSysBatchBuf[0] = 0x48
                guiSysBatchBuf[1] = 0x69
                guiSysBatchBuf[2] = 0x21
                val wNorm: uword = sysGuiMeasureText(3, FontStyle.NORMAL)
                val wBold: uword = sysGuiMeasureText(3, FontStyle.BOLD)
                val wMono: uword = sysGuiMeasureText(3, FontStyle.MONO)
                aout[0] = wNorm.lo // 6 + 2 + 2 = 10
                aout[1] = wBold.lo // 7 + 3 + 3 = 13
                aout[2] = wMono.lo // 3 * 6 = 18

                // Create Window A at col=2, row=2, wCols=12, hRows=8, WHITE on BLUE (0x16).
                guiSysBatchBuf[0] = 2
                guiSysBatchBuf[1] = 2
                guiSysBatchBuf[2] = 12
                guiSysBatchBuf[3] = 8
                guiSysBatchBuf[4] = 0x16
                guiSysBatchBuf[5] = 0x03
                guiSysBatchBuf[6] = 4
                guiSysBatchBuf[7] = 0x57
                guiSysBatchBuf[8] = 0x69
                guiSysBatchBuf[9] = 0x6e
                guiSysBatchBuf[10] = 0x41
                val wid: ubyte = sysGuiCreateWindow(0, GuiWinFlag.CHROME)
                aout[3] = wid

                // Draw batch: CLEAR(0x16), FILL_RECT(0,0,8,8), DRAW_TEXT(8,0,"Hi!"), SET_CELL_COLOR(4,2,2,2,0x72)
                var p: uword = 0
                guiSysBatchBuf[p] = GuiDrawOp.CLEAR; p++
                guiSysBatchBuf[p] = 0x16; p++

                guiSysBatchBuf[p] = GuiDrawOp.FILL_RECT; p++
                guiSysBatchBuf[p] = 0; p++; guiSysBatchBuf[p] = 0; p++
                guiSysBatchBuf[p] = 0; p++
                guiSysBatchBuf[p] = 8; p++; guiSysBatchBuf[p] = 0; p++
                guiSysBatchBuf[p] = 8; p++
                guiSysBatchBuf[p] = GuiDrawMode.SET; p++

                guiSysBatchBuf[p] = GuiDrawOp.DRAW_TEXT; p++
                guiSysBatchBuf[p] = 8; p++; guiSysBatchBuf[p] = 0; p++
                guiSysBatchBuf[p] = 0; p++
                guiSysBatchBuf[p] = FontStyle.NORMAL; p++
                guiSysBatchBuf[p] = 3; p++
                guiSysBatchBuf[p] = 0x48; p++
                guiSysBatchBuf[p] = 0x69; p++
                guiSysBatchBuf[p] = 0x21; p++

                guiSysBatchBuf[p] = GuiDrawOp.SET_CELL_COLOR; p++
                guiSysBatchBuf[p] = 4; p++
                guiSysBatchBuf[p] = 2; p++
                guiSysBatchBuf[p] = 2; p++
                guiSysBatchBuf[p] = 2; p++
                guiSysBatchBuf[p] = 0x72; p++

                val ok: bool = sysGuiDraw(wid, p)
                aout[4] = if (ok) 1 else 0

                // Signal supervisor, then sleep forever (Window A is NEVER woken on reveal!).
                sysSend(4, uword(0, wid))
                var ev: GuiEvent
                guiWaitEvent(ev, 0)
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val procPrg = dir.resolve("win_a.prg")
        val procRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", procPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc, "failed to compile win_a.wproc")
        val procPayload = procPrg.readBytes().copyOfRange(2, procPrg.readBytes().size)

        val reuImage = ByteArray(1024 * 1024)
        srvPayload.copyInto(reuImage, destinationOffset = (5 shl 16) + 0x6000)
        procPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        val reuFile = dir.resolve("gui_p2_reu.bin")
        reuFile.writeBytes(reuImage)

        // 3. Build resident microkernel (--os-gui-kernel, $0801-$5FFF)
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_phase2
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun inject(type: ubyte, x: uword, y: ubyte, param: uword) {
                var ev: GuiEvent
                ev.type = type
                ev.winId = 0
                ev.x = x
                ev.y = y
                ev.mods = param.lo
                ev.param = param
                guiInputInjectEvent(ev)
                osSleep(2)
            }

            fun supervisor(arg: uword) {
                var msg: uword = 0
                if (sysRecv(4, msg)) {
                    // Create overlapping Window B at col=5, row=3, wCols=10, hRows=6, BLACK on YELLOW (0x07).
                    guiSysBatchBuf[0] = 5
                    guiSysBatchBuf[1] = 3
                    guiSysBatchBuf[2] = 10
                    guiSysBatchBuf[3] = 6
                    guiSysBatchBuf[4] = 0x07
                    guiSysBatchBuf[5] = 0x0f
                    guiSysBatchBuf[6] = 4
                    guiSysBatchBuf[7] = 0x57
                    guiSysBatchBuf[8] = 0x69
                    guiSysBatchBuf[9] = 0x6e
                    guiSysBatchBuf[10] = 0x42
                    val winB: ubyte = sysGuiCreateWindow(0, GuiWinFlag.CHROME)

                    // Draw a 16x16 box in Window B client area.
                    var p: uword = 0
                    guiSysBatchBuf[p] = GuiDrawOp.DRAW_BOX; p++
                    guiSysBatchBuf[p] = 0; p++; guiSysBatchBuf[p] = 0; p++
                    guiSysBatchBuf[p] = 0; p++
                    guiSysBatchBuf[p] = 16; p++; guiSysBatchBuf[p] = 0; p++
                    guiSysBatchBuf[p] = 16; p++
                    guiSysBatchBuf[p] = GuiBoxStyle.SINGLE; p++
                    sysGuiDraw(winB, p)

                    // Snapshot live VIC Bank 3 while Window B overlaps Window A:
                    kout[0] = guiScreen[guiCellOffset(0, 0)]             // 0x01 menu bar
                    kout[1] = guiBitmap[guiBitmapCellOffset(0, 0) + 7]   // 0xFF menu divider
                    kout[2] = guiBitmap[guiBitmapCellOffset(0, 1)]       // 0x55 desktop dither even
                    kout[3] = guiBitmap[guiBitmapCellOffset(0, 1) + 1]   // 0xAA desktop dither odd
                    kout[4] = guiScreen[guiCellOffset(2, 3)]             // 0x16 WinA color
                    kout[5] = guiBitmap[guiBitmapCellOffset(2, 3)]       // 0xFF WinA FILL_RECT
                    kout[6] = guiBitmap[guiBitmapCellOffset(3, 3)]       // 0x8A WinA "Hi" kerning
                    kout[7] = guiScreen[guiCellOffset(6, 5)]             // 0x07 WinB covering WinA

                    // Drag Window B from (col=5,row=3) to (col=20,row=10) via title bar!
                    // Click at col=7 (x=58), row=3 (y=26), drag to col=22 (x=178), row=10 (y=82).
                    inject(GuiEventType.MOUSE_DOWN, 58, 26, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_MOVE, 178, 82, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_UP, 178, 82, uword(0, GuiMod.LMB))

                    // Verify REU re-reveal of Window A (while WinA stayed asleep!) and new Window B pos!
                    kout[8] = guiScreen[guiCellOffset(6, 5)]             // 0x72 WinA YELLOW on RED!
                    kout[9] = guiScreen[guiCellOffset(20, 11)]           // 0x07 WinB new client origin
                    kout[10] = guiBitmap[guiBitmapCellOffset(20, 11)]    // 0xFF WinB box top edge
                    kout[11] = guiBitmap[guiBitmapCellOffset(14, 8)]     // 0x55 desktop restored
                    kout[15] = 0x99
                }
                while (true) {
                    osYield()
                }
            }

            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank() // Bank 5
                    if (srvBank == 5) {
                        osLoadProcessFromReu(srvBank, 5)
                    }
                    val appBank: ubyte = osAllocProcBank() // Bank 6
                    if (appBank == 6) {
                        osLoadProcessFromReu(appBank, 2)
                    }
                    osSpawn(supervisor, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_p2_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-p2-ir")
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
                kernelSrc,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = kernelPrg,
                sdk = sdk,
                workDir = workDir,
                osGuiKernel = true,
            ) ?: error("wolinc failed to compile Phase 2 microkernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x021F,
                4_000L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(10, dump[16 + 0], "measure 'Hi!' NORMAL == 10; dump=$dump")
            assertEquals(13, dump[16 + 1], "measure 'Hi!' BOLD == 13; dump=$dump")
            assertEquals(18, dump[16 + 2], "measure 'Hi!' MONO == 18; dump=$dump")
            assertEquals(0, dump[16 + 3], "Window A wid == 0")
            assertEquals(1, dump[16 + 4], "sysGuiDraw returned true")

            assertEquals(0x99, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x01, dump[0], "menu bar color == BLACK on WHITE (0x01)")
            assertEquals(0xff, dump[1], "menu bar bottom divider == 0xFF")
            assertEquals(0x55, dump[2], "desktop dither even == 0x55")
            assertEquals(0xaa, dump[3], "desktop dither odd == 0xAA")
            assertEquals(0x16, dump[4], "Window A uncovered cell color == WHITE on BLUE (0x16)")
            assertEquals(0xff, dump[5], "Window A FILL_RECT bitmap == 0xFF")
            assertEquals(0x8a, dump[6], "Window A 'Hi' top scanline == 0x8A (proportional kerning!)")
            assertEquals(0x07, dump[7], "overlapped cell (6,5) shows Window B color (0x07)")
            assertEquals(0x72, dump[8], "after live drag, cell (6,5) re-reveals Window A (0x72) from REU!")
            assertEquals(0x07, dump[9], "Window B new origin (20,11) color == 0x07")
            assertEquals(0xff, dump[10], "Window B new origin (20,11) box top edge == 0xFF")
            assertEquals(0x55, dump[11], "old Window B footprint reverts to desktop dither 0x55")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
