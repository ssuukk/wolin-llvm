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
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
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

    private fun packWprocPayload(payload: ByteArray, reuImage: ByteArray, bank: Int) {
        val flags = payload[3].toInt() and 0xff
        val loadEnd = (payload[6].toInt() and 0xff) or ((payload[7].toInt() and 0xff) shl 8)
        val resLen = loadEnd - 0x6000
        val extLen = if ((flags and 0x10) != 0) {
            (payload[14].toInt() and 0xff) or ((payload[15].toInt() and 0xff) shl 8)
        } else {
            0
        }
        payload.copyInto(reuImage, destinationOffset = (bank shl 16) + 0x6000, startIndex = 0, endIndex = resLen)
        if (extLen > 0) {
            payload.copyInto(reuImage, destinationOffset = (bank shl 16) + 0xC000, startIndex = resLen, endIndex = resLen + extLen)
        }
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
                // Measure "Hi!" (0x48, 0x69, 0x21) and UTF-8 "Łó" (0xC5 0x81 0xC3 0xB3) from REU WFN1 font!
                guiSysBatchBuf[0] = 0x48
                guiSysBatchBuf[1] = 0x69
                guiSysBatchBuf[2] = 0x21
                val wNorm: uword = sysGuiMeasureText(3, FontStyle.NORMAL)
                val wBold: uword = sysGuiMeasureText(3, FontStyle.BOLD)
                val wMono: uword = sysGuiMeasureText(3, FontStyle.MONO)
                // Measure Polish "Łó" (0xC5 0x81 0xC3 0xB3), Greek "Ωμ" (0xCE 0xA9 0xCE 0xBC),
                // and Russian Cyrillic "ДЖ" (0xD0 0x94 0xD0 0x96) from REU WFN1!
                guiSysBatchBuf[0] = 0xc5; guiSysBatchBuf[1] = 0x81
                guiSysBatchBuf[2] = 0xc3; guiSysBatchBuf[3] = 0xb3
                val wUtf8: uword = sysGuiMeasureText(4, FontStyle.NORMAL)
                guiSysBatchBuf[0] = 0xce; guiSysBatchBuf[1] = 0xa9
                guiSysBatchBuf[2] = 0xce; guiSysBatchBuf[3] = 0xbc
                val wGreek: uword = sysGuiMeasureText(4, FontStyle.NORMAL)
                guiSysBatchBuf[0] = 0xd0; guiSysBatchBuf[1] = 0x94
                guiSysBatchBuf[2] = 0xd0; guiSysBatchBuf[3] = 0x96
                val wCyr: uword = sysGuiMeasureText(4, FontStyle.NORMAL)
                aout[0] = wNorm.lo // 6 + 2 + 2 = 10
                aout[1] = wBold.lo // 7 + 3 + 3 = 13
                aout[2] = wMono.lo // 3 * 6 = 18
                aout[5] = wUtf8.lo  // 'Ł'(5) + 'ó'(6) = 11
                aout[6] = wGreek.lo // 'Ω'(6) + 'μ'(6) = 12
                aout[7] = wCyr.lo   // 'Д'(7) + 'Ж'(8) = 15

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
        val sysfont = Path.of("examples/gui_os/sysfont.bin").readBytes()
        sysfont.copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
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
                    // WinA at (col=2,row=2,w=12,h=8) -> client at rows 4..9!
                    // WinB at (col=5,row=3,w=10,h=6) -> title at rows 3..4, client at rows 5..8!
                    kout[0] = guiScreen[guiCellOffset(0, 0)]             // 0x01 menu bar row 0
                    kout[1] = guiScreen[guiCellOffset(0, 1)]             // 0x01 menu bar row 1 (16px!)
                    kout[2] = guiBitmap[guiBitmapCellOffset(0, 2)]       // 0x00 flat cyan desktop row 2
                    kout[3] = guiScreen[guiCellOffset(0, 2)]             // 0x0E BLACK on LIGHT_BLUE desktop
                    kout[4] = guiScreen[guiCellOffset(2, 4)]             // 0x16 WinA client row 0
                    kout[5] = guiBitmap[guiBitmapCellOffset(2, 4)]       // 0xFF WinA FILL_RECT
                    kout[6] = guiBitmap[guiBitmapCellOffset(3, 4)]       // 0x8A WinA "Hi" kerning
                    kout[7] = guiScreen[guiCellOffset(6, 6)]             // 0x07 WinB covering WinA
                    // Right drop shadow of WinB at col=15, row=5: leftmost 2px = 0xC0!
                    kout[12] = guiBitmap[guiBitmapCellOffset(15, 5)]     // 0xC0 drop shadow right of WinB!
                    // Bottom drop shadow of WinB at col=7, row=9: top scanline = 0xFF!
                    kout[13] = guiBitmap[guiBitmapCellOffset(7, 9)]      // 0xFF (Wait: WinA is at row 9 col 7! Use col 14, row 9!)

                    // Drag Window B from (col=5,row=3) to (col=20,row=10) via title bar!
                    // Click at col=7 (x=58), row=3 (y=26), drag to col=22 (x=178), row=10 (y=82).
                    inject(GuiEventType.MOUSE_DOWN, 58, 26, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_MOVE, 178, 82, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_UP, 178, 82, uword(0, GuiMod.LMB))

                    // Verify REU re-reveal of Window A (while WinA stayed asleep!) and new Window B pos!
                    // WinA SET_CELL_COLOR(4,2,2,2,0x72) -> screen col 6..7, row 6..7!
                    kout[8] = guiScreen[guiCellOffset(6, 6)]             // 0x72 WinA YELLOW on RED!
                    kout[9] = guiScreen[guiCellOffset(20, 12)]           // 0x07 WinB new client origin (row 10+2=12)
                    kout[10] = guiBitmap[guiBitmapCellOffset(20, 12)]    // 0xFF WinB box top edge
                    kout[11] = guiBitmap[guiBitmapCellOffset(15, 5)]     // 0x00 old WinB drop shadow erased!
                    kout[13] = guiBitmap[guiBitmapCellOffset(22, 16)]    // 0xFF new WinB bottom drop shadow (row 10+6=16)!
                    kout[14] = guiBitmap[guiBitmapCellOffset(30, 12)]    // 0xC0 new WinB right drop shadow (col 20+10=30)!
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
            assertEquals(11, dump[16 + 5], "measure UTF-8 Polish 'Łó' from REU WFN1 == 11; dump=$dump")
            assertEquals(12, dump[16 + 6], "measure UTF-8 Greek 'Ωμ' from REU WFN1 == 12; dump=$dump")
            assertEquals(15, dump[16 + 7], "measure UTF-8 Cyrillic 'ДЖ' from REU WFN1 == 15; dump=$dump")

            assertEquals(0x99, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x01, dump[0], "menu bar row 0 color == BLACK on WHITE (0x01)")
            assertEquals(0x01, dump[1], "menu bar row 1 color == BLACK on WHITE (0x01, 16px bar)")
            assertEquals(0x00, dump[2], "flat cyan desktop bitmap == 0x00")
            assertEquals(0x0e, dump[3], "flat Workbench-blue desktop color == BLACK on LIGHT_BLUE (0x0E)")
            assertEquals(0x16, dump[4], "Window A uncovered client cell color == WHITE on BLUE (0x16)")
            assertEquals(0xff, dump[5], "Window A FILL_RECT bitmap == 0xFF")
            assertEquals(0x8a, dump[6], "Window A 'Hi' top scanline == 0x8A (proportional kerning!)")
            assertEquals(0x07, dump[7], "overlapped cell (6,6) shows Window B color (0x07)")
            assertEquals(0x72, dump[8], "after live drag, cell (6,6) re-reveals Window A (0x72) from REU!")
            assertEquals(0x07, dump[9], "Window B new client origin (20,12) color == 0x07")
            assertEquals(0xff, dump[10], "Window B new client origin (20,12) box top edge == 0xFF")
            assertEquals(0x00, dump[11], "old Window B drop shadow at (15,5) erased to 0x00")
            assertEquals(0xc0, dump[12], "Window B right drop shadow at (15,5) == 0xC0")
            assertEquals(0xff, dump[13], "Window B new bottom drop shadow at (22,16) == 0xFF")
            assertEquals(0xc0, dump[14], "Window B new right drop shadow at (30,12) == 0xC0")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `CIA1 keyboard decoder and proportional font cover full printable ASCII including underscore and JSON braces`() {
        val dir = Files.createTempDirectory("wolinc-gui-ascii-it")
        val stdlib = Path.of("stdlib")

        val src = dir.resolve("ascii_check.kt")
        src.writeText(
            """
            package demo.gui_ascii
            import wolin.gui.*

            var out: ubyte[32]^0x0200
            var rowBuf: ubyte[64]
            var seen: ubyte[96]

            fun main() {
                guiInputProbeKeymap()
                // 1. Verify specific C64 -> ASCII mappings (left-arrow = '_', braces, tilde, backtick).
                out[0] = guiKbdDecode(57, 0).lo              // left-arrow -> '_' (0x5F)
                out[1] = guiKbdDecode(57, GuiMod.SHIFT).lo   // Shift+left-arrow -> '~' (0x7E)
                out[2] = guiKbdDecode(57, GuiMod.CBM).lo     // C=+left-arrow -> '`' (0x60)
                out[3] = guiKbdDecode(45, GuiMod.CBM).lo     // C=+: -> '{' (0x7B)
                out[4] = guiKbdDecode(50, GuiMod.CBM).lo     // C=+; -> '}' (0x7D)
                out[5] = guiKbdDecode(46, GuiMod.SHIFT).lo   // Shift+@ -> '{' (0x7B)
                out[6] = guiKbdDecode(49, GuiMod.SHIFT).lo   // Shift+* -> '}' (0x7D)
                out[7] = guiKbdDecode(43, GuiMod.SHIFT).lo   // Shift+- -> '_' (0x5F)

                // 2. Verify all 95 printable ASCII chars (0x20..0x7E) are reachable from CIA1 matrix.
                var m: ubyte = 0
                while (m < 96) {
                    seen[m] = 0
                    m++
                }
                var idx: ubyte = 0
                while (idx < 64) {
                    val c0: uword = guiKbdDecode(idx, 0)
                    if (c0.hi == 0 && c0.lo >= 0x20 && c0.lo <= 0x7e) seen[c0.lo - 0x20] = 1
                    val c1: uword = guiKbdDecode(idx, GuiMod.SHIFT)
                    if (c1.hi == 0 && c1.lo >= 0x20 && c1.lo <= 0x7e) seen[c1.lo - 0x20] = 1
                    val c2: uword = guiKbdDecode(idx, GuiMod.CBM)
                    if (c2.hi == 0 && c2.lo >= 0x20 && c2.lo <= 0x7e) seen[c2.lo - 0x20] = 1
                    idx++
                }
                var reachable: ubyte = 0
                var k: ubyte = 0
                while (k < 95) {
                    if (seen[k] != 0) reachable++
                    k++
                }
                out[8] = reachable // expect 95

                // 3. Render '_' (0x5F), '{' (0x7B), '}' (0x7D), '~' (0x7E) at cell-aligned x offsets.
                var b: ubyte = 0
                while (b < 64) {
                    rowBuf[b] = 0
                    b++
                }
                val base: uword = addrOf(rowBuf)
                out[9] = guiDrawGlyphSliceToRow(base, 64, 0, 0, 0x5f, FontStyle.NORMAL, 0, 7)
                out[10] = guiDrawGlyphSliceToRow(base, 64, 8, 0, 0x7b, FontStyle.NORMAL, 0, 7)
                out[11] = guiDrawGlyphSliceToRow(base, 64, 16, 0, 0x7d, FontStyle.NORMAL, 0, 7)
                out[12] = guiDrawGlyphSliceToRow(base, 64, 24, 0, 0x7e, FontStyle.NORMAL, 0, 7)

                // '_' cell 0: rows 0..6 empty, row 7 = 0xF8 (bottom bar).
                var topOr: ubyte = 0
                var r: ubyte = 0
                while (r < 7) {
                    topOr = topOr | rowBuf[r]
                    r++
                }
                out[13] = topOr
                out[14] = rowBuf[7]
                // '{' cell 1: row 0 = 0x20, row 3 = 0x80
                out[15] = rowBuf[8 + 0]
                out[16] = rowBuf[8 + 3]
                // '}' cell 2: row 0 = 0x80, row 3 = 0x20
                out[17] = rowBuf[16 + 0]
                out[18] = rowBuf[16 + 3]
                // '~' cell 3: row 2 = 0x40, row 3 = 0xA8, row 4 = 0x10
                out[19] = rowBuf[24 + 2]
                out[20] = rowBuf[24 + 3]
                out[21] = rowBuf[24 + 4]

                // 4. Verify all 94 non-space printable ASCII glyphs (0x21..0x7E) have non-zero ink & valid width.
                var nonZeroGlyphs: ubyte = 0
                var ch: ubyte = 0x21
                while (ch <= 0x7e) {
                    val adv: ubyte = guiCharAdvance(ch, FontStyle.NORMAL)
                    val gBase: uword = (ch - GUI_FONT_FIRST).toUword() shl 3
                    var ink: ubyte = 0
                    var gr: ubyte = 0
                    while (gr < 8) {
                        ink = ink | GUI_FONT_GLYPHS[gBase + gr.toUword()]
                        gr++
                    }
                    if (adv >= 2 && adv <= 8 && ink != 0) nonZeroGlyphs++
                    ch++
                }
                out[22] = nonZeroGlyphs // expect 94
                out[31] = 0xaa
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("ascii_check.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-ascii-ir")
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
                stdlib.resolve("wolin/gui/font_data.kt"),
                stdlib.resolve("wolin/gui/font_render.kt"),
                src,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = prg,
                sdk = sdk,
                workDir = workDir,
                osGuiKernel = true,
            ) ?: error("wolinc failed to compile ASCII font/kbd test")
            assertTrue(linked.isNotEmpty())

            // Generate WKM1 US keymap and pack into REU Bank 0:$9A00.
            val gen = ProcessBuilder("python3", "tools/gen_keymap.py", "--out-dir", dir.toString(), "--layouts", "us")
                .redirectErrorStream(true)
                .start()
            assertEquals(0, gen.waitFor(), "gen_keymap.py failed")
            val reu = ByteArray(512 * 1024)
            val km = Files.readAllBytes(dir.resolve("keymap_us.bin"))
            System.arraycopy(km, 0, reu, 0x9a00, km.size)
            val reuFile = dir.resolve("ascii_check.reu").toAbsolutePath()
            Files.write(reuFile, reu)

            val mem = ViceRunner().run(
                prg, 0x0200, 0x021F, 3_000L,
                listOf("-reu", "-reusize", "512", "-reuimage", reuFile.toString(), "-autostartprgmode", "1"),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(0xaa, dump[31], "sentinel missing; dump=$dump")
            assertEquals(0x5f, dump[0], "left-arrow (idx 57) must decode to ASCII '_' (0x5F)")
            assertEquals(0x7e, dump[1], "Shift+left-arrow must decode to '~' (0x7E)")
            assertEquals(0x60, dump[2], "C=+left-arrow must decode to '`' (0x60)")
            assertEquals(0x7b, dump[3], "C=+: must decode to '{' (0x7B)")
            assertEquals(0x7d, dump[4], "C=+; must decode to '}' (0x7D)")
            assertEquals(0x7b, dump[5], "Shift+@ must decode to '{' (0x7B)")
            assertEquals(0x7d, dump[6], "Shift+* must decode to '}' (0x7D)")
            assertEquals(0x5f, dump[7], "Shift+- must decode to '_' (0x5F)")
            assertEquals(95, dump[8], "all 95 printable ASCII characters (0x20..0x7E) must be reachable")

            assertEquals(6, dump[9], "'_' advance == 6")
            assertEquals(4, dump[10], "'{' advance == 4")
            assertEquals(4, dump[11], "'}' advance == 4")
            assertEquals(6, dump[12], "'~' advance == 6")
            assertEquals(0x00, dump[13], "'_' rows 0..6 must be blank (not tilde!)")
            assertEquals(0xf8, dump[14], "'_' row 7 must be 5px bottom bar 0xF8")
            assertEquals(0x20, dump[15], "'{' top pixel")
            assertEquals(0x80, dump[16], "'{' middle point")
            assertEquals(0x80, dump[17], "'}' top pixel")
            assertEquals(0x20, dump[18], "'}' middle point")
            assertEquals(0x40, dump[19], "'~' row 2")
            assertEquals(0xa8, dump[20], "'~' row 3")
            assertEquals(0x10, dump[21], "'~' row 4")
            assertEquals(94, dump[22], "all 94 non-space printable ASCII glyphs (0x21..0x7E) must have valid width & pixels")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
