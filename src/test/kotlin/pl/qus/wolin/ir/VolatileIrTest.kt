package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

class VolatileIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `volatile global scalar emits load volatile and store volatile`() {
        val out = ir("""
            volatile var flag: bool = false
            fun main() {
                flag = true
                while (!flag) {}
            }
        """.trimIndent())
        assertTrue(out.contains("store volatile i1 true, ptr @t.flag"), out)
        assertTrue(out.contains("load volatile i1, ptr @t.flag"), out)
    }

    @Test fun `volatile local variable emits load volatile and store volatile`() {
        val out = ir("""
            fun main() {
                volatile var x: ubyte = 1
                x++
                var y: ubyte = x
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("store volatile i8 1"), out)
        assertTrue(out.contains("load volatile i8"), out)
    }

    @Test fun `volatile array emits volatile element accesses`() {
        val out = ir("""
            volatile var buf: ubyte[4]
            fun main() {
                buf[1] = 5
                buf[1]++
                var v: ubyte = buf[1]
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("store volatile i8 5"), out)
        assertTrue(out.contains("load volatile i8"), out)
        assertTrue(out.contains("store volatile i8"), out)
    }

    @Test fun `volatile struct field emits volatile loads and stores`() {
        val out = ir("""
            struct S { volatile var v: ubyte; var normal: ubyte }
            var s: S
            fun main() {
                s.v = 3
                s.v++
                var x: ubyte = s.v
                s.normal = x
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("store volatile i8 3"), out)
        assertTrue(out.contains("load volatile i8"), out)
        assertTrue(out.contains("store i8"), out)
    }

    @Test fun `imported volatile global emits load volatile and store volatile`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("lib.wtk", "package lib\nvolatile var flag: ubyte = 0"),
                SourceFile("app.wtk", "package app\nimport lib.flag\nfun main() { flag = 1; while (flag == 0) {} }"),
            )
        )
        val appScope = program.files.last()
        val appIr = ModuleEmitter().emitFile(
            Ast.Program(
                globals = appScope.globals,
                functions = appScope.functions,
                structs = program.structs,
                enums = appScope.enums,
                traits = program.traits,
                impls = program.impls,
                imports = appScope.imports,
                resolved = program.resolved,
                packageName = appScope.packageName,
                visibleGlobals = program.visibleGlobals,
                methods = program.methods,
                vtables = program.vtables,
            ),
            appScope.mangledPrefix,
        )
        assertTrue(appIr.contains("store volatile i8 1, ptr @lib.lib.flag"), appIr)
        assertTrue(appIr.contains("load volatile i8, ptr @lib.lib.flag"), appIr)
    }
}
