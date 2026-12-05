package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VolatileTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `volatile var is allowed at global, local, and struct field scope`() {
        val program = check("""
            volatile var gFlag: bool = false
            struct S { volatile var count: ubyte }
            fun f() {
                volatile var lFlag: ubyte = 0
                lFlag++
            }
        """.trimIndent())
        assertTrue(program.globals.single().isVolatile)
        assertTrue(program.structs.single().fields.single().isVolatile)
    }

    @Test fun `volatile val is rejected`() {
        rejects("volatile val x: ubyte = 1", "A volatile declaration must be a var")
        rejects("fun f() { volatile val x: ubyte = 1 }", "A volatile declaration must be a var")
    }

    @Test fun `const and volatile cannot be combined`() {
        rejects("const volatile val X: ubyte = 1", "A declaration cannot be both const and volatile")
        rejects("volatile const val X: ubyte = 1", "A declaration cannot be both const and volatile")
    }

    @Test fun `volatile remains a soft keyword`() {
        val program = check("""
            var volatile: ubyte = 1
            fun bump(x: ubyte): ubyte { return x + volatile }
        """.trimIndent())
        assertEquals("volatile", program.globals.single().name)
    }

    @Test fun `imported volatile global preserves isVolatile`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("lib.wtk", "package lib\nvolatile var flag: ubyte = 0"),
                SourceFile("app.wtk", "package app\nimport lib.flag\nfun main() { flag++ }"),
            )
        )
        assertTrue(program.visibleGlobals.single().decl.isVolatile)
    }
}
