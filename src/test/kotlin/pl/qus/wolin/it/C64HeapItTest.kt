package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class C64HeapItTest {

    private fun runHeapProgram(source: String, settleMillis: Long = 3_000L): ByteArray {
        val dir = Files.createTempDirectory("wolinc-c64-heap-it")
        val main = dir.resolve("main.wtk")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-c64-heap-it-ir")
        try {
            compileToPrgFile(
                listOf(
                    stdlib.resolve("wolin/heap.wtk"),
                    main,
                ),
                output,
                sdk,
                workDir,
            ) ?: error("wolinc failed to compile C64 heap test")
            return ViceRunner().run(output, 0x0400, 0x041F, settleMillis)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `heapInit, alloc, free coalescing, OOM, and generic heapAlloc with heapWrite or heapRead work on 6502`() {
        val mem = runHeapProgram("""
            package app
            import wolin.*

            struct Node { var tag: ubyte; var next: uword; var payload: udword }
            var out: ubyte[32]^0x0400

            noinline fun testBasic() {
                val ok: bool = heapInit()
                out[0] = if (ok) 1 else 0
                val initialFree: uword = heapBytesFree()
                out[1] = if (initialFree > 10000) 1 else 0
                out[2] = if (heapBytesUsed() == 0) 1 else 0

                val p1: uword = heapAlloc(10)
                val p2: uword = heapAlloc(16)
                val p3: uword = heapAlloc(8)
                out[3] = if (p1 != 0 && p2 != 0 && p3 != 0) 1 else 0
                out[4] = if (heapIsAllocated(p2)) 1 else 0
                out[5] = if (heapIsAllocated(0x0400)) 0 else 1

                // Free middle block p2, then p1, then p3 -> should coalesce back to single block
                heapFree(p2)
                out[6] = if (!heapIsAllocated(p2)) 1 else 0
                heapFree(p1)
                heapFree(p3)
                out[7] = if (heapBytesFree() == initialFree && heapBytesUsed() == 0) 1 else 0
                out[8] = if (heapLargestFreeBlock() == initialFree - 2) 1 else 0

                // OOM request returns 0 cleanly
                val oom: uword = heapAlloc(65000)
                out[9] = if (oom == 0) 1 else 0
            }

            noinline fun testTyped() {
                val nPtr: uword = heapAlloc(sizeOf<Node>())
                heapWrite<Node>(nPtr) { n ->
                    n.tag = 42
                    n.next = 0x1234
                    n.payload = 0xdeadbeef
                }
                out[10] = if (nPtr != 0) 1 else 0
                heapWrite<Node>(nPtr) { n -> n.tag += 8 }
                heapRead<Node>(nPtr) { n ->
                    out[11] = n.tag // 50
                    out[12] = n.next.lo // 0x34
                    out[13] = n.payload.hi.lo // 0xad
                }
                heapFree(nPtr)
                out[14] = if (heapBytesUsed() == 0) 1 else 0
            }

            fun main() {
                testBasic()
                testTyped()
                out[15] = 0xa7
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0xa7, mem[15].toInt() and 0xff)
        assertEquals(1, mem[0].toInt() and 0xff)
        assertEquals(1, mem[1].toInt() and 0xff)
        assertEquals(1, mem[2].toInt() and 0xff)
        assertEquals(1, mem[3].toInt() and 0xff)
        assertEquals(1, mem[4].toInt() and 0xff)
        assertEquals(1, mem[5].toInt() and 0xff)
        assertEquals(1, mem[6].toInt() and 0xff)
        assertEquals(1, mem[7].toInt() and 0xff, "Free coalescing failed")
        assertEquals(1, mem[8].toInt() and 0xff, "Largest free block mismatch after coalescing")
        assertEquals(1, mem[9].toInt() and 0xff, "OOM should return 0")
        assertEquals(1, mem[10].toInt() and 0xff)
        assertEquals(50, mem[11].toInt() and 0xff)
        assertEquals(0x34, mem[12].toInt() and 0xff)
        assertEquals(0xad, mem[13].toInt() and 0xff)
        assertEquals(1, mem[14].toInt() and 0xff)
    }

    @Test fun `heapInitRange manages custom arena and splits and coalesces accurately`() {
        val mem = runHeapProgram("""
            package app
            import wolin.*

            var arena: ubyte[128]
            var out: ubyte[16]^0x0400

            fun main() {
                val base: uword = addrOf(arena)
                val ok: bool = heapInitRange(base, base + 128)
                out[0] = if (ok) 1 else 0

                val a: uword = heapAlloc(30)
                val b: uword = heapAlloc(30)
                val c: uword = heapAlloc(30)
                out[1] = if (a != 0 && b != 0 && c != 0) 1 else 0
                // Arena is 128 B; 3 * (30+2) = 96 B used -> 32 B free -> 30 B payload left
                val d: uword = heapAlloc(32)
                out[2] = if (d == 0) 1 else 0

                // Free a and b -> coalesces into 64 B block -> fits 50 B alloc!
                heapFree(a)
                heapFree(b)
                val big: uword = heapAlloc(50)
                out[3] = if (big != 0) 1 else 0

                heapFree(big)
                heapFree(c)
                out[4] = if (heapBytesUsed() == 0) 1 else 0
                out[5] = 0x6c
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0x6c, mem[5].toInt() and 0xff)
        assertEquals(1, mem[0].toInt() and 0xff)
        assertEquals(1, mem[1].toInt() and 0xff)
        assertEquals(1, mem[2].toInt() and 0xff)
        assertEquals(1, mem[3].toInt() and 0xff)
        assertEquals(1, mem[4].toInt() and 0xff)
    }
}
