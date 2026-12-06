package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ForLoopTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, message: String) {
        val e = assertFailsWith<SemaException>("should reject: $src") { check(src) }
        assertTrue(
            e.message!!.contains(message, ignoreCase = true),
            "expected '$message', got: ${e.message}",
        )
    }

    @Test fun `counted for loop forms pass type checking`() {
        check("""
            fun f() {
                var sum: uword = 0
                for (i in 0..255) { sum = sum + i.toUword() }
                for (i in 0 until 40) { sum = sum + i.toUword() }
                for (i in 10 downTo 0) { sum = sum + i.toUword() }
                for (i in 0..255 step 2) { sum = sum + i.toUword() }
                for (i in 0 until 40 step 4) { sum = sum + i.toUword() }
                for (i in 10 downTo 0 step 3) { sum = sum + i.toUword() }
                for (i in (0..10) step 2) { sum = sum + i.toUword() }
                for (i: uword in 0..1000) { sum = sum + i }
                for (i: byte in -5..5 step 2) { sum = sum + 1 }
                for (i in 0..3) sum = sum + i.toUword()
                for (i in 0..3)
            }
        """.trimIndent())
    }

    @Test fun `loop variable type inference covers ubyte, uword, byte, and typed bounds`() {
        val prog = check("""
            fun f() {
                for (a in 0..255) { var x: ubyte = a }
                for (b in 0..256) { var x: uword = b }
                for (c in -5..5) { var x: byte = c }
                for (d in 1000 downTo 0) { var x: uword = d }
                var hi: uword = 300
                for (e in 0 until hi) { var x: uword = e }
            }
        """.trimIndent())
        assertTrue(prog.functions.isNotEmpty())
    }

    @Test fun `bounds are evaluated in outer scope and loop variable is scoped to loop`() {
        check("""
            fun f() {
                var i: ubyte = 10
                for (i in 0..i) {
                    var x: ubyte = i
                }
                i = 20
            }
        """.trimIndent())
        assertRejected("fun f() { for (i in 0..5) { }; var y = i }", "Unknown variable i")
    }

    @Test fun `loop variable is read-only`() {
        assertRejected("fun f() { for (i in 0..5) { i = 1 } }", "Cannot assign to val i")
        assertRejected("fun f() { for (i in 0..5) { i++ } }", "Cannot increment a val i")
    }

    @Test fun `for loop rejects non-integer, fixed-address, mismatched bounds, and non-positive step`() {
        assertRejected("fun f() { for (i: bool in 0..5) { } }", "integer type")
        assertRejected("fun f() { for (i: ubyte^0x400 in 0..5) { } }", "fixed address")
        assertRejected("fun f() { var a: ubyte = 0; var b: uword = 5; for (i in a..b) { } }", "Attempt reassign")
        assertRejected("fun f() { for (i: ubyte in 0..256) { } }", "Value out of range")
        assertRejected("fun f() { for (i in 0..10 step 0) { } }", "step must be positive")
        assertRejected("fun f() { for (i: byte in 0..10 step -1) { } }", "step must be positive")
        assertRejected("fun f() { const val S: ubyte = 0; for (i in 0..10 step S) { } }", "step must be positive")
    }

    @Test fun `unsupported for forms and standalone ranges are rejected`() {
        assertRejected("fun f() { val x: ubyte = 5; for (i in x) { } }", "Unsupported construct")
        assertRejected("fun f() { for ((a, b) in 0..5) { } }", "Unsupported construct")
        assertRejected("fun f() { for (@A i in 0..5) { } }", "Unsupported construct")
        assertRejected("fun f() { val r = 0..10 }", "Unsupported construct")
        assertRejected("fun f() { if (1 in 0..10) { } }", "Unsupported construct")
    }

    @Test fun `for loop works with labels, trait defaults, lambdas, and CTFE array generators`() {
        val prog = check("""
            trait Counter {
                fun sum(): ubyte {
                    var s: ubyte = 0
                    for (i in 1..4) { s = s + i }
                    return s
                }
            }
            struct S { var v: ubyte = 0 }
            impl S : Counter {}

            const val TRI: uword[8] = { n ->
                var acc: uword = 0
                for (k in 0..n.toUword()) { acc = acc + k }
                acc
            }

            fun f() {
                done@
                for (i in 0..5) {
                    if (i == 3) break@done
                    if (i == 1) continue
                }
                val fn: () -> ubyte = {
                    var t: ubyte = 0
                    for (j in 1..3) { t = t + j }
                    t
                }
            }
        """.trimIndent())
        val tri = prog.globals.single { it.name == "TRI" }.constValue as ConstValue.ArrayValue
        assertEquals(ConstValue.IntValue(0, Types.uword), tri.elements[0])
        assertEquals(ConstValue.IntValue(10, Types.uword), tri.elements[4])
        assertEquals(ConstValue.IntValue(28, Types.uword), tri.elements[7])
    }

    @Test fun `for loop inside naked interrupt is rejected`() {
        assertRejected(
            "naked interrupt fun irq() { for (i in 0..3) { } }",
            "naked interrupt function cannot declare local variables",
        )
    }

    @Test fun `for loop supports word, udword, dword, and nested loops`() {
        check("""
            fun f() {
                for (w: word in -1000..1000 step 250) { }
                for (u: udword in 0..70000 step 10000) { }
                for (d: dword in -70000..70000 step 35000) { }
                for (y in 0..24) {
                    for (x in 0..39) {
                        if (x == 5) break
                    }
                }
            }
        """.trimIndent())
    }
}
