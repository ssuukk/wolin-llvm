package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pl.qus.wolin.driver.CompilerPipeline
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertTrue

class IncbinIrTest {

    @Test fun `incbin emits exact raw byte constants without PETSCII conversion`(@TempDir dir: Path) {
        // 0x41 ('A') and 0x61 ('a') must stay raw binary bytes in IR (never case-swapped by PETSCII).
        Files.write(dir.resolve("Asset.Bin"), byteArrayOf(0x41, 0x61, 0x00, 0xFF.toByte(), 0x10, 0x20))
        val out = CompilerPipeline().compileToIr("""
            const val DATA: ubyte[] = incbin("Asset.Bin")
            var vid: ubyte[6]^0x2000 = incbin("Asset.Bin")
            fun main() { while (true) {} }
        """.trimIndent(), "t.wtk", dir)

        assertTrue(out.contains("@\"t.DATA\" = constant [6 x i8] [i8 65, i8 97, i8 0, i8 255, i8 16, i8 32]"), out)
        assertTrue(out.contains("private unnamed_addr constant [6 x i8] [i8 65, i8 97, i8 0, i8 255, i8 16, i8 32]"), out)
        assertTrue(out.contains("store volatile i8"), out)
    }
}
