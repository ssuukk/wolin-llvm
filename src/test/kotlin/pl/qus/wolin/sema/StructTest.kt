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

    @Test fun `read-only struct parameter allows reading fields, calling methods, binding traits, and addrOf`() {
        typeChecker(
            "trait HasX { fun getX(): ubyte }\n" +
                "struct P { var x: ubyte }\n" +
                "impl P : HasX { fun getX(): ubyte { return this.x } }\n" +
                "fun read(p: P): ubyte {\n" +
                "    var t: HasX = p\n" +
                "    var a: uword = addrOf(p)\n" +
                "    return p.x + p.getX() + t.getX() + (a & 1).toUbyte()\n" +
                "}\n" +
                "val g: P\n" +
                "fun main() { var r: ubyte = read(g); while (true) {} }",
        )
    }

    @Test fun `read-only struct parameter rejects field mutation`() {
        assertRejected(
            "struct P { var x: ubyte }\n" +
                "fun bad(p: P) { p.x = 1 }\n" +
                "fun main() {}",
            "Cannot assign to val p",
        )
        assertRejected(
            "struct P { var x: ubyte }\n" +
                "fun bad(p: P) { p.x++ }\n" +
                "fun main() {}",
            "Cannot increment a val p",
        )
    }

    @Test fun `mutable var and out struct parameters allow field mutation and forwarding`() {
        typeChecker(
            "struct P { var x: ubyte; var arr: ubyte[2] }\n" +
                "struct Outer { var inner: P; val roInner: P }\n" +
                "fun inc(var p: P) { p.x++; p.arr[0] = p.x }\n" +
                "fun setOut(out p: P, v: ubyte) { p.x = v; inc(p) }\n" +
                "var o: Outer\n" +
                "var arr: P[ubyte, 2]\n" +
                "fun main() { inc(o.inner); setOut(arr[1], 9); while (true) {} }",
        )
    }

    @Test fun `passing val struct or val field to mutable struct parameter is rejected`() {
        assertRejected(
            "struct P { var x: ubyte }\n" +
                "fun mut(var p: P) { p.x = 1 }\n" +
                "val p: P\n" +
                "fun main() { mut(p) }",
            "Cannot pass val p",
        )
        assertRejected(
            "struct P { var x: ubyte }\n" +
                "struct Outer { val inner: P }\n" +
                "fun mut(out p: P) { p.x = 1 }\n" +
                "var o: Outer\n" +
                "fun main() { mut(o.inner) }",
            "Cannot pass val",
        )
        assertRejected(
            "struct P { var x: ubyte }\n" +
                "fun mut(var p: P) { p.x = 1 }\n" +
                "fun ro(p: P) { mut(p) }\n" +
                "fun main() {}",
            "Cannot pass val p",
        )
    }

    @Test fun `var parameter on unsupported type and struct return remain rejected`() {
        assertRejected(
            "fun bad(var x: string) {}\nfun main() {}",
            "var parameter is only supported for scalar, struct, and unsized array types",
        )
        assertRejected(
            "struct P { var x: ubyte }\nfun bad(): P {}\nfun main() {}",
            "struct value is not first class: return type",
        )
    }

    @Test fun `struct parameter on fixed-address function is rejected`() {
        assertRejected(
            "struct P { var x: ubyte }\nfun bad^0xff00(p: P^CPU.A)\nfun main() {}",
            "must be ubyte, uword or bool",
        )
    }

    @Test fun `function literal and trait method may take struct parameters`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "trait Reader { fun readFrom(p: P): ubyte }\n" +
                "struct R { var k: ubyte }\n" +
                "impl R : Reader { fun readFrom(p: P): ubyte { return p.x + this.k } }\n" +
                "var fn: (P) -> ubyte\n" +
                "var p: P\n" +
                "var r: R\n" +
                "fun main() {\n" +
                "    fn = { q -> q.x }\n" +
                "    var a: ubyte = r.readFrom(p) + fn(p)\n" +
                "    while (true) {}\n" +
                "}",
        )
    }

    @Test fun `struct fields may be initialised with enum entries and const vals`() {
        typeChecker(
            """
            const val BASE: uword = 0xd000
            const val DEFAULT_FLAGS: ubyte = 0x05
            struct Box {
                var status: Status = Status.BUSY
                var reg: VicReg = VicReg.BG0
                var flags: ubyte = DEFAULT_FLAGS | 0x02
                var history: Status[2] = [Status.IDLE, Status.BUSY]
            }
            enum Status { IDLE, BUSY }
            enum VicReg : uword { BORDER = BASE + 0x20, BG0 }
            var b: Box
            fun main() { while (true) {} }
            """.trimIndent(),
        )
    }

    @Test fun `an enum field initialiser of the wrong underlying width is rejected`() {
        assertRejected(
            "enum Wide : uword { BIG = 300 }\nstruct P { var x: ubyte = Wide.BIG }\nfun main() {}",
            "initialiser has type",
        )
    }

    @Test fun `a colliding enum and struct name is rejected before field resolution`() {
        assertRejected(
            "struct A { var b: B }\nstruct B { var x: ubyte }\nenum B { X }\nfun main() {}",
            "both an enum and a struct or trait",
        )
    }

    @Test fun `a struct array list initialiser is accepted globally and locally`() {
        typeChecker(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "var ps: P[ubyte, 2] = [[1, 2], [3, 4]]\n" +
                "fun main() { var ls: P[ubyte, 2] = [[5, 6]]; while (true) {} }",
        )
    }

    @Test fun `a struct array list initialiser prefix-fills and keeps omitted defaults`() {
        typeChecker(
            "struct P { var x: ubyte = 7; var y: ubyte }\n" +
                "var ps: P[ubyte, 2] = [[9]]\n" +
                "fun main() {}",
        )
    }

    @Test fun `a nested struct array list initialiser recurses`() {
        typeChecker(
            "struct I { var x: ubyte }\n" +
                "struct O { var i: I; var y: ubyte }\n" +
                "var os: O[ubyte, 1] = [[[7], 8]]\n" +
                "fun main() {}",
        )
    }

    @Test fun `a global struct array initialiser accepts const entries`() {
        typeChecker(
            "enum E { A, B }\n" +
                "const val K: ubyte = 9\n" +
                "struct P { var x: ubyte; var y: ubyte }\n" +
                "var ps: P[ubyte, 2] = [[K, E.B], [1, 2]]\n" +
                "fun main() {}",
        )
    }

    @Test fun `a struct array initialiser element must be a field list`() {
        assertRejected(
            "struct P { var x: ubyte }\nvar ps: P[ubyte, 1] = [1]\nfun main() {}",
            "Struct array initialiser element must be a field list",
        )
    }

    @Test fun `a struct array initialiser rejects too many fields`() {
        assertRejected(
            "struct P { var x: ubyte }\nvar ps: P[ubyte, 1] = [[1, 2]]\nfun main() {}",
            "Too many fields for struct P",
        )
    }

    @Test fun `a struct array initialiser rejects an explicit array field`() {
        assertRejected(
            "struct P { var xs: ubyte[4] }\nvar ps: P[ubyte, 1] = [[[1, 2]]]\nfun main() {}",
            "Struct field xs cannot be initialised in a struct array initialiser",
        )
    }

    @Test fun `a struct array initialiser rejects an explicit trait field`() {
        assertRejected(
            "trait T { fun f() }\nstruct P { var t: T }\nvar ps: P[ubyte, 1] = [[x]]\nfun main() {}",
            "Struct field t cannot be initialised in a struct array initialiser",
        )
    }

    @Test fun `a global struct array initialiser rejects a runtime field expression`() {
        assertRejected(
            "var g: ubyte = 1\n" +
                "struct P { var x: ubyte }\n" +
                "var ps: P[ubyte, 1] = [[g]]\n" +
                "fun main() {}",
            "global initialiser must be a constant expression",
        )
    }

    @Test fun `a struct array initialiser rejects a wrong field type`() {
        assertRejected(
            "var w: uword = 1\n" +
                "struct P { var x: ubyte }\n" +
                "var ps: P[ubyte, 1] = [[w]]\n" +
                "fun main() {}",
            "Struct field x initialiser has type uword, not ubyte",
        )
    }

    @Test fun `a global struct array initialiser must be a list`() {
        assertRejected(
            "struct P { var x: ubyte }\n" +
                "var src: P[ubyte, 1]\n" +
                "var dst: P[ubyte, 1] = src\n" +
                "fun main() {}",
            "Struct array initialiser must be a list",
        )
    }

    @Test fun `a struct array initialiser rejects an integer literal for a float field`() {
        assertRejected(
            "struct P { var f: float }\n" +
                "var ps: P[ubyte, 1] = [[1]]\n" +
                "fun main() {}",
            "initialiser has type",
        )
    }
}
