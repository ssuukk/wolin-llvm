package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** Real 6502 execution tests for RTA-guided shared trait default bodies and thunks. */
class SharedTraitDefaultItTest {

    @Test fun `shared trait default runs accurately for static, dynamic, and supertrait calls on 6502`() {
        val bytes = runProgram("""
            trait Base {
                fun next(): ubyte
                fun sumN(n: ubyte): ubyte {
                    var i: ubyte = 0
                    var acc: ubyte = 0
                    while (i < n) {
                        acc += this.next()
                        i++
                    }
                    return acc
                }
            }
            trait Sub : Base {
                fun bonus(): ubyte
            }
            struct Stepper { var cur: ubyte }
            struct ConstGen { var value: ubyte }
            struct StepperTwo { var cur: ubyte }

            impl Stepper : Sub {
                fun next(): ubyte {
                    this.cur++
                    return this.cur
                }
                fun bonus(): ubyte { return 10 }
            }
            impl ConstGen : Base {
                fun next(): ubyte { return this.value }
            }
            impl StepperTwo : Base {
                fun next(): ubyte {
                    this.cur += 2
                    return this.cur
                }
            }

            var st: Stepper
            var cg: ConstGen
            var s2: StepperTwo

            fun viaTrait(b: Base, n: ubyte): ubyte {
                return b.sumN(n)
            }

            fun main() {
                var out: ubyte[8]^0x400
                st.cur = 0
                cg.value = 5
                s2.cur = 0
                // Static calls through shared default thunks:
                out[0] = st.sumN(4)       // 1+2+3+4 = 10
                out[1] = cg.sumN(3)       // 5+5+5 = 15
                // Dynamic trait calls through vtables -> thunks -> shared default (3 live impls):
                out[2] = viaTrait(st, 2)  // 5+6 = 11
                out[3] = viaTrait(cg, 4)  // 5*4 = 20
                // Upcast Sub -> Base calling shared default:
                var sub: Sub = st
                out[4] = viaTrait(sub, 2) // 7+8 = 15
                out[5] = viaTrait(s2, 3)  // 2+4+6 = 12
                while (true) {}
            }
        """)
        assertEquals(10, bytes[0].toInt() and 0xFF)
        assertEquals(15, bytes[1].toInt() and 0xFF)
        assertEquals(11, bytes[2].toInt() and 0xFF)
        assertEquals(20, bytes[3].toInt() and 0xFF)
        assertEquals(15, bytes[4].toInt() and 0xFF)
        assertEquals(12, bytes[5].toInt() and 0xFF)
    }

    @Test fun `cross-file shared trait default compiles, links, and executes on 6502`() {
        val bytes = runProgramFiles(
            listOf(
                SourceFile(
                    "traits.kt",
                    """
                    package lib
                    trait Acc {
                        fun step(): ubyte
                        noinline fun run(count: ubyte): ubyte {
                            var i: ubyte = 0
                            var total: ubyte = 0
                            while (i < count) {
                                total += this.step()
                                i++
                            }
                            return total
                        }
                    }
                    """.trimIndent(),
                ),
                SourceFile(
                    "impls.kt",
                    """
                    package app
                    import lib.Acc

                    struct Ones { var k: ubyte = 1 }
                    struct Twos { var k: ubyte = 2 }
                    impl Ones : Acc { fun step(): ubyte { return this.k } }
                    impl Twos : Acc { fun step(): ubyte { return this.k } }

                    var a: Ones
                    var b: Twos
                    fun main() {
                        var out: ubyte[4]^0x400
                        out[0] = a.run(5)
                        out[1] = b.run(4)
                        while (true) {}
                    }
                    """.trimIndent(),
                ),
            ),
        )
        assertEquals(5, bytes[0].toInt() and 0xFF)
        assertEquals(8, bytes[1].toInt() and 0xFF)
    }

    private fun runProgramFiles(files: List<SourceFile>): ByteArray {
        val dir = Files.createTempDirectory("wolinc-shared-default")
        val inputs = files.map { file ->
            val path = dir.resolve(file.fileName)
            path.writeText(file.source)
            path
        }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-shared-default-ir")
        try {
            val linked = compileToPrgFile(inputs, output, sdk, workDir)
            check(linked != null) { "the program did not compile" }
            return ViceRunner().run(output, 0x0400, 0x040F)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
