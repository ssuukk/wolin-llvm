package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/**
 * `own T` on the 6502: field access, method calls, and move-through-return
 * load the handle as the receiver address, and function exit drops the object
 * and frees its heap block.
 */
class OwnRunTest {

    private fun runProgram(source: String, settleMillis: Long = 5_000L): ByteArray {
        val dir = Files.createTempDirectory("wolinc-own-it")
        val main = dir.resolve("main.kt")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-own-it-ir")
        try {
            compileToPrgFile(
                listOf(
                    stdlib.resolve("wolin/heap.kt"),
                    main,
                ),
                output,
                sdk,
                workDir,
            ) ?: error("wolinc failed to compile OwnRunTest")
            return ViceRunner().run(output, 0x0400, 0x041F, settleMillis)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `owner field access, method call, move through return, drop and free run on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            impl E { fun hit(n: ubyte): ubyte { this.hp -= n; return this.hp } }

            fun make(): own E { return heapNew<E> { v -> v.hp = 90 } }

            fun scoped(): ubyte {
                val e: own E = make()
                val a: ubyte = e.hp
                e.hit(5)
                return e.hp + a
            }

            fun main() {
                out[0] = scoped()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x77
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x77, bytes[4], "mem=$bytes")
        assertEquals(175, bytes[0], "e.hp (85) + a (90)")
        assertEquals(1, bytes[1], "drop count")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after drop")
    }

    @Test fun `borrow parameters mutate and read an owner, which drops once at scope exit`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(): own E { return heapNew<E> { v -> v.hp = 90 } }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun peek(addr: uword): ubyte { return 0 }
            fun peek(e: E^): ubyte { return e.hp }

            fun run(): ubyte {
                val e: own E = make()
                damage(e, 10)
                return peek(e)
            }

            fun main() {
                out[0] = run()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x77
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x77, bytes[4], "mem=$bytes")
        assertEquals(80, bytes[0], "damage subtracts 10 from 90")
        assertEquals(1, bytes[1], "drop count")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after drop")
    }

    @Test fun `an owner borrowed twice stays usable and then moves and drops once`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(): own E { return heapNew<E> { v -> v.hp = 90 } }
            fun peek(e: E^): ubyte { return e.hp }

            fun run(): ubyte {
                val a: own E = make()
                val x: ubyte = peek(a) + peek(a)
                val b: own E = a
                return x
            }

            fun main() {
                out[0] = run()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x88
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x88, bytes[4], "mem=$bytes")
        assertEquals(180, bytes[0], "two reads of hp")
        assertEquals(1, bytes[1], "the moved owner drops once")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after drop")
    }

    @Test fun `borrow parameters mutate struct fields and array elements`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() {} }

            fun bump(var v: ubyte^) { v += 1 }
            fun read(v: ubyte^): ubyte { return v }

            fun run(): ubyte {
                var s: E
                s.hp = 10
                bump(s.hp)
                var arr: ubyte[4] = [5, 0, 0, 0]
                bump(arr[0])
                return read(s.hp) + read(arr[0])
            }

            fun main() {
                out[0] = run()
                out[1] = 0x99
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(4).map { it.toInt() and 0xff }
        assertEquals(0x99, bytes[1], "mem=$bytes")
        assertEquals(17, bytes[0], "field 11 plus element 6")
    }

    @Test fun `impl method borrow parameter targets the borrowed storage, not the receiver`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400

            struct S { var n: ubyte }
            impl S { fun bump(var v: ubyte^) { v += 1 } }

            fun main() {
                var s: S
                s.n = 5
                s.bump(s.n)
                var x: ubyte = 20
                s.bump(x)
                out[0] = s.n
                out[1] = x
                out[2] = 0xAA
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(4).map { it.toInt() and 0xff }
        assertEquals(0xAA, bytes[2], "mem=$bytes")
        assertEquals(6, bytes[0], "the field increments in place")
        assertEquals(21, bytes[1], "the local increments in place, not the receiver")
    }

    @Test fun `impl method own parameter drops exactly once and does not crash the compiler`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            impl E { fun take(o: own E): ubyte { o.hp = 1; return o.hp } }

            fun run(): ubyte {
                val a: own E = heapNew<E> { v -> v.hp = 90 }
                val b: own E = heapNew<E> { v -> v.hp = 5 }
                return a.take(b)
            }

            fun main() {
                out[0] = run()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x99
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x99, bytes[4], "mem=$bytes")
        assertEquals(1, bytes[0], "take returns o.hp after setting it to 1")
        assertEquals(2, bytes[1], "b drops in take, a drops when run returns")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after both drops")
    }

    @Test fun `owner reassignment drops the old object before storing the new handle`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun run(): ubyte {
                var e: own E = heapNew<E> { v -> v.hp = 10 }
                e = heapNew<E> { v -> v.hp = 20 }
                return e.hp
            }

            fun main() {
                out[0] = run()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x5a
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x5a, bytes[4], "mem=$bytes")
        assertEquals(20, bytes[0], "the new object is stored")
        assertEquals(2, bytes[1], "old object drops on reassignment, new one at return")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after both drops")
    }

    @Test fun `break, continue, and non-local return drop owners on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(): own E { return heapNew<E> { v -> v.hp = 5 } }

            fun scan(): ubyte {
                var n: ubyte = 0
                for (i: ubyte in 0 until 4) {
                    val e: own E = make()
                    if (i == 1) continue
                    if (i == 2) break
                    n += e.hp
                }
                return n
            }

            inline fun useIt(body: () -> ubyte): ubyte { return body() }

            fun abort(): ubyte {
                val e: own E = make()
                return useIt { return e.hp }
            }

            fun main() {
                out[0] = scan()
                out[1] = drops
                val before: ubyte = drops
                out[2] = abort()
                out[3] = drops - before
                out[4] = heapBytesUsed().lo
                out[5] = heapBytesUsed().hi
                out[6] = 0x3c
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x3c, bytes[6], "mem=$bytes")
        assertEquals(5, bytes[0], "only i=0 adds before the continue and break")
        assertEquals(3, bytes[1], "i=0 body, i=1 continue, i=2 break")
        assertEquals(5, bytes[2], "non-local return moves e.hp")
        assertEquals(1, bytes[3], "one drop on the non-local return")
        assertEquals(0, bytes[4] or (bytes[5] shl 8), "heap bytes used after all drops")
    }

    @Test fun `break and continue in an inlined lambda drop owners on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(): own E { return heapNew<E> { v -> v.hp = 5 } }

            inline fun once(body: () -> unit) { body() }

            fun lambdaLoop(): ubyte {
                var n: ubyte = 0
                for (i: ubyte in 0 until 4) {
                    once {
                        val e: own E = make()
                        if (i == 1) continue
                        if (i == 2) break
                        n += e.hp
                    }
                }
                return n
            }

            fun main() {
                out[0] = lambdaLoop()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x8d
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x8d, bytes[4], "mem=$bytes")
        assertEquals(5, bytes[0], "only i=0 adds before the continue and break")
        assertEquals(3, bytes[1], "i=0 lambda fall-through, i=1 continue, i=2 break")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after all drops")
    }

    @Test fun `own parameter of an inlined lambda drops on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(): own E { return heapNew<E> { v -> v.hp = 9 } }

            inline fun takeOwn(f: (own E) -> ubyte): ubyte {
                return f(make())
            }

            fun run(): ubyte {
                return takeOwn { e -> e.hp }
            }

            fun runAbort(): ubyte {
                return takeOwn { e -> return e.hp }
            }

            fun main() {
                out[0] = run()
                out[1] = drops
                val before: ubyte = drops
                out[2] = runAbort()
                out[3] = drops - before
                out[4] = heapBytesUsed().lo
                out[5] = heapBytesUsed().hi
                out[6] = 0xc4
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0xc4, bytes[6], "mem=$bytes")
        assertEquals(9, bytes[0], "the lambda reads the owner argument's field")
        assertEquals(1, bytes[1], "the inlined lambda's own parameter drops")
        assertEquals(9, bytes[2], "non-local return still returns its value")
        assertEquals(1, bytes[3], "the lambda's own parameter drops before the non-local return")
        assertEquals(0, bytes[4] or (bytes[5] shl 8), "heap bytes used after all drops")
    }

    @Test fun `own parameter of an inlined higher-order fun drops on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(): own E { return heapNew<E> { v -> v.hp = 90 } }

            inline fun consume(o: own E, body: () -> ubyte): ubyte {
                o.hp = 7
                return body()
            }

            inline fun withOwn(o: own E, body: () -> ubyte): ubyte {
                return body()
            }

            fun viaFallthrough(): ubyte {
                val e: own E = make()
                return consume(e) { 7 }
            }

            fun viaNonLocalReturn(): ubyte {
                val e: own E = make()
                return withOwn(e) { return 11 }
            }

            fun main() {
                out[0] = viaFallthrough()
                out[1] = drops
                val before: ubyte = drops
                out[2] = viaNonLocalReturn()
                out[3] = drops - before
                out[4] = heapBytesUsed().lo
                out[5] = heapBytesUsed().hi
                out[6] = 0x6e
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x6e, bytes[6], "mem=$bytes")
        assertEquals(7, bytes[0], "consume returns the field it set")
        assertEquals(1, bytes[1], "the spliced own parameter drops")
        assertEquals(11, bytes[2], "non-local return still returns its value")
        assertEquals(1, bytes[3], "the spliced own parameter drops on non-local return")
        assertEquals(0, bytes[4] or (bytes[5] shl 8), "heap bytes used after all drops")
    }

    @Test fun `own result of an inlined lambda tail moves and drops once on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            inline fun take(body: () -> own E): own E { return body() }

            fun runTail(): ubyte {
                val a: own E = heapNew<E> { v -> v.hp = 42 }
                val b: own E = take { a }
                return b.hp
            }

            fun main() {
                out[0] = runTail()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x5e
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x5e, bytes[4], "mem=$bytes")
        assertEquals(42, bytes[0], "the moved owner is still readable through b")
        assertEquals(1, bytes[1], "moved-from a and b drop once in total")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after the drop")
    }

    @Test fun `terminating return arms in an inlined lambda own tail run on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            inline fun take(body: () -> own E): own E { return body() }

            fun choose(): own E {
                val a: own E = heapNew<E> { v -> v.hp = 7 }
                var c: ubyte = 0
                return take {
                    if (c == 0) { return a } else { return heapNew<E> { v -> v.hp = 8 } }
                }
            }

            fun runChoice(): ubyte {
                val b: own E = choose()
                return b.hp
            }

            fun main() {
                out[0] = runChoice()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x71
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x71, bytes[4], "mem=$bytes")
        assertEquals(7, bytes[0], "the then arm returns the chosen owner")
        assertEquals(1, bytes[1], "the returned owner drops once")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after the drop")
    }

    @Test fun `an owner declared in a defer body drops on every exit on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*
            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun onReturn(): ubyte {
                defer { val e: own E = heapNew<E> { v -> v.hp = 1 } }
                return 10
            }

            fun onBreak(): ubyte {
                var n: ubyte = 0
                for (i: ubyte in 0 until 4) {
                    defer { val e: own E = heapNew<E> { v -> v.hp = 2 } }
                    if (i == 1) break
                    n += 1
                }
                return n
            }

            fun onContinue(): ubyte {
                var n: ubyte = 0
                for (i: ubyte in 0 until 4) {
                    defer { val e: own E = heapNew<E> { v -> v.hp = 3 } }
                    if (i == 1) continue
                    n += 1
                }
                return n
            }

            fun onLabel(): ubyte {
                var n: ubyte = 0
                for (i: ubyte in 0 until 4) {
                    defer { val e: own E = heapNew<E> { v -> v.hp = 4 } }
                    if (i == 1) break@done
                    n += 1
                }
                done@
                return n
            }

            fun main() {
                out[0] = onReturn()
                out[1] = drops
                out[2] = onBreak()
                out[3] = drops
                out[4] = onContinue()
                out[5] = drops
                out[6] = onLabel()
                out[7] = drops
                out[8] = heapBytesUsed().lo
                out[9] = heapBytesUsed().hi
                out[10] = 0x5d
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(12).map { it.toInt() and 0xff }
        assertEquals(0x5d, bytes[10], "mem=$bytes")
        assertEquals(10, bytes[0], "onReturn returns normally")
        assertEquals(1, bytes[1], "the defer body owner drops on return")
        assertEquals(1, bytes[2], "onBreak stops after i=1")
        assertEquals(3, bytes[3], "fall-through plus break drops")
        assertEquals(3, bytes[4], "onContinue skips i=1")
        assertEquals(7, bytes[5], "fall-through plus continue drops")
        assertEquals(1, bytes[6], "onLabel breaks after i=1")
        assertEquals(9, bytes[7], "fall-through plus labelled break drops")
        assertEquals(0, bytes[8] or (bytes[9] shl 8), "heap empty after every defer body owner drops")
    }

    @Test fun `owner struct field replace, borrow, and move-out run on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            struct Holder { var child: own E }

            fun make(hp: ubyte): own E { return heapNew<E> { v -> v.hp = hp } }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }

            fun run(): ubyte {
                var h: Holder
                h.child = make(90)
                damage(h.child, 10)
                h.child = make(50)
                val c: own E = h.child
                return c.hp
            }

            fun main() {
                out[0] = run()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x6b
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x6b, bytes[4], "mem=$bytes")
        assertEquals(50, bytes[0], "moved-out child keeps the replacement value")
        assertEquals(2, bytes[1], "replaced child and moved-out child each drop once")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap empty after drops")
    }

    @Test fun `nested owning struct fields drop recursively on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            struct Inner { var e: own E }
            struct Outer { var inner: Inner; var child: own E }

            fun make(hp: ubyte): own E { return heapNew<E> { v -> v.hp = hp } }

            fun run() {
                var o: Outer
                o.inner.e = make(1)
                o.child = make(2)
            }

            fun main() {
                run()
                out[0] = drops
                out[1] = heapBytesUsed().lo
                out[2] = heapBytesUsed().hi
                out[3] = 0x7a
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x7a, bytes[3], "mem=$bytes")
        assertEquals(2, bytes[0], "both nested owners drop once")
        assertEquals(0, bytes[1] or (bytes[2] shl 8), "heap empty after nested drops")
    }

    @Test fun `local owner arrays and struct arrays run on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            struct Holder { var child: own E }

            fun make(hp: ubyte): own E { return heapNew<E> { v -> v.hp = hp } }

            fun ownerArray(): ubyte {
                var kids: own E[ubyte, 3] = [make(10), make(20)]
                kids[0] = make(30)
                val c: own E = kids[1]
                return kids[0].hp + c.hp
            }

            fun structArray(): ubyte {
                var hs: Holder[ubyte, 2] = [[make(5)], []]
                hs[1].child = make(6)
                return hs[0].child.hp + hs[1].child.hp
            }

            fun main() {
                out[0] = ownerArray()
                out[1] = drops
                out[2] = structArray()
                out[3] = drops
                out[4] = heapBytesUsed().lo
                out[5] = heapBytesUsed().hi
                out[6] = 0x3c
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(10).map { it.toInt() and 0xff }
        assertEquals(0x3c, bytes[6], "mem=$bytes")
        assertEquals(50, bytes[0], "owner array keeps replacement and moved-out values")
        assertEquals(3, bytes[1], "owner array drops replaced, moved-out, and remaining elements")
        assertEquals(11, bytes[2], "struct array reads both owner fields")
        assertEquals(5, bytes[3], "struct array drops both elements after the first three")
        assertEquals(0, bytes[4] or (bytes[5] shl 8), "heap empty after array drops")
    }

    @Test fun `heapNew owning struct zeroes omitted fields and drops nested owners on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0
            var holderDrops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            struct Holder { var child: own E }
            impl Holder : Drop { fun drop() { holderDrops++ } }

            fun make(hp: ubyte): own E { return heapNew<E> { v -> v.hp = hp } }

            fun run(): ubyte {
                val a: own Holder = heapNew<Holder> { v -> }
                val b: own Holder = heapNew<Holder> { v -> v.child = make(90) }
                return b.child.hp
            }

            fun main() {
                out[0] = run()
                out[1] = drops
                out[2] = holderDrops
                out[3] = heapBytesUsed().lo
                out[4] = heapBytesUsed().hi
                out[5] = 0x4e
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x4e, bytes[5], "mem=$bytes")
        assertEquals(90, bytes[0], "assigned child field reads back")
        assertEquals(1, bytes[1], "only the assigned child drops")
        assertEquals(2, bytes[2], "both heap holders run Holder.drop")
        assertEquals(0, bytes[3] or (bytes[4] shl 8), "heap empty after holder cleanup")
    }

    @Test fun `an OOM owner leaves scope harmlessly and the heap recovers`() {
        val mem = runProgram("""
            package app
            import wolin.*
            var arena: ubyte[16]
            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct Big { var raw: ubyte[64] }
            impl Big : Drop { fun drop() { drops++ } }

            fun tinyArena(): ubyte {
                val base: uword = addrOf(arena)
                heapInitRange(base, base + 16)
                val e: own Big = heapNew<Big> { v -> v.raw[0] = 0x5a }
                return 1
            }

            fun normal(): ubyte {
                heapInit()
                val e: own Big = heapNew<Big> { v -> v.raw[0] = 0x66 }
                return e.raw[0]
            }

            fun main() {
                out[0] = tinyArena()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = normal()
                out[5] = drops
                out[6] = heapBytesUsed().lo
                out[7] = heapBytesUsed().hi
                out[8] = 0x3f
                while (true) {}
            }
        """)

        val bytes = mem.take(10).map { it.toInt() and 0xff }
        assertEquals(0x3f, bytes[8], "mem=$bytes")
        assertEquals(1, bytes[0], "the OOM owner's scope returns normally")
        assertEquals(0, bytes[1], "an OOM owner has no object to drop")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "the tiny arena has no used bytes")
        assertEquals(0x66, bytes[4], "a normal allocation after heapInit works")
        assertEquals(1, bytes[5], "the normal owner drops once")
        assertEquals(0, bytes[6] or (bytes[7] shl 8), "the normal heap is empty after the drop")
    }

    @Test fun `heapTryNew returns null on OOM without running the body and recovers on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var arena: ubyte[16]
            var out: ubyte[16]^0x0400
            var drops: ubyte = 0
            var bodyRuns: ubyte = 0

            struct Big { var raw: ubyte[64] }
            impl Big : Drop { fun drop() { drops++ } }

            fun tinyTry(): ubyte {
                val base: uword = addrOf(arena)
                heapInitRange(base, base + 16)
                val e: own Big? = heapTryNew<Big> { v ->
                    bodyRuns++
                    v.raw[0] = 0x5a
                }
                if (e == null) { return 1 }
                return 0
            }

            fun normalTry(): ubyte {
                heapInit()
                val e: own Big? = heapTryNew<Big> { v -> v.raw[0] = 0x66 }
                if (e == null) { return 0 }
                return e.raw[0]
            }

            fun main() {
                out[0] = tinyTry()
                out[1] = bodyRuns
                out[2] = drops
                out[3] = heapBytesUsed().lo
                out[4] = heapBytesUsed().hi
                out[5] = normalTry()
                out[6] = drops
                out[7] = heapBytesUsed().lo
                out[8] = heapBytesUsed().hi
                out[9] = 0x51
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(12).map { it.toInt() and 0xff }
        assertEquals(0x51, bytes[9], "mem=$bytes")
        assertEquals(1, bytes[0], "heapTryNew reports null on OOM")
        assertEquals(0, bytes[1], "the lambda body is skipped on OOM")
        assertEquals(0, bytes[2], "a null owner has nothing to drop")
        assertEquals(0, bytes[3] or (bytes[4] shl 8), "tiny arena has no used bytes")
        assertEquals(0x66, bytes[5], "normal heapTryNew returns the assigned value")
        assertEquals(1, bytes[6], "the successful nullable owner drops once")
        assertEquals(0, bytes[7] or (bytes[8] shl 8), "the normal heap is empty after the drop")
    }

    @Test fun `nullable locals recover from OOM, narrow, move, and clear on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(hp: ubyte): own E { return heapNew<E> { v -> v.hp = hp } }

            fun recover(): ubyte {
                val e: own E? = heapTryNew<E> { v -> v.hp = 40 }
                if (e == null) { return 0 }
                e.hp -= 10
                val c: own E = e
                return c.hp
            }

            fun clearAfterAssign(): ubyte {
                var e: own E? = null
                e = make(70)
                e = null
                return 0
            }

            fun main() {
                out[0] = recover()
                out[1] = drops
                out[2] = clearAfterAssign()
                out[3] = drops
                out[4] = heapBytesUsed().lo
                out[5] = heapBytesUsed().hi
                out[6] = 0x2d
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x2d, bytes[6], "mem=$bytes")
        assertEquals(30, bytes[0], "narrowed nullable mutation and move work")
        assertEquals(1, bytes[1], "the moved-out owner drops once")
        assertEquals(0, bytes[2], "clearAfterAssign returns")
        assertEquals(2, bytes[3], "assigning null drops the old object")
        assertEquals(0, bytes[4] or (bytes[5] shl 8), "heap is empty after nullable cleanup")
    }

    @Test fun `nullable parameters returns and delegating moves run on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(hp: ubyte): own E { return heapNew<E> { v -> v.hp = hp } }

            fun take(e: own E?): ubyte {
                if (e == null) { return 0 }
                return e.hp
            }

            fun giveNull(): own E? { return null }
            fun giveOwn(): own E? { return make(60) }

            fun moveIt(): ubyte {
                val a: own E? = make(50)
                val b: own E? = a
                return take(b)
            }

            fun main() {
                out[0] = take(null)
                out[1] = drops
                val n: own E? = giveNull()
                out[2] = drops
                out[3] = take(giveOwn())
                out[4] = drops
                out[5] = moveIt()
                out[6] = drops
                out[7] = heapBytesUsed().lo
                out[8] = heapBytesUsed().hi
                out[9] = 0x69
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(12).map { it.toInt() and 0xff }
        assertEquals(0x69, bytes[9], "mem=$bytes")
        assertEquals(0, bytes[0], "null parameter returns zero")
        assertEquals(0, bytes[1], "null parameter has no drop")
        assertEquals(0, bytes[2], "null return has no drop")
        assertEquals(60, bytes[3], "non-null nullable return works")
        assertEquals(1, bytes[4], "parameter owner drops after the call")
        assertEquals(50, bytes[5], "delegating nullable move keeps the value")
        assertEquals(2, bytes[6], "moved nullable owner drops once")
        assertEquals(0, bytes[7] or (bytes[8] shl 8), "heap is empty after nullable calls")
    }
}
