package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Structs on the real 6502: packed fields, array strides, and fixed storage. */
class StructTest {

    @Test fun `a global struct field holds its value`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
                var y: uword
            }
            var p: P
            fun main() {
                p.y = 4660
                var out: ubyte^0x400 = 0
                out = p.y.toUbyte()
                while (true) {}
            }
        """)
        assertEquals(0x34, bytes[0].toInt() and 0xFF)
    }

    @Test fun `an array of structs stores fields at the element stride`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
                var y: ubyte
            }
            var ps: P[ubyte, 4]
            fun main() {
                ps[2].x = 42
                ps[2].y = 7
                var out: ubyte^0x400 = 0
                out = ps[2].x
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }

    @Test fun `an unaligned uword field reads back`() {
        val bytes = runProgram("""
            struct P {
                var a: ubyte
                var b: uword
            }
            var ps: P[ubyte, 4]
            fun main() {
                ps[0].b = 0x1234
                var out: ubyte^0x400 = 0
                out = ps[0].b.toUbyte()
                while (true) {}
            }
        """)
        assertEquals(0x34, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a local struct is writable`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
            }
            fun main() {
                var p: P
                p.x = 42
                var out: ubyte^0x400 = 0
                out = p.x
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a fixed-address struct writes its field directly`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
            }
            var p: P^0x3000
            fun main() {
                p.x = 42
                var out: ubyte^0x400 = 0
                out = p.x
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a fixed-address array of structs writes element fields`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
                var y: ubyte
            }
            var ps: P[ubyte, 4]^0x3000
            fun main() {
                ps[2].y = 42
                var out: ubyte^0x400 = 0
                out = ps[2].y
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }

    @Test fun `global nested struct defaults and array fields run`() {
        val bytes = runProgram("""
            struct Inner {
                var x: ubyte = 3
            }
            struct Outer {
                var inner: Inner
                var arr: ubyte[4] = [7, 8]
            }
            var o: Outer
            fun main() {
                o.inner.x = o.inner.x + 1
                o.arr[0] = o.arr[0] + 1
                var out: ubyte^0x400 = 0
                out = o.inner.x + o.arr[0]
                while (true) {}
            }
        """)
        assertEquals(12, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a local struct and a local array of structs get their defaults`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte = 5
                var y: ubyte
            }
            fun main() {
                var p: P
                p.x = p.x + 1
                var ps: P[ubyte, 2]
                ps[1].x = 2
                ps[1].y = 3
                var out: ubyte^0x400 = 0
                out = p.x + ps[1].x + ps[1].y
                while (true) {}
            }
        """)
        assertEquals(11, bytes[0].toInt() and 0xFF)
    }

    @Test fun `an array field of structs is addressed through the field`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
            }
            struct Line {
                var pts: P[ubyte, 2]
            }
            var l: Line
            fun main() {
                l.pts[1].x = 42
                var out: ubyte^0x400 = 0
                out = l.pts[1].x
                while (true) {}
            }
        """)
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }

    @Test fun `field increment and compound assignment reach memory`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
                var y: uword
            }
            var p: P
            fun main() {
                p.x = 1
                p.x++
                p.y += 2
                var out: ubyte^0x400 = 0
                out = p.y.toUbyte()
                while (true) {}
            }
        """)
        assertEquals(2, bytes[0].toInt() and 0xFF)
    }

    @Test fun `struct parameters read and mutate global, local, nested, and array structs on 6502`() {
        val bytes = runProgram("""
            struct Point {
                var x: ubyte
                var y: ubyte
            }
            struct Box {
                var inner: Point
            }
            impl Point {
                fun sum(): ubyte { return this.x + this.y }
            }
            fun mutate(var p: Point, dx: ubyte) {
                p.x += dx
            }
            fun setOut(out p: Point, y: ubyte) {
                p.y = y
            }
            fun inspect(p: Point): ubyte {
                return p.x + p.sum()
            }
            var g: Point
            var arr: Point[ubyte, 2]
            fun main() {
                var l: Box
                g.x = 10
                g.y = 5
                mutate(g, 3)
                l.inner.x = 20
                setOut(l.inner, 4)
                arr[1].x = 7
                arr[1].y = 2
                mutate(arr[1], 1)

                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                out0 = inspect(g)
                out1 = inspect(l.inner)
                out2 = inspect(arr[1])
                while (true) {}
            }
        """)
        assertEquals(31, bytes[0].toInt() and 0xFF) // 13 + (13 + 5)
        assertEquals(44, bytes[1].toInt() and 0xFF) // 20 + (20 + 4)
        assertEquals(18, bytes[2].toInt() and 0xFF) // 8 + (8 + 2)
    }

    @Test fun `a global struct array list initialiser runs on 6502`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte
                var y: ubyte
            }
            var ps: P[ubyte, 2] = [[10, 20], [30, 40]]
            fun main() {
                var out: ubyte^0x400 = 0
                out = ps[1].x + ps[1].y
                while (true) {}
            }
        """)
        assertEquals(70, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a local struct array list initialiser keeps defaults and explicit fields`() {
        val bytes = runProgram("""
            struct P {
                var x: ubyte = 5
                var y: ubyte = 3
            }
            fun main() {
                var ps: P[ubyte, 2] = [[9]]
                var out: ubyte^0x400 = 0
                out = ps[0].x + ps[0].y + ps[1].x
                while (true) {}
            }
        """)
        assertEquals(17, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a nested struct array list initialiser runs on 6502`() {
        val bytes = runProgram("""
            struct I {
                var x: ubyte
            }
            struct O {
                var i: I
                var y: ubyte
            }
            var os: O[ubyte, 1] = [[[7], 8]]
            fun main() {
                var out: ubyte^0x400 = 0
                out = os[0].i.x + os[0].y
                while (true) {}
            }
        """)
        assertEquals(15, bytes[0].toInt() and 0xFF)
    }
}
