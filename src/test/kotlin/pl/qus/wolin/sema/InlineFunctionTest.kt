package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Semantic rules for `inline` and `noinline` function modifiers.
 */
class InlineFunctionTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    @Test fun `inline function modifier sets isInline`() {
        val program = check("inline fun inc(x: ubyte): ubyte { return x + 1 }")
        val fn = program.functions.single()
        assertTrue(fn.isInline)
        assertFalse(fn.isNoinline)
    }

    @Test fun `noinline function modifier sets isNoinline`() {
        val program = check("noinline fun heavy(x: ubyte): ubyte { return x + 1 }")
        val fn = program.functions.single()
        assertFalse(fn.isInline)
        assertTrue(fn.isNoinline)
    }

    @Test fun `inline and noinline work with expression-body functions`() {
        val program = check(
            """
            inline fun fast(x: ubyte): ubyte = x + 1
            noinline fun slow(x: ubyte): ubyte = x + 2
            """.trimIndent(),
        )
        assertTrue(program.functions[0].isInline)
        assertTrue(program.functions[1].isNoinline)
    }

    @Test fun `inline and noinline work on fixed-address functions`() {
        val program = check(
            """
            inline fun chrout^0xffd2(c: ubyte^CPU.A)
            noinline fun readst^0xffb7(): ubyte^CPU.A
            """.trimIndent(),
        )
        assertTrue(program.functions[0].isInline)
        assertTrue(program.functions[1].isNoinline)
    }

    @Test fun `inline and noinline work on struct and trait methods`() {
        val program = check(
            """
            struct Point { var x: ubyte }
            trait Drawable {
                inline fun step(): ubyte { return 1 }
            }
            impl Point {
                inline fun getX(): ubyte { return this.x }
                noinline fun reset() { this.x = 0 }
            }
            impl Point : Drawable {}
            """.trimIndent(),
        )
        assertEquals(2, program.impls.size)
        assertTrue(program.impls[0].methods[0].isInline)
        assertTrue(program.impls[0].methods[1].isNoinline)
        assertTrue(program.impls[1].methods[0].isInline)
    }

    @Test fun `inline and noinline on the same function is rejected`() {
        val e = assertFailsWith<SemaException> {
            check("inline noinline fun f() { }")
        }
        assertTrue(e.message!!.contains("both inline and noinline"), e.message)
    }

    @Test fun `inline on an external function is rejected`() {
        val e = assertFailsWith<SemaException> {
            check("inline external fun f()")
        }
        assertTrue(e.message!!.contains("external", ignoreCase = true), e.message)
    }

    @Test fun `noinline on an external function is rejected`() {
        val e = assertFailsWith<SemaException> {
            check("noinline external fun f()")
        }
        assertTrue(e.message!!.contains("external", ignoreCase = true), e.message)
    }

    @Test fun `inline on an interrupt handler is rejected`() {
        val e = assertFailsWith<SemaException> {
            check("inline interrupt fun handler() { }")
        }
        assertTrue(e.message!!.contains("interrupt", ignoreCase = true), e.message)
    }

    @Test fun `inline or noinline on an abstract trait method is rejected`() {
        val e1 = assertFailsWith<SemaException> {
            check("trait S { inline fun f() }")
        }
        assertTrue(e1.message!!.contains("Abstract method"), e1.message)

        val e2 = assertFailsWith<SemaException> {
            check("trait S { noinline fun f() }")
        }
        assertTrue(e2.message!!.contains("Abstract method"), e2.message)
    }

    @Test fun `inline and noinline on the same method is rejected`() {
        val e = assertFailsWith<SemaException> {
            check(
                """
                struct S { var x: ubyte }
                impl S {
                    inline noinline fun f() { }
                }
                """.trimIndent(),
            )
        }
        assertTrue(e.message!!.contains("both inline and noinline"), e.message)
    }
}
