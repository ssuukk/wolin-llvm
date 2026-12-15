package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** End-to-end `reuOwn T` / `reuOwn T?` behavior on 6502 with a REU. */
class ReuOwnRunTest {

    private fun runReuProgram(
        source: String,
        reuArgs: List<String> = listOf("-reu", "-reusize", "512"),
        settleMillis: Long = 10_000L,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-reuown-it")
        val main = dir.resolve("main.kt")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-reuown-it-ir")
        try {
            compileToPrgFile(
                listOf(
                    stdlib.resolve("c64/reu.kt"),
                    stdlib.resolve("wolin/heap.kt"),
                    stdlib.resolve("wolin/reu_heap.kt"),
                    main,
                ),
                output,
                sdk,
                workDir,
            ) ?: error("wolinc failed to compile ReuOwnRunTest")
            return ViceRunner().run(output, 0x0400, 0x041F, settleMillis, reuArgs)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `reuOwn allocates mutates borrows and drops on REU`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            impl E { fun hit(n: ubyte): ubyte { this.hp -= n; return this.hp } }

            fun make(): reuOwn E { return reuNew<E> { v -> v.hp = 90 } }
            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun hpOf(e: E^): ubyte { return e.hp }

            fun exercise(): ubyte {
                val e: reuOwn E = make()
                val a: ubyte = e.hp
                e.hp = 80
                val b: ubyte = e.hit(5)
                damage(e, 5)
                val c: ubyte = hpOf(e)
                out[0] = a
                out[1] = b
                out[2] = c
                out[3] = drops
                return 1
            }

            fun main() {
                if (!reuHeapInit()) {
                    out[0] = 0xee
                    while (true) {}
                }
                heapInit()
                val base: udword = reuFreeBlocks()
                out[4] = exercise()
                out[5] = drops
                val after: udword = reuFreeBlocks()
                out[7] = if (after == base) 1 else 0
                out[8] = 0x11
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(12).map { it.toInt() and 0xff }
        assertEquals(0x11, bytes[8], "mem=$bytes")
        assertEquals(90, bytes[0], "initial field read")
        assertEquals(75, bytes[1], "method mutation")
        assertEquals(70, bytes[2], "borrow mutation and read")
        assertEquals(0, bytes[3], "no drop while the owner is live")
        assertEquals(1, bytes[4], "exercise returns")
        assertEquals(1, bytes[5], "owner drops once at scope exit")
        assertEquals(1, bytes[7], "REU free blocks restored after drop")
    }

    @Test fun `reuOwn writes persist through cache eviction`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0
            var handles: udword[12]

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun exercise(): ubyte {
                var keep: reuOwn E = reuNew<E> { v -> v.hp = 1 }
                keep.hp = 77
                for (i: ubyte in 0 until 12) {
                    handles[i] = reuAllocInit<E> { v -> v.hp = i }
                }
                val value: ubyte = keep.hp
                for (i: ubyte in 0 until 12) {
                    reuFree(handles[i])
                }
                return value
            }

            fun main() {
                if (!reuHeapInit()) {
                    out[0] = 0xee
                    while (true) {}
                }
                heapInit()
                val base: udword = reuFreeBlocks()
                out[0] = exercise()
                out[1] = drops
                val after: udword = reuFreeBlocks()
                out[2] = if (after == base) 1 else 0
                out[3] = 0x22
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(6).map { it.toInt() and 0xff }
        assertEquals(0x22, bytes[3], "mem=$bytes")
        assertEquals(77, bytes[0], "dirty field write survives eviction and re-pin")
        assertEquals(1, bytes[1], "owner drops once")
        assertEquals(1, bytes[2], "REU free blocks restored")
    }

    @Test fun `reuTryNew returns null on exhausted REU and nullable owners flow on 6502`() {
        val mem = runReuProgram(
            """
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0
            var bodyRuns: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun tryNull(): ubyte {
                val e: reuOwn E? = reuTryNew<E> { v ->
                    bodyRuns++
                    v.hp = 1
                }
                if (e == null) { return 1 }
                return 0
            }

            fun make(hp: ubyte): reuOwn E { return reuNew<E> { v -> v.hp = hp } }
            fun take(e: reuOwn E?): ubyte {
                if (e == null) { return 0 }
                return e.hp
            }
            fun giveNull(): reuOwn E? { return null }
            fun giveOwn(): reuOwn E? { return make(60) }

            fun main() {
                if (!reuHeapInit()) {
                    out[0] = 0xee
                    while (true) {}
                }
                heapInit()
                val base: udword = reuFreeBlocks()
                val h1: udword = reuAlloc(65535)
                val h2: udword = reuAlloc(65024)
                out[0] = tryNull()
                out[1] = bodyRuns
                out[2] = drops
                val exhausted: udword = reuFreeBlocks()
                out[3] = if (exhausted == 0.toUdword()) 1 else 0
                reuFree(h1)
                reuFree(h2)
                out[4] = take(null)
                out[5] = take(giveOwn())
                out[6] = drops
                val n: reuOwn E? = giveNull()
                out[7] = drops
                var a: reuOwn E? = reuTryNew<E> { v -> v.hp = 30 }
                val b: reuOwn E? = a
                out[8] = take(b)
                out[9] = drops
                var c: reuOwn E? = make(42)
                c = null
                out[10] = drops
                val after: udword = reuFreeBlocks()
                out[11] = if (after == base) 1 else 0
                out[12] = 0x33
                while (true) {}
            }
            """.trimIndent(),
            reuArgs = listOf("-reu", "-reusize", "128"),
        )

        val bytes = mem.take(14).map { it.toInt() and 0xff }
        assertEquals(0x33, bytes[12], "mem=$bytes")
        assertEquals(1, bytes[0], "reuTryNew reports null on OOM")
        assertEquals(0, bytes[1], "body is skipped on OOM")
        assertEquals(0, bytes[2], "no drop for a null owner")
        assertEquals(1, bytes[3], "REU is fully exhausted")
        assertEquals(0, bytes[4], "null parameter returns zero")
        assertEquals(60, bytes[5], "non-null nullable return works")
        assertEquals(1, bytes[6], "parameter owner drops after the call")
        assertEquals(1, bytes[7], "null return has no drop")
        assertEquals(30, bytes[8], "delegating nullable move keeps the value")
        assertEquals(2, bytes[9], "moved nullable owner drops once")
        assertEquals(3, bytes[10], "assigning null drops the old object")
        assertEquals(1, bytes[11], "all REU blocks restored")
    }

    @Test fun `reuOwn nullable parameters returns and moves run on 6502`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }

            fun make(hp: ubyte): reuOwn E { return reuNew<E> { v -> v.hp = hp } }
            fun take(e: reuOwn E?): ubyte {
                if (e == null) { return 0 }
                return e.hp
            }
            fun giveNull(): reuOwn E? { return null }
            fun giveOwn(): reuOwn E? { return make(60) }
            fun moveNullable(): ubyte {
                val a: reuOwn E? = make(50)
                val b: reuOwn E? = a
                return take(b)
            }

            fun main() {
                if (!reuHeapInit()) {
                    out[0] = 0xee
                    while (true) {}
                }
                heapInit()
                val base: udword = reuFreeBlocks()
                out[0] = take(null)
                out[1] = drops
                val n: reuOwn E? = giveNull()
                out[2] = drops
                out[3] = take(giveOwn())
                out[4] = drops
                out[5] = moveNullable()
                out[6] = drops
                val after: udword = reuFreeBlocks()
                out[7] = if (after == base) 1 else 0
                out[8] = 0x44
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(10).map { it.toInt() and 0xff }
        assertEquals(0x44, bytes[8], "mem=$bytes")
        assertEquals(0, bytes[0], "null parameter returns zero")
        assertEquals(0, bytes[1], "null parameter has no drop")
        assertEquals(0, bytes[2], "null return has no drop")
        assertEquals(60, bytes[3], "non-null nullable return works")
        assertEquals(1, bytes[4], "parameter owner drops")
        assertEquals(50, bytes[5], "delegating nullable move works")
        assertEquals(2, bytes[6], "moved nullable owner drops once")
        assertEquals(1, bytes[7], "REU free blocks restored")
    }

    @Test fun `reuOwn containing C64 own fields drops nested owner while pinned`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var outerDrops: ubyte = 0
            var childDrops: ubyte = 0

            struct Child { var n: ubyte }
            impl Child : Drop { fun drop() { childDrops++ } }
            struct Outer { var child: own Child }
            impl Outer : Drop { fun drop() { outerDrops++ } }

            fun makeOuter(): reuOwn Outer {
                return reuNew<Outer> { v ->
                    v.child = heapNew<Child> { c -> c.n = 5 }
                }
            }

            fun exercise(): ubyte {
                val o: reuOwn Outer = makeOuter()
                return 1
            }

            fun main() {
                if (!reuHeapInit()) {
                    out[0] = 0xee
                    while (true) {}
                }
                heapInit()
                val base: udword = reuFreeBlocks()
                out[0] = exercise()
                out[1] = outerDrops
                out[2] = childDrops
                val used: uword = heapBytesUsed()
                out[3] = used.lo
                out[4] = used.hi
                val after: udword = reuFreeBlocks()
                out[5] = if (after == base) 1 else 0
                out[6] = 0x55
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x55, bytes[6], "mem=$bytes")
        assertEquals(1, bytes[0], "exercise returns")
        assertEquals(1, bytes[1], "outer REU owner drops once")
        assertEquals(1, bytes[2], "contained C64 owner drops once")
        assertEquals(0, bytes[3] or (bytes[4] shl 8), "C64 heap empty after nested drop")
        assertEquals(1, bytes[5], "REU free blocks restored")
    }
}
