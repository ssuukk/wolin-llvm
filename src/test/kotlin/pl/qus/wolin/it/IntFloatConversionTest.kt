package pl.qus.wolin.it

import kotlin.test.Test
import kotlin.test.assertEquals

/** Integer/float conversions on the real 6502. */
class IntFloatConversionTest {

    @Test fun `fractional values truncate and out-of-range values saturate`() {
        val bytes = runProgram(
            """
            fun main() {
                var f: float = -3.9
                var b: byte = f.toByte()
                var z: ubyte = f.toUbyte()
                var low: float = -300.5
                var sb: byte = low.toByte()
                var g: float = 300.5
                var u: ubyte = g.toUbyte()
                var midf: float = 130.5
                var midb: ubyte = midf.toUbyte()
                var wide: float = 40000.0
                var widew: uword = wide.toUword()
                var ok: bool = b == -3 && z == 0 && sb == -128 && u == 255 && midb == 130 && widew == 40000
                var out: ubyte^0x400 = 0
                out = if (ok) 1 else 0
                while (true) {}
            }
            """.trimIndent()
        )
        assertEquals(1, bytes[0].toInt() and 0xFF)
    }

    @Test fun `nan converts to zero`() {
        val bytes = runProgram(
            """
            fun main() {
                var z: float = .0
                var nan: float = z / z
                var v: ubyte = nan.toUbyte()
                var out: ubyte^0x400 = 0
                out = if (v == 0) 1 else 0
                while (true) {}
            }
            """.trimIndent()
        )
        assertEquals(1, bytes[0].toInt() and 0xFF)
    }

    @Test fun `32-bit saturation returns the exact bound`() {
        val bytes = runProgram(
            """
            fun main() {
                var inf: float = 1.0 / .0
                var d: dword = inf.toDword()
                var u: udword = inf.toUdword()
                var big: float = 3.0e9
                var mid: udword = big.toUdword()
                var near: float = 4.29496704e9
                var top: udword = near.toUdword()
                var screen: ubyte[16]^0x400
                screen[0] = if (d == 2147483647) 1 else 0
                screen[1] = if (u == 4294967295) 1 else 0
                screen[2] = if (mid == 3000000000) 1 else 0
                screen[3] = if (top == 4294967040) 1 else 0
                while (true) {}
            }
            """.trimIndent()
        )
        assertEquals(1, bytes[0].toInt() and 0xFF)
        assertEquals(1, bytes[1].toInt() and 0xFF)
        assertEquals(1, bytes[2].toInt() and 0xFF)
        assertEquals(1, bytes[3].toInt() and 0xFF)
    }
}
