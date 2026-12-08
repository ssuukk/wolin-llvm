package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

/**
 * `own T` storage and cleanup lowering: the handle lives in a 2-byte slot, a
 * move nulls the source, and scope exit calls `T.drop` behind a null test and
 * then `heapFree`.
 */
class OwnIrTest {
    private val heapStub = """
        package wolin

        trait Drop { fun drop() }

        external fun <T> __ownFromUword(addr: uword): own T

        inline fun <T> heapNew(body: (var view: T^) -> unit): own T {
            val addr: uword = heapAlloc(sizeOf<T>())
            if (addr == 0) {
                return __ownFromUword<T>(0)
            }
            var view: T^addr
            body(view)
            return __ownFromUword<T>(addr)
        }

        fun heapAlloc(bytes: uword): uword { return 0x4000 }
        fun heapFree(ptr: uword) {}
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

    @Test fun `owner local emits move store, drop call, null test, and heapFree`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun scoped(): ubyte {
                val e: own E = heapNew<E> { v -> v.hp = 90 }
                return e.hp
            }
        """.trimIndent())
        assertTrue(out.contains("E.drop"), out)
        assertTrue(out.contains("icmp ne i16"), out)
        assertTrue(out.contains("heapFree"), out)
    }

    @Test fun `own parameter spills, returning it moves, and exit drops behind the null test`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun pass(e: own E): own E {
                return e
            }
        """.trimIndent())
        assertTrue(out.contains("alloca ptr"), out)
        assertTrue(out.contains("store ptr null"), out)
        assertTrue(out.contains("E.drop"), out)
        assertTrue(out.contains("icmp ne i16"), out)
        assertTrue(out.contains("heapFree"), out)
    }

    @Test fun `own drops interleave with defer in reverse declaration order`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct A { var hp: ubyte }
            struct B { var hp: ubyte }
            impl A : Drop { fun drop() {} }
            impl B : Drop { fun drop() {} }

            fun mark(n: ubyte) {}

            fun order() {
                val a: own A = heapNew<A> { v -> v.hp = 1 }
                defer { mark(1) }
                val b: own B = heapNew<B> { v -> v.hp = 2 }
            }
        """.trimIndent())
        val dropB = out.indexOf("call void @\"app.main.B.drop$\"")
        val mark = out.indexOf("call void @\"app.main.mark\$u8\"")
        val dropA = out.indexOf("call void @\"app.main.A.drop$\"")
        assertTrue(dropB >= 0, out)
        assertTrue(dropB < mark, "drop(b) must come before the defer body:\n$out")
        assertTrue(mark < dropA, "the defer body must come before drop(a):\n$out")
    }
}
