package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

class EnumWhenExhaustiveTest {

    private fun check(src: String) {
        val program = AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!)
        TypeChecker().check(program)
    }

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `exhaustive enum when statement is accepted`() {
        check("""
            enum Status { PENDING, RUNNING }
            fun f(s: Status) {
                when (s) {
                    Status.PENDING -> {}
                    Status.RUNNING -> {}
                }
            }
        """.trimIndent())
    }

    @Test fun `missing enum entry is rejected with name`() {
        assertRejected(
            """
            enum Status { PENDING, RUNNING, DONE }
            fun f(s: Status) {
                when (s) {
                    Status.PENDING -> {}
                    Status.RUNNING -> {}
                }
            }
            """.trimIndent(),
            "missing branches: DONE",
        )
    }

    @Test fun `else opts out of enum exhaustiveness`() {
        check("""
            enum Status { PENDING, RUNNING }
            fun f(s: Status) {
                when (s) {
                    Status.PENDING -> {}
                    else -> {}
                }
            }
        """.trimIndent())
    }

    @Test fun `numeric constant conditions can cover enum values`() {
        check("""
            enum Mode { OFF = 0, ON = 5 }
            fun f(m: Mode) {
                when (m) {
                    0 -> {}
                    5 -> {}
                }
            }
        """.trimIndent())
    }

    @Test fun `non-constant condition requires else`() {
        assertRejected(
            """
            enum Mode { OFF, ON }
            var dynamic: ubyte = 0
            fun f(m: Mode) {
                when (m) {
                    Mode.OFF -> {}
                    dynamic -> {}
                }
            }
            """.trimIndent(),
            "requires constant branches or else",
        )
    }

    @Test fun `when expression without else still requires else`() {
        assertRejected(
            """
            enum Mode { OFF, ON }
            fun f(m: Mode): ubyte {
                return when (m) {
                    Mode.OFF -> 1
                    Mode.ON -> 2
                }
            }
            """.trimIndent(),
            "this when expression may not match any branch",
        )
    }

    @Test fun `enum alias assignment preserves identity and arithmetic clears it`() {
        check("""
            enum Mode { OFF, ON }
            fun f(raw: ubyte) {
                val m: Mode = raw
                when (m) {
                    Mode.OFF -> {}
                    Mode.ON -> {}
                }
            }
        """.trimIndent())
        // `m + 1` is a plain integer: an incomplete when over it is not enum-checked.
        check("""
            enum Mode { OFF, ON }
            fun f(m: Mode) {
                val x: ubyte = m + 1
                when (x) {
                    1 -> {}
                }
            }
        """.trimIndent())
    }

    @Test fun `plain ubyte when without else is unchanged`() {
        check("fun f(x: ubyte) { when (x) { 1 -> {} } }")
    }
}
