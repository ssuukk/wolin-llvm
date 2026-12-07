package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class CapturingLambdaRunTest {

    @Test fun `capturing lambdas read vals, mutate outer vars, structs, and arrays on 6502`() {
        val bytes = runProgram("""
            struct Pair { var a: ubyte; var b: ubyte }
            var out: ubyte[16]^0x0400

            fun apply(x: ubyte, f: (ubyte) -> ubyte): ubyte {
                return f(x)
            }

            fun doubleIt(x: ubyte): ubyte {
                return x + x
            }

            fun runTest(step: ubyte) {
                val base: ubyte = 10
                var count: ubyte = 1
                var p: Pair
                p.a = 3
                p.b = 4
                var buf: ubyte[4] = [5, 6, 7, 8]

                val bump: (ubyte) -> ubyte = { delta ->
                    count += delta + step
                    p.a += 1
                    buf[1] += delta
                    count + base
                }

                out[0] = bump(2)       // count = 1 + 2 + 5 = 8; returns 18; p.a = 4; buf[1] = 8
                out[1] = bump(3)       // count = 8 + 3 + 5 = 16; returns 26; p.a = 5; buf[1] = 11
                out[2] = count         // 16
                out[3] = p.a           // 5
                out[4] = buf[1]        // 11

                // Mix capturing lambda, non-capturing lambda, and named function in one callback API
                out[5] = apply(4, bump)              // count = 16 + 4 + 5 = 25; returns 35
                out[6] = apply(4, { x -> x + 1 })    // 5
                out[7] = apply(7, doubleIt)          // 14
            }

            fun main() {
                runTest(5)
                out[8] = 0xa5
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0xa5, bytes[8].toInt() and 0xff)
        assertEquals(18, bytes[0].toInt() and 0xff)
        assertEquals(26, bytes[1].toInt() and 0xff)
        assertEquals(16, bytes[2].toInt() and 0xff)
        assertEquals(5, bytes[3].toInt() and 0xff)
        assertEquals(11, bytes[4].toInt() and 0xff)
        assertEquals(35, bytes[5].toInt() and 0xff)
        assertEquals(5, bytes[6].toInt() and 0xff)
        assertEquals(14, bytes[7].toInt() and 0xff)
    }

    @Test fun `nested capturing lambdas and foreign globals execute cleanly on 6502`() {
        val bytes = runProgram("""
            var out: ubyte[16]^0x0400

            fun nested(k: ubyte): ubyte {
                var acc: ubyte = 2
                val outer: (ubyte) -> ubyte = { m ->
                    val inner: (ubyte) -> ubyte = { n ->
                        acc += k + m + n
                        acc
                    }
                    inner(3)
                }
                val r1: ubyte = outer(4)  // acc = 2 + 10 + 4 + 3 = 19
                val r2: ubyte = outer(1)  // acc = 19 + 10 + 1 + 3 = 33
                return r1 + r2
            }

            fun main() {
                out[0] = nested(10) // 19 + 33 = 52
                out[1] = 0x5a
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0x5a, bytes[1].toInt() and 0xff)
        assertEquals(52, bytes[0].toInt() and 0xff)
    }

    @Test fun `capturing lambda inside reuWrite updates REU-backed struct safely`() {
        val dir = Files.createTempDirectory("wolinc-reu-lambda-it")
        val main = dir.resolve("main.wtk")
        main.writeText("""
            package app
            import wolin.*

            struct Enemy { var hp: ubyte; var x: uword }
            var out: ubyte[16]^0x0400

            fun repeat2(fn: () -> unit) {
                fn()
                fn()
            }

            fun main() {
                reuHeapInit()
                val h: udword = reuAlloc(sizeOf<Enemy>())
                reuWrite<Enemy>(h) { e ->
                    e.hp = 10
                    e.x = 100
                    repeat2({ e.hp += 5; e.x += 20 })
                }
                reuRead<Enemy>(h) { e ->
                    out[0] = e.hp
                    out[1] = e.x.toUbyte()
                }
                out[2] = if (reuFree(h)) 1 else 0
                out[3] = 0x7e
                while (true) {}
            }
        """.trimIndent())
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-reu-lambda-ir")
        val bytes = try {
            compileToPrgFile(
                listOf(stdlib.resolve("c64/reu.wtk"), stdlib.resolve("wolin/reu_heap.wtk"), main),
                output, sdk, workDir,
            ) ?: error("compile failed")
            ViceRunner().run(output, 0x0400, 0x040F, 5_000L, listOf("-reu", "-reusize", "512"))
        } finally {
            workDir.toFile().deleteRecursively()
        }

        assertEquals(0x7e, bytes[3].toInt() and 0xff)
        assertEquals(20, bytes[0].toInt() and 0xff)
        assertEquals(140, bytes[1].toInt() and 0xff)
        assertEquals(1, bytes[2].toInt() and 0xff)
    }

    @Test fun `escaping inline 2-byte closures returned from factories and stored in globals work on 6502`() {
        val bytes = runProgram("""
            var out: ubyte[16]^0x0400
            var gfn: (ubyte) -> ubyte

            fun makeAdder(k: ubyte): (ubyte) -> ubyte {
                return { x -> x + k }
            }

            fun makeAffine(a: ubyte, b: ubyte): (ubyte) -> ubyte {
                return { x -> x * a + b }
            }

            fun makeWordAdder(w: uword): (uword) -> uword {
                return { x -> x + w }
            }

            fun installGlobal(bias: ubyte) {
                gfn = { x -> x + bias }
            }

            fun main() {
                val add5: (ubyte) -> ubyte = makeAdder(5)
                val add9: (ubyte) -> ubyte = makeAdder(9)
                val aff: (ubyte) -> ubyte = makeAffine(3, 7)
                val wadd: (uword) -> uword = makeWordAdder(300)
                installGlobal(42)

                out[0] = add5(10)          // 15
                out[1] = add9(10)          // 19
                out[2] = aff(4)            // 4*3 + 7 = 19
                val wr: uword = wadd(1000) // 1300 = 0x0514
                out[3] = wr.lo             // 0x14 = 20
                out[4] = wr.hi             // 0x05 = 5
                out[5] = gfn(8)            // 50
                out[6] = 0xc3
                while (true) {}
            }
        """.trimIndent())

        assertEquals(0xc3, bytes[6].toInt() and 0xff)
        assertEquals(15, bytes[0].toInt() and 0xff)
        assertEquals(19, bytes[1].toInt() and 0xff)
        assertEquals(19, bytes[2].toInt() and 0xff)
        assertEquals(20, bytes[3].toInt() and 0xff)
        assertEquals(5, bytes[4].toInt() and 0xff)
        assertEquals(50, bytes[5].toInt() and 0xff)
    }
}
