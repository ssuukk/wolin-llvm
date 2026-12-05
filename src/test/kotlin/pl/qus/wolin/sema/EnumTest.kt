package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Simple enum values and diagnostics, before named resolution. */
class EnumTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `anonymous autonumber starts at zero and increments`() {
        val p = check("enum { A, B, C }\nfun main() {}")
        assertEquals(listOf(0L, 1L, 2L), p.globals.map { it.enumValue })
    }

    @Test fun `an explicit value resets the counter`() {
        val p = check("enum { A, B = 5, C }\nfun main() {}")
        assertEquals(listOf(0L, 5L, 6L), p.globals.map { it.enumValue })
    }

    @Test fun `a named enum builds its entries`() {
        val e = check("enum Status { A, B = 5 }\nfun main() {}").enums.single()
        assertEquals("Status", e.name)
        assertEquals(listOf("A" to 0L, "B" to 5L), e.entries.map { it.name to it.value })
    }

    @Test fun `a duplicate entry is rejected`() {
        assertRejected("enum { A, A }\nfun main() {}", "Duplicate enum entry A")
    }

    @Test fun `a value above 255 is rejected`() {
        assertRejected("enum { A = 256 }\nfun main() {}", "Enum value out of range")
    }

    @Test fun `autonumber past 255 is rejected`() {
        assertRejected("enum { A = 255, B }\nfun main() {}", "Enum value out of range")
    }

    @Test fun `anonymous enum supports constant expressions and autonumbering`() {
        val p = check(
            """
            const val BASE: ubyte = 10
            enum { A = BASE + 1, B, C = A | 0x80, D }
            fun main() {}
            """.trimIndent(),
        )
        val entries = p.globals.drop(1)
        assertEquals(listOf(11L, 12L, 0x8BL, 0x8CL), entries.map { it.enumValue })
    }

    @Test fun `typed anonymous uword enum supports 16-bit values and expressions`() {
        val p = check(
            """
            const val VIC_BASE: uword = 0xd000
            enum : uword { BORDER = VIC_BASE + 0x20, BG0, BG1 }
            fun main() {}
            """.trimIndent(),
        )
        val entries = p.globals.drop(1)
        assertEquals(listOf(0xd020L, 0xd021L, 0xd022L), entries.map { it.enumValue })
        assertEquals(listOf(Types.uword, Types.uword, Types.uword), entries.map { it.type })
    }

    @Test fun `non-constant enum value is rejected`() {
        assertRejected("var x: ubyte = 1\nenum { A = x + 1 }\nfun main() {}", "constant expression")
        assertRejected("enum { A = true }\nfun main() {}", "Enum value must have type ubyte")
    }

    @Test fun `enum with non-integer underlying type is rejected`() {
        assertRejected("enum Bad : string { A = 1 }\nfun main() {}", "Enum underlying type must be an integer type")
        assertRejected("enum : bool { A = 1 }\nfun main() {}", "Enum underlying type must be an integer type")
    }

    @Test fun `uword enum rejects values above 65535`() {
        assertRejected("enum : uword { A = 65536 }\nfun main() {}", "Enum value out of range")
        assertRejected("enum : uword { A = 65535, B }\nfun main() {}", "Enum value out of range")
    }

    @Test fun `an anonymous entry cannot be assigned`() {
        assertRejected("enum { A }\nfun main() { A = 1 }", "Cannot assign to val A")
    }
}
