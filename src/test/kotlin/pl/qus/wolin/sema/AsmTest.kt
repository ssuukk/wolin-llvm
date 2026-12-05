package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AsmTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `raw asm and nop and brk intrinsics type-check`() {
        val program = check("""
            fun f() {
                nop()
                asm("inc ${'$'}d019")
                brk()
            }
        """.trimIndent())
        assertEquals(3, program.functions.single().body.size)
    }

    @Test fun `constrained asm infers output type from context`() {
        check("""
            fun incViaA(x: ubyte): ubyte {
                val r: ubyte = asm("clc\nadc #1", "=a,0", x)
                return r
            }
        """.trimIndent())
    }

    @Test fun `interpolated string in asm is rejected`() {
        rejects(
            "fun f(x: ubyte) { asm(\"lda #\${'$'}{x}\") }",
            "Inline asm must be a constant ASCII string literal",
        )
    }

    @Test fun `non-string template in asm is rejected`() {
        rejects(
            "fun f() { asm(123) }",
            "Inline asm must be a constant ASCII string literal",
        )
    }

    @Test fun `nop and brk reject arguments`() {
        rejects("fun f() { nop(1) }", "expects 0 arguments")
        rejects("fun f() { brk(1) }", "expects 0 arguments")
    }
}
