package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BssSectionDiagnosticTest {

    private fun check(source: String) =
        ProgramBuilder().build(listOf(SourceFile("test.kt", source)))

    @Test fun `bss allows absent and zero initialisers`() {
        check(
            """
            struct Pair { var a: ubyte; var b: uword }
            @section(".bss") var x: ubyte = 0
            @section(".bss") var ok: bool = false
            @section(".bss") var f: float = 0f
            @section(".bss") var a: ubyte[4]
            @section(".bss") var z: ubyte[4] = [0, 0, 0, 0]
            @section(".bss") var p: Pair = Pair(0, 0)
            @section(".zp.bss") var zp: ubyte = 0
            @section(".noinit") var ni: uword = 0
            fun main() {}
            """.trimIndent(),
        )
    }

    @Test fun `bss rejects non-zero scalar initialiser with section name and line number`() {
        val ex = assertFailsWith<SemaException> {
            check(
                """
                package p
                @section(".bss") var iecDevice: ubyte = 8
                fun main() {}
                """.trimIndent(),
            )
        }
        assertTrue(ex.message!!.contains(".bss"), "Expected .bss in message: ${ex.message}")
        assertEquals(2, ex.line, "Expected line 2, got ${ex.line}")
    }

    @Test fun `bss rejects non-zero array initialiser with line number`() {
        val ex = assertFailsWith<SemaException> {
            check(
                """
                package p

                @section(".bss") var s: ubyte[4] = [0, 1, 0, 0]
                fun main() {}
                """.trimIndent(),
            )
        }
        assertTrue(ex.message!!.contains(".bss"), "Expected .bss in message: ${ex.message}")
        assertEquals(3, ex.line, "Expected line 3, got ${ex.line}")
    }

    @Test fun `bss rejects runtime initialiser with line number`() {
        val ex = assertFailsWith<SemaException> {
            check(
                """
                fun compute(): ubyte = 1
                @section(".bss") var y: ubyte = compute()
                fun main() {}
                """.trimIndent(),
            )
        }
        assertEquals(2, ex.line, "Expected line 2, got ${ex.line}")
    }

    @Test fun `zp bss and noinit reject non-zero initialisers`() {
        val exZp = assertFailsWith<SemaException> {
            check(
                """
                @section(".zp.bss") var z: ubyte = 1
                fun main() {}
                """.trimIndent(),
            )
        }
        assertTrue(exZp.message!!.contains(".zp.bss"), "Expected .zp.bss in message: ${exZp.message}")
        assertEquals(1, exZp.line)

        val exNoinit = assertFailsWith<SemaException> {
            check(
                """
                @section(".noinit") var ok: bool = true
                fun main() {}
                """.trimIndent(),
            )
        }
        assertTrue(exNoinit.message!!.contains(".noinit"), "Expected .noinit in message: ${exNoinit.message}")
        assertEquals(1, exNoinit.line)
    }

    @Test fun `bss rejects non-zero struct constructor initialiser`() {
        val ex = assertFailsWith<SemaException> {
            check(
                """
                struct Pair { var a: ubyte; var b: uword }
                @section(".bss") var p: Pair = Pair(0, 5)
                fun main() {}
                """.trimIndent(),
            )
        }
        assertTrue(ex.message!!.contains(".bss"), "Expected .bss in message: ${ex.message}")
        assertEquals(2, ex.line)
    }
}
