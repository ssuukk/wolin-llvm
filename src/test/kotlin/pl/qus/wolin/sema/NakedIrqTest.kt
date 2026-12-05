package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NakedIrqTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `naked interrupt fun is accepted`() {
        val program = check("naked interrupt fun irq() { asm(\"inc ${'$'}d019\") }")
        assertTrue(program.functions.single().isNaked)
        assertTrue(program.functions.single().isInterrupt)
    }

    @Test fun `naked requires interrupt`() {
        rejects("naked fun f() { }", "A naked function must be an interrupt handler: f")
    }

    @Test fun `naked cannot combine with inline or external`() {
        rejects("naked inline interrupt fun f() { }", "cannot be inline")
        rejects("naked external interrupt fun f()", "cannot be an interrupt handler")
    }

    @Test fun `naked cannot be used on a method`() {
        rejects(
            "struct S { var x: ubyte }\nimpl S { naked fun m() { } }",
            "Method m cannot be naked",
        )
    }

    @Test fun `naked remains a soft keyword`() {
        val program = check("var naked: ubyte = 1\nfun f(): ubyte { return naked }")
        assertEquals("naked", program.globals.single().name)
    }
}
