package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A `val` is immutable: no assignment, no increment, no field write. */
class ValTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, message: String) {
        val error = assertFailsWith<SemaException> { check(src) }
        assertEquals(message, error.message)
    }

    @Test fun `a val cannot be incremented or decremented`() {
        rejects("fun f() { val x: ubyte = 1\n x++ }", "Cannot increment a val x")
        rejects("fun f() { val x: ubyte = 1\n x-- }", "Cannot decrement a val x")
    }

    @Test fun `a val cannot be assigned`() {
        rejects("fun f() { val x: ubyte = 1\n x = 2 }", "Cannot assign to val x")
        rejects("fun f() { val x: ubyte = 1\n x += 2 }", "Cannot assign to val x")
    }

    @Test fun `a parameter is a val`() {
        rejects("fun f(a: ubyte) { a = 2 }", "Cannot assign to val a")
        rejects("fun f(a: ubyte) { a++ }", "Cannot increment a val a")
    }

    @Test fun `a val struct has immutable fields`() {
        rejects("struct P { var x: ubyte }\nval p: P\nfun f() { p.x = 1 }", "Cannot assign to val p")
        rejects("struct P { var x: ubyte }\nval p: P\nfun f() { p.x++ }", "Cannot increment a val p")
    }

    @Test fun `a var struct has mutable fields`() {
        check("struct P { var x: ubyte }\nvar p: P\nfun f() { p.x = 1\n p.x++\n p.x-- }")
    }

    @Test fun `a val array has mutable elements`() {
        // The `val` is the reference, not the elements.
        check("val a: ubyte[4]\nfun f() { a[0] = 1 }")
    }

    @Test fun `incrementing a string element is rejected`() {
        rejects("fun f() { var s: string = \"ab\"\n s[0]++ }", "Cannot increment a value that is not an array")
        rejects("fun f() { var s: string = \"ab\"\n s[0]-- }", "Cannot decrement a value that is not an array")
    }
}
