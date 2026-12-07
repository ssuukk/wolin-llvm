package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InlineHigherOrderTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `trailing lambda syntax and non-local return work for higher-order inline fun`() {
        check("""
            inline fun repeat(n: ubyte, body: (ubyte) -> unit) {
                var i: ubyte = 0
                while (i < n) {
                    body(i)
                    i++
                }
            }
            fun findLimit(limit: ubyte): ubyte {
                var sum: ubyte = 0
                repeat(10) { i ->
                    if (i == limit) return sum
                    sum += i
                }
                return sum
            }
        """.trimIndent())
    }

    @Test fun `non-inline higher-order function treats return inside lambda as lambda return, not caller return`() {
        rejects("""
            fun apply(x: ubyte, f: (ubyte) -> unit) { f(x) }
            fun caller(): ubyte {
                apply(1) { _ -> return 42 }
                return 0
            }
        """.trimIndent(), "Unit function")
    }

    @Test fun `recursive higher-order inline function is rejected`() {
        rejects("""
            inline fun rec(n: ubyte, body: (ubyte) -> unit) {
                if (n > 0) {
                    body(n)
                    rec(n - 1, body)
                }
            }
        """.trimIndent(), "recursive")
    }
}
