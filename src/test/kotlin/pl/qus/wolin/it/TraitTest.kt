package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Static methods on real 6502 storage: global, local, array, fixed address. */
class TraitTest {

    @Test fun `a global struct method reads its field`() {
        val bytes = runProgram(
            """
            struct P { var x: ubyte }
            impl P { fun get(): ubyte { return this.x } }
            var p: P
            fun main() {
                p.x = 42
                var out: ubyte^0x400 = 0
                out = p.get()
                while (true) {}
            }
            """
        )
        assertEquals(42, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a method mutates a local struct`() {
        val bytes = runProgram(
            """
            struct P { var x: ubyte }
            impl P {
                fun bump() { this.x++ }
                fun get(): ubyte { return this.x }
            }
            fun main() {
                var p: P
                p.x = 7
                p.bump()
                var out: ubyte^0x400 = 0
                out = p.get()
                while (true) {}
            }
            """
        )
        assertEquals(8, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a method works on an array element`() {
        val bytes = runProgram(
            """
            struct P { var x: ubyte }
            impl P {
                fun bump() { this.x++ }
                fun get(): ubyte { return this.x }
            }
            var ps: P[ubyte, 4]
            fun main() {
                ps[2].x = 5
                ps[2].bump()
                var out: ubyte^0x400 = 0
                out = ps[2].get()
                while (true) {}
            }
            """
        )
        assertEquals(6, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a method works on a fixed-address struct`() {
        val bytes = runProgram(
            """
            struct P { var x: ubyte }
            impl P {
                fun bump() { this.x++ }
                fun get(): ubyte { return this.x }
            }
            var p: P^0x3000
            fun main() {
                p.x = 9
                p.bump()
                var out: ubyte^0x400 = 0
                out = p.get()
                while (true) {}
            }
            """
        )
        assertEquals(10, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a default trait method runs`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): ubyte { return this.w * this.h } }
            struct R { var w: ubyte; var h: ubyte }
            impl R : Shape { }
            var r: R
            fun main() {
                r.w = 3
                r.h = 4
                var out: ubyte^0x400 = 0
                out = r.area()
                while (true) {}
            }
            """
        )
        assertEquals(12, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a method takes an argument and returns a value`() {
        val bytes = runProgram(
            """
            struct P { var x: ubyte }
            impl P { fun add(n: ubyte): ubyte { this.x += n; return this.x } }
            var p: P
            fun main() {
                p.x = 1
                var out: ubyte^0x400 = 0
                out = p.add(4)
                while (true) {}
            }
            """
        )
        assertEquals(5, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a method calls another method on this`() {
        val bytes = runProgram(
            """
            struct P { var x: ubyte }
            impl P {
                fun a(): ubyte { return 3 }
                fun b(): ubyte { return this.a() }
            }
            var p: P
            fun main() {
                var out: ubyte^0x400 = 0
                out = p.b()
                while (true) {}
            }
            """
        )
        assertEquals(3, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a dyn trait dispatches at runtime`() {
        val bytes = runProgram(
            """
            trait Shape {
                fun area(): uword
                fun tag(): ubyte
                fun name(): ubyte { return 7 }
            }
            struct Rect { var w: ubyte; var h: ubyte }
            struct Circle { var r: ubyte }
            impl Rect : Shape {
                fun area(): uword { return this.w.toUword() * this.h.toUword() }
                fun tag(): ubyte { return 1 }
            }
            impl Circle : Shape {
                fun area(): uword { return this.r.toUword() * this.r.toUword() }
                fun tag(): ubyte { return 2 }
            }
            var rect: Rect
            var circle: Circle
            var shapes: Shape[ubyte, 2]
            var first: Shape = rect
            fun main() {
                rect.w = 2
                rect.h = 3
                circle.r = 4
                shapes[0] = rect
                shapes[1] = circle
                var s: Shape = rect
                var sum: uword = s.area()
                sum += shapes[1].area()
                sum += shapes[0].tag().toUword()
                sum += first.area()
                sum += shapes[1].name().toUword()
                var out: ubyte^0x400 = 0
                out = sum.toUbyte()
                while (true) {}
            }
            """
        )
        // 6 + 16 + 1 + 6 + 7 = 36
        assertEquals(36, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a dyn trait can be rebound to another struct`() {
        val bytes = runProgram(
            """
            trait Sized { fun size(): ubyte }
            struct A { var n: ubyte }
            struct B { var n: ubyte }
            impl A : Sized { fun size(): ubyte { return this.n + 10 } }
            impl B : Sized { fun size(): ubyte { return this.n + 20 } }
            var a: A
            var b: B
            fun main() {
                a.n = 1
                b.n = 2
                var s: Sized = a
                s = b
                var t: Sized = s
                var out: ubyte^0x400 = 0
                out = t.size()
                while (true) {}
            }
            """
        )
        assertEquals(22, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a dyn trait works on a fixed-address struct and as a parameter`() {
        val bytes = runProgram(
            """
            trait P { fun bump(): ubyte }
            struct H { var x: ubyte }
            impl H : P { fun bump(): ubyte { this.x++; return this.x } }
            var h: H^0x3000
            fun call(s: P): ubyte { return s.bump() }
            fun main() {
                h.x = 9
                var s: P = h
                var out: ubyte^0x400 = 0
                out = call(s)
                while (true) {}
            }
            """
        )
        assertEquals(10, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a trait-returning call in a loop keeps working`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            var r: R
            fun pick(): Shape { return r }
            fun main() {
                r.w = 7
                var total: uword = 0
                var i: uword = 0
                while (i < 500) {
                    var s: Shape = pick()
                    total = total + s.area()
                    i = i + 1
                }
                var out: ubyte^0x400 = 0
                out = total.toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals((7 * 500) % 256, bytes[0].toInt() and 0xFF)
    }

    @Test fun `two live trait values do not alias`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            struct Q { var v: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            impl Q : Shape { fun area(): uword { return this.v.toUword() } }
            var r: R
            var q: Q
            fun pickR(): Shape { return r }
            fun pickQ(): Shape { return q }
            fun main() {
                r.w = 3
                q.v = 5
                var a: Shape = pickR()
                var b: Shape = pickQ()
                var out: ubyte^0x400 = 0
                out = (a.area() * 10 + b.area()).toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(35, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a discarded trait-returning call still runs`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            var r: R
            var sideEffect: ubyte = 0
            fun pick(): Shape {
                sideEffect = sideEffect + 1
                return r
            }
            fun main() {
                r.w = 4
                pick()
                var out: ubyte^0x400 = 0
                out = sideEffect
                while (true) {}
            }
            """
        )
        assertEquals(1, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a trait method can return a trait value`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            trait Holder { fun held(): Shape }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            impl R : Holder { fun held(): Shape { return this } }
            var r: R
            fun main() {
                r.w = 9
                var h: Holder = r
                var s: Shape = h.held()
                var out: ubyte^0x400 = 0
                out = s.area().toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(9, bytes[0].toInt() and 0xFF)
    }

    @Test fun `an if-expression of structs unifies to the trait type`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            struct Q { var v: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            impl Q : Shape { fun area(): uword { return this.v.toUword() } }
            var r: R
            var q: Q
            fun pick(c: bool): Shape { return if (c) r else q }
            fun main() {
                r.w = 3
                q.v = 5
                var s: Shape = pick(true)
                var t: Shape = pick(false)
                var out: ubyte^0x400 = 0
                out = (s.area() * 10 + t.area()).toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(35, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a trait-returning call in a receiver position works`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            trait Holder { fun held(): Shape }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            impl R : Holder { fun held(): Shape { return this } }
            var r: R
            fun pickHolder(): Holder { return r }
            fun main() {
                r.w = 6
                var s: Shape = pickHolder().held()
                var out: ubyte^0x400 = 0
                out = s.area().toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(6, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a default body calls the implementor's own method`() {
        val bytes = runProgram(
            """
            trait Shape {
                fun area(): uword
                fun twice(): uword { return this.area() * 2 }
            }
            struct A { var w: ubyte }
            struct B { var w: ubyte
                       var h: ubyte }
            impl A : Shape { fun area(): uword { return this.w.toUword() } }
            impl B : Shape { fun area(): uword { return this.w.toUword() * this.h.toUword() } }
            var a: A
            var b: B
            var shapes: Shape[ubyte, 2]
            fun main() {
                a.w = 3
                b.w = 3
                b.h = 4
                shapes[0] = a
                shapes[1] = b
                var out: ubyte^0x400 = 0
                out = (shapes[0].twice() + shapes[1].twice()).toUbyte()
                while (true) {}
            }
            """
        )
        // A.twice = 3 * 2 = 6, B.twice = (3 * 4) * 2 = 24 -> 30.
        assertEquals(30, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a default body reads the right field offset`() {
        val bytes = runProgram(
            """
            trait HasValue { fun value(): ubyte { return this.v } }
            struct P { var pad: ubyte
                       var v: ubyte }
            struct Q { var v: ubyte }
            impl P : HasValue { }
            impl Q : HasValue { }
            var p: P
            var q: Q
            var values: HasValue[ubyte, 2]
            fun main() {
                p.pad = 200
                p.v = 7
                q.v = 9
                values[0] = p
                values[1] = q
                var out: ubyte^0x400 = 0
                out = values[0].value() + values[1].value()
                while (true) {}
            }
            """
        )
        // `v` is at offset 1 in P and offset 0 in Q.
        assertEquals(16, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a struct holds a trait field after another field`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            struct Box { var tag: ubyte
                         var shape: Shape }
            var b: Box
            var r: R
            fun main() {
                r.w = 4
                b.tag = 7
                b.shape = r
                var out: ubyte^0x400 = 0
                out = (b.shape.area() + b.tag.toUword()).toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(11, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a struct field takes a trait-returning call`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            struct Box { var tag: ubyte
                         var shape: Shape }
            var b: Box
            var r: R
            fun pick(): Shape { return r }
            fun main() {
                r.w = 5
                b.tag = 2
                b.shape = pick()
                var out: ubyte^0x400 = 0
                out = (b.shape.area() * b.tag.toUword()).toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(10, bytes[0].toInt() and 0xFF)
    }

    @Test fun `an array of structs holds trait values`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            struct Box { var tag: ubyte
                         var shape: Shape }
            var boxes: Box[ubyte, 2]
            var r: R
            fun main() {
                r.w = 6
                boxes[1].tag = 3
                boxes[1].shape = r
                var out: ubyte^0x400 = 0
                out = (boxes[1].shape.area() + boxes[1].tag.toUword()).toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(9, bytes[0].toInt() and 0xFF)
    }

    @Test fun `a function literal may return a trait value`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            var r: R
            fun pick(): Shape { return r }
            fun main() {
                r.w = 8
                var f: () -> Shape = { pick() }
                var s: Shape = f()
                var out: ubyte^0x400 = 0
                out = s.area().toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(8, bytes[0].toInt() and 0xFF)
    }

    @Test fun `supertraits, upcasting, and direct struct to trait args execute on 6502`() {
        val bytes = runProgram(
            """
            trait Base { fun tag(): ubyte { return 100 } }
            trait Reader : Base { fun read(): ubyte }
            trait Writer : Base { fun write(v: ubyte) }
            trait IoStream : Reader, Writer { fun flush(): ubyte }
            struct File { var data: ubyte }
            impl File : IoStream {
                fun read(): ubyte { return this.data }
                fun write(v: ubyte) { this.data += v }
                fun flush(): ubyte { return this.data + 1 }
            }
            fun readThrough(r: Reader): ubyte { return r.read() + r.tag() }
            fun asWriter(io: IoStream): Writer { return io }
            var f: File
            fun main() {
                f.data = 10
                var io: IoStream = f
                var w: Writer = asWriter(io)
                w.write(5)
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                out0 = readThrough(io)
                out1 = readThrough(f)
                out2 = io.flush()
                while (true) {}
            }
            """
        )
        assertEquals(115, bytes[0].toInt() and 0xFF) // 15 + 100
        assertEquals(115, bytes[1].toInt() and 0xFF) // 15 + 100
        assertEquals(16, bytes[2].toInt() and 0xFF)  // 15 + 1
    }

    @Test fun `separate trait impls with overlapping signatures dispatch distinctly on 6502`() {
        val bytes = runProgram(
            """
            trait Reader { fun read(): ubyte; fun close(): ubyte }
            trait Writer { fun write(b: ubyte); fun close(): ubyte }
            struct File { var state: ubyte }
            impl File : Reader {
                fun read(): ubyte { return this.state }
                fun close(): ubyte { this.state += 1; return 10 }
            }
            impl File : Writer {
                fun write(b: ubyte) { this.state += b }
                fun close(): ubyte { this.state += 2; return 20 }
            }
            var f: File
            fun main() {
                f.state = 5
                var r: Reader = f
                var w: Writer = f
                w.write(3)
                var rc: ubyte = r.close()
                var wc: ubyte = w.close()
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                out0 = rc
                out1 = wc
                out2 = f.read()
                while (true) {}
            }
            """
        )
        assertEquals(10, bytes[0].toInt() and 0xFF)
        assertEquals(20, bytes[1].toInt() and 0xFF)
        assertEquals(11, bytes[2].toInt() and 0xFF) // 5 + 3 + 1 + 2
    }

    @Test fun `a trait downcast checks concrete types and reads and writes cast fields`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): ubyte }
            struct Rect { var w: ubyte; var h: ubyte }
            impl Rect : Shape { fun area(): ubyte { return this.w * this.h } }
            struct Square { var side: ubyte }
            impl Square : Shape { fun area(): ubyte { return this.side * this.side } }
            var r: Rect
            var sq: Square
            fun main() {
                r.w = 3
                r.h = 4
                sq.side = 5
                var a: Shape = r
                var b: Shape = sq
                var out: ubyte^0x400 = 0
                if (a is Rect) {
                    (a as Rect).w = 7
                }
                out = (a as Rect).area()
                if (b !is Rect) {
                    out = out + (b as Square).side
                }
                while (true) {}
            }
            """
        )
        assertEquals(33, bytes[0].toInt() and 0xFF) // 7 * 4 + 5
    }

    @Test fun `a supertrait upcast through as dispatches and downcasts on 6502`() {
        val bytes = runProgram(
            """
            trait Base { fun tag(): ubyte { return 100 } }
            trait Named : Base { fun name(): ubyte }
            struct Labeled { var id: ubyte }
            impl Labeled : Named { fun name(): ubyte { return 7 } }
            var labeled: Labeled
            fun up(n: Named): Base { return n as Base }
            fun main() {
                labeled.id = 3
                var n: Named = labeled
                var b: Base = up(n)
                var out: ubyte^0x400 = 0
                if (b is Labeled) {
                    out = (b as Labeled).id
                }
                out = out + b.tag()
                while (true) {}
            }
            """
        )
        assertEquals(103, bytes[0].toInt() and 0xFF) // 3 + 100
    }
}
