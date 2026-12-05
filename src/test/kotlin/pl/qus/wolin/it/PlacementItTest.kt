package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Zero-page placement, section/alignment attributes, and compact array init on the 6502. */
class PlacementItTest {

    @Test fun `zeropage and align place variables correctly on real 6502`() {
        val bytes = runProgram("""
            @zeropage var zpVal: ubyte = 0x5A
            @align(64) var alignedBuf: ubyte[64]

            fun main() {
                var screen: ubyte[4]^0x0400
                var zpPtr: uword = addrOf(zpVal)
                var alPtr: uword = addrOf(alignedBuf)
                screen[0] = zpVal
                screen[1] = (zpPtr & 0xFF).toUbyte()
                screen[2] = (zpPtr shr 8).toUbyte()
                screen[3] = (alPtr & 0x3F).toUbyte()
                while (true) {}
            }
        """)
        assertEquals(0x5A, bytes[0].toInt() and 0xFF)
        val zpAddr = (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
        assertTrue(zpAddr in 0x0022..0x008F, "Expected ZP address in 0x0022..0x008F, got 0x${zpAddr.toString(16)}")
        assertEquals(0, bytes[3].toInt() and 0xFF, "Expected alignedBuf low 6 bits to be 0")
    }

    @Test fun `large fixed-address array init copies all bytes via volatile loop`() {
        val bytes = runProgram("""
            var screen: ubyte[8]^0x0400 = [10, 20, 30, 40, 50, 60, 70, 80]
            fun main() {
                while (true) {}
            }
        """)
        assertEquals(listOf(10, 20, 30, 40, 50, 60, 70, 80), bytes.take(8).map { it.toInt() and 0xFF })
    }
}
