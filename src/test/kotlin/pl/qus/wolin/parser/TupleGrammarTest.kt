package pl.qus.wolin.parser

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.Diagnostics
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Tuple return types, tuple return literals, and destructuring declarations. */
class TupleGrammarTest {

    private fun errors(src: String): List<String> {
        val diag = Diagnostics()
        ParserFacade(diag).parse(src, "t.ktk")
        return diag.messages
    }

    private fun parses(src: String): Boolean = errors(src).isEmpty()

    @Test fun `tuple return type and literal parse`() {
        assertTrue(parses("fun f(): (ubyte, uword) { return (1, 2) }"))
    }

    @Test fun `destructuring declaration parses`() {
        assertTrue(parses("fun f() { val (a, b) = read2(); var (c, d) = read2() }"))
    }

    @Test fun `typed destructuring declaration parses`() {
        assertTrue(parses("fun f() { val (a: ubyte, b: uword) = read2() }"))
    }

    @Test fun `parenthesized single type is unchanged`() {
        assertTrue(parses("fun f(): ((ubyte)) { return 1 }"))
    }

    @Test fun `function type with two parameters still parses`() {
        assertTrue(parses("fun apply(cb: (ubyte, ubyte) -> ubyte): ubyte { return cb(1, 2) }"))
    }

    @Test fun `empty tuple type is rejected`() {
        assertFalse(parses("fun f(): () { }"))
    }

    @Test fun `tuple type trailing comma is rejected`() {
        assertFalse(parses("fun f(): (ubyte, ubyte,) { }"))
    }

    @Test fun `tuple literal trailing comma is rejected`() {
        assertFalse(parses("fun f(): (ubyte, ubyte) { return (1, 2,) }"))
    }

    @Test fun `single element tuple type without comma is parenthesized type`() {
        assertTrue(parses("fun f(): (ubyte) { return 1 }"))
    }
}
