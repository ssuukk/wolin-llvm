package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The constructs v1 does not support must be rejected by the analyser with
 * a message that names the construct. The grammar keeps accepting them — the
 * reused grammar is a full Kotlin grammar, so almost everything parses.
 *
 * The list is a catalogue, not a sample: every entry is here so that a
 * change which silently accepts one of them fails this test.
 */
class UnsupportedTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String) {
        val e = assertFailsWith<SemaException>("should reject: $src") { check(src) }
        assertTrue(
            e.message!!.contains("Unsupported construct", ignoreCase = true),
            "message should name the construct, got: ${e.message}",
        )
    }

    @Test fun `exceptions are rejected`() {
        assertRejected("fun f() { try { } catch (e: word) { } }")
    }

    @Test fun `classes are rejected`() {
        assertRejected("class C { }")
    }

    @Test fun `external function modifier stays supported`() {
        check("external fun f()")
    }

    @Test fun `cc65 function modifier is rejected`() {
        assertRejected("cc65 fun f() { }")
    }

    @Test fun `suspend function modifier is rejected`() {
        assertRejected("suspend fun f() { }")
    }

    @Test fun `operator function modifier is rejected`() {
        assertRejected("operator fun f() { }")
    }

    @Test fun `infix function modifier is rejected`() {
        assertRejected("infix fun f() { }")
    }

    @Test fun `inline and noinline function modifiers stay supported`() {
        check("inline fun f() { }")
        check("noinline fun f() { }")
    }

    @Test fun `tailrec function modifier is rejected`() {
        assertRejected("tailrec fun f() { }")
    }

    @Test fun `visibility function modifiers are accepted except protected`() {
        check("public fun f() { }")
        check("private fun f() { }")
        check("internal fun f() { }")
        assertRejected("protected fun f() { }")
    }

    @Test fun `interrupt function modifier stays supported`() {
        check("interrupt fun f() { }")
    }

    @Test fun `a val cannot be reassigned`() {
        assertFailsWith<SemaException> { check("fun f() { val x: ubyte = 1; x = 2 }") }
    }

    @Test fun `for loops stay supported`() {
        check("fun f() { for (i in 0..10) { } }")
        assertRejected("fun f() { val r = 0..10 }")
        assertRejected("fun f() { if (1 in 0..10) { } }")
        assertRejected("fun f() { val x: ubyte = 5; for (i in x) { } }")
    }

    @Test fun `type operations on non-trait values are rejected`() {
        val asError = assertFailsWith<SemaException> { check("fun f() { val x = 1 as ubyte }") }
        assertTrue(
            asError.message!!.contains("Type cast requires a trait value"),
            "as requires a trait value, got: ${asError.message}",
        )
        val safeCastError = assertFailsWith<SemaException> { check("fun f() { val x = 1 as? ubyte }") }
        assertTrue(
            safeCastError.message!!.contains("Safe cast 'as?' is not supported"),
            "as? should name the safe cast, got: ${safeCastError.message}",
        )
    }

    @Test fun `nullable types are rejected`() {
        assertFailsWith<SemaException> { check("fun f() { val x: ubyte? = null }") }
    }

    @Test fun `the elvis operator is rejected`() {
        assertRejected("fun f() { val x = 1 ?: 2 }")
    }

    @Test fun `super is rejected`() {
        assertRejected("fun f() { val x = super.foo() }")
    }

    @Test fun `the not-null assertion is rejected`() {
        assertRejected("fun f() { val x: ubyte = 1!! }")
    }

    @Test fun `suspend is rejected`() {
        assertFailsWith<SemaException> { check("fun f() { suspend { } }") }
    }

    @Test fun `unknown library functions are rejected`() {
        assertFailsWith<SemaException> { check("fun f() { val x = listOf(1) }") }
        assertFailsWith<SemaException> { check("fun f() { val x = intArrayOf(1) }") }
    }

    @Test fun `type aliases are rejected`() {
        assertFailsWith<SemaException> { check("typealias Foo = ubyte") }
    }

    @Test fun `an unlabelled break and continue stay supported`() {
        check("fun f() { while (true) { break } }")
        check("fun f() { while (true) { continue } }")
    }

    @Test fun `while and do while stay supported`() {
        check("fun f() { while (true) { } }")
        check("fun f() { var i: ubyte = 0; do { i = i + 1 } while (i < 5) }")
    }

    @Test fun `a non-operator infix call stays rejected`() {
        assertRejected("fun f() { var a: ubyte = 1; var b: ubyte = 2; val x = a and b }")
        assertRejected("fun f() { var a: ubyte = 1; var b: ubyte = 2; val x = a shlx b }")
    }

    @Test fun `an unknown member call stays rejected`() {
        assertRejected("fun f() { var b: byte = 1; var x = b.other() }")
    }

    @Test fun `a conversion call with arguments stays rejected`() {
        assertRejected("fun f() { var b: byte = 1; var x = b.toWord(2) }")
    }

    @Test fun `a safe call on a conversion stays rejected`() {
        assertRejected("fun f(b: byte): word { return b?.toWord() }")
    }

    @Test fun `a conversion with a trailing lambda stays rejected`() {
        assertRejected("fun f(b: byte): word { return b.toWord { var q = 7 } }")
    }

    @Test fun `the lateinit property modifier is rejected`() {
        assertRejected("fun f() { lateinit var x: ubyte }")
    }

    @Test fun `the visibility property modifiers are rejected on locals`() {
        assertFailsWith<SemaException> { check("fun f() { public val x: ubyte = 1 }") }
        assertFailsWith<SemaException> { check("fun f() { private val x: ubyte = 1 }") }
        assertFailsWith<SemaException> { check("fun f() { internal val x: ubyte = 1 }") }
        assertRejected("fun f() { protected val x: ubyte = 1 }")
    }

    @Test fun `the inheritance property modifiers are rejected`() {
        assertRejected("fun f() { open val x: ubyte = 1 }")
        assertRejected("fun f() { final val x: ubyte = 1 }")
        assertRejected("fun f() { abstract val x: ubyte = 1 }")
    }

    @Test fun `the override property modifier is rejected`() {
        assertRejected("fun f() { override val x: ubyte = 1 }")
    }

    @Test fun `the class property modifiers are rejected`() {
        assertRejected("fun f() { sealed val x: ubyte = 1 }")
        assertRejected("fun f() { data val x: ubyte = 1 }")
        assertRejected("fun f() { inner val x: ubyte = 1 }")
    }

    @Test fun `the variance property modifiers are rejected`() {
        assertRejected("fun f() { in val x: ubyte = 1 }")
        assertRejected("fun f() { out val x: ubyte = 1 }")
    }

    @Test fun `the parameter property modifiers are rejected`() {
        assertRejected("fun f() { vararg val x: ubyte = 1 }")
        assertRejected("fun f() { noinline val x: ubyte = 1 }")
        assertRejected("fun f() { crossinline val x: ubyte = 1 }")
    }

    @Test fun `the type parameter modifier is rejected`() {
        assertRejected("fun f() { reified val x: ubyte = 1 }")
    }

    @Test fun `an annotation on a property is rejected`() {
        assertRejected("fun f() { @Deprecated val x: ubyte = 1 }")
    }

    @Test fun `volatile function modifier is rejected`() {
        assertRejected("volatile fun f() { }")
    }

    @Test fun `spread operator is rejected`() {
        assertRejected("fun g(a: ubyte) {}\nfun f() { var x: ubyte = 1; g(*x) }")
    }
}
