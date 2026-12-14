package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

class ExtensionFunctionTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.kt")!!))

    private fun checkFiles(vararg files: Pair<String, String>): Ast.Program {
        val sources = files.map { (name, src) -> SourceFile(name, src) }
        val built = ProgramBuilder().build(sources)
        return TypeChecker().check(built)
    }

    private fun rejects(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    private fun rejectsFiles(fragment: String, vararg files: Pair<String, String>) {
        val e = assertThrows<SemaException> { checkFiles(*files) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `trait extension callable on trait, subtrait, and implementing struct`() {
        check(
            """
            trait Stream {
                fun writeByte(b: ubyte): bool
            }
            trait BuffStream : Stream {
                fun flush()
            }
            struct Mem { var count: ubyte }
            impl Mem : BuffStream {
                fun writeByte(b: ubyte): bool { this.count++; return true }
                fun flush() {}
            }
            fun Stream.writeTwice(b: ubyte): ubyte {
                var n: ubyte = 0
                if (this.writeByte(b)) n++
                if (this.writeByte(b)) n++
                return n
            }
            var m: Mem
            fun main() {
                val a: ubyte = m.writeTwice(1)
                var s: Stream = m
                val b: ubyte = s.writeTwice(2)
                var bs: BuffStream = m
                val c: ubyte = bs.writeTwice(3)
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `scalar, string, and slice extensions work`() {
        check(
            """
            fun ubyte.double(): ubyte { return this + this }
            fun string.firstByte(): ubyte { return this[0] }
            fun ubyte[].nth(i: ubyte): ubyte { return this[i] }
            var buf: ubyte[4] = [10, 20, 30, 40]
            fun main() {
                val x: ubyte = 5
                val y: ubyte = x.double()
                val z: ubyte = "hi".firstByte()
                val a: ubyte = buf.nth(2)
                val b: ubyte = "abc".nth(1)
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `struct extension receiver is immutable`() {
        check(
            """
            struct Point { var x: ubyte; var y: ubyte }
            fun Point.sum(): ubyte { return this.x + this.y }
            var p: Point
            fun main() { val s: ubyte = p.sum(); while (true) {} }
            """.trimIndent(),
        )
        rejects(
            """
            struct Point { var x: ubyte }
            fun Point.bump() { this.x = 1 }
            fun main() {}
            """.trimIndent(),
            "Cannot assign to val this",
        )
        rejects(
            """
            struct Point { var x: ubyte }
            fun Point.bump() { this.x++ }
            fun main() {}
            """.trimIndent(),
            "val",
        )
        rejects(
            """
            struct Point { var x: ubyte }
            fun mutate(var p: Point) { p.x = 1 }
            fun Point.bad() { mutate(this) }
            fun main() {}
            """.trimIndent(),
            "Cannot pass val this",
        )
    }

    @Test fun `slice extension receiver elements are immutable`() {
        rejects(
            """
            fun ubyte[].clearFirst() { this[0] = 0 }
            fun main() {}
            """.trimIndent(),
            "Cannot assign to read-only view",
        )
    }

    @Test fun `volatile array cannot be passed to non-volatile slice extension`() {
        rejects(
            """
            fun ubyte[].first(): ubyte { return this[0] }
            var screen: ubyte[40]^0x0400
            fun main() { val c: ubyte = screen.first(); while (true) {} }
            """.trimIndent(),
            "volatile",
        )
    }

    @Test fun `extension function cannot be called without a receiver`() {
        rejects(
            """
            fun ubyte.double(): ubyte { return this + this }
            fun main() { val x: ubyte = double(5); while (true) {} }
            """.trimIndent(),
            "Unknown function double",
        )
    }

    @Test fun `free function and extension function with same name coexist`() {
        check(
            """
            fun tag(x: ubyte): ubyte { return x + 1 }
            fun ubyte.tag(): ubyte { return this + 2 }
            fun main() {
                val a: ubyte = tag(1)
                val b: ubyte = a.tag()
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `duplicate extension function is rejected`() {
        rejects(
            """
            fun ubyte.dup(): ubyte { return this }
            fun ubyte.dup(): uword { return this.toUword() }
            fun main() {}
            """.trimIndent(),
            "Duplicate function",
        )
    }

    @Test fun `overloading extensions by receiver type and parameter type`() {
        check(
            """
            fun ubyte.inc(): ubyte { return this + 1 }
            fun uword.inc(): uword { return this + 1 }
            fun ubyte.inc(by: ubyte): ubyte { return this + by }
            fun main() {
                val a: ubyte = 1
                val b: uword = 300
                val r1: ubyte = a.inc()
                val r2: ubyte = a.inc(5)
                val r3: uword = b.inc()
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `member method wins over extension of same arity while different arity falls back`() {
        check(
            """
            struct Box { var v: ubyte }
            impl Box {
                fun get(): ubyte { return this.v }
            }
            fun Box.get(): ubyte { return 99 }
            fun Box.get(offset: ubyte): ubyte { return this.v + offset }
            var b: Box
            fun main() {
                val x: ubyte = b.get()
                val y: ubyte = b.get(10)
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `specificity prefers concrete struct over trait and subtrait over supertrait`() {
        check(
            """
            trait A { fun id(): ubyte }
            trait B : A {}
            struct S { var v: ubyte }
            impl S : B { fun id(): ubyte { return this.v } }
            fun A.pick(): ubyte { return 1 }
            fun B.pick(): ubyte { return 2 }
            fun S.pick(): ubyte { return 3 }
            var s: S
            fun main() {
                val a: A = s
                val b: B = s
                val r1: ubyte = a.pick()
                val r2: ubyte = b.pick()
                val r3: ubyte = s.pick()
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `unrelated trait extensions on same struct are ambiguous`() {
        rejects(
            """
            trait A { fun a(): ubyte }
            trait B { fun b(): ubyte }
            struct S { var v: ubyte }
            impl S : A, B {
                fun a(): ubyte { return 1 }
                fun b(): ubyte { return 2 }
            }
            fun A.clash(): ubyte { return 1 }
            fun B.clash(): ubyte { return 2 }
            var s: S
            fun main() { val r: ubyte = s.clash(); while (true) {} }
            """.trimIndent(),
            "Ambiguous extension function clash",
        )
    }

    @Test fun `generic extension functions work with explicit type arguments and bounds`() {
        check(
            """
            trait Shape { fun area(): uword }
            struct Rect { var w: ubyte; var h: ubyte }
            impl Rect : Shape { fun area(): uword { return this.w.toUword() * this.h.toUword() } }
            fun <T : Shape> T.doubleArea(): uword { return this.area() * 2 }
            fun <T> Rect.tag(v: T): T { return v }
            var r: Rect
            fun main() {
                val a: uword = r.doubleArea<Rect>()
                val s: Shape = r
                val b: uword = s.doubleArea<Shape>()
                val c: ubyte = r.tag<ubyte>(7)
                while (true) {}
            }
            """.trimIndent(),
        )
        rejects(
            """
            trait Shape { fun area(): uword }
            struct Other { var x: ubyte }
            fun <T : Shape> T.doubleArea(): uword { return this.area() * 2 }
            var o: Other
            fun main() { val a: uword = o.doubleArea<Other>(); while (true) {} }
            """.trimIndent(),
            "does not satisfy bound",
        )
        rejects(
            """
            trait Shape { fun area(): uword }
            struct Rect { var w: ubyte }
            impl Rect : Shape { fun area(): uword { return 1 } }
            fun <T : Shape> T.doubleArea(): uword { return this.area() * 2 }
            var r: Rect
            fun main() { val a: uword = r.doubleArea(); while (true) {} }
            """.trimIndent(),
            "requires type arguments",
        )
    }

    @Test fun `default arguments including this, named args, and higher-order inline extensions work`() {
        check(
            """
            struct Counter { var base: ubyte }
            fun Counter.plus(delta: ubyte = this.base): ubyte { return this.base + delta }
            inline fun Counter.apply(f: (ubyte) -> ubyte): ubyte { return f(this.base) }
            var c: Counter
            fun main() {
                val a: ubyte = c.plus()
                val b: ubyte = c.plus(delta = 3)
                val d: ubyte = c.apply { x -> x + 1 }
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `cross-package explicit and wildcard imports and visibility`() {
        checkFiles(
            "lib.kt" to """
                package extlib
                fun ubyte.triple(): ubyte { return this + this + this }
                private fun ubyte.secret(): ubyte { return 0 }
            """.trimIndent(),
            "app.kt" to """
                package app
                import extlib.triple
                fun main() {
                    val x: ubyte = 4
                    val y: ubyte = x.triple()
                    while (true) {}
                }
            """.trimIndent(),
        )
        rejectsFiles(
            "Cannot resolve import extlib.secret",
            "lib.kt" to """
                package extlib
                private fun ubyte.secret(): ubyte { return 0 }
            """.trimIndent(),
            "app.kt" to """
                package app
                import extlib.secret
                fun main() {}
            """.trimIndent(),
        )
    }

    @Test fun `disallowed extension forms are rejected`() {
        rejects("trait T { fun ubyte.bad() }", "only allowed at file scope")
        rejects("struct S { var x: ubyte }\nimpl S { fun ubyte.bad() {} }", "only allowed at file scope")
        rejects("external fun ubyte.bad(): ubyte", "cannot be external")
        rejects("interrupt fun ubyte.bad() {}", "cannot be external, interrupt")
        rejects("fun unit.bad() {}", "cannot be unit")
        rejects(
            "struct S { var x: ubyte }\nfun own S.bad() {}\nfun main() {}",
            "cannot be own T",
        )
        rejects("fun ubyte^0xd020.bad() {}", "fixed address")
        rejects("fun ubyte^.bad() {}", "borrowed view")
    }
}
