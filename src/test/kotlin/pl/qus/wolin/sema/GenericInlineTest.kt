package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GenericInlineTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message, ignoreCase = true), "Expected '$message', got: ${e.message}")
    }

    @Test fun `supports generic inline fun with sizeOf, defer, and val or var T^ views`() {
        check("""
            struct Box { var v: uword }
            fun acquire(): uword { return 0xc000 }
            fun release(a: uword) {}
            inline fun <T> bytesOf(): uword { return sizeOf<T>() }
            inline fun <T> borrowRead(body: (val v: T^) -> unit): bool {
                val addr: uword = acquire()
                if (addr == 0) return false
                defer { release(addr) }
                var view: T^addr
                body(view)
                return true
            }
            inline fun <T> borrowWrite(body: (var v: T^) -> unit): bool {
                val addr: uword = acquire()
                if (addr == 0) return false
                defer { release(addr) }
                var view: T^addr
                body(view)
                return true
            }
            fun <T> id(x: T): T { return x }
            fun main() {
                val sz: uword = bytesOf<Box>()
                val n: ubyte = id<ubyte>(7)
                borrowWrite<Box> { b -> b.v = sz + n.toUword() }
                borrowRead<Box> { b -> val r: uword = b.v }
                borrowWrite<ubyte[8]> { arr -> arr[0] = 1 }
                borrowRead<ubyte[]> { sl -> val x: ubyte = sl[0] }
                borrowWrite<uword> { w -> w = 99 }
            }
        """.trimIndent())
    }

    @Test fun `enforces read-only val T^ view and rejects escaping T^ view captures`() {
        rejects("""
            struct Enemy { var hp: ubyte }
            inline fun <T> ro(body: (val v: T^) -> unit) {
                var view: T^0xc000
                body(view)
            }
            fun bad() {
                ro<Enemy> { e -> e.hp = 1 }
            }
        """.trimIndent(), "Cannot assign to val e")

        rejects("""
            inline fun <T> ro(body: (val v: T^) -> unit) {
                var view: T^0xc000
                body(view)
            }
            fun bad() {
                ro<ubyte[8]> { buf -> buf[0] = 2 }
            }
        """.trimIndent(), "Cannot assign to val buf")

        rejects("""
            inline fun <T> ro(body: (val v: T^) -> unit) {
                var view: T^0xc000
                body(view)
            }
            fun bad() {
                ro<uword> { w -> w = 3 }
            }
        """.trimIndent(), "Cannot assign to val w")

        rejects("""
            struct Enemy { var hp: ubyte }
            inline fun <T> ro(body: (val v: T^) -> unit) {
                var view: T^0xc000
                body(view)
            }
            fun bad() {
                var escaped: () -> ubyte
                ro<Enemy> { e -> escaped = { e.hp } }
            }
        """.trimIndent(), "outlive")
    }

    @Test fun `rejects mismatched type argument counts, bounded type params, and T^ outside inline fun`() {
        rejects("""
            fun <T> f(x: T): T { return x }
            fun bad() { f<ubyte, uword>(1) }
        """.trimIndent(), "type argument")

        rejects("""
            fun nonInline(cb: (val v: ubyte^) -> unit) {}
        """.trimIndent(), "inline fun")

        rejects("""
            fun bad() { var x: ubyte^ }
        """.trimIndent(), "view type")

        rejects("""
            fun <T : ubyte> f(x: T): T { return x }
        """.trimIndent(), "bound")
    }

    @Test fun `monomorphises generic functions across modules`() {
        ProgramBuilder().build(
            listOf(
                SourceFile(
                    "lib.wtk",
                    """
                    package lib
                    const val EXTRA: uword = 2
                    inline fun <T> paddedSize(): uword { return sizeOf<T>() + EXTRA }
                    """.trimIndent(),
                ),
                SourceFile(
                    "main.wtk",
                    """
                    package app
                    import lib.*
                    struct Pair { var a: ubyte; var b: uword }
                    fun main(): uword { return paddedSize<Pair>() }
                    """.trimIndent(),
                ),
            ),
        )
    }
}
