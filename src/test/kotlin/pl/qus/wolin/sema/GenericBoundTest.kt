package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

class GenericBoundTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `accepts a bounded type parameter`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "fun <T : Shape> unused(x: T) { }\n" +
                "fun main() { }"
        )
    }

    @Test fun `rejects a struct bound`() {
        rejects(
            "struct R { var w: ubyte }\n" +
                "fun <T : R> unused(x: T) { }\n" +
                "fun main() { }",
            "must be a trait"
        )
    }

    @Test fun `rejects an unknown bound`() {
        rejects(
            "fun <T : Nope> unused(x: T) { }\n" +
                "fun main() { }",
            "Unknown struct"
        )
    }

    @Test fun `accepts a struct that implements the bound`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = areaOf<R>(r); while (true) {} }"
        )
    }

    @Test fun `accepts the bound trait itself and a subtrait as type arguments`() {
        check(
            "trait A { fun f(): ubyte }\n" +
                "trait B : A { }\n" +
                "fun <T : A> call(x: T): ubyte { return x.f() }\n" +
                "var b: B\n" +
                "fun main() { val n: ubyte = call<B>(b); while (true) {} }"
        )
    }

    @Test fun `rejects a struct that does not implement the bound`() {
        rejects(
            "trait Shape { fun area(): uword }\n" +
                "struct Other { var w: ubyte }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "var o: Other\n" +
                "fun main() { areaOf<Other>(o); while (true) {} }",
            "does not satisfy bound"
        )
    }

    @Test fun `rejects a scalar type argument for a trait bound`() {
        rejects(
            "trait Shape { fun area(): uword }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "fun main() { val n: ubyte = 1; areaOf<ubyte>(n); while (true) {} }",
            "does not satisfy bound"
        )
    }

    @Test fun `a bounded T calls the bound method after monomorphisation`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "fun <T : Shape> twice(s: T): uword { return s.area() * 2 }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = twice<R>(r); while (true) {} }"
        )
    }

    @Test fun `accepts the bound trait itself as a type argument`() {
        check(
            "trait A { fun f(): ubyte }\n" +
                "fun <T : A> call(x: T): ubyte { return x.f() }\n" +
                "var a: A\n" +
                "fun main() { val n: ubyte = call<A>(a); while (true) {} }"
        )
    }

    @Test fun `a bounded template declared after its caller resolves the bound`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = areaOf<R>(r); while (true) {} }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }"
        )
    }

    @Test fun `a bounded template in a later file resolves the bound`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile(
                    "main.wtk",
                    """
                    package app
                    import lib.*
                    fun main() {
                        var r: R
                        accept<R>(r)
                        while (true) {}
                    }
                    """.trimIndent(),
                ),
                SourceFile(
                    "lib.wtk",
                    """
                    package lib
                    trait Shape { fun area(): uword }
                    struct R { var w: ubyte }
                    impl R : Shape { fun area(): uword { return 1 } }
                    fun <T : Shape> accept(x: T) { }
                    """.trimIndent(),
                ),
            ),
        )
        TypeChecker().check(program)
    }

    @Test fun `a bound failure does not abort overload selection`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "struct Other { var w: ubyte }\n" +
                "fun <T : Shape> f(x: T): uword { return x.area() }\n" +
                "fun <T> f(x: T, y: T): uword { return 2 }\n" +
                "var o: Other\n" +
                "fun main() { val n: uword = f<Other>(o, o); while (true) {} }"
        )
    }
}
