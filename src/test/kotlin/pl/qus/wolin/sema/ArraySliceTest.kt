package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ArraySliceTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `unsized array view parameter accepts any array of element type T and slice`() {
        check("""
            fun fill(buf: ubyte[], len: ubyte, v: ubyte) {
                var i: ubyte = 0
                while (i < len) {
                    buf[i] = v
                    i++
                }
            }
            var screen: ubyte[uword, 1000]^0x0400
            var fixedLen: ubyte[16]
            var domainSized: ubyte[ubyte]
            fun main() {
                fill(screen, 40, 32)
                fill(fixedLen, 16, 0)
                fill(domainSized, 10, 1)
                fill(slice(screen, 40), 40, 42)
                val row: ubyte[] = slice(screen, 80)
                row[0] = 7
            }
        """.trimIndent())
    }

    @Test fun `unsized array view rejects mismatched element types and invalid positions`() {
        rejects(
            "fun fill(buf: ubyte[]) {}\nvar words: uword[4]\nfun main() { fill(words) }",
            "Attempt reassign ubyte[] uword[ubyte, 4]",
        )
        rejects(
            "var g: ubyte[]",
            "Unsized array type ubyte[] can only be a parameter or local view",
        )
        rejects(
            "struct S { var xs: ubyte[] }",
            "Unsized array type ubyte[] can only be a parameter or local view",
        )
        rejects(
            "fun f(): ubyte[] { var a: ubyte[4]\n return slice(a, 1) }",
            "Unsized array type ubyte[] can only be a parameter or local view",
        )
        rejects(
            "fun f() { var x: ubyte = 1\n val s = slice(x, 0) }",
            "slice target must be an array",
        )
    }

    @Test fun `overload prefers exact sized array over unsized array view`() {
        check("""
            fun pick(a: ubyte[4]): ubyte { return a[0] }
            fun pick(a: ubyte[]): ubyte { return a[1] }
            var exact: ubyte[4] = [10, 20, 30, 40]
            var other: ubyte[8]
            fun main() {
                val x: ubyte = pick(exact)
                val y: ubyte = pick(other)
            }
        """.trimIndent())
    }
}
