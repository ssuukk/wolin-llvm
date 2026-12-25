package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.assertEquals

class TmpRealWebTest {
    @Test fun `render real wikipedia blocks through app web doc`() {
        val dir = Files.createTempDirectory("realweb")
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
            "/tmp/app_web_real_test.kt",
            "/tmp/app_web_real_entry.kt",
        ))
        assertEquals(0, rc, "compile failed")
        val reu = ByteArray(1024 * 1024)
        Path.of("/tmp/full_tags.bin").readBytes().copyInto(reu, destinationOffset = (3 shl 16))
        Path.of("/tmp/full_blocks.bin").readBytes().copyInto(reu, destinationOffset = (3 shl 16) + 0x1000)
        val reuFile = dir.resolve("reu.bin")
        reuFile.writeBytes(reu)
        val mem = ViceRunner().run(prg, 0x2f00, 0x6fff, 4000L, listOf("-reu", "-reusize", "1024", "-reuimage", reuFile.toString()))
        val d = IntArray(mem.size) { mem[it].toInt() and 0xff }
        val hdr = d.copyOfRange(0, 16)
        val docLen = hdr[0] or (hdr[1] shl 8)
        println("REAL hdr docLen=$docLen lines=${hdr[2]} tags=${hdr[3]} links=${hdr[4]} trunc=${hdr[5]} sentinel=${hdr[15]}")
        val doc = ByteArray(docLen) { d[0x100 + it].toByte() }
        Files.write(dir.resolve("doc.bin"), doc)
        println("REAL docfile=${dir.resolve("doc.bin")}")
        assertEquals(0x77, hdr[15])
    }
}
