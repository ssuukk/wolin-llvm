package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Flexible `T[]` array views and `slice(arr, offset)` on the real 6502. */
class ArraySliceItTest {

    @Test fun `helper taking unsized array view works on fixed, RAM, and sliced rows`() {
        val bytes = runProgram("""
            fun fill(buf: ubyte[], count: ubyte, v: ubyte) {
                var i: ubyte = 0
                while (i < count) {
                    buf[i] = v
                    i++
                }
            }

            var ram: ubyte[4] = [1, 2, 3, 4]
            var screen: ubyte[16]^0x400

            fun main() {
                fill(screen, 4, 11)
                fill(slice(screen, 4), 4, 22)
                val row: ubyte[] = slice(screen, 8)
                fill(row, 4, 33)
                fill(ram, 4, 44)
                screen[12] = ram[0]
                screen[13] = ram[3]
                while (true) {}
            }
        """)
        assertEquals(11, bytes[0].toInt() and 0xFF)
        assertEquals(11, bytes[3].toInt() and 0xFF)
        assertEquals(22, bytes[4].toInt() and 0xFF)
        assertEquals(22, bytes[7].toInt() and 0xFF)
        assertEquals(33, bytes[8].toInt() and 0xFF)
        assertEquals(33, bytes[11].toInt() and 0xFF)
        assertEquals(44, bytes[12].toInt() and 0xFF)
        assertEquals(44, bytes[13].toInt() and 0xFF)
    }

    @Test fun `slice works on struct arrays`() {
        val bytes = runProgram("""
            struct Item { var a: ubyte; var b: ubyte }
            var items: Item[4]

            fun setFirst(view: Item[], a: ubyte, b: ubyte) {
                view[0].a = a
                view[0].b = b
            }

            fun main() {
                var screen: ubyte[4]^0x400
                setFirst(slice(items, 2), 77, 88)
                screen[0] = items[2].a
                screen[1] = items[2].b
                while (true) {}
            }
        """)
        assertEquals(77, bytes[0].toInt() and 0xFF)
        assertEquals(88, bytes[1].toInt() and 0xFF)
    }
}
