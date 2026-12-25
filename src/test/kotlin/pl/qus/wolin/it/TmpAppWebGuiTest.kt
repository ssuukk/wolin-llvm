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

class TmpAppWebGuiTest {
    private fun buildGuiServer(dir: Path, stdlib: Path): ByteArray {
        val srvSrc = dir.resolve("gui_server.kt")
        srvSrc.writeText("""
            package wolin.gui.server_app
            import wolin.gui.*
            fun main() { guiServerRun() }
        """.trimIndent())
        val srvPrg = dir.resolve("gui_server.prg")
        val rc = runCli(listOf(
            "--os-gui-proc", "-o", srvPrg.toString(),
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
        ))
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
        } else 0
        payload.copyInto(reuImage, destinationOffset = (bank shl 16) + 0x6000, startIndex = 0, endIndex = resLen)
        if (extLen > 0) {
            payload.copyInto(reuImage, destinationOffset = (bank shl 16) + 0xc000, startIndex = resLen, endIndex = resLen + extLen)
        }
    }
    @Test fun `actual app_web renders wikipedia polish in OS`() {
        val dir = Files.createTempDirectory("polish-gui-os")
        val stdlib = Path.of("stdlib")
        val srvPayload = buildGuiServer(dir, stdlib)
        val appPrg = dir.resolve("app.prg")
        val appRc = runCli(listOf(
            "--os-gui-proc", "-o", appPrg.toString(),
            stdlib.resolve("c64/reu.kt").toString(),
            stdlib.resolve("c64/cia.kt").toString(),
            stdlib.resolve("c64/vic.kt").toString(),
            stdlib.resolve("wolin/os/syscalls.kt").toString(),
            stdlib.resolve("wolin/gui/syscalls.kt").toString(),
            stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
            stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
            stdlib.resolve("wolin/gui/client/batch.kt").toString(),
            stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
            stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
            stdlib.resolve("wolin/gui/client/widget.kt").toString(),
            stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
            stdlib.resolve("wolin/gui/client/controls.kt").toString(),
            stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
            stdlib.resolve("wolin/gui/client/web_doc.kt").toString(),
            "/tmp/app_web_gui_test.kt",
            "/tmp/app_web_gui_entry.kt",
        ))
        assertEquals(0, appRc, "failed to compile app")
        val appPayload = appPrg.readBytes().copyOfRange(2, appPrg.readBytes().size)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText("""
            package demo.polish_kernel
            import wolin.gui.*
            import wolin.os.*
            fun main() {
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val srvBank: ubyte = osAllocProcBank()
                    if (srvBank == 5) osLoadProcessFromReu(srvBank, 5)
                    val appBank: ubyte = osAllocProcBank()
                    if (appBank == 6) osLoadProcessFromReu(appBank, 2)
                    osStart()
                }
                while (true) {}
            }
        """.trimIndent())
        val kernelPrg = dir.resolve("kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-polish-gui-ir")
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
        val linked = compileToPrgFile(inputs = inputs, output = kernelPrg, sdk = sdk, workDir = workDir, osGuiKernel = true)
        assertTrue(linked != null && linked.isNotEmpty())

        val reuImage = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reuImage, destinationOffset = 0x8000)
        packWprocPayload(srvPayload, reuImage, 5)
        packWprocPayload(appPayload, reuImage, 6)
        Path.of("/tmp/full_tags.bin").readBytes().copyInto(reuImage, destinationOffset = (7 shl 16))
        Path.of("/tmp/full_blocks.bin").readBytes().copyInto(reuImage, destinationOffset = (7 shl 16) + 0x1000)
        Path.of("/tmp/full_links.bin").readBytes().copyInto(reuImage, destinationOffset = (7 shl 16) + 0x8000)
        val reuFile = dir.resolve("reu.bin")
        reuFile.writeBytes(reuImage)
        val mem = ViceRunner().run(
            kernelPrg, 0xe000, 0xffcf, 12000L,
            listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
        )
        val d = mem.map { it.toInt() and 0xff }
        val bmp = dir.resolve("bmp.bin")
        Files.write(bmp, mem.copyOfRange(0, 0x1f40))
        println("POLISHGUI sig=${d[0x1fc0]} wid=${d[0x1fc1]} bmp=$bmp nonzero=${d.take(0x1f40).count { it != 0 }}")
        assertEquals(0x77, d[0x1fc0])
    }
}
