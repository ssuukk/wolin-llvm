package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StrBytesTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    @Test fun `strBytes views a string as ubyte array`() {
        check(
            "fun first(s: string): ubyte { return strBytes(s)[0] }\n" +
                "fun main() { val b: ubyte = first(\"x\"); while (true) {} }"
        )
    }

    @Test fun `strBytes result is an unsized ubyte view`() {
        val p = check("fun f(s: string) { val b: ubyte[] = strBytes(s) }")
        val decl = p.functions[0].body.filterIsInstance<Ast.LocalDecl>().single()
        assertEquals(TypeKind.ARRAY, decl.type.kind)
        assertTrue(decl.type.isSlice)
        assertEquals(TypeKind.UBYTE, decl.type.elementType!!.kind)
    }

    @Test fun `strBytes rejects a non-string operand`() {
        val e = assertThrows<SemaException> { check("fun f() { val b = strBytes(1) }") }
        assertTrue(e.message!!.contains("string"), e.message!!)
    }

    @Test fun `strBytes rejects wrong arity and type arguments`() {
        rejects("fun f(s: string) { strBytes() }", "expects 1 argument")
        rejects("fun f(s: string) { strBytes(s, 1) }", "expects 1 argument")
        rejects("fun f(s: string) { strBytes<ubyte>(s) }", "type arguments")
    }

    @Test fun `strBytes survives generic monomorphisation`() {
        check(
            "fun <T> echo(s: string, x: T) { val b: ubyte = strBytes(s)[0] }\n" +
                "fun main() { echo<ubyte>(\"x\", 1); while (true) {} }"
        )
    }

    private fun rejects(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }
}
