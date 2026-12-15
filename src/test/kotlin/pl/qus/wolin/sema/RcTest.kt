package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

/** `Rc<T>` shared owners: copyable 2-byte reference-counted handles. */
class RcTest {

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

    private val rcPrelude = """
        trait Drop { fun drop() {} }
        struct E { var hp: ubyte }
        impl E : Drop {}
        fun heapFree(ptr: uword) {}
        external fun <T> __rcFromUword(addr: uword): Rc<T>
        fun __rcRetain(h: uword): uword { return h }
        fun __rcRelease(h: uword): bool { return false }
        external fun mk(): Rc<E>
        external fun mkOpt(): Rc<E>?
        fun take(e: Rc<E>) {}
        fun hpOf(e: E^): ubyte { return e.hp }
        fun damage(var e: E^, n: ubyte) { e.hp -= n }
        fun f(e: Rc<E>) {}
    """.trimIndent()

    private fun program(body: String) = rcPrelude + "\n" + body.trimIndent()

    private fun rejectsProgram(files: List<SourceFile>, fragment: String) {
        val e = assertThrows<SemaException> { ProgramBuilder().build(files) }
        assertTrue(e.message!!.contains(fragment), "expected message to contain '$fragment', got: ${e.message}")
    }

    @Test fun `Rc locals parameters returns and arrays are accepted with Drop and runtime`() {
        check(program("""
            struct Holder { var child: Rc<E>; var kids: Rc<E>[ubyte, 3] }
            fun give(): Rc<E> { return mk() }
            fun main() {
                val a: Rc<E> = mk()
                val b: Rc<E> = a
                take(a)
                val c: Rc<E> = give()
                var kids: Rc<E>[ubyte, 3] = [a, mk()]
                var h: Holder
                h.child = a
                while (true) {}
            }
        """))
    }

    @Test fun `Rc element rules reject wrong arity non-struct missing Drop and nested handles`() {
        rejects(program("""
            fun main() { var e: Rc = mk(); while (true) {} }
        """), "Rc requires 1 type argument")
        rejects(program("""
            fun main() { var e: Rc<E, E> = mk(); while (true) {} }
        """), "Rc requires 1 type argument")
        rejects(program("""
            fun main() { var e: Rc<ubyte> = mk(); while (true) {} }
        """), "Rc<T> requires a struct type")
        rejects(program("""
            struct NoDrop { var hp: ubyte }
            external fun mkNoDrop(): Rc<NoDrop>
            fun main() { val e: Rc<NoDrop> = mkNoDrop(); while (true) {} }
        """), "NoDrop has no Drop impl")
        rejects(program("""
            fun main() { var e: Rc<Rc<E>> = mk(); while (true) {} }
        """), "Nested own type is not allowed")
        rejects(program("""
            fun main() { var e: Rc<own E> = mk(); while (true) {} }
        """), "Nested own type is not allowed")
    }

    @Test fun `Rc missing runtime helpers and bridge visibility are rejected`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            fun __rcRetain(h: uword): uword { return h }
            external fun mk(): Rc<E>
            fun main() { val e: Rc<E> = mk(); while (true) {} }
        """.trimIndent(), "Rc<T> requires wolin.heapFree")
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            fun heapFree(ptr: uword) {}
            fun __rcRetain(h: uword): uword { return h }
            external fun mk(): Rc<E>
            fun main() { val e: Rc<E> = mk(); while (true) {} }
        """.trimIndent(), "Rc<T> requires wolin.rc runtime")
        rejectsProgram(
            listOf(
                SourceFile("heap.kt", """
                    package wolin
                    trait Drop { fun drop() {} }
                    struct E { var hp: ubyte }
                    impl E : Drop {}
                    fun heapFree(ptr: uword) {}
                    fun __rcRetain(h: uword): uword { return h }
                    fun __rcRelease(h: uword): bool { return false }
                    external fun <T> __rcFromUword(addr: uword): Rc<T>
                """.trimIndent()),
                SourceFile("main.kt", """
                    package app
                    import wolin.*
                    fun main() {
                        val e: Rc<E> = __rcFromUword<E>(0)
                        while (true) {}
                    }
                """.trimIndent()),
            ),
            "rcFromUword is only available in package wolin",
        )
    }

    @Test fun `Rc does not convert to or from own uword or nullable without gate`() {
        rejects(program("""
            external fun mkOwn(): own E
            fun main() { val x: Rc<E> = mkOwn(); while (true) {} }
        """), "Attempt reassign")
        rejects(program("""
            fun main() { val u: uword = mk(); while (true) {} }
        """), "Attempt reassign")
        rejects(program("""
            external fun mkOwn(): own E
            fun main() { val o: own E = mkOwn(); val x: Rc<E> = o; while (true) {} }
        """), "Attempt reassign")
        rejects(program("""
            fun bad(e: Rc<E>?): ubyte { return e.hp }
            fun main() {}
        """), "nullable own T must be checked for null before use")
    }

    @Test fun `Rc copies do not move the source`() {
        check(program("""
            fun main() {
                val a: Rc<E> = mk()
                val b: Rc<E> = a
                val c: Rc<E> = a
                take(a)
                val hp: ubyte = hpOf(b)
                var x: Rc<E> = a
                x = a
                while (true) {}
            }
        """))
    }

    @Test fun `nullable Rc null checks narrowing overloads and defaults work`() {
        check(program("""
            fun pick(e: Rc<E>) {}
            fun pick(e: Rc<E>?) {}
            fun opt(e: Rc<E>? = null) {}
            fun flow(e: Rc<E>?): ubyte {
                if (e != null) {
                    e.hp = 1
                    val hp: ubyte = hpOf(e)
                    damage(e, 1)
                    val c: Rc<E> = e
                    return c.hp
                }
                if (e == null) {
                } else {
                    e.hp = 2
                }
                return 0
            }
            fun main() {
                var a: Rc<E>? = null
                var b: Rc<E>? = mk()
                a = mk()
                b = a
                b = null
                pick(null)
                pick(mk())
                opt()
                if (a == null) {}
                if (a != null) {}
                if (null == a) {}
                if (null != a) {}
                while (true) {}
            }
        """))
        rejects(program("""
            fun bad(): ubyte {
                var a: Rc<E>? = mk()
                a = null
                return a.hp
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun main() {
                if (mkOpt() == null) {}
                while (true) {}
            }
        """), "nullable owner must be bound to a local variable before checking")
        rejects(program("""
            fun main() {
                val e: Rc<E> = mk()
                if (e == null) {}
                while (true) {}
            }
        """), "Operator == is not defined")
    }

    @Test fun `Rc is rejected outside allowed storage and positions`() {
        rejects(program("""
            var g: Rc<E> = mk()
            fun main() {}
        """), "Rc<T> is not allowed in globals")
        rejects(program("""
            fun main() { var e: Rc<E>^0x2000 = mk(); while (true) {} }
        """), "Rc<T> cannot have an explicit address")
        rejects(program("""
            fun main() { volatile var e: Rc<E> = mk(); while (true) {} }
        """), "Rc<T> is not allowed in volatile storage")
        rejects(program("""
            volatile struct V { var child: Rc<E> }
            fun main() {}
        """), "Rc<T> is not allowed in volatile storage")
        rejects(program("""
            interrupt fun irq() { val e: Rc<E> = mk() }
            fun main() {}
        """), "Rc<T> is not allowed in an interrupt handler")
        rejects(program("""
            fun main() { var xs: Rc<E>[]; while (true) {} }
        """), "Rc<T> is not allowed in array views")
        rejects(program("""
            fun f(xs: Rc<E>[2]) {}
            fun main() {}
        """), "Rc<T> arrays are only allowed as local variables or struct fields")
        rejects(program("""
            fun g(): Rc<E>[2] { while (true) {} }
            fun main() {}
        """), "Rc<T> arrays are only allowed as local variables or struct fields")
        rejects(program("""
            fun declare(body: (Rc<E>) -> unit) {}
            fun main() {}
        """), "Rc<T> is not allowed in non-inlined function types")
        rejects(program("""
            fun callIt(body: () -> unit) { body() }
            fun main() {
                val e: Rc<E> = mk()
                callIt { e.hp = 1 }
                while (true) {}
            }
        """), "Rc<T> is not allowed in non-inlined closures")
        rejects(program("""
            fun Rc<E>.hit(): ubyte { return this.hp }
            fun main() {}
        """), "Rc<T> is only allowed as a local variable, parameter, or return type")
    }

    @Test fun `Rc fields must be var uninitialised non-nullable and non-recursive`() {
        rejects(program("""
            struct Holder { val child: Rc<E> }
            fun main() {}
        """), "Rc<T> field child must be var")
        rejects(program("""
            struct Holder { var child: Rc<E> = mk() }
            fun main() {}
        """), "Struct field child of Rc type cannot have an initialiser")
        rejects(program("""
            struct Holder { var child: Rc<E>? }
            fun main() {}
        """), "Rc<T>? is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            struct Node { var next: Rc<Node> }
            impl Node : Drop {}
            fun main() {}
        """), "Struct Node contains itself through Rc")
        rejects(program("""
            struct A { var b: Rc<B> }
            struct B { var a: Rc<A> }
            impl A : Drop {}
            impl B : Drop {}
            fun main() {}
        """), "contains itself through Rc")
    }

    @Test fun `Rc trait coercion is rejected`() {
        rejects(program("""
            trait Show { fun show() }
            struct X { var hp: ubyte }
            impl X : Drop {}
            impl X : Show { fun show() {} }
            external fun mkX(): Rc<X>
            fun use(s: Show) {}
            fun main() {
                val e: Rc<X> = mkX()
                use(e)
                while (true) {}
            }
        """), "Rc<T> cannot be used as a trait value")
    }

    @Test fun `Rc temporary composed and statement uses are rejected`() {
        rejects(program("""
            fun main() {
                val x: ubyte = mk().hp
                while (true) {}
            }
        """), "Rc<T> must be bound to a local variable")
        rejects(program("""
            impl E { fun hit(): ubyte { return this.hp } }
            fun main() {
                val x: ubyte = mk().hit()
                while (true) {}
            }
        """), "Rc<T> must be bound to a local variable")
        rejects(program("""
            fun main() {
                mk()
                while (true) {}
            }
        """), "Rc<T> must be bound to a local variable")
        rejects(program("""
            fun main() {
                var flag: bool = true
                val e: Rc<E> = if (flag) mk() else mk()
                while (true) {}
            }
        """), "Rc<T> must come from a call or a variable")
    }

    @Test fun `Rc fields and elements accept copies replacement and borrows`() {
        check(program("""
            struct Holder { var child: Rc<E> }
            impl E { fun hit(): ubyte { return this.hp } }
            fun main() {
                val e: Rc<E> = mk()
                var h: Holder
                h.child = mk()
                h.child = e
                val c: Rc<E> = h.child
                var kids: Rc<E>[2] = [e, mk()]
                kids[0] = h.child
                val d: Rc<E> = kids[1]
                h.child.hp = 5
                val hp: ubyte = h.child.hit()
                val hp2: ubyte = hpOf(h.child)
                damage(h.child, 1)
                while (true) {}
            }
        """))
        rejects(program("""
            struct Holder { var child: Rc<E> }
            fun main() {
                val h: Holder
                h.child = mk()
                while (true) {}
            }
        """), "Cannot assign to val h")
        check(program("""
            struct Holder { var child: Rc<E> }
            fun main() {
                val h: Holder
                h.child.hp = 5
                while (true) {}
            }
        """))
    }

    @Test fun `Rc local declaration requires an initializer and accepts inline lambdas`() {
        rejects(program("""
            fun main() {
                var e: Rc<E>
                while (true) {}
            }
        """), "An Rc local declaration requires an initializer")
        check(program("""
            inline fun useIt(body: () -> unit) { body() }
            fun main() {
                val e: Rc<E> = mk()
                useIt {
                    val f: Rc<E> = e
                    f.hp = 3
                }
                while (true) {}
            }
        """))
    }
}
