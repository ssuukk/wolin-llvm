package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

/** `own T` parameters and return types: a 2-byte owner of a struct. */
class OwnTest {

    private fun check(src: String) {
        val diag = Diagnostics()
        val tree = ParserFacade(diag).parse(src, "t.ktk")
            ?: throw AssertionError("parse failed: ${diag.messages.joinToString("; ")}")
        TypeChecker().check(AstBuilder().build(tree))
    }

    private fun rejects(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected message to contain '$fragment', got: ${e.message}")
    }

    @Test fun `own struct parameter and return types are accepted`() {
        check("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            external fun heapFree(ptr: uword)
            fun f(e: own E) {}
            external fun g(): own E
        """.trimIndent())
    }

    @Test fun `own rejects non-struct elements and is distinct from the element`() {
        rejects("fun main() { var e: own ubyte; while (true) {} }", "own")
        rejects("struct E { var v: own ubyte }\nfun main() {}", "own")
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            external fun heapFree(ptr: uword)
            external fun mk(): own E
            fun main() { var e: own E = mk(); var u: uword = e; while (true) {} }
        """.trimIndent(), "Attempt reassign")
    }

    @Test fun `nested own is rejected`() {
        rejects("""
            struct E { var hp: ubyte }
            fun main() { var e: own own E; while (true) {} }
        """.trimIndent(), "Nested own")
    }

    @Test fun `nullable own is rejected`() {
        rejects("""
            struct E { var hp: ubyte }
            fun f(e: own E?) {}
        """.trimIndent(), "nullable")
    }

    @Test fun `own without a Drop impl is rejected`() {
        rejects("""
            struct E { var hp: ubyte }
            fun f(e: own E) {}
        """.trimIndent(), "has no Drop impl")
    }

    @Test fun `own local requires an initializer`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            fun main() { var e: own E; while (true) {} }
        """.trimIndent(), "initializer")
    }

    @Test fun `own without heapFree is rejected`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            external fun mk(): own E
            fun main() {
                val e: own E = mk()
                while (true) {}
            }
        """.trimIndent(), "requires wolin.heapFree")
    }

    @Test fun `own val binding still allows writing the object's fields`() {
        check("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            external fun heapFree(ptr: uword)
            external fun mk(): own E
            fun main() {
                val e: own E = mk()
                e.hp = 7
                while (true) {}
            }
        """.trimIndent())
    }
}
