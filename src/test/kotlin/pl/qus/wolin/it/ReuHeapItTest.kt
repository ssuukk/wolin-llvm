package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class ReuHeapItTest {

    private fun runReuProgram(
        source: String,
        reuArgs: List<String> = listOf("-reu", "-reusize", "512"),
        settleMillis: Long = 5_000L,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-reu-it")
        val main = dir.resolve("main.wtk")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-reu-it-ir")
        try {
            val linked = compileToPrgFile(
                listOf(
                    stdlib.resolve("c64/reu.wtk"),
                    stdlib.resolve("wolin/reu_heap.wtk"),
                    main,
                ),
                output,
                sdk,
                workDir,
            ) ?: error("wolinc failed to compile REU heap test")
            return ViceRunner().run(output, 0x0400, 0x041F, settleMillis, reuArgs)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `reuHeapInit probes 512KB and 128KB REUs and rejects when absent`() {
        val probeProg = """
            package app
            import wolin.*

            var out: ubyte[16]^0x0400

            fun main() {
                val ok: bool = reuHeapInit()
                out[0] = if (ok) 1 else 0
                val banks: uword = reuTotalBanks()
                out[1] = banks.lo
                out[2] = banks.hi
                val free: udword = reuFreeBlocks()
                out[3] = free.lo.lo
                out[4] = free.lo.hi
                out[5] = 0x99
                while (true) {}
            }
        """.trimIndent()

        // 512 KiB REU -> 8 banks, 2048 blocks, 2 reserved (block 0 + 1 BAM page) -> 2046 free
        val mem512 = runReuProgram(probeProg, listOf("-reu", "-reusize", "512"))
        assertEquals(0x99, mem512[5].toInt() and 0xff)
        assertEquals(1, mem512[0].toInt() and 0xff)
        assertEquals(8, mem512[1].toInt() and 0xff)
        assertEquals(0, mem512[2].toInt() and 0xff)
        assertEquals(2046 and 0xff, mem512[3].toInt() and 0xff)
        assertEquals((2046 shr 8) and 0xff, mem512[4].toInt() and 0xff)

        // 128 KiB REU -> 2 banks, 512 blocks, 2 reserved -> 510 free
        val mem128 = runReuProgram(probeProg, listOf("-reu", "-reusize", "128"))
        assertEquals(0x99, mem128[5].toInt() and 0xff)
        assertEquals(1, mem128[0].toInt() and 0xff)
        assertEquals(2, mem128[1].toInt() and 0xff)
        assertEquals(510 and 0xff, mem128[3].toInt() and 0xff)
        assertEquals((510 shr 8) and 0xff, mem128[4].toInt() and 0xff)

        // No REU attached -> reuHeapInit() returns false
        val memNone = runReuProgram(probeProg, emptyList())
        assertEquals(0x99, memNone[5].toInt() and 0xff)
        assertEquals(0, memNone[0].toInt() and 0xff)
        assertEquals(0, memNone[1].toInt() and 0xff)
    }

    @Test fun `reuWrite and reuRead persist structs across cache evictions and free coalesces BAM`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            struct Enemy {
                var id: ubyte
                var x: uword
                var hp: ubyte
            }

            var out: ubyte[32]^0x0400
            var handles: udword[12]

            fun main() {
                if (!reuHeapInit()) {
                    out[0] = 0xee
                    while (true) {}
                }
                val startFree: udword = reuFreeBlocks()

                // Allocate 12 Enemy structs (> 8 cache slots -> forces cache evictions and dirty writebacks!)
                for (i: ubyte in 0 until 12) {
                    handles[i] = reuAlloc(sizeOf<Enemy>())
                    reuWrite<Enemy>(handles[i]) { e ->
                        e.id = i + 10
                        e.x = (i.toUword() * 100) + 7
                        e.hp = 50 - i
                    }
                }

                // Read all 12 back (forces re-swapIn from REU)
                var ok: ubyte = 1
                for (i: ubyte in 0 until 12) {
                    reuRead<Enemy>(handles[i]) { e ->
                        if (e.id != i + 10) ok = 0
                        if (e.x != (i.toUword() * 100) + 7) ok = 0
                        if (e.hp != 50 - i) ok = 0
                    }
                }
                out[0] = ok
                out[1] = (startFree - reuFreeBlocks()).toUbyte()

                // Free middle blocks and allocate a contiguous 3-block (600 byte) buffer
                reuFree(handles[3])
                reuFree(handles[4])
                reuFree(handles[5])
                val big: udword = reuAlloc(600)
                out[2] = if (big != REU_NULL) 1 else 0
                out[3] = big.lo.lo // should reuse block at handles[3]

                reuWrite<ubyte[uword, 600]>(big) { buf ->
                    buf[0] = 0x11
                    buf[599] = 0x77
                }
                // Thrash cache with another handle so `big` evicts and reloads
                reuWrite<Enemy>(handles[0]) { e -> e.hp = 99 }
                reuRead<ubyte[uword, 600]>(big) { buf ->
                    out[4] = buf[0]
                    out[5] = buf[599]
                }

                // Free all and verify BAM returns to full free count
                reuFree(big)
                for (i: ubyte in 0 until 12) {
                    if (i != 3 && i != 4 && i != 5) {
                        reuFree(handles[i])
                    }
                }
                out[6] = if (reuFreeBlocks() == startFree) 1 else 0
                out[7] = 0xa5
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0xa5, mem[7].toInt() and 0xff)
        assertEquals(1, mem[0].toInt() and 0xff, "Data mismatch after cache eviction/reload")
        assertEquals(12, mem[1].toInt() and 0xff, "Expected 12 blocks allocated")
        assertEquals(1, mem[2].toInt() and 0xff, "3-block contiguous alloc after coalescing free failed")
        assertEquals(5, mem[3].toInt() and 0xff, "Expected big alloc to reuse freed run starting at block 5")
        assertEquals(0x11, mem[4].toInt() and 0xff)
        assertEquals(0x77, mem[5].toInt() and 0xff)
        assertEquals(1, mem[6].toInt() and 0xff, "Free block count did not return to startFree")
    }

    @Test fun `early return, break, continue, and nested borrows unpin slots cleanly`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            struct Item { var tag: ubyte; var qty: uword }
            var out: ubyte[16]^0x0400

            fun earlyExit(h1: udword, h2: udword): ubyte {
                reuRead<Item>(h1) { a ->
                    reuWrite<Item>(h2) { b ->
                        b.qty = a.qty + 5
                        if (a.tag == 42) {
                            return b.qty.toUbyte()
                        }
                    }
                }
                return 0
            }

            fun main() {
                reuHeapInit()
                val h1: udword = reuAlloc(sizeOf<Item>())
                val h2: udword = reuAlloc(sizeOf<Item>())
                reuWrite<Item>(h1) { a -> a.tag = 42; a.qty = 100 }

                val res: ubyte = earlyExit(h1, h2)
                out[0] = res

                // Loop with break/continue inside reuWrite
                for (i: ubyte in 0 until 10) {
                    reuWrite<Item>(h2) { b ->
                        if (i < 3) continue
                        b.tag = i
                        if (i == 6) break
                    }
                }
                reuRead<Item>(h2) { b ->
                    out[1] = b.tag
                    out[2] = b.qty.toUbyte()
                }

                // Both handles must be unpinned now so reuFree succeeds!
                out[3] = if (reuFree(h1)) 1 else 0
                out[4] = if (reuFree(h2)) 1 else 0

                // Null handle borrow returns false safely without touching $0000
                val nullOk: bool = reuWrite<Item>(REU_NULL) { x -> x.tag = 1 }
                out[5] = if (nullOk) 1 else 0
                out[6] = 0x5a
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0x5a, mem[6].toInt() and 0xff)
        assertEquals(105, mem[0].toInt() and 0xff)
        assertEquals(6, mem[1].toInt() and 0xff)
        assertEquals(105, mem[2].toInt() and 0xff)
        assertEquals(1, mem[3].toInt() and 0xff, "h1 remained pinned after early return!")
        assertEquals(1, mem[4].toInt() and 0xff, "h2 remained pinned after early return/break/continue!")
        assertEquals(0, mem[5].toInt() and 0xff, "null borrow should return false")
    }

    @Test fun `flush while a write view is pinned keeps later mutations dirty`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            struct E { var a: ubyte; var b: ubyte }
            var out: ubyte[16]^0x0400
            var spare: udword[10]

            fun thrash() {
                for (i: ubyte in 0 until 10) {
                    spare[i] = reuAlloc(sizeOf<E>())
                    reuWrite<E>(spare[i]) { q -> q.a = 99; q.b = 98 }
                }
            }

            fun releaseSpare() {
                for (i: ubyte in 0 until 10) {
                    reuFree(spare[i])
                }
            }

            fun main() {
                if (!reuHeapInit()) { out[0] = 0xee; while (true) {} }

                // reuFlush inside a live write borrow, then mutate again.
                val h1: udword = reuAlloc(sizeOf<E>())
                reuWrite<E>(h1) { e ->
                    e.a = 1
                    e.b = 2
                    reuFlush(h1)
                    e.b = 3
                }
                thrash()
                reuRead<E>(h1) { e -> out[0] = e.b }
                releaseSpare()

                // reuFlushAll inside a live write borrow, then mutate again.
                val h2: udword = reuAlloc(sizeOf<E>())
                reuWrite<E>(h2) { e ->
                    e.a = 4
                    e.b = 5
                    reuFlushAll()
                    e.b = 6
                }
                thrash()
                reuRead<E>(h2) { e -> out[1] = e.b }

                out[7] = 0xa5
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0xa5, mem[7].toInt() and 0xff)
        assertEquals(3, mem[0].toInt() and 0xff, "mutation after reuFlush was lost on eviction")
        assertEquals(6, mem[1].toInt() and 0xff, "mutation after reuFlushAll was lost on eviction")
    }

    @Test fun `closure-based REU helpers reuAllocFor, reuAllocInit, reuForEach, reuForEachWrite, and reuWithTemp work on 6502`() {
        val mem = runReuProgram("""
            package app
            import wolin.*

            struct Stat { var id: ubyte; var hp: ubyte }
            var out: ubyte[16]^0x0400
            var handles: udword[4]

            fun main() {
                reuHeapInit()
                val startFree: udword = reuFreeBlocks()

                for (i: ubyte in 0 until 3) {
                    val baseHp: ubyte = (i + 1) * 10
                    handles[i] = reuAllocInit<Stat> { s ->
                        s.id = i + 1
                        s.hp = baseHp
                    }
                }
                handles[3] = reuAllocFor<Stat>()
                reuWrite<Stat>(handles[3]) { s -> s.id = 4; s.hp = 40 }

                val visitedW: ubyte = reuForEachWrite<Stat>(handles, 4) { idx, s ->
                    s.hp += idx
                }
                var totalHp: uword = 0
                val visitedR: ubyte = reuForEach<Stat>(handles, 4) { _, s ->
                    totalHp += s.hp.toUword()
                }
                out[0] = visitedW
                out[1] = visitedR
                out[2] = totalHp.lo // (10+0)+(20+1)+(30+2)+(40+3) = 106
                out[3] = totalHp.hi

                var tempRead: ubyte = 0
                val tempOk: bool = reuWithTemp<Stat> { t ->
                    t.id = 77
                    t.hp = 88
                    tempRead = t.id + t.hp
                }
                out[4] = if (tempOk) 1 else 0
                out[5] = tempRead // 165

                for (i: ubyte in 0 until 4) {
                    reuFree(handles[i])
                }
                // Both handles AND reuWithTemp must have freed all blocks
                out[6] = if (reuFreeBlocks() == startFree) 1 else 0
                out[7] = 0x7e
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0x7e, mem[7].toInt() and 0xff)
        assertEquals(4, mem[0].toInt() and 0xff)
        assertEquals(4, mem[1].toInt() and 0xff)
        assertEquals(106, mem[2].toInt() and 0xff)
        assertEquals(0, mem[3].toInt() and 0xff)
        assertEquals(1, mem[4].toInt() and 0xff)
        assertEquals(165, mem[5].toInt() and 0xff)
        assertEquals(1, mem[6].toInt() and 0xff, "Expected reuWithTemp and reuFree to restore startFree")
    }
}
