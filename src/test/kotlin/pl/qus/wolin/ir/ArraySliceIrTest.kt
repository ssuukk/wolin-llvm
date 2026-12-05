package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class ArraySliceIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `unsized array view parameter emits volatile accesses and slice emits GEP`() {
        val out = ir("""
            fun fill(buf: ubyte[], len: ubyte, v: ubyte) {
                var i: ubyte = 0
                while (i < len) {
                    buf[i] = v
                    i++
                }
            }
            var screen: ubyte[uword, 1000]^0x0400
            fun main() {
                fill(slice(screen, 40), 40, 32)
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("define void @\"t.fill\$V_u8\$u8\$u8\"(ptr %buf, i8 %len, i8 %v)"), out)
        assertTrue(out.contains("store volatile i8 %"), out)
        assertTrue(out.contains("getelementptr i8, ptr %"), out)
        assertTrue(out.contains("call void @\"t.fill\$V_u8\$u8\$u8\"(ptr %"), out)
    }
}
