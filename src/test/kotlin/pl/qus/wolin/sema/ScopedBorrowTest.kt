package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ScopedBorrowTest {
    private val runtimeStub = """
        package wolin
        fun reuPinRead(h: udword): uword { return 0xc000 }
        fun reuPinWrite(h: udword): uword { return 0xc000 }
        fun reuUnpin(h: udword) {}
        inline fun <T> reuRead(handle: udword, body: (val view: T^) -> unit): bool {
            val addr: uword = reuPinRead(handle)
            if (addr == 0) return false
            defer { reuUnpin(handle) }
            var view: T^addr
            body(view)
            return true
        }
        inline fun <T> reuWrite(handle: udword, body: (var view: T^) -> unit): bool {
            val addr: uword = reuPinWrite(handle)
            if (addr == 0) return false
            defer { reuUnpin(handle) }
            var view: T^addr
            body(view)
            return true
        }
    """.trimIndent()

    private fun checkWithRuntime(src: String): Ast.Program =
        ProgramBuilder().build(
            listOf(
                SourceFile("reu_heap.wtk", runtimeStub),
                SourceFile("main.wtk", src),
            ),
        )

    private fun checkBare(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, message: String, withRuntime: Boolean = true) {
        val e = assertFailsWith<SemaException> {
            if (withRuntime) checkWithRuntime(src) else checkBare(src)
        }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `reuRead and reuWrite bind structs, arrays, slices, and scalars and return bool`() {
        val prog = checkWithRuntime("""
            package app
            import wolin.*
            struct Enemy {
                var x: uword
                var hp: ubyte
            }
            fun main() {
                val h: udword = 1
                val ok1: bool = reuWrite<Enemy>(h) { e ->
                    e.x = 120
                    e.hp = 5
                }
                val ok2: bool = reuRead<Enemy>(h) { e ->
                    val cur: uword = e.x
                }
                reuWrite<ubyte[16]>(h) { buf ->
                    buf[0] = 42
                }
                reuRead<ubyte[]>(h) { view ->
                    val b: ubyte = view[0]
                }
                reuWrite<uword>(h) { w ->
                    w = 99
                }
            }
        """.trimIndent())
        assertEquals(2, prog.files.size)
    }

    @Test fun `reuRead rejects mutations of scalar, struct fields, and array elements`() {
        rejects("""
            package app
            import wolin.*
            struct Enemy { var hp: ubyte }
            fun main() {
                val h: udword = 1
                reuRead<Enemy>(h) { e -> e.hp = 1 }
            }
        """.trimIndent(), "Cannot assign to val e")

        rejects("""
            package app
            import wolin.*
            fun main() {
                val h: udword = 1
                reuRead<uword>(h) { w -> w = 2 }
            }
        """.trimIndent(), "Cannot assign to val w")

        rejects("""
            package app
            import wolin.*
            fun main() {
                val h: udword = 1
                reuRead<ubyte[16]>(h) { buf -> buf[0] = 2 }
            }
        """.trimIndent(), "Cannot assign to val buf")

        rejects("""
            package app
            import wolin.*
            fun main() {
                val h: udword = 1
                reuRead<ubyte[]>(h) { buf -> buf[0]++ }
            }
        """.trimIndent(), "val buf")
    }

    @Test fun `reuRead and reuWrite reject bad type args, non-udword handles, traits, strings, and missing runtime`() {
        rejects("""
            package app
            import wolin.*
            fun main() { reuRead(1) { x -> } }
        """.trimIndent(), "type argument")

        rejects("""
            package app
            import wolin.*
            fun main() { reuWrite<ubyte>(1.toUword()) { x -> } }
        """.trimIndent(), "udword")

        rejects("""
            package app
            import wolin.*
            trait Shape { fun area(): uword }
            fun main() {
                val h: udword = 1
                reuWrite<Shape>(h) { s -> }
            }
        """.trimIndent(), "trait")

        rejects("""
            package app
            import wolin.*
            fun main() {
                val h: udword = 1
                reuRead<string>(h) { s -> }
            }
        """.trimIndent(), "string")

        rejects("""
            package app
            import wolin.*
            fun main() {
                val h: udword = 1
                reuRead<ubyte>(h) { a, b -> }
            }
        """.trimIndent(), "parameter")

        rejects("""
            package app
            fun main() {
                val h: udword = 1
                reuRead<ubyte>(h) { x -> }
            }
        """.trimIndent(), "Unknown function reuRead", withRuntime = false)
    }
}
