package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MutableScalarParamTest {

    private fun check(source: String) =
        ProgramBuilder().build(listOf(SourceFile("test.kt", source)))

    private fun assertRejected(source: String, expectedFragment: String) {
        val ex = assertFailsWith<SemaException> { check(source) }
        assertTrue(
            ex.message!!.contains(expectedFragment, ignoreCase = true),
            "Expected '$expectedFragment' in '${ex.message}'",
        )
    }

    @Test fun `var and out scalar params accept local global field and array element lvalues`() {
        check(
            """
            struct State {
                var pos: uword
                var flag: bool
                var acc: udword
            }
            var gWord: word = 0
            var gArr: ubyte[4]
            var gState: State

            fun advance(var pos: uword, step: ubyte) {
                pos = pos + step.toUword()
            }

            fun parseOut(out value: word, out ok: bool): ubyte {
                value = -42
                ok = true
                return 1
            }

            fun bumpByte(var b: ubyte) {
                b++
            }

            fun addWide(var x: udword, delta: udword) {
                x = x + delta
            }

            fun forward(var p: uword) {
                advance(p, 3)
            }

            impl State {
                fun step(var delta: word, out prev: uword) {
                    prev = this.pos
                    this.pos = this.pos + delta.toUword()
                    delta = 0
                }
            }

            fun main() {
                var locPos: uword = 10
                var locOk: bool = false
                var locWord: word = 0
                var locArr: ubyte[4]
                advance(locPos, 2)
                forward(locPos)
                advance(gState.pos, 4)
                val r = parseOut(gWord, gState.flag)
                val r2 = parseOut(locWord, locOk)
                bumpByte(gArr[1])
                bumpByte(locArr[2])
                addWide(gState.acc, 1000)
                gState.step(locWord, locPos)
            }
            """.trimIndent(),
        )
    }

    @Test fun `rejects val const literal temporary and read-only slice element`() {
        assertRejected(
            """
            fun inc(var x: ubyte) { x = x + 1 }
            fun main() { val v: ubyte = 1; inc(v) }
            """.trimIndent(),
            "val",
        )
        assertRejected(
            """
            fun setOut(out x: word) { x = 5 }
            fun main() { val v: word = 0; setOut(v) }
            """.trimIndent(),
            "val",
        )
        assertRejected(
            """
            fun inc(var x: ubyte) { x = x + 1 }
            fun main() { inc(5) }
            """.trimIndent(),
            "mutable variable",
        )
        assertRejected(
            """
            fun inc(var x: ubyte) { x = x + 1 }
            fun main() { var a: ubyte = 1; inc(a + 1) }
            """.trimIndent(),
            "mutable variable",
        )
        assertRejected(
            """
            const val K: ubyte = 7
            fun inc(var x: ubyte) { x = x + 1 }
            fun main() { inc(K) }
            """.trimIndent(),
            "constant",
        )
        assertRejected(
            """
            fun inc(var x: ubyte) { x = x + 1 }
            fun ro(s: ubyte[]) { inc(s[0]) }
            fun main() {}
            """.trimIndent(),
            "val element",
        )
        assertRejected(
            """
            struct S { val x: ubyte }
            var s: S
            fun inc(var x: ubyte) { x = x + 1 }
            fun main() { inc(s.x) }
            """.trimIndent(),
            "val field",
        )
        assertRejected(
            """
            fun inc(var x: ubyte = 1) { x = x + 1 }
            fun main() {}
            """.trimIndent(),
            "default value",
        )
        assertRejected(
            """
            fun setOut(out x: ubyte = 1) { x = 2 }
            fun main() {}
            """.trimIndent(),
            "default value",
        )
        assertRejected(
            """
            fun bad(out s: string) {}
            fun main() {}
            """.trimIndent(),
            "scalar and struct",
        )
    }
}
