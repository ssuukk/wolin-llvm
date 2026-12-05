package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Inline 6502 assembly and CPU intrinsics on the real 6502. */
class AsmItTest {

    @Test fun `raw asm writes to memory while preserving surrounding Wolin variables`() {
        val bytes = runProgram("""
            fun main() {
                var screen: ubyte[4]^0x400
                var a: ubyte = 10
                var b: ubyte = 20
                nop()
                asm("lda #42\nsta ${'$'}0400\nldx #99\nstx ${'$'}0401")
                screen[2] = a + b
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
        assertEquals(99, bytes[1].toInt() and 0xFF)
        assertEquals(30, bytes[2].toInt() and 0xFF)
    }

    @Test fun `constrained asm computes return value in A`() {
        val bytes = runProgram("""
            fun doubleByte(x: ubyte): ubyte {
                val r: ubyte = asm("asl", "=a,0", x)
                return r
            }

            fun main() {
                var out: ubyte^0x400 = 0
                out = doubleByte(21)
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }
}
