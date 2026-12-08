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

    @Test fun `own in a struct field is rejected`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            struct Holder { var e: own E }
            fun main() {}
        """.trimIndent(), "own T is not allowed in struct fields")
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
    }

    @Test fun `own of an array is rejected`() {
        rejects("""
            trait Drop { fun drop() {} }
            struct E { var hp: ubyte }
            impl E : Drop {}
            external fun heapFree(ptr: uword)
            fun main() { var x: own E[2]; while (true) {} }
        """.trimIndent(), "own T is not allowed in arrays")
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
}
