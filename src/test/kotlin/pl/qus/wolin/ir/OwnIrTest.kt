package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertEquals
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

        internal fun heapAllocZeroed(bytes: uword): uword {
            val addr: uword = heapAlloc(bytes)
            if (addr == 0) return 0
            var i: uword = 0
            while (i < bytes) {
                var p: ubyte^(addr + i) = 0
                i++
            }
            return addr
        }

        inline fun <T> heapAllocFor(): uword {
            return heapAllocZeroed(sizeOf<T>())
        }

        inline fun <T> heapNew(body: (var view: T^) -> unit): own T {
            val addr: uword = heapAllocZeroed(sizeOf<T>())
            if (addr == 0) {
                return __ownFromUword<T>(0)
            }
            var view: T^addr
            body(view)
            return __ownFromUword<T>(addr)
        }

        inline fun <T> heapTryNew(body: (var view: T^) -> unit): own T? {
            val addr: uword = heapAllocZeroed(sizeOf<T>())
            if (addr == 0) {
                return null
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

    @Test fun `own struct field is zeroed before defaults and dropped at scope exit`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            struct Holder { var tag: ubyte = 5; var child: own E }

            fun scoped(): ubyte {
                var h: Holder
                h.child = heapNew<E> { v -> v.hp = 9 }
                return h.child.hp
            }
        """.trimIndent())
        val scoped = irFunction(out, "app.main.scoped\$")
        val zero = scoped.indexOf("store ptr null")
        val defaultTag = scoped.indexOf("store i8 5")
        assertTrue(zero >= 0, "owner field must be zeroed:\n$scoped")
        assertTrue(defaultTag >= 0 && zero < defaultTag, "owner zeroing must precede field defaults:\n$scoped")
        assertTrue(scoped.contains("app.main.E.drop\$"), "field owner must drop:\n$scoped")
        assertTrue(scoped.contains("heapFree"), "field owner must be freed:\n$scoped")
    }

    @Test fun `nested owner struct fields drop in reverse declaration order`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct A { var hp: ubyte }
            struct B { var hp: ubyte }
            impl A : Drop { fun drop() {} }
            impl B : Drop { fun drop() {} }
            struct Inner { var a: own A }
            struct Outer { var b: own B; var inner: Inner }

            fun scoped() {
                var o: Outer
                o.b = heapNew<B> { v -> v.hp = 1 }
                o.inner.a = heapNew<A> { v -> v.hp = 2 }
            }
        """.trimIndent())
        val scoped = irFunction(out, "app.main.scoped\$")
        val afterAssign = scoped.lastIndexOf("store ptr")
        val dropA = scoped.indexOf("call void @\"app.main.A.drop\$\"", afterAssign)
        val dropB = scoped.indexOf("call void @\"app.main.B.drop\$\"", afterAssign)
        assertTrue(dropA >= 0 && dropB >= 0, "both nested owners must drop:\n$scoped")
        assertTrue(dropA < dropB, "Inner.a must drop before Outer.b (reverse order):\n$scoped")
    }

    @Test fun `heap own struct drops user drop then nested fields then heapFree`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct A { var hp: ubyte }
            struct B { var hp: ubyte }
            struct Inner { var a: own A }
            impl A : Drop { fun drop() {} }
            impl B : Drop { fun drop() {} }
            struct Outer { var b: own B; var inner: Inner }
            impl Outer : Drop { fun drop() {} }

            fun run(): ubyte {
                val o: own Outer = heapNew<Outer> { v ->
                    v.b = heapNew<B> { x -> x.hp = 1 }
                    v.inner.a = heapNew<A> { x -> x.hp = 2 }
                }
                return o.b.hp
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        val dropOuter = run.indexOf("call void @\"app.main.Outer.drop\$\"")
        val dropA = run.indexOf("call void @\"app.main.A.drop\$\"", dropOuter)
        val dropB = run.indexOf("call void @\"app.main.B.drop\$\"", dropA)
        val free = run.indexOf("heapFree", dropB)
        assertTrue(dropOuter >= 0, "Outer.drop must run:\n$run")
        assertTrue(dropA > dropOuter && dropB > dropA, "nested fields drop after user drop in reverse order:\n$run")
        assertTrue(free > dropB, "heapFree must run after nested drops:\n$run")
    }

    @Test fun `owner field replacement evaluates RHS before dropping the old handle and stores after`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            struct Holder { var child: own E }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }

            fun replace(): ubyte {
                var h: Holder
                h.child = make()
                h.child = make()
                return h.child.hp
            }
        """.trimIndent())
        val replace = irFunction(out, "app.main.replace\$")
        val makeCall = "call ptr @\"app.main.make\$\""
        val firstMake = replace.indexOf(makeCall)
        val secondMake = replace.indexOf(makeCall, firstMake + 1)
        val dropAfterSecond = replace.indexOf("call void @\"app.main.E.drop\$\"", secondMake)
        val storeAfterDrop = replace.indexOf("store ptr", dropAfterSecond)
        assertTrue(secondMake > firstMake, "both replacements must call make:\n$replace")
        assertTrue(dropAfterSecond > secondMake, "old handle drops after the second RHS:\n$replace")
        assertTrue(storeAfterDrop > dropAfterSecond, "new handle stores after the old drop:\n$replace")
    }

    @Test fun `moving out of an owner field nulls the source slot`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            struct Holder { var child: own E }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }

            fun takeOut(): ubyte {
                var h: Holder
                h.child = make()
                val c: own E = h.child
                return c.hp
            }
        """.trimIndent())
        val takeOut = irFunction(out, "app.main.takeOut\$")
        val makeCall = takeOut.indexOf("call ptr @\"app.main.make\$\"")
        val nullAfter = takeOut.indexOf("store ptr null", makeCall + 1)
        assertTrue(makeCall >= 0, "field must be initialised:\n$takeOut")
        assertTrue(nullAfter > makeCall, "move-out must store null to the field slot:\n$takeOut")
    }

    @Test fun `heapNew and heapAllocFor use the zeroed allocator`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            struct Holder { var child: own E }
            impl Holder : Drop { fun drop() {} }

            fun run() {
                val h: own Holder = heapNew<Holder> { v -> }
                val p: uword = heapAllocFor<Holder>()
            }
        """.trimIndent())
        assertTrue(out.contains("heapAllocZeroed"), "heapNew/heapAllocFor must call heapAllocZeroed:\n$out")
    }

    @Test fun `accessing a field through a field-owned struct loads the handle first`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            struct Holder { var child: own E }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }

            fun read(): ubyte {
                var h: Holder
                h.child = make()
                return h.child.hp
            }
        """.trimIndent())
        val read = irFunction(out, "app.main.read\$")
        val makeCall = read.indexOf("call ptr @\"app.main.make\$\"")
        val store = read.indexOf("store ptr", makeCall + 1)
        val loadHandle = read.indexOf("load ptr, ptr", store + 1)
        val hpLoad = read.indexOf("load i8", loadHandle + 1)
        assertTrue(store > makeCall, "field must be assigned:\n$read")
        assertTrue(loadHandle > store, "field receiver must load the owner handle:\n$read")
        assertTrue(hpLoad > loadHandle, "field read must use the loaded handle:\n$read")
    }

    @Test fun `owner array zeroes slots, moves listed elements, and drops in a loop`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }

            fun run() {
                var kids: own E[ubyte, 3] = [make(), make()]
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        val makeCount = Regex(Regex.escape("call ptr @\"app.main.make$\"")).findAll(run).count()
        assertTrue(makeCount == 2, "both listed elements must be moved:\n$run")
        assertTrue(run.contains("store ptr null"), "owner array slots must be zeroed:\n$run")
        assertTrue(run.contains("own.loop"), "array cleanup must use a loop:\n$run")
        assertTrue(run.contains("app.main.E.drop\$"), "owner array elements must drop:\n$run")
        assertTrue(run.contains("heapFree"), "owner array elements must be freed:\n$run")
    }

    @Test fun `struct array with owner fields zeroes, initialises, and drops both elements`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            struct Holder { var child: own E }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }

            fun run() {
                var hs: Holder[ubyte, 2] = [[make()], []]
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(run.contains("store ptr null"), "struct array owner fields must be zeroed:\n$run")
        assertTrue(run.contains("call ptr @\"app.main.make\$\""), "listed owner field must move in:\n$run")
        assertTrue(run.contains("own.loop"), "struct array cleanup must use a loop:\n$run")
        assertTrue(run.contains("app.main.E.drop\$"), "struct array owner fields must drop:\n$run")
        assertTrue(run.contains("heapFree"), "struct array owner fields must be freed:\n$run")
    }

    @Test fun `owner element replacement drops old before storing and move-out nulls slot`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }

            fun run(): ubyte {
                var kids: own E[2]
                kids[0] = make()
                kids[0] = make()
                val c: own E = kids[1]
                return c.hp
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        val makeCall = "call ptr @\"app.main.make\$\""
        val firstMake = run.indexOf(makeCall)
        val secondMake = run.indexOf(makeCall, firstMake + 1)
        val dropAfterSecond = run.indexOf("call void @\"app.main.E.drop\$\"", secondMake)
        val storeAfterDrop = run.indexOf("store ptr", dropAfterSecond)
        assertTrue(secondMake > firstMake, "both replacements must call make:\n$run")
        assertTrue(dropAfterSecond > secondMake, "old element drops after the second RHS:\n$run")
        assertTrue(storeAfterDrop > dropAfterSecond, "new element stores after the old drop:\n$run")
        val nullAfterLastMake = run.indexOf("store ptr null", secondMake)
        assertTrue(nullAfterLastMake > secondMake, "moving out of kids[1] must null its slot:\n$run")
    }

    @Test fun `owner array element fields and borrows load the handle from the slot`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }
            fun hpOf(e: E^): ubyte { return e.hp }

            fun run(): ubyte {
                var kids: own E[2]
                kids[0] = make()
                val a: ubyte = kids[0].hp
                val b: ubyte = hpOf(kids[0])
                return a + b
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        val makeCall = run.indexOf("call ptr @\"app.main.make\$\"")
        val store = run.indexOf("store ptr", makeCall + 1)
        val loadHandle = run.indexOf("load ptr, ptr", store + 1)
        val hpLoad = run.indexOf("load i8", loadHandle + 1)
        val borrowCall = run.indexOf("hpOf", loadHandle + 1)
        assertTrue(store > makeCall, "element must be assigned:\n$run")
        assertTrue(loadHandle > store, "element field read must load the handle:\n$run")
        assertTrue(hpLoad > loadHandle, "field read must use the loaded handle:\n$run")
        assertTrue(borrowCall > loadHandle, "borrow must pass the loaded handle:\n$run")
    }

    @Test fun `length-one owner array drops without a loop`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            fun make(): own E { return heapNew<E> { v -> v.hp = 1 } }

            fun run() {
                var one: own E[1] = [make()]
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(run.contains("app.main.E.drop\$"), "length-one owner array must drop:\n$run")
        assertTrue(run.contains("heapFree"), "length-one owner array must free:\n$run")
        assertTrue(!run.contains("own.loop"), "length-one cleanup should not open a loop:\n$run")
    }

    @Test fun `heapTryNew returns null on OOM and uses the zeroed allocator`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run(): ubyte {
                val e: own E? = heapTryNew<E> { v -> v.hp = 3 }
                if (e == null) {
                    return 0
                }
                return e.hp
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(run.contains("heapAllocZeroed"), "heapTryNew must use heapAllocZeroed:\n$run")
        assertTrue(run.contains("ptrtoint ptr"), "null test must compare the handle as i16:\n$run")
        assertTrue(run.contains("heapAllocZeroed\$u16"), "heapTryNew inline call:\n$run")
    }

    @Test fun `nullable owner null comparisons use i16 handle zero tests`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun checkNull(): bool {
                var e: own E? = null
                val a: bool = e == null
                val b: bool = e != null
                val c: bool = null == e
                val d: bool = null != e
                return a
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.checkNull\$")
        val eqCount = Regex("icmp eq i16").findAll(fn).count()
        val neCount = Regex("icmp ne i16").findAll(fn).count()
        val ptrtointCount = Regex("ptrtoint ptr").findAll(fn).count()
        assertTrue(ptrtointCount >= 4, "four comparisons need ptrtoint to i16:\n$fn")
        assertTrue(eqCount >= 2, "two equality comparisons:\n$fn")
        assertTrue(neCount >= 2, "two inequality comparisons:\n$fn")
    }

    @Test fun `nullable local null init assignment and move use owner storage paths`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run() {
                var e: own E? = null
                e = heapNew<E> { v -> v.hp = 1 }
                e = null
                val c: own E? = e
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(run.contains("store ptr null"), "null init/assignment/move store null:\n$run")
        assertTrue(run.contains("app.main.E.drop\$"), "nullable owner drop path:\n$run")
        assertTrue(run.contains("store ptr"), "handle stores remain ptr slots:\n$run")
    }

    @Test fun `if null check lowers compare and narrowed field uses the same handle load`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run(): ubyte {
                var e: own E? = null
                if (e != null) {
                    e.hp = 1
                    return e.hp
                }
                return 0
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$")
        val cmp = fn.indexOf("icmp ne i16")
        assertTrue(cmp >= 0, "null check must emit i16 ne compare:\n$fn")
        val loadAfter = fn.indexOf("load ptr, ptr", cmp)
        assertTrue(loadAfter > cmp, "narrowed field access loads the handle after the check:\n$fn")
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

    /** Static call sites of `E.drop` in [ir], one per emitted exit path. */
    private fun dropCallCount(ir: String): Int =
        Regex(Regex.escape("call void @\"app.main.E.drop$\"")).findAll(ir).count()

    /** The emitted text of one `define`, up to the next function. */
    private fun irFunction(ir: String, symbol: String): String {
        val start = Regex("define [^\\n]*@\"" + Regex.escape(symbol) + "\"").find(ir)
            ?: error("Function $symbol not found:\n$ir")
        val end = ir.indexOf("\ndefine ", start.range.last + 1).let { if (it < 0) ir.length else it }
        return ir.substring(start.range.first, end)
    }

    @Test fun `borrow parameter is a ptr passed without a move and read through a dynamic base`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun peek(e: E^): ubyte { return e.hp }

            fun run(): ubyte {
                val e: own E = heapNew<E> { v -> v.hp = 90 }
                damage(e, 10)
                return peek(e)
            }
        """.trimIndent())
        val damage = irFunction(out, "app.main.damage\$view_S1_E\$u8")
        assertTrue(damage.contains("ptr %e"), "borrow parameter must arrive as a pointer:\n$damage")
        assertTrue(
            damage.contains("getelementptr i8, ptr %e"),
            "field access must use the pointer as the dynamic base:\n$damage",
        )
        val run = irFunction(out, "app.main.run\$")
        assertTrue(
            !run.contains("store ptr null"),
            "borrowing an owner must not move it:\n$run",
        )
        assertTrue(dropCallCount(run) == 1, "the borrowed owner still drops once:\n$run")
    }

    @Test fun `borrow parameter of an inlined function binds as a dynamic view`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            inline fun addTo(var e: E^, body: () -> unit) { e.hp += 1; body() }

            fun run(): ubyte {
                val e: own E = heapNew<E> { v -> v.hp = 90 }
                addTo(e) {}
                return e.hp
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(!run.contains("store ptr null"), "inlined borrow must not move the owner:\n$run")
        assertTrue(dropCallCount(run) == 1, "the owner still drops once:\n$run")
    }

    @Test fun `overloads differing only in borrow-ness emit distinct symbols`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun same(e: E): ubyte { return e.hp }
            fun same(e: E^): ubyte { return e.hp }

            fun main() {}
        """.trimIndent())
        assertTrue(out.contains("@\"app.main.same\$S1_E\""), "plain struct overload missing:\n$out")
        assertTrue(out.contains("@\"app.main.same\$view_S1_E\""), "borrow overload missing:\n$out")
    }

    @Test fun `inlined scalar borrow parameter is a dynamic view, not a plain parameter`() {
        val out = irForMain("""
            package app
            import wolin.*

            inline fun addTo(var v: ubyte^, body: () -> unit) { v += 1; v += 1; body() }

            fun run(): ubyte {
                var n: ubyte = 5
                addTo(n) {}
                return n
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(
            Regex("add i8").findAll(run).count() >= 2,
            "both increments must go through the borrowed scalar:\n$run",
        )
        assertTrue(
            Regex("store volatile i8").findAll(run).count() >= 2,
            "writes must target the dynamic view storage:\n$run",
        )
    }

    @Test fun `an own argument selects the view overload without moving it`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun peek(addr: uword): ubyte { return 0 }
            fun peek(e: E^): ubyte { return e.hp }

            fun run(): ubyte {
                val e: own E = heapNew<E> { v -> v.hp = 90 }
                val x: ubyte = peek(e)
                return x + e.hp
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(
            run.contains("@\"app.main.peek\$view_S1_E\""),
            "the borrow overload must be selected:\n$run",
        )
        assertTrue(
            !run.contains("peek\$u16"),
            "the uword overload must not be called:\n$run",
        )
        assertTrue(!run.contains("store ptr null"), "borrowing must not move the owner:\n$run")
        assertTrue(dropCallCount(run) == 1, "the borrowed owner still drops once:\n$run")
    }

    @Test fun `break and continue drop the owner on each loop exit`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun exits(): ubyte {
                var n: ubyte = 0
                for (i: ubyte in 0 until 4) {
                    val e: own E = heapNew<E> { v -> v.hp = i }
                    if (i == 1) continue
                    if (i == 2) break
                    n += e.hp
                }
                return n
            }
        """.trimIndent())
        // body fall-through, continue, break
        assertTrue(dropCallCount(out) == 3, "expected 3 drop sites:\n$out")
    }

    @Test fun `labelled break and continue drop the owner`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun jumps(): ubyte {
                var n: ubyte = 0
                var i: ubyte = 0
                retry@
                if (i < 3) {
                    val e: own E = heapNew<E> { v -> v.hp = i }
                    i = i + 1
                    if (i == 2) break@out
                    n += e.hp
                    continue@retry
                }
                out@
                return n
            }
        """.trimIndent())
        // continue@retry, break@out
        assertTrue(dropCallCount(out) == 2, "expected 2 drop sites:\n$out")
    }

    @Test fun `non-local return from an inlined lambda drops the owner once`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            inline fun useIt(body: () -> ubyte): ubyte { return body() }

            fun abort(): ubyte {
                val e: own E = heapNew<E> { v -> v.hp = 9 }
                return useIt { return e.hp }
            }
        """.trimIndent())
        assertTrue(dropCallCount(out) == 1, "expected one drop on the non-local return:\n$out")
    }

    @Test fun `return to a label drops the owner declared after the label`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun pick(flag: bool): ubyte {
                var n: ubyte = 0
                skip@
                if (flag) {
                    val e: own E = heapNew<E> { v -> v.hp = 1 }
                    n = e.hp
                    return@skip
                }
                return n
            }
        """.trimIndent())
        assertTrue(dropCallCount(out) == 1, "expected the return@label to drop e:\n$out")
    }

    @Test fun `break and continue in an inlined lambda drop owners in the caller loop`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            inline fun once(body: () -> unit) { body() }

            fun lambdaLoop(): ubyte {
                var n: ubyte = 0
                for (i: ubyte in 0 until 4) {
                    once {
                        val e: own E = heapNew<E> { v -> v.hp = 1 }
                        if (i == 1) continue
                        if (i == 2) break
                        n += e.hp
                    }
                }
                return n
            }
        """.trimIndent())
        // lambda body fall-through, continue, break
        assertTrue(dropCallCount(irFunction(out, "app.main.lambdaLoop$")) == 3,
            "expected 3 drop sites in the caller loop:\n$out")
    }

    @Test fun `own parameter of an inlined lambda drops in the spliced body`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun make(): own E { return heapNew<E> { v -> v.hp = 9 } }

            inline fun takeOwn(f: (own E) -> ubyte): ubyte {
                return f(make())
            }

            fun run(): ubyte {
                return takeOwn { e -> e.hp }
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run$")
        // Only the inlined lambda's own parameter is an owner in `run`.
        assertTrue(dropCallCount(run) == 1, "expected one drop for the lambda parameter:\n$run")
        assertTrue(run.contains("heapFree"), "the lambda parameter must be freed:\n$run")
    }

    @Test fun `passing a local owner to an inlined lambda zeroes the source handle`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun make(): own E { return heapNew<E> { v -> v.hp = 9 } }

            inline fun takeLocal(f: (own E) -> ubyte): ubyte {
                val e: own E = make()
                return f(e)
            }

            fun runLocal(): ubyte {
                return takeLocal { x -> x.hp }
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.runLocal$")
        assertTrue(run.contains("store ptr null"), "the moved argument handle must be zeroed:\n$run")
        // The lambda parameter drops; the moved-from local drops as a no-op.
        assertTrue(dropCallCount(run) == 2, "expected lambda parameter and caller local drop sites:\n$run")
    }

    @Test fun `own parameter of an inlined higher-order fun drops in the spliced frame`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            inline fun consume(o: own E, body: () -> ubyte): ubyte {
                o.hp = 3
                return body()
            }

            fun caller(): ubyte {
                val e: own E = heapNew<E> { v -> v.hp = 3 }
                return consume(e) { 3 }
            }
        """.trimIndent())
        // The spliced callee drops its own parameter, the moved-from caller
        // local drops as a null no-op.
        val caller = irFunction(out, "app.main.caller$")
        assertTrue(dropCallCount(caller) == 2, "expected callee and caller drop sites:\n$caller")
    }

    @Test fun `inlined lambda own tail moves the selected caller handle`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            inline fun take(body: () -> own E): own E { return body() }

            fun runTail(): ubyte {
                val a: own E = heapNew<E> { v -> v.hp = 42 }
                val b: own E = take { a }
                return b.hp
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.runTail$")
        assertTrue(run.contains("store ptr null"), "the lambda tail must zero the moved source:\n$run")
        // b drops; the moved-from a drops as a null no-op.
        assertTrue(dropCallCount(run) == 2, "expected both owner drop sites:\n$run")
    }

    @Test fun `own declared inside a defer body drops on every exit path`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun onReturn(): ubyte {
                defer { val e: own E = heapNew<E> { v -> v.hp = 1 } }
                return 0
            }

            fun onBreak(): ubyte {
                for (i: ubyte in 0 until 3) {
                    defer { val e: own E = heapNew<E> { v -> v.hp = 2 } }
                    if (i == 1) break
                }
                return 0
            }

            fun onContinue(): ubyte {
                for (i: ubyte in 0 until 3) {
                    defer { val e: own E = heapNew<E> { v -> v.hp = 3 } }
                    if (i == 1) continue
                }
                return 0
            }

            fun onLabel(): ubyte {
                for (i: ubyte in 0 until 3) {
                    defer { val e: own E = heapNew<E> { v -> v.hp = 4 } }
                    if (i == 1) break@done
                }
                done@
                return 0
            }
        """.trimIndent())
        val ret = irFunction(out, "app.main.onReturn\$")
        assertEquals(1, dropCallCount(ret), "return must drop the defer body owner:\n$ret")
        val brk = irFunction(out, "app.main.onBreak\$")
        assertEquals(2, dropCallCount(brk), "loop fall-through and break must each drop it:\n$brk")
        val cont = irFunction(out, "app.main.onContinue\$")
        assertEquals(2, dropCallCount(cont), "loop fall-through and continue must each drop it:\n$cont")
        val label = irFunction(out, "app.main.onLabel\$")
        assertEquals(2, dropCallCount(label), "loop fall-through and labelled break must each drop it:\n$label")
    }

    @Test fun `own cleanup calls the Drop trait method, not an inherent drop`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct S { var n: ubyte }
            impl S { fun drop() {} }
            impl S : Drop { fun drop() {} }

            fun run(): ubyte {
                val s: own S = heapNew<S> { v -> v.n = 7 }
                return s.n
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        assertTrue(
            run.contains("call void @\"app.main.S.Drop.drop\$\""),
            "the Drop-trait method must be the destructor:\n$run",
        )
        assertTrue(
            !run.contains("call void @\"app.main.S.drop\$\""),
            "an inherent drop method must not be the destructor:\n$run",
        )
    }

    @Test fun `a zero OOM handle skips drop and heapFree behind the null test`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct Big { var raw: ubyte[64] }
            impl Big : Drop { fun drop() {} }

            fun run(): ubyte {
                val e: own Big = heapNew<Big> { v -> v.raw[0] = 0x5a }
                return 7
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$")
        val icmp = run.indexOf("icmp ne i16")
        assertTrue(icmp >= 0, "the owner handle must be null-tested:\n$run")
        val branch = run.indexOf("br i1", icmp)
        assertTrue(branch > icmp, "the drop must be conditional on a non-zero handle:\n$run")
        val drop = run.indexOf("call void @\"app.main.Big.drop\$\"", branch)
        assertTrue(drop > branch, "the drop call must sit on the non-zero branch only:\n$run")
        val free = run.indexOf("heapFree", drop)
        assertTrue(free > drop, "the free must follow the drop on the non-zero branch:\n$run")
    }
}
