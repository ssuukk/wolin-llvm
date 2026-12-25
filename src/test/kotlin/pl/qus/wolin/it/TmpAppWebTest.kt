package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.io.path.writeBytes

class TmpAppWebTest {
    @Test fun `app web layout preserves polish utf8`() {
        val dir = Files.createTempDirectory("appweb-polish")
        val stdlib = Path.of("stdlib")
        val prg = dir.resolve("p.prg")
        val rc = runCli(listOf(
            "-o", prg.toString(),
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
            "/tmp/app_web_test_copy.kt",
            "/tmp/app_web_entry.kt",
        ))
        assertEquals(0, rc, "compile failed")
        val reuFile = dir.resolve("reu.bin")
        reuFile.writeBytes(ByteArray(1024 * 1024))
        val mem = ViceRunner().run(prg, 0xc000, 0xc0ff, 4000L, listOf("-reu", "-reusize", "1024", "-reuimage", reuFile.toString()))
        val d = mem.map { it.toInt() and 0xff }
        println("APPWEB sentinel=${d[255]} docLen=${d[0] or (d[1] shl 8)} lines=${d[2]} trunc=${d[3]}")
        for (li in 0 until 4) {
            val o = 4 + li*4
            val st = d[o] or (d[o+1] shl 8)
            println("APPWEB line$li start=$st len=${d[o+2]} flags=${d[o+3]}")
        }
        val sb = StringBuilder()
        for (i in 0 until 96) sb.append("%02X ".format(d[32+i]))
        println("DOC: $sb")
        val b2 = StringBuilder()
        for (i in 0 until 48) b2.append("%02X ".format(d[128+i]))
        println("BATCH pos=${d[200] or (d[201] shl 8)}: $b2")
        assertEquals(0x77, d[255])
    }
}
