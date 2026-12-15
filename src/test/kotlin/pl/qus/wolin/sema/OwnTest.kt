package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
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

    @Test fun `own without a Drop impl is rejected`() {
        rejects("""
            struct E { var hp: ubyte }
            fun f(e: own E) {}
        """.trimIndent(), "has no Drop impl")
    }

    @Test fun `own accepts a Drop inherited through an ancestor trait`() {
        check("""
            trait Drop { fun drop() {} }
            trait Base : Drop {}
            struct S { var n: ubyte }
            impl S : Base {}
            external fun heapFree(ptr: uword)
            external fun mkS(): own S
            fun take(s: own S) {}
            fun main() {
                val s: own S = mkS()
                take(s)
            }
        """.trimIndent())
    }

    @Test fun `an inherent drop method does not shadow the Drop impl`() {
        check("""
            trait Drop { fun drop() {} }
            struct S { var n: ubyte }
            impl S { fun drop() {} }
            impl S : Drop { fun drop() {} }
            external fun heapFree(ptr: uword)
            external fun mkS(): own S
            fun take(s: own S) {}
            fun main() {
                val s: own S = mkS()
                take(s)
            }
        """.trimIndent())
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

    private val ownPrelude = """
        trait Drop { fun drop() {} }
        struct E { var hp: ubyte }
        impl E : Drop {}
        external fun heapFree(ptr: uword)
        external fun mk(): own E
        fun f(e: own E) {}
    """.trimIndent()

    private fun program(body: String) = ownPrelude + "\n" + body.trimIndent()

    @Test fun `own values move once and cannot be reused`() {
        rejects(
            program("""
                fun main() {
                    val a: own E = mk()
                    val b: own E = a
                    f(a)
                }
            """),
            "use of moved value a",
        )
    }

    @Test fun `an own value can be moved exactly once`() {
        check(program("""
            fun main() {
                val a: own E = mk()
                val b: own E = a
                f(b)
            }
        """))
    }

    @Test fun `returning an own local moves it`() {
        check(program("""
            fun give(): own E {
                val a: own E = mk()
                return a
            }
            fun main() {}
        """))
    }

    @Test fun `a branch join makes a maybe-moved owner unusable`() {
        rejects(
            program("""
                fun main() {
                    val a: own E = mk()
                    var flag: ubyte = 0
                    if (flag == 0) {
                        f(a)
                    }
                    f(a)
                }
            """),
            "a may have been moved",
        )
    }

    @Test fun `a move in a loop body is caught on the next iteration`() {
        rejects(
            program("""
                fun main() {
                    val a: own E = mk()
                    var i: ubyte = 0
                    while (i < 2) {
                        f(a)
                        f(a)
                        i++
                    }
                }
            """),
            "use of moved value a",
        )
    }

    @Test fun `a moved owner stays unavailable after a loop`() {
        rejects(
            program("""
                fun main() {
                    val a: own E = mk()
                    var i: ubyte = 0
                    while (i < 2) {
                        f(a)
                        i++
                    }
                    f(a)
                }
            """),
            "a may have been moved",
        )
    }

    @Test fun `an inlined lambda shares the caller's ownership state`() {
        rejects(
            program("""
                inline fun useIt(body: () -> unit) { body() }
                fun main() {
                    val a: own E = mk()
                    useIt { f(a) }
                    f(a)
                }
            """),
            "use of moved value a",
        )
    }

    @Test fun `an inlined lambda may declare and consume its own owner`() {
        check(program("""
            inline fun useIt(body: () -> unit) { body() }
            fun main() {
                useIt {
                    val b: own E = mk()
                    f(b)
                }
            }
        """))
    }

    @Test fun `a non-inlined lambda cannot capture an owner`() {
        rejects(
            program("""
                fun callIt(body: () -> unit) { body() }
                fun main() {
                    val a: own E = mk()
                    callIt { f(a) }
                }
            """),
            "own T is not allowed in non-inlined closures",
        )
    }

    @Test fun `own in a non-inlined function type is rejected`() {
        rejects(
            program("""
                fun declare(body: (own E) -> unit) { }
                fun main() {}
            """),
            "own T is not allowed in non-inlined function types",
        )
    }

    @Test fun `own in an inlined function type is accepted`() {
        check(program("""
            inline fun take(body: (own E) -> unit) { body(mk()) }
            fun main() {
                take { e -> e.hp = 2 }
            }
        """))
    }

    @Test fun `temporary owners are rejected`() {
        rejects(
            program("""
                fun main() {
                    var x: ubyte = mk().hp
                }
            """),
            "own T must be bound to a local variable",
        )
    }

    @Test fun `an own expression in statement position is rejected`() {
        rejects(
            program("""
                fun main() {
                    mk()
                }
            """),
            "own T must be bound to a local variable",
        )
    }

    @Test fun `own fields and arrays are accepted with Drop and heapFree`() {
        check(program("""
            struct Holder { var child: own E; var kids: own E[ubyte, 4] }
            struct Outer { var inner: Holder; var list: Holder[ubyte, 2] }
            fun main() {
                var localKids: own E[ubyte, 4] = []
                while (true) {}
            }
        """))
    }

    @Test fun `an own field without a Drop impl is rejected`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            external fun heapFree(ptr: uword)
            struct Holder { var child: own E }
            fun main() {}
        """.trimIndent(), "own E has no Drop impl")
    }

    @Test fun `an own field requires heapFree`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            struct Holder { var child: own E }
            fun main() {}
        """.trimIndent(), "own T requires wolin.heapFree")
    }

    @Test fun `own fields must be var and cannot have initializers`() {
        rejects(program("""
            struct Holder { val child: own E }
            fun main() {}
        """), "own T field child must be var")
        rejects(program("""
            struct Holder { var child: own E = mk() }
            fun main() {}
        """), "Struct field child of own type cannot have an initialiser")
    }

    @Test fun `recursive ownership is rejected`() {
        rejects(program("""
            struct Node { var next: own Node }
            impl Node : Drop {}
            fun main() {}
        """), "Struct Node contains itself through own")
        rejects(program("""
            struct A { var b: own B }
            struct B { var a: own A }
            impl A : Drop {}
            impl B : Drop {}
            fun main() {}
        """), "contains itself through own")
    }

    @Test fun `own slices are rejected`() {
        rejects(program("""
            fun main() { var xs: own E[]; while (true) {} }
        """), "own T is not allowed in array views")
        rejects(program("""
            struct Holder { var child: own E }
            fun main() { var xs: Holder[]; while (true) {} }
        """), "own T is not allowed in array views")
    }

    @Test fun `own arrays are restricted to locals and fields`() {
        rejects(program("""
            fun f(xs: own E[2]) {}
        """), "own T arrays are only allowed as local variables or struct fields")
        rejects(program("""
            fun g(): own E[2] { while (true) {} }
        """), "own T arrays are only allowed as local variables or struct fields")
    }

    @Test fun `own in a global is rejected`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            external fun heapFree(ptr: uword)
            external fun mk(): own E
            var g: own E = mk()
            fun main() {}
        """.trimIndent(), "own T is not allowed in globals")
        rejects(program("""
            struct Holder { var child: own E }
            var h: Holder
            fun main() {}
        """), "own T is not allowed in globals")
    }

    @Test fun `own in fixed or volatile storage is rejected`() {
        rejects(program("""
            struct Holder { var child: own E }
            fun main() { var h: Holder^0x2000; while (true) {} }
        """), "own T cannot have an explicit address")
        rejects(program("""
            struct Holder { var child: own E }
            fun main() { volatile var h: Holder; while (true) {} }
        """), "own T is not allowed in volatile storage")
        rejects(program("""
            volatile struct V { var child: own E }
            fun main() {}
        """), "own T is not allowed in volatile storage")
    }

    @Test fun `own in an interrupt handler is rejected transitively`() {
        rejects(program("""
            struct Holder { var child: own E }
            interrupt fun irq() { var h: Holder }
            fun main() {}
        """), "own T is not allowed in an interrupt handler")
    }

    @Test fun `whole-array assignment of an owning array is rejected`() {
        rejects(program("""
            fun main() {
                var b: own E[2]
                var a: own E[2]
                a = b
            }
        """), "Cannot assign an owning array; assign elements instead")
    }

    @Test fun `own fields and elements accept moves, replacement, move-out, and borrows`() {
        check(program("""
            struct Holder { var child: own E }
            impl E { fun hit(): ubyte { return this.hp } }
            fun hpOf(e: E^): ubyte { return e.hp }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun steal(var h: Holder): own E { return h.child }
            fun main() {
                var h: Holder
                h.child = mk()
                h.child = h.child
                h.child = mk()
                val c: own E = h.child
                var kids: own E[2]
                kids[0] = mk()
                f(kids[0])
                var k: own E = kids[1]
                k = kids[0]
                h.child.hp = 5
                val hp: ubyte = h.child.hit()
                val hp2: ubyte = hpOf(h.child)
                damage(h.child, 1)
                while (true) {}
            }
        """))
    }

    @Test fun `owner fields and elements can be moved out of mutable storage`() {
        check(program("""
            struct Holder { var child: own E }
            fun steal(var h: Holder): own E { return h.child }
            fun main() {
                var h: Holder
                h.child = mk()
                val c: own E = h.child
                var kids: own E[2]
                kids[1] = mk()
                val d: own E = kids[1]
                f(c)
                f(d)
                while (true) {}
            }
        """))
    }

    @Test fun `moving or assigning through a val struct root is rejected`() {
        rejects(program("""
            struct Holder { var child: own E }
            fun main() {
                val h: Holder
                val c: own E = h.child
                while (true) {}
            }
        """), "val h")
        rejects(program("""
            struct Holder { var child: own E }
            fun main() {
                val h: Holder
                f(h.child)
                while (true) {}
            }
        """), "val h")
        rejects(program("""
            struct Holder { var child: own E }
            fun main() {
                val h: Holder
                h.child = mk()
                while (true) {}
            }
        """), "Cannot assign to val h")
    }

    @Test fun `borrowing owner fields and elements through val storage is allowed`() {
        check(program("""
            struct Holder { var child: own E }
            fun hpOf(e: E^): ubyte { return e.hp }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun main() {
                val h: Holder
                val hp: ubyte = hpOf(h.child)
                damage(h.child, 1)
                while (true) {}
            }
        """))
    }

    @Test fun `temporary own receivers are still rejected`() {
        rejects(program("""
            impl E { fun hit(): ubyte { return this.hp } }
            fun main() {
                val x: ubyte = mk().hp
                while (true) {}
            }
        """), "own T must be bound to a local variable")
        rejects(program("""
            impl E { fun hit(): ubyte { return this.hp } }
            fun main() {
                val x: ubyte = mk().hit()
                while (true) {}
            }
        """), "own T must be bound to a local variable")
    }

    @Test fun `own array initializers move elements and local struct-array lists accept own fields`() {
        check(program("""
            struct Holder { var child: own E }
            fun main() {
                var kids: own E[2] = [mk(), mk()]
                var hs: Holder[2] = [[mk()]]
                var empty: Holder[2] = [[]]
                while (true) {}
            }
        """))
        rejects(program("""
            fun main() {
                var kids: own E[2] = [mk(), mk(), mk()]
                while (true) {}
            }
        """), "Too many array elements")
    }

    @Test fun `slices of owning arrays are rejected`() {
        rejects(program("""
            fun main() {
                var kids: own E[2]
                val x: ubyte = slice(kids, 0)[0].hp
                while (true) {}
            }
        """), "own T is not allowed in array views")
        rejects(program("""
            struct Holder { var child: own E }
            fun main() {
                var hs: Holder[2]
                val x: ubyte = slice(hs, 0)[0].child.hp
                while (true) {}
            }
        """), "own T is not allowed in array views")
    }

    @Test fun `owning aggregates are rejected in non-inlined function types and closures`() {
        rejects(program("""
            struct Holder { var child: own E }
            fun declare(f: (Holder) -> unit) {}
            fun main() {}
        """), "own T is not allowed in non-inlined function types")
        rejects(program("""
            fun declare(f: (own E[2]) -> unit) {}
            fun main() {}
        """), "own T is not allowed in non-inlined function types")
        rejects(program("""
            struct Holder { var child: own E }
            fun callIt(body: () -> unit) { body() }
            fun main() {
                var h: Holder
                callIt { h.child = mk() }
                while (true) {}
            }
        """), "own T is not allowed in non-inlined closures")
        rejects(program("""
            fun callIt(body: () -> unit) { body() }
            fun main() {
                var kids: own E[2]
                callIt { kids[0] = mk() }
                while (true) {}
            }
        """), "own T is not allowed in non-inlined closures")
    }

    @Test fun `pointee field writes through a val struct root are allowed`() {
        check(program("""
            struct Holder { var child: own E; var kids: own E[ubyte, 2] }
            fun main() {
                val h: Holder
                h.child.hp = 5
                h.kids[0].hp = 5
                while (true) {}
            }
        """))
    }

    @Test fun `nullable own locals parameters and returns work`() {
        check(program("""
            fun take(e: own E?) {}
            fun give(): own E? { return null }
            fun giveFromOwn(): own E? { return mk() }
            fun main() {
                var a: own E? = null
                var b: own E? = mk()
                b = null
                b = mk()
                take(null)
                take(mk())
                val c: own E? = a
                val d: own E? = b
                while (true) {}
            }
        """))
    }

    @Test fun `nullable own requires Drop and heapFree like non-null own`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            external fun heapFree(ptr: uword)
            fun main() {
                var e: own E? = null
                while (true) {}
            }
        """.trimIndent(), "own E has no Drop impl")
    }

    @Test fun `nullable own requires an initializer and cannot enter own T without narrowing`() {
        rejects(program("""
            fun main() {
                var e: own E?
                while (true) {}
            }
        """), "An own local declaration requires an initializer")
        rejects(program("""
            fun g(e: own E?) {
                f(e)
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
    }

    @Test fun `own T widens to own T? in initializers arguments and returns`() {
        check(program("""
            fun take(e: own E?) {}
            fun main() {
                val a: own E = mk()
                val b: own E? = a
                take(mk())
                val c: own E? = mk()
                while (true) {}
            }
        """))
    }

    @Test fun `nullable owner null comparisons work in both operand orders`() {
        check(program("""
            fun maybe(): own E? { return null }
            fun main() {
                var e: own E? = maybe()
                if (e == null) {}
                if (e != null) {}
                if (null == e) {}
                if (null != e) {}
                e = null
                val b: bool = e != null
                while (true) {}
            }
        """))
    }

    @Test fun `temporary nullable owner cannot be null-checked`() {
        rejects(program("""
            fun maybe(): own E? { return null }
            fun main() {
                if (maybe() == null) {}
                while (true) {}
            }
        """), "nullable owner must be bound to a local variable before checking")
    }

    @Test fun `non-null owner and owner-owner comparisons stay rejected`() {
        rejects(program("""
            fun main() {
                val e: own E = mk()
                if (e == null) {}
                while (true) {}
            }
        """), "Operator == is not defined for own values")
        rejects(program("""
            fun main() {
                var a: own E? = mk()
                var b: own E? = mk()
                if (a == b) {}
                while (true) {}
            }
        """), "Operator == is not defined for own values")
    }

    @Test fun `null overloads select the nullable owner parameter and report ambiguity`() {
        check(program("""
            fun pick(e: own E) {}
            fun pick(e: own E?) {}
            fun main() { pick(null) }
        """))
        rejects(program("""
            struct F { var hp: ubyte }
            impl F : Drop {}
            fun pick2(e: own E?) {}
            fun pick2(f: own F?) {}
            fun main() { pick2(null) }
        """), "Ambiguous overload for call to pick2")
    }

    @Test fun `nullable own parameter defaults accept null`() {
        check(program("""
            fun g(e: own E? = null) {}
            fun main() { g() }
        """))
    }

    @Test fun `nullable own fields and other nullable types are rejected`() {
        rejects(program("""
            struct Holder { var child: own E? }
            fun main() {}
        """), "own T? is only allowed as a local variable, parameter, or return type")
        rejects(program("""
            fun main() {
                var xs: own E[2]?
                while (true) {}
            }
        """), "Only own T, reuOwn T, or Rc<T> can be nullable")
    }

    @Test fun `if null checks narrow nullable owners for field access methods borrows and moves`() {
        check(program("""
            impl E { fun hit(): ubyte { return this.hp } }
            fun hpOf(e: E^): ubyte { return e.hp }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun useFields(e: own E?): ubyte {
                if (e != null) {
                    e.hp = 1
                    val a: ubyte = hpOf(e)
                    damage(e, 1)
                    return e.hit()
                }
                if (e == null) {
                } else {
                    e.hp = 2
                }
                return 0
            }
            fun main() {}
        """))
        rejects(program("""
            fun bad(e: own E?): ubyte {
                if (e != null) {}
                return e.hp
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        check(program("""
            fun take(e: own E?): ubyte {
                if (e != null) {
                    val c: own E = e
                    return c.hp
                }
                return 0
            }
            fun main() {}
        """))
    }

    @Test fun `early exits and loops narrow while loop mutation clears after exit`() {
        check(program("""
            fun early(e: own E?): ubyte {
                if (e == null) { return 0 }
                return e.hp
            }
            fun loop(e: own E?): ubyte {
                var total: ubyte = 0
                while (e != null) {
                    total += e.hp
                }
                return total
            }
            fun breaks(e: own E?): ubyte {
                var i: ubyte = 0
                while (i < 3) {
                    if (e == null) { break }
                    i += e.hp
                }
                return i
            }
            fun continues(e: own E?): ubyte {
                var i: ubyte = 0
                while (i < 3) {
                    if (e == null) { continue }
                    i += e.hp
                }
                return i
            }
            fun main() {}
        """))
        rejects(program("""
            fun bad(e: own E?): ubyte {
                while (e != null) { e.hp = 1 }
                return e.hp
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun bad(): ubyte {
                var e: own E? = mk()
                var i: ubyte = 0
                while (i < 2) {
                    if (i == 1) { e = null }
                    i++
                }
                return e.hp
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun bad(flag: bool): ubyte {
                var e: own E? = mk()
                while (e != null || flag) {
                    if (flag) { e = null; continue }
                    return e.hp
                }
                return 0
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
    }

    @Test fun `short-circuit null checks narrow the right operand`() {
        check(program("""
            fun ok(e: own E?): ubyte {
                if (e != null && e.hp > 0) { return e.hp }
                if (e == null || e.hp > 0) { return 1 }
                return 0
            }
            fun main() {}
        """))
        rejects(program("""
            fun bad(e: own E?): ubyte {
                if (e != null || e.hp > 0) { return 1 }
                return 0
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
    }

    @Test fun `assignments update nullable owner flow facts`() {
        check(program("""
            fun main() {
                var e: own E? = mk()
                e.hp = 1
                e = mk()
                e.hp = 2
                while (true) {}
            }
        """))
        rejects(program("""
            fun main() {
                var e: own E? = mk()
                e = null
                e.hp = 1
                while (true) {}
            }
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun main() {
                var e: own E? = mk()
                val c: own E = e
                val d: own E = e
                while (true) {}
            }
        """), "use of moved value e")
    }

    @Test fun `defer bodies start without inherited non-null facts and cannot establish caller facts`() {
        rejects(program("""
            fun main() {
                var e: own E? = mk()
                defer { e.hp = 1 }
                while (true) {}
            }
        """), "nullable own T must be checked for null before use")
        check(program("""
            fun main() {
                var e: own E? = mk()
                defer { if (e != null) { e.hp = 1 } }
                while (true) {}
            }
        """))
        rejects(program("""
            fun main() {
                var e: own E? = null
                defer { e = mk() }
                e.hp = 1
                while (true) {}
            }
        """), "nullable own T must be checked for null before use")
    }

    @Test fun `inlined lambda mutations clear touched caller facts`() {
        check(program("""
            inline fun runIt(f: () -> unit) { f() }
            fun main() {
                var e: own E? = null
                runIt { if (e != null) { e.hp = 1 } }
                while (true) {}
            }
        """))
        rejects(program("""
            inline fun runIt(f: () -> unit) { f() }
            fun main() {
                var e: own E? = mk()
                runIt { e = null }
                e.hp = 1
                while (true) {}
            }
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            inline fun runIt(f: () -> unit) { f() }
            fun main() {
                var e: own E? = mk()
                runIt {
                    skip@
                    if (e != null) {
                        e = null
                        return@skip
                    }
                }
                e.hp = 1
                while (true) {}
            }
        """), "nullable own T must be checked for null before use")
    }

    @Test fun `subjectless when guards narrow and owner subjects stay rejected`() {
        check(program("""
            fun guard(e: own E?): ubyte {
                when {
                    e != null -> { return e.hp }
                    else -> { return 0 }
                }
            }
            fun main() {}
        """))
        rejects(program("""
            fun bad(e: own E?): ubyte {
                when {
                    e != null, true -> { return e.hp }
                    else -> { return 0 }
                }
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun bad(e: own E?): ubyte {
                when (e) {
                    else -> { return 0 }
                }
            }
            fun main() {}
        """), "own T must be bound to a local variable")
    }

    @Test fun `nullable owner use gates cover dereference borrow and non-null moves`() {
        rejects(program("""
            fun bad(e: own E?): ubyte {
                e.hp = 1
                return 0
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun bad(e: own E?) {
                f(e)
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            fun hpOf(e: E^): ubyte { return e.hp }
            fun bad(e: own E?): ubyte {
                return hpOf(e)
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
        rejects(program("""
            impl E { fun hit(): ubyte { return this.hp } }
            fun bad(e: own E?): ubyte {
                return e.hit()
            }
            fun main() {}
        """), "nullable own T must be checked for null before use")
    }

    @Test fun `nested value-if branches merge ownership instead of checking sequentially`() {
        check(program("""
            fun main() {
                val a: own E = mk()
                var c: ubyte = 0
                var d: ubyte = 0
                val x: ubyte = if (c == 0) {
                    if (d == 0) { f(a); 1 } else { f(a); 2 }
                } else { 3 }
            }
        """))
    }

    @Test fun `a branch that re-owns an owner still joins as maybe moved`() {
        rejects(
            program("""
                fun main() {
                    var a: own E = mk()
                    var c: ubyte = 0
                    if (c == 0) { f(a) } else { a = mk() }
                    f(a)
                }
            """),
            "a may have been moved",
        )
    }

    @Test fun `an own if-branch tail is rejected`() {
        rejects(
            program("""
                fun main() {
                    var c: ubyte = 0
                    if (c == 0) { mk() }
                }
            """),
            "own T must be bound to a local variable",
        )
    }

    @Test fun `an own loop body tail is rejected`() {
        rejects(
            program("""
                fun main() {
                    var c: ubyte = 0
                    while (c == 0) { mk() }
                }
            """),
            "own T must be bound to a local variable",
        )
    }

    @Test fun `an own when subject is rejected`() {
        rejects(
            program("""
                fun main() {
                    when (mk()) { else -> {} }
                }
            """),
            "own T must be bound to a local variable",
        )
    }

    @Test fun `a composed own initializer is rejected`() {
        rejects(
            program("""
                fun main() {
                    val a: own E = mk()
                    var c: ubyte = 0
                    val b: own E = if (c == 0) a else a
                }
            """),
            "own T must come from a call or a variable move",
        )
    }

    @Test fun `a composed own argument is rejected`() {
        rejects(
            program("""
                fun main() {
                    val a: own E = mk()
                    var c: ubyte = 0
                    f(if (c == 0) a else a)
                }
            """),
            "own T must come from a call or a variable move",
        )
    }

    @Test fun `direct calls and variable moves remain valid own sources`() {
        check(program("""
            fun take(): own E {
                return mk()
            }
            fun main() {
                val a: own E = mk()
                val b: own E = a
                f(b)
            }
        """))
    }

    @Test fun `a composed own inline-lambda tail is rejected`() {
        rejects(
            program("""
                inline fun take(body: () -> own E): own E { return body() }
                fun main() {
                    val a: own E = mk()
                    var c: ubyte = 0
                    val b: own E = take { if (c == 0) a else a }
                }
            """),
            "own T must come from a call or a variable move",
        )
    }

    @Test fun `a nested value-if still joins re-owned branches as maybe moved`() {
        rejects(
            program("""
                fun main() {
                    var a: own E = mk()
                    var c: ubyte = 0
                    var d: ubyte = 0
                    val x: ubyte = if (c == 0) {
                        if (d == 0) { f(a); 1 } else { a = mk(); 2 }
                    } else { a = mk(); 3 }
                    f(a)
                }
            """),
            "a may have been moved",
        )
    }

    @Test fun `a block-wrapped own inline-lambda tail is rejected`() {
        rejects(
            program("""
                inline fun take(body: () -> own E): own E { return body() }
                fun main() {
                    val a: own E = mk()
                    val b: own E = take { { a } }
                }
            """),
            "own T must come from a call or a variable move",
        )
    }

    @Test fun `borrow parameters accept owners and struct lvalues without moving`() {
        check(program("""
            fun peek(e: E^): ubyte { return e.hp }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun main() {
                val a: own E = mk()
                damage(a, 1)
                val x: ubyte = peek(a)
                f(a)
            }
        """))
    }

    @Test fun `borrow parameters accept fields and array elements`() {
        check(program("""
            fun bump(var v: ubyte^) { v += 1 }
            fun read(v: ubyte^): ubyte { return v }
            fun main() {
                var s: E
                bump(s.hp)
                var arr: ubyte[4] = [1, 2, 3, 4]
                bump(arr[1])
                val x: ubyte = read(s.hp) + read(arr[1])
            }
        """))
    }

    @Test fun `a var borrow rejects a val root and a read-only view`() {
        rejects(program("""
            fun bump(var v: ubyte^) { v += 1 }
            fun main() {
                val n: ubyte = 1
                bump(n)
            }
        """), "Cannot pass val n")

        rejects(program("""
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun forward(e: E^) { damage(e, 1) }
            fun main() {}
        """), "Cannot pass val e")
    }

    @Test fun `overload resolution applies borrow argument checks`() {
        rejects("""
            fun bump(var v: ubyte^) { v += 1 }
            fun bump(flag: bool) { }
            fun main() {
                val n: ubyte = 1
                bump(n)
            }
        """.trimIndent(), "Cannot pass val n")

        rejects("""
            fun bump(var v: ubyte^) { v += 1 }
            fun bump(flag: bool) { }
            fun main() {
                bump(1)
            }
        """.trimIndent(), "variable, field, or array element")

        check("""
            fun bump(var v: ubyte^) { v += 1 }
            fun bump(flag: bool) { }
            fun main() {
                var n: ubyte = 1
                bump(n)
            }
        """.trimIndent())
    }

    @Test fun `an own argument selects the view overload by auto-borrow`() {
        check(program("""
            fun peek(addr: uword): ubyte { return 0 }
            fun peek(e: E^): ubyte { return e.hp }
            fun main() {
                val a: own E = mk()
                val x: ubyte = peek(a)
                f(a)
            }
        """))
    }

    @Test fun `a mutable view overload rejects val struct roots and accepts val owners`() {
        rejects(program("""
            fun damage(addr: uword) {}
            fun damage(var e: E^) {}
            fun main() {
                val s: E
                damage(s)
            }
        """), "Cannot pass val s")

        check(program("""
            fun damage(addr: uword) {}
            fun damage(var e: E^) {}
            fun main() {
                val a: own E = mk()
                damage(a)
            }
        """))
    }

    @Test fun `a fixed array does not exact-match a slice-element view overload`() {
        check("""
            fun f(x: ubyte[4]): ubyte { return x[0] }
            fun f(x: ubyte[]^): ubyte { return x[1] }
            fun main() {
                var a: ubyte[4] = [1, 2, 3, 4]
                val v: ubyte = f(a)
            }
        """.trimIndent())
    }

    @Test fun `impl methods accept borrow parameters`() {
        check("""
            struct S { var n: ubyte }
            impl S { fun bump(var v: ubyte^) { v += 1 } }
            fun main() {
                var s: S
                var x: ubyte = 1
                s.bump(s.n)
                s.bump(x)
            }
        """.trimIndent())
    }

    @Test fun `a read-only borrow rejects writes`() {
        rejects(program("""
            fun peek(v: ubyte^): ubyte {
                v = 1
                return v
            }
            fun main() {}
        """), "Cannot assign to val v")
    }

    @Test fun `a borrow rejects non-lvalue and temporary owner arguments`() {
        rejects(program("""
            fun peek(e: E^): ubyte { return e.hp }
            fun main() {
                val x: ubyte = peek(mk())
            }
        """), "owned variable")

        rejects(program("""
            fun read(v: ubyte^): ubyte { return v }
            fun main() {
                val x: ubyte = read(1)
            }
        """), "variable, field, or array element")
    }

    @Test fun `an escaping closure cannot capture a borrow parameter`() {
        rejects(program("""
            fun escape(e: E^): () -> ubyte { return { e.hp } }
            fun main() {}
        """), "escape")
    }

    @Test fun `an inlined closure may use a borrow parameter`() {
        check(program("""
            inline fun runBody(body: () -> ubyte): ubyte { return body() }
            fun peek(e: E^): ubyte { return runBody { e.hp } }
            fun main() {}
        """))
    }

    @Test fun `a terminating return tail in an inline lambda is accepted`() {
        check(program("""
            inline fun take(body: () -> own E): own E { return body() }
            fun choose(): own E {
                val a: own E = mk()
                var c: ubyte = 0
                return take { if (c == 0) { return a } else { return mk() } }
            }
            fun main() {}
        """))
    }

    @Test fun `an inlined lambda cannot move an owner borrowed by the same call`() {
        rejects(program("""
            inline fun peekRun(e: E^, body: () -> ubyte): ubyte { body(); return e.hp }
            fun dropIt(o: own E): ubyte { return o.hp }
            fun main() {
                val x: own E = mk()
                peekRun(x) { dropIt(x) }
            }
        """), "cannot move x while it is borrowed")
    }

    @Test fun `a later argument cannot move an owner borrowed earlier in the same call`() {
        rejects(program("""
            fun combine(e: E^, o: own E): ubyte { return e.hp }
            fun take(o: own E): ubyte { return o.hp }
            fun main() {
                val x: own E = mk()
                combine(x, take(x))
            }
        """), "cannot move x while it is borrowed")
    }

    @Test fun `a borrow of an owner field or element blocks moving the owner`() {
        val prelude = """
            trait Drop { fun drop() {} }
            struct S { var n: ubyte; var arr: ubyte[4] }
            impl S : Drop {}
            external fun heapFree(ptr: uword)
            external fun mkS(): own S
            fun mix(var v: ubyte^, o: own S) {}
        """.trimIndent()
        rejects(prelude + "\n" + """
            fun main() {
                val e: own S = mkS()
                mix(e.n, e)
            }
        """.trimIndent(), "cannot move e while it is borrowed")
        rejects(prelude + "\n" + """
            fun main() {
                val e: own S = mkS()
                mix(e.arr[0], e)
            }
        """.trimIndent(), "cannot move e while it is borrowed")
    }

    @Test fun `a borrow ends with the call so the owner can move afterwards`() {
        check(program("""
            inline fun peekRun(e: E^, body: () -> ubyte): ubyte { body(); return e.hp }
            fun peek(e: E^): ubyte { return e.hp }
            fun main() {
                val x: own E = mk()
                val a: ubyte = peek(x)
                val b: ubyte = peekRun(x) { 0 }
                val y: own E = x
            }
        """))
    }

    @Test fun `owners cannot be compared for equality`() {
        rejects(program("""
            fun main() {
                val a: own E = mk()
                val b: own E = mk()
                val same: bool = a == b
            }
        """), "not defined for own values")
    }

    private fun rejectsProgram(files: List<SourceFile>, fragment: String) {
        val e = assertThrows<SemaException> { ProgramBuilder().build(files) }
        assertTrue(e.message!!.contains(fragment), "expected message to contain '$fragment', got: ${e.message}")
    }

    private val wolinBridge = """
        package wolin
        trait Drop { fun drop() {} }
        struct E { var hp: ubyte }
        impl E : Drop {}
        external fun heapFree(ptr: uword)
        external fun <T> __ownFromUword(addr: uword): own T
    """.trimIndent()

    private val closureRuntimeStubs = """
        external fun __closureAllocEnv(totalBytes: uword): uword
        external fun __closureFreeEnv(env: uword)
        external fun __closureBoxAlloc(payloadBytes: uword): uword
        external fun __closureBoxRetain(boxPtr: uword)
        external fun __closureBoxRelease(boxPtr: uword)
    """.trimIndent()

    @Test fun `an interrupt handler cannot store an escaping capturing closure`() {
        rejects(closureRuntimeStubs + """

            var cb: (ubyte) -> ubyte
            interrupt fun irq() {
                var k: ubyte = 0
                cb = { x -> k + x }
            }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `an interrupt handler cannot call a helper that installs a closure`() {
        rejects(closureRuntimeStubs + """

            var cb: (ubyte) -> ubyte
            fun install() {
                var k: ubyte = 1
                cb = { x -> k + x }
            }
            interrupt fun irq() { install() }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `an interrupt handler cannot call freeClosure`() {
        rejects(closureRuntimeStubs + """

            fun escape(): () -> ubyte { return { 1 } }
            interrupt fun irq() {
                val cb: () -> ubyte = escape()
                freeClosure(cb)
            }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `an interrupt handler may call a pure helper`() {
        check("""
            fun helper(): ubyte { return 7 }
            interrupt fun irq() { val n: ubyte = helper() }
            fun main() {}
        """.trimIndent())
    }

    @Test fun `an interrupt handler cannot reach an allocating sub-trait impl`() {
        rejects("""
            external fun heapAlloc(bytes: uword): uword
            trait Reader { fun read(): ubyte }
            trait IoS : Reader {}
            struct F { var n: ubyte }
            impl F : IoS {
                fun read(): ubyte {
                    val p: uword = heapAlloc(4)
                    return 1
                }
            }
            fun dispatch(r: Reader): ubyte { return r.read() }
            interrupt fun irq() {
                var f: F
                val x: ubyte = dispatch(f)
            }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `an interrupt handler cannot call drop inherited from an ancestor trait`() {
        rejects("""
            trait Drop { fun drop() {} }
            trait Base : Drop {}
            struct S { var n: ubyte }
            impl S : Base {}
            var s: S
            interrupt fun irq() { s.drop() }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `an interrupt handler cannot call heapAlloc directly`() {
        rejects("""
            external fun heapAlloc(bytes: uword): uword
            interrupt fun irq() { val p: uword = heapAlloc(1) }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `an interrupt handler cannot call a helper that allocates`() {
        rejects("""
            external fun heapAlloc(bytes: uword): uword
            fun helper() { val p: uword = heapAlloc(4) }
            interrupt fun irq() { helper() }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `an interrupt handler cannot call a method that allocates`() {
        rejects("""
            external fun heapAlloc(bytes: uword): uword
            struct S { var n: ubyte }
            impl S { fun alloc() { val p: uword = heapAlloc(4) } }
            var s: S
            interrupt fun irq() { s.alloc() }
            fun main() {}
        """.trimIndent(), "heap allocation is not allowed in an interrupt handler")
    }

    @Test fun `own T is rejected in an interrupt handler`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            external fun heapFree(ptr: uword)
            external fun mk(): own E
            interrupt fun irq() { val e: own E = mk() }
            fun main() {}
        """.trimIndent(), "own T is not allowed in an interrupt handler")
    }

    @Test fun `the owner bridge is rejected outside package wolin`() {
        rejectsProgram(
            listOf(
                SourceFile("heap.kt", wolinBridge),
                SourceFile("main.kt", """
                    package app
                    import wolin.*
                    fun main() {
                        val e: own E = __ownFromUword<E>(0x4000)
                        while (true) {}
                    }
                """.trimIndent()),
            ),
            "ownFromUword is only available in package wolin",
        )
    }

    @Test fun `the owner bridge is accepted in package wolin`() {
        ProgramBuilder().build(
            listOf(
                SourceFile("heap.kt", wolinBridge + """

                    fun main() {
                        val e: own E = __ownFromUword<E>(0x4000)
                        while (true) {}
                    }
                """.trimIndent()),
            ),
        )
    }
}
