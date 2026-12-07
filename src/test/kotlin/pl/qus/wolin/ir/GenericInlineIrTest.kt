package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

class GenericInlineIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `generic inline fun with T^ view splices direct volatile memory ops with zero closure cell`() {
        val out = ir("""
            struct Enemy { var hp: ubyte }
            fun pin(): uword { return 0xc000 }
            fun unpin(a: uword) {}
            inline fun <T> withMem(body: (var v: T^) -> unit): bool {
                val addr: uword = pin()
                if (addr == 0) return false
                defer { unpin(addr) }
                var view: T^addr
                body(view)
                return true
            }
            fun main() {
                withMem<Enemy> { e -> e.hp = 9 }
                withMem<uword> { w -> w = 0x1234 }
                withMem<ubyte[4]> { a -> a[2] = 5 }
            }
        """.trimIndent())
        val mainFn = out.substringAfter("define void @\"t.main\"")
        assertTrue(!mainFn.contains("lambda_function"), mainFn)
        assertTrue(!mainFn.contains("alloca [4 x i8]"), mainFn)
        assertTrue(mainFn.contains("store volatile i8 9"), mainFn)
        assertTrue(mainFn.contains("store volatile i16 4660"), mainFn)
        assertTrue(mainFn.contains("store volatile i8 5"), mainFn)
        assertTrue(mainFn.contains("call void @\"t.unpin\$u16\""), mainFn)
    }

    @Test fun `monomorphises non-higher-order generic functions in defining module`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile(
                    "lib.wtk",
                    """
                    package lib
                    inline fun <T> twiceSize(): uword { return sizeOf<T>() * 2 }
                    """.trimIndent(),
                ),
                SourceFile(
                    "main.wtk",
                    """
                    package app
                    import lib.*
                    fun run(): uword { return twiceSize<udword>() }
                    """.trimIndent(),
                ),
            ),
        )
        val libFile = program.files.first { it.fileName == "lib.wtk" }
        val libProgram = pl.qus.wolin.ast.Ast.Program(
            globals = libFile.globals,
            functions = libFile.functions + libFile.monomorphizedFunctions,
            structs = program.structs,
            enums = libFile.enums,
            traits = program.traits,
            impls = libFile.impls,
            imports = libFile.imports,
            resolved = program.resolved,
            packageName = libFile.packageName,
            visibleGlobals = emptyList(),
            methods = program.methods,
            vtables = program.vtables,
        )
        val libIr = ModuleEmitter().emitFile(libProgram, libFile.mangledPrefix)
        assertTrue(libIr.contains("twiceSize\$G_u32\$"), libIr)
        assertTrue(libIr.contains("mul i16 4, 2"), libIr)
    }
}
