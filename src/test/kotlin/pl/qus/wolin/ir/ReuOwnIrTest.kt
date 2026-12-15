package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

/** `reuOwn T` IR storage, moves, null checks, and drop cleanup. */
class ReuOwnIrTest {

    private val reuHeapStub = """
        package wolin

        trait Drop { fun drop() {} }

        const val REU_NULL: udword = 0

        internal external fun <T> __reuOwnFromUword(handle: udword): reuOwn T

        fun reuAlloc(bytes: uword): udword { return udword(1, 2) }
        fun reuPinRead(handle: udword): uword { return 0x4000 }
        fun reuPinWrite(handle: udword): uword { return 0x4000 }
        fun reuUnpin(handle: udword) {}
        fun reuFree(handle: udword): bool { return true }
        fun fill(c64Addr: uword, length: uword, value: ubyte) {}
        fun heapFree(ptr: uword) {}

        inline fun <T> reuTryNew(body: (var view: T^) -> unit): reuOwn T? {
            val h: udword = reuAlloc(sizeOf<T>())
            if (h == REU_NULL) {
                return null
            }
            val addr: uword = reuPinWrite(h)
            if (addr == 0) {
                reuFree(h)
                return null
            }
            defer { reuUnpin(h) }
            fill(addr, sizeOf<T>(), 0)
            var view: T^addr
            body(view)
            return __reuOwnFromUword<T>(h)
        }

        inline fun <T> reuNew(body: (var view: T^) -> unit): reuOwn T {
            val e: reuOwn T? = reuTryNew<T>(body)
            if (e == null) {
                return __reuOwnFromUword<T>(REU_NULL)
            }
            return e
        }
    """.trimIndent()

    private fun irForMain(src: String): String {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("reu_heap.kt", reuHeapStub),
                SourceFile("main.kt", src),
            ),
        )
        val mainFile = program.files.first { it.fileName == "main.kt" }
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

    private fun irFunction(ir: String, symbol: String): String {
        val start = Regex("define [^\\n]*@\"" + Regex.escape(symbol) + "\"").find(ir)
            ?: error("Function $symbol not found:\n$ir")
        val end = ir.indexOf("\ndefine ", start.range.last + 1).let { if (it < 0) ir.length else it }
        return ir.substring(start.range.first, end)
    }

    @Test fun `reuOwn local slots are i32 moves store zero and drop pins then drops unpins and frees`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            external fun mk(): reuOwn E

            fun run() {
                val e: reuOwn E = mk()
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        assertTrue(fn.contains("alloca i32"), "owner slot must be 4-byte i32:\n$fn")
        assertTrue(fn.contains("store i32"), "owner handle must store i32:\n$fn")
        assertTrue(fn.contains("load i32"), "owner cleanup must load i32:\n$fn")
        assertTrue(fn.contains("icmp ne i32"), "handle null test must compare i32:\n$fn")
        val pin = fn.indexOf("reuPinWrite")
        val drop = fn.indexOf("app.main.E.drop\$")
        val unpin = fn.indexOf("reuUnpin")
        val free = fn.indexOf("reuFree")
        assertTrue(pin >= 0 && pin < drop && drop < unpin && unpin < free,
            "drop order must be pinWrite, E.drop, unpin, reuFree:\n$fn")
        assertTrue(!fn.contains("heapFree"), "reuOwn cleanup must not call heapFree:\n$fn")
    }

    @Test fun `reuOwn return and parameter move use i32 and zero the source`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun pass(e: reuOwn E): reuOwn E {
                return e
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.pass\$R_S1_E")
        assertTrue(fn.contains("alloca i32"), "owner parameter spills to i32 slot:\n$fn")
        assertTrue(fn.contains("load i32"), "returning the owner loads i32:\n$fn")
        assertTrue(fn.contains("store i32 0"), "moving out zeroes the source handle:\n$fn")
        assertTrue(fn.contains("ret i32"), "reuOwn return is i32:\n$fn")
        assertTrue(!out.contains("@\"app.main.pass\$O_"), "reuOwn must not mangle as own:\n$out")
    }

    @Test fun `nullable reuOwn null checks use i32 zero comparisons`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run(): bool {
                var e: reuOwn E? = null
                return (e == null) || (null != e)
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        assertTrue(fn.contains("store i32 0"), "null init and move store i32 zero:\n$fn")
        assertTrue(fn.contains("icmp eq i32"), "e == null must compare i32:\n$fn")
        assertTrue(fn.contains("icmp ne i32"), "null != e must compare i32:\n$fn")
        assertTrue(!fn.contains("ptrtoint ptr"), "reuOwn null checks must not use ptrtoint:\n$fn")
    }

    @Test fun `reuOwn drop recursively drops contained C64 own fields while pinned`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct Child { var n: ubyte }
            impl Child : Drop { fun drop() {} }
            struct Outer { var child: own Child }
            impl Outer : Drop { fun drop() {} }
            external fun mkOuter(): reuOwn Outer

            fun run() {
                val o: reuOwn Outer = mkOuter()
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        val pin = fn.indexOf("reuPinWrite")
        val outerDrop = fn.indexOf("app.main.Outer.drop\$")
        val childDrop = fn.indexOf("app.main.Child.drop\$")
        val heapFree = fn.indexOf("heapFree")
        val unpin = fn.indexOf("reuUnpin")
        val free = fn.indexOf("reuFree")
        assertTrue(pin >= 0 && pin < outerDrop && outerDrop < childDrop && childDrop < heapFree,
            "outer drop must run before contained child cleanup:\n$fn")
        assertTrue(heapFree < unpin && unpin < free,
            "contained cleanup runs while pinned before unpin/reuFree:\n$fn")
    }

    @Test fun `reuTryNew and reuNew lower through allocation pin zero fill and unpin`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun tryIt(): bool {
                val e: reuOwn E? = reuTryNew<E> { v -> v.hp = 1 }
                if (e == null) { return false }
                return true
            }

            fun newIt(): bool {
                val e: reuOwn E = reuNew<E> { v -> v.hp = 2 }
                return true
            }
        """.trimIndent())
        val tryFn = irFunction(out, "app.main.tryIt\$")
        assertTrue(tryFn.contains("reuAlloc"), "reuTryNew must allocate:\n$tryFn")
        assertTrue(tryFn.contains("fill"), "reuTryNew must zero the block:\n$tryFn")
        assertTrue(tryFn.contains("reuPinWrite"), "reuTryNew must pin write:\n$tryFn")
        assertTrue(tryFn.contains("reuUnpin"), "reuTryNew must unpin:\n$tryFn")
        assertTrue(tryFn.contains("reuFree"), "reuTryNew nullable cleanup must free:\n$tryFn")
        val newFn = irFunction(out, "app.main.newIt\$")
        assertTrue(newFn.contains("reuAlloc") && newFn.contains("fill") &&
            newFn.contains("reuPinWrite") && newFn.contains("reuUnpin") &&
            newFn.contains("reuFree"), "reuNew must lower through the same helpers:\n$newFn")
    }
}
