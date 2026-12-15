package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runtime type identity of trait values uses their static vtable symbol. */
class DowncastIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")

    private val shapeAndRect =
        "trait Shape { fun area(): uword }\n" +
            "struct Rect { var w: ubyte; var h: ubyte }\n" +
            "impl Rect : Shape { fun area(): uword { return 1 } }\n"

    @Test fun `struct is compares the vtable pointer with the static symbol`() {
        val out = ir(
            shapeAndRect +
                "fun check(s: Shape): bool { return s is Rect }\n" +
                "fun main() { while (true) {} }"
        )
        val check = out.substringAfter("define i1 @\"t.check\$\"")
        assertTrue(check.contains("getelementptr i8, ptr"), out)
        assertTrue(check.contains("load ptr"), out)
        assertTrue(check.contains("icmp eq ptr"), out)
        assertTrue(check.contains("@\"vt.t.Rect.Shape\""), out)
    }

    @Test fun `not-is uses an inequality comparison`() {
        val out = ir(
            shapeAndRect +
                "fun check(s: Shape): bool { return s !is Rect }\n" +
                "fun main() { while (true) {} }"
        )
        val check = out.substringAfter("define i1 @\"t.check\$\"")
        assertTrue(check.contains("icmp ne ptr"), out)
        assertTrue(check.contains("@\"vt.t.Rect.Shape\""), out)
    }

    @Test fun `as struct branches to brk and unreachable then loads the data pointer`() {
        val out = ir(
            shapeAndRect +
                "fun width(s: Shape): ubyte { return (s as Rect).w }\n" +
                "fun main() { while (true) {} }"
        )
        val width = out.substringAfter("define i8 @\"t.width\$\"")
        assertTrue(width.contains("icmp eq ptr"), out)
        assertTrue(width.contains("@\"vt.t.Rect.Shape\""), out)
        val brk = width.indexOf("asm sideeffect \"brk\"")
        val unreach = width.indexOf("unreachable", brk)
        val dataLoad = width.indexOf("load ptr, ptr", unreach)
        assertTrue(brk >= 0, out)
        assertTrue(unreach > brk, out)
        assertTrue(dataLoad > unreach, "data load must follow the failure block:\n$width")
    }

    @Test fun `static trait identity and supertrait checks keep one evaluation and no vtable compare`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "trait Named : Shape { fun name(): ubyte }\n" +
                "struct Labeled { var id: ubyte }\n" +
                "impl Labeled : Named { fun area(): uword { return 2 } fun name(): ubyte { return 3 } }\n" +
                "var labeled: Labeled\n" +
                "fun getN(): Named { return labeled }\n" +
                "fun test(): bool { return getN() is Shape }\n" +
                "fun main() { while (true) {} }"
        )
        val test = out.substringAfter("define i1 @\"t.test\$\"")
        assertEquals(1, Regex("""call i32 @"t\.getN\$"""").findAll(test).count(), out)
        assertTrue(!test.contains("icmp eq ptr"), out)
        assertTrue(test.contains("ret i1 true"), out)
    }

    @Test fun `supertrait as emits an upcast into a preallocated cell`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "trait Named : Shape { fun name(): ubyte }\n" +
                "struct Labeled { var id: ubyte }\n" +
                "impl Labeled : Named { fun area(): uword { return 2 } fun name(): ubyte { return 3 } }\n" +
                "fun up(n: Named): Shape { return n as Shape }\n" +
                "fun main() { while (true) {} }"
        )
        val up = out.substringAfter("define i32 @\"t.up\$\"").substringBefore("}\n")
        assertTrue(up.contains("alloca [4 x i8]"), out)
        assertTrue(up.contains("store ptr"), out)
        assertTrue(up.contains("ret i32"), out)
    }

    @Test fun `supertrait as marks the supertrait vtable slot live`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "trait Named : Shape { fun name(): ubyte }\n" +
                "struct Labeled { var id: ubyte }\n" +
                "impl Labeled : Named { fun area(): uword { return 2 } fun name(): ubyte { return 3 } }\n" +
                "var labeled: Labeled\n" +
                "fun up(n: Named): Shape { return n as Shape }\n" +
                "fun main() {\n" +
                "    var n: Named = labeled\n" +
                "    var s: Shape = up(n)\n" +
                "    var out: ubyte = 0\n" +
                "    if (s is Labeled) { out = (s as Labeled).id }\n" +
                "    while (true) {}\n" +
                "}"
        )
        val vtLine = out.lines().firstOrNull { it.contains("@\"vt.t.Labeled.Named\" = constant") }
            ?: error("missing Labeled as Named vtable:\n$out")
        assertTrue(vtLine.contains("@\"vt.t.Labeled.Shape\""), vtLine)
    }

    @Test fun `supertrait as evaluates its source once`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "trait Named : Shape { fun name(): ubyte }\n" +
                "struct Labeled { var id: ubyte }\n" +
                "impl Labeled : Named { fun area(): uword { return 2 } fun name(): ubyte { return 3 } }\n" +
                "var labeled: Labeled\n" +
                "fun getN(): Named { return labeled }\n" +
                "fun test(): Shape { return getN() as Shape }\n" +
                "fun main() { while (true) {} }"
        )
        val test = out.substringAfter("define i32 @\"t.test\$\"")
        assertEquals(1, Regex("""call i32 @"t\.getN\$"""").findAll(test).count(), out)
    }

    @Test fun `supertrait-typed value from a subtrait implementation compares the upcast vtable symbol`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "trait Named : Shape { fun name(): ubyte }\n" +
                "struct Labeled { var id: ubyte }\n" +
                "impl Labeled : Named { fun area(): uword { return 2 } fun name(): ubyte { return 3 } }\n" +
                "fun check(s: Shape): bool { return s is Labeled }\n" +
                "fun main() { while (true) {} }"
        )
        val check = out.substringAfter("define i1 @\"t.check\$\"")
        assertTrue(check.contains("icmp eq ptr"), out)
        assertTrue(check.contains("@\"vt.t.Labeled.Shape\""), out)
    }

    @Test fun `vtable symbol exists even when no dynamic method slot is live`() {
        val out = ir(
            "trait Marker { fun mark(): ubyte }\n" +
                "struct R { var x: ubyte }\n" +
                "impl R : Marker { fun mark(): ubyte { return 1 } }\n" +
                "fun check(s: Marker): bool { return s is R }\n" +
                "fun main() { while (true) {} }"
        )
        assertTrue(out.contains("@\"vt.t.R.Marker\" = constant"), out)
        assertTrue(out.contains("ptr null"), out)
        val check = out.substringAfter("define i1 @\"t.check\$\"")
        assertTrue(check.contains("@\"vt.t.R.Marker\""), out)
    }
}
