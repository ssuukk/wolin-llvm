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

    @Test fun `field read pins read and unpins after loading the field`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun get(e: reuOwn E): ubyte {
                return e.hp
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.get\$R_S1_E")
        val handle = fn.indexOf("load i32")
        val pin = fn.indexOf("reuPinRead")
        val load = fn.indexOf("load i8")
        val unpin = fn.indexOf("reuUnpin", load)
        val ret = fn.indexOf("ret i8", unpin)
        assertTrue(handle >= 0 && pin > handle, "field read must load the i32 handle before pinRead:\n$fn")
        assertTrue(load > pin, "field load must happen after pinRead:\n$fn")
        assertTrue(unpin > load, "field read must unpin after loading:\n$fn")
        assertTrue(ret > unpin, "unpin must happen before the return:\n$fn")
    }

    @Test fun `field write and compound assignment pin write around the store`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun write1(e: reuOwn E) { e.hp = 7 }
            fun write2(e: reuOwn E) { e.hp -= 1 }
        """.trimIndent())
        val w1 = irFunction(out, "app.main.write1\$R_S1_E")
        val p1 = w1.indexOf("reuPinWrite")
        val s1 = w1.indexOf("store i8", p1)
        val u1 = w1.indexOf("reuUnpin", s1)
        assertTrue(p1 >= 0 && s1 > p1 && u1 > s1, "field write order must be pinWrite, store, unpin:\n$w1")
        assertTrue(!w1.contains("reuPinRead"), "field write must not pin read:\n$w1")
        val w2 = irFunction(out, "app.main.write2\$R_S1_E")
        val p2 = w2.indexOf("reuPinWrite")
        val l2 = w2.indexOf("load i8", p2)
        val s2 = w2.indexOf("store i8", l2)
        val u2 = w2.indexOf("reuUnpin", s2)
        assertTrue(p2 >= 0 && l2 > p2 && s2 > l2 && u2 > s2,
            "compound field write must pinWrite, load, store, unpin:\n$w2")
        assertTrue(!w2.contains("reuPinRead"), "compound field write must not pin read:\n$w2")
    }

    @Test fun `nested field read through a pinned reuOwn uses one pin`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct Inner { var hp: ubyte }
            struct E { var inner: Inner }
            impl E : Drop { fun drop() {} }

            fun get(e: reuOwn E): ubyte {
                return e.inner.hp
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.get\$R_S1_E")
        val pinCount = Regex("reuPinRead").findAll(fn).count()
        assertTrue(pinCount == 1, "nested read must use exactly one read pin:\n$fn")
        val pin = fn.indexOf("reuPinRead")
        val load = fn.indexOf("load i8", pin)
        val unpin = fn.indexOf("reuUnpin", load)
        assertTrue(pin >= 0 && load > pin && unpin > load, "nested read must load then unpin:\n$fn")
    }

    @Test fun `method call pins receiver write and unpins after the call`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            impl E { fun hit(n: ubyte): ubyte { this.hp -= n; return this.hp } }

            fun run(e: reuOwn E): ubyte {
                return e.hit(3)
            }
        """.trimIndent())
        val run = irFunction(out, "app.main.run\$R_S1_E")
        val pin = run.indexOf("reuPinWrite")
        val call = run.indexOf("app.main.E.hit\$u8", pin)
        val unpin = run.indexOf("reuUnpin", call)
        assertTrue(pin >= 0 && call > pin && unpin > call,
            "method call order must be pinWrite, call, unpin:\n$run")
        val hit = irFunction(out, "app.main.E.hit\$u8")
        assertTrue(!hit.contains("reuPin"), "callee this pointer must not re-pin:\n$hit")
    }

    @Test fun `auto-borrow to T^ and var T^ pins read write and unpins after call`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun read(e: E^): ubyte { return e.hp }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun runRead(e: reuOwn E): ubyte { return read(e) }
            fun runWrite(e: reuOwn E) { damage(e, 2) }
        """.trimIndent())
        val rr = irFunction(out, "app.main.runRead\$R_S1_E")
        val rp = rr.indexOf("reuPinRead")
        val rc = rr.indexOf("app.main.read\$view_S1_E", rp)
        val ru = rr.indexOf("reuUnpin", rc)
        assertTrue(rp >= 0 && rc > rp && ru > rc, "T^ borrow order must be pinRead, call, unpin:\n$rr")
        val rw = irFunction(out, "app.main.runWrite\$R_S1_E")
        val wp = rw.indexOf("reuPinWrite")
        val wc = rw.indexOf("app.main.damage\$view_S1_E\$u8", wp)
        val wu = rw.indexOf("reuUnpin", wc)
        assertTrue(wp >= 0 && wc > wp && wu > wc, "var T^ borrow order must be pinWrite, call, unpin:\n$rw")
    }

    @Test fun `multiple borrow arguments are all pinned before the call and unpinned after`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun pair(a: E^, b: E^): ubyte { return a.hp }
            fun runPair(a: reuOwn E, b: reuOwn E): ubyte {
                return pair(a, b)
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.runPair\$R_S1_E\$R_S1_E")
        val call = fn.indexOf("app.main.pair\$view_S1_E\$view_S1_E")
        assertTrue(call >= 0, "pair call missing:\n$fn")
        val before = fn.substring(0, call)
        assertTrue(Regex("reuPinRead").findAll(before).count() == 2,
            "both borrow args must be pinned before the call:\n$fn")
        val after = fn.substring(call)
        val drop = after.indexOf("app.main.E.drop")
        val untilDrop = if (drop >= 0) after.substring(0, drop) else after
        assertTrue(Regex("reuUnpin").findAll(untilDrop).count() >= 2,
            "both borrow pins must be unpinned after the call:\n$fn")
    }

    @Test fun `struct parameter pass-by-reference pins for the call`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun inspect(s: E): ubyte { return s.hp }
            fun runInspect(e: reuOwn E): ubyte { return inspect(e) }
        """.trimIndent())
        val fn = irFunction(out, "app.main.runInspect\$R_S1_E")
        val pin = fn.indexOf("reuPinRead")
        val call = fn.indexOf("app.main.inspect\$S1_E", pin)
        val unpin = fn.indexOf("reuUnpin", call)
        assertTrue(pin >= 0 && call > pin && unpin > call,
            "struct parameter borrow must pinRead, call, unpin:\n$fn")
    }

    @Test fun `moving a C64 own field out of reuOwn pins write zeroes the field and unpins`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct Child { var n: ubyte }
            impl Child : Drop { fun drop() {} }
            struct Outer { var child: own Child }
            impl Outer : Drop { fun drop() {} }

            fun moveChild(e: reuOwn Outer) {
                val c: own Child = e.child
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.moveChild\$R_S5_Outer")
        val pin = fn.indexOf("reuPinWrite")
        val load = fn.indexOf("load ptr, ptr", pin)
        val zero = fn.indexOf("store ptr null", load)
        val unpin = fn.indexOf("reuUnpin", zero)
        val childDrop = fn.indexOf("app.main.Child.drop\$", unpin)
        assertTrue(pin >= 0 && load > pin && zero > load && unpin > zero,
            "moving an own field must pinWrite, move and zero it, then unpin:\n$fn")
        assertTrue(childDrop > unpin, "moved-out field must drop after unpin:\n$fn")
    }

    @Test fun `reuOwn array field reads writes and increments pin and unpin`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var arr: ubyte[2] }
            impl E : Drop { fun drop() {} }

            fun read(e: reuOwn E): ubyte { return e.arr[0] }
            fun write(e: reuOwn E) { e.arr[0] = 5 }
            fun inc(e: reuOwn E) { e.arr[0]++ }
        """.trimIndent())
        val read = irFunction(out, "app.main.read\$R_S1_E")
        val rp = read.indexOf("reuPinRead")
        val rl = read.indexOf("load i8", rp)
        val ru = read.indexOf("reuUnpin", rl)
        assertTrue(rp >= 0 && rl > rp && ru > rl, "array field read must pinRead, load, unpin:\n$read")
        val write = irFunction(out, "app.main.write\$R_S1_E")
        val wp = write.indexOf("reuPinWrite")
        val ws = write.indexOf("store i8", wp)
        val wu = write.indexOf("reuUnpin", ws)
        assertTrue(wp >= 0 && ws > wp && wu > ws, "array field write must pinWrite, store, unpin:\n$write")
        val inc = irFunction(out, "app.main.inc\$R_S1_E")
        val ip = inc.indexOf("reuPinWrite")
        val il = inc.indexOf("load i8", ip)
        val is1 = inc.indexOf("store i8", il)
        val iu = inc.indexOf("reuUnpin", is1)
        assertTrue(ip >= 0 && il > ip && is1 > il && iu > is1,
            "array field increment must pinWrite, load, store, unpin:\n$inc")
    }

    @Test fun `field increment pins write and does not pin read`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun bump(e: reuOwn E) { e.hp++ }
        """.trimIndent())
        val fn = irFunction(out, "app.main.bump\$R_S1_E")
        val p = fn.indexOf("reuPinWrite")
        val l = fn.indexOf("load i8", p)
        val s = fn.indexOf("store i8", l)
        val u = fn.indexOf("reuUnpin", s)
        assertTrue(p >= 0 && l > p && s > l && u > s, "field ++ must pinWrite, load, store, unpin:\n$fn")
        assertTrue(!fn.contains("reuPinRead"), "field ++ must not pinRead:\n$fn")
    }

    @Test fun `nested struct field passed as struct parameter pins for the call`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct Inner { var hp: ubyte }
            struct E { var inner: Inner }
            impl E : Drop { fun drop() {} }

            fun inspect(s: Inner): ubyte { return s.hp }
            fun run(e: reuOwn E): ubyte { return inspect(e.inner) }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$R_S1_E")
        val pin = fn.indexOf("reuPinRead")
        val call = fn.indexOf("app.main.inspect\$S5_Inner", pin)
        val unpin = fn.indexOf("reuUnpin", call)
        assertTrue(pin >= 0 && call > pin && unpin > call,
            "nested struct field argument must pinRead, call, unpin:\n$fn")
    }

    @Test fun `out struct parameter on reuOwn pins write for the call`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct Inner { var hp: ubyte }
            struct E { var inner: Inner; var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun reset(out s: E) { s.hp = 9 }
            fun run(e: reuOwn E) { reset(e) }
            fun resetInner(out s: Inner) { s.hp = 9 }
            fun runNested(e: reuOwn E) { resetInner(e.inner) }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$R_S1_E")
        val pin = fn.indexOf("reuPinWrite")
        val call = fn.indexOf("app.main.reset\$out_S1_E", pin)
        val unpin = fn.indexOf("reuUnpin", call)
        assertTrue(pin >= 0 && call > pin && unpin > call,
            "out struct parameter must pinWrite, call, unpin:\n$fn")
        val nested = irFunction(out, "app.main.runNested\$R_S1_E")
        val np = nested.indexOf("reuPinWrite")
        val nc = nested.indexOf("app.main.resetInner\$out_S5_Inner", np)
        val nu = nested.indexOf("reuUnpin", nc)
        assertTrue(np >= 0 && nc > np && nu > nc,
            "nested out struct field must pinWrite, call, unpin:\n$nested")
    }

    @Test fun `field assignment evaluates RHS before pinning write`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun remote(e: E^): ubyte { return e.hp }
            fun set(e: reuOwn E) { e.hp = remote(e) }
        """.trimIndent())
        val fn = irFunction(out, "app.main.set\$R_S1_E")
        val call = fn.indexOf("app.main.remote\$view_S1_E")
        val pinWrite = fn.indexOf("reuPinWrite")
        assertTrue(call >= 0 && pinWrite > call,
            "field assignment must evaluate RHS call before pinning write:\n$fn")
    }

    @Test fun `method receiver pin is acquired after argument evaluation`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }
            impl E { fun hit(n: ubyte): ubyte { return this.hp } }

            fun remote(e: E^): ubyte { return e.hp }
            fun run(e: reuOwn E): ubyte { return e.hit(remote(e)) }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$R_S1_E")
        val call = fn.indexOf("app.main.remote\$view_S1_E")
        val pinWrite = fn.indexOf("reuPinWrite")
        assertTrue(call >= 0 && pinWrite > call,
            "method receiver pin must be acquired after argument evaluation:\n$fn")
    }

    @Test fun `narrowed nullable reuOwn field access pins after the null check`() {
        val out = irForMain("""
            package app
            import wolin.*

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun run(e: reuOwn E?): ubyte {
                if (e == null) { return 0 }
                return e.hp
            }
        """.trimIndent())
        val fn = irFunction(out, "app.main.run\$R_S1_E")
        val cmp = fn.indexOf("icmp eq i32")
        val pin = fn.indexOf("reuPinRead", cmp)
        val load = fn.indexOf("load i8", pin)
        val unpin = fn.indexOf("reuUnpin", load)
        assertTrue(cmp >= 0 && pin > cmp && load > pin && unpin > load,
            "narrowed nullable access must check null then pinRead, load, unpin:\n$fn")
    }

}
