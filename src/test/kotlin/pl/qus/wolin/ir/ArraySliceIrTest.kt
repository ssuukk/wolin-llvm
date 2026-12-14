package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class ArraySliceIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")

    @Test fun `volatile unsized array view parameter emits volatile accesses and slice emits GEP`() {
        val out = ir("""
            fun fill(volatile var buf: ubyte[], len: ubyte, v: ubyte) {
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

    @Test fun `non-volatile unsized array view emits plain loads and accepts string with zero cost`() {
        val out = ir("""
            fun first(s: ubyte[]): ubyte {
                return s[0]
            }
            fun main() {
                val c: ubyte = first("hi")
                while (true) {}
            }
        """.trimIndent())
        val fn = out.substringAfter("define i8 @\"t.first\$V_u8\"", "").substringBefore("\n}", "")
        assertTrue(fn.contains("load i8, ptr"), fn)
        kotlin.test.assertFalse(fn.contains("load volatile"), fn)
    }
}
