package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

/** LLVM IR emission for default parameter values and named arguments. */
class DefaultAndNamedArgsIrTest {
    private fun ir(src: String): String =
        CompilerPipeline().compileToIr(src.trimIndent(), "t.kt")

    @Test fun `default values expand at call site with single mangled function`() {
        val out = ir(
            """
            fun add(a: ubyte, b: ubyte = 10, c: bool = true): ubyte {
                return if (c) a + b else a
            }
            fun main() {
                val r1: ubyte = add(5)
                val r2: ubyte = add(5, c = false)
                val r3: ubyte = add(c = false, b = 3, a = 2)
            }
            """,
        )
        assertTrue(out.contains("define i8 @\"t.add\$u8\$u8\$bool\"(i8 %a, i8 %b, i1 %c)"), out)
        assertTrue(out.contains("call i8 @\"t.add\$u8\$u8\$bool\"(i8 5, i8 10, i1 true)"), out)
        assertTrue(out.contains("call i8 @\"t.add\$u8\$u8\$bool\"(i8 5, i8 10, i1 false)"), out)
        assertTrue(out.contains("call i8 @\"t.add\$u8\$u8\$bool\"(i8 2, i8 3, i1 false)"), out)
    }

    @Test fun `cross-file default referencing private global and helper emits foreign declarations`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile(
                    "lib.kt",
                    """
                    package lib
                    private var secret: ubyte = 7
                    private fun bump(): ubyte {
                        secret++
                        return secret
                    }
                    fun compute(a: ubyte, b: ubyte = secret, c: ubyte = bump()): ubyte {
                        return a + b + c
                    }
                    """.trimIndent(),
                ),
                SourceFile(
                    "app.kt",
                    """
                    package app
                    import lib.compute
                    fun main() {
                        val x: ubyte = compute(1)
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
                visibleGlobals = appScope.visibleGlobals,
                methods = program.methods,
                vtables = program.vtables,
            ),
            appScope.mangledPrefix,
        )
        assertTrue(appIr.contains("@lib.lib.secret = external global i8"), appIr)
        assertTrue(appIr.contains("declare i8 @\"lib.lib.bump\$\"()"), appIr)
        assertTrue(appIr.contains("declare i8 @\"lib.lib.compute\$u8\$u8\$u8\"(i8 %a, i8 %b, i8 %c)"), appIr)
    }

    @Test fun `trait default keeps single vtable slot and expands at both static and dynamic calls`() {
        val out = ir(
            """
            trait Counter {
                fun step(delta: ubyte = 1, twice: bool = false): ubyte
            }
            struct S { var v: ubyte = 0 }
            impl S : Counter {
                fun step(d: ubyte, t: bool): ubyte {
                    return if (t) this.v + d + d else this.v + d
                }
            }
            var s: S
            fun dynCall(c: Counter): ubyte { return c.step() }
            fun main() {
                val a: ubyte = s.step()
                val b: ubyte = dynCall(s)
            }
            """,
        )
        assertTrue(
            out.contains("@\"vt.t.S.Counter\" = constant [1 x ptr] [ptr @\"t.S.step\$u8\$bool\"]"),
            out,
        )
        assertTrue(out.contains("call i8 @\"t.S.step\$u8\$bool\"(ptr @t.s, i8 1, i1 false)"), out)
    }

    @Test fun `fixed-address ROM function with defaults emits register call`() {
        val out = ir(
            """
            fun plot^0xfff0(get: bool^CPU.C = true, row: ubyte^CPU.X = 0, col: ubyte^CPU.Y = 0): uword^CPU.XY
            fun main() {
                val pos: uword = plot()
                plot(get = false, col = 7, row = 3)
            }
            """,
        )
        assertTrue(out.contains("call i16 @\"t.plot\$bool\$u8\$u8\"(i1 true, i8 0, i8 0)"), out)
        assertTrue(out.contains("call i16 @\"t.plot\$bool\$u8\$u8\"(i1 false, i8 3, i8 7)"), out)
    }
}
