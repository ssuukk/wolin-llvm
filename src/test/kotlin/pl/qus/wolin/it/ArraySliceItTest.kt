package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Flexible `T[]` array views and `slice(arr, offset)` on the real 6502. */
class ArraySliceItTest {

    @Test fun `helper taking unsized array view works on fixed, RAM, and sliced rows`() {
        val bytes = runProgram("""
            fun fill(volatile var buf: ubyte[], count: ubyte, v: ubyte) {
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
                volatile var row: ubyte[] = slice(screen, 8)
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

            fun setFirst(var view: Item[], a: ubyte, b: ubyte) {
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

    @Test fun `single ubyte slice function accepts string, ubyte array, string slice, and template interpolation`() {
        val bytes = runProgram("""
            fun sumBytes(s: ubyte[], maxLen: uword = 0xffff): ubyte {
                var i: uword = 0
                var acc: ubyte = 0
                while (i < maxLen && s[i] != 0) {
                    acc += s[i]
                    i++
                }
                return acc
            }

            var buf: ubyte[8] = "ab"

            fun main() {
                var screen: ubyte[8]^0x400
                screen[0] = sumBytes("ab")
                screen[1] = sumBytes(buf, 8)
                screen[2] = sumBytes(slice("zzab", 2))
                val msg: string = "${'$'}{buf}!"
                screen[3] = msg[0]
                screen[4] = msg[1]
                screen[5] = msg[2]
                screen[6] = msg[3]
                while (true) {}
            }
        """)
        val expectedSum = (('a'.code - 0x20) + ('b'.code - 0x20)) and 0xFF // PETSCII 'a'=$41, 'b'=$42
        assertEquals(expectedSum, bytes[0].toInt() and 0xFF)
        assertEquals(expectedSum, bytes[1].toInt() and 0xFF)
        assertEquals(expectedSum, bytes[2].toInt() and 0xFF)
        assertEquals(0x41, bytes[3].toInt() and 0xFF) // 'a'
        assertEquals(0x42, bytes[4].toInt() and 0xFF) // 'b'
        assertEquals(0x21, bytes[5].toInt() and 0xFF) // '!'
        assertEquals(0x00, bytes[6].toInt() and 0xFF) // NUL
    }
}
