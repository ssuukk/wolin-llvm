package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class HeapClosureRunTest {

    private fun runProgram(source: String, settleMillis: Long = 5_000L): ByteArray {
        val dir = Files.createTempDirectory("wolinc-heap-closure-it")
        val main = dir.resolve("main.wtk")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-heap-closure-it-ir")
        try {
            compileToPrgFile(
                listOf(
                    stdlib.resolve("wolin/heap.wtk"),
                    main,
                ),
                output,
                sdk,
                workDir,
            ) ?: error("wolinc failed to compile HeapClosureRunTest")
            return ViceRunner().run(output, 0x0400, 0x041F, settleMillis)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `heap-boxed escaping closures handle mutable counters, shared boxes, multi-byte vals, globals, and freeClosure on 6502`() {
        val mem = runProgram("""
            package app
            import wolin.*

            struct Pair {
                var inc: () -> ubyte
                var read: () -> ubyte
            }

            var out: ubyte[16]^0x0400
            var globalFn: (ubyte) -> ubyte

            fun addOne(x: ubyte): ubyte { return x + 1 }

            fun makeCounter(initVal: ubyte, step: ubyte): () -> ubyte {
                var count: ubyte = initVal
                return {
                    count += step
                    count
                }
            }

            fun makeBigVal(a: ubyte, b: ubyte, c: ubyte): (ubyte) -> ubyte {
                return { x -> x + a + b + c }
            }

            fun initPair(var p: Pair, start: ubyte) {
                var shared: ubyte = start
                p.inc = { shared++; shared }
                p.read = { shared }
                shared += 5
            }

            noinline fun runCounters() {
                var c1: () -> ubyte = makeCounter(10, 3)
                var c2: () -> ubyte = makeCounter(100, 5)
                out[0] = c1() // 13
                out[1] = c1() // 16
                out[2] = c2() // 105
                out[3] = c1() // 19
                freeClosure(c1)
                freeClosure(c1) // double free must be safe no-op
                freeClosure(c2)
            }

            noinline fun runSharedAndGlobals() {
                var pair: Pair
                initPair(pair, 20)
                val incFn: () -> ubyte = pair.inc
                val readFn: () -> ubyte = pair.read
                out[4] = readFn() // 25
                out[5] = incFn()  // 26
                out[6] = readFn() // 26
                freeClosure(incFn)
                // readFn must still keep shared box alive until freed!
                out[7] = readFn() // 26
                freeClosure(readFn)

                globalFn = makeBigVal(2, 4, 6)
                out[8] = globalFn(10) // 22
                freeClosure(globalFn)

                // Safe no-op on Phase 2A inline closure and named function
                var plain: (ubyte) -> ubyte = addOne
                freeClosure(plain)
                out[9] = plain(41) // 42
            }

            fun main() {
                heapInit()
                runCounters()
                out[14] = heapBytesUsed().lo
                runSharedAndGlobals()
                out[12] = heapBytesUsed().lo
                out[13] = heapBytesUsed().hi
                out[10] = if (heapBytesUsed() == 0) 1 else 0
                out[11] = 0x55
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0x55, mem[11].toInt() and 0xff, "mem=${mem.take(16).map { it.toInt() and 0xff }}")
        assertEquals(13, mem[0].toInt() and 0xff)
        assertEquals(16, mem[1].toInt() and 0xff)
        assertEquals(105, mem[2].toInt() and 0xff)
        assertEquals(19, mem[3].toInt() and 0xff)
        assertEquals(25, mem[4].toInt() and 0xff)
        assertEquals(26, mem[5].toInt() and 0xff)
        assertEquals(26, mem[6].toInt() and 0xff)
        assertEquals(26, mem[7].toInt() and 0xff)
        assertEquals(22, mem[8].toInt() and 0xff)
        assertEquals(42, mem[9].toInt() and 0xff)
        assertEquals(0, mem[14].toInt() and 0xff, "Leaked after runCounters: ${mem[14].toInt() and 0xff}")
        assertEquals(0, (mem[12].toInt() and 0xff) or ((mem[13].toInt() and 0xff) shl 8), "Leaked after runSharedAndGlobals")
        assertEquals(1, mem[10].toInt() and 0xff, "Heap memory leaked after freeClosure!")
    }
}
