package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DeferTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message, ignoreCase = true), "Expected '$message', got: ${e.message}")
    }

    @Test fun `accepts defer in functions, blocks, loops, and higher-order inline funs`() {
        check("""
            fun log(x: ubyte) {}
            inline fun withResource(r: ubyte, body: (ubyte) -> unit) {
                defer { log(r) }
                body(r)
            }
            fun main(): ubyte {
                var acc: ubyte = 0
                defer { log(acc) }
                for (i in 0..3) {
                    withResource(i) { v ->
                        if (v == 1) continue
                        if (v == 2) break
                        if (v == 3) return acc
                        acc += v
                    }
                }
                return acc
            }
        """.trimIndent())
    }

    @Test fun `rejects invalid defer arguments and control flow inside defer`() {
        rejects("fun f() { val x = defer { } }", "expression")
        rejects("fun f() { defer(1) { } }", "argument")
        rejects("fun f() { defer<ubyte> { } }", "type argument")
        rejects("fun f() { defer { x -> } }", "parameter")
        rejects("fun f(): ubyte { defer { return 1 }; return 0 }", "return")
        rejects("fun f() { while (true) { defer { break } } }", "break")
        rejects("fun f() { while (true) { defer { continue } } }", "continue")
        rejects("fun f() { defer { defer { } } }", "nested defer")
    }
}
