package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

/** `Rc<T>` IR lowering: retain copies, release old handles, payload access, and drop/free. */
class RcIrTest {
    private val heapStub = """
        package wolin

        trait Drop { fun drop() {} }

        internal external fun <T> __rcFromUword(addr: uword): Rc<T>
        internal fun __rcRetain(handle: uword): uword { return handle }
        internal fun __rcRelease(handle: uword): bool { return false }

        fun heapAlloc(bytes: uword): uword { return 0x4000 }
        internal fun heapAllocZeroed(bytes: uword): uword { return heapAlloc(bytes) }
        fun heapFree(ptr: uword) {}

        inline fun <T> rcTryNew(body: (var view: T^) -> unit): Rc<T>? {
            val addr: uword = heapAllocZeroed(sizeOf<T>() + 2)
            if (addr == 0) {
                return null
            }
            var view: T^(addr + 2)
            body(view)
            return __rcFromUword<T>(addr)
        }
    """.trimIndent()

    private fun irForMain(src: String): String {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("heap.kt", heapStub),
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

    private fun count(text: String, needle: String): Int =
        Regex(Regex.escape(needle)).findAll(text).count()

    @Test fun `Rc local from a call transfers and cleanup releases drops payload and frees`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            external fun make(): Rc<E>

            fun run() {
                val e: Rc<E> = make()
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        assertTrue(fn.contains("alloca ptr"), "Rc handle slot must be ptr:\n$fn")
        assertTrue(fn.contains("call ptr @\"app.main.make\""), "call result transfers into local:\n$fn")
        assertTrue(count(fn, "__rcRetain") == 0, "a fresh call result must not be retained again:\n$fn")
        val release = fn.indexOf("__rcRelease")
        val offset = fn.indexOf("i16 2", release)
        val drop = fn.indexOf("E.drop\$", release)
        val free = fn.indexOf("heapFree", drop)
        assertTrue(release >= 0, "local cleanup must call __rcRelease:\n$fn")
        assertTrue(offset > release, "released payload is at handle + 2:\n$fn")
        assertTrue(drop > release, "payload Drop runs after the last release:\n$fn")
        assertTrue(free > drop, "heapFree runs after payload drop:\n$fn")
    }

    @Test fun `copying an Rc local retains and both copies release`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            external fun make(): Rc<E>

            fun run() {
                val a: Rc<E> = make()
                val b: Rc<E> = a
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        assertTrue(count(fn, "call i16 @\"wolin.heap.__rcRetain") == 1, "copying a must retain once:\n$fn")
        assertTrue(count(fn, "__rcRelease") == 2, "both bindings release at exit:\n$fn")
        assertTrue(!fn.contains("store ptr null"), "Rc copies must not move or zero the source:\n$fn")
    }

    @Test fun `reassignment retains the new handle releases the old one then stores`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            external fun make(): Rc<E>

            fun run() {
                var e: Rc<E> = make()
                e = e
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        val make = fn.indexOf("call ptr @\"app.main.make\"")
        val retain = fn.indexOf("__rcRetain", make + 1)
        val release = fn.indexOf("__rcRelease", retain)
        val store = fn.indexOf("store ptr", release)
        assertTrue(retain > make, "RHS retain runs after the initial make:\n$fn")
        assertTrue(release > retain, "old handle releases after the RHS retain:\n$fn")
        assertTrue(store > release, "the new handle stores after the old release:\n$fn")
    }

    @Test fun `argument copy retains before the call and callee releases its parameter`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            fun take(e: Rc<E>) {}
            external fun make(): Rc<E>

            fun run() {
                val a: Rc<E> = make()
                take(a)
            }
        """.trimIndent())
        val takeFn = irFunction(out, "app.main.take\$C_S1_E")
        assertTrue(takeFn.contains("alloca ptr"), "Rc parameter spills to a ptr slot:\n$takeFn")
        assertTrue(takeFn.contains("__rcRelease"), "Rc parameter releases at exit:\n$takeFn")
        val runFn = irFunction(out, "app.main.run\$")
        val retain = runFn.indexOf("__rcRetain")
        val call = runFn.indexOf("call void @\"app.main.take\$C_S1_E\"")
        assertTrue(retain >= 0 && retain < call, "argument copy retains before the call:\n$runFn")
        assertTrue(runFn.indexOf("__rcRelease") > call, "caller releases after the call:\n$runFn")
    }

    @Test fun `returning an Rc local retains before cleanup and returns the handle`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            external fun make(): Rc<E>

            fun give(): Rc<E> {
                val a: Rc<E> = make()
                return a
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.give\$")
        val make = fn.indexOf("call ptr @\"app.main.make\"")
        val retain = fn.indexOf("__rcRetain", make + 1)
        val release = fn.indexOf("__rcRelease", retain)
        val ret = fn.indexOf("ret ptr", release)
        assertTrue(retain > make, "return copy retains the local:\n$fn")
        assertTrue(release > retain, "the local cleanup releases after the retained return value:\n$fn")
        assertTrue(ret > release, "the retained handle is returned:\n$fn")
    }

    @Test fun `field access goes through payload at handle plus two`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run(e: Rc<E>): ubyte {
                return e.hp
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$C_S1_E")
        val handleLoad = fn.indexOf("load ptr, ptr")
        val payload = fn.indexOf("getelementptr i8, ptr", handleLoad)
        val loadHp = fn.indexOf("load i8", payload)
        assertTrue(handleLoad >= 0 && payload > handleLoad, "Rc receiver loads handle and adds payload offset:\n$fn")
        assertTrue(fn.substring(payload, loadHp).contains("i16 2"), "payload pointer is handle + 2:\n$fn")
        assertTrue(loadHp > payload, "field load uses the payload pointer:\n$fn")
    }

    @Test fun `nullable Rc null checks compare ptrtoint i16 against zero`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run(e: Rc<E>?): bool {
                return (e == null) || (null != e)
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$C_S1_E")
        assertTrue(fn.contains("ptrtoint ptr"), "nullable Rc null check converts handle to i16:\n$fn")
        assertTrue(fn.contains("icmp eq i16"), "e == null must compare i16:\n$fn")
        assertTrue(fn.contains("icmp ne i16"), "null != e must compare i16:\n$fn")
        assertTrue(!fn.contains("icmp eq i32"), "Rc uses a 2-byte handle, not i32:\n$fn")
    }

    @Test fun `rcTryNew checks null and lowers the bridge to a pointer`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run(): ubyte {
                val e: Rc<E>? = rcTryNew<E> { v -> v.hp = 3 }
                if (e == null) {
                    return 0
                }
                return e.hp
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        assertTrue(fn.contains("heapAllocZeroed"), "rcTryNew must use the zeroed allocator:\n$fn")
        assertTrue(fn.contains("inttoptr i16"), "__rcFromUword bridge lowers to inttoptr:\n$fn")
        assertTrue(!fn.contains("call ptr @\"wolin.heap.__rcFromUword"), "bridge is not a real call:\n$fn")
        assertTrue(fn.contains("icmp eq i16"), "rcTryNew nullable null compare:\n$fn")
    }

    @Test fun `Rc field replacement retains RHS releases old then stores and array cleanups release`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            struct Holder { var child: Rc<E> }
            external fun make(): Rc<E>

            fun run() {
                val a: Rc<E> = make()
                var h: Holder
                h.child = make()
                h.child = a
                var kids: Rc<E>[ubyte, 2] = [a, a]
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        val makeCalls = Regex(Regex.escape("call ptr @\"app.main.make\"")).findAll(fn).map { it.range.first }.toList()
        assertTrue(makeCalls.size == 2, "both allocations present:\n$fn")
        val secondMake = makeCalls[1]
        val retain = fn.indexOf("__rcRetain", secondMake)
        val release = fn.indexOf("__rcRelease", retain)
        val store = fn.indexOf("store ptr", release)
        assertTrue(retain > secondMake && release > retain && store > release,
            "field replacement evaluates RHS, retains, releases old, then stores:\n$fn")
        assertTrue(fn.contains("store ptr null"), "Rc field and array slots start null:\n$fn")
        assertTrue(fn.contains("own.loop"), "Rc array cleanup uses a counted loop:\n$fn")
        assertTrue(count(fn, "__rcRetain") >= 3, "field copy and two array copies retain:\n$fn")
    }

    @Test fun `Rc signature tag is distinct from own reuOwn and uword`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun pass(e: Rc<E>): Rc<E> {
                return e
            }
        """.trimIndent())
        assertTrue(out.contains("@\"app.main.pass\$C_S1_E\""), "Rc parameter tag must be C_:\n$out")
        assertTrue(!out.contains("pass\$O_"), "Rc must not mangle as own:\n$out")
        assertTrue(!out.contains("pass\$R_"), "Rc must not mangle as reuOwn:\n$out")
    }
}
