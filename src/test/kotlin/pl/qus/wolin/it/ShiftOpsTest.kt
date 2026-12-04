package pl.qus.wolin.it

import kotlin.test.Test
import kotlin.test.assertEquals

class ShiftOpsTest {
    @Test fun `shifts run on the real 6502`() {
        val bytes = runProgram(
            """
            fun main() {
                var n: ubyte = 3
                var x: ubyte = 1 shl n
                var y: ubyte = 0x80 shl 1
                var z: ubyte = 0x81 ushr 1
                var s: byte = -2 shr 1
                var m: ubyte = 8
                var w: ubyte = 1 shl m
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                var out3: byte^0x403 = 0
                var out4: ubyte^0x404 = 0
                out0 = x
                out1 = y
                out2 = z
                out3 = s
                out4 = w
                while (true) {}
            }
            """.trimIndent(),
        )
        assertEquals(8, bytes[0].toInt() and 0xFF)      // 1 shl 3
        assertEquals(0, bytes[1].toInt() and 0xFF)      // 0x80 shl 1 wraps out
        assertEquals(0x40, bytes[2].toInt() and 0xFF)   // 0x81 ushr 1
        assertEquals(0xFF, bytes[3].toInt() and 0xFF)   // -2 shr 1 is -1
        assertEquals(1, bytes[4].toInt() and 0xFF)      // count 8 masks to 0
    }
}
