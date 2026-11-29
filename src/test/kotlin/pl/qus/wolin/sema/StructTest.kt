package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

/** Struct declarations, layout, and the rule that a struct is storage, not a value. */
class StructTest {

    private fun typeChecker(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException> { typeChecker(src) }
        assertTrue(e.message!!.contains(fragment), "expected message to contain '$fragment', got: ${e.message}")
    }

    @Test fun `a struct with fields is accepted`() {
        typeChecker("struct Point { var x: ubyte; var y: uword }\nvar p: Point\nfun main() {}")
    }

    @Test fun `an array of structs with a count is accepted`() {
        typeChecker("struct Point { var x: ubyte; var y: ubyte }\nvar points: Point[ubyte, 4]\nfun main() {}")
    }

    @Test fun `an array of structs with a uword index and a count is accepted`() {
        typeChecker("struct Point { var x: ubyte; var y: ubyte }\nvar points: Point[uword, 4]\nfun main() {}")
    }

    @Test fun `a field read and write is accepted`() {
        typeChecker("struct Point { var x: ubyte }\nvar p: Point\nfun main() { p.x = 2; var y: ubyte = p.x; while (true) {} }")
    }

    @Test fun `an array element field is accepted`() {
        typeChecker("struct Point { var x: ubyte; var y: ubyte }\nvar points: Point[ubyte, 4]\nfun main() { points[1].y = 2; while (true) {} }")
    }

    @Test fun `an unknown struct type is rejected`() {
        assertRejected("var p: Missing\nfun main() {}", "Unknown struct Missing")
    }

    @Test fun `a duplicate field is rejected`() {
        assertRejected("struct P { var x: ubyte; var x: ubyte }\nfun main() {}", "Duplicate field x")
    }

    @Test fun `an empty struct is rejected`() {
        assertRejected("struct P { }\nfun main() {}", "must have at least one field")
    }

    @Test fun `an array field is accepted`() {
        typeChecker("struct P { var a: ubyte[4] }\nfun main() {}")
    }

    @Test fun `a struct field is accepted and nested member access types`() {
        typeChecker(
            "struct Inner { var x: ubyte }\n" +
                "struct Outer { var inner: Inner; var arr: ubyte[4] }\n" +
                "var o: Outer\n" +
                "fun main() { o.inner.x = 1; o.arr[0] = 2; var v: ubyte = o.inner.x; while (true) {} }",
        )
    }

    @Test fun `a field initialiser is accepted`() {
        typeChecker("struct P { var x: ubyte = 1; var y: uword = 300 }\nvar p: P\nfun main() {}")
    }

    @Test fun `an array field initialiser list is accepted`() {
        typeChecker("struct P { var xs: ubyte[4] = [1, 2] }\nfun main() {}")
    }

    @Test fun `an array field string initialiser is accepted`() {
        typeChecker("struct P { var s: ubyte[4] = \"hi\" }\nfun main() {}")
    }

    @Test fun `a float field initialiser is a real literal`() {
        typeChecker("struct P { var f: float = 1.5 }\nfun main() {}")
        assertRejected(
            "struct P { var f: float = 1 }\nfun main() {}",
            "initialiser has type",
        )
    }

    @Test fun `a field may name a named enum`() {
        typeChecker(
            "enum Status { IDLE, BUSY }\n" +
                "struct P { var phase: Status = 1 }\n" +
                "fun main() {}",
        )
    }

    @Test fun `a struct field cannot have an initialiser`() {
        assertRejected(
            "struct I { var x: ubyte }\nstruct O { var i: I = 1 }\nfun main() {}",
            "of struct type cannot have an initialiser",
        )
    }

    @Test fun `a field initialiser of the wrong type is rejected`() {
        assertRejected(
            "struct P { var x: ubyte = 300 }\nfun main() {}",
            "Value out of range",
        )
    }

    @Test fun `a non-literal field initialiser is rejected`() {
        assertRejected(
            "var g: ubyte = 1\nstruct P { var x: ubyte = g }\nfun main() {}",
            "must be a literal",
        )
    }

    @Test fun `a recursive struct field is rejected`() {
        assertRejected(
            "struct P { var next: P }\nfun main() {}",
            "contains itself",
        )
    }

    @Test fun `an indirect recursive struct field is rejected`() {
        assertRejected(
            "struct A { var b: B }\nstruct B { var a: A }\nfun main() {}",
            "contains itself",
        )
    }

    @Test fun `a local array without a fixed address is accepted`() {
        typeChecker("fun main() { var a: ubyte[4] = [1, 2]; while (true) {} }")
    }

    @Test fun `a local array of structs without a fixed address is accepted`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "fun main() { var ps: P[ubyte, 4]; ps[1].x = 2; while (true) {} }",
        )
    }

    @Test fun `assigning an array field is rejected`() {
        assertRejected(
            "struct P { var xs: ubyte[4] }\nstruct Q { var ys: ubyte[4] }\n" +
                "var p: P\nvar q: Q\nfun main() { p.xs = q.ys }",
            "Cannot assign an array field",
        )
    }

    @Test fun `a nested field of a val struct is rejected`() {
        assertRejected(
            "struct Inner { var x: ubyte }\nstruct Outer { var inner: Inner }\n" +
                "val o: Outer\nfun main() { o.inner.x = 1 }",
            "Cannot assign to val o",
        )
    }

    @Test fun `an array field element of a val struct is rejected`() {
        assertRejected(
            "struct P { var xs: ubyte[4] }\nval p: P\nfun main() { p.xs[0] = 1 }",
            "Cannot assign to val p",
        )
    }

    @Test fun `assigning a struct value is rejected`() {
        assertRejected("struct P { var x: ubyte }\nvar a: P\nvar b: P = a\nfun main() {}", "struct value is not first class")
    }

    @Test fun `assigning an array element struct is rejected`() {
        assertRejected(
            "struct P { var x: ubyte }\nvar a: P[ubyte, 2]\nvar b: P\nfun main() { a[0] = b }",
            "Cannot assign a struct value",
        )
    }

    @Test fun `a method call on a struct is rejected`() {
        assertRejected("struct P { var x: ubyte }\nvar p: P\nfun main() { p.bump() }", "has no method bump")
    }

    @Test fun `a struct array without a count is sized by its index domain`() {
        typeChecker("struct P { var x: ubyte }\nvar a: P[ubyte]\nfun main() {}")
    }

    @Test fun `a uword-indexed struct array without a count is rejected`() {
        assertRejected("struct P { var x: uword }\nvar a: P[uword]\nfun main() {}", "does not fit in the 64 KiB address space")
    }

    @Test fun `arrays of different structs are not assignable`() {
        assertRejected(
            "struct A { var x: ubyte }\n" +
                "struct B { var x: ubyte }\n" +
                "var a: A[ubyte, 2]\n" +
                "var b: B[ubyte, 2] = a\n" +
                "fun main() {}",
            "Attempt reassign",
        )
    }

    @Test fun `field compound assignment and increment are accepted`() {
        typeChecker(
            "struct P { var x: ubyte; var y: uword }\n" +
                "var p: P\n" +
                "fun main() { p.x++; p.y += 2; while (true) {} }",
        )
    }
}
