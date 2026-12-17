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
 * Phase 1 integration test: hardware cursor sprites (Sprites 0+1), 50 Hz
 * CIA1/1351 input driver task, MOUSE_MOVE coalescing, and blocking
 * guiWaitEvent / timeout across the $0930 GUI syscall boundary from a $6000
 * --os-gui-proc process.
 */
class GuiPhase1RunTest {

    @Test fun `hardware cursor, 50 Hz input driver, MOUSE_MOVE coalescing, and blocking guiWaitEvent work end to end`() {
        val dir = Files.createTempDirectory("wolinc-gui-phase1-it")
        val stdlib = Path.of("stdlib")

        // 1. Build standalone --os-gui-proc app that tests timeout + blocking event delivery.
        val procSrc = dir.resolve("event_app.kt")
        procSrc.writeText(
            """
            package app.gui_events
            import wolin.gui.*
            import wolin.os.*

            var out: ubyte[16]^0x0210

            fun main() {
                var ev: GuiEvent
                // 1. Timeout test: queue is empty, must return false after 2 ticks.
                val timedOut: bool = !guiWaitEvent(ev, 2)
                out[0] = if (timedOut) 1 else 0

                // Signal supervisor on mailbox 3 that we are ready for events.
                sysSend(3, uword(0, sysCurrentTask()))

                // 2. Receive coalesced MOUSE_MOVE event (must be latest coords (55, 66)).
                if (guiWaitEvent(ev, 25)) {
                    out[1] = ev.type
                    out[2] = ev.x.lo
                    out[3] = ev.y
                    out[4] = ev.mods
                }

                // 3. Receive KEY_DOWN('A') event.
                if (guiWaitEvent(ev, 25)) {
                    out[5] = ev.type
                    out[6] = ev.param.lo
                }

                // 4. Receive USER(0xBEEF) event.
                if (guiWaitEvent(ev, 25)) {
                    out[7] = ev.type
                    out[8] = ev.param.lo
                    out[9] = ev.param.hi
                }

                // 5. Queue must now be empty on non-blocking poll.
                out[10] = if (!guiPollEvent(ev)) 1 else 0
                out[15] = 0x55

                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val procPrg = dir.resolve("event_app.prg")
        val procRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", procPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc, "failed to compile Phase 1 --os-gui-proc test app")

        val procPayload = procPrg.readBytes().copyOfRange(2, procPrg.readBytes().size)
        val reuImage = ByteArray(1024 * 1024)
        procPayload.copyInto(reuImage, destinationOffset = (5 shl 16) + 0x6000)
        val reuFile = dir.resolve("gui_p1_reu.bin")
        reuFile.writeBytes(reuImage)

        // 2. Build resident --os-gui-kernel testing cursor sprites, input driver, and event dispatch.
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_phase1
            import c64.vic.*
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun supervisor(arg: uword) {
                // Wait for input driver to initialize cursor sprites.
                osSleep(2)

                // Move cursor to (280, 120) -> hardware X = 304 (0x130, MSB set), Y = 170.
                guiCursorSetPos(280, 120)
                kout[0] = sprite0X
                kout[1] = sprite0Y
                kout[2] = spriteXHigh & 0x03
                kout[3] = spriteEnable & 0x03
                kout[4] = guiSpritePtrs[0]
                kout[5] = guiSpritePtrs[1]

                // Switch cursor shape to BUSY -> pointers 18 / 19.
                guiCursorSetShape(CursorShape.BUSY)
                kout[6] = guiSpritePtrs[0]
                kout[7] = guiSpritePtrs[1]

                // Wait for GUI app to finish its timeout test and report its tid.
                var msg: uword = 0
                if (sysRecv(3, msg)) {
                    val appTid: ubyte = msg.lo
                    // Post 3 consecutive MOUSE_MOVE events; queue must coalesce them to 1!
                    var m: GuiEvent
                    m.type = GuiEventType.MOUSE_MOVE
                    m.winId = 1
                    m.x = 10
                    m.y = 20
                    m.mods = GuiMod.LMB
                    m.param = 0
                    guiPostToTask(appTid, m)

                    m.x = 30
                    m.y = 40
                    guiPostToTask(appTid, m)

                    m.x = 55
                    m.y = 66
                    guiPostToTask(appTid, m)

                    kout[8] = guiTaskQueueCount(appTid) // expect 1 (coalesced!)

                    // Post KEY_DOWN('A' = 0x41).
                    var k: GuiEvent
                    k.type = GuiEventType.KEY_DOWN
                    k.winId = 1
                    k.x = 0
                    k.y = 0
                    k.mods = GuiMod.SHIFT
                    k.param = 0x0041
                    guiPostToTask(appTid, k)

                    // Yield 2 ticks so app consumes MOUSE_MOVE + KEY_DOWN and blocks in guiWaitEvent,
                    // then wake it directly with sysGuiPostUserEvent(0xBEEF).
                    osSleep(2)
                    sysGuiPostUserEvent(appTid, 0xbeef)
                }

                // Wait for app to consume everything and verify input task kept running.
                osSleep(6)
                kout[9] = if (osTicks() >= 8) 1 else 0
                kout[15] = 0x77

                while (true) {
                    osYield()
                }
            }

            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val bank: ubyte = osAllocProcBank()
                    if (bank == 5) {
                        osLoadProcessFromReu(bank, 2)
                    }
                    osSpawn(guiInputTask, 0, 6)
                    osSpawn(supervisor, 0, 3)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_p1_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-p1-ir")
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
            ) ?: error("wolinc failed to compile Phase 1 kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x021F,
                3_500L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            val dump = mem.map { it.toInt() and 0xff }
            // Kernel report at $0200..$020F
            assertEquals(0x77, dump[15], "kernel sentinel missing; dump=$dump")
            assertEquals(0x30, dump[0], "sprite0X for x=280 (+24 = 304 = 0x130)")
            assertEquals(170, dump[1], "sprite0Y for y=120 (+50 = 170)")
            assertEquals(0x03, dump[2], "spriteXHigh bits 0..1 set for x+24 >= 256")
            assertEquals(0x03, dump[3], "sprites 0+1 enabled")
            assertEquals(16, dump[4], "arrow fill sprite ptr 16")
            assertEquals(17, dump[5], "arrow outline sprite ptr 17")
            assertEquals(18, dump[6], "busy fill sprite ptr 18")
            assertEquals(19, dump[7], "busy outline sprite ptr 19")
            assertEquals(1, dump[8], "3 consecutive MOUSE_MOVE events must coalesce to count=1")
            assertEquals(1, dump[9], "50 Hz ticks kept running cleanly")

            // App report at $0210..$021F
            assertEquals(0x55, dump[16 + 15], "app sentinel missing; dump=$dump")
            assertEquals(1, dump[16 + 0], "guiWaitEvent timeout must return false")
            assertEquals(3, dump[16 + 1], "event 1 type == MOUSE_MOVE (3)")
            assertEquals(55, dump[16 + 2], "coalesced MOUSE_MOVE x == 55")
            assertEquals(66, dump[16 + 3], "coalesced MOUSE_MOVE y == 66")
            assertEquals(1, dump[16 + 4], "coalesced MOUSE_MOVE mods == LMB (1)")
            assertEquals(4, dump[16 + 5], "event 2 type == KEY_DOWN (4)")
            assertEquals(0x41, dump[16 + 6], "KEY_DOWN char == 'A' (0x41)")
            assertEquals(12, dump[16 + 7], "event 3 type == USER (12)")
            assertEquals(0xef, dump[16 + 8], "USER param.lo == 0xEF")
            assertEquals(0xbe, dump[16 + 9], "USER param.hi == 0xBE")
            assertEquals(1, dump[16 + 10], "guiPollEvent on empty queue must return false")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
