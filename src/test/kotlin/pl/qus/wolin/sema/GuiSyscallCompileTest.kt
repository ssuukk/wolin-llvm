package pl.qus.wolin.sema

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pl.qus.wolin.driver.runCli

class GuiSyscallCompileTest {

    private fun guiKernelInputs(main: Path): List<Path> {
        val stdlib = Path.of("stdlib")
        return listOf(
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
            main,
        )
    }

    @Test fun `--os-gui-kernel emits gui_syscalls at 0x0930 alongside 0x0900 OS syscalls`() {
        val dir = Files.createTempDirectory("wolinc-gui-syscall-kernel")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package demo.gui
            import wolin.gui.*
            import wolin.os.*

            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    osSpawn(guiInputTask, 0, 6)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("gui_kernel.prg")
        val rc = runCli(
            listOf("--os-gui-kernel", "-o", prg.toString()) + guiKernelInputs(main).map { it.toString() },
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("gui_kernel.prg.map").readText()
        assertTrue(Regex("""\n\s*900\s+900\s+.*__wolin_os_syscalls""").containsMatchIn(map), map)
        assertTrue(Regex("""\n\s*930\s+930\s+.*__wolin_gui_syscalls""").containsMatchIn(map), map)
        assertTrue(map.contains("wolin.gui.syscall_impl.sysGuiWaitEventImpl"), map)
        assertTrue(map.contains("wolin.gui.syscall_impl.sysGuiPollEventImpl"), map)
        assertTrue(map.contains("wolin.gui.syscall_impl.sysGuiPostUserEventImpl"), map)
        assertTrue(map.contains("wolin.gui.syscall_impl.sysGuiInputCtrlImpl"), map)
    }

    @Test fun `standalone --os-gui-proc compiles with guiWaitEvent and guiPollEvent`() {
        val dir = Files.createTempDirectory("wolinc-gui-syscall-proc")
        val main = dir.resolve("app.kt")
        main.writeText(
            """
            package demo.gui_app
            import wolin.gui.*
            import wolin.os.*

            fun main() {
                var ev: GuiEvent
                if (guiWaitEvent(ev, 5)) {
                    sysGuiPostUserEvent(sysCurrentTask(), ev.param)
                }
                guiPollEvent(ev)
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("app.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", prg.toString(),
                "stdlib/wolin/os/syscalls.kt",
                "stdlib/wolin/gui/syscalls.kt",
                main.toString(),
            ),
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("app.prg.map").readText()
        assertFalse(map.contains("__wolin_gui_syscalls"), map)
    }
}
