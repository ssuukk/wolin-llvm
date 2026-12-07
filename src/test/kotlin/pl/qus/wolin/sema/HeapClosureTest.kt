package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HeapClosureTest {
    private val heapStub = """
        package wolin
        fun __closureAllocEnv(totalBytes: uword): uword { return 0x4000 }
        fun __closureBoxAlloc(payloadBytes: uword): uword { return 0x4100 }
        fun __closureBoxRetain(boxPtr: uword) {}
        fun __closureBoxRelease(boxPtr: uword) {}
        fun __closureFreeEnv(env: uword) {}
    """.trimIndent()

    private val reuStub = """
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
    """.trimIndent()

    private fun checkWithHeap(src: String): Ast.Program =
        ProgramBuilder().build(
            listOf(
                SourceFile("heap.wtk", heapStub),
                SourceFile("reu_heap.wtk", reuStub),
                SourceFile("main.wtk", src),
            ),
        )

    private fun checkBare(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, message: String, withHeap: Boolean = true) {
        val e = assertFailsWith<SemaException> {
            if (withHeap) checkWithHeap(src) else checkBare(src)
        }
        assertTrue(e.message!!.contains(message, ignoreCase = true), "Expected '$message', got: ${e.message}")
    }

    @Test fun `allows escaping larger than 2-byte val and mutable var closures when heap_wtk is linked`() {
        val prog = checkWithHeap("""
            package app
            import wolin.*

            struct Holder { var cb: () -> ubyte }
            var globalCb: (ubyte) -> ubyte

            fun makeBigVal(a: ubyte, b: ubyte, c: ubyte): (ubyte) -> ubyte {
                return { x -> x + a + b + c }
            }

            fun makeCounter(start: ubyte): () -> ubyte {
                var count: ubyte = start
                return {
                    count++
                    count
                }
            }

            fun setup() {
                var k: ubyte = 5
                globalCb = { x -> k += x; k }
                var h: Holder
                h.cb = { k }
                val c: () -> ubyte = makeCounter(10)
                freeClosure(c)
                freeClosure(globalCb)
            }
        """.trimIndent())
        assertTrue(prog.heapClosureRuntime != null)
    }

    @Test fun `still rejects escaping REU views, local structs, this, and missing heap_wtk`() {
        rejects("""
            package app
            import wolin.*
            struct Enemy { var hp: ubyte }
            fun bad() {
                val h: udword = 1
                var escaped: () -> ubyte
                reuRead<Enemy>(h) { e ->
                    escaped = { e.hp }
                }
            }
        """.trimIndent(), "outlive")

        rejects("""
            package app
            import wolin.*
            struct S { var v: ubyte }
            fun bad(): () -> ubyte {
                var s: S
                return { s.v }
            }
        """.trimIndent(), "S cannot")

        rejects("""
            package app
            import wolin.*
            struct S { var v: ubyte }
            impl S {
                fun bad(): () -> ubyte {
                    return { this.v }
                }
            }
        """.trimIndent(), "this")

        rejects("""
            package app
            import wolin.*
            fun bad() {
                val x: uword = 1
                freeClosure(x)
            }
        """.trimIndent(), "closure")

        rejects("""
            fun bad(): () -> ubyte {
                var k: ubyte = 0
                return { k++ }
            }
        """.trimIndent(), "heap.wtk", withHeap = false)
    }
}
