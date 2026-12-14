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
            fun fill(volatile var buf: ubyte[], len: ubyte, v: ubyte) {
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
                volatile var row: ubyte[] = slice(screen, 80)
                row[0] = 7
                val roRow: ubyte[] = slice(screen, 120)
                val c: ubyte = roRow[0]
            }
        """.trimIndent())
    }

    @Test fun `string is implicitly assignable to read-only ubyte slice and supports slice`() {
        check("""
            fun first(s: ubyte[], maxLen: uword = 0xffff): ubyte {
                if (maxLen == 0) return 0
                return s[0]
            }
            fun main() {
                var buf: ubyte[8] = "hi"
                val a: ubyte = first("hello")
                val b: ubyte = first(buf, 8)
                val c: ubyte = first(slice("hello", 2))
                val v: ubyte[] = "world"
                val d: ubyte = first(v)
            }
        """.trimIndent())
    }

    @Test fun `read-only and volatile slice rules are enforced`() {
        rejects(
            "fun bad(s: ubyte[]) { s[0] = 1 }",
            "Cannot assign to val s",
        )
        rejects(
            "fun bad(s: ubyte[]) { s[0]++ }",
            "Cannot increment a val s",
        )
        rejects(
            "fun bad(s: ubyte[]) { slice(s, 1)[0] = 1 }",
            "Cannot assign to read-only view",
        )
        rejects(
            "fun bad(s: string) { strBytes(s)[0] = 1 }",
            "Cannot assign to read-only view",
        )
        rejects(
            "struct Item { var a: ubyte }\nfun bad(view: Item[]) { view[0].a = 1 }",
            "Cannot assign to val view",
        )
        rejects(
            "fun mut(var dst: ubyte[]) { dst[0] = 1 }\nfun main() { mut(\"hello\") }",
            "Cannot pass read-only view to mutable var slice parameter dst",
        )
        rejects(
            "const val T: ubyte[4] = [1, 2, 3, 4]\nfun mut(var dst: ubyte[]) { dst[0] = 1 }\nfun main() { mut(T) }",
            "Cannot pass read-only view to mutable var slice parameter dst",
        )
        rejects(
            "fun mut(var dst: ubyte[]) { dst[0] = 1 }\nfun ro(s: ubyte[]) { mut(s) }",
            "Cannot pass read-only view to mutable var slice parameter dst",
        )
        rejects(
            "fun main() { var v: ubyte[] = \"hello\" }",
            "Cannot bind read-only view to mutable var slice v",
        )
        rejects(
            "var screen: ubyte[16]^0x0400\nfun read(s: ubyte[]): ubyte { return s[0] }\nfun main() { read(screen) }",
            "Cannot pass volatile array to non-volatile slice parameter s",
        )
        rejects(
            "var screen: ubyte[16]^0x0400\nfun main() { var row: ubyte[] = slice(screen, 4) }",
            "Cannot bind volatile array to non-volatile slice row",
        )
        rejects(
            "fun bad(volatile x: ubyte) {}",
            "volatile parameter is only supported for unsized array types",
        )
    }

    @Test fun `overload prefers exact string over read-only ubyte slice`() {
        check("""
            fun pick(s: string): ubyte { return 1 }
            fun pick(s: ubyte[]): ubyte { return 2 }
            var buf: ubyte[4]
            fun main() {
                val a: ubyte = pick("hi")
                val b: ubyte = pick(buf)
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
