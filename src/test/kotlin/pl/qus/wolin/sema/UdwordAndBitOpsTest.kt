package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UdwordAndBitOpsTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    @Test fun `udword and dword types, literals, conversions, and const folding work`() {
        val prog = check("""
            const val A: udword = 0x12345678
            const val B: dword = -100000
            const val C = 100000
            const val D = -100000
            fun main() {
                var u: udword = 0xffffffff
                var s: dword = -2147483648
                var w: uword = 0x1234
                var x: ubyte = 0xff
                u = w.toUdword()
                s = x.toDword()
                val back: uword = u.toUword()
                val text = "u=${'$'}u,s=${'$'}s"
            }
        """.trimIndent())
        val globals = prog.globals.associateBy { it.name }
        assertEquals(TypeKind.UDWORD, globals["C"]!!.type.kind)
        assertEquals(TypeKind.DWORD, globals["D"]!!.type.kind)
        assertEquals("305419896", globals["A"]!!.constValue!!.spelling)
        assertEquals("-100000", globals["B"]!!.constValue!!.spelling)
    }

    @Test fun `udword and dword reject out-of-range literals`() {
        assertFailsWith<SemaException> { check("fun f() { val x: udword = -1 }") }
        assertFailsWith<SemaException> { check("fun f() { val x: udword = 4294967296 }") }
        assertFailsWith<SemaException> { check("fun f() { val x: dword = 2147483648 }") }
        assertFailsWith<SemaException> { check("fun f() { val x: dword = -2147483649 }") }
    }

    @Test fun `bitwise NOT tilde and inv work on integers and reject bool and float`() {
        val prog = check("""
            val M1: ubyte = ~0x0f
            val M2: ubyte = 0x0f.inv()
            val M3: uword = ~0x00ff
            fun main() {
                var b: ubyte = 0x55
                val r1 = ~b
                val r2 = b.inv()
                var d: udword = 0x12345678
                val r3 = ~d
            }
        """.trimIndent())
        val globals = prog.globals.associateBy { it.name }
        assertEquals("240", globals["M1"]!!.constValue!!.spelling)
        assertEquals("240", globals["M2"]!!.constValue!!.spelling)
        assertEquals("65280", globals["M3"]!!.constValue!!.spelling)

        assertFailsWith<SemaException> { check("fun f() { val b = true; val x = ~b }") }
        assertFailsWith<SemaException> { check("fun f() { val x = 1.5; val y = x.inv() }") }
    }

    @Test fun `rol and ror check operand type and constant count bounds`() {
        check("""
            fun main() {
                var b: ubyte = 0x81
                var w: uword = 0x8001
                var d: udword = 0x80000001
                var n: ubyte = 3
                val a1 = rol(b)
                val a2 = ror(b, 3)
                val a3 = rol(w, n)
                val a4 = ror(d, 31)
            }
        """.trimIndent())
        assertFailsWith<SemaException> { check("fun f() { val x = rol(true, 1) }") }
        assertFailsWith<SemaException> { check("fun f() { var b: ubyte = 1; val x = rol(b, 8) }") }
        assertFailsWith<SemaException> { check("fun f() { var w: uword = 1; val x = ror(w, 16) }") }
        assertFailsWith<SemaException> { check("fun f() { var d: udword = 1; val x = rol(d, 32) }") }
        assertFailsWith<SemaException> { check("fun f() { var b: ubyte = 1; val x = ror(b, -1) }") }
    }

    @Test fun `lo hi properties and uword udword constructors type-check and constant-fold`() {
        val prog = check("""
            const val W0: uword = 0xd020
            const val DW0: udword = 0x12345678
            val W = uword(0xd0, 0x20)
            val LO = W0.lo
            val HI = W0.hi
            val DW = udword(0x1234, 0x5678)
            val DW_LO = DW0.lo
            val DW_HI = DW0.hi
            fun main() {
                var w: uword = 0xabcd
                val a: ubyte = w.lo
                val b: ubyte = w.hi
                val joined: uword = uword(b, a)
                val d: udword = udword(w, joined)
                val wlo: uword = d.lo
                val whi: uword = d.hi
            }
        """.trimIndent())
        val globals = prog.globals.associateBy { it.name }
        assertEquals("53280", globals["W"]!!.constValue!!.spelling)
        assertEquals("32", globals["LO"]!!.constValue!!.spelling)
        assertEquals("208", globals["HI"]!!.constValue!!.spelling)
        assertEquals("305419896", globals["DW"]!!.constValue!!.spelling)
        assertEquals("22136", globals["DW_LO"]!!.constValue!!.spelling)
        assertEquals("4660", globals["DW_HI"]!!.constValue!!.spelling)

        assertFailsWith<SemaException> { check("fun f() { var b: ubyte = 1; val x = b.lo }") }
        assertFailsWith<SemaException> { check("fun f() { var w: uword = 1; w.lo = 2 }") }
        assertFailsWith<SemaException> { check("fun f() { val x = uword(1) }") }
        val e = assertFailsWith<SemaException> { check("fun f() { val x = uword(300, 1) }") }
        assertTrue(e.message!!.isNotEmpty())
    }
}
