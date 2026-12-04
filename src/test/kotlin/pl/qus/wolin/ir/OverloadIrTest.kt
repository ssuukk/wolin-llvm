package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

/** LLVM IR emission for overloaded free functions, inherent methods, trait methods, and foreign declarations. */
class OverloadIrTest {
    private fun ir(src: String): String =
        CompilerPipeline().compileToIr(src.trimIndent(), "t.wtk")

    @Test fun `overloaded free functions emit distinct mangled symbols and calls`() {
        val out = ir(
            """
            fun add(a: ubyte, b: ubyte): ubyte { return a + b }
            fun add(a: uword, b: uword): uword { return a + b }
            fun main() {
                var x: ubyte = add(1, 2)
                var y: uword = add(300, 400)
            }
            """,
        )
        assertTrue(out.contains("define i8 @\"t.add\$u8\$u8\"(i8 %a, i8 %b)"), out)
        assertTrue(out.contains("define i16 @\"t.add\$u16\$u16\"(i16 %a, i16 %b)"), out)
        assertTrue(out.contains("call i8 @\"t.add\$u8\$u8\"(i8 1, i8 2)"), out)
        assertTrue(out.contains("call i16 @\"t.add\$u16\$u16\"(i16 300, i16 400)"), out)
    }

    @Test fun `overloaded inherent struct methods emit distinct mangled symbols`() {
        val out = ir(
            """
            struct Box { var lo: ubyte; var hi: ubyte }
            impl Box {
                fun set(v: ubyte) { this.set(v, 0) }
                fun set(lo: ubyte, hi: ubyte) { this.lo = lo; this.hi = hi }
            }
            var b: Box
            fun main() {
                b.set(5)
                b.set(1, 2)
            }
            """,
        )
        assertTrue(out.contains("define void @\"t.Box.set\$u8\"(ptr %this, i8 %v)"), out)
        assertTrue(out.contains("define void @\"t.Box.set\$u8\$u8\"(ptr %this, i8 %lo, i8 %hi)"), out)
        assertTrue(out.contains("call void @\"t.Box.set\$u8\"(ptr @t.b, i8 5)"), out)
        assertTrue(out.contains("call void @\"t.Box.set\$u8\$u8\"(ptr @t.b, i8 1, i8 2)"), out)
    }

    @Test fun `overloaded trait methods populate vtable slots and dispatch dynamically`() {
        val out = ir(
            """
            trait Canvas {
                fun draw(x: ubyte): ubyte
                fun draw(x: uword): uword
            }
            struct Box { var v: ubyte }
            impl Box : Canvas {
                fun draw(x: ubyte): ubyte { return x + this.v }
                fun draw(x: uword): uword { return x + this.v.toUword() }
            }
            var b: Box
            fun main() {
                var c: Canvas = b
                var r0: ubyte = c.draw(1)
                var r1: uword = c.draw(300)
            }
            """,
        )
        assertTrue(
            out.contains(
                "@\"vt.t.Box.Canvas\" = constant [2 x ptr] [ptr @\"t.Box.draw\$u8\", ptr @\"t.Box.draw\$u16\"]",
            ),
            out,
        )
        assertTrue(out.contains("getelementptr i8, ptr %"), out)
        assertTrue(out.contains("i16 2"), out)
    }

    @Test fun `foreign declarations emit one declare per called overload`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile(
                    "lib.wtk",
                    """
                    package lib
                    fun calc(x: ubyte): ubyte { return x + 1 }
                    fun calc(x: uword): uword { return x + 2 }
                    """.trimIndent(),
                ),
                SourceFile(
                    "app.wtk",
                    """
                    package app
                    import lib.calc
                    fun main() {
                        var a: ubyte = calc(5)
                        var b: uword = calc(300)
                    }
                    """.trimIndent(),
                ),
            ),
        )
        val appScope = program.files.last()
        val appIr = ModuleEmitter().emitFile(
            Ast.Program(
                globals = appScope.globals,
                functions = appScope.functions,
                structs = program.structs,
                enums = appScope.enums,
                traits = program.traits,
                impls = appScope.impls,
                imports = appScope.imports,
                resolved = program.resolved,
                packageName = appScope.packageName,
                visibleGlobals = emptyList(),
                methods = program.methods,
                vtables = program.vtables,
            ),
            appScope.mangledPrefix,
        )
        assertTrue(appIr.contains("declare i8 @\"lib.lib.calc\$u8\"(i8 %x)"), appIr)
        assertTrue(appIr.contains("declare i16 @\"lib.lib.calc\$u16\"(i16 %x)"), appIr)
    }
}
