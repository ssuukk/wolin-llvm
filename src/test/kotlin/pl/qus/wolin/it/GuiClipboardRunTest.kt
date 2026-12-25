package pl.qus.wolin.it

import org.junit.jupiter.api.Test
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
 * 6502 VICE integration tests for the OS-wide REU Bank 0 plain UTF-8 clipboard,
 * TextBox mouse-drag selection, Ctrl+A/X/C/V shortcuts (Option A: Copy/Cut
 * require an active selection), UTF-8 boundary-safe truncation, and single-line
 * newline stopping.
 */
class GuiClipboardRunTest {

    @Test fun `TextBox mouse drag selection, Ctrl+A X C V, single-line paste, and UTF-8 boundary truncation`() {
        val dir = Files.createTempDirectory("wolinc-gui-clip-it")
        val stdlib = Path.of("stdlib")
        val src = dir.resolve("clip_test.kt")
        src.writeText(
            """
            package test.clip
            import wolin.gui.*

            var out: ubyte[128]^0xc000

            private var multiLine: ubyte[16] = [
                a'A', a'B', 0x0a, a'C', a'D', 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0
            ]
            // "A€B" = 41 E2 82 AC 42 (5 bytes; maxLen 3 must trim to "A" = 1 byte!)
            private var utf8Split: ubyte[8] = [
                a'A', 0xe2, 0x82, 0xac, a'B', 0, 0, 0
            ]

            private fun sendKey(var tb: TextBox^, ch: ubyte, mods: ubyte): bool {
                var ev: GuiEvent
                ev.type = GuiEventType.KEY_DOWN
                ev.winId = 0
                ev.x = 0
                ev.y = 0
                ev.mods = mods
                ev.param = uword(0, ch)
                return tb.onEvent(ev)
            }

            private fun sendMouse(var tb: TextBox^, type: ubyte, x: uword, y: ubyte, mods: ubyte): bool {
                var ev: GuiEvent
                ev.type = type
                ev.winId = 0
                ev.x = x
                ev.y = y
                ev.mods = mods
                ev.param = uword(0, GuiMod.LMB)
                return tb.onEvent(ev)
            }

            fun main() {
                // 0. Clear clipboard -> empty
                guiClipClear()
                out[0] = guiClipLen().lo
                val seq0: uword = guiClipSeq()

                // 1. Type "Hello" into TextBox at x=10, y=10 (text starts at x=15)
                var tb = TextBox(x = 10, y = 10, w = 120, h = 16, maxLen = 20)
                sendKey(tb, a'H', 0)
                sendKey(tb, a'e', 0)
                sendKey(tb, a'l', 0)
                sendKey(tb, a'l', 0)
                sendKey(tb, a'o', 0)

                // 2. Option A: Ctrl+C and Ctrl+X with no selection must do nothing
                sendKey(tb, a'c', GuiMod.CTRL)
                out[1] = guiClipLen().lo // expect 0
                sendKey(tb, a'x', GuiMod.CTRL)
                out[2] = tb.len          // expect 5
                out[3] = guiClipLen().lo // expect 0

                // 3. Mouse-drag select "ell" (H=6px, e=6px, l=2px, l=2px, o=6px)
                //    textX=15: H=[15..21), e=[21..27), l=[27..29), l=[29..31), o=[31..37)
                //    press at x=21 (start of 'e', idx 1), drag to x=31 (after second 'l', idx 4)
                sendMouse(tb, GuiEventType.MOUSE_DOWN, 21, 16, GuiMod.LMB)
                val moved: bool = sendMouse(tb, GuiEventType.MOUSE_MOVE, 31, 16, GuiMod.LMB)
                sendMouse(tb, GuiEventType.MOUSE_UP, 31, 16, 0)
                out[4] = if (moved) 1 else 0
                out[5] = tb.mark // expect 1
                out[6] = tb.pos  // expect 4

                // 4. Ctrl+C copies "ell" (3 bytes), increments seq
                sendKey(tb, a'c', GuiMod.CTRL)
                out[7] = guiClipLen().lo // expect 3
                out[8] = if (guiClipSeq() > seq0) 1 else 0

                // 5. Ctrl+X cuts "ell" -> "Ho" (2 bytes)
                sendKey(tb, a'x', GuiMod.CTRL)
                out[9] = tb.len
                out[10] = tb.buf[0] // 'H'
                out[11] = tb.buf[1] // 'o'

                // 6. Ctrl+A selects all ("Ho"), Ctrl+V replaces it with "ell"
                sendKey(tb, a'a', GuiMod.CTRL)
                out[12] = tb.mark // expect 0
                out[13] = tb.pos  // expect 2
                sendKey(tb, a'v', GuiMod.CTRL)
                out[14] = tb.len    // expect 3
                out[15] = tb.buf[0] // 'e'
                out[16] = tb.buf[1] // 'l'
                out[17] = tb.buf[2] // 'l'

                // 7. Single-line paste stops at LF: "AB\nCD" -> pastes "AB"
                guiClipWriteBytes(multiLine, 5)
                tb.clear()
                sendKey(tb, a'v', GuiMod.CTRL)
                out[18] = tb.len    // expect 2
                out[19] = tb.buf[0] // 'A'
                out[20] = tb.buf[1] // 'B'

                // 8. UTF-8 boundary-safe truncation: "A€B" into maxLen=3 -> "A" (1 B, never partial E2 82)
                guiClipWriteBytes(utf8Split, 5)
                var narrow = TextBox(x = 0, y = 0, w = 60, h = 16, maxLen = 3)
                sendKey(narrow, a'v', GuiMod.CTRL)
                out[21] = narrow.len    // expect 1
                out[22] = narrow.buf[0] // 'A'

                // 9. Full UTF-8 paste when it fits: "A€B" into maxLen=6 -> 5 B intact
                tb.clear()
                sendKey(tb, a'v', GuiMod.CTRL)
                out[23] = tb.len    // expect 5
                out[24] = tb.buf[1] // 0xE2
                out[25] = tb.buf[2] // 0x82
                out[26] = tb.buf[3] // 0xAC
                out[27] = tb.buf[4] // 'B'

                // 10. Stray Ctrl+Z must NOT type 'z' into TextBox
                sendKey(tb, a'z', GuiMod.CTRL)
                out[28] = tb.len // still 5

                out[63] = 0x5a
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("clip_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile GuiClipboardRunTest")

        val mem = ViceRunner().run(prg, 0xc000, 0xc07f, 4_000L, listOf("-reu", "-reusize", "512"))
            .map { it.toInt() and 0xff }
        assertEquals(0x5a, mem[63], "done sentinel not reached")

        assertEquals(0, mem[0], "cleared clipboard len")
        assertEquals(0, mem[1], "Option A: Ctrl+C without selection leaves clipboard empty")
        assertEquals(5, mem[2], "Option A: Ctrl+X without selection leaves TextBox intact")
        assertEquals(0, mem[3], "Option A: Ctrl+X without selection leaves clipboard empty")

        assertEquals(1, mem[4], "mouse drag reported visual change")
        assertEquals(1, mem[5], "drag mark == 1 ('e')")
        assertEquals(4, mem[6], "drag pos == 4 (after 'ell')")

        assertEquals(3, mem[7], "Ctrl+C copied 3 bytes ('ell')")
        assertEquals(1, mem[8], "clipboard seq incremented")

        assertEquals(2, mem[9], "Ctrl+X left 'Ho' (2 bytes)")
        assertEquals('H'.code, mem[10])
        assertEquals('o'.code, mem[11])

        assertEquals(0, mem[12], "Ctrl+A mark == 0")
        assertEquals(2, mem[13], "Ctrl+A pos == 2")
        assertEquals(3, mem[14], "Ctrl+V replaced selection with 'ell'")
        assertEquals('e'.code, mem[15])
        assertEquals('l'.code, mem[16])
        assertEquals('l'.code, mem[17])

        assertEquals(2, mem[18], "single-line paste stopped at LF")
        assertEquals('A'.code, mem[19])
        assertEquals('B'.code, mem[20])

        assertEquals(1, mem[21], "UTF-8 boundary-safe truncation dropped partial 3-byte euro")
        assertEquals('A'.code, mem[22])

        assertEquals(5, mem[23], "full UTF-8 'A€B' pasted cleanly")
        assertEquals(0xe2, mem[24])
        assertEquals(0x82, mem[25])
        assertEquals(0xac, mem[26])
        assertEquals('B'.code, mem[27])

        assertEquals(5, mem[28], "unhandled Ctrl+Z did not insert a character")
    }

    @Test fun `cross-process OS clipboard persists after source app exits and gui_server clamps mouse drags`() {
        val dir = Files.createTempDirectory("wolinc-gui-clip-xproc-it")
        val stdlib = Path.of("stdlib")

        // Reuse the production gui_server.prg if built, or compile fresh.
        val srvSrc = dir.resolve("gui_server.kt")
        srvSrc.writeText(
            """
            package wolin.gui.server_clip
            import wolin.gui.*
            fun main() { guiServerRun() }
            """.trimIndent(),
        )
        val srvPrg = dir.resolve("gui_server.prg")
        assertEquals(
            0,
            runCli(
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
            ),
            "failed to compile gui_server",
        )

        // Process A (Bank 6): writes UTF-8 text to OS clipboard and exits immediately.
        val appASrc = dir.resolve("app_a.kt")
        appASrc.writeText(
            """
            package app.clip_a
            import wolin.gui.*
            import wolin.os.*

            private var msg: ubyte[10] = [
                a'W', a'o', a'l', a'i', a'n', a' ', 0xc5, 0x82, a'!', 0
            ]

            fun main() {
                guiClipWriteBytes(msg, 9)
                sysSend(5, uword(0, 0xa1))
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val appAPrg = dir.resolve("app_a.prg")
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-proc",
                    "-o", appAPrg.toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                    appASrc.toString(),
                ),
            ),
            "failed to compile app_a",
        )

        // Process B (Bank 7): opens a window without GuiWinFlag.MOUSE_MOVE, pastes
        // Process A's clipboard into a TextBox, and verifies clamped drag-selection!
        val appBSrc = dir.resolve("app_b.kt")
        appBSrc.writeText(
            """
            package app.clip_b
            import wolin.gui.*
            import wolin.os.*

            var bout: ubyte[32]^0x0210
            var win = GuiWindow()
            var tb = TextBox(x = 4, y = 4, w = 80, h = 16, maxLen = 20)

            fun main() {
                // Window at col=4 (x=32), row=4 (client y=48), wCols=12 (clientW=96), hRows=6 (clientH=32)
                win.open(col = 4, row = 4, wCols = 12, hRows = 6, title = a"ClipB")
                tb.paste()
                bout[0] = tb.len
                var i: ubyte = 0
                while (i < tb.len && i < 12) {
                    bout[1 + i] = tb.buf[i]
                    i++
                }
                sysSend(5, uword(0, 0xb1))

                var gotMove: ubyte = 0
                var gotUp: ubyte = 0
                win.eventLoop {
                    if (this.type == GuiEventType.MOUSE_MOVE) {
                        gotMove++
                        bout[16] = this.x.lo
                    } else if (isMouseUp()) {
                        gotUp++
                        bout[17] = this.x.lo
                    }
                    tb.onEvent(this)
                    bout[18] = gotMove
                    bout[19] = gotUp
                    bout[20] = tb.mark
                    bout[21] = tb.pos
                    if (gotUp > 0) {
                        sysSend(5, uword(0, 0xb2))
                        win.close()
                    }
                }
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val appBPrg = dir.resolve("app_b.prg")
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-proc",
                    "-o", appBPrg.toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                    stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                    stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                    stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                    appBSrc.toString(),
                ),
            ),
            "failed to compile app_b",
        )

        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        // Put garbage in Bank 0:$A000 so we also verify guiServerInit clears cold-boot REU RAM!
        reuImage[0xa000] = 0x57
        reuImage[0xa001] = 0x43
        reuImage[0xa002] = 0x01
        reuImage[0xa004] = 0x20

        fun packWproc(prg: Path, bank: Int) {
            val payload = prg.readBytes().let { it.copyOfRange(2, it.size) }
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
        packWproc(srvPrg, 5)
        packWproc(appAPrg, 6)
        packWproc(appBPrg, 7)
        val reuFile = dir.resolve("clip_xproc_reu.bin")
        reuFile.writeBytes(reuImage)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.clip_xproc
            import c64.vic.*
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun inject(type: ubyte, x: uword, y: ubyte, mods: ubyte) {
                var ev: GuiEvent
                ev.type = type
                ev.winId = 0
                ev.x = x
                ev.y = y
                ev.mods = mods
                ev.param = uword(0, mods)
                guiInputInjectEvent(ev)
                osSleep(2)
            }

            fun driver(arg: uword) {
                // Wait for gui_server to finish guiServerInit()
                osSleep(3)
                // Cold-boot check: guiServerInit must have zeroed Bank 0:0xA000!
                kout[0] = guiClipLen().lo

                // Spawn Process A (Bank 6), wait for it to copy and exit
                osLoadProcessFromReu(6, 2)
                var msg: uword = 0
                sysRecv(5, msg)
                osSleep(2)

                // Spawn Process B (Bank 7) after Process A is gone!
                osLoadProcessFromReu(7, 2)
                sysRecv(5, msg)
                osSleep(2)

                // Drag inside Process B's TextBox:
                // Window client origin is (32, 48), clientW = 96 (x=32..127).
                // TextBox is at local (4, 4), text starts at local x=9 -> screen x=41, y=56.
                // Press at screen (41, 56) (idx 0), drag FAR PAST right edge to screen (200, 56), release at (200, 56)!
                inject(GuiEventType.MOUSE_DOWN, 41, 56, GuiMod.LMB)
                inject(GuiEventType.MOUSE_MOVE, 200, 56, GuiMod.LMB)
                inject(GuiEventType.MOUSE_UP, 200, 56, 0)
                sysRecv(5, msg)
                kout[15] = 0xaa
                while (true) { osSleep(50) }
            }

            fun main() {
                guiInitVideo(Color.LIGHT_BLUE, Color.BLACK, Color.WHITE)
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank()
                    osLoadProcessFromReu(srvBank, 5)
                    osSpawn(driver, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelSources = listOf(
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
            stdlib.resolve("wolin/gui/client/clipboard.kt"),
            kernelSrc,
        )
        val kernelPrg = dir.resolve("kernel.prg")
        val krc = runCli(
            listOf("--os-gui-kernel", "-o", kernelPrg.toString()) + kernelSources.map { it.toString() },
        )
        assertEquals(0, krc, "failed to compile kernel.prg")

        val dump = ViceRunner().run(
            kernelPrg, 0x0200, 0x022f, 8_000L,
            listOf("-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
        ).map { it.toInt() and 0xff }

        assertEquals(0xaa, dump[15], "test kernel did not finish; dump=$dump")
        assertEquals(0, dump[0], "guiServerInit must clear stale REU clipboard header on cold boot")

        // Process B pasted "Wolin ł!" (9 UTF-8 bytes) written by Process A after A exited!
        assertEquals(9, dump[16 + 0], "Process B pasted 9 bytes from Process A")
        assertEquals('W'.code, dump[16 + 1])
        assertEquals('o'.code, dump[16 + 2])
        assertEquals('l'.code, dump[16 + 3])
        assertEquals('i'.code, dump[16 + 4])
        assertEquals('n'.code, dump[16 + 5])
        assertEquals(' '.code, dump[16 + 6])
        assertEquals(0xc5, dump[16 + 7], "UTF-8 ł lead byte")
        assertEquals(0x82, dump[16 + 8], "UTF-8 ł cont byte")
        assertEquals('!'.code, dump[16 + 9])

        // Clamped drag capture: MOUSE_MOVE/MOUSE_UP outside window right edge clamped to clientW-1 (95)!
        assertEquals(95, dump[16 + 16], "clamped MOUSE_MOVE x == 95")
        assertEquals(95, dump[16 + 17], "clamped MOUSE_UP x == 95")
        assertTrue(dump[16 + 18] >= 1, "Process B received MOUSE_MOVE during drag without MOUSE_MOVE flag")
        assertEquals(1, dump[16 + 19], "Process B received clamped MOUSE_UP")
        assertEquals(0, dump[16 + 20], "drag selected from mark 0")
        assertEquals(9, dump[16 + 21], "drag past right edge selected to end (pos 9)")
    }
}
