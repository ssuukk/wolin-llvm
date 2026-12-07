package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class InlineHigherOrderRunTest {

    @Test fun `higher-order inline funs splice loops, value returns, nested inlines, and runtime closure vars on 6502`() {
        val bytes = runProgram("""
            var out: ubyte[16]^0x0400

            inline fun repeat(n: ubyte, body: (ubyte) -> unit) {
                var i: ubyte = 0
                while (i < n) {
                    body(i)
                    i++
                }
            }

            inline fun repeatPairs(rows: ubyte, cols: ubyte, body: (ubyte, ubyte) -> unit) {
                repeat(rows) { r ->
                    repeat(cols) { c ->
                        body(r, c)
                    }
                }
            }

            inline fun transform(x: ubyte, f: (ubyte) -> ubyte): ubyte {
                return f(x) + 1
            }

            fun makeAdder(k: ubyte): (ubyte) -> ubyte {
                return { v -> v + k }
            }

            fun main() {
                var sum: ubyte = 0
                repeat(5) { idx ->
                    sum += idx
                }
                out[0] = sum // 0+1+2+3+4 = 10

                // Repeat twice in the same caller to verify local slot & label isolation
                var calls: ubyte = 0
                repeat(3) { _ ->
                    calls++
                }
                out[1] = calls // 3

                // Nested inline higher-order call with 2-arg trailing lambda
                var pairAcc: ubyte = 0
                repeatPairs(2, 3) { r, c ->
                    pairAcc += r * 10 + c
                }
                // r=0: 0+1+2 = 3; r=1: 10+11+12 = 33 -> total 36
                out[2] = pairAcc

                // Value-returning inline fun capturing caller local
                val scale: ubyte = 3
                out[3] = transform(4) { v -> v * scale } // 4*3 + 1 = 13

                // Passing a runtime closure variable to an inline higher-order fun
                val adder: (ubyte) -> ubyte = makeAdder(7)
                out[4] = transform(10, adder) // (10 + 7) + 1 = 18

                out[5] = 0xa7
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0xa7, bytes[5].toInt() and 0xff)
        assertEquals(10, bytes[0].toInt() and 0xff)
        assertEquals(3, bytes[1].toInt() and 0xff)
        assertEquals(36, bytes[2].toInt() and 0xff)
        assertEquals(13, bytes[3].toInt() and 0xff)
        assertEquals(18, bytes[4].toInt() and 0xff)
    }

    @Test fun `this field and method calls inside an inlined lambda in an impl method work on 6502`() {
        val bytes = runProgram("""
            var out: ubyte[16]^0x0400

            inline fun twice(body: () -> unit) {
                body()
                body()
            }

            struct Counter { var base: ubyte }

            impl Counter {
                fun addStep(step: ubyte) { this.base += step }
                fun readBase(): ubyte { return this.base }

                fun bumpTwice(): ubyte {
                    var calls: ubyte = 0
                    twice {
                        this.addStep(3)
                        calls++
                    }
                    return this.readBase() + calls
                }
            }

            fun main() {
                var c: Counter
                c.base = 40
                out[0] = c.bumpTwice()
                out[1] = c.base
                out[2] = 0x5c
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0x5c, bytes[2].toInt() and 0xff)
        assertEquals(48, bytes[0].toInt() and 0xff)
        assertEquals(46, bytes[1].toInt() and 0xff)
    }

    @Test fun `non-local return from inlined lambda returns from enclosing function and flushes reuWrite on 6502`() {
        val dir = Files.createTempDirectory("wolinc-inline-nonlocal-it")
        val main = dir.resolve("main.wtk")
        main.writeText("""
            package app
            import wolin.*

            struct Pair { var a: ubyte; var b: ubyte }
            var out: ubyte[16]^0x0400

            inline fun repeat(n: ubyte, body: (ubyte) -> unit) {
                var i: ubyte = 0
                while (i < n) {
                    body(i)
                    i++
                }
            }

            fun findMultiple(limit: ubyte, target: ubyte): ubyte {
                repeat(limit) { idx ->
                    if (idx == target) {
                        return idx * 10
                    }
                }
                return 255
            }

            fun updateAndAbort(h: udword, threshold: ubyte): ubyte {
                reuWrite<Pair>(h) { p ->
                    p.a = 1
                    p.b = 2
                    repeat(10) { idx ->
                        p.a += 10
                        if (idx == threshold) {
                            return p.a + p.b
                        }
                    }
                }
                return 0
            }

            fun main() {
                out[0] = findMultiple(6, 4)   // 40
                out[1] = findMultiple(3, 9)   // 255

                reuHeapInit()
                val h: udword = reuAlloc(sizeOf<Pair>())
                // idx = 0 -> p.a=11; idx = 1 -> p.a=21; non-local return 23, flushing & unpinning h!
                out[2] = updateAndAbort(h, 1) // 23
                reuRead<Pair>(h) { p ->
                    out[3] = p.a              // 21 (proves non-local return ran reuWrite cleanup)
                    out[4] = p.b              // 2
                }
                out[5] = if (reuFree(h)) 1 else 0 // 1 (proves slot was unpinned)
                out[6] = 0xb4
                while (true) {}
            }
        """.trimIndent())
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-inline-nonlocal-ir")
        val bytes = try {
            compileToPrgFile(
                listOf(stdlib.resolve("c64/reu.wtk"), stdlib.resolve("wolin/reu_heap.wtk"), main),
                output, sdk, workDir,
            ) ?: error("compile failed")
            ViceRunner().run(output, 0x0400, 0x040F, 5_000L, listOf("-reu", "-reusize", "512"))
        } finally {
            workDir.toFile().deleteRecursively()
        }

        assertEquals(0xb4, bytes[6].toInt() and 0xff)
        assertEquals(40, bytes[0].toInt() and 0xff)
        assertEquals(255, bytes[1].toInt() and 0xff)
        assertEquals(23, bytes[2].toInt() and 0xff)
        assertEquals(21, bytes[3].toInt() and 0xff)
        assertEquals(2, bytes[4].toInt() and 0xff)
        assertEquals(1, bytes[5].toInt() and 0xff)
    }

    @Test fun `cross-module higher-order inline fun accesses defining module global and helper on 6502`() {
        val dir = Files.createTempDirectory("wolinc-inline-xmod-it")
        val lib = dir.resolve("lib.wtk")
        val main = dir.resolve("main.wtk")
        lib.writeText("""
            package lib

            var bias: ubyte = 10

            fun tweak(v: ubyte): ubyte {
                return v + bias
            }

            inline fun withBias(x: ubyte, f: (ubyte) -> ubyte): ubyte {
                return f(tweak(x))
            }
        """.trimIndent())
        main.writeText("""
            package app
            import lib.withBias

            var out: ubyte[16]^0x0400

            fun main() {
                val factor: ubyte = 2
                out[0] = withBias(5) { v -> v * factor } // (5 + 10) * 2 = 30
                out[1] = 0xd1
                while (true) {}
            }
        """.trimIndent())
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-inline-xmod-ir")
        val bytes = try {
            compileToPrgFile(listOf(lib, main), output, sdk, workDir) ?: error("compile failed")
            ViceRunner().run(output, 0x0400, 0x040F, 5_000L)
        } finally {
            workDir.toFile().deleteRecursively()
        }

        assertEquals(0xd1, bytes[1].toInt() and 0xff)
        assertEquals(30, bytes[0].toInt() and 0xff)
    }
}
