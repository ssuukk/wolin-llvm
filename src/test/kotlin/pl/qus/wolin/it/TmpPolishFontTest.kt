package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.assertEquals

class TmpPolishFontTest {
    @Test fun `render polish glyphs`() {
        val dir = Files.createTempDirectory("polish-font")
        val stdlib = Path.of("stdlib")
        val prg = dir.resolve("line.prg")
        val rc = runCli(listOf(
            "-o", prg.toString(),
            stdlib.resolve("c64/reu.kt").toString(),
            stdlib.resolve("c64/cia.kt").toString(),
            stdlib.resolve("c64/vic.kt").toString(),
            stdlib.resolve("wolin/gui/syscalls.kt").toString(),
            stdlib.resolve("wolin/gui/vic_bank3.kt").toString(),
            stdlib.resolve("wolin/gui/surface.kt").toString(),
            stdlib.resolve("wolin/gui/font_reu.kt").toString(),
            stdlib.resolve("wolin/gui/font_render.kt").toString(),
            "/tmp/test_polish_line.kt",
        ))
        assertEquals(0, rc, "compile failed")
        val reu = ByteArray(1024 * 1024)
        Path.of("examples/gui_os/sysfont.bin").readBytes().copyInto(reu, destinationOffset = 0x8000)
        val reuFile = dir.resolve("reu.bin")
        reuFile.writeBytes(reu)
        val mem = ViceRunner().run(prg, 0xc000, 0xc27f, 4000L, listOf("-reu", "-reusize", "1024", "-reuimage", reuFile.toString()))
        val d = mem.map { it.toInt() and 0xff }
        Files.write(dir.resolve("rows.bin"), mem)
        println("LINE dump ${dir.resolve("rows.bin")} sentinel=${d[319]}")
        assertEquals(0x77, d[319])
    }
}
