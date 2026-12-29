package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.ir.ModuleEmitter
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ContextualBranchBinaryTest {

    private fun checkAndEmit(source: String): String {
        val program = ProgramBuilder().build(listOf(SourceFile("test.kt", source)))
        return ModuleEmitter().emitFile(program, "test")
    }

    @Test fun `if expression on left of binary op takes peer word type`() {
        val ir = checkAndEmit(
            """
            fun f(flag: bool, otherWord: word): word {
                var w: word = (if (flag) 1 else 0) + otherWord
                return w
            }
            """.trimIndent(),
        )
        assertTrue(ir.contains("phi i16"), "Expected i16 phi for contextual if:\n$ir")
    }

    @Test fun `if expression on right of binary op takes peer word type`() {
        val ir = checkAndEmit(
            """
            fun f(flag: bool, otherWord: word): word {
                var w: word = otherWord + (if (flag) 1 else 0)
                return w
            }
            """.trimIndent(),
        )
        assertTrue(ir.contains("phi i16"), "Expected i16 phi for contextual if:\n$ir")
    }

    @Test fun `when expression in binary op takes peer word type`() {
        val ir = checkAndEmit(
            """
            fun f(k: ubyte, otherWord: word): word {
                var w: word = (when (k) { 0 -> 1; else -> 2 }) + otherWord
                return w
            }
            """.trimIndent(),
        )
        assertTrue(ir.contains("phi i16"), "Expected i16 phi for contextual when:\n$ir")
    }

    @Test fun `two contextual branch expressions take outer expected uword type`() {
        val ir = checkAndEmit(
            """
            fun f(flag: bool, flag2: bool): uword {
                var u: uword = (if (flag) 1 else 0) + (if (flag2) 2 else 3)
                return u
            }
            """.trimIndent(),
        )
        assertTrue(ir.contains("add i16"), "Expected i16 addition:\n$ir")
    }

    @Test fun `concrete branch type mismatch is still rejected without implicit widening`() {
        assertFailsWith<SemaException> {
            checkAndEmit(
                """
                fun f(flag: bool, byteVar: ubyte, wordVar: word): word {
                    return (if (flag) byteVar else 0) + wordVar
                }
                """.trimIndent(),
            )
        }
    }
}
