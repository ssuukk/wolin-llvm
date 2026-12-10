package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.Visibility
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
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

    private fun compileFiles(vararg files: Pair<String, String>): Ast.Program =
        ProgramBuilder().build(files.map { (name, src) -> SourceFile(name, src) })

    private fun rejectsFiles(vararg files: Pair<String, String>, fragment: String = "") {
        val e = assertFailsWith<SemaException> { compileFiles(*files) }
        if (fragment.isNotEmpty()) assertTrue(e.message!!.contains(fragment), "got: ${e.message}")
    }

    @Test fun `private function is visible in its own file`() {
        compileFiles(
            "lib.wtk" to "package lib\nprivate fun helper(): ubyte { return 7 }\nfun use(): ubyte { return helper() }",
        )
    }

    @Test fun `private function is hidden from another file in the same package`() {
        rejectsFiles(
            "lib.wtk" to "package lib\nprivate fun helper(): ubyte { return 7 }",
            "main.wtk" to "package lib\nfun main() { val x = helper() }",
        )
    }

    @Test fun `internal function is visible across files in one package`() {
        compileFiles(
            "lib.wtk" to "package lib\ninternal fun helper(): ubyte { return 7 }",
            "main.wtk" to "package lib\nfun main() { val x = helper() }",
        )
    }

    @Test fun `internal function is hidden through a wildcard import`() {
        rejectsFiles(
            "lib.wtk" to "package lib\ninternal fun helper(): ubyte { return 7 }",
            "main.wtk" to "package app\nimport lib.*\nfun main() { val x = helper() }",
        )
    }

    @Test fun `internal function is hidden through an explicit import`() {
        rejectsFiles(
            "lib.wtk" to "package lib\ninternal fun helper(): ubyte { return 7 }",
            "main.wtk" to "package app\nimport lib.helper\nfun main() { val x = helper() }",
        )
    }

    @Test fun `public function is visible from another package`() {
        compileFiles(
            "lib.wtk" to "package lib\nfun helper(): ubyte { return 7 }",
            "main.wtk" to "package app\nimport lib.helper\nfun main() { val x = helper() }",
        )
    }

    @Test fun `private globals and constants are hidden from another file`() {
        rejectsFiles(
            "lib.wtk" to "package lib\nprivate var g: ubyte = 1\nprivate const val K: ubyte = 2",
            "main.wtk" to "package lib\nfun main() { val x = g; val y = K }",
        )
    }

    @Test fun `internal globals and constants are visible in the package`() {
        compileFiles(
            "lib.wtk" to "package lib\ninternal var g: ubyte = 1\ninternal const val K: ubyte = 2",
            "main.wtk" to "package lib\nfun main() { val x = g; val y = K }",
        )
    }

    @Test fun `private and internal types obey the same boundary`() {
        rejectsFiles(
            "lib.wtk" to "package lib\nprivate struct Hidden { var x: ubyte }",
            "main.wtk" to "package lib\nvar h: Hidden",
        )
        compileFiles(
            "lib.wtk" to "package lib\ninternal struct Shared { var x: ubyte }",
            "main.wtk" to "package lib\nvar s: Shared",
        )
        rejectsFiles(
            "lib.wtk" to "package lib\ninternal struct Shared { var x: ubyte }",
            "main.wtk" to "package app\nimport lib.*\nvar s: Shared",
        )
    }

    @Test fun `two private same-signature helpers in one package are allowed`() {
        compileFiles(
            "a.wtk" to "package lib\nprivate fun helper(): ubyte { return 1 }\nfun a(): ubyte { return helper() }",
            "b.wtk" to "package lib\nprivate fun helper(): ubyte { return 2 }\nfun b(): ubyte { return helper() }",
        )
    }

    @Test fun `a private helper is visible to its own monomorphised inline function`() {
        compileFiles(
            "lib.wtk" to """
                package lib
                private fun helper(): ubyte { return 1 }
                inline fun <T> marker(x: T): T { helper(); return x }
            """.trimIndent(),
            "main.wtk" to "package app\nimport lib.marker\nfun main() { val x: ubyte = marker<ubyte>(1) }",
        )
    }

    @Test fun `private field is visible through this in its own file`() {
        compileFiles(
            "s.wtk" to """
                package lib
                struct S { private var x: ubyte = 0 }
                impl S { fun set(v: ubyte) { this.x = v } }
            """.trimIndent(),
        )
    }

    @Test fun `private field is hidden from another file in the same package`() {
        rejectsFiles(
            "s.wtk" to "package lib\nstruct S { private var x: ubyte = 0 }",
            "main.wtk" to "package lib\nfun main() { var s: S; s.x = 1 }",
            fragment = "private field",
        )
    }

    @Test fun `internal field is visible in the package but not outside it`() {
        compileFiles(
            "s.wtk" to "package lib\nstruct S { internal var x: ubyte = 0 }",
            "main.wtk" to "package lib\nfun main() { var s: S; s.x = 1 }",
        )
        rejectsFiles(
            "s.wtk" to "package lib\nstruct S { internal var x: ubyte = 0 }",
            "main.wtk" to "package app\nimport lib.S\nfun main() { var s: S; s.x = 1 }",
            fragment = "internal field",
        )
    }

    @Test fun `private inherent method is hidden from another file in the same package`() {
        rejectsFiles(
            "s.wtk" to "package lib\nstruct S { var x: ubyte }\nimpl S { private fun f() { } }",
            "main.wtk" to "package lib\nfun main() { var s: S; s.f() }",
            fragment = "private method",
        )
    }

    @Test fun `internal inherent method is visible in the package`() {
        compileFiles(
            "s.wtk" to "package lib\nstruct S { var x: ubyte }\nimpl S { internal fun f() { } }",
            "main.wtk" to "package lib\nfun main() { var s: S; s.f() }",
        )
    }

    @Test fun `private and internal trait-impl methods are rejected`() {
        rejectsFiles(
            "s.wtk" to """
                package lib
                trait T { fun f() }
                struct S { var x: ubyte }
                impl S : T { private fun f() { } }
            """.trimIndent(),
            fragment = "must be public",
        )
        rejectsFiles(
            "s.wtk" to """
                package lib
                trait T { fun f() }
                struct S { var x: ubyte }
                impl S : T { internal fun f() { } }
            """.trimIndent(),
            fragment = "must be public",
        )
    }

    @Test fun `public trait-impl method is accepted`() {
        compileFiles(
            "s.wtk" to """
                package lib
                trait T { fun f() }
                struct S { var x: ubyte }
                impl S : T { public fun f() { } }
            """.trimIndent(),
        )
    }

    @Test fun `reversed file order still resolves a private helper in a monomorphised function`() {
        compileFiles(
            "main.wtk" to "package lib\nfun main() { val x: ubyte = marker<ubyte>(1) }",
            "lib.wtk" to """
                package lib
                private fun helper(): ubyte { return 1 }
                inline fun <T> marker(x: T): T { helper(); return x }
            """.trimIndent(),
        )
    }

    @Test fun `a monomorphised body cannot resolve the caller's private name`() {
        rejectsFiles(
            "main.wtk" to """
                package app
                import lib.marker
                private fun helper(): ubyte { return 1 }
                fun main() { val x: ubyte = marker<ubyte>(1) }
            """.trimIndent(),
            "lib.wtk" to """
                package lib
                inline fun <T> marker(x: T): T { helper(); return x }
            """.trimIndent(),
            fragment = "Unknown function helper",
        )
    }

    @Test fun `conflicting visibility modifiers are rejected`() {
        rejects("private public fun f() { }", "Conflicting visibility")
        rejects("private public val x: ubyte = 1", "Conflicting visibility")
        rejects("private public struct S { var x: ubyte }", "Conflicting visibility")
        rejects("private public enum E { A }", "Conflicting visibility")
        rejects("private public trait T { fun f() }", "Conflicting visibility")
    }
}
