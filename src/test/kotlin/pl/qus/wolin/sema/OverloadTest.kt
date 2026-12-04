package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OverloadTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun checkFiles(vararg files: Pair<String, String>): Ast.Program =
        ProgramBuilder().build(files.map { (n, s) -> SourceFile(n, s) })

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException>("should reject: $src") { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `duplicate parameter signature is rejected even with different return type`() {
        assertRejected(
            "fun f(x: ubyte): ubyte { return x }\nfun f(x: ubyte): uword { return x.toUword() }",
            "Duplicate function",
        )
    }

    @Test fun `named enum parameter collides with ubyte overload`() {
        assertRejected(
            "enum Mode { A, B }\nfun f(m: Mode) {}\nfun f(x: ubyte) {}",
            "Duplicate function",
        )
    }

    @Test fun `external function cannot be overloaded`() {
        assertRejected(
            "external fun ext(a: ubyte)\nexternal fun ext(a: uword)",
            "External function ext cannot be overloaded",
        )
        assertRejected(
            "external fun ext(a: ubyte)\nfun ext(a: uword) {}",
            "External function ext cannot be overloaded",
        )
        assertRejected(
            "fun ext(a: uword) {}\nexternal fun ext(a: ubyte)",
            "External function ext cannot be overloaded",
        )
    }

    @Test fun `interrupt function cannot be overloaded`() {
        assertRejected(
            "interrupt fun irq() {}\nfun irq(x: ubyte) {}",
            "Interrupt handler irq cannot be overloaded",
        )
    }

    @Test fun `ambiguous bare function reference is rejected in local and global init`() {
        assertRejected(
            "fun f(x: ubyte) {}\nfun f(x: uword) {}\nfun main() { var p: uword = f }",
            "Ambiguous function reference f",
        )
        assertRejected(
            "fun f(x: ubyte) {}\nfun f(x: uword) {}\nvar p: uword = f\nfun main() {}",
            "Ambiguous function reference f",
        )
    }

    @Test fun `same-package duplicate signature across files is rejected`() {
        val e = assertThrows<SemaException> {
            checkFiles(
                "a.wtk" to "package p\nfun f(x: ubyte) {}",
                "b.wtk" to "package p\nfun f(x: ubyte) {}\nfun main() {}",
            )
        }
        assertTrue(e.message!!.contains("Duplicate function"), e.message)
    }

    @Test fun `free functions overload by arity and parameter type`() {
        val program = check(
            """
            fun calc(): ubyte { return 1 }
            fun calc(x: ubyte): ubyte { return x + 1 }
            fun calc(x: uword): uword { return x + 100 }
            fun calc(x: ubyte, y: ubyte): uword { return x.toUword() + y.toUword() }
            fun calc(s: string): ubyte { return 9 }
            fun main() {
                var a = calc()
                var b = calc(5)
                var c = calc(300)
                var d = calc(2, 3)
                var e = calc("hi")
            }
            """.trimIndent(),
        )
        val locals = program.functions.last().body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(listOf(Types.ubyte, Types.ubyte, Types.uword, Types.uword, Types.ubyte), locals.map { it.type })
    }

    @Test fun `contextual integer literals resolve cleanly and reject genuine ambiguity`() {
        val ok = check(
            """
            fun pick(x: ubyte): ubyte { return x }
            fun pick(x: uword): uword { return x }
            fun onlyWord(x: uword): uword { return x }
            fun signedOrWide(x: byte): byte { return x }
            fun signedOrWide(x: uword): uword { return x }
            fun main() {
                var a = pick(1)
                var b = pick(300)
                var c = onlyWord(1)
                var d = signedOrWide(-1)
                var e = signedOrWide(1.toUword())
            }
            """.trimIndent(),
        )
        val locals = ok.functions.last().body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(listOf(Types.ubyte, Types.uword, Types.uword, Types.byte, Types.uword), locals.map { it.type })

        assertRejected(
            """
            fun signedOrWide(x: byte): byte { return x }
            fun signedOrWide(x: uword): uword { return x }
            fun main() { var x = signedOrWide(1) }
            """.trimIndent(),
            "Ambiguous overload for call to signedOrWide",
        )
    }

    @Test fun `function literal arguments resolve when disambiguated and reject ambiguity`() {
        val ok = check(
            """
            fun apply(x: ubyte, f: (ubyte)->ubyte): ubyte { return f(x) }
            fun apply(x: uword, f: (uword)->uword): uword { return f(x) }
            fun arity(f: (ubyte)->ubyte): ubyte { return f(1) }
            fun arity(f: (ubyte, ubyte)->ubyte): ubyte { return f(1, 2) }
            fun main() {
                var a = apply(5, { n -> n + 1 })
                var b = apply(300, { n -> n + 1 })
                var c = arity({ n -> n + 1 })
            }
            """.trimIndent(),
        )
        val locals = ok.functions.last().body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(listOf(Types.ubyte, Types.uword, Types.ubyte), locals.map { it.type })

        assertRejected(
            """
            fun apply(f: (ubyte)->ubyte): ubyte { return f(1) }
            fun apply(f: (uword)->uword): uword { return f(1) }
            fun main() { var r = apply({ n -> n + 1 }) }
            """.trimIndent(),
            "Ambiguous overload for call to apply",
        )
    }

    @Test fun `overload call errors report arity and type mismatches`() {
        assertRejected(
            "fun f(x: ubyte) {}\nfun f(x: uword) {}\nfun main() { f(1, 2) }",
            "No overload of f takes 2 arguments",
        )
        assertRejected(
            "fun f(x: ubyte) {}\nfun f(x: uword) {}\nfun main() { f(true) }",
            "No matching overload for call to f(bool)",
        )
    }

    @Test fun `explicit and wildcard imports bring overloaded functions and detect collisions`() {
        val ok = checkFiles(
            "lib.wtk" to """
                package lib
                fun helper(x: ubyte): ubyte { return x }
                fun helper(x: uword): uword { return x }
            """.trimIndent(),
            "app.wtk" to """
                package app
                import lib.helper
                fun main() {
                    var a = helper(5)
                    var b = helper(300)
                }
            """.trimIndent(),
        )
        val mainFn = ok.functions.last()
        val calls = mainFn.body.filterIsInstance<Ast.LocalDecl>().map { (it.init as Ast.Call).callee as Ast.VarRef }
        val sym0 = ok.resolved[calls[0]] as Symbol.FunSymbol
        val sym1 = ok.resolved[calls[1]] as Symbol.FunSymbol
        assertEquals(Types.ubyte, sym0.decl.params.single().type)
        assertEquals(Types.uword, sym1.decl.params.single().type)

        val e = assertThrows<SemaException> {
            checkFiles(
                "a.wtk" to "package pa\nfun dup(x: ubyte) {}",
                "b.wtk" to "package pb\nfun dup(x: ubyte) {}",
                "app.wtk" to "package app\nimport pa.*\nimport pb.*\nfun main() { dup(1) }",
            )
        }
        assertTrue(e.message!!.contains("Ambiguous overload for call to dup"), e.message)
    }

    @Test fun `local variable shadows outer overloaded function`() {
        val program = check(
            """
            fun f(x: ubyte): ubyte { return x }
            fun f(x: uword): uword { return x }
            fun main() {
                var f: (ubyte)->ubyte = { x -> x + 10 }
                var r = f(1)
            }
            """.trimIndent(),
        )
        val locals = program.functions.last().body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(Types.ubyte, locals.last().type)
    }

    @Test fun `inherent struct methods overload within and across impl blocks`() {
        val program = check(
            """
            struct Box { var lo: ubyte; var hi: ubyte }
            impl Box {
                fun set(v: ubyte) { this.set(v, 0) }
                fun set(lo: ubyte, hi: ubyte) { this.lo = lo; this.hi = hi }
            }
            impl Box {
                fun set(v: uword) {
                    this.lo = (v & 0xFF).toUbyte()
                    this.hi = (v shr 8).toUbyte()
                }
            }
            var b: Box
            fun main() {
                b.set(5)
                b.set(1, 2)
                b.set(0x1234)
            }
            """.trimIndent(),
        )
        assertEquals(3, program.methods.size)
    }

    @Test fun `inherent and trait methods can overload the same name with different params`() {
        val program = check(
            """
            trait Drawable { fun draw(x: ubyte) }
            struct Sprite { var id: ubyte }
            impl Sprite : Drawable { fun draw(x: ubyte) {} }
            impl Sprite { fun draw(x: ubyte, y: ubyte) {} }
            var s: Sprite
            fun main() {
                s.draw(1)
                s.draw(1, 2)
            }
            """.trimIndent(),
        )
        assertEquals(2, program.methods.size)
    }

    @Test fun `trait methods overload and resolve dynamic slot indices`() {
        val program = check(
            """
            trait Canvas {
                fun draw(x: ubyte): ubyte
                fun draw(x: uword): uword { return x + 1 }
            }
            struct Screen { var v: ubyte }
            impl Screen : Canvas {
                fun draw(x: ubyte): ubyte { return x + this.v }
            }
            var scr: Screen
            fun main() {
                var a = scr.draw(5)
                var b = scr.draw(300)
                var c: Canvas = scr
                var da = c.draw(5)
                var db = c.draw(300)
            }
            """.trimIndent(),
        )
        val main = program.functions.single { it.name == "main" }
        val locals = main.body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(listOf(Types.ubyte, Types.uword, Types.ubyte, Types.uword), listOf(locals[0].type, locals[1].type, locals[3].type, locals[4].type))
        val dynCall0 = locals[3].init as Ast.Call
        val dynCall1 = locals[4].init as Ast.Call
        assertEquals(0, dynCall0.traitSlot)
        assertEquals(1, dynCall1.traitSlot)
    }

    @Test fun `duplicate and mismatched overloaded methods are rejected`() {
        assertRejected(
            "trait T { fun m(x: ubyte): ubyte; fun m(x: ubyte): uword }",
            "Duplicate method m in trait T",
        )
        assertRejected(
            "struct S { var x: ubyte }\nimpl S { fun m(x: ubyte): ubyte { return x } }\nimpl S { fun m(x: ubyte): uword { return 0 } }\nfun main() {}",
            "Duplicate method m in struct S",
        )
        assertRejected(
            """
            trait Canvas {
                fun draw(x: ubyte)
                fun draw(x: uword)
            }
            struct S { var v: ubyte }
            impl S : Canvas {
                fun draw(x: ubyte) {}
                fun draw(x: bool) {}
            }
            fun main() {}
            """.trimIndent(),
            "Trait Canvas does not declare method",
        )
        assertRejected(
            """
            trait Canvas {
                fun draw(x: ubyte)
                fun draw(x: uword)
            }
            struct S { var v: ubyte }
            impl S : Canvas {
                fun draw(x: ubyte) {}
            }
            fun main() {}
            """.trimIndent(),
            "missing method draw",
        )
        assertRejected(
            "struct S { var m: ubyte }\nimpl S { fun m(x: ubyte) {} }\nfun main() {}",
            "collides with a field",
        )
    }
}
