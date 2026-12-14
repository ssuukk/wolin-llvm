package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Methods are functions with a hidden receiver pointer. */
class TraitIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")

    @Test fun `a trait value is a pointer but a trait return is an i32`() {
        assertEquals(IrType.Ptr, TypeMapper.ir(WolinType(TypeKind.TRAIT, traitName = "Shape")))
        assertEquals(IrType.I32, TypeMapper.irReturn(WolinType(TypeKind.TRAIT, traitName = "Shape")))
    }

    @Test fun `other types map the same in both`() {
        for (t in listOf(Types.ubyte, Types.uword, Types.string, Types.unit)) {
            assertEquals(TypeMapper.ir(t), TypeMapper.irReturn(t))
        }
    }

    @Test fun `a trait field read yields the field address`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape }\n" +
                "var b: Box\n" +
                "fun main() { var s: Shape = b.shape; while (true) {} }"
        )
        assertTrue(out.contains("getelementptr i8, ptr @t.b, i16 0"), out)
        // The field's address is the trait value, so the cell's contents are
        // read from that address directly. A load that reads through another
        // load would mean the cell's bytes were taken for a pointer.
        val loaded = Regex("""%(\w+) = load """).findAll(out)
            .map { it.groupValues[1] }.toSet()
        val readThrough = Regex("""load \w+, ptr %(\w+)""").findAll(out)
            .map { it.groupValues[1] }.filter { it in loaded }.toList()
        assertTrue(readThrough.isEmpty(), "a load reads through a load:\n$out")
    }

    @Test fun `a trait field assignment writes two pointers`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape }\n" +
                "var b: Box\n" +
                "var r: R\n" +
                "fun main() { b.shape = r; while (true) {} }"
        )
        assertTrue(out.contains("store ptr @t.r, ptr"), out)
        assertTrue(out.contains("store ptr @\"vt.t.R.Shape\", ptr"), out)
    }

    @Test fun `a trait return is a packed i32`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun pick(): Shape { return r }\n" +
                "fun main() { while (true) {} }"
        )
        assertTrue(out.contains("define i32 @\"t.pick\$\"()"), out)
        // Pin the body: an unrelated `ret i32` elsewhere must not satisfy it.
        val body = out.substringAfter("define i32 @\"t.pick\$\"()").substringBefore("}")
        assertTrue(body.contains("ret i32"), out)
    }

    @Test fun `a trait-typed if-expression allocates its branch cells in the entry block`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "struct Q { var v: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "impl Q : Shape { fun area(): uword { return 2 } }\n" +
                "var r: R\n" +
                "var q: Q\n" +
                "fun main() { var s: Shape = if (true) r else q\n while (true) {} }"
        )
        val main = out.substringAfter("define void @\"t.main\"()")
        val entry = main.substringBefore("br ")
        val body = main.substringAfter("br ")
        // The local's cell and one per branch, all in the entry block.
        assertEquals(3, Regex("alloca \\[4 x i8\\]").findAll(entry).count(), out)
        // No cell is allocated at the branch that fills it.
        assertEquals(0, Regex("alloca \\[4 x i8\\]").findAll(body).count(), out)
    }

    @Test fun `a trait method that returns a trait is called as an i32`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "trait Holder { fun held(): Shape }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "impl R : Holder { fun held(): Shape { return this } }\n" +
                "var r: R\n" +
                "fun main() { var h: Holder = r; var s: Shape = h.held(); while (true) {} }"
        )
        assertTrue(out.contains("define i32 @\"t.R.held\$\""), out)
        assertTrue(out.contains("call i32 %"), out)
    }

    @Test fun `a trait-returning call allocates its cell in the entry block`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun pick(): Shape { return r }\n" +
                "fun main() { var i: uword = 0\n" +
                " while (i < 3) { var s: Shape = pick()\n i = i + 1 }\n" +
                " while (true) {} }"
        )
        val main = out.substringAfter("define void @\"t.main\"()")
        val entry = main.substringBefore("br ")
        val body = main.substringAfter("br ")
        // Two cells in the entry block: the local `s`, which holds a trait
        // value, and the cell the call unpacks its result into.
        assertEquals(2, Regex("alloca \\[4 x i8\\]").findAll(entry).count(), out)
        // And no cell is allocated in the loop body.
        assertEquals(0, Regex("alloca \\[4 x i8\\]").findAll(body).count(), out)
    }


    @Test fun `a method is a function with a receiver pointer`() {
        val out = ir(
            "struct P { var x: ubyte }\n" +
                "impl P { fun get(): ubyte { return this.x } }\n" +
                "var p: P\n" +
                "fun main() { while (true) {} }"
        )
        assertTrue(out.contains("define i8 @\"t.P.get\$\"(ptr %this)"), out)
        assertTrue(out.contains("getelementptr i8, ptr %this, i16 0"), out)
    }

    @Test fun `a method call passes the struct address`() {
        val out = ir(
            "struct P { var x: ubyte }\n" +
                "impl P { fun get(): ubyte { return this.x } }\n" +
                "var p: P\n" +
                "fun main() { p.get(); while (true) {} }"
        )
        assertTrue(out.contains("call i8 @\"t.P.get\$\"(ptr @t.p)"), out)
    }

    @Test fun `a method call on an array element passes the element pointer`() {
        val out = ir(
            "struct P { var x: ubyte }\n" +
                "impl P { fun bump() { this.x++ } }\n" +
                "var ps: P[ubyte, 4]\n" +
                "fun main() { ps[2].bump(); while (true) {} }"
        )
        assertTrue(out.contains("getelementptr [1 x i8], ptr @t.ps, i16 2"), out)
        assertTrue(out.contains("call void @\"t.P.bump\$\"(ptr %"), out)
    }

    @Test fun `a default body resolves against the struct it is copied into`() {
        val out = ir(
            "trait Shape { fun area(): uword\n fun twice(): uword { return this.area() * 2 } }\n" +
                "struct A { var w: ubyte }\n" +
                "struct B { var w: ubyte\n var h: ubyte }\n" +
                "impl A : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "impl B : Shape { fun area(): uword { return this.w.toUword() * this.h.toUword() } }\n" +
                "var a: A\nvar b: B\n" +
                "fun main() { while (true) {} }"
        )
        // Each copy of the default body must reach its own implementor's method.
        val a = out.substringAfter("define i16 @\"t.A.twice\$\"").substringBefore("}")
        val b = out.substringAfter("define i16 @\"t.B.twice\$\"").substringBefore("}")
        assertTrue(a.contains("call i16 @\"t.A.area\$\""), a)
        assertTrue(b.contains("call i16 @\"t.B.area\$\""), b)
    }

    @Test fun `a default body reads the field offset of its own struct`() {
        val out = ir(
            "trait HasValue { fun value(): ubyte { return this.v } }\n" +
                "struct P { var pad: ubyte\n var v: ubyte }\n" +
                "struct Q { var v: ubyte }\n" +
                "impl P : HasValue { }\n" +
                "impl Q : HasValue { }\n" +
                "var p: P\nvar q: Q\n" +
                "fun main() { while (true) {} }"
        )
        // `v` is at offset 1 in P and offset 0 in Q; each copy must use its own.
        val p = out.substringAfter("define i8 @\"t.P.value\$\"").substringBefore("}")
        val q = out.substringAfter("define i8 @\"t.Q.value\$\"").substringBefore("}")
        assertTrue(p.contains("i16 1"), p)
        assertTrue(q.contains("i16 0"), q)
    }

    @Test fun `a trait default body is emitted for the implementor`() {
        val out = ir(
            "trait Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { }\n" +
                "var r: R\n" +
                "fun main() { while (true) {} }"
        )
        assertTrue(out.contains("define i16 @\"t.R.area\$\"(ptr %this)"), out)
    }

    @Test fun `a foreign method is declared in the calling module`() {
        val out = ir(
            "struct P { var x: ubyte }\n" +
                "impl P { fun get(): ubyte { return this.x } }\n" +
                "var p: P\n" +
                "fun main() { p.get(); while (true) {} }"
        )
        // A single-file module defines the method; no duplicate declaration.
        assertTrue(!out.contains("declare i8 @\"t.P.get\$\""), out)
    }

    @Test fun `a dyn trait emits a function-pointer vtable`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "var r: R\n" +
                "fun main() { var s: Shape = r; var x: uword = s.area(); while (true) {} }"
        )
        assertTrue(
            out.contains(
                "@\"vt.t.R.Shape\" = constant [1 x ptr] [ptr @\"t.R.area\$\"]",
            ),
            out,
        )
        // The call loads the data pointer and the vtable slot, then calls
        // through the loaded pointer.
        assertTrue(out.contains("load ptr, ptr %"), out)
        assertTrue(out.contains("getelementptr i8, ptr %"), out)
        assertTrue(out.contains("call i16 %"), out)
    }

    @Test fun `a dyn array stores 4-byte cells`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "var rs: R[ubyte, 2]\n" +
                "var shapes: Shape[ubyte, 2]\n" +
                "fun main() { shapes[1] = rs[0]; while (true) {} }"
        )
        assertTrue(out.contains("@\"t.shapes\" = global [2 x [4 x i8]] zeroinitializer"), out)
        assertTrue(out.contains("getelementptr [4 x i8], ptr @t.shapes, i16 1"), out)
    }

    @Test fun `supertrait vtable stores method slots followed by ancestor vtable pointers`() {
        val out = ir(
            """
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
            fun asReader(io: IoStream): Reader { return io }
            fun main() {
                var io: IoStream = f
                var r: Reader = io
                var w: Writer = io
                w.write(1)
                io.flush()
                var a: ubyte = io.read() + useReader(f) + useReader(io) + asReader(io).read()
                io.write(a)
                while (true) {}
            }
            """.trimIndent(),
        )
        assertTrue(
            out.contains(
                "@\"vt.t.File.IoStream\" = constant [5 x ptr] [ptr @\"t.File.read\$\", ptr @\"t.File.write\$u8\", ptr @\"t.File.flush\$\", ptr @\"vt.t.File.Reader\", ptr @\"vt.t.File.Writer\"]",
            ),
            out,
        )
        assertTrue(
            out.contains("@\"vt.t.File.Reader\" = constant [1 x ptr] [ptr @\"t.File.read\$\"]"),
            out,
        )
        // Upcast from IoStream -> Reader loads supertrait vtable at offset 3*2 = 6.
        assertTrue(out.contains("i16 6"), out)
    }

    @Test fun `overlapping methods across separate trait impls emit distinct trait-qualified symbols`() {
        val out = ir(
            """
            trait Reader { fun read(): ubyte; fun close(): ubyte }
            trait Writer { fun write(b: ubyte); fun close(): ubyte }
            struct File { var fd: ubyte }
            impl File : Reader {
                fun read(): ubyte { return this.fd }
                fun close(): ubyte { return 10 }
            }
            impl File : Writer {
                fun write(b: ubyte) {}
                fun close(): ubyte { return 20 }
            }
            var f: File
            fun main() {
                var r: Reader = f
                var w: Writer = f
                var a: ubyte = r.read() + r.close() + w.close() + f.read()
                w.write(a)
                while (true) {}
            }
            """.trimIndent(),
        )
        assertTrue(out.contains("define i8 @\"t.File.read\$\"(ptr %this)"), out)
        assertTrue(out.contains("define i8 @\"t.File.Reader.close\$\"(ptr %this)"), out)
        assertTrue(out.contains("define i8 @\"t.File.Writer.close\$\"(ptr %this)"), out)
        assertTrue(
            out.contains("@\"vt.t.File.Reader\" = constant [2 x ptr] [ptr @\"t.File.read\$\", ptr @\"t.File.Reader.close\$\"]"),
            out,
        )
        assertTrue(
            out.contains("@\"vt.t.File.Writer\" = constant [2 x ptr] [ptr @\"t.File.write\$u8\", ptr @\"t.File.Writer.close\$\"]"),
            out,
        )
    }

    @Test fun `non-trait-returning call with coerced struct argument allocates only one temporary cell`() {
        val out = ir(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            fun measure(s: Shape): uword { return s.area() }
            var r: R
            fun main() {
                var a: uword = measure(r)
                while (true) {}
            }
            """.trimIndent(),
        )
        val mainBody = out.substringAfter("define void @\"t.main\"()").substringBefore("}")
        assertEquals(1, Regex("alloca \\[4 x i8\\]").findAll(mainBody).count(), mainBody)
    }

    @Test fun `trait methods with named enum parameters and return types mangle and dispatch as underlying integers`() {
        val out = ir(
            """
            enum IoErr { OK, FAIL = 9 }
            enum RegAddr : uword { BORDER = 0xd020 }
            trait Channel {
                fun error(): IoErr
                fun apply(err: IoErr, reg: RegAddr): RegAddr
            }
            struct Dev {
                var err: IoErr = IoErr.FAIL
                var reg: RegAddr = RegAddr.BORDER
            }
            impl Dev : Channel {
                fun error(): IoErr { return this.err }
                fun apply(err: IoErr, reg: RegAddr): RegAddr {
                    this.err = err
                    this.reg = reg
                    return this.reg
                }
            }
            var d: Dev
            fun main() {
                var c: Channel = d
                var e: IoErr = c.error()
                var r: RegAddr = c.apply(e, RegAddr.BORDER)
                while (true) {}
            }
            """.trimIndent(),
        )
        assertTrue(out.contains("define i8 @\"t.Dev.error\$\"(ptr %this)"), out)
        assertTrue(out.contains("define i16 @\"t.Dev.apply\$u8\$u16\"(ptr %this, i8 %err, i16 %reg)"), out)
        assertTrue(out.contains("call i8 %"), out)
        assertTrue(out.contains("call i16 %"), out)
    }
}
