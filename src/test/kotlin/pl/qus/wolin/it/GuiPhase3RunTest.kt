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

        val tasksPrg = dir.resolve("app_tasks.prg")
        val tasksRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", tasksPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                Path.of("examples/gui_os/app_tasks.kt").toString(),
            ),
        )
        assertEquals(0, tasksRc, "failed to compile app_tasks.wproc")
        val tasksPayload = tasksPrg.readBytes().copyOfRange(2, tasksPrg.readBytes().size)

        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        procPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        // Pack app_tasks into Bank 9 (Wolin -> Launcher slot) AND Bank 11 (Tasks desktop icon)
        // to exercise both system menu item 1 and desktop icon double-click in REU-only mode.
        tasksPayload.copyInto(reuImage, destinationOffset = (9 shl 16) + 0x6000)
        tasksPayload.copyInto(reuImage, destinationOffset = (11 shl 16) + 0x6000)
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
                    // Click on title bar at col=6 (x=50), row=3 (y=26), drag to col=12 (x=98), row=6 (y=50).
                    inject(GuiEventType.MOUSE_DOWN, 50, 26, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_MOVE, 98, 50, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_UP, 98, 50, uword(0, GuiMod.LMB))
                    // Verify live VIC Bank 3 shows window client at (10,8) == 0x16 (row 6+2=8) and old (4,4) == desktop!
                    kout[0] = guiScreen[guiCellOffset(10, 8)]
                    kout[1] = guiBitmap[guiBitmapCellOffset(4, 4)]

                    // (b) Click inside dragged client area (origin x=80, y=64) at (92, 74) -> local (12, 10).
                    inject(GuiEventType.MOUSE_DOWN, 92, 74, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_UP, 92, 74, uword(0, GuiMod.LMB))

                    // (c) Open "File" menu on 16px bar (starts at x=50 -> col 6; 2 x 12px items -> 4 rows, y=16..47).
                    // Hover item 1 ('Quit' at localY=16..27 -> y=32..43) at y=36 and click!
                    inject(GuiEventType.MOUSE_DOWN, 56, 6, uword(0, GuiMod.LMB))
                    // Dropdown cell (6, 5) (4th row of 32px dropdown) must now be BLACK on WHITE menu color 0x01!
                    kout[2] = guiScreen[guiCellOffset(6, 5)]
                    inject(GuiEventType.MOUSE_MOVE, 56, 36, 0)
                    inject(GuiEventType.MOUSE_DOWN, 56, 36, uword(0, GuiMod.LMB))
                    // Dropdown closed: cell (6, 5) must revert to flat cyan desktop 0x00!
                    kout[3] = guiBitmap[guiBitmapCellOffset(6, 5)]

                    // (d) Click 9x9 close box on dragged title bar (col=10 -> leftX=80, row=6 -> topY=48; box at 85..93, 51..59).
                    inject(GuiEventType.MOUSE_DOWN, 88, 54, uword(0, GuiMod.LMB))
                    osSleep(4)
                    // After app destroys window on CLOSE, cell (10, 8) must revert to flat cyan desktop 0x00!
                    kout[4] = guiBitmap[guiBitmapCellOffset(10, 8)]
                    kout[15] = 0x88
                }
                osTaskExit()
                while (true) {}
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
            assertEquals(0x00, dump[1], "old footprint (4,4) reverted to flat cyan desktop 0x00")
            assertEquals(0x01, dump[2], "dropdown visible at (2,2) == BLACK on WHITE (0x01)")
            assertEquals(0x00, dump[3], "dropdown area (2,2) restored to flat cyan desktop 0x00")
            assertEquals(0x00, dump[4], "destroyed window area (10,7) restored to flat cyan desktop 0x00")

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

        val tasksPrg = dir.resolve("app_tasks.prg")
        val tasksRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", tasksPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                Path.of("examples/gui_os/app_tasks.kt").toString(),
            ),
        )
        assertEquals(0, tasksRc, "failed to compile app_tasks.wproc")
        val tasksPayload = tasksPrg.readBytes().copyOfRange(2, tasksPrg.readBytes().size)

        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        procPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        // Pack app_tasks into Bank 9 (Wolin -> Launcher slot) AND Bank 11 (Tasks desktop icon)
        // to exercise both system menu item 1 and desktop icon double-click in REU-only mode.
        tasksPayload.copyInto(reuImage, destinationOffset = (9 shl 16) + 0x6000)
        tasksPayload.copyInto(reuImage, destinationOffset = (11 shl 16) + 0x6000)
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
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc, "failed to compile tm_app.wproc")
        val procPayload = procPrg.readBytes().copyOfRange(2, procPrg.readBytes().size)

        val tasksPrg = dir.resolve("app_tasks.prg")
        val tasksRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", tasksPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                Path.of("examples/gui_os/app_tasks.kt").toString(),
            ),
        )
        assertEquals(0, tasksRc, "failed to compile app_tasks.wproc")
        val tasksPayload = tasksPrg.readBytes().copyOfRange(2, tasksPrg.readBytes().size)

        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        procPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        // Pack app_tasks into Bank 9 (Wolin -> Launcher slot) AND Bank 11 (Tasks desktop icon)
        // to exercise both system menu item 1 and desktop icon double-click in REU-only mode.
        tasksPayload.copyInto(reuImage, destinationOffset = (9 shl 16) + 0x6000)
        tasksPayload.copyInto(reuImage, destinationOffset = (11 shl 16) + 0x6000)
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

                    // Open Wolin menu on 16px bar (x=16,y=6; 3 x 12px items -> 5 rows, padTop=2)
                    // then pick "Launcher" (item 1 -> localY=14..25 -> y=30..41, click y=34).
                    // Launches Bank 9 in REU-only mode!
                    inject(GuiEventType.MOUSE_DOWN, 16, 6, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_DOWN, 16, 34, uword(0, GuiMod.LMB))
                    var waited: ubyte = 0
                    while (waited < 80 && guiScreen[guiCellOffset(5, 6)] != 0x30) {
                        osSleep(1)
                        waited++
                    }
                    kout[12] = waited

                    // Popup at col=5,row=4: 2-row Classic Mac chrome 0x01, client at row 6 (0x01), text at x=10,y=6 -> col=6,row=6,y=6.
                    kout[5] = guiScreen[guiCellOffset(5, 4)]
                    kout[6] = guiScreen[guiCellOffset(5, 6)]
                    kout[7] = guiBitmap[guiBitmapCellOffset(6, 6) + 6] | guiBitmap[guiBitmapCellOffset(6, 7)]

                    // Close popup via its title-bar 9x9 close box (col=5->x=40,row=4->y=32 -> box at 45..53, 35..43).
                    inject(GuiEventType.MOUSE_DOWN, 48, 38, uword(0, GuiMod.LMB))
                    osSleep(14)
                    // Revealed cells belong to the app window underneath (col=2..13, row=2..7 -> client rows 4..7 = 0x16).
                    kout[8] = guiScreen[guiCellOffset(5, 4)]
                    kout[9] = guiScreen[guiCellOffset(5, 6)]

                    // Verify Desktop Icon ("Tasks" at col=35..38, row=7..9):
                    // (a) Icon bitmap pixels are rendered on cyan desktop at (36, 7),
                    // (b) Double-clicking (36, 8) -> x=292, y=68 launches app_tasks.wproc (Bank 11)!
                    kout[10] = guiBitmap[guiBitmapCellOffset(36, 7) + 1]
                    inject(GuiEventType.MOUSE_DOWN, 292, 68, uword(0, GuiMod.LMB))
                    inject(GuiEventType.MOUSE_DOWN, 292, 68, uword(0, GuiMod.LMB))
                    waited = 0
                    while (waited < 60 && guiScreen[guiCellOffset(5, 4)] != 0xd0) {
                        osSleep(1)
                        waited++
                    }
                    kout[11] = guiScreen[guiCellOffset(5, 4)] // 0xd0 Task Manager reopened by desktop icon!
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
            assertEquals(0xd0, dump[5], "Task Info popup terminal title chrome color == 0xd0 (LIGHT_GREEN on BLACK)")
            assertEquals(0x30, dump[6], "Task Info popup summary header color == 0x30 (CYAN on BLACK); dump=$dump")
            assertTrue(dump[7] != 0, "Task Info popup rendered text pixels")
            assertEquals(0x16, dump[8], "popup close restores app client cell at (5,4)")
            assertEquals(0x16, dump[9], "popup close restores app client cell at (5,6)")
            assertTrue(dump[10] != 0, "Tasks desktop icon bitmap pixels rendered at (36,7)")
            assertEquals(0xd0, dump[11], "double-clicking Tasks desktop icon reopens Task Info popup")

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
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                    stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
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
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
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
                kout[0] = guiScreen[guiCellOffset(3, 4)]   // inside A (row 2+2=4): must be PAL_A 0x16
                kout[1] = guiScreen[guiCellOffset(17, 4)]  // inside B (row 2+2=4): must be PAL_B 0x07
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

    @Test fun `DrawBatch auto-flushes frames exceeding 832 bytes across multiple chunks without clipping`() {
        val dir = Files.createTempDirectory("wolinc-gui-autoflush-it")
        val stdlib = Path.of("stdlib")
        val srvPayload = buildGuiServer(dir, stdlib)

        val appSrc = dir.resolve("app_big.kt")
        appSrc.writeText(
            """
            package app.big
            import wolin.gui.*
            import wolin.os.*

            var win = GuiWindow()

            fun main() {
                win.open(col = 2, row = 2, wCols = 32, hRows = 16, title = a"BigFrame", fgBg = 0x01, chrome = 0x01)
                win.draw {
                    clear(0x01)
                    // Chunk 1 marker at client cell (0, 0) -> screen (2, 4)
                    cellColor(0, 0, 1, 1, 0x05)
                    fillRect(0, 0, 8, 8, GuiDrawMode.SET)
                    // Emit 130 x 8 B = 1,040 B of commands (> 832 B buffer) to force auto-flush
                    var i: ubyte = 0
                    while (i < 130) {
                        line(8, 8, 24, 8, GuiDrawMode.SET)
                        i++
                    }
                    // Chunk 2 marker at client cell (10, 4) -> screen (12, 8)
                    cellColor(10, 4, 1, 1, 0x07)
                    fillRect(80, 32, 8, 8, GuiDrawMode.SET)
                }
                sysSend(0, 1)
                while (true) {
                    var ev: GuiEvent
                    guiWaitEvent(ev, 0)
                }
            }
            """.trimIndent(),
        )
        val appPrg = dir.resolve("app_big.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", appPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                appSrc.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile app_big")
        val appRaw = appPrg.readBytes()
        val appPayload = appRaw.copyOfRange(2, appRaw.size)

        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        appPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x6000)
        val reuFile = dir.resolve("autoflush_reu.bin")
        reuFile.writeBytes(reuImage)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.autoflush
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun driver(arg: uword) {
                var m: uword = 0
                while (!sysRecv(0, m)) {
                    osSleep(1)
                }
                osSleep(4)
                kout[0] = guiScreen[guiCellOffset(2, 4)]             // Chunk 1 color (0x05)
                kout[1] = guiBitmap[guiBitmapCellOffset(2, 4) + 3]   // Chunk 1 pixels (0xFF)
                kout[2] = guiScreen[guiCellOffset(12, 8)]            // Chunk 2 color (0x07)
                kout[3] = guiBitmap[guiBitmapCellOffset(12, 8) + 3]  // Chunk 2 pixels (0xFF)
                // Also verify REU-stored window title ("BigFrame") rendered on title bar row 2
                var titleAny: ubyte = 0
                var c: ubyte = 14
                while (c < 22) {
                    val base: uword = guiBitmapCellOffset(c, 2)
                    titleAny = titleAny | guiBitmap[base + 5] | guiBitmap[base + 6]
                    c++
                }
                kout[4] = titleAny
                kout[15] = 0xaa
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

        val kernelPrg = dir.resolve("autoflush_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-autoflush-ir")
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
            ) ?: error("wolinc failed to compile autoflush test kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x020F,
                5_000L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(0xaa, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x05, dump[0], "Chunk 1 cellColor (0x05) preserved; dump=$dump")
            assertEquals(0xff, dump[1], "Chunk 1 fillRect pixels (0xFF) preserved; dump=$dump")
            assertEquals(0x07, dump[2], "Chunk 2 cellColor (0x07) after auto-flush preserved; dump=$dump")
            assertEquals(0xff, dump[3], "Chunk 2 fillRect pixels (0xFF) after auto-flush preserved; dump=$dump")
            assertTrue(dump[4] != 0, "REU-stored window title rendered pixels; dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `window switcher hotkey and Win menu raise completely buried windows`() {
        val dir = Files.createTempDirectory("wolinc-gui-switcher-it")
        val stdlib = Path.of("stdlib")
        val srvPayload = buildGuiServer(dir, stdlib)

        // App opens 3 identical-footprint stacked windows (WinA=0x12, WinB=0x15, WinC=0x16)
        // so WinA and WinB are 100% buried under WinC, and counts any leaked Space KEY_DOWN.
        val appSrc = dir.resolve("app_switcher.kt")
        appSrc.writeText(
            """
            package demo.app_switcher
            import wolin.gui.*
            import wolin.os.*

            var aout: ubyte[16]^0x0210

            fun main() {
                var wA = GuiWindow()
                var wB = GuiWindow()
                var wC = GuiWindow()
                wA.open(4, 3, 14, 8, a"WinA", 0x12, 0x01)
                wB.open(4, 3, 14, 8, a"WinB", 0x15, 0x01)
                wC.open(4, 3, 14, 8, a"WinC", 0x16, 0x01)
                aout[0] = 0 // leaked Space count
                aout[1] = 1 // ready
                sysSend(5, 1)
                var ev: GuiEvent
                while (true) {
                    if (guiWaitEvent(ev, 50)) {
                        if (ev.type == GuiEventType.KEY_DOWN && ev.param == 0x0020) {
                            aout[0] = aout[0] + 1
                        }
                    }
                }
            }
            """.trimIndent(),
        )
        val appPrg = dir.resolve("app_switcher.prg")
        val appRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", appPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                appSrc.toString(),
            ),
        )
        assertEquals(0, appRc, "failed to compile app_switcher.wproc")
        val appBytes = appPrg.readBytes()
        val appPayload = appBytes.copyOfRange(2, appBytes.size)

        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        packWprocPayload(appPayload, reuImage, 6)
        val reuFile = dir.resolve("switcher_reu.bin")
        reuFile.writeBytes(reuImage)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.switcher_kernel
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200
            var aout: ubyte[16]^0x0210

            fun injectKey(type: ubyte, mods: ubyte, ch: uword) {
                var ev: GuiEvent
                ev.type = type
                ev.winId = 0
                ev.x = 0
                ev.y = 0
                ev.mods = mods
                ev.param = ch
                guiInputInjectEvent(ev)
                osSleep(3)
            }

            fun injectClick(x: uword, y: ubyte) {
                var ev: GuiEvent
                ev.type = GuiEventType.MOUSE_DOWN
                ev.winId = 0
                ev.x = x
                ev.y = y
                ev.mods = GuiMod.LMB
                ev.param = uword(0, GuiMod.LMB)
                guiInputInjectEvent(ev)
                osSleep(4)
            }

            fun driver(arg: uword) {
                var msg: uword = 0
                if (sysRecv(5, msg)) {
                    osSleep(6)
                    // 0: initially WinC (0x16) is on top
                    kout[0] = guiScreen[guiCellOffset(6, 6)]

                    // 1: C=+Space cycles forward: WinA (0x12) raised from bottom to top
                    injectKey(GuiEventType.KEY_DOWN, GuiMod.CBM, 0x0020)
                    injectKey(GuiEventType.KEY_UP, 0, 0x0020)
                    osSleep(4)
                    kout[1] = guiScreen[guiCellOffset(6, 6)]

                    // 2: Ctrl+Space cycles forward: WinB (0x15) raised to top
                    injectKey(GuiEventType.KEY_DOWN, GuiMod.CTRL, 0x0020)
                    injectKey(GuiEventType.KEY_UP, GuiMod.CTRL, 0x0020)
                    osSleep(4)
                    kout[2] = guiScreen[guiCellOffset(6, 6)]

                    // 3: Shift+C=+Space cycles backward: WinB demoted, WinA (0x12) back on top
                    injectKey(GuiEventType.KEY_DOWN, GuiMod.CBM | GuiMod.SHIFT, 0x0020)
                    injectKey(GuiEventType.KEY_UP, GuiMod.CBM | GuiMod.SHIFT, 0x0020)
                    osSleep(4)
                    kout[3] = guiScreen[guiCellOffset(6, 6)]

                    // 4: Open right-aligned "Win" menu (x=258, y=6); z-order top-down is [WinA, WinC, WinB].
                    //    Item 2 (WinB) is at padTop=2 + 24..35 -> y=16+26..37 -> click (x=290, y=46).
                    injectClick(258, 6)
                    injectClick(290, 46)
                    osSleep(4)
                    kout[4] = guiScreen[guiCellOffset(6, 6)]

                    // 5: Confirm Space hotkeys were swallowed (not leaked to app)
                    kout[5] = aout[0]
                    kout[15] = 0x55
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

        val kernelPrg = dir.resolve("switcher_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-switcher-ir")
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
            ) ?: error("wolinc failed to compile switcher test kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x020F,
                5_000L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            assertEquals(0x55, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x16, dump[0], "WinC initially on top; dump=$dump")
            assertEquals(0x12, dump[1], "C=+Space raised buried WinA; dump=$dump")
            assertEquals(0x15, dump[2], "Ctrl+Space raised buried WinB; dump=$dump")
            assertEquals(0x12, dump[3], "Shift+C=+Space cycled back to WinA; dump=$dump")
            assertEquals(0x15, dump[4], "Win menu raised buried WinB directly; dump=$dump")
            assertEquals(0, dump[5], "Space hotkey was swallowed and not leaked to app; dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
