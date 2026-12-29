package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.sema.SemaException
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ValueStructRunTest {

    private fun sdk() = SdkLocator.locate(
        env = System.getenv(),
        globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
    )

    private fun assertRejected(source: String, expectedFragment: String) {
        val ex = assertFailsWith<SemaException> {
            ProgramBuilder().build(listOf(SourceFile("bad.kt", source)))
        }
        assertTrue(
            ex.message!!.contains(expectedFragment, ignoreCase = true),
            "Expected '$expectedFragment' in '${ex.message}'",
        )
    }

    @Test fun `value struct enforces size, scalar-only, and non-volatile constraints`() {
        // Exceeds 8 bytes (9 bytes)
        assertRejected(
            """
            value struct TooBig {
                var a: udword
                var b: udword
                var c: ubyte
            }
            fun main() {}
            """.trimIndent(),
            "8 bytes",
        )
        // Volatile value struct rejected
        assertRejected(
            """
            volatile value struct BadVol {
                var x: ubyte
            }
            fun main() {}
            """.trimIndent(),
            "volatile",
        )
        // Volatile field rejected
        assertRejected(
            """
            value struct BadFieldVol {
                volatile var x: ubyte
            }
            fun main() {}
            """.trimIndent(),
            "volatile",
        )
        // Array field rejected
        assertRejected(
            """
            value struct BadArr {
                var a: ubyte[4]
            }
            fun main() {}
            """.trimIndent(),
            "scalar",
        )
        // String field rejected
        assertRejected(
            """
            value struct BadStr {
                var s: string
            }
            fun main() {}
            """.trimIndent(),
            "scalar",
        )
        // Trait field rejected
        assertRejected(
            """
            trait T { fun f(): ubyte }
            value struct BadTrait {
                var t: T
            }
            fun main() {}
            """.trimIndent(),
            "scalar",
        )
        // Own field rejected
        assertRejected(
            """
            trait Drop { fun drop() }
            fun heapFree(p: uword) {}
            struct Node { var x: ubyte }
            impl Node : Drop { fun drop() {} }
            value struct BadOwn {
                var n: own Node
            }
            fun main() {}
            """.trimIndent(),
            "scalar",
        )
        // Non-value struct still rejects assignment and return
        assertRejected(
            """
            struct Plain { var x: ubyte }
            fun main() {
                var a: Plain = Plain(1)
                var b: Plain = Plain(2)
                a = b
            }
            """.trimIndent(),
            "not first class",
        )
        // Value struct rejects == comparison
        assertRejected(
            """
            value struct V { var x: ubyte }
            fun main() {
                var a: V = V(1)
                var b: V = V(1)
                val eq = a == b
            }
            """.trimIndent(),
            "Operator ==",
        )
    }

    @Test fun `value struct assignment aliasing returns methods and arrays run on 6502`() {
        val dir = Files.createTempDirectory("wolinc-valuestruct-it")
        val workDir = Files.createTempDirectory("wolinc-valuestruct-it-ll")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package vtest

                var out: ubyte[16]^0xC000

                // 6-byte value struct (same layout as Dec!)
                value struct SmallDec {
                    var mantissa: udword = 0
                    var exp: byte = 0
                    var neg: ubyte = 0
                }

                struct Holder {
                    var item: SmallDec
                }

                var gA: SmallDec
                var gArr: SmallDec[2]
                var gHolder: Holder

                noinline fun makeDec(m: udword, e: byte, n: ubyte): SmallDec {
                    return SmallDec(m, e, n)
                }

                noinline fun negateDec(d: SmallDec): SmallDec {
                    var r: SmallDec = d
                    if (r.mantissa != 0) {
                        r.neg = if (r.neg == 0) 1 else 0
                    }
                    return r
                }

                noinline fun copyIntoParam(var dst: SmallDec, src: SmallDec) {
                    dst = src
                }

                impl SmallDec {
                    noinline fun bumped(): SmallDec {
                        return SmallDec(this.mantissa + 1, this.exp, this.neg)
                    }
                }

                fun main() {
                    var a: SmallDec = makeDec(0x00010203, -2, 0)
                    // Self-assignment aliasing test (a = a)
                    a = a
                    // Aliasing call-return assignment (a = negateDec(a))
                    a = negateDec(a)
                    // Copy to global, array element, holder field, and via var param
                    gA = a
                    gArr[1] = a.bumped()
                    var b: SmallDec
                    copyIntoParam(b, gArr[1])
                    gHolder.item = if (a.neg == 1) b else SmallDec(0, 0, 0)

                    // Also ensure 'value' still works as a normal identifier!
                    val value: ubyte = 77

                    // 0..3: gA.mantissa = 0x00010203
                    out[0] = (gA.mantissa & 0xFF).toUbyte()
                    out[1] = ((gA.mantissa ushr 8) & 0xFF).toUbyte()
                    out[2] = ((gA.mantissa ushr 16) & 0xFF).toUbyte()
                    out[3] = ((gA.mantissa ushr 24) & 0xFF).toUbyte()
                    // 4: gA.exp = -2 (0xFE)
                    out[4] = gA.exp.toUbyte()
                    // 5: gA.neg = 1
                    out[5] = gA.neg
                    // 6..7: gHolder.item.mantissa lo bytes = 0x04, 0x02
                    out[6] = (gHolder.item.mantissa & 0xFF).toUbyte()
                    out[7] = ((gHolder.item.mantissa ushr 8) & 0xFF).toUbyte()
                    // 8: gHolder.item.neg = 1
                    out[8] = gHolder.item.neg
                    // 9: value identifier = 77
                    out[9] = value
                    out[15] = 0xAA
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("vtest.prg").toAbsolutePath()
            val linked = compileToPrgFile(listOf(main), prg, sdk(), workDir)
            assertNotNull(linked, "Value struct program should compile and link cleanly")

            val mem = ViceRunner().run(prg, 0xC000, 0xC00F, 2_000L).map { it.toInt() and 0xFF }
            assertEquals(0xAA, mem[15], "sentinel")
            assertEquals(0x03, mem[0], "gA.mantissa byte 0")
            assertEquals(0x02, mem[1], "gA.mantissa byte 1")
            assertEquals(0x01, mem[2], "gA.mantissa byte 2")
            assertEquals(0x00, mem[3], "gA.mantissa byte 3")
            assertEquals(0xFE, mem[4], "gA.exp (-2)")
            assertEquals(1, mem[5], "gA.neg (negated)")
            assertEquals(0x04, mem[6], "gHolder.item.mantissa byte 0 (bumped)")
            assertEquals(0x02, mem[7], "gHolder.item.mantissa byte 1")
            assertEquals(1, mem[8], "gHolder.item.neg")
            assertEquals(77, mem[9], "soft keyword 'value' still works as identifier")
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }
}
