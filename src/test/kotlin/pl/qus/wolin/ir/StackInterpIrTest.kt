package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.driver.runCli
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StackInterpIrTest {

    private fun emit(src: String, stackInterp: Boolean): String {
        val program = ProgramBuilder().build(listOf(SourceFile("main.kt", src)))
        val file = program.files.single()
        val moduleProgram = pl.qus.wolin.ast.Ast.Program(
            globals = file.globals,
            functions = file.functions + file.monomorphizedFunctions,
            structs = program.structs,
            enums = file.enums,
            traits = program.traits,
            impls = file.impls,
            imports = file.imports,
            resolved = program.resolved,
            packageName = file.packageName,
            visibleGlobals = emptyList(),
            methods = program.methods,
            vtables = program.vtables,
            heapClosureRuntime = program.heapClosureRuntime,
        )
        return ModuleEmitter(stackInterp = stackInterp).emitFile(moduleProgram, file.mangledPrefix)
    }

    @Test fun `default mode emits static global interpolation buffer`() {
        val ir = emit(
            """
            fun fmt(x: ubyte): string {
                return "v=${'$'}{x}"
            }
            fun main() {}
            """.trimIndent(),
            stackInterp = false,
        )
        assertTrue(ir.contains("@__wolin_interp_0 = private global [256 x i8] zeroinitializer"), ir)
        assertFalse(ir.contains("alloca [256 x i8]"), ir)
    }

    @Test fun `stackInterp mode allocates 256-byte buffer in entry block instead of static global`() {
        val ir = emit(
            """
            fun fmtLoop(n: ubyte) {
                var i: ubyte = 0
                while (i < n) {
                    val s: string = "i=${'$'}{i}"
                    i++
                }
            }
            fun main() {}
            """.trimIndent(),
            stackInterp = true,
        )
        assertFalse(Regex("@__wolin_interp_\\d+").containsMatchIn(ir), ir)
        assertTrue(ir.contains("alloca [256 x i8]"), ir)
        // Must be placed in the entry block (before any loop header), never inside the loop body.
        val entryIdx = ir.indexOf("entry:")
        val allocaIdx = ir.indexOf("alloca [256 x i8]")
        val loopIdx = ir.indexOf("loop:")
        assertTrue(entryIdx in 0 until allocaIdx && allocaIdx < loopIdx, ir)
    }

    @Test fun `--stack-interp CLI flag threads through --emit-ir`() {
        val dir = Files.createTempDirectory("wolinc-stack-interp")
        val src = dir.resolve("t.kt")
        src.writeText(
            """
            fun main() {
                var x: ubyte = 7
                val s: string = "x=${'$'}{x}"
            }
            """.trimIndent(),
        )
        val rc = runCli(listOf("--stack-interp", "--emit-ir", src.toString()))
        assertEquals(0, rc)
        val ir = dir.resolve("t.ll").readText()
        assertFalse(Regex("@__wolin_interp_\\d+").containsMatchIn(ir), ir)
        assertTrue(ir.contains("alloca [256 x i8]"), ir)
    }
}
