package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** `Rc<T>` on the 6502: shared handles retain/release and drop once when the last reference dies. */
class RcRunTest {

    private fun runProgram(source: String, settleMillis: Long = 5_000L): ByteArray {
        val dir = Files.createTempDirectory("wolinc-rc-it")
        val main = dir.resolve("main.kt")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-rc-it-ir")
        try {
            compileToPrgFile(
                listOf(
                    stdlib.resolve("wolin/heap.kt"),
                    main,
                ),
                output,
                sdk,
                workDir,
            ) ?: error("wolinc failed to compile RcRunTest")
            return ViceRunner().run(output, 0x0400, 0x041F, settleMillis)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `shared Rc handles retain and release once with heap clean`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var id: ubyte; var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            impl E { fun hit(n: ubyte): ubyte { this.hp -= n; return this.hp } }

            fun make(id: ubyte, hp: ubyte): Rc<E> {
                return rcNew<E> { v ->
                    v.id = id
                    v.hp = hp
                }
            }

            fun damage(var e: E^, n: ubyte) { e.hp -= n }
            fun hpOf(e: E^): ubyte { return e.hp }
            fun take(e: Rc<E>): ubyte { val x: Rc<E> = e; return x.hp }
            fun pass(e: Rc<E>): Rc<E> { return e }

            fun shareDemo(): ubyte {
                val a: Rc<E> = make(7, 90)
                val b: Rc<E> = a
                val c: Rc<E> = b
                a.hp -= 10
                b.hit(5)
                damage(c, 5)
                val viaParam: ubyte = take(a)
                val returned: Rc<E> = pass(a)
                return hpOf(returned) + viaParam
            }

            fun main() {
                heapInit()
                out[0] = shareDemo()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = 0x77
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(8).map { it.toInt() and 0xff }
        assertEquals(0x77, bytes[4], "mem=$bytes")
        assertEquals(140, bytes[0], "hp 70 through two copies")
        assertEquals(1, bytes[1], "last release drops once")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap bytes used after drop")
    }

    @Test fun `Rc fields and local arrays share copies and release each slot`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var out: ubyte[16]^0x0400
            var drops: ubyte = 0

            struct E { var id: ubyte; var hp: ubyte }
            impl E : Drop { fun drop() { drops++ } }
            struct Holder { var child: Rc<E>; var kids: Rc<E>[ubyte, 2] }

            fun make(id: ubyte, hp: ubyte): Rc<E> {
                return rcNew<E> { v -> v.id = id; v.hp = hp }
            }
            fun hpOf(e: E^): ubyte { return e.hp }

            fun fieldDemo(): ubyte {
                val a: Rc<E> = make(1, 60)
                val b: Rc<E> = make(2, 20)
                var h: Holder
                h.child = a
                h.child = b
                a.hp = 55
                h.kids[0] = a
                h.kids[1] = b
                val x: ubyte = hpOf(h.child)
                val y: ubyte = hpOf(h.kids[0])
                return x + y + a.hp
            }

            fun arrayDemo(): ubyte {
                val a: Rc<E> = make(3, 30)
                var arr: Rc<E>[ubyte, 2] = [a, a]
                arr[0] = make(4, 40)
                arr[1] = a
                return hpOf(arr[0]) + hpOf(arr[1])
            }

            fun main() {
                heapInit()
                out[0] = fieldDemo()
                out[1] = drops
                out[2] = heapBytesUsed().lo
                out[3] = heapBytesUsed().hi
                out[4] = arrayDemo()
                out[5] = drops
                out[6] = heapBytesUsed().lo
                out[7] = heapBytesUsed().hi
                out[8] = 0x88
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(12).map { it.toInt() and 0xff }
        assertEquals(0x88, bytes[8], "mem=$bytes")
        assertEquals(130, bytes[0], "child b 20 + array shared a 55 + live a 55")
        assertEquals(2, bytes[1], "two objects dropped after fieldDemo")
        assertEquals(0, bytes[2] or (bytes[3] shl 8), "heap clean after fieldDemo")
        assertEquals(70, bytes[4], "fresh element 40 + shared a 30")
        assertEquals(4, bytes[5], "one more object dropped after arrayDemo")
        assertEquals(0, bytes[6] or (bytes[7] shl 8), "heap clean after arrayDemo")
    }

    @Test fun `rcTryNew handles OOM nullable narrowing and nested own drop`() {
        val mem = runProgram("""
            package app
            import wolin.*

            var arena: ubyte[16]
            var out: ubyte[16]^0x0400
            var bigDrops: ubyte = 0
            var bodyRuns: ubyte = 0
            var outerDrops: ubyte = 0
            var childDrops: ubyte = 0

            struct Big { var raw: ubyte[64] }
            impl Big : Drop { fun drop() { bigDrops++ } }

            struct Child { var n: ubyte }
            impl Child : Drop { fun drop() { childDrops++ } }
            struct Outer { var child: own Child }
            impl Outer : Drop { fun drop() { outerDrops++ } }

            fun tinyTry(): ubyte {
                val base: uword = addrOf(arena)
                heapInitRange(base, base + 16)
                val e: Rc<Big>? = rcTryNew<Big> { v ->
                    bodyRuns++
                    v.raw[0] = 0x5a
                }
                if (e == null) { return 1 }
                return 0
            }

            fun normalTry(): ubyte {
                heapInit()
                var e: Rc<Big>? = rcTryNew<Big> { v -> v.raw[0] = 0x66 }
                if (e == null) { return 0 }
                val first: Rc<Big> = e
                val sample: ubyte = first.raw[0]
                e = null
                return sample
            }

            fun makeOuter(): Rc<Outer> {
                return rcNew<Outer> { v ->
                    v.child = heapNew<Child> { c -> c.n = 5 }
                }
            }

            fun outerDemo(): ubyte {
                val o: Rc<Outer> = makeOuter()
                val p: Rc<Outer> = o
                return p.child.n
            }

            fun main() {
                out[0] = tinyTry()
                out[1] = bodyRuns
                out[2] = bigDrops
                out[3] = heapBytesUsed().lo
                out[4] = heapBytesUsed().hi
                out[5] = normalTry()
                out[6] = bigDrops
                out[7] = outerDemo()
                out[8] = outerDrops
                out[9] = childDrops
                out[10] = heapBytesUsed().lo
                out[11] = heapBytesUsed().hi
                out[12] = 0x99
                while (true) {}
            }
        """.trimIndent())

        val bytes = mem.take(16).map { it.toInt() and 0xff }
        assertEquals(0x99, bytes[12], "mem=$bytes")
        assertEquals(1, bytes[0], "rcTryNew reports null on OOM")
        assertEquals(0, bytes[1], "lambda body is skipped on OOM")
        assertEquals(0, bytes[2], "null Rc does not drop")
        assertEquals(0, bytes[3] or (bytes[4] shl 8), "tiny arena has no used bytes")
        assertEquals(0x66, bytes[5], "normal rcTryNew value")
        assertEquals(1, bytes[6], "clearing the last handle drops once")
        assertEquals(5, bytes[7], "nested own child is live through Rc")
        assertEquals(1, bytes[8], "outer Rc drop once")
        assertEquals(1, bytes[9], "nested own child drop once")
        assertEquals(0, bytes[10] or (bytes[11] shl 8), "heap clean after nested drop")
    }
}
