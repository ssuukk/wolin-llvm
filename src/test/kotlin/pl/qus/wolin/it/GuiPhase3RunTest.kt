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
 * Phase 3 integration test on the microkernel + gui_server.wproc (Bank 5) +
 * user app (Bank 6) architecture: live 8x8 dragging, client-relative clicks,
 * Top Menu Bar registration via sysGuiSetMenu, dropdown opening/hover/selection
 * -> MENU_ACTION delivery, and [x] close gadget -> CLOSE event & destroy.
 */
class GuiPhase3RunTest {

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

    @Test fun `gui_server wproc handles live drag, client clicks, top menu bar dropdowns, and close box in VICE`() {
        val dir = Files.createTempDirectory("wolinc-gui-phase3-it")
        val stdlib = Path.of("stdlib")

        val srvPayload = buildGuiServer(dir, stdlib)

        // User app in Bank 6 creating window + registering "File" -> ["New"(10), "Quit"(11)].
        val procSrc = dir.resolve("menu_app.kt")
        procSrc.writeText(
            """
            package app.menu_demo
            import wolin.gui.*
            import wolin.os.*

            var aout: ubyte[16]^0x0210

            fun main() {
                guiSysBatchBuf[0] = 4
                guiSysBatchBuf[1] = 3
                guiSysBatchBuf[2] = 14
                guiSysBatchBuf[3] = 8
                guiSysBatchBuf[4] = 0x16
                guiSysBatchBuf[5] = 0x03
                guiSysBatchBuf[6] = 4
                guiSysBatchBuf[7] = 0x44
                guiSysBatchBuf[8] = 0x65
                guiSysBatchBuf[9] = 0x6d
                guiSysBatchBuf[10] = 0x6f
                val wid: ubyte = sysGuiCreateWindow(0, GuiWinFlag.CHROME)
                aout[0] = wid

                var p: uword = 0
                guiSysBatchBuf[p] = 1; p++
                guiSysBatchBuf[p] = 4; p++
                guiSysBatchBuf[p] = 0x46; p++; guiSysBatchBuf[p] = 0x69; p++
                guiSysBatchBuf[p] = 0x6c; p++; guiSysBatchBuf[p] = 0x65; p++
                guiSysBatchBuf[p] = 2; p++
                guiSysBatchBuf[p] = 10; p++; guiSysBatchBuf[p] = 3; p++
                guiSysBatchBuf[p] = 0x4e; p++; guiSysBatchBuf[p] = 0x65; p++; guiSysBatchBuf[p] = 0x77; p++
                guiSysBatchBuf[p] = 11; p++; guiSysBatchBuf[p] = 4; p++
                guiSysBatchBuf[p] = 0x51; p++; guiSysBatchBuf[p] = 0x75; p++
                guiSysBatchBuf[p] = 0x69; p++; guiSysBatchBuf[p] = 0x74; p++
                aout[1] = if (sysGuiSetMenu(wid, p)) 1 else 0

                sysSend(5, uword(0, wid))

                var ev: GuiEvent
                var gotMenu: ubyte = 0
                var gotClose: ubyte = 0
                var gotClick: ubyte = 0
                while (guiWaitEvent(ev, 40)) {
                    if (ev.type == GuiEventType.MENU_ACTION) {
                        gotMenu = 1
                        aout[2] = ev.x.lo
                        aout[3] = ev.y
                    } else if (ev.type == GuiEventType.MOUSE_DOWN) {
                        gotClick = 1
                        aout[4] = ev.x.lo
                        aout[5] = ev.y
                    } else if (ev.type == GuiEventType.CLOSE) {
                        gotClose = 1
                        sysGuiDestroyWindow(wid)
                        break
                    }
                }
                aout[6] = gotMenu
                aout[7] = gotClick
                aout[8] = gotClose
                aout[15] = 0x66
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val procPrg = dir.resolve("menu_app.prg")
        val procRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", procPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc, "failed to compile menu_app.wproc")
        val procPayload = procPrg.readBytes().copyOfRange(2, procPrg.readBytes().size)

        val reuImage = ByteArray(1024 * 1024)
        srvPayload.copyInto(reuImage, destinationOffset = (5 shl 16) + 0x6000)
        procPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        val reuFile = dir.resolve("gui_p3_reu.bin")
        reuFile.writeBytes(reuImage)

        // Resident microkernel + input injector driver
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_phase3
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

            fun driver(arg: uword) {
                var msg: uword = 0
                if (sysRecv(5, msg)) {
                    osSleep(1)

                    // (a) Drag title bar from (col=4,row=3) to (col=10,row=6).
                    inject(GuiEventType.MOUSE_DOWN, 50, 26, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_MOVE, 98, 50, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_UP, 98, 50, uword(0, GuiMod.LMB))
                    // Verify live VIC Bank 3 shows window client at (10,7) == 0x16 and old (4,4) == desktop!
                    kout[0] = guiScreen[guiCellOffset(10, 7)]
                    kout[1] = guiBitmap[guiBitmapCellOffset(4, 4)]

                    // (b) Click inside dragged client area (origin x=80, y=56) at (92, 66) -> local (12, 10).
                    inject(GuiEventType.MOUSE_DOWN, 92, 66, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_UP, 92, 66, uword(0, GuiMod.LMB))

                    // (c) Open "File" menu on Row 0 (starts at x=20 -> col 2), hover item 1 (row 2), click!
                    inject(GuiEventType.MOUSE_DOWN, 24, 3, uword(0, GuiMod.LMB))
                    // Dropdown cell (2, 2) must now be WHITE/BLACK menu color 0x01!
                    kout[2] = guiScreen[guiCellOffset(2, 2)]
                    inject(GuiEventType.MOUSE_MOVE, 24, 18, 0)
                    inject(GuiEventType.MOUSE_DOWN, 24, 18, uword(0, GuiMod.LMB))
                    // Dropdown closed: cell (2, 2) must revert to desktop dither 0x55!
                    kout[3] = guiBitmap[guiBitmapCellOffset(2, 2)]

                    // (d) Click close box [x] on dragged title bar (col=10 -> x=82, row=6 -> y=50).
                    inject(GuiEventType.MOUSE_DOWN, 82, 50, uword(0, GuiMod.LMB))
                    osSleep(4)
                    // After app destroys window on CLOSE, cell (10, 7) must revert to desktop dither 0x55!
                    kout[4] = guiBitmap[guiBitmapCellOffset(10, 7)]
                    kout[15] = 0x88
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
                    osSpawn(driver, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_p3_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-p3-ir")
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
            ) ?: error("wolinc failed to compile Phase 3 microkernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x021F,
                4_000L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(0x88, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x16, dump[0], "dragged window client visible at (10,7) == 0x16")
            assertEquals(0x55, dump[1], "old footprint (4,4) reverted to desktop dither 0x55")
            assertEquals(0x01, dump[2], "dropdown visible at (2,2) == BLACK on WHITE (0x01)")
            assertEquals(0x55, dump[3], "dropdown area (2,2) restored to desktop dither 0x55")
            assertEquals(0x55, dump[4], "destroyed window area (10,7) restored to desktop dither 0x55")

            assertEquals(0x66, dump[16 + 15], "app sentinel missing; dump=$dump")
            assertEquals(0, dump[16 + 0], "wid == 0")
            assertEquals(1, dump[16 + 1], "sysGuiSetMenu succeeded")
            assertEquals(1, dump[16 + 2], "MENU_ACTION menuIdx == 1")
            assertEquals(11, dump[16 + 3], "MENU_ACTION itemId == 11 ('Quit')")
            assertEquals(12, dump[16 + 4], "client-relative click X == 12")
            assertEquals(10, dump[16 + 5], "client-relative click Y == 10")
            assertEquals(1, dump[16 + 6], "app received MENU_ACTION")
            assertEquals(1, dump[16 + 7], "app received client MOUSE_DOWN")
            assertEquals(1, dump[16 + 8], "app received CLOSE from [x] gadget")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `rapid backspace storm never clobbers guiWaitEvent return status under preemption`() {
        val dir = Files.createTempDirectory("wolinc-gui-del-storm-it")
        val stdlib = Path.of("stdlib")

        val srvPayload = buildGuiServer(dir, stdlib)

        // Notes-style app in Bank 6: loops on `while (guiWaitEvent(ev, 0))` (no defensive wrapper)
        // so any clobbering of $02B5 or $02B8-$02BF immediately fails the test!
        val procSrc = dir.resolve("notes_stress.kt")
        procSrc.writeText(
            """
            package app.notes_stress
            import wolin.gui.*
            import wolin.os.*

            var aout: ubyte[16]^0x0210
            private var buf: ubyte[16]
            private var len: ubyte = 0

            private fun redraw(wid: ubyte) {
                var p: uword = 0
                guiSysBatchBuf[p] = GuiDrawOp.CLEAR; p++
                guiSysBatchBuf[p] = 0x07; p++
                sysGuiDraw(wid, p)
            }

            fun main() {
                guiSysBatchBuf[0] = 4
                guiSysBatchBuf[1] = 4
                guiSysBatchBuf[2] = 16
                guiSysBatchBuf[3] = 6
                guiSysBatchBuf[4] = 0x07
                guiSysBatchBuf[5] = 0x0f
                guiSysBatchBuf[6] = 1
                guiSysBatchBuf[7] = 0x4e
                val wid: ubyte = sysGuiCreateWindow(0, GuiWinFlag.CHROME)
                redraw(wid)
                sysSend(5, uword(0, wid))

                var ev: GuiEvent
                var bsCount: ubyte = 0
                var evCount: ubyte = 0
                while (guiWaitEvent(ev, 0)) {
                    evCount++
                    aout[4] = evCount
                    aout[5] = ev.type
                    aout[6] = ev.param.lo
                    if (ev.type == GuiEventType.KEY_DOWN) {
                        val ch: ubyte = ev.param.lo
                        if (ch == GuiKey.BACKSPACE) {
                            bsCount++
                            aout[3] = bsCount
                            if (len > 0) {
                                len--
                                redraw(wid)
                            }
                        } else if (ch == 0x21) { // '!' sentinel -> done
                            break
                        } else if (ch >= 0x20 && ch <= 0x7e && len < 16) {
                            buf[len] = ch
                            len++
                            redraw(wid)
                        }
                    }
                    aout[0] = len
                }
                aout[0] = len
                aout[1] = buf[0]
                aout[2] = buf[1]
                aout[3] = bsCount
                aout[15] = 0x77
                sysGuiDestroyWindow(wid)
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val procPrg = dir.resolve("notes_stress.prg")
        val procRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", procPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc, "failed to compile notes_stress.wproc")
        val procPayload = procPrg.readBytes().copyOfRange(2, procPrg.readBytes().size)

        val reuImage = ByteArray(1024 * 1024)
        srvPayload.copyInto(reuImage, destinationOffset = (5 shl 16) + 0x6000)
        procPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        val reuFile = dir.resolve("gui_del_storm_reu.bin")
        reuFile.writeBytes(reuImage)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_del_storm
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun sendKey(ch: ubyte, delay: uword) {
                var ev: GuiEvent
                ev.type = GuiEventType.KEY_DOWN
                ev.winId = 0
                ev.x = 0
                ev.y = 0
                ev.mods = 0
                ev.param = uword(0, ch)
                guiInputInjectEvent(ev)
                if (delay > 0) osSleep(delay)
            }

            fun driver(arg: uword) {
                var msg: uword = 0
                if (sysRecv(5, msg)) {
                    osSleep(2)
                    // Type "ABC" (giving each 1 MHz redraw room to complete)
                    sendKey(0x41, 6)
                    sendKey(0x42, 6)
                    sendKey(0x43, 6)
                    // Hammer 18 rapid Backspaces at real key-repeat rate (4 ticks = 80 ms):
                    // deletes all 3 chars then spams 15 more Backspaces on empty field under preemption!
                    var i: ubyte = 0
                    while (i < 18) {
                        sendKey(GuiKey.BACKSPACE, 4)
                        i++
                    }
                    osSleep(10)
                    // App must still be alive and accept "OK!"
                    sendKey(0x4f, 6) // 'O'
                    sendKey(0x4b, 6) // 'K'
                    sendKey(0x21, 6) // '!'
                    osSleep(10)
                    kout[15] = 0x99
                }
                osTaskExit()
                while (true) {}
            }

            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank()
                    if (srvBank == 5) osLoadProcessFromReu(srvBank, 5)
                    val appBank: ubyte = osAllocProcBank()
                    if (appBank == 6) osLoadProcessFromReu(appBank, 2)
                    osSpawn(driver, 0, 6) // priority 6 like guiInputTask!
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_del_storm_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-del-storm-ir")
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
            ) ?: error("wolinc failed to compile del-storm kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x021F,
                6_000L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(0x99, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x77, dump[16 + 15], "app sentinel missing (exited early or hung); dump=$dump")
            assertEquals(2, dump[16 + 0], "final text len should be 2 ('OK'); dump=$dump")
            assertEquals(0x4f, dump[16 + 1], "buf[0] should be 'O'; dump=$dump")
            assertEquals(0x4b, dump[16 + 2], "buf[1] should be 'K'; dump=$dump")
            assertTrue(dump[16 + 3] >= 10, "app should have processed rapid Backspaces, got ${dump[16 + 3]}; dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `text box cursor keys edit in place and W Task Info popup shows live task and REU info`() {
        val dir = Files.createTempDirectory("wolinc-gui-tasks-it")
        val stdlib = Path.of("stdlib")

        val srvPayload = buildGuiServer(dir, stdlib)

        val procSrc = dir.resolve("tm_app.kt")
        procSrc.writeText(
            """
            package app.tm_demo
            import wolin.gui.*
            import wolin.os.*

            var aout: ubyte[16]^0x0210

            fun main() {
                // Exercise TextBox cursor movement and mid-string insert/backspace.
                var tb = TextBox(x = 0, y = 0, w = 100, maxLen = 20)
                var ev: GuiEvent
                ev.type = GuiEventType.KEY_DOWN
                ev.winId = 0
                ev.x = 0
                ev.y = 0
                ev.mods = 0
                var keys: ubyte[12] = [
                    a'A', a'B', a'C',
                    GuiKey.LEFT, GuiKey.LEFT,
                    a'X',
                    GuiKey.RIGHT,
                    GuiKey.BACKSPACE,
                    a'z',
                    GuiKey.LEFT, GuiKey.LEFT,
                    a'Q'
                ]
                var k: ubyte = 0
                while (k < 12) {
                    ev.param = uword(0, keys[k])
                    tb.onEvent(ev)
                    k++
                }
                aout[0] = tb.len
                aout[1] = tb.pos
                aout[2] = tb.buf[0]
                aout[3] = tb.buf[1]
                aout[4] = tb.buf[2]
                aout[5] = tb.buf[3]
                aout[6] = tb.buf[4]
                aout[7] = sysCurrentTask()

                // Create a normal app window in Bank 6.
                guiSysBatchBuf[0] = 2
                guiSysBatchBuf[1] = 2
                guiSysBatchBuf[2] = 12
                guiSysBatchBuf[3] = 6
                guiSysBatchBuf[4] = 0x16
                guiSysBatchBuf[5] = 0x03
                guiSysBatchBuf[6] = 1
                guiSysBatchBuf[7] = 0x54
                val wid: ubyte = sysGuiCreateWindow(0, GuiWinFlag.CHROME)
                sysSend(5, uword(0, wid))

                while (true) {
                    var ev2: GuiEvent
                    guiWaitEvent(ev2, 0)
                }
            }
            """.trimIndent(),
        )
        val procPrg = dir.resolve("tm_app.prg")
        val procRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", procPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc, "failed to compile tm_app.wproc")
        val procPayload = procPrg.readBytes().copyOfRange(2, procPrg.readBytes().size)

        val reuImage = ByteArray(1024 * 1024)
        srvPayload.copyInto(reuImage, destinationOffset = (5 shl 16) + 0x6000)
        procPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        val reuFile = dir.resolve("gui_tasks_reu.bin")
        reuFile.writeBytes(reuImage)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_tasks
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200
            var aout: ubyte[16]^0x0210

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

            fun driver(arg: uword) {
                var msg: uword = 0
                if (sysRecv(5, msg)) {
                    osSleep(2)
                    val appTid: ubyte = aout[7]
                    kout[0] = osKernelMemInfo(0).lo  // total REU banks (1 MiB = 16)
                    kout[1] = osKernelMemInfo(1).lo  // used proc banks (server+app = 2)
                    kout[2] = osKernelMemInfo(2).lo  // free proc banks (16-5-2 = 9)
                    val ti: uword = osKernelTaskInfo(appTid)
                    kout[3] = ti.lo
                    kout[4] = ti.hi

                    // Open W menu on row 0 (x=6,y=3) then pick "Task Info" (row 2).
                    inject(GuiEventType.MOUSE_DOWN, 6, 3, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_DOWN, 8, 18, uword(0, GuiMod.LMB))
                    osSleep(4)

                    // Popup at col=5,row=4: chrome 0x16, client 0x0f, rendered text pixels.
                    kout[5] = guiScreen[guiCellOffset(5, 4)]
                    kout[6] = guiScreen[guiCellOffset(5, 5)]
                    kout[7] = guiBitmap[guiBitmapCellOffset(5, 5) + 2]

                    // Close popup via its title-bar [x] gadget (col=5,row=4 -> x=42,y=35).
                    inject(GuiEventType.MOUSE_DOWN, 42, 35, uword(0, GuiMod.LMB))
                    osSleep(4)
                    // Revealed cells belong to the app window underneath (WHITE on BLUE = 0x16).
                    kout[8] = guiScreen[guiCellOffset(5, 4)]
                    kout[9] = guiScreen[guiCellOffset(5, 5)]
                    kout[15] = 0xcc
                }
                osTaskExit()
                while (true) {}
            }

            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank() // Bank 5
                    if (srvBank == 5) osLoadProcessFromReu(srvBank, 5)
                    val appBank: ubyte = osAllocProcBank() // Bank 6
                    if (appBank == 6) osLoadProcessFromReu(appBank, 2)
                    osSpawn(driver, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_tasks_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-tasks-ir")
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
            ) ?: error("wolinc failed to compile task manager test kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x021F,
                5_000L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(0xcc, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(16, dump[0], "total REU banks for 1 MiB image")
            assertEquals(2, dump[1], "used proc banks (server + app)")
            assertEquals(9, dump[2], "free proc banks")
            assertEquals(0x20, dump[3] and 0xf0, "app task priority == 2")
            assertTrue((dump[3] and 0x0f) != 0, "app task active")
            assertEquals(6, dump[4], "app task proc bank == 6")
            assertEquals(0x16, dump[5], "Task Info popup title chrome color")
            assertEquals(0x0f, dump[6], "Task Info popup client color")
            assertTrue(dump[7] != 0, "Task Info popup rendered text pixels")
            assertEquals(0x16, dump[8], "popup close restores app title-row cell")
            assertEquals(0x16, dump[9], "popup close restores app client cell")

            // TextBox cursor test results at $0210..$0216
            assertEquals(5, dump[16 + 0], "TextBox len after cursor edits; dump=$dump")
            assertEquals(2, dump[16 + 1], "TextBox cursor pos after edits; dump=$dump")
            assertEquals(0x41, dump[16 + 2], "buf[0] 'A'")
            assertEquals(0x51, dump[16 + 3], "buf[1] 'Q'")
            assertEquals(0x58, dump[16 + 4], "buf[2] 'X'")
            assertEquals(0x7a, dump[16 + 5], "buf[3] 'z'")
            assertEquals(0x43, dump[16 + 6], "buf[4] 'C'")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `preempted app draw batches never cross-contaminate another window surface`() {
        val dir = Files.createTempDirectory("wolinc-gui-batch-it")
        val stdlib = Path.of("stdlib")
        val srvPayload = buildGuiServer(dir, stdlib)

        fun compileApp(name: String, source: String): ByteArray {
            val src = dir.resolve("$name.kt")
            src.writeText(source)
            val prg = dir.resolve("$name.prg")
            val rc = runCli(
                listOf(
                    "--os-gui-proc",
                    "-o", prg.toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                    stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                    stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                    src.toString(),
                ),
            )
            assertEquals(0, rc, "failed to compile $name")
            val raw = prg.readBytes()
            return raw.copyOfRange(2, raw.size)
        }

        // App A: inside draw(), after writing CLEAR, it yields/sleeps while holding
        // the batch staging lock. Without guiBatchLock, App B overwrites the shared
        // staging buffer prefix and App A flushes B's CLEAR color into A's window.
        val appA = compileApp(
            "batch_a",
            """
            package app.batch_a
            import wolin.gui.*
            import wolin.os.*

            private const val PAL_A: ubyte = 0x16 // WHITE on BLUE
            var win = GuiWindow()

            fun main() {
                win.open(col = 2, row = 2, wCols = 12, hRows = 6, title = a"Alpha", fgBg = PAL_A, chrome = 0x0f)
                sysSend(0, 0)
                var msg: uword = 0
                sysRecv(5, msg)
                win.draw {
                    clear(PAL_A)
                    sysSend(1, 0)
                    sysSleep(6)
                    text(8, 8, a"AlphaA", FontStyle.BOLD)
                }
                sysSend(2, 0)
                while (true) {
                    var ev: GuiEvent
                    guiWaitEvent(ev, 0)
                }
            }
            """.trimIndent(),
        )
        val appB = compileApp(
            "batch_b",
            """
            package app.batch_b
            import wolin.gui.*
            import wolin.os.*

            private const val PAL_B: ubyte = 0x07 // BLACK on YELLOW
            var win = GuiWindow()

            fun main() {
                win.open(col = 16, row = 2, wCols = 12, hRows = 6, title = a"Beta", fgBg = PAL_B, chrome = 0x0f)
                sysSend(0, 0)
                var msg: uword = 0
                sysRecv(6, msg)
                win.draw {
                    clear(PAL_B)
                    text(8, 8, a"BetaB", FontStyle.BOLD)
                }
                sysSend(3, 0)
                while (true) {
                    var ev: GuiEvent
                    guiWaitEvent(ev, 0)
                }
            }
            """.trimIndent(),
        )

        val reuImage = ByteArray(1024 * 1024)
        srvPayload.copyInto(reuImage, destinationOffset = (5 shl 16) + 0x6000)
        appA.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        appB.copyInto(reuImage, destinationOffset = (7 shl 16) + 0x6000)
        val reuFile = dir.resolve("batch_reu.bin")
        reuFile.writeBytes(reuImage)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.batch
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun driver(arg: uword) {
                var m: uword = 0
                var ready: ubyte = 0
                while (ready < 2) {
                    if (sysRecv(0, m)) ready++
                }
                osSleep(2)
                sysSend(5, 0) // start App A
                while (!sysRecv(1, m)) {
                    osSleep(1)
                }
                // App A is now sleeping inside draw() after CLEAR. Let App B draw.
                sysSend(6, 0)
                var aDone: bool = false
                var bDone: bool = false
                var t: ubyte = 0
                while (t < 40 && (!aDone || !bDone)) {
                    if (!aDone && sysRecv(2, m)) aDone = true
                    if (!bDone && sysRecv(3, m)) bDone = true
                    osSleep(1)
                    t++
                }
                osSleep(4)
                kout[0] = guiScreen[guiCellOffset(3, 3)]   // inside A: must be PAL_A 0x16
                kout[1] = guiScreen[guiCellOffset(17, 3)]  // inside B: must be PAL_B 0x07
                kout[2] = if (aDone) 1 else 0
                kout[3] = if (bDone) 1 else 0
                kout[15] = 0xcc
                osTaskExit()
                while (true) {}
            }

            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank() // Bank 5
                    if (srvBank == 5) osLoadProcessFromReu(srvBank, 5)
                    val bankA: ubyte = osAllocProcBank() // Bank 6
                    if (bankA == 6) osLoadProcessFromReu(bankA, 2)
                    val bankB: ubyte = osAllocProcBank() // Bank 7
                    if (bankB == 7) osLoadProcessFromReu(bankB, 2)
                    osSpawn(driver, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("batch_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-batch-ir")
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
            ) ?: error("wolinc failed to compile batch test kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x020F,
                5_000L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(0xcc, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x16, dump[0], "App A window kept its own BLUE background; dump=$dump")
            assertEquals(0x07, dump[1], "App B window kept its own YELLOW background; dump=$dump")
            assertEquals(1, dump[2], "App A completed draw; dump=$dump")
            assertEquals(1, dump[3], "App B completed draw; dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
