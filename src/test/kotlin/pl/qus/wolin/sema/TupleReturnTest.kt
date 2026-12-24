package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

class TupleReturnTest {

    private fun check(src: String) {
        val program = AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!)
        TypeChecker().check(program)
    }

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    private val read2 = """
        fun read2(): (ubyte, ubyte) {
            var n: ubyte = 4
            return (n, 0x80)
        }
    """.trimIndent()

    @Test fun `tuple return and destructuring compile`() {
        check("""
            $read2
            fun main() {
                val (n, flags) = read2()
                var x: ubyte = n
                var y: ubyte = flags
            }
        """.trimIndent())
    }

    @Test fun `typed destructuring matching component types compiles`() {
        check("""
            $read2
            fun main() {
                val (n: ubyte, flags: ubyte) = read2()
            }
        """.trimIndent())
    }

    @Test fun `var destructuring components are mutable`() {
        check("""
            $read2
            fun main() {
                var (n, flags) = read2()
                n = 9
                flags = 10
            }
        """.trimIndent())
    }

    @Test fun `val destructuring components are immutable`() {
        assertRejected(
            """
            $read2
            fun main() {
                val (n, flags) = read2()
                n = 9
            }
            """.trimIndent(),
            "val n",
        )
    }

    @Test fun `destructuring shadows an outer local`() {
        check("""
            $read2
            fun main() {
                var n: ubyte = 1
                val (n, flags) = read2()
            }
        """.trimIndent())
    }

    @Test fun `duplicate destructuring names are rejected`() {
        assertRejected(
            """
            $read2
            fun main() {
                val (n, n) = read2()
            }
            """.trimIndent(),
            "Duplicate name",
        )
    }

    @Test fun `typed destructuring mismatch is rejected`() {
        assertRejected(
            """
            $read2
            fun main() {
                val (n: uword, flags: ubyte) = read2()
            }
            """.trimIndent(),
            "does not match",
        )
    }

    @Test fun `destructuring arity mismatch is rejected`() {
        assertRejected(
            """
            $read2
            fun main() {
                val (a, b, c) = read2()
            }
            """.trimIndent(),
            "binds 3 names",
        )
    }

    @Test fun `destructuring non-tuple call result is rejected`() {
        assertRejected(
            """
            fun single(): ubyte { return 1 }
            fun main() {
                val (a, b) = single()
            }
            """.trimIndent(),
            "Destructuring requires a tuple",
        )
    }

    @Test fun `destructuring initializer must be a call`() {
        assertRejected(
            """
            fun main() {
                val (a, b) = (1, 2)
            }
            """.trimIndent(),
            "tuple-returning call",
        )
    }

    @Test fun `tuple literal outside return is rejected`() {
        assertRejected(
            """
            fun main() {
                var x: ubyte = (1, 2)
            }
            """.trimIndent(),
            "Tuple literal is only allowed",
        )
    }

    @Test fun `tuple call in statement position is rejected`() {
        assertRejected(
            """
            $read2
            fun main() {
                read2()
            }
            """.trimIndent(),
            "not first class",
        )
    }

    @Test fun `tuple return arity mismatch is rejected`() {
        assertRejected(
            """
            fun bad(): (ubyte, ubyte) { return (1, 2, 3) }
            """.trimIndent(),
            "3 values",
        )
    }

    @Test fun `tuple element type mismatch is rejected`() {
        assertRejected(
            """
            fun bad(): (ubyte, ubyte) {
                var big: uword = 300
                return (1, big)
            }
            """.trimIndent(),
            "Tuple element is uword",
        )
    }

    @Test fun `tuple return must be a tuple literal`() {
        assertRejected(
            """
            $read2
            fun other(): (ubyte, ubyte) { return read2() }
            """.trimIndent(),
            "requires a tuple literal",
        )
    }

    @Test fun `tuple parameter is rejected`() {
        assertRejected(
            "fun f(p: (ubyte, ubyte)) {}",
            "only allowed as a function return type",
        )
    }

    @Test fun `tuple local storage is rejected`() {
        assertRejected(
            """
            $read2
            fun main() {
                var x: ((ubyte, ubyte)) = read2()
            }
            """.trimIndent(),
            "only allowed as a function return type",
        )
    }

    @Test fun `tuple struct field is rejected`() {
        assertRejected(
            "struct S { var p: (ubyte, ubyte) }",
            "only allowed as a function return type",
        )
    }

    @Test fun `tuple own element is rejected`() {
        assertRejected(
            """
            struct S { var x: ubyte }
            fun f(): (own S, ubyte) { return (null, 1) }
            """.trimIndent(),
            "Tuple element must be a scalar",
        )
    }

    @Test fun `tuple function return type is rejected`() {
        assertRejected(
            """
            fun main() {
                val cb: () -> (ubyte, ubyte) = { return (1, 2) }
            }
            """.trimIndent(),
            "only allowed as a function return type",
        )
    }

    @Test fun `four scalar tuple elements compile`() {
        check("""
            fun info(): (ubyte, string, bool, float) {
                return (1, "ok", true, 1.0)
            }
            fun main() {
                val (a, b, c, d) = info()
            }
        """.trimIndent())
    }

    @Test fun `inline tuple-returning function is rejected`() {
        assertRejected(
            "inline fun f(): (ubyte, ubyte) { return (1, 2) }",
            "only supported on free functions",
        )
    }

    @Test fun `extension function tuple return is rejected`() {
        assertRejected(
            """
            struct S { var x: ubyte }
            fun S.f(): (ubyte, ubyte) { return (1, 2) }
            """.trimIndent(),
            "only supported on free functions",
        )
    }

    @Test fun `trait method tuple return is rejected`() {
        assertRejected(
            """
            trait T {
                fun f(): (ubyte, ubyte)
            }
            """.trimIndent(),
            "only allowed as a function return type",
        )
    }

    @Test fun `tuple function cannot have more than four elements`() {
        assertRejected(
            "fun f(): (ubyte, ubyte, ubyte, ubyte, ubyte) { return (1, 2, 3, 4, 5) }",
            "2 to 4 elements",
        )
    }
}
