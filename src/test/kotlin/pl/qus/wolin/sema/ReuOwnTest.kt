package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

/** `reuOwn T` owns a 4-byte handle to a REU heap object. */
class ReuOwnTest {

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

    private val reuPrelude = """
        trait Drop { fun drop() {} }
        struct E { var hp: ubyte }
        impl E : Drop {}
        fun heapFree(ptr: uword) {}
        fun reuPinRead(h: udword): uword { return 0 }
        fun reuPinWrite(h: udword): uword { return 0 }
        fun reuUnpin(h: udword) {}
        fun reuFree(h: udword): bool { return false }
        external fun mk(): reuOwn E
        external fun mkOpt(): reuOwn E?
        fun f(e: reuOwn E) {}
        fun hpOf(e: E^): ubyte { return e.hp }
        fun damage(var e: E^, n: ubyte) { e.hp -= n }
    """.trimIndent()

    private fun program(body: String) = reuPrelude + "\n" + body.trimIndent()

    @Test fun `reuOwn locals parameters and returns are accepted with Drop and REU runtime`() {
        check(program("""
            fun take(e: reuOwn E) {}
            fun give(): reuOwn E { return mk() }
            fun main() {
                val a: reuOwn E = mk()
                take(a)
                while (true) {}
            }
        """))
    }

    @Test fun `reuOwn element rules reject non-struct missing Drop and oversized structs`() {
        rejects(program("""
            fun main() { var e: reuOwn ubyte = mk(); while (true) {} }
        """), "reuOwn")
        rejects(program("""
            struct NoDrop { var hp: ubyte }
            external fun mkNoDrop(): reuOwn NoDrop
            fun main() { var e: reuOwn NoDrop = mkNoDrop(); while (true) {} }
        """), "has no Drop impl")
        rejects(program("""
            struct Big { var raw: ubyte[uword, 2048]; var hp: ubyte }
            impl Big : Drop {}
            external fun mkBig(): reuOwn Big
            fun main() { var b: reuOwn Big = mkBig(); while (true) {} }
        """), "reuOwn T size must fit the REU cache (1..2048 bytes)")
    }

    @Test fun `reuOwn is rejected outside locals parameters and returns`() {
        rejects(program("""
            struct Holder { var child: reuOwn E }
            fun main() {}
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun main() { var xs: reuOwn E[2]; while (true) {} }
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            var g: reuOwn E = mk()
            fun main() {}
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun main() { var e: reuOwn E^0x2000 = mk(); while (true) {} }
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun main() { var e: reuOwn E^CPU.A = mk(); while (true) {} }
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun main() { volatile var e: reuOwn E = mk(); while (true) {} }
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            interrupt fun irq() { var e: reuOwn E = mk() }
            fun main() {}
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun main() { var xs: reuOwn E[]; while (true) {} }
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun declare(body: (reuOwn E) -> unit) {}
            fun main() {}
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun callIt(body: () -> unit) { body() }
            fun main() {
                val e: reuOwn E = mk()
                callIt { e.hp = 1 }
                while (true) {}
            }
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun reuOwn E.hit(): ubyte { return this.hp }
            fun main() {}
        """), "reuOwn T is only allowed as a local variable, parameter, or return type")
    }

    @Test fun `non-owner nullable types and nested owners are rejected`() {
        rejects(program("""
            fun main() { var x: ubyte? = null; while (true) {} }
        """), "Only own T, reuOwn T, or Rc<T> can be nullable")
        rejects(program("""
            fun main() { var x: own reuOwn E; while (true) {} }
        """), "Nested own type is not allowed")
        rejects(program("""
            fun main() { var x: reuOwn own E; while (true) {} }
        """), "Nested own type is not allowed")
        rejects(program("""
            fun main() { var x: reuOwn reuOwn E; while (true) {} }
        """), "Nested own type is not allowed")
    }

    @Test fun `reuOwn missing runtime symbols and bridge visibility are rejected`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            fun reuPinWrite(h: udword): uword { return 0 }
            fun reuUnpin(h: udword) {}
            fun reuFree(h: udword): bool { return false }
            external fun mk(): reuOwn E
            fun main() { val e: reuOwn E = mk(); while (true) {} }
        """.trimIndent(), "reuOwn T requires wolin.reu_heap")
        rejectsProgram(
            listOf(
                SourceFile("reu_heap.kt", """
                    package wolin
                    trait Drop { fun drop() {} }
                    struct E { var hp: ubyte }
                    impl E : Drop {}
                    fun reuPinRead(h: udword): uword { return 0 }
                    fun reuPinWrite(h: udword): uword { return 0 }
                    fun reuUnpin(h: udword) {}
                    fun reuFree(h: udword): bool { return false }
                    external fun <T> __reuOwnFromUword(handle: udword): reuOwn T
                """.trimIndent()),
                SourceFile("main.kt", """
                    package app
                    import wolin.*
                    fun main() {
                        val e: reuOwn E = __reuOwnFromUword<E>(0)
                        while (true) {}
                    }
                """.trimIndent()),
            ),
            "reuOwnFromUword is only available in package wolin",
        )
    }

    @Test fun `reuOwn does not assign to or from own T or udword`() {
        rejects(program("""
            external fun mkOwn(): own E
            fun main() { val x: reuOwn E = mkOwn(); while (true) {} }
        """), "Attempt reassign")
        rejects(program("""
            fun main() { val u: udword = mk(); while (true) {} }
        """), "Attempt reassign")
        rejects(program("""
            external fun mkOwn(): own E
            fun main() { val o: own E = mk(); val x: reuOwn E = o; while (true) {} }
        """), "Attempt reassign")
    }

    @Test fun `reuOwn moves and nullable widening work`() {
        check(program("""
            fun main() {
                val a: reuOwn E = mk()
                val b: reuOwn E = a
                b.hp = 1
                while (true) {}
            }
        """))
        rejects(program("""
            fun main() {
                val a: reuOwn E = mk()
                val b: reuOwn E = a
                f(a)
                while (true) {}
            }
        """), "use of moved value a")
        check(program("""
            fun main() {
                val c: reuOwn E? = mk()
                var d: reuOwn E? = null
                val e: reuOwn E? = c
                while (true) {}
            }
        """))
        check(program("""
            fun giveNull(): reuOwn E? { return null }
            fun giveOwn(): reuOwn E? { return mk() }
            fun takeOpt(e: reuOwn E?) {}
            fun main() {
                var e: reuOwn E? = mkOpt()
                if (e == null) {}
                if (e != null) {}
                if (null == e) {}
                if (null != e) {}
                e = null
                e = mk()
                takeOpt(null)
                val b: bool = e != null
                while (true) {}
            }
        """))
        rejects(program("""
            fun main() {
                if (mkOpt() == null) {}
                while (true) {}
            }
        """), "nullable owner must be bound to a local variable before checking")
        rejects(program("""
            fun main() {
                val e: reuOwn E = mk()
                if (e == null) {}
                while (true) {}
            }
        """), "Operator == is not defined for own values")
        rejects(program("""
            fun main() {
                var a: reuOwn E? = mk()
                var b: reuOwn E? = mk()
                if (a == b) {}
                while (true) {}
            }
        """), "Operator == is not defined for own values")
    }

    @Test fun `reuOwn null flow and gates follow own T? rules`() {
        check(program("""
            fun flow(e: reuOwn E?): ubyte {
                if (e != null) {
                    e.hp = 1
                    val hp: ubyte = hpOf(e)
                    damage(e, 1)
                    val c: reuOwn E = e
                    return c.hp
                }
                return 0
            }
            fun main() {}
        """))
        rejects(program("""
            fun bad(e: reuOwn E?): ubyte {
                e.hp = 1
                return 0
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun bad(e: reuOwn E?) {
                f(e)
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun bad(e: reuOwn E?): ubyte {
                return hpOf(e)
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun bad(e: reuOwn E?): ubyte {
                val c: reuOwn E = e
                return c.hp
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        check(program("""
            fun pick(e: reuOwn E) {}
            fun pick(e: reuOwn E?) {}
            fun main() { pick(null) }
        """))
        rejects(program("""
            struct F { var hp: ubyte }
            impl F : Drop {}
            external fun mkF(): reuOwn F?
            fun pick2(e: reuOwn E?) {}
            fun pick2(f: reuOwn F?) {}
            fun main() { pick2(null) }
        """), "Ambiguous overload for call to pick2")
    }

    @Test fun `reuOwn trait coercion is rejected`() {
        rejects(program("""
            trait Show { fun show() }
            struct X { var hp: ubyte }
            impl X : Drop {}
            impl X : Show { fun show() {} }
            external fun mkX(): reuOwn X
            fun use(s: Show) {}
            fun main() {
                val e: reuOwn X = mkX()
                use(e)
                while (true) {}
            }
        """), "reuOwn T cannot be used as a trait value")
    }


    @Test fun `reuOwn overloaded struct parameter checks nullable and borrow`() {
        rejects(program("""
            fun pick(a: ubyte, s: E) {}
            fun pick(a: uword, s: E) {}
            fun bad(e: reuOwn E?): ubyte {
                pick(1, e)
                return 0
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun pick(a: ubyte, s: E, t: reuOwn E) {}
            fun pick(a: uword, s: E, t: reuOwn E) {}
            fun main() {
                val e: reuOwn E = mk()
                pick(1, e, e)
                while (true) {}
            }
        """), "cannot move e while it is borrowed")
    }

    @Test fun `reuOwn element structs reject trait and function fields`() {
        rejects(program("""
            trait Show { fun show() }
            struct Bad { var s: Show }
            impl Bad : Drop {}
            external fun mkBad(): reuOwn Bad
            fun main() { val b: reuOwn Bad = mkBad(); while (true) {} }
        """), "reuOwn T cannot contain trait or function fields")
    }

    @Test fun `reuOwn method receiver is borrowed while checking arguments`() {
        rejects(program("""
            impl E { fun hit(n: ubyte): ubyte { return this.hp } }
            fun consume(x: reuOwn E): ubyte { return 1 }
            fun main() {
                val e: reuOwn E = mk()
                val r: ubyte = e.hit(consume(e))
                while (true) {}
            }
        """), "cannot move e while it is borrowed")
    }

    @Test fun `reuOwn temporary dereference and un-narrowed borrow are rejected`() {
        rejects(program("""
            fun main() {
                val x: ubyte = mk().hp
                while (true) {}
            }
        """), "own T must be bound to a local variable")
        rejects(program("""
            fun bad(e: reuOwn E?): ubyte {
                return hpOf(e)
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
    }

    private fun rejectsProgram(files: List<SourceFile>, fragment: String) {
        val e = assertThrows<SemaException> { ProgramBuilder().build(files) }
        assertTrue(e.message!!.contains(fragment), "expected message to contain '$fragment', got: ${e.message}")
    }
}
