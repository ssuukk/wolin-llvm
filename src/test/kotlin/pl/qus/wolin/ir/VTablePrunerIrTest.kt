package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VTablePrunerIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")

    @Test fun `unused trait method slots are nulled while dynamically called slots stay live`() {
        val out = ir("""
            trait Device {
                fun read(): ubyte
                fun write(b: ubyte)
                fun flush()
            }
            struct Serial { var v: ubyte }
            impl Serial : Device {
                fun read(): ubyte { return this.v }
                fun write(b: ubyte) { this.v = b }
                fun flush() {}
            }
            var ser: Serial
            fun writeOne(d: Device, b: ubyte) { d.write(b) }
            fun deadCaller(d: Device) { d.flush() }
            fun main() {
                // Static call to read() does not keep its vtable slot live.
                val x: ubyte = ser.read()
                writeOne(ser, x)
                while (true) {}
            }
        """.trimIndent())
        assertTrue(
            out.contains("@\"vt.t.Serial.Device\" = constant [3 x ptr] [ptr null, ptr @\"t.Serial.write\$u8\", ptr null]"),
            out,
        )
    }

    @Test fun `struct never coerced to trait has all vtable slots nulled`() {
        val out = ir("""
            trait Shape { fun area(): uword }
            struct Used { var w: ubyte }
            struct ConcreteOnly { var w: ubyte }
            impl Used : Shape { fun area(): uword { return this.w.toUword() } }
            impl ConcreteOnly : Shape { fun area(): uword { return this.w.toUword() } }
            var u: Used
            var c: ConcreteOnly
            fun measure(s: Shape): uword { return s.area() }
            fun main() {
                val a: uword = measure(u) + c.area()
                while (true) {}
            }
        """.trimIndent())
        assertTrue(
            out.contains("@\"vt.t.Used.Shape\" = constant [1 x ptr] [ptr @\"t.Used.area\$\"]"),
            out,
        )
        assertTrue(
            out.contains("@\"vt.t.ConcreteOnly.Shape\" = constant [1 x ptr] [ptr null]"),
            out,
        )
    }

    @Test fun `supertrait upcast propagates liveness to target ancestor vtable and nulls unused ancestors`() {
        val out = ir("""
            trait Reader { fun read(): ubyte }
            trait Writer { fun write(b: ubyte) }
            trait IoStream : Reader, Writer { fun flush() }
            struct File { var fd: ubyte }
            impl File : IoStream {
                fun read(): ubyte { return this.fd }
                fun write(b: ubyte) {}
                fun flush() {}
            }
            var f: File
            fun useReader(r: Reader): ubyte { return r.read() }
            fun main() {
                var io: IoStream = f
                var a: ubyte = useReader(io)
                while (true) {}
            }
        """.trimIndent())
        // IoStream is upcast only to Reader; no method is called directly on IoStream,
        // and Writer is never upcast to.
        assertTrue(
            out.contains(
                "@\"vt.t.File.IoStream\" = constant [5 x ptr] [ptr null, ptr null, ptr null, ptr @\"vt.t.File.Reader\", ptr null]",
            ),
            out,
        )
        assertTrue(
            out.contains("@\"vt.t.File.Reader\" = constant [1 x ptr] [ptr @\"t.File.read\$\"]"),
            out,
        )
        assertTrue(
            out.contains("@\"vt.t.File.Writer\" = constant [1 x ptr] [ptr null]"),
            out,
        )
    }

    @Test fun `transitive dynamic dispatch through closure, default arg, and interrupt stays live`() {
        val out = ir("""
            trait Hook {
                fun onTick()
                fun unused()
            }
            struct Timer { var n: ubyte }
            impl Timer : Hook {
                fun onTick() { this.n++ }
                fun unused() {}
            }
            var t: Timer
            fun fire(h: Hook = t) {
                val cb: () -> unit = { h.onTick() }
                cb()
            }
            interrupt fun irq() {
                fire()
            }
            fun main() {
                while (true) {}
            }
        """.trimIndent())
        assertTrue(
            out.contains("@\"vt.t.Timer.Hook\" = constant [2 x ptr] [ptr @\"t.Timer.onTick\$\", ptr null]"),
            out,
        )
    }

    @Test fun `library module without main keeps all vtable slots populated`() {
        val out = ir("""
            trait Shape {
                fun area(): uword
                fun name(): string { return "s" }
            }
            struct R { var w: ubyte }
            impl R : Shape {
                fun area(): uword { return this.w.toUword() }
            }
        """.trimIndent())
        assertFalse(out.contains("ptr null"), out)
        assertTrue(
            out.contains("@\"vt.t.R.Shape\" = constant [2 x ptr] [ptr @\"t.R.area\$\", ptr @\"t.R.name\$\"]"),
            out,
        )
    }

    @Test fun `single live implementor keeps direct static default without shared thunk`() {
        val out = ir("""
            trait Counter {
                fun step(): ubyte
                fun sumN(n: ubyte): ubyte {
                    var i: ubyte = 0
                    var acc: ubyte = 0
                    while (i < n) {
                        acc += this.step()
                        i++
                    }
                    return acc
                }
            }
            struct A { var v: ubyte }
            struct Unused { var v: ubyte }
            impl A : Counter { fun step(): ubyte { return this.v } }
            impl Unused : Counter { fun step(): ubyte { return this.v } }
            var a: A
            fun main() {
                val r: ubyte = a.sumN(3)
                while (true) {}
            }
        """.trimIndent())
        assertFalse(out.contains("__trait_default\$"), out)
        // A is never coerced to Counter and has only 1 live inheritor, so vtable stays null.
        assertTrue(out.contains("@\"vt.t.A.Counter\" = constant [2 x ptr] [ptr null, ptr null]"), out)
    }

    @Test fun `two live implementors share one default body with tail-call thunks and keep callee vtable slot live`() {
        val out = ir("""
            trait Counter {
                fun step(): ubyte
                fun unused(): ubyte { return 99 }
                noinline fun sumN(n: ubyte): ubyte {
                    var i: ubyte = 0
                    var acc: ubyte = 0
                    while (i < n) {
                        acc += this.step()
                        i++
                    }
                    return acc
                }
            }
            struct A { var v: ubyte }
            struct B { var v: ubyte }
            impl A : Counter { fun step(): ubyte { return this.v } }
            impl B : Counter { fun step(): ubyte { return this.v + 1 } }
            var a: A
            var b: B
            fun main() {
                // Both calls are static, yet sharing sumN makes A.step and B.step live in their vtables,
                // while unused() remains nulled!
                val r: ubyte = a.sumN(3) + b.sumN(4)
                while (true) {}
            }
        """.trimIndent())
        assertTrue(
            out.contains("define i8 @\"t.__trait_default\$Counter\$sumN\$T7_Counter\$u8\"(ptr %__self_data, i8 %n, ptr %__self_vt) #0"),
            out,
        )
        assertTrue(out.contains("attributes #0 = { noinline }"), out)
        // Both implementors emit stack-free tail-call thunks forwarding to the single shared default.
        val aFn = out.substringAfter("define i8 @\"t.A.sumN\$u8\"(ptr %this, i8 %n)").substringBefore("\n}")
        val bFn = out.substringAfter("define i8 @\"t.B.sumN\$u8\"(ptr %this, i8 %n)").substringBefore("\n}")
        assertFalse(aFn.contains("alloca"), aFn)
        assertFalse(bFn.contains("alloca"), bFn)
        assertTrue(
            aFn.contains("tail call i8 @\"t.__trait_default\$Counter\$sumN\$T7_Counter\$u8\"(ptr %this, i8 %n, ptr @\"vt.t.A.Counter\")"),
            aFn,
        )
        assertTrue(
            bFn.contains("tail call i8 @\"t.__trait_default\$Counter\$sumN\$T7_Counter\$u8\"(ptr %this, i8 %n, ptr @\"vt.t.B.Counter\")"),
            bFn,
        )
        // RTA pass 2 kept slot 0 (step) live in both vtables, while slots 1 (unused) and 2 (sumN) stayed null!
        assertTrue(out.contains("@\"vt.t.A.Counter\" = constant [3 x ptr] [ptr @\"t.A.step\$\", ptr null, ptr null]"), out)
        assertTrue(out.contains("@\"vt.t.B.Counter\" = constant [3 x ptr] [ptr @\"t.B.step\$\", ptr null, ptr null]"), out)
    }

    @Test fun `three dynamically dispatched implementors automatically share medium loop default`() {
        val out = ir("""
            trait Counter {
                fun step(): ubyte
                fun sumN(n: ubyte): ubyte {
                    var i: ubyte = 0
                    var acc: ubyte = 0
                    while (i < n) {
                        acc += this.step()
                        i++
                    }
                    return acc
                }
            }
            struct A { var v: ubyte }
            struct B { var v: ubyte }
            struct C { var v: ubyte }
            impl A : Counter { fun step(): ubyte { return this.v } }
            impl B : Counter { fun step(): ubyte { return this.v + 1 } }
            impl C : Counter { fun step(): ubyte { return this.v + 2 } }
            fun run(c: Counter): ubyte { return c.sumN(3) }
            var a: A
            var b: B
            var c: C
            fun main() {
                val r: ubyte = run(a) + run(b) + run(c)
                while (true) {}
            }
        """.trimIndent())
        assertTrue(
            out.contains("define i8 @\"t.__trait_default\$Counter\$sumN\$T7_Counter\$u8\"(ptr %__self_data, i8 %n, ptr %__self_vt) #0"),
            out,
        )
    }

    @Test fun `two static-only implementors of medium loop default stay cloned for direct codegen`() {
        val out = ir("""
            trait Counter {
                fun step(): ubyte
                fun sumN(n: ubyte): ubyte {
                    var i: ubyte = 0
                    var acc: ubyte = 0
                    while (i < n) {
                        acc += this.step()
                        i++
                    }
                    return acc
                }
            }
            struct A { var v: ubyte }
            struct B { var v: ubyte }
            impl A : Counter { fun step(): ubyte { return this.v } }
            impl B : Counter { fun step(): ubyte { return this.v + 1 } }
            var a: A
            var b: B
            fun main() {
                val r: ubyte = a.sumN(3) + b.sumN(4)
                while (true) {}
            }
        """.trimIndent())
        assertFalse(out.contains("__trait_default\$"), out)
    }

    @Test fun `concrete-field mixin default with two implementors falls back to per-impl copies`() {
        val out = ir("""
            trait HasW {
                noinline fun doubleW(): ubyte {
                    var x: ubyte = this.w
                    if (x > 100) return 200
                    return x + x
                }
            }
            struct A { var w: ubyte }
            struct B { var w: ubyte }
            impl A : HasW {}
            impl B : HasW {}
            var a: A
            var b: B
            fun main() {
                val r: ubyte = a.doubleW() + b.doubleW()
                while (true) {}
            }
        """.trimIndent())
        assertFalse(out.contains("__trait_default\$"), out)
    }
}
