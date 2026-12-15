package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

/** Checked trait downcasts and statically safe trait type operations. */
class DowncastTest {

    private fun typeChecker(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException> { typeChecker(src) }
        assertTrue(e.message!!.contains(fragment), "expected message to contain '$fragment', got: ${e.message}")
    }

    private val base =
        "trait Shape { fun area(): uword }\n" +
            "trait Named : Shape { fun name(): ubyte }\n" +
            "trait Unrelated { fun other(): ubyte }\n" +
            "struct Rect { var w: ubyte; var h: ubyte }\n" +
            "impl Rect : Shape { fun area(): uword { return 1 } }\n" +
            "struct Plain { var x: ubyte }\n" +
            "struct Labeled { var id: ubyte }\n" +
            "impl Labeled : Named { fun area(): uword { return 2 } fun name(): ubyte { return 3 } }\n" +
            "var rect: Rect\n" +
            "var labeled: Labeled\n"

    private fun mainBody(body: String): String = base + "fun main() { $body }\n"

    @Test fun `is and as to an implementing struct are accepted`() {
        typeChecker(
            base +
                "fun read(r: Rect): ubyte { return r.w }\n" +
                "fun main() {\n" +
                "    var s: Shape = rect\n" +
                "    if (s is Rect && s is Shape) {\n" +
                "        var v: ubyte = (s as Rect).w\n" +
                "        (s as Rect).area()\n" +
                "        read(s as Rect)\n" +
                "    }\n" +
                "}\n"
        )
    }

    @Test fun `source must be a trait value`() {
        assertRejected(mainBody("val b: bool = 1 is Rect"), "Type test requires a trait value")
        assertRejected(mainBody("val r: Rect = 1 as Rect"), "Type cast requires a trait value")
    }

    @Test fun `targets must be structs or traits`() {
        assertRejected(mainBody("var s: Shape = rect; val b: bool = s is ubyte"), "Type test target must be a trait or struct")
        assertRejected(mainBody("var s: Shape = rect; val u: uword = s as uword"), "Type cast target must be a trait or struct")
    }

    @Test fun `struct target must implement source trait`() {
        assertRejected(mainBody("var s: Shape = rect; val b: bool = s is Plain"), "Struct Plain does not implement trait Shape")
        assertRejected(mainBody("var s: Shape = rect; (s as Plain).x = 1"), "Struct Plain does not implement trait Shape")
    }

    @Test fun `trait identity and supertrait are accepted`() {
        typeChecker(
            mainBody(
                "var s: Shape = rect\n" +
                    "var n: Named = labeled\n" +
                    "val a: bool = s is Shape\n" +
                    "val b: Shape = s as Shape\n" +
                    "val c: bool = n is Shape\n" +
                    "val d: Shape = n as Shape"
            )
        )
    }

    @Test fun `subtrait and unrelated trait downcasts are rejected`() {
        assertRejected(mainBody("var s: Shape = rect; val b: bool = s is Named"), "Downcast from trait Shape to trait Named is not supported")
        assertRejected(mainBody("var s: Shape = rect; var n: Named = s as Named"), "Downcast from trait Shape to trait Named is not supported")
        assertRejected(mainBody("var s: Shape = rect; val b: bool = s is Unrelated"), "Trait Unrelated is not a supertrait of Shape")
        assertRejected(mainBody("var s: Shape = rect; var u: Unrelated = s as Unrelated"), "Trait Unrelated is not a supertrait of Shape")
    }

    @Test fun `cast struct view cannot be passed to mutable or out struct parameters`() {
        assertRejected(
            base +
                "fun bump(var r: Rect) { r.w = 1 }\n" +
                "fun main() { var s: Shape = rect; bump(s as Rect) }\n",
            "Argument to mutable struct parameter must be mutable struct storage",
        )
        assertRejected(
            base +
                "fun reset(out r: Rect) { r.w = 1 }\n" +
                "fun main() { var s: Shape = rect; reset(s as Rect) }\n",
            "Argument to out parameter must be mutable struct storage",
        )
    }

    @Test fun `safe cast is rejected`() {
        assertRejected(mainBody("var s: Shape = rect; val r = s as? Rect"), "Safe cast 'as?' is not supported (use 'is' and 'as')")
    }

    @Test fun `cast struct view is not first class`() {
        assertRejected(mainBody("var s: Shape = rect; val r: Rect = s as Rect"), "A struct value is not first class")
    }

    @Test fun `chained cast parses and types left to right`() {
        assertRejected(mainBody("var s: Shape = rect; val r: Rect = s as Shape as Rect"), "A struct value is not first class")
        typeChecker(mainBody("var s: Shape = rect; val ok: bool = (s as Shape) is Shape\nval v: ubyte = (s as Shape as Rect).w"))
    }

    @Test fun `is and as inside string interpolation are accepted`() {
        typeChecker(
            mainBody(
                "var s: Shape = rect\n" +
                    "val t: string = \"\${s is Shape} \${s !is Rect} \${s as Shape is Shape}\""
            )
        )
    }

    @Test fun `safe cast inside string interpolation is rejected`() {
        assertRejected(
            mainBody("var s: Shape = rect; val t: string = \"\${s as? Rect}\""),
            "Safe cast 'as?' is not supported (use 'is' and 'as')",
        )
    }
}
