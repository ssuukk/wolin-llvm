package pl.qus.wolin.it

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The control-flow paths of the compiler, proven on the real 6502 under VICE.
 *
 * Every program parks in `while (true) {}` after writing its result, so the
 * emulator stays alive until the memory is read back.
 */
class ControlFlowTest {
    @Test fun `if else takes the else branch`() {
        val bytes = runProgram("""
            fun main() {
                var x: ubyte = 0
                if (1 > 2) { x = 1 } else { x = 2 }
                var out: ubyte^0x400 = 0
                out = x
                while (true) {}
            }
        """)
        assertEquals(2, bytes[0].toInt() and 0xFF)
    }

    @Test fun `while counts to five`() {
        val bytes = runProgram("""
            fun main() {
                var i: ubyte = 0
                while (i < 5) { i = i + 1 }
                var out: ubyte^0x400 = 0
                out = i
                while (true) {}
            }
        """)
        assertEquals(5, bytes[0].toInt() and 0xFF)
    }

    @Test fun `do while runs its body once`() {
        val bytes = runProgram("""
            fun main() {
                var i: ubyte = 0
                do { i = i + 1 } while (i < 5)
                var out0: ubyte^0x400 = 0
                out0 = i
                // The condition is false on entry, so the body runs once before
                // it is tested: a `while` loop would leave j at 5.
                var j: ubyte = 5
                do { j = j + 1 } while (j < 5)
                var out1: ubyte^0x401 = 0
                out1 = j
                while (true) {}
            }
        """)
        assertEquals(5, bytes[0].toInt() and 0xFF)
        assertEquals(6, bytes[1].toInt() and 0xFF)
    }

    @Test fun `break leaves the loop early`() {
        val bytes = runProgram("""
            fun main() {
                var i: ubyte = 0
                while (true) {
                    i = i + 1
                    if (i == 3) { break }
                }
                var out: ubyte^0x400 = 0
                out = i
                while (true) {}
            }
        """)
        assertEquals(3, bytes[0].toInt() and 0xFF)
    }

    @Test fun `continue skips the rest of the body`() {
        val bytes = runProgram("""
            fun main() {
                var i: ubyte = 0
                var n: ubyte = 0
                while (i < 6) {
                    i = i + 1
                    if (i == 3) { continue }
                    n = n + 1
                }
                var out: ubyte^0x400 = 0
                out = n
                while (true) {}
            }
        """)
        assertEquals(5, bytes[0].toInt() and 0xFF)
    }

    @Test fun `when with a subject matches the branch value`() {
        val bytes = runProgram("""
            fun main() {
                var x: ubyte = 2
                var r: ubyte = 0
                when (x) {
                    1 -> { r = 10 }
                    2 -> { r = 20 }
                    else -> { r = 30 }
                }
                var out: ubyte^0x400 = 0
                out = r
                while (true) {}
            }
        """)
        assertEquals(20, bytes[0].toInt() and 0xFF)
    }

    @Test fun `when with conditions matches the first true condition`() {
        val bytes = runProgram("""
            fun main() {
                var x: ubyte = 7
                var r: ubyte = 0
                when {
                    x < 5 -> { r = 1 }
                    x < 9 -> { r = 2 }
                    else -> { r = 3 }
                }
                var out: ubyte^0x400 = 0
                out = r
                while (true) {}
            }
        """)
        assertEquals(2, bytes[0].toInt() and 0xFF)
    }

    @Test fun `when as an expression takes the taken branch's value`() {
        val bytes = runProgram("""
            fun main() {
                var x: ubyte = 2
                var r: ubyte = when (x) {
                    1 -> 10
                    2 -> 20
                    else -> 30
                }
                var out: ubyte^0x400 = 0
                out = r
                while (true) {}
            }
        """)
        assertEquals(20, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a local in an if-expression initialiser runs on the 6502`() {
        val bytes = runProgram("""
            fun main() {
                var x = if (true) { var b: byte = -1; b } else { -2 }
                var out: ubyte^0x400 = 0
                out = x.toUbyte()
                while (true) {}
            }
        """)
        assertEquals(0xFF, bytes[0].toInt() and 0xFF)
    }

    @Test fun `for loops handle ubyte 0 to 255, uword 65535, downTo 0, until, and step without wraparound`() {
        val bytes = runProgram("""
            fun main() {
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                var out3: ubyte^0x403 = 0
                var out4: ubyte^0x404 = 0
                var out5: ubyte^0x405 = 0
                var out6: ubyte^0x406 = 0
                var out7: ubyte^0x407 = 0
                var out8: ubyte^0x408 = 0
                var out9: ubyte^0x409 = 0

                // 0..255 on ubyte must run exactly 256 iterations and terminate
                var count256: uword = 0
                for (i in 0..255) { count256 = count256 + 1 }
                out0 = count256.lo
                out1 = count256.hi

                // 65530..65535 on uword must run 6 iterations and terminate
                var countUw: ubyte = 0
                for (i: uword in 65530..65535) { countUw = countUw + 1 }
                out2 = countUw

                // 10 downTo 0 on ubyte must run 11 iterations and terminate without underflow
                var sumDown: ubyte = 0
                for (i in 10 downTo 0) { sumDown = sumDown + i }
                out3 = sumDown

                // 0 until 5 runs 0..4 (sum = 10)
                var sumUntil: ubyte = 0
                for (i in 0 until 5) { sumUntil = sumUntil + i }
                out4 = sumUntil

                // 250..255 step 10 runs once (250) without wrapping 250 + 10 -> 4
                var countStepWrap: ubyte = 0
                for (i in 250..255 step 10) { countStepWrap = countStepWrap + 1 }
                out5 = countStepWrap

                // 5 downTo 0 step 2 runs 5, 3, 1 (sum = 9)
                var sumDownStep: ubyte = 0
                for (i in 5 downTo 0 step 2) { sumDownStep = sumDownStep + i }
                out6 = sumDownStep

                // Empty ranges execute 0 times
                var emptyCount: ubyte = 0
                for (i in 5..3) { emptyCount = emptyCount + 1 }
                for (i in 5 until 5) { emptyCount = emptyCount + 1 }
                for (i in 3 downTo 5) { emptyCount = emptyCount + 1 }
                out7 = emptyCount

                // Signed byte boundaries with step wrapping past 127 / -128
                var signedCount: ubyte = 0
                for (i: byte in 120..127 step 10) { signedCount = signedCount + 1 }
                for (i: byte in -120 downTo -128 step 10) { signedCount = signedCount + 1 }
                for (i: byte in -2..2) { signedCount = signedCount + 1 }
                out8 = signedCount

                // continue advances loop counter; break exits early; runtime step 0 skips safely
                var ctrlSum: ubyte = 0
                for (i in 1..6) {
                    if (i == 2) { continue }
                    if (i == 5) { break }
                    ctrlSum = ctrlSum + i
                }
                var zeroStep: ubyte = 0
                for (i in 0..10 step zeroStep) { ctrlSum = ctrlSum + 100 }
                out9 = ctrlSum

                while (true) {}
            }
        """)
        assertEquals(0x00, bytes[0].toInt() and 0xFF) // 256.lo
        assertEquals(0x01, bytes[1].toInt() and 0xFF) // 256.hi
        assertEquals(6, bytes[2].toInt() and 0xFF)
        assertEquals(55, bytes[3].toInt() and 0xFF)
        assertEquals(10, bytes[4].toInt() and 0xFF)
        assertEquals(1, bytes[5].toInt() and 0xFF)
        assertEquals(9, bytes[6].toInt() and 0xFF)
        assertEquals(0, bytes[7].toInt() and 0xFF)
        assertEquals(7, bytes[8].toInt() and 0xFF) // 1 + 1 + 5
        assertEquals(8, bytes[9].toInt() and 0xFF) // 1 + 3 + 4
    }

    @Test fun `nested for loops and full uword 0 to 65535 loop terminate accurately on 6502`() {
        val bytes = runProgram("""
            fun main() {
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0

                // Nested loops: 3 * 4 = 12, inner break at x == 2 -> 3 * 2 = 6
                var cells: ubyte = 0
                for (y in 0 until 3) {
                    for (x in 0 until 4) {
                        if (x == 2) { break }
                        cells = cells + 1
                    }
                }
                out0 = cells

                // Full 16-bit uword range 0..65535 (counts 65536 iterations -> wraps uword count to 0, high check via flag)
                var hitMax: ubyte = 0
                for (i: uword in 0..65535) {
                    if (i == 65535) { hitMax = 1 }
                }
                out1 = hitMax

                // 250 until 255 step 10 runs once (250) without wrapping
                var untilWrap: ubyte = 0
                for (i in 250 until 255 step 10) { untilWrap = untilWrap + 1 }
                out2 = untilWrap

                while (true) {}
            }
        """)
        assertEquals(6, bytes[0].toInt() and 0xFF)
        assertEquals(1, bytes[1].toInt() and 0xFF)
        assertEquals(1, bytes[2].toInt() and 0xFF)
    }
}
