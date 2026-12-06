package pl.qus.wolin.it

import kotlin.test.Test
import kotlin.test.assertEquals

class ComparisonTest {
    @Test fun `ubyte comparison is unsigned`() {
        val bytes = runProgram("""
            fun main() {
                var a: ubyte = 255
                var b: ubyte = 0
                var r: bool = a > b
                var out: ubyte^0x400 = 0
                out = if (r) 1 else 0
                while (true) {}
            }
        """)
        assertEquals(1, bytes[0].toInt() and 0xFF)
    }

    @Test fun `byte comparison is signed`() {
        val bytes = runProgram("""
            fun main() {
                var a: byte = -1
                var b: byte = 0
                var r: bool = a > b
                var out: ubyte^0x400 = 0
                out = if (r) 1 else 0
                while (true) {}
            }
        """)
        assertEquals(0, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a negated literal in a word comparison is a word`() {
        val bytes = runProgram("""
            fun main() {
                var w: word = 0
                w = w + -1
                var eq: bool = w == -1
                var neg: bool = w < 0
                var out: ubyte^0x400 = 0
                out = if (eq && neg) 1 else 0
                while (true) {}
            }
        """)
        assertEquals(1, bytes[0].toInt() and 0xFF)
    }

    @Test fun `nested short-circuit logical expressions compile and evaluate on 6502`() {
        val bytes = runProgram("""
            var hits: ubyte = 0
            fun bumpTrue(): bool {
                hits++
                return true
            }
            fun checkDelim(stopCrLf: bool, b: ubyte): bool {
                return stopCrLf && (b == 0x0d || b == 0x0a)
            }
            fun main() {
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                var out3: ubyte^0x403 = 0
                var out4: ubyte^0x404 = 0
                var out5: ubyte^0x405 = 0
                out0 = if (checkDelim(true, 0x0a)) 1 else 0
                out1 = if (checkDelim(true, 0x41)) 1 else 0
                out2 = if (checkDelim(false, 0x0d)) 1 else 0
                out3 = if (false && (bumpTrue() || true)) 1 else 0
                out4 = if (true || (bumpTrue() && false)) 1 else 0
                out5 = hits
                while (true) {}
            }
        """)
        assertEquals(1, bytes[0].toInt() and 0xFF)
        assertEquals(0, bytes[1].toInt() and 0xFF)
        assertEquals(0, bytes[2].toInt() and 0xFF)
        assertEquals(0, bytes[3].toInt() and 0xFF)
        assertEquals(1, bytes[4].toInt() and 0xFF)
        assertEquals(0, bytes[5].toInt() and 0xFF)
    }
}
