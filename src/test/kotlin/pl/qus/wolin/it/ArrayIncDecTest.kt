package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Array element `++`/`--` read-modify-write on the real 6502. */
class ArrayIncDecTest {

    @Test fun `postfix and prefix increment and decrement write back to arrays`() {
        val bytes = runProgram("""
            var arr: ubyte[4] = [10, 20, 30, 40]
            fun main() {
                var screen: ubyte[16]^0x400
                var old1: ubyte = arr[1]++
                var new2: ubyte = ++arr[2]
                var old3: ubyte = arr[3]--
                var idx: ubyte = 0
                var old0: ubyte = arr[idx++]++
                screen[0] = old1
                screen[1] = arr[1]
                screen[2] = new2
                screen[3] = arr[2]
                screen[4] = old3
                screen[5] = arr[3]
                screen[6] = old0
                screen[7] = arr[0]
                screen[8] = idx
                while (true) {}
            }
        """)
        assertEquals(20, bytes[0].toInt() and 0xFF)
        assertEquals(21, bytes[1].toInt() and 0xFF)
        assertEquals(31, bytes[2].toInt() and 0xFF)
        assertEquals(31, bytes[3].toInt() and 0xFF)
        assertEquals(40, bytes[4].toInt() and 0xFF)
        assertEquals(39, bytes[5].toInt() and 0xFF)
        assertEquals(10, bytes[6].toInt() and 0xFF)
        assertEquals(11, bytes[7].toInt() and 0xFF)
        assertEquals(1, bytes[8].toInt() and 0xFF)
    }

    @Test fun `fixed-address array element increment writes directly to memory`() {
        val bytes = runProgram("""
            fun main() {
                var screen: ubyte[8]^0x400
                screen[0] = 41
                screen[0]++
                screen[1] = 10
                --screen[1]
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
        assertEquals(9, bytes[1].toInt() and 0xFF)
    }
}
