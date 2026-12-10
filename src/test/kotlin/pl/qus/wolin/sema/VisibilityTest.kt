package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.Visibility
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VisibilityTest {
    private fun build(src: String): Ast.Program =
        AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!)

    private fun rejects(src: String, fragment: String) {
        val e = assertFailsWith<SemaException>("should reject: $src") { build(src) }
        assertTrue(e.message!!.contains(fragment), "got: ${e.message}")
    }

    @Test fun `file-scope declarations record visibility`() {
        val p = build(
            """
            private fun a() { }
            internal var b: ubyte = 0
            public const val C: ubyte = 1
            """.trimIndent()
        )
        assertEquals(Visibility.PRIVATE, p.functions.single { it.name == "a" }.visibility)
        assertEquals(Visibility.INTERNAL, p.globals.single { it.name == "b" }.visibility)
        assertEquals(Visibility.PUBLIC, p.globals.single { it.name == "C" }.visibility)
    }

    @Test fun `struct fields and impl methods record visibility`() {
        val p = build(
            """
            struct S { private var x: ubyte = 0 }
            impl S { internal fun f() { } }
            """.trimIndent()
        )
        assertEquals(Visibility.PRIVATE, p.structs.single().fields.single().visibility)
        assertEquals(Visibility.INTERNAL, p.impls.single().methods.single().visibility)
    }

    @Test fun `enum and trait declarations record visibility`() {
        val p = build(
            """
            private enum E { A }
            internal trait T { fun f() }
            """.trimIndent()
        )
        assertEquals(Visibility.PRIVATE, p.enums.single().visibility)
        assertEquals(Visibility.INTERNAL, p.traits.single().visibility)
    }

    @Test fun `anonymous enum entries inherit visibility`() {
        val p = build("private enum { A, B }")
        assertTrue(p.globals.all { it.visibility == Visibility.PRIVATE })
    }

    @Test fun `visibility on a local is rejected`() {
        rejects("fun f() { private val x: ubyte = 1 }", "file-scope declarations")
    }

    @Test fun `visibility on a parameter is rejected`() {
        rejects("fun f(private x: ubyte) { }", "parameter")
    }

    @Test fun `private and internal trait methods are rejected`() {
        rejects("trait T { private fun f() }", "always public")
        rejects("trait T { internal fun f() }", "always public")
    }

    @Test fun `public trait method is accepted`() {
        build("trait T { public fun f() }")
    }

    @Test fun `protected is still rejected`() {
        rejects("protected fun f() { }", "Unsupported construct")
    }
}
