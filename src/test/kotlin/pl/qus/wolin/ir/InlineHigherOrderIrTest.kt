package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

class InlineHigherOrderIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `higher-order inline fun splices lambda body directly with zero lambda_function or closure cell`() {
        val out = ir("""
            inline fun repeat(n: ubyte, body: (ubyte) -> unit) {
                var i: ubyte = 0
                while (i < n) {
                    body(i)
                    i++
                }
            }
            fun sumTo(n: ubyte): ubyte {
                var acc: ubyte = 0
                repeat(n) { idx ->
                    acc += idx
                }
                return acc
            }
        """.trimIndent())
        assertTrue(!out.contains("lambda_function"), "Expected AST inlining with no lambda_function:\n$out")
        val sumFn = out.substringAfter("define i8 @\"t.sumTo\$u8\"")
        assertTrue(!sumFn.contains("call void @\"t.repeat"), "Expected repeat to be spliced inline:\n$sumFn")
        assertTrue(!sumFn.contains("alloca [4 x i8]"), "Expected no closure cell:\n$sumFn")
    }

    @Test fun `higher-order inline fun works across modules`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile(
                    "lib.wtk",
                    """
                    package lib
                    var bias: ubyte = 10
                    inline fun withBias(x: ubyte, f: (ubyte) -> ubyte): ubyte {
                        return f(x + bias)
                    }
                    """.trimIndent(),
                ),
                SourceFile(
                    "main.wtk",
                    """
                    package app
                    import lib.*
                    fun run(a: ubyte): ubyte {
                        return withBias(a) { v -> v * 2 }
                    }
                    """.trimIndent(),
                ),
            ),
        )
        val mainFile = program.files.first { it.fileName == "main.wtk" }
        val mainProgram = pl.qus.wolin.ast.Ast.Program(
            globals = mainFile.globals,
            functions = mainFile.functions,
            structs = program.structs,
            enums = mainFile.enums,
            traits = program.traits,
            impls = mainFile.impls,
            imports = mainFile.imports,
            resolved = program.resolved,
            packageName = mainFile.packageName,
            visibleGlobals = emptyList(),
            methods = program.methods,
            vtables = program.vtables,
        )
        val out = ModuleEmitter().emitFile(mainProgram, mainFile.mangledPrefix)
        assertTrue(!out.contains("lambda_function"), out)
        assertTrue(out.contains("@lib.lib.bias"), out)
        assertTrue(out.contains("@lib.lib.bias = external global i8"), out)
    }
}
