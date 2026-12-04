package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConstArrayIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `const val computed array emits LLVM constant`() {
        val out = ir("""
            const val T: uword[ubyte, 4] = { i -> (i.toUword() + 1) * 10 }
            fun main() {
                var out: uword^0x400 = T[2]
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("@\"t.T\" = constant [4 x i16] [i16 10, i16 20, i16 30, i16 40]"), out)
        assertFalse(out.contains("lambda_function"), out)
    }

    @Test fun `var global computed array emits mutable global with no runtime init`() {
        val out = ir("""
            var T: ubyte[4] = { i -> i shl 1 }
            fun main() { while (true) {} }
        """.trimIndent())
        assertTrue(out.contains("@\"t.T\" = global [4 x i8] [i8 0, i8 2, i8 4, i8 6]"), out)
    }

    @Test fun `fixed-address var global computed array emits volatile stores in init`() {
        val out = ir("""
            var T: ubyte[4]^0x3000 = { i -> i + 10 }
            fun main() { while (true) {} }
        """.trimIndent())
        assertTrue(out.contains("store volatile i8 10"), out)
        assertTrue(out.contains("store volatile i8 13"), out)
        assertFalse(out.contains("lambda_function"), out)
    }

    @Test fun `const val scalar still emits no storage`() {
        val out = ir("""
            const val K: ubyte = 3
            const val T: ubyte[4] = { i -> i + K }
            fun main() {
                var out: ubyte^0x400 = T[0]
                while (true) {}
            }
        """.trimIndent())
        assertFalse(out.contains("@\"t.K\""), out)
        assertTrue(out.contains("@\"t.T\" = constant [4 x i8] [i8 3, i8 4, i8 5, i8 6]"), out)
    }

    @Test fun `foreign const val array emits external constant`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("lib.wtk", "package lib\nconst val T: ubyte[4] = { i -> i * 2 }"),
                SourceFile("app.wtk", "package app\nimport lib.T\nfun main() { var x: ubyte = T[1]; while (true) {} }"),
            )
        )
        val libScope = program.files.first { it.fileName == "lib.wtk" }
        val appScope = program.files.first { it.fileName == "app.wtk" }
        val appIr = ModuleEmitter().emitFile(
            Ast.Program(
                globals = appScope.globals,
                functions = appScope.functions,
                structs = program.structs,
                enums = appScope.enums,
                traits = appScope.traits,
                impls = appScope.impls,
                imports = appScope.imports,
                resolved = program.resolved,
                packageName = appScope.packageName,
                visibleGlobals = listOf(Ast.ForeignGlobal(libScope.globals.single(), libScope.mangledPrefix)),
                methods = program.methods,
                vtables = program.vtables,
            ),
            appScope.mangledPrefix,
        )
        assertTrue(appIr.contains("@lib.lib.T = external constant [4 x i8]"), appIr)
    }
}
