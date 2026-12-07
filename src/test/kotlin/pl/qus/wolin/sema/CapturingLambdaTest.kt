package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.CaptureMode
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CapturingLambdaTest {
    private val reuStub = """
        package wolin
        fun reuPinRead(h: udword): uword { return 0xc000 }
        fun reuPinWrite(h: udword): uword { return 0xc000 }
        fun reuUnpin(h: udword) {}
        inline fun <T> reuRead(handle: udword, body: (val view: T^) -> unit): bool {
            val addr: uword = reuPinRead(handle)
            if (addr == 0) return false
            defer { reuUnpin(handle) }
            var view: T^addr
            body(view)
            return true
        }
    """.trimIndent()

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun checkWithReu(src: String): Ast.Program =
        ProgramBuilder().build(
            listOf(
                SourceFile("reu_heap.wtk", reuStub),
                SourceFile("main.wtk", src),
            ),
        )

    private fun rejects(src: String, message: String, withReu: Boolean = false) {
        val e = assertFailsWith<SemaException> {
            if (withReu) checkWithReu(src) else check(src)
        }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    private fun allLambdas(prog: Ast.Program): List<Ast.FunctionLit> {
        val out = mutableListOf<Ast.FunctionLit>()
        lateinit var walkExpr: (Ast.Expr) -> Unit
        lateinit var walkStmt: (Ast.Stmt) -> Unit
        walkExpr = { e ->
            if (e is Ast.FunctionLit) {
                out += e
                e.body.forEach { walkStmt(it) }
            } else {
                when (e) {
                    is Ast.UnaryOp -> walkExpr(e.operand)
                    is Ast.BinaryOp -> { walkExpr(e.left); walkExpr(e.right) }
                    is Ast.Call -> { walkExpr(e.callee); e.args.forEach { walkExpr(it) } }
                    is Ast.Assign -> { walkExpr(e.target); walkExpr(e.value) }
                    is Ast.ArrayAccess -> { walkExpr(e.array); walkExpr(e.index) }
                    is Ast.MemberAccess -> walkExpr(e.receiver)
                    is Ast.IfExpr -> { walkExpr(e.cond); e.then.forEach { walkStmt(it) }; e.otherwise.forEach { walkStmt(it) } }
                    else -> Unit
                }
            }
        }
        walkStmt = { s ->
            when (s) {
                is Ast.LocalDecl -> s.init?.let { walkExpr(it) }
                is Ast.ExprStmt -> walkExpr(s.expr)
                is Ast.BlockStmt -> s.body.forEach { walkStmt(it) }
                is Ast.IfStmt -> { walkExpr(s.cond); s.then.forEach { walkStmt(it) }; s.otherwise.forEach { walkStmt(it) } }
                is Ast.WhileStmt -> { walkExpr(s.cond); s.body.forEach { walkStmt(it) } }
                is Ast.ForStmt -> s.body.forEach { walkStmt(it) }
                is Ast.ReturnStmt -> s.value?.let { walkExpr(it) }
                else -> Unit
            }
        }
        prog.functions.forEach { f -> f.body.forEach { walkStmt(it) } }
        prog.impls.forEach { i -> i.methods.forEach { m -> m.body.forEach { walkStmt(it) } } }
        return out
    }

    @Test fun `captures val by value, mutable var and struct by ref, and ignores globals and constants`() {
        val prog = check("""
            struct Counter { var v: ubyte }
            var globalK: ubyte = 3
            const val CONST_K: ubyte = 7
            fun apply(x: ubyte, f: (ubyte) -> ubyte): ubyte { return f(x) }
            fun run(p: ubyte): ubyte {
                val fixed: ubyte = 5
                var acc: ubyte = 1
                var c: Counter
                val cb: (ubyte) -> ubyte = { x ->
                    acc += x
                    c.v++
                    x + fixed + p + globalK + CONST_K
                }
                return apply(2, cb)
            }
        """.trimIndent())
        val lit = allLambdas(prog).single()
        val byName = lit.captures.associateBy { it.name }
        assertEquals(setOf("acc", "c", "fixed", "p"), byName.keys)
        assertEquals(CaptureMode.BY_VALUE, byName["fixed"]!!.mode)
        assertEquals(CaptureMode.BY_VALUE, byName["p"]!!.mode)
        assertEquals(CaptureMode.BY_REF, byName["acc"]!!.mode)
        assertEquals(CaptureMode.BY_REF, byName["c"]!!.mode)
    }

    @Test fun `nested lambdas propagate outer captures in functions and methods`() {
        val prog = check("""
            struct Acc { var base: ubyte }
            impl Acc {
                fun addNested(delta: ubyte): ubyte {
                    var sum: ubyte = this.base
                    var outer: () -> ubyte = {
                        var inner: () -> ubyte = {
                            sum + delta
                        }
                        inner()
                    }
                    return outer()
                }
            }
        """.trimIndent())
        val lits = allLambdas(prog)
        assertEquals(2, lits.size)
        val outer = lits[0]
        val inner = lits[1]
        assertTrue(outer.captures.any { it.name == "sum" && it.mode == CaptureMode.BY_REF })
        assertTrue(outer.captures.any { it.name == "delta" && it.mode == CaptureMode.BY_VALUE })
        assertTrue(inner.captures.any { it.name == "sum" && it.mode == CaptureMode.BY_REF })
        assertTrue(inner.captures.any { it.name == "delta" && it.mode == CaptureMode.BY_VALUE })
    }

    @Test fun `small immutable captures up to 2 bytes pack inline and may escape`() {
        val prog = check("""
            var g: (ubyte) -> ubyte
            fun makeAdder(k: ubyte): (ubyte) -> ubyte {
                return { x -> x + k }
            }
            fun makeAffine(a: ubyte, b: ubyte): (ubyte) -> ubyte {
                return { x -> x + a + b }
            }
            fun setGlobal(w: uword) {
                g = { x -> x + w.toUbyte() }
            }
        """.trimIndent())
        val lits = allLambdas(prog)
        assertEquals(3, lits.size)
        assertTrue(lits.all { it.isInlineEnv })
    }

    @Test fun `named function can be assigned to typed function variable`() {
        check("""
            fun add(a: ubyte, b: ubyte): ubyte { return a + b }
            fun main() {
                var f: (ubyte, ubyte) -> ubyte = add
                val r: ubyte = f(2, 3)
            }
        """.trimIndent())
    }

    @Test fun `rejects capturing CPU register and rejecting escaping capturing lambdas`() {
        rejects("""
            fun f() {
                var carry: bool^CPU.C = false
                val fn: () -> bool = { carry }
            }
        """.trimIndent(), "CPU register")

        rejects("""
            fun bad(): (ubyte) -> ubyte {
                var k: ubyte = 1
                return { x -> x + k }
            }
        """.trimIndent(), "escape")

        rejects("""
            fun bad(): (ubyte) -> ubyte {
                val a: ubyte = 1
                val b: ubyte = 2
                val c: ubyte = 3
                return { x -> x + a + b + c }
            }
        """.trimIndent(), "escape")

        rejects("""
            fun bad(): (ubyte) -> ubyte {
                var k: ubyte = 1
                val fn: (ubyte) -> ubyte = { x -> x + k }
                return fn
            }
        """.trimIndent(), "escape")

        rejects("""
            var g: (ubyte) -> ubyte
            fun bad() {
                var k: ubyte = 1
                g = { x -> x + k }
            }
        """.trimIndent(), "global")

        rejects("""
            struct R { var w: ubyte }
            impl R {
                fun m() {
                    val f: () -> ubyte = { this.w }
                }
            }
        """.trimIndent(), "this is only available")

        rejects("""
            fun bad(cb: (ubyte) -> ubyte): (ubyte) -> ubyte {
                return cb
            }
        """.trimIndent(), "escape")

        rejects("""
            package app
            import wolin.*
            struct Enemy { var hp: ubyte }
            fun main() {
                val h: udword = 1
                var escaped: () -> ubyte
                reuRead<Enemy>(h) { e ->
                    escaped = { e.hp }
                }
            }
        """.trimIndent(), "reuRead/reuWrite", withReu = true)
    }
}
