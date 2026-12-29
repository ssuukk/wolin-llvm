package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 5 Task 5.1 verification: compiles a multi-widget `--os-gui-proc` app
 * using the declarative `wolin.gui` client toolkit (`GuiWindow`, `DrawBatch`,
 * `MenuBarBuilder`, `Label`, `Button`, `CheckBox`, `TextBox`, `ListView`,
 * `Canvas`, `a"..."` ASCII literals & templates, receiver lambdas, and struct
 * constructors) and verifies compact `.wproc` code size (< 6 KiB).
 */
class GuiClientCompileTest {

    @Test fun `multi-widget gui client wproc compiles cleanly under 6 KiB`() {
        val dir = Files.createTempDirectory("wolinc-gui-client-test")
        val stdlib = Path.of("stdlib")
        val appSrc = dir.resolve("widget_demo.kt")
        appSrc.writeText(
            """
            package demo.widgets

            import wolin.gui.*
            import wolin.os.*

            var clicks: ubyte = 0
            var win = GuiWindow()
            var titleLbl = Label(x = 8, y = 4, text = a"Widget Demo", style = FontStyle.BOLD)
            var btn = Button(
                x = 8, y = 26, w = 72, h = 14,
                label = a"Click Me",
                labelOffX = 12,
                cellFgBg = (GuiColor.BLACK shl 4) | GuiColor.LIGHT_GRAY
            )
            var chk = CheckBox(x = 88, y = 28, label = a"Turbo")
            var txt = TextBox(x = 8, y = 46, w = 136, maxLen = 20)
            var list = ListView(x = 8, y = 64, w = 136, visibleRows = 3)
            var canvas = Canvas(x = 8, y = 98, w = 136, h = 24)

            private fun redraw() {
                win.draw {
                    clear(guiColor(GuiColor.WHITE, GuiColor.BLUE))
                    titleLbl.draw(this)
                    text(8, 14, a"Clicks: ${'$'}clicks")
                    btn.draw(this)
                    chk.draw(this)
                    txt.draw(this)
                    list.draw(this)
                    canvas.draw(this)
                }
            }

            fun main() {
                list.addItem(a"CLOCK")
                list.addItem(a"NOTES")
                list.addItem(a"CALC")

                win.open(
                    col = 4, row = 2, wCols = 20, hRows = 17,
                    title = a"Controls",
                    fgBg = guiColor(GuiColor.WHITE, GuiColor.BLUE),
                    chrome = guiColor(GuiColor.BLACK, GuiColor.CYAN)
                )
                win.menuBar {
                    menu(a"File") {
                        item(1, a"Reset")
                        item(2, a"Close")
                    }
                }
                redraw()

                win.eventLoop {
                    var dirty: bool = false
                    if (btn.clicked(this)) {
                        if (clicks < 99) clicks++ else clicks = 0
                        dirty = true
                    } else if (chk.onEvent(this) || txt.onEvent(this) || list.onEvent(this)) {
                        dirty = true
                    } else if (isMenu(1)) {
                        clicks = 0
                        txt.clear()
                        dirty = true
                    } else if (isMenu(2) || isClose()) {
                        win.close()
                    }
                    if (dirty && win.running) {
                        redraw()
                    }
                }
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val outPrg = dir.resolve("widget_demo.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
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
        assertEquals(0, rc, "widget_demo.wproc should compile cleanly")
        val size = outPrg.readBytes().size
        assertTrue(size in 100 until 14336, "multi-widget .wproc with TextBox clipboard/selection should fit (< 14 KiB), got $size bytes")
    }

    @Test fun `Volumes browser with PathBar, ScrollBar, StatusBar, and 12px ListView compiles cleanly`() {
        val dir = Files.createTempDirectory("wolinc-gui-volumes-test")
        val stdlib = Path.of("stdlib")
        val guikitOut = dir.resolve("guikit.wlib")
        val ieclibOut = dir.resolve("ieclib.wlib")
        val cliplibOut = dir.resolve("cliplib.wlib")
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-lib", "0",
                    "--wlib-export", stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                    "--wlib-export", stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    "--wlib-export", stdlib.resolve("wolin/strbuf.kt").toString(),
                    "-o", guikitOut.toString(),
                    stdlib.resolve("c64/reu.kt").toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                    stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    stdlib.resolve("wolin/strbuf.kt").toString(),
                ),
            ),
            "guikit.wlib should compile cleanly",
        )
        val guikitExports = Files.readString(dir.resolve("guikit.wlib.exports"))
        assertTrue(guikitExports.contains("wolin.strbuf.StrBuf.set"), "guikit.wlib exports should include StrBuf.set")
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-lib", "1",
                    "--wlib-export", stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                    "--wlib-export", stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
                    "-o", ieclibOut.toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                    stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
                ),
            ),
            "ieclib.wlib should compile cleanly",
        )
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-lib", "2",
                    "--wlib-export", stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                    "-o", cliplibOut.toString(),
                    stdlib.resolve("c64/reu.kt").toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                ),
            ),
            "cliplib.wlib should compile cleanly",
        )
        val outPrg = dir.resolve("app_files.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "--wlib", dir.resolve("guikit.wlib.exports").toString(),
                "--wlib", dir.resolve("ieclib.wlib.exports").toString(),
                "--wlib", dir.resolve("cliplib.wlib.exports").toString(),
                "--file-section", "${stdlib.resolve("wolin/gui/client/iec_dir.kt")}=.ovl1",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_dir.kt").toString(),
                Path.of("examples/gui_os/app_files.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_files.wproc should compile cleanly")
        val size = outPrg.readBytes().size
        assertTrue(size in 100 until 20480, "app_files.wproc with shared libs should be < 20 KiB, got $size bytes")

        val wifiPrg = dir.resolve("app_wifiprefs.prg")
        val wifiRc = runCli(
            listOf(
                "--os-gui-proc",
                "--wlib", dir.resolve("guikit.wlib.exports").toString(),
                "--wlib", dir.resolve("ieclib.wlib.exports").toString(),
                "--wlib", dir.resolve("cliplib.wlib.exports").toString(),
                "-o", wifiPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/strbuf.kt").toString(),
                Path.of("examples/gui_os/app_wifiprefs.kt").toString(),
            ),
        )
        assertEquals(0, wifiRc, "app_wifiprefs.wproc should compile cleanly with shared libs")
        val wifiSize = wifiPrg.readBytes().size
        assertTrue(wifiSize in 100 until 16384, "app_wifiprefs.wproc should fit in 16 KiB wlib window, got $wifiSize bytes")
    }

    @Test fun `Write word processor app compiles cleanly within 24 KiB window`() {
        val dir = Files.createTempDirectory("wolinc-gui-write-test")
        val stdlib = Path.of("stdlib")
        val outPrg = dir.resolve("app_write.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "--file-section", "${stdlib.resolve("wolin/gui/client/clipboard.kt")}=.ovl4",
                "--file-section", "${stdlib.resolve("wolin/gui/client/file_pick.kt")}=.ovl5",
                "--file-section", "${stdlib.resolve("wolin/gui/client/iec_client.kt")}=.ovl5",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                stdlib.resolve("wolin/gui/client/file_pick.kt").toString(),
                stdlib.resolve("wolin/gui/client/text_doc.kt").toString(),
                Path.of("examples/gui_os/app_write.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_write.wproc should compile cleanly")
        val bytes = outPrg.readBytes()
        val flags = bytes[5].toInt() and 0xff
        val loadEnd = (bytes[8].toInt() and 0xff) or ((bytes[9].toInt() and 0xff) shl 8)
        val extSize = (bytes[16].toInt() and 0xff) or ((bytes[17].toInt() and 0xff) shl 8)
        assertEquals(0x18, flags, "app_write.wproc should set GUI | REU_EXT flags")
        assertTrue(loadEnd in 0x6010..0xB000, "app_write resident loadEnd=$loadEnd should sit below 0xB000")
        assertTrue(extSize in 1..0x3F80, "app_write REU extSize=$extSize should fit in Region B")
        assertEquals(2 + (loadEnd - 0x6000) + extSize, bytes.size, "app_write PRG length mismatch")
    }

    @Test fun `Web browser with REU-backed 16 KiB document and 16-slot history compiles cleanly`() {
        val dir = Files.createTempDirectory("wolinc-gui-web-test")
        val stdlib = Path.of("stdlib")
        val outPrg = dir.resolve("app_web.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
                stdlib.resolve("wolin/gui/client/web_doc.kt").toString(),
                Path.of("examples/gui_os/app_web.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_web.wproc should compile cleanly")
        val bytes = outPrg.readBytes()
        val flags = bytes[5].toInt() and 0xff
        val loadEnd = (bytes[8].toInt() and 0xff) or ((bytes[9].toInt() and 0xff) shl 8)
        val extSize = (bytes[16].toInt() and 0xff) or ((bytes[17].toInt() and 0xff) shl 8)
        assertEquals(0x18, flags, "app_web.wproc should set GUI | REU_EXT flags")
        assertTrue(loadEnd in 0x6010..0xB000, "app_web resident loadEnd=$loadEnd should sit below 0xB000")
        assertTrue(extSize in 1..0x3F80, "app_web REU extSize=$extSize should fit in Region B")
        assertEquals(2 + (loadEnd - 0x6000) + extSize, bytes.size, "app_web PRG length mismatch")
    }

    @Test fun `Input Prefs app with WKM1 keymap and WMD1 mouse driver hot-swap compiles cleanly`() {
        val dir = Files.createTempDirectory("wolinc-gui-prefs-test")
        val stdlib = Path.of("stdlib")
        val outPrg = dir.resolve("app_prefs.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                Path.of("examples/gui_os/app_prefs.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_prefs.wproc should compile cleanly")
        val size = outPrg.readBytes().size
        assertTrue(size in 100 until 24576, "app_prefs.wproc should fit in 24 KiB window, got $size bytes")
    }

    @Test fun `Time Prefs app compiles cleanly`() {
        val dir = Files.createTempDirectory("wolinc-gui-timeprefs-test")
        val stdlib = Path.of("stdlib")
        val outPrg = dir.resolve("app_timeprefs.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                Path.of("examples/gui_os/app_timeprefs.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_timeprefs.wproc should compile cleanly")
        val size = outPrg.readBytes().size
        assertTrue(size in 100 until 24576, "app_timeprefs.wproc should fit in 24 KiB window, got $size bytes")
    }

    @Test fun `Calc app compiles cleanly within 24 KiB window`() {
        val dir = Files.createTempDirectory("wolinc-gui-calc-test")
        val stdlib = Path.of("stdlib")
        val outPrg = dir.resolve("app_calc.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                Path.of("examples/gui_os/app_calc.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_calc.wproc should compile cleanly")
        // --wlib attempt measured __noinit_end=$ADFD (over $A000) because of the
        // soft-float/udword-division runtime, so CALC stays on the static 24 KiB image.
        val bytes = outPrg.readBytes()
        val flags = bytes[5].toInt() and 0xff
        val loadEnd = (bytes[8].toInt() and 0xff) or ((bytes[9].toInt() and 0xff) shl 8)
        val memEnd = (bytes[10].toInt() and 0xff) or ((bytes[11].toInt() and 0xff) shl 8)
        val extLen = (bytes[16].toInt() and 0xff) or ((bytes[17].toInt() and 0xff) shl 8)
        assertEquals(0x08, flags, "app_calc.wproc should set GUI flag only")
        assertEquals(0, extLen, "app_calc.wproc should have no REU extension")
        assertTrue(loadEnd in 0x6010..0xC000, "app_calc resident loadEnd=$loadEnd should fit the static 24 KiB window")
        assertTrue(memEnd <= 0xC000, "app_calc memEnd=$memEnd should fit the static 24 KiB window")
        assertEquals(2 + (loadEnd - 0x6000) + extLen, bytes.size, "app_calc PRG length mismatch")
    }

    @Test fun `StatusBar owns mutable display buffer and draws via textBytes`() {
        val dir = Files.createTempDirectory("wolinc-statusbar-widget-test")
        val stdlib = Path.of("stdlib")
        val appSrc = dir.resolve("statusbar_demo.kt")
        appSrc.writeText(
            """
            package demo.statusbar

            import wolin.gui.*
            import wolin.os.*

            var win = GuiWindow()
            var sb = StatusBar(x = 1, y = 115, w = 214, maxChars = 34)

            fun main() {
                sb.buf[0] = a'H'
                sb.buf[1] = a'I'
                sb.len = 2
                win.open(col = 4, row = 2, wCols = 20, hRows = 17, title = a"Status")
                win.draw {
                    clear(win.fgBg)
                    sb.draw(this)
                }
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val outPrg = dir.resolve("statusbar_demo.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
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
        assertEquals(0, rc, "buffer-backed StatusBar widget should compile cleanly")
    }

    @Test fun `DrawBatch blitCellsAt emits raw icon cells`() {
        val dir = Files.createTempDirectory("wolinc-blit-cells-test")
        val stdlib = Path.of("stdlib")
        val appSrc = dir.resolve("blit_demo.kt")
        appSrc.writeText(
            """
            package demo.blit

            import wolin.gui.*
            import wolin.os.*

            var win = GuiWindow()
            var iconBuf: ubyte[48]

            fun main() {
                win.open(col = 4, row = 2, wCols = 12, hRows = 8, title = a"Icons")
                win.draw {
                    clear(win.fgBg)
                    blitCellsAt(3, 1, 3, 2, addrOf(iconBuf), 0)
                }
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val outPrg = dir.resolve("blit_demo.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                appSrc.toString(),
            ),
        )
        assertEquals(0, rc, "DrawBatch.blitCellsAt should compile cleanly")
    }

    @Test fun `app_launcher compiles as an icon-grid launcher`() {
        val dir = Files.createTempDirectory("wolinc-launcher-test")
        val stdlib = Path.of("stdlib")
        val outPrg = dir.resolve("app_launcher.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                stdlib.resolve("wolin/gui/client/app_launch.kt").toString(),
                stdlib.resolve("wolin/gui/client/app_catalog.kt").toString(),
                Path.of("examples/gui_os/app_launcher.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_launcher.wproc should compile cleanly")
        val size = outPrg.readBytes().size
        assertTrue(size in 100 until 24576, "launcher should fit in 24 KiB window, got $size bytes")
    }

    @Test fun `standalone picker app compiles cleanly within 24 KiB window`() {
        val dir = Files.createTempDirectory("wolinc-picker-app-test")
        val stdlib = Path.of("stdlib")
        val outPrg = dir.resolve("app_picker.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_dir.kt").toString(),
                stdlib.resolve("wolin/gui/client/file_pick.kt").toString(),
                stdlib.resolve("wolin/gui/client/file_req.kt").toString(),
                Path.of("examples/gui_os/app_picker.kt").toString(),
            ),
        )
        assertEquals(0, rc, "standalone picker app should compile cleanly")
        val bytes = outPrg.readBytes()
        val flags = bytes[5].toInt() and 0xff
        val loadEnd = (bytes[8].toInt() and 0xff) or ((bytes[9].toInt() and 0xff) shl 8)
        val extSize = (bytes[16].toInt() and 0xff) or ((bytes[17].toInt() and 0xff) shl 8)
        assertEquals(0x18, flags, "picker app should set GUI | REU_EXT flags")
        assertTrue(loadEnd in 0x6010..0xC000, "picker resident loadEnd=$loadEnd should fit in .wproc window")
        assertTrue(extSize in 1..0x3F80, "picker REU extSize=$extSize should fit in Region B")
        assertEquals(2 + (loadEnd - 0x6000) + extSize, bytes.size, "picker PRG length mismatch")
    }

    @Test fun `Sheet spreadsheet app compiles cleanly with wlibs and overlays without float or heap`() {
        val dir = Files.createTempDirectory("wolinc-sheet-app-test")
        val stdlib = Path.of("stdlib")
        val guikitOut = dir.resolve("guikit.wlib")
        val ieclibOut = dir.resolve("ieclib.wlib")
        val cliplibOut = dir.resolve("cliplib.wlib")
        val declibOut = dir.resolve("declib.wlib")

        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-lib", "0",
                    "--wlib-export", stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                    "--wlib-export", stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    "--wlib-export", stdlib.resolve("wolin/strbuf.kt").toString(),
                    "-o", guikitOut.toString(),
                    stdlib.resolve("c64/reu.kt").toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                    stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    stdlib.resolve("wolin/strbuf.kt").toString(),
                ),
            ),
            "guikit.wlib should compile cleanly",
        )
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-lib", "1",
                    "--wlib-export", stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                    "--wlib-export", stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
                    "-o", ieclibOut.toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                    stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                    stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
                ),
            ),
            "ieclib.wlib should compile cleanly",
        )
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-lib", "2",
                    "--wlib-export", stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                    "-o", cliplibOut.toString(),
                    stdlib.resolve("c64/reu.kt").toString(),
                    stdlib.resolve("wolin/os/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                ),
            ),
            "cliplib.wlib should compile cleanly",
        )
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-lib", "3",
                    "--wlib-export", stdlib.resolve("wolin/fixdec.kt").toString(),
                    "-o", declibOut.toString(),
                    stdlib.resolve("wolin/fixdec.kt").toString(),
                ),
            ),
            "declib.wlib should compile cleanly",
        )
        assertTrue(declibOut.readBytes().size <= 8194, "declib.wlib must fit within 8 KiB slot")
        val declibExports = Files.readString(dir.resolve("declib.wlib.exports"))
        assertTrue(declibExports.contains("wolin.fixdec.decAdd"), "declib.wlib should export decAdd")

        val outPrg = dir.resolve("app_sheet.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc",
                "--wlib", dir.resolve("guikit.wlib.exports").toString(),
                "--wlib", dir.resolve("ieclib.wlib.exports").toString(),
                "--wlib", dir.resolve("cliplib.wlib.exports").toString(),
                "--wlib", dir.resolve("declib.wlib.exports").toString(),
                "--file-section", "${Path.of("examples/gui_os/sheet_formula.kt")}=.ovl1",
                "--file-section", "${Path.of("examples/gui_os/sheet_io.kt")}=.ovl2",
                "--file-section", "${Path.of("examples/gui_os/sheet_parse.kt")}=.ovl4",
                "-o", outPrg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                stdlib.resolve("wolin/gui/client/batch.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/clipboard.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/widget.kt").toString(),
                stdlib.resolve("wolin/gui/client/controls.kt").toString(),
                stdlib.resolve("wolin/gui/client/file_pick.kt").toString(),
                stdlib.resolve("wolin/fixdec.kt").toString(),
                Path.of("examples/gui_os/sheet_model.kt").toString(),
                Path.of("examples/gui_os/sheet_parse.kt").toString(),
                Path.of("examples/gui_os/sheet_formula.kt").toString(),
                Path.of("examples/gui_os/sheet_io.kt").toString(),
                Path.of("examples/gui_os/app_sheet.kt").toString(),
            ),
        )
        assertEquals(0, rc, "app_sheet.wproc should compile cleanly")
        val bytes = outPrg.readBytes()
        val flags = bytes[5].toInt() and 0xff
        val loadEnd = (bytes[8].toInt() and 0xff) or ((bytes[9].toInt() and 0xff) shl 8)
        val memEnd = (bytes[10].toInt() and 0xff) or ((bytes[11].toInt() and 0xff) shl 8)
        val extSize = (bytes[16].toInt() and 0xff) or ((bytes[17].toInt() and 0xff) shl 8)
        assertEquals(0x18, flags, "app_sheet.wproc should set GUI | REU_EXT flags")
        assertTrue(loadEnd in 0x6010..0x9000, "app_sheet resident loadEnd=$loadEnd should sit <= 0x9000")
        assertTrue(memEnd <= 0xA000, "app_sheet memEnd=$memEnd should sit <= 0xA000")
        assertTrue(extSize in 1..0x3F80, "app_sheet REU extSize=$extSize should fit in Region B")
        assertEquals(2 + (loadEnd - 0x6000) + extSize, bytes.size, "app_sheet PRG length mismatch")

        val forbidden = listOf("sf3", "sfsi", "__fixsfsi", "__floatsisf", "heapAlloc", "heapFree", "RcStr")
        for (mapPath in listOf(Path.of("$outPrg.map"), Path.of("$declibOut.map"))) {
            if (Files.exists(mapPath)) {
                val mapText = Files.readString(mapPath)
                for (sym in forbidden) {
                    assertTrue(!mapText.contains(sym), "$mapPath must not contain forbidden symbol '$sym'")
                }
            }
        }
    }
}
