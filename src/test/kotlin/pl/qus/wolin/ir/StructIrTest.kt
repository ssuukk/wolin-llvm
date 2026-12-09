package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

/** Packed struct blobs, array strides, and field addressing. */
class StructIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `a global struct is a byte blob`() {
        val out = ir("struct P { var x: ubyte; var y: uword }\nvar p: P\nfun main() { while (true) {} }")
        assertTrue(out.contains("@\"t.p\" = global [3 x i8] zeroinitializer"), out)
    }

    @Test fun `an array of structs is a nested byte blob`() {
        val out = ir("struct P { var x: ubyte; var y: ubyte }\nvar ps: P[ubyte, 4]\nfun main() { while (true) {} }")
        assertTrue(out.contains("@\"t.ps\" = global [4 x [2 x i8]] zeroinitializer"), out)
    }

    @Test fun `a uword-indexed struct array uses the explicit count`() {
        val out = ir("struct P { var x: ubyte; var y: ubyte }\nvar ps: P[uword, 4]\nfun main() { ps[2].x = 1; while (true) {} }")
        assertTrue(out.contains("@\"t.ps\" = global [4 x [2 x i8]] zeroinitializer"), out)
        assertTrue(out.contains("getelementptr [2 x i8], ptr @t.ps, i16 2"), out)
    }

    @Test fun `a field write is a GEP into the blob`() {
        val out = ir("struct P { var x: ubyte; var y: uword }\nvar p: P\nfun main() { p.y = 300; while (true) {} }")
        assertTrue(out.contains("getelementptr i8, ptr @t.p, i16 1"), out)
        assertTrue(out.contains("store i16 300"), out)
    }

    @Test fun `an array element field is an element stride plus a field offset`() {
        val out = ir(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "var ps: P[ubyte, 4]\n" +
                "fun main() { ps[2].y = 7; while (true) {} }"
        )
        assertTrue(out.contains("getelementptr [2 x i8], ptr @t.ps, i16 2"), out)
        assertTrue(out.contains("getelementptr i8, ptr %"), out)
        assertTrue(out.contains("i16 1"), out)
    }

    @Test fun `a local struct is an alloca blob`() {
        val out = ir("struct P { var x: ubyte; var y: ubyte }\nfun main() { var p: P; p.x = 1; while (true) {} }")
        assertTrue(out.contains("alloca [2 x i8]"), out)
    }

    @Test fun `a fixed-address struct has no storage`() {
        val out = ir("struct P { var x: ubyte }\nvar p: P^0x3000\nfun main() { p.x = 1; while (true) {} }")
        assertTrue(out.contains("inttoptr i64 12288 to i8*"), out)
        assertTrue(out.contains("store volatile i8 1"), out)
    }

    @Test fun `a field compound assignment reads and writes the field`() {
        val out = ir("struct P { var y: uword }\nvar p: P\nfun main() { p.y += 2; while (true) {} }")
        assertTrue(out.contains("load i16, ptr %"), out)
        assertTrue(out.contains("add i16"), out)
        assertTrue(out.contains("store i16"), out)
    }

    @Test fun `a nested struct field is a chain of GEPs`() {
        val out = ir(
            "struct I { var a: ubyte; var b: uword }\n" +
                "struct O { var i: I; var x: ubyte }\n" +
                "var o: O\n" +
                "fun main() { o.i.b = 1; o.x = 2; while (true) {} }"
        )
        assertTrue(out.contains("getelementptr i8, ptr @t.o, i16 0"), out)
        assertTrue(out.contains("getelementptr i8, ptr @t.o, i16 3"), out)
        assertTrue(out.contains("getelementptr i8, ptr %"), out)
    }

    @Test fun `an array field is its first-element address`() {
        val out = ir(
            "struct P { var xs: ubyte[4] }\n" +
                "var p: P\n" +
                "fun main() { p.xs[1] = 7; while (true) {} }"
        )
        assertTrue(out.contains("getelementptr i8, ptr @t.p, i16 0"), out)
        assertTrue(out.contains("getelementptr i8, ptr %"), out)
        assertTrue(out.contains("store i8 7"), out)
    }

    @Test fun `a local array of structs is a stack blob`() {
        val out = ir(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "var ps: P[ubyte, 4]\n" +
                "fun main() {}"
        )
        assertTrue(out.contains("@\"t.ps\" = global [4 x [2 x i8]] zeroinitializer"), out)
        val local = ir(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "fun main() { var ps: P[ubyte, 4]; ps[1].x = 3; while (true) {} }"
        )
        assertTrue(local.contains("alloca [4 x [2 x i8]]"), local)
        assertTrue(!local.contains("load ptr, ptr"), local)
    }

    @Test fun `a local scalar array is a stack blob`() {
        val out = ir("fun main() { var a: ubyte[4] = [1, 2]; while (true) {} }")
        assertTrue(out.contains("alloca [4 x i8]"), out)
        assertTrue(out.contains("store i8 1"), out)
        assertTrue(out.contains("store i8 2"), out)
    }

    @Test fun `field initialisers are stored in the global init function`() {
        val out = ir("struct P { var x: ubyte = 7 }\nvar p: P\nfun main() { while (true) {} }")
        assertTrue(out.contains("define void @__wolin_init_file_t"), out)
        assertTrue(out.contains("store i8 7"), out)
    }

    @Test fun `every element of a global struct array gets its defaults`() {
        val out = ir("struct P { var x: ubyte = 5 }\nvar ps: P[ubyte, 2]\nfun main() { while (true) {} }")
        assertTrue(out.contains("getelementptr [1 x i8], ptr @\"t.ps\", i16 0"), out)
        assertTrue(out.contains("getelementptr [1 x i8], ptr @\"t.ps\", i16 1"), out)
    }

    @Test fun `a local struct declaration applies its field initialisers`() {
        val out = ir("struct P { var x: ubyte = 7 }\nfun main() { var p: P; while (true) {} }")
        assertTrue(out.contains("alloca [1 x i8]"), out)
        assertTrue(out.contains("store i8 7"), out)
    }

    @Test fun `a fixed-address nested field initialiser is volatile`() {
        val out = ir(
            "struct I { var x: ubyte = 1 }\n" +
                "struct O { var i: I }\n" +
                "var o: O^0x3000\n" +
                "fun main() { while (true) {} }"
        )
        assertTrue(out.contains("store volatile i8 1"), out)
    }

    @Test fun `an array field of a fixed-address struct is volatile`() {
        val out = ir(
            "struct Vic { var regs: ubyte[48] }\n" +
                "var vic: Vic^0xd000\n" +
                "fun main() { var r: ubyte = vic.regs[0x12]; vic.regs[0x20] = r; vic.regs[0x21]++; while (true) {} }"
        )
        assertTrue(out.contains("load volatile i8"), out)
        assertTrue(out.contains("store volatile i8"), out)
    }

    @Test fun `struct parameters pass ptr and volatile struct parameters emit volatile accesses`() {
        val out = ir(
            """
            struct Point { var x: ubyte; var y: uword }
            volatile struct HwReg { var status: ubyte }
            fun sum(p: Point): uword { return p.x.toUword() + p.y }
            fun bump(var p: Point) { p.x++ }
            fun poll(h: HwReg): ubyte { return h.status }
            var pt: Point
            var hw: HwReg^0xd000
            fun main() {
                bump(pt)
                var s: uword = sum(pt)
                var r: ubyte = poll(hw)
                while (true) {}
            }
            """.trimIndent(),
        )
        assertTrue(out.contains("define i16 @\"t.sum\$S5_Point\"(ptr %p)"), out)
        assertTrue(out.contains("define void @\"t.bump\$S5_Point\"(ptr %p)"), out)
        assertTrue(out.contains("call void @\"t.bump\$S5_Point\"(ptr @t.pt)"), out)
        assertTrue(out.contains("call i16 @\"t.sum\$S5_Point\"(ptr @t.pt)"), out)
        val pollBody = out.substringAfter("define i8 @\"t.poll\$S5_HwReg\"(ptr %h)").substringBefore("}")
        assertTrue(pollBody.contains("load volatile i8"), pollBody)
    }

    @Test fun `enum struct field initialisers fold to underlying integer stores`() {
        val out = ir(
            """
            const val VIC_BASE: uword = 0xd000
            enum Status { IDLE, BUSY }
            enum VicReg : uword { BORDER = VIC_BASE + 0x20, BG0 }
            struct Device {
                var status: Status = Status.BUSY
                var reg: VicReg = VicReg.BG0
            }
            var d: Device
            fun main() { while (true) {} }
            """.trimIndent(),
        )
        assertTrue(out.contains("store i8 1"), out)
        assertTrue(out.contains("store i16 53281"), out)
        assertTrue(!out.contains("Status"), out)
        assertTrue(!out.contains("VicReg"), out)
    }

    @Test fun `a local struct array list initialiser stores each field`() {
        val out = ir(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "fun main() { var ps: P[ubyte, 2] = [[1, 2], [3, 4]]; while (true) {} }",
        )
        assertTrue(out.contains("getelementptr [2 x i8], ptr %"), out)
        assertTrue(out.contains("store i8 1"), out)
        assertTrue(out.contains("store i8 4"), out)
    }

    @Test fun `a local struct array initialiser runs defaults before explicit fields`() {
        val out = ir(
            "struct P { var x: ubyte = 5; var y: ubyte }\n" +
                "fun main() { var ps: P[ubyte, 1] = [[9]]; while (true) {} }",
        )
        assertTrue(out.indexOf("store i8 5") < out.indexOf("store i8 9"), out)
    }

    @Test fun `a nested local struct array initialiser stores nested fields`() {
        val out = ir(
            "struct I { var x: ubyte }\n" +
                "struct O { var i: I; var y: ubyte }\n" +
                "fun main() { var os: O[ubyte, 1] = [[[7], 8]]; while (true) {} }",
        )
        assertTrue(out.contains("store i8 7"), out)
        assertTrue(out.contains("store i8 8"), out)
    }

    @Test fun `a fixed-address local struct array initialiser is volatile`() {
        val out = ir(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "fun main() { var ps: P[ubyte, 2]^0x3000 = [[1, 2], [3, 4]]; while (true) {} }",
        )
        assertTrue(out.contains("store volatile i8 1"), out)
        assertTrue(out.contains("store volatile i8 4"), out)
    }

    @Test fun `a global struct array list initialiser stores fields in the init function`() {
        val out = ir(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "var ps: P[ubyte, 2] = [[1, 2], [3, 4]]\n" +
                "fun main() { while (true) {} }",
        )
        assertTrue(out.contains("@\"t.ps\" = global [2 x [2 x i8]] zeroinitializer"), out)
        assertTrue(out.contains("define void @__wolin_init_file_t"), out)
        assertTrue(out.contains("store i8 1"), out)
        assertTrue(out.contains("store i8 4"), out)
    }

    @Test fun `a global struct array initialiser runs defaults before explicit fields`() {
        val out = ir(
            "struct P { var x: ubyte = 5; var y: ubyte }\n" +
                "var ps: P[ubyte, 1] = [[9]]\n" +
                "fun main() { while (true) {} }",
        )
        assertTrue(out.indexOf("store i8 5") < out.indexOf("store i8 9"), out)
    }

    @Test fun `a fixed-address global struct array initialiser is volatile`() {
        val out = ir(
            "struct P { var x: ubyte; var y: ubyte }\n" +
                "var ps: P[ubyte, 2]^0x3000 = [[1, 2], [3, 4]]\n" +
                "fun main() { while (true) {} }",
        )
        assertTrue(out.contains("store volatile i8 1"), out)
        assertTrue(out.contains("store volatile i8 4"), out)
    }

    @Test fun `a nested volatile struct field in a struct array initialiser stays volatile`() {
        val out = ir(
            "volatile struct H { var status: ubyte }\n" +
                "struct O { var h: H }\n" +
                "fun main() { var os: O[ubyte, 1] = [[[7]]]; while (true) {} }",
        )
        assertTrue(out.contains("store volatile i8 7"), out)
    }
}
