package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

class DefaultAndNamedArgsTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.kt")!!))

    private fun checkMulti(vararg files: Pair<String, String>): Ast.Program =
        ProgramBuilder().build(files.map { (name, src) -> SourceFile(name, src) })

    private fun rejects(src: String, fragment: String) {
        val e = assertThrows<SemaException>("expected SemaException containing '$fragment'") { check(src) }
        assertTrue(
            e.message!!.contains(fragment, ignoreCase = true),
            "expected '$fragment', got: ${e.message}",
        )
    }

    private fun rejectsMulti(fragment: String, vararg files: Pair<String, String>) {
        val e = assertThrows<SemaException>("expected SemaException containing '$fragment'") { checkMulti(*files) }
        assertTrue(
            e.message!!.contains(fragment, ignoreCase = true),
            "expected '$fragment', got: ${e.message}",
        )
    }

    // ---- Basic defaults & named arguments ----

    @Test fun `positional trailing defaults compile`() {
        check(
            """
            fun f(a: ubyte, b: ubyte = 10, c: bool = false): ubyte {
                return if (c) a + b else a
            }
            fun main() {
                val r1: ubyte = f(1)
                val r2: ubyte = f(1, 2)
                val r3: ubyte = f(1, 2, true)
            }
            """.trimIndent(),
        )
    }

    @Test fun `all parameters defaulted allows zero-arg call`() {
        check(
            """
            fun f(a: ubyte = 1, b: uword = 300, s: string = "hi"): ubyte {
                return a
            }
            fun main() {
                val r: ubyte = f()
            }
            """.trimIndent(),
        )
    }

    @Test fun `named arguments allow reordering and skipping middle defaults`() {
        check(
            """
            fun f(a: ubyte = 1, b: uword, c: bool = false): uword {
                return if (c) b + a.toUword() else b
            }
            fun main() {
                val r1: uword = f(b = 100)
                val r2: uword = f(c = true, b = 200)
                val r3: uword = f(c = true, a = 5, b = 300)
                val r4: uword = f(3, c = true, b = 400)
            }
            """.trimIndent(),
        )
    }

    @Test fun `contextual integer literal typing works with named arguments and defaults`() {
        check(
            """
            fun f(a: uword = 1, b: byte = -5): uword {
                return a
            }
            fun main() {
                val r1: uword = f(b = -1)
                val r2: uword = f(a = 500)
            }
            """.trimIndent(),
        )
    }

    @Test fun `default expression type mismatch is rejected even when function is never called`() {
        rejects(
            """
            fun unused(x: ubyte = "bad") {}
            fun main() {}
            """.trimIndent(),
            "Attempt reassign",
        )
    }

    @Test fun `positional argument after named argument is rejected`() {
        rejects(
            """
            fun f(a: ubyte, b: ubyte) {}
            fun main() { f(a = 1, 2) }
            """.trimIndent(),
            "Positional argument is not allowed after a named argument",
        )
    }

    @Test fun `unknown named argument is rejected`() {
        rejects(
            """
            fun f(a: ubyte, b: ubyte = 1) {}
            fun main() { f(1, z = 2) }
            """.trimIndent(),
            "No parameter named 'z'",
        )
    }

    @Test fun `duplicate parameter passed positionally and by name is rejected`() {
        rejects(
            """
            fun f(a: ubyte, b: ubyte = 1) {}
            fun main() { f(1, a = 2) }
            """.trimIndent(),
            "already passed",
        )
    }

    @Test fun `duplicate named parameter is rejected`() {
        rejects(
            """
            fun f(a: ubyte = 1, b: ubyte = 2) {}
            fun main() { f(a = 1, a = 2) }
            """.trimIndent(),
            "already passed",
        )
    }

    @Test fun `missing required parameter is rejected`() {
        rejects(
            """
            fun f(a: ubyte = 1, b: ubyte, c: ubyte = 3) {}
            fun main() { f(c = 4) }
            """.trimIndent(),
            "No value passed for parameter 'b'",
        )
    }

    @Test fun `too many positional arguments rejected`() {
        rejects(
            """
            fun f(a: ubyte, b: ubyte = 1) {}
            fun main() { f(1, 2, 3) }
            """.trimIndent(),
            "expects",
        )
    }

    // ---- General default expressions & earlier parameters ----

    @Test fun `default expression can reference const val, enum, global, and function call`() {
        check(
            """
            enum Mode { FAST = 1, SLOW = 2 }
            const val BASE: ubyte = 10
            var g: ubyte = 5
            fun helper(): ubyte { return g + 1 }
            fun f(a: ubyte = BASE, m: Mode = Mode.FAST, h: ubyte = helper()): ubyte {
                return a + m + h
            }
            fun main() { val r: ubyte = f() }
            """.trimIndent(),
        )
    }

    @Test fun `default expression can reference earlier parameters`() {
        check(
            """
            fun f(a: ubyte, b: ubyte = a + 1, c: ubyte = a + b): ubyte {
                return c
            }
            fun main() {
                val r1: ubyte = f(5)
                val r2: ubyte = f(5, 10)
            }
            """.trimIndent(),
        )
    }

    @Test fun `default expression cannot reference itself or later parameters`() {
        rejects(
            """
            fun f(a: ubyte = a + 1) {}
            fun main() {}
            """.trimIndent(),
            "Unknown variable a",
        )
        rejects(
            """
            fun f(a: ubyte = b, b: ubyte = 1) {}
            fun main() {}
            """.trimIndent(),
            "Unknown variable b",
        )
    }

    @Test fun `control-flow jumps inside default expressions are rejected`() {
        rejects(
            """
            fun f(a: ubyte = if (true) { return 1 } else { 2 }): ubyte { return a }
            fun main() {}
            """.trimIndent(),
            "Control-flow jump",
        )
    }

    // ---- Forbidden parameter kinds ----

    @Test fun `default on out, var struct, and borrowed view parameters are rejected`() {
        rejects(
            """
            fun rom^0xffc0(out err: bool^CPU.C = false): ubyte^CPU.A
            fun main() {}
            """.trimIndent(),
            "out parameter err cannot have a default value",
        )
        rejects(
            """
            struct P { var x: ubyte = 0 }
            var gp: P
            fun f(var p: P = gp) {}
            fun main() {}
            """.trimIndent(),
            "var parameter p cannot have a default value",
        )
        rejects(
            """
            struct P { var x: ubyte = 0 }
            var gp: P
            inline fun f(p: P^ = gp) {}
            fun main() {}
            """.trimIndent(),
            "Borrowed view parameter p cannot have a default value",
        )
    }

    // ---- Cross-file defaults & visibility ----

    @Test fun `cross-file default can use declaring file private helpers and constants`() {
        checkMulti(
            "lib.kt" to """
                package lib
                private const val SECRET: ubyte = 7
                private var counter: ubyte = 1
                private fun nextVal(): ubyte { counter++; return counter }
                fun compute(a: ubyte = SECRET, b: ubyte = nextVal()): ubyte {
                    return a + b
                }
            """.trimIndent(),
            "app.kt" to """
                package app
                import lib.compute
                fun main() {
                    val x: ubyte = compute()
                    val y: ubyte = compute(b = 10)
                }
            """.trimIndent(),
        )
    }

    // ---- Methods & Traits ----

    @Test fun `inherent method default can reference this and earlier parameters`() {
        check(
            """
            struct Box { var w: ubyte = 10 }
            impl Box {
                fun area(h: ubyte = this.w, scale: ubyte = h): ubyte {
                    return this.w + h + scale
                }
            }
            fun main() {
                var b: Box
                val a1: ubyte = b.area()
                val a2: ubyte = b.area(scale = 3)
            }
            """.trimIndent(),
        )
    }

    @Test fun `trait method default works for both dynamic and concrete calls`() {
        check(
            """
            trait Drawable {
                fun draw(x: ubyte, color: ubyte = 1, bold: bool = false): ubyte
            }
            struct Box { var v: ubyte = 0 }
            impl Box : Drawable {
                fun draw(px: ubyte, c: ubyte, b: bool): ubyte {
                    return if (b) px + c else px
                }
            }
            fun run(d: Drawable): ubyte {
                return d.draw(5) + d.draw(5, bold = true)
            }
            fun main() {
                var b: Box
                val r1: ubyte = b.draw(5)
                val r2: ubyte = b.draw(5, b = true)
                val r3: ubyte = run(b)
            }
            """.trimIndent(),
        )
    }

    @Test fun `overriding trait impl method cannot specify default values`() {
        rejects(
            """
            trait T { fun f(x: ubyte = 1) }
            struct S { var v: ubyte = 0 }
            impl S : T { fun f(x: ubyte = 2) {} }
            fun main() {}
            """.trimIndent(),
            "overriding trait impl method cannot specify default",
        )
    }

    @Test fun `this is rejected in trait method parameter default`() {
        rejects(
            """
            trait T {
                fun helper(): ubyte
                fun f(x: ubyte = this.helper())
            }
            fun main() {}
            """.trimIndent(),
            "this",
        )
    }

    // ---- Overload resolution ----

    @Test fun `exact non-defaulted overload beats defaulted overload`() {
        check(
            """
            fun f(a: ubyte): ubyte { return 1 }
            fun f(a: ubyte, b: ubyte = 10): ubyte { return 2 }
            fun main() {
                val r1: ubyte = f(5)
                val r2: ubyte = f(5, 6)
                val r3: ubyte = f(5, b = 6)
            }
            """.trimIndent(),
        )
    }

    @Test fun `ambiguous defaulted overloads are rejected, disambiguated by name`() {
        rejects(
            """
            fun f(a: ubyte, b: ubyte = 1): ubyte { return 1 }
            fun f(a: ubyte, c: bool = false): ubyte { return 2 }
            fun main() { val r: ubyte = f(5) }
            """.trimIndent(),
            "Ambiguous overload",
        )
        check(
            """
            fun f(a: ubyte, b: ubyte = 1): ubyte { return 1 }
            fun f(a: ubyte, c: bool = false): ubyte { return 2 }
            fun main() {
                val r1: ubyte = f(5, b = 2)
                val r2: ubyte = f(5, c = true)
            }
            """.trimIndent(),
        )
    }

    // ---- Trailing lambda, inline, generic, ROM, external ----

    @Test fun `trailing lambda binds to last parameter when earlier params have defaults`() {
        check(
            """
            inline fun repeat(times: ubyte = 1, body: (ubyte) -> unit) {
                var i: ubyte = 0
                while (i < times) {
                    body(i)
                    i++
                }
            }
            fun main() {
                var sum: ubyte = 0
                repeat { i -> sum = sum + i }
                repeat(times = 3) { i -> sum = sum + i }
            }
            """.trimIndent(),
        )
    }

    @Test fun `generic function with default using type parameter compiles`() {
        check(
            """
            struct Pair { var a: ubyte = 0; var b: uword = 0 }
            fun <T> allocCount(count: ubyte = 1, sz: uword = sizeOf<T>()): uword {
                return count.toUword() * sz
            }
            fun main() {
                val r1: uword = allocCount<Pair>()
                val r2: uword = allocCount<Pair>(count = 4)
            }
            """.trimIndent(),
        )
    }

    @Test fun `fixed-address ROM and external functions support defaults and named args`() {
        check(
            """
            fun plot^0xfff0(get: bool^CPU.C = true, row: ubyte^CPU.X = 0, col: ubyte^CPU.Y = 0): uword^CPU.XY
            external fun extAdd(a: ubyte, b: ubyte = 1): ubyte
            fun main() {
                val cur: uword = plot()
                plot(get = false, row = 5, col = 10)
                val s: ubyte = extAdd(4)
            }
            """.trimIndent(),
        )
    }

    @Test fun `named arguments rejected on intrinsics and function-value calls`() {
        rejects(
            """
            fun main() {
                var x: ubyte = 1
                val a: uword = addrOf(target = x)
            }
            """.trimIndent(),
            "Named arguments are not allowed on addrOf",
        )
        rejects(
            """
            fun add(a: ubyte, b: ubyte): ubyte { return a + b }
            fun main() {
                val fn: (ubyte, ubyte) -> ubyte = { x, y -> x + y }
                val r: ubyte = fn(a = 1, b = 2)
            }
            """.trimIndent(),
            "Named arguments are not allowed",
        )
    }

    @Test fun `interrupt heap safety rejects omitted heap default but allows explicit non-heap arg`() {
        rejects(
            """
            fun heapAlloc(n: uword): uword { return n }
            fun helper(p: uword = heapAlloc(8)): uword { return p }
            interrupt fun irq() {
                val x: uword = helper()
            }
            fun main() {}
            """.trimIndent(),
            "heap allocation is not allowed in an interrupt handler",
        )
        check(
            """
            fun heapAlloc(n: uword): uword { return n }
            fun helper(p: uword = heapAlloc(8)): uword { return p }
            interrupt fun irq() {
                val x: uword = helper(0)
            }
            fun main() {}
            """.trimIndent(),
        )
    }
}
