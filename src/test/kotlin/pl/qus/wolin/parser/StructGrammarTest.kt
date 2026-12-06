package pl.qus.wolin.parser

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.Diagnostics
import kotlin.test.assertTrue

/** A struct declares a named packed layout. */
class StructGrammarTest {

    private fun parse(src: String): Boolean {
        val diag = Diagnostics()
        ParserFacade(diag).parse(src, "t.ktk")
        return diag.messages.isEmpty()
    }

    @Test fun `a struct with fields parses`() {
        assertTrue(parse("struct Point { var x: ubyte; var y: uword }"))
    }

    @Test fun `a struct array type parses`() {
        assertTrue(parse("struct Point { var x: ubyte; var y: ubyte }\nvar points: Point[ubyte, 4]"))
    }

    @Test fun `a field access on an array element parses`() {
        assertTrue(parse("struct Point { var x: ubyte }\nfun main() { points[0].x = 1 }"))
    }

    @Test fun `volatile struct with val fields, offset, and pad parses`() {
        assertTrue(
            parse(
                "volatile struct Vic {\n" +
                    "    var sprite0X: ubyte\n" +
                    "    pad(29)\n" +
                    "    @offset(0x1e) val collision: ubyte\n" +
                    "    @offset(0x20) var border: ubyte\n" +
                    "    pad(15)\n" +
                    "}",
            ),
        )
    }

    @Test fun `struct parameters with val, var, and out modifiers parse`() {
        assertTrue(parse("struct P { var x: ubyte }\nfun f(a: P, val b: P, var c: P, out d: P) { }"))
    }
}
