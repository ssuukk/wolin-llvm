package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** End-to-end 6502 execution tests (under VICE) for default parameter values and named arguments. */
class DefaultAndNamedArgsItTest {

    private fun compileMultiToPrg(files: List<Pair<String, String>>, name: String): Path {
        val dir = Files.createTempDirectory("wolinc-it-multi")
        val inputs = files.map { (fileName, src) ->
            dir.resolve(fileName).also { it.writeText(src) }
        }
        val output = dir.resolve("$name.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-it-ir")
        try {
            val linked = compileToPrgFile(inputs, output, sdk, workDir)
            if (linked == null) error("wolinc failed to compile $name")
        } finally {
            workDir.toFile().deleteRecursively()
        }
        return output
    }

    @Test fun `defaults, named reordering, side-effect order, and earlier-parameter defaults run on 6502`() {
        val src = """
            var log: ubyte[8]
            var logLen: ubyte = 0
            var calls: ubyte = 0

            fun record(tag: ubyte, value: ubyte): ubyte {
                log[logLen] = tag
                logLen++
                return value
            }

            fun nextVal(): ubyte {
                calls++
                return calls * 10
            }

            fun calc(a: ubyte, b: ubyte = a + 1, c: ubyte = b * 2): ubyte {
                return a + b + c
            }

            fun pack(first: ubyte = 1, second: ubyte = 2, third: ubyte = 3): ubyte {
                return first + second * 10 + third * 100
            }

            fun main() {
                var out: ubyte[16]^0x0400

                // 1. Earlier-parameter default with side-effecting first arg: nextVal() must run ONCE!
                // a = 10, b = 11, c = 22 -> 43; calls == 1
                out[0] = calc(nextVal())
                out[1] = calls

                // 2. Override second param, default third from overridden second:
                // a = 3, b = 5, c = 10 -> 18
                out[2] = calc(3, 5)

                // 3. Named arguments evaluate left-to-right in call-site order:
                // third=2 (tag 1), first=4 (tag 2), second defaults to 2 -> 4 + 20 + 200 = 224
                out[3] = pack(third = record(1, 2), first = record(2, 4))
                out[4] = log[0]
                out[5] = log[1]

                // 4. All defaults: 1 + 20 + 300 -> wait ubyte overflow! Use smaller values below
                // pack(first=1, second=2, third=1) -> 121
                out[6] = pack(third = 1)

                // 5. Nested calls to same defaulted function: calc(calc(1)) -> calc(1+2+4=7) -> 7+8+16 = 31
                out[7] = calc(calc(1))

                while (true) {}
            }
        """.trimIndent()
        val prg = compileToPrg(src, "defaults_basic")
        val mem = ViceRunner().run(prg, 0x0400, 0x0408)
        assertEquals(43, mem[0].toInt() and 0xFF, "calc(nextVal())")
        assertEquals(1, mem[1].toInt() and 0xFF, "nextVal() called exactly once")
        assertEquals(18, mem[2].toInt() and 0xFF, "calc(3, 5)")
        assertEquals(224, mem[3].toInt() and 0xFF, "pack(third=2, first=4)")
        assertEquals(1, mem[4].toInt() and 0xFF, "first evaluated tag")
        assertEquals(2, mem[5].toInt() and 0xFF, "second evaluated tag")
        assertEquals(121, mem[6].toInt() and 0xFF, "pack(third=1)")
        assertEquals(31, mem[7].toInt() and 0xFF, "nested calc(calc(1))")
    }

    @Test fun `methods, traits, struct-to-trait defaults, inline trailing lambda, and generics run on 6502`() {
        val src = """
            trait Scaler {
                fun scale(factor: ubyte = 2, bias: ubyte = factor + 1): ubyte
            }
            struct Item {
                var base: ubyte = 5
            }
            impl Item {
                fun offset(delta: ubyte = this.base): ubyte {
                    return this.base + delta
                }
            }
            impl Item : Scaler {
                fun scale(f: ubyte, b: ubyte): ubyte {
                    return this.base * f + b
                }
            }
            var defaultItem: Item
            fun evalScaler(s: Scaler = defaultItem, factor: ubyte = 3): ubyte {
                return s.scale(factor)
            }
            inline fun repeatAdd(times: ubyte = 4, step: (ubyte) -> ubyte = { v -> v + 1 }): ubyte {
                var acc: ubyte = 0
                var i: ubyte = 0
                while (i < times) {
                    acc = step(acc)
                    i++
                }
                return acc
            }
            fun <T> sizePlus(extra: ubyte = 1, sz: uword = sizeOf<T>()): ubyte {
                return sz.toUbyte() + extra
            }
            struct Big { var a: uword = 0; var b: ubyte = 0 }

            fun main() {
                var out: ubyte[10]^0x0400
                var it: Item
                it.base = 4

                // Inherent method default referencing `this`: 4 + 4 = 8; with arg: 4 + 3 = 7
                out[0] = it.offset()
                out[1] = it.offset(3)

                // Trait default called statically on struct (even with renamed params f, b):
                // factor=2, bias=3 -> 4*2 + 3 = 11
                out[2] = it.scale()
                // factor=5, bias=6 -> 4*5 + 6 = 26
                out[3] = it.scale(5)

                // Trait default called dynamically through trait cell:
                var s: Scaler = it
                // factor=2, bias=3 -> 11
                out[4] = s.scale()
                // factor=2, bias=10 -> 4*2 + 10 = 18
                out[5] = s.scale(bias = 10)

                // Struct coerced to trait default parameter: defaultItem.base=5, factor=3, bias=4 -> 5*3+4 = 19
                out[6] = evalScaler()

                // Higher-order inline fun with trailing lambda + defaulted earlier param:
                // times=4, step = { v -> v + 2 } -> 8
                out[7] = repeatAdd { v -> v + 2 }
                // Both defaults: times=4, step = { v -> v + 1 } -> 4
                out[8] = repeatAdd()

                // Generic function default using sizeOf<T>(): Big is 3 bytes + 1 = 4
                out[9] = sizePlus<Big>()

                while (true) {}
            }
        """.trimIndent()
        val prg = compileToPrg(src, "defaults_features")
        val mem = ViceRunner().run(prg, 0x0400, 0x040A)
        assertEquals(8, mem[0].toInt() and 0xFF, "it.offset()")
        assertEquals(7, mem[1].toInt() and 0xFF, "it.offset(3)")
        assertEquals(11, mem[2].toInt() and 0xFF, "it.scale()")
        assertEquals(26, mem[3].toInt() and 0xFF, "it.scale(5)")
        assertEquals(11, mem[4].toInt() and 0xFF, "dyn s.scale()")
        assertEquals(18, mem[5].toInt() and 0xFF, "dyn s.scale(bias=10)")
        assertEquals(19, mem[6].toInt() and 0xFF, "evalScaler() with struct->trait default")
        assertEquals(8, mem[7].toInt() and 0xFF, "repeatAdd { v -> v + 2 }")
        assertEquals(4, mem[8].toInt() and 0xFF, "repeatAdd()")
        assertEquals(4, mem[9].toInt() and 0xFF, "sizePlus<Big>()")
    }

    @Test fun `cross-file private defaults and lambda defaults run on 6502`() {
        val prg = compileMultiToPrg(
            listOf(
                "lib.kt" to """
                    package lib
                    private const val BASE: ubyte = 10
                    private var tick: ubyte = 0
                    private fun nextTick(): ubyte {
                        tick++
                        return tick
                    }
                    fun compute(x: ubyte = BASE, t: ubyte = nextTick(), f: (ubyte) -> ubyte = { v -> v + BASE }): ubyte {
                        return f(x) + t
                    }
                """.trimIndent(),
                "app.kt" to """
                    package app
                    import lib.compute
                    fun main() {
                        var out: ubyte[4]^0x0400
                        // x=10, t=1, f(10)=20 -> 21
                        out[0] = compute()
                        // x=5, t=2, f(5)=15 -> 17
                        out[1] = compute(5)
                        // x=10, t=50, f(10)=13 -> 63
                        out[2] = compute(t = 50, f = { v -> v + 3 })
                        while (true) {}
                    }
                """.trimIndent(),
            ),
            "defaults_crossfile",
        )
        val mem = ViceRunner().run(prg, 0x0400, 0x0403)
        assertEquals(21, mem[0].toInt() and 0xFF, "compute()")
        assertEquals(17, mem[1].toInt() and 0xFF, "compute(5)")
        assertEquals(63, mem[2].toInt() and 0xFF, "compute(t=50, f=...)")
    }
}
