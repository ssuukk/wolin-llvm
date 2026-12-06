package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

/** Static traits: method conformance, `this`, and receiver calls. */
class TraitTest {

    private fun typeChecker(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException> { typeChecker(src) }
        assertTrue(e.message!!.contains(fragment), "expected message to contain '$fragment', got: ${e.message}")
    }

    @Test fun `a trait and its implementation are accepted`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte; var h: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() * this.h.toUword() } }\n" +
                "fun main() {}"
        )
    }

    @Test fun `an inherent impl is accepted`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "impl P { fun bump() { this.x++ } }\n" +
                "fun main() { var p: P; p.bump(); while (true) {} }"
        )
    }

    @Test fun `a method with arguments is accepted`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "impl P { fun add(n: ubyte): ubyte { this.x += n; return this.x } }\n" +
                "var p: P\n" +
                "fun main() { p.add(2); while (true) {} }"
        )
    }

    @Test fun `a method can call another method on this`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "impl P {\n" +
                "    fun one(): ubyte { return 1 }\n" +
                "    fun two(): ubyte { return this.one() }\n" +
                "}\n" +
                "fun main() {}"
        )
    }

    @Test fun `a default method is used when the impl omits it`() {
        typeChecker(
            "trait Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { }\n" +
                "var r: R\n" +
                "fun main() { r.area(); while (true) {} }"
        )
    }

    @Test fun `a default method is overridden by the impl`() {
        typeChecker(
            "trait Shape { fun area(): uword { return 1 } }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 2 } }\n" +
                "var r: R\n" +
                "fun main() { r.area(); while (true) {} }"
        )
    }

    @Test fun `a method is callable on an array element`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "impl P { fun bump() { this.x++ } }\n" +
                "var ps: P[ubyte, 4]\n" +
                "fun main() { ps[2].bump(); while (true) {} }"
        )
    }

    @Test fun `a method is callable on a local struct`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "impl P { fun bump() { this.x++ } }\n" +
                "fun main() { var p: P; p.bump(); while (true) {} }"
        )
    }

    @Test fun `a method is callable on a fixed-address struct`() {
        typeChecker(
            "struct P { var x: ubyte }\n" +
                "impl P { fun bump() { this.x++ } }\n" +
                "var p: P^0x3000\n" +
                "fun main() { p.bump(); while (true) {} }"
        )
    }

    @Test fun `a default method can call another trait method`() {
        typeChecker(
            "trait T { fun a(): ubyte { return this.b() } fun b(): ubyte }\n" +
                "struct R { var x: ubyte }\n" +
                "impl R : T { fun b(): ubyte { return this.x } }\n" +
                "var r: R\n" +
                "fun main() { r.a(); while (true) {} }"
        )
    }

    @Test fun `a missing trait method is rejected`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { }\n" +
                "fun main() {}",
            "missing method area"
        )
    }

    @Test fun `a trait method with the wrong return type is rejected`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): ubyte { return this.w } }\n" +
                "fun main() {}",
            "does not match trait Shape"
        )
    }

    @Test fun `an extra method in a trait impl is rejected`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } fun extra() { } }\n" +
                "fun main() {}",
            "does not declare method extra"
        )
    }

    @Test fun `two impls of the same trait are rejected`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "impl R : Shape { fun area(): uword { return 2 } }\n" +
                "fun main() {}",
            "Duplicate impl of trait Shape"
        )
    }

    @Test fun `a duplicate method name across impls is rejected`() {
        assertRejected(
            "struct R { var w: ubyte }\n" +
                "impl R { fun area(): uword { return 1 } }\n" +
                "impl R { fun area(): uword { return 2 } }\n" +
                "fun main() {}",
            "Duplicate method area"
        )
    }

    @Test fun `a duplicate method name in one trait impl is rejected`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape {\n" +
                "    fun area(): uword { return 1 }\n" +
                "    fun area(): uword { return 2 }\n" +
                "}\n" +
                "fun main() {}",
            "Duplicate method area"
        )
    }

    @Test fun `a method name that collides with a field is rejected`() {
        assertRejected(
            "struct R { var w: ubyte }\n" +
                "impl R { fun w(): ubyte { return 1 } }\n" +
                "fun main() {}",
            "collides with a field"
        )
    }

    @Test fun `an unknown method is rejected`() {
        assertRejected(
            "struct R { var w: ubyte }\n" +
                "var r: R\n" +
                "fun main() { r.nope(); while (true) {} }",
            "has no method nope"
        )
    }

    @Test fun `this outside an impl is rejected`() {
        assertRejected(
            "struct R { var w: ubyte }\n" +
                "fun main() { this.w = 1 }",
            "this is only available"
        )
    }

    @Test fun `a trait name is a type`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "var s: Shape\n" +
                "fun main() {}"
        )
    }

    @Test fun `an impl method without a body is rejected`() {
        assertRejected(
            "struct R { var w: ubyte }\n" +
                "impl R { fun area(): uword }\n" +
                "fun main() {}",
            "needs a body"
        )
    }

    @Test fun `this is not available in a function literal`() {
        assertRejected(
            "var f: ()->ubyte\n" +
                "struct R { var w: ubyte }\n" +
                "impl R { fun m() { f = { this.w } } }\n" +
                "fun main() {}",
            "this is only available"
        )
    }

    @Test fun `a trait from another package is imported for an impl`() {
        ProgramBuilder().build(
            listOf(
                SourceFile("lib.wtk", "package lib\ntrait Shape { fun area(): uword }"),
                SourceFile(
                    "app.wtk",
                    "package app\nimport lib.Shape\n" +
                        "struct R { var w: ubyte }\n" +
                        "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                        "fun main() {}",
                ),
            )
        )
    }

    @Test fun `an impl in another file than its struct is rejected`() {
        val e = assertThrows<SemaException> {
            ProgramBuilder().build(
                listOf(
                    SourceFile("lib.wtk", "package lib\nstruct R { var w: ubyte }"),
                    SourceFile(
                        "app.wtk",
                        "package app\nimport lib.R\n" +
                            "impl R { fun area(): ubyte { return this.w } }\n" +
                            "fun main() {}",
                    ),
                )
            )
        }
        assertTrue(e.message!!.contains("same file as the struct"), e.message)
    }

    @Test fun `a dyn trait local dispatches through a call`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "var r: R\n" +
                "fun main() { var s: Shape = r; var x: uword = s.area(); while (true) {} }"
        )
    }

    @Test fun `a dyn trait array and parameter are accepted`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "var shapes: Shape[ubyte, 2]\n" +
                "fun use(s: Shape): uword { return s.area() }\n" +
                "fun main() { while (true) {} }"
        )
    }

    @Test fun `assigning a struct that does not implement the trait is rejected`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct A { var a: ubyte }\n" +
                "struct R { var w: ubyte }\n" +
                "impl A : Shape { fun area(): uword { return this.a.toUword() } }\n" +
                "var r: R\n" +
                "fun main() { var s: Shape = r; while (true) {} }",
            "does not implement trait",
        )
    }

    @Test fun `a trait return type is accepted`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "fun make(): Shape { }"
        )
    }

    @Test fun `a struct may have a trait field`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape }\n" +
                "fun main() {}"
        )
    }

    @Test fun `a trait field may not have an initialiser`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape = r }\n" +
                "var r: R\n" +
                "fun main() {}",
            "cannot have an initialiser",
        )
    }

    @Test fun `a function may return a trait value`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun pick(): Shape { return r }\n" +
                "fun main() {}"
        )
    }

    @Test fun `a function may not return a struct that does not implement the trait`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "struct Other { var x: ubyte }\n" +
                "var o: Other\n" +
                "fun pick(): Shape { return o }\n" +
                "fun main() {}",
            "does not implement trait Shape",
        )
    }

    @Test fun `a trait method may not return its own trait`() {
        assertRejected(
            "trait Shape { fun area(): uword\n fun self(): Shape }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 }\n fun self(): Shape { return this } }\n" +
                "fun main() {}",
            "cannot return its own trait",
        )
    }

    @Test fun `a function called through a uword may not return a trait`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "fun main() { var addr: uword = 0; var s: Shape = addr(); while (true) {} }",
            "cannot return a trait value",
        )
    }

    @Test fun `an if-expression of structs unifies to the trait type`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "struct Q { var v: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "impl Q : Shape { fun area(): uword { return 2 } }\n" +
                "var r: R\n" +
                "var q: Q\n" +
                "fun pick(c: bool): Shape { return if (c) r else q }\n" +
                "fun main() {}"
        )
    }

    @Test fun `a fixed-address function may not return a trait`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "fun f^0xffde(): Shape\n" +
                "fun main() {}",
            "can only return ubyte, uword or bool",
        )
    }

    @Test fun `a trait field may not be assigned a struct that does not implement it`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Other { var x: ubyte }\n" +
                "struct Box { var shape: Shape }\n" +
                "var b: Box\n" +
                "var o: Other\n" +
                "fun main() { b.shape = o; while (true) {} }",
            "does not implement trait Shape",
        )
    }

    @Test fun `a fixed-address struct may not contain a trait field`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct Box { var shape: Shape }\n" +
                "var b: Box^0x3000\n" +
                "fun main() { while (true) {} }",
            "may not contain trait field shape",
        )
    }

    @Test fun `a global trait initialiser must name a variable`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun pick(): Shape { return r }\n" +
                "var g: Shape = pick()\n" +
                "fun main() {}",
            "must name a variable",
        )
    }

    @Test fun `a global trait initialiser may name a struct global`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "var g: Shape = r\n" +
                "fun main() {}"
        )
    }

    @Test fun `supertraits and multi-trait impl satisfy inherited methods`() {
        typeChecker(
            "trait Base { fun id(): ubyte }\n" +
                "trait Reader : Base { fun read(): ubyte; fun close() }\n" +
                "trait Writer : Base { fun write(b: ubyte); fun close() }\n" +
                "trait IoStream : Reader, Writer { fun flush() }\n" +
                "struct File { var fd: ubyte }\n" +
                "impl File : IoStream {\n" +
                "    fun id(): ubyte { return this.fd }\n" +
                "    fun read(): ubyte { return 1 }\n" +
                "    fun write(b: ubyte) {}\n" +
                "    fun close() {}\n" +
                "    fun flush() {}\n" +
                "}\n" +
                "var f: File\n" +
                "fun main() {\n" +
                "    var io: IoStream = f\n" +
                "    var r: Reader = io\n" +
                "    var w: Writer = f\n" +
                "    var b: Base = r\n" +
                "    var x: ubyte = b.id() + io.read() + r.read()\n" +
                "    w.write(x)\n" +
                "    io.close()\n" +
                "    while (true) {}\n" +
                "}"
        )
    }

    @Test fun `multi-trait impl satisfies both traits with shared method`() {
        typeChecker(
            "trait Reader { fun read(): ubyte; fun close() }\n" +
                "trait Writer { fun write(b: ubyte); fun close() }\n" +
                "struct File { var fd: ubyte }\n" +
                "impl File : Reader, Writer {\n" +
                "    fun read(): ubyte { return this.fd }\n" +
                "    fun write(b: ubyte) {}\n" +
                "    fun close() {}\n" +
                "}\n" +
                "var f: File\n" +
                "fun main() { f.close(); while (true) {} }"
        )
    }

    @Test fun `circular, unknown, and duplicate supertraits are rejected`() {
        assertRejected(
            "trait A : B { fun a() }\ntrait B : A { fun b() }\nfun main() {}",
            "Circular trait hierarchy",
        )
        assertRejected(
            "trait A : Missing { fun a() }\nfun main() {}",
            "Unknown supertrait Missing",
        )
        assertRejected(
            "trait B { fun b() }\ntrait A : B, B { fun a() }\nfun main() {}",
            "Duplicate supertrait B",
        )
    }

    @Test fun `conflicting return types across supertraits are rejected`() {
        assertRejected(
            "trait A { fun x(): ubyte }\n" +
                "trait B { fun x(): uword }\n" +
                "trait C : A, B {}\n" +
                "fun main() {}",
            "Conflicting signatures",
        )
    }

    @Test fun `diamond default inherited from shared base works, while conflicting defaults require override`() {
        typeChecker(
            "trait Base { fun tag(): ubyte { return 7 } }\n" +
                "trait Left : Base { fun l() }\n" +
                "trait Right : Base { fun r() }\n" +
                "trait Both : Left, Right\n" +
                "struct S { var x: ubyte }\n" +
                "impl S : Both { fun l() {}\n fun r() {} }\n" +
                "var s: S\n" +
                "fun main() { var b: Both = s; var t: ubyte = b.tag(); while (true) {} }"
        )
        assertRejected(
            "trait A { fun tag(): ubyte { return 1 } }\n" +
                "trait B { fun tag(): ubyte { return 2 } }\n" +
                "trait C : A, B\n" +
                "struct S { var x: ubyte }\n" +
                "impl S : C {}\n" +
                "fun main() {}",
            "conflicting default",
        )
        typeChecker(
            "trait A { fun tag(): ubyte { return 1 } }\n" +
                "trait B { fun tag(): ubyte { return 2 } }\n" +
                "trait C : A, B\n" +
                "struct S { var x: ubyte }\n" +
                "impl S : C { fun tag(): ubyte { return 3 } }\n" +
                "fun main() {}"
        )
    }

    @Test fun `duplicate trait impl via subtrait and separate impl is rejected`() {
        assertRejected(
            "trait Base { fun id(): ubyte }\n" +
                "trait Sub : Base { fun sub() }\n" +
                "struct S { var x: ubyte }\n" +
                "impl S : Base { fun id(): ubyte { return 1 } }\n" +
                "impl S : Sub { fun id(): ubyte { return 2 }; fun sub() {} }\n" +
                "fun main() {}",
            "Duplicate impl of trait Base",
        )
    }

    @Test fun `upcasting works in return, if, when, and call arguments with exact overload preference`() {
        typeChecker(
            "trait Reader { fun read(): ubyte }\n" +
                "trait IoStream : Reader { fun write(b: ubyte) }\n" +
                "struct File { var x: ubyte }\n" +
                "impl File : IoStream { fun read(): ubyte { return this.x }\n fun write(b: ubyte) {} }\n" +
                "fun useReader(r: Reader): ubyte { return r.read() }\n" +
                "fun pick(s: IoStream): ubyte { return 1 }\n" +
                "fun pick(r: Reader): ubyte { return 2 }\n" +
                "fun asReader(s: IoStream): Reader { return s }\n" +
                "var f: File\n" +
                "fun main() {\n" +
                "    var io: IoStream = f\n" +
                "    var r0: Reader = if (true) io else f\n" +
                "    var r1: Reader = when { else -> io }\n" +
                "    var a: ubyte = useReader(f) + useReader(io) + pick(io) + asReader(io).read()\n" +
                "    while (true) {}\n" +
                "}"
        )
    }

    @Test fun `supertrait declared in another package is inherited across files`() {
        ProgramBuilder().build(
            listOf(
                SourceFile("base.wtk", "package base\ntrait Reader { fun read(): ubyte }"),
                SourceFile(
                    "mid.wtk",
                    "package mid\nimport base.Reader\ntrait IoStream : Reader { fun write(b: ubyte) }",
                ),
                SourceFile(
                    "app.wtk",
                    "package app\nimport mid.IoStream\nimport base.Reader\n" +
                        "struct File { var x: ubyte }\n" +
                        "impl File : IoStream { fun read(): ubyte { return this.x }\n fun write(b: ubyte) {} }\n" +
                        "var f: File\n" +
                        "fun main() { var io: IoStream = f; var r: Reader = io; r.read(); while (true) {} }",
                ),
            ),
        )
    }

    @Test fun `separate trait impls with the same method signature are allowed and disambiguated via trait ref`() {
        typeChecker(
            "trait Reader { fun read(): ubyte; fun close(): ubyte { return this.tag() }\n fun tag(): ubyte }\n" +
                "trait Writer { fun write(b: ubyte); fun close(): ubyte }\n" +
                "struct File { var fd: ubyte }\n" +
                "impl File : Reader {\n" +
                "    fun read(): ubyte { return this.fd }\n" +
                "    fun tag(): ubyte { return 10 }\n" +
                "}\n" +
                "impl File : Writer {\n" +
                "    fun write(b: ubyte) {}\n" +
                "    fun close(): ubyte { return 20 }\n" +
                "}\n" +
                "var f: File\n" +
                "fun main() {\n" +
                "    var r: Reader = f\n" +
                "    var w: Writer = f\n" +
                "    var a: ubyte = r.close() + w.close() + f.read()\n" +
                "    while (true) {}\n" +
                "}"
        )
    }

    @Test fun `concrete call to method defined in two separate trait impls is rejected as ambiguous unless inherent exists`() {
        assertRejected(
            "trait Reader { fun close(): ubyte }\n" +
                "trait Writer { fun close(): ubyte }\n" +
                "struct File { var fd: ubyte }\n" +
                "impl File : Reader { fun close(): ubyte { return 1 } }\n" +
                "impl File : Writer { fun close(): ubyte { return 2 } }\n" +
                "var f: File\n" +
                "fun main() { var a: ubyte = f.close(); while (true) {} }",
            "Ambiguous method close",
        )
        typeChecker(
            "trait Reader { fun close(): ubyte }\n" +
                "trait Writer { fun close(): ubyte }\n" +
                "struct File { var fd: ubyte }\n" +
                "impl File { fun close(): ubyte { return 0 } }\n" +
                "impl File : Reader { fun close(): ubyte { return 1 } }\n" +
                "impl File : Writer { fun close(): ubyte { return 2 } }\n" +
                "var f: File\n" +
                "fun main() { var a: ubyte = f.close(); while (true) {} }"
        )
    }

    @Test fun `abstract vs default conflict across supertraits is symmetric regardless of inheritance order`() {
        val baseAndSides =
            "trait Base { fun f(): ubyte }\n" +
                "trait Left : Base { fun f(): ubyte }\n" +
                "trait Right : Base { fun f(): ubyte { return 1 } }\n"
        assertRejected(
            baseAndSides +
                "trait Both : Left, Right\n" +
                "struct S { var x: ubyte }\n" +
                "impl S : Both {}\n" +
                "fun main() {}",
            "conflicting default",
        )
        assertRejected(
            baseAndSides +
                "trait Both : Right, Left\n" +
                "struct S { var x: ubyte }\n" +
                "impl S : Both {}\n" +
                "fun main() {}",
            "conflicting default",
        )
    }

    @Test fun `trait and impl methods may use named enum parameters and return types`() {
        typeChecker(
            """
            enum IoErr { OK, FAIL }
            enum RegAddr : uword { CTRL = 0xd011 }
            trait Channel {
                fun error(): IoErr
                fun setReg(reg: RegAddr, err: IoErr): IoErr
            }
            trait Stream : Channel
            struct File {
                var lastErr: IoErr = IoErr.OK
                var reg: RegAddr = RegAddr.CTRL
            }
            impl File : Stream {
                fun error(): IoErr { return this.lastErr }
                fun setReg(reg: RegAddr, err: IoErr): IoErr {
                    this.reg = reg
                    this.lastErr = err
                    return this.lastErr
                }
            }
            var f: File
            fun main() {
                var c: Channel = f
                var e: IoErr = c.setReg(RegAddr.CTRL, IoErr.FAIL)
                var e2: IoErr = c.error()
                while (true) {}
            }
            """.trimIndent(),
        )
    }

    @Test fun `trait and impl enum return width mismatch is rejected`() {
        assertRejected(
            "enum Wide : uword { A = 300 }\n" +
                "trait T { fun f(): Wide }\n" +
                "struct S { var x: ubyte }\n" +
                "impl S : T { fun f(): ubyte { return 1 } }\n" +
                "fun main() {}",
            "does not match trait",
        )
    }

    @Test fun `cross-file imported named enums work in struct fields and trait signatures`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile(
                    "types.wtk",
                    """
                    package defs
                    const val VIC: uword = 0xd000
                    enum IoErr { OK, ERR_IO = 5 }
                    enum VicReg : uword { BORDER = VIC + 0x20 }
                    """.trimIndent(),
                ),
                SourceFile(
                    "main.wtk",
                    """
                    package app
                    import defs.IoErr
                    import defs.VicReg
                    trait Device {
                        fun status(): IoErr
                        fun target(): VicReg
                    }
                    struct Dev {
                        var err: IoErr = IoErr.ERR_IO
                        var reg: VicReg = VicReg.BORDER
                    }
                    impl Dev : Device {
                        fun status(): IoErr { return this.err }
                        fun target(): VicReg { return this.reg }
                    }
                    var d: Dev
                    fun main() {
                        var dev: Device = d
                        var e: IoErr = dev.status()
                        var r: VicReg = dev.target()
                        while (true) {}
                    }
                    """.trimIndent(),
                ),
            ),
        )!!
        TypeChecker().check(program)
    }
}
