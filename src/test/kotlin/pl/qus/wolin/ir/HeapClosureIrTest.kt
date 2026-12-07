package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

class HeapClosureIrTest {
    private val heapStub = """
        package wolin
        fun __closureAllocEnv(totalBytes: uword): uword { return 0x4000 }
        fun __closureBoxAlloc(payloadBytes: uword): uword { return 0x4100 }
        fun __closureBoxRetain(boxPtr: uword) {}
        fun __closureBoxRelease(boxPtr: uword) {}
        fun __closureFreeEnv(env: uword) {}
    """.trimIndent()

    private fun irForMain(src: String): String {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("heap.wtk", heapStub),
                SourceFile("main.wtk", src),
            ),
        )
        val mainFile = program.files.first { it.fileName == "main.wtk" }
        val mainProgram = pl.qus.wolin.ast.Ast.Program(
            globals = mainFile.globals,
            functions = mainFile.functions + mainFile.monomorphizedFunctions,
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
            heapClosureRuntime = program.heapClosureRuntime,
        )
        return ModuleEmitter().emitFile(mainProgram, mainFile.mangledPrefix)
    }

    @Test fun `emits heap box alloc, retain, env alloc, release on return, and freeClosure`() {
        val out = irForMain("""
            package app
            import wolin.*
            fun makeCounter(step: ubyte): () -> ubyte {
                var count: ubyte = 0
                return {
                    count += step
                    count
                }
            }
            fun useIt(): ubyte {
                var cb: () -> ubyte = makeCounter(3)
                val r: ubyte = cb()
                freeClosure(cb)
                return r
            }
        """.trimIndent())
        assertTrue(out.contains("__closureBoxAlloc\$u16"), out)
        assertTrue(out.contains("__closureBoxRetain\$u16"), out)
        assertTrue(out.contains("__closureAllocEnv\$u16"), out)
        assertTrue(out.contains("__closureBoxRelease\$u16"), out)
        assertTrue(out.contains("__closureFreeEnv\$u16"), out)
    }
}
