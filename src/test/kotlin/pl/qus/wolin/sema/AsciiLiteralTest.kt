package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.CharLit
import pl.qus.wolin.ast.StringLit
import pl.qus.wolin.ast.StringTemplate
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AsciiLiteralTest {

    private fun check(src: String): Ast.Program {
        val diag = Diagnostics()
        val tree = ParserFacade(diag).parse(src, "t.kt")
        check(tree != null) { "syntax errors: ${diag.messages}" }
        return TypeChecker().check(AstBuilder().build(tree))
    }

    @Test fun `ascii string literal emits raw ASCII bytes instead of PETSCII`() {
        val p = check(
            """
            fun main() {
                val s: string = a"Wolin OS"
                val p: string = "Wolin OS"
            }
            """.trimIndent(),
        )
        val decls = p.functions[0].body.filterIsInstance<Ast.LocalDecl>()
        val asciiBytes = (decls[0].init as StringLit).bytes
        val petsciiBytes = (decls[1].init as StringLit).bytes
        assertContentEquals("Wolin OS".toByteArray(Charsets.US_ASCII), asciiBytes)
        assertEquals(0xD7, petsciiBytes[0].toInt() and 0xFF) // PETSCII 'W'
        assertEquals(0x57, asciiBytes[0].toInt() and 0xFF)   // ASCII 'W'
        assertEquals(0x6F, asciiBytes[1].toInt() and 0xFF)   // ASCII 'o'
    }

    @Test fun `ascii character literal emits raw ASCII byte`() {
        val p = check(
            """
            fun main() {
                val up: ubyte = a'A'
                val lo: ubyte = a'a'
                val nl: ubyte = a'\n'
                val pet: ubyte = 'A'
            }
            """.trimIndent(),
        )
        val decls = p.functions[0].body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(0x41, (decls[0].init as CharLit).value)
        assertEquals(0x61, (decls[1].init as CharLit).value)
        assertEquals(0x0A, (decls[2].init as CharLit).value)
        assertEquals(0xC1, (decls[3].init as CharLit).value)
    }

    @Test fun `ascii string template interpolates numbers and ASCII booleans`() {
        val p = check(
            """
            fun f(n: ubyte, ok: bool): string {
                return a"Clicks: ${'$'}n (${'$'}ok)"
            }
            """.trimIndent(),
        )
        val ret = p.functions[0].body.filterIsInstance<Ast.ReturnStmt>().single()
        val tmpl = ret.value as StringTemplate
        assertTrue(tmpl.ascii)
        val firstLit = tmpl.parts[0] as Ast.StringTemplate.Literal
        assertContentEquals("Clicks: ".toByteArray(Charsets.US_ASCII), firstLit.bytes)

        val ir = CompilerPipeline().compileToIr(
            """
            fun f(n: ubyte, ok: bool): string {
                return a"Clicks: ${'$'}n (${'$'}ok)"
            }
            """.trimIndent(),
            "t.kt",
        )
        assertTrue(ir.contains("c\"true\\00\""), "ASCII template should emit ASCII 'true':\n$ir")
        assertTrue(ir.contains("c\"false\\00\""), "ASCII template should emit ASCII 'false':\n$ir")
    }

    @Test fun `variable named a still works everywhere`() {
        check(
            """
            fun f(a: ubyte): ubyte {
                val s: string = a"ok"
                return a + s[0]
            }
            """.trimIndent(),
        )
    }

    @Test fun `utf8 string literal emits UTF-8 bytes for Greek, Cyrillic, Polish, and u-escapes`() {
        val p = check(
            """
            fun main() {
                val gr: string = u"Γεια"
                val ru: string = u"Привет"
                val pl: string = u"Łódź \u2022 OK"
            }
            """.trimIndent(),
        )
        val decls = p.functions[0].body.filterIsInstance<Ast.LocalDecl>()
        assertContentEquals("Γεια".toByteArray(Charsets.UTF_8), (decls[0].init as StringLit).bytes)
        assertContentEquals("Привет".toByteArray(Charsets.UTF_8), (decls[1].init as StringLit).bytes)
        assertContentEquals("Łódź \u2022 OK".toByteArray(Charsets.UTF_8), (decls[2].init as StringLit).bytes)
    }

    @Test fun `utf8 string template interpolates values with UTF-8 prefix and variable u still works`() {
        val p = check(
            """
            fun f(u: ubyte): string {
                return u"Ω=${'$'}u"
            }
            """.trimIndent(),
        )
        val ret = p.functions[0].body.filterIsInstance<Ast.ReturnStmt>().single()
        val tmpl = ret.value as StringTemplate
        assertTrue(tmpl.ascii)
        val firstLit = tmpl.parts[0] as Ast.StringTemplate.Literal
        assertContentEquals("Ω=".toByteArray(Charsets.UTF_8), firstLit.bytes)
    }
}
