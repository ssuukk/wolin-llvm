package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UdwordAndBitOpsIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `udword and dword emit i32 operations and interpolation`() {
        val out = ir("""
            fun add32(a: udword, b: udword): udword {
                return a + b
            }
            fun main() {
                var u: udword = 70000
                var d: dword = -70000
                val s = "u=${'$'}u d=${'$'}d"
            }
        """.trimIndent())
        assertTrue(out.contains("define i32 @\"t.add32\$u32\$u32\"(i32 %a, i32 %b)"), out)
        assertTrue(out.contains("add i32 %a, %b"), out)
        assertTrue(out.contains("@__wolin_interp_append_udword"), out)
        assertTrue(out.contains("@__wolin_interp_append_dword"), out)
    }

    @Test fun `tilde and inv emit xor with -1`() {
        val out = ir("""
            fun f(a: ubyte, b: uword, c: udword): ubyte {
                val x = ~a
                val y = b.inv()
                val z = ~c
                return x + y.lo + z.lo.lo
            }
        """.trimIndent())
        assertTrue(out.contains("xor i8 %a, -1"), out)
        assertTrue(out.contains("xor i16 %b, -1"), out)
        assertTrue(out.contains("xor i32 %c, -1"), out)
    }

    @Test fun `rol and ror emit deduplicated fshl and fshr intrinsics`() {
        val out = ir("""
            fun f(a: ubyte, n: ubyte): ubyte {
                val r1 = rol(a)
                val r2 = rol(r1, 3)
                val r3 = ror(r2, n)
                return r3
            }
        """.trimIndent())
        assertTrue(out.contains("call i8 @llvm.fshl.i8(i8 %a, i8 %a, i8 1)"), out)
        assertTrue(Regex("""call i8 @llvm\.fshl\.i8\(i8 %v\d+, i8 %v\d+, i8 3\)""").containsMatchIn(out), out)
        assertTrue(out.contains("call i8 @llvm.fshr.i8("), out)
        assertEquals(1, Regex("declare i8 @llvm\\.fshl\\.i8\\(").findAll(out).count(), out)
        assertEquals(1, Regex("declare i8 @llvm\\.fshr\\.i8\\(").findAll(out).count(), out)
    }

    @Test fun `lo hi and uword udword constructors lower to trunc, lshr, zext, shl, or`() {
        val out = ir("""
            fun splitJoin(w: uword, d: udword): udword {
                val lo = w.lo
                val hi = w.hi
                val w2 = uword(hi, lo)
                return udword(d.hi, w2)
            }
        """.trimIndent())
        assertTrue(out.contains("trunc i16"), out)
        assertTrue(out.contains("lshr i16"), out)
        assertTrue(out.contains("lshr i32"), out)
        assertTrue(out.contains("shl i16"), out)
        assertTrue(out.contains("shl i32"), out)
    }
}
