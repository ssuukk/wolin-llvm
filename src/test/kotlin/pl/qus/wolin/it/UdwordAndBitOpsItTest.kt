package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class UdwordAndBitOpsItTest {
    @Test fun `32-bit arithmetic, shifts, and conversions run on 6502`() {
        val bytes = runProgram("""
            fun main() {
                var a: udword = 100000
                var b: udword = 23456
                var sum: udword^0x400 = a + b        // 123456 = 0x0001E240
                var s: dword = -100000
                var s2: dword = s + 25000           // -75000 = 0xFFFEDB08
                var negFlag: ubyte^0x404 = if (s2 < 0) 1 else 0
                var lowWord: uword^0x405 = s2.lo
                var conv: udword^0x407 = (400.toUword()).toUdword() shl 16
                while (true) {}
            }
        """.trimIndent())
        val sum = (bytes[0].toInt() and 0xFF) or
            ((bytes[1].toInt() and 0xFF) shl 8) or
            ((bytes[2].toInt() and 0xFF) shl 16) or
            ((bytes[3].toInt() and 0xFF) shl 24)
        assertEquals(123456, sum)
        assertEquals(1, bytes[4].toInt() and 0xFF)
        val lowWord = (bytes[5].toInt() and 0xFF) or ((bytes[6].toInt() and 0xFF) shl 8)
        assertEquals(0xDB08, lowWord)
        val conv = (bytes[7].toInt() and 0xFF) or
            ((bytes[8].toInt() and 0xFF) shl 8) or
            ((bytes[9].toInt() and 0xFF) shl 16) or
            ((bytes[10].toInt() and 0xFF) shl 24)
        assertEquals(400 shl 16, conv)
    }

    @Test fun `32-bit udword and dword format in string templates on 6502`() {
        val bytes = runProgram("""
            fun main() {
                var u: udword = 123456
                var d: dword = -7890
                val s = "${'$'}u/${'$'}d"
                var out: ubyte[16]^0x400 = [0]
                var i: ubyte = 0
                while (s[i] != 0) {
                    out[i] = s[i]
                    i++
                }
                out[i] = 0
                while (true) {}
            }
        """.trimIndent())
        // PETSCII digits '0'..'9' are 0x30..0x39, '/' is 0x2F, '-' is 0x2D.
        val text = StringBuilder()
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v == 0) break
            text.append(v.toChar())
        }
        assertEquals("123456/-7890", text.toString())
    }

    @Test fun `tilde inv rol ror lo hi and uword join run on 6502`() {
        val bytes = runProgram("""
            fun main() {
                var b: ubyte = 0x0f
                var out0: ubyte^0x400 = ~b                  // 0xf0
                var out1: ubyte^0x401 = b.inv()             // 0xf0
                var x: ubyte = 0x81
                var out2: ubyte^0x402 = rol(x)              // 0x03
                var out3: ubyte^0x403 = ror(x)              // 0xc0
                var n: ubyte = 4
                var out4: ubyte^0x404 = rol(0x12.toUbyte(), n) // 0x21
                var w: uword = 0x8001
                var out5: uword^0x405 = ror(w, 1)           // 0xc000
                var d: udword = 0x12345678
                var out7: ubyte^0x407 = d.hi.hi             // 0x12
                var out8: ubyte^0x408 = d.lo.lo             // 0x78
                var out9: uword^0x409 = uword(0xd0, 0x20)   // 0xd020
                while (true) {}
            }
        """.trimIndent())
        assertEquals(0xf0, bytes[0].toInt() and 0xFF)
        assertEquals(0xf0, bytes[1].toInt() and 0xFF)
        assertEquals(0x03, bytes[2].toInt() and 0xFF)
        assertEquals(0xc0, bytes[3].toInt() and 0xFF)
        assertEquals(0x21, bytes[4].toInt() and 0xFF)
        assertEquals(0xc000, (bytes[5].toInt() and 0xFF) or ((bytes[6].toInt() and 0xFF) shl 8))
        assertEquals(0x12, bytes[7].toInt() and 0xFF)
        assertEquals(0x78, bytes[8].toInt() and 0xFF)
        assertEquals(0xd020, (bytes[9].toInt() and 0xFF) or ((bytes[10].toInt() and 0xFF) shl 8))
    }
}
