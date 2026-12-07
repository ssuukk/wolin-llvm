package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SizeOfTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `sizeOf type argument works for scalars, structs, arrays, and traits`() {
        val prog = check("""
            trait Shape { fun area(): uword }
            struct Enemy {
                var x: uword
                var y: ubyte
                pad(3)
                var hp: ubyte
            }
            const val SZ_U8 = sizeOf<ubyte>()
            const val SZ_U16 = sizeOf<uword>()
            const val SZ_U32 = sizeOf<udword>()
            const val SZ_ENEMY = sizeOf<Enemy>()
            const val SZ_ARR = sizeOf<uword[10]>()
            const val SZ_TRAIT = sizeOf<Shape>()
            const val SZ_STR = sizeOf<string>()
            const val SZ_FN = sizeOf<(ubyte) -> ubyte>()
            fun main() {
                val a: uword = sizeOf<Enemy[4]>()
            }
        """.trimIndent())
        val globals = prog.globals.associateBy { it.name }
        assertEquals(TypeKind.UWORD, globals["SZ_U8"]!!.type.kind)
        assertEquals("1", globals["SZ_U8"]!!.constValue!!.spelling)
        assertEquals("2", globals["SZ_U16"]!!.constValue!!.spelling)
        assertEquals("4", globals["SZ_U32"]!!.constValue!!.spelling)
        assertEquals("7", globals["SZ_ENEMY"]!!.constValue!!.spelling)
        assertEquals("20", globals["SZ_ARR"]!!.constValue!!.spelling)
        assertEquals("4", globals["SZ_TRAIT"]!!.constValue!!.spelling)
        assertEquals("2", globals["SZ_STR"]!!.constValue!!.spelling)
        assertEquals("4", globals["SZ_FN"]!!.constValue!!.spelling)
    }

    @Test fun `sizeOf expression works for variables, arrays, and structs and folds in const`() {
        val prog = check("""
            struct Point { var x: ubyte; var y: uword }
            var p: Point
            var buf: ubyte[uword, 300]
            const val P_SIZE: uword = sizeOf(p)
            const val B_SIZE: uword = sizeOf(buf)
            fun f() {
                val x: uword = sizeOf(p)
                val y: uword = sizeOf(p.y)
            }
        """.trimIndent())
        val globals = prog.globals.associateBy { it.name }
        assertEquals("3", globals["P_SIZE"]!!.constValue!!.spelling)
        assertEquals("300", globals["B_SIZE"]!!.constValue!!.spelling)
    }

    @Test fun `sizeOf rejects unit, unsized slices, locations, exceeding 65535, and bad args`() {
        rejects("fun f() { val s = sizeOf<unit>() }", "unsized")
        rejects("fun f() { val s = sizeOf<ubyte[]>() }", "unsized")
        rejects("fun f(a: ubyte[]) { val s = sizeOf(a) }", "unsized")
        rejects("fun f() { val s = sizeOf<ubyte^0x0400>() }", "location")
        rejects("fun f() { val s = sizeOf<ubyte[uword]>() }", "uword")
        rejects("fun f() { val s = sizeOf() }", "sizeOf")
        rejects("fun f() { val s = sizeOf<ubyte>(1) }", "sizeOf")
        rejects("fun f() { val s = sizeOf<ubyte>() { } }", "sizeOf")
    }
}
