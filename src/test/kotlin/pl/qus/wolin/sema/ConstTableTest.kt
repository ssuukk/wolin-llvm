package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConstTableTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException>("should reject: $src") { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `const string array accepts literals and prefix-fills null slots`() {
        val p = check("""
            const val LABELS: string[3] = [a"Files", a"Hello"]
            var first: string = LABELS[0]
            var missing: string = LABELS[2]
            fun main() {}
        """.trimIndent())
        val table = p.globals.single { it.name == "LABELS" }.constValue as ConstValue.StringArrayValue
        assertEquals(3, table.count)
        assertEquals(2, table.elements.size)
        val first = p.globals.single { it.name == "first" }.constValue as ConstValue.StringValue
        assertTrue(first.bytes.contentEquals("Files".toByteArray(Charsets.US_ASCII)))
        assertEquals(ConstValue.NullValue, p.globals.single { it.name == "missing" }.constValue)
    }

    @Test fun `const string array rejects non-string element`() {
        assertRejected(
            "const val LABELS: string[2] = [1, 2]\nfun main() {}",
            "global initialiser must be a constant expression",
        )
    }

    @Test fun `const string array rejects scalar string initialiser`() {
        assertRejected(
            "const val LABELS: string[2] = a\"hi\"\nfun main() {}",
            "A const string array initialiser must be a list",
        )
    }

    @Test fun `pointer-bearing const table in reu_rodata is rejected`() {
        assertRejected(
            "@section(\".reu_rodata\")\nconst val LABELS: string[2] = [a\"x\"]\nfun main() {}",
            "Pointer-bearing const table cannot live in .reu_rodata",
        )
        assertRejected(
            """
            struct App { var name: string }
            @section(".reu_rodata")
            const val APPS: App[1] = [[a"HELLO"]]
            fun main() {}
            """.trimIndent(),
            "Pointer-bearing const table cannot live in .reu_rodata",
        )
    }

    @Test fun `const struct table folds fields and field access`() {
        val p = check("""
            struct App { var name: string; var bank: ubyte }
            const val APPS: App[2] = [[a"HELLO", 15], [a"WEB", 12]]
            var bank: ubyte = APPS[1].bank
            fun main() {}
        """.trimIndent())
        val table = p.globals.single { it.name == "APPS" }.constValue as ConstValue.StructArrayValue
        assertEquals(2, table.elements.size)
        val bank = p.globals.single { it.name == "bank" }.constValue as ConstValue.IntValue
        assertEquals(12L, bank.bits)
    }

    @Test fun `const struct table applies constant field defaults`() {
        val p = check("""
            struct App { var name: string; var bank: ubyte = 7; var flags: ubyte }
            const val APPS: App[1] = [[a"HELLO"]]
            var bank: ubyte = APPS[0].bank
            var flags: ubyte = APPS[0].flags
            fun main() {}
        """.trimIndent())
        val row = (p.globals.single { it.name == "APPS" }.constValue as ConstValue.StructArrayValue).elements[0]
        assertEquals(ConstValue.IntValue(7, Types.ubyte), row.fields[1])
        assertEquals(ConstValue.IntValue(0, Types.ubyte), row.fields[2])
        val name = row.fields[0] as ConstValue.StringValue
        assertTrue(name.bytes.contentEquals("HELLO".toByteArray(Charsets.US_ASCII)))
        assertEquals(7L, (p.globals.single { it.name == "bank" }.constValue as ConstValue.IntValue).bits)
    }

    @Test fun `const struct table null-fills an omitted trailing string field`() {
        val p = check("""
            struct App { var bank: ubyte = 7; var name: string }
            const val APPS: App[1] = [[]]
            fun main() {}
        """.trimIndent())
        val row = (p.globals.single { it.name == "APPS" }.constValue as ConstValue.StructArrayValue).elements[0]
        assertEquals(ConstValue.IntValue(7, Types.ubyte), row.fields[0])
        assertEquals(ConstValue.NullValue, row.fields[1])
    }

    @Test fun `const struct table supports nested structs`() {
        val p = check("""
            struct Inner { var x: ubyte; var y: uword }
            struct Outer { var inner: Inner; var name: string }
            const val T: Outer[1] = [[[3, 300], a"ok"]]
            var x: ubyte = T[0].inner.x
            fun main() {}
        """.trimIndent())
        assertEquals(3L, (p.globals.single { it.name == "x" }.constValue as ConstValue.IntValue).bits)
    }

    @Test fun `const struct table rejects unsupported field types`() {
        assertRejected(
            """
            struct S { var xs: ubyte[2] }
            const val T: S[1] = [[[1, 2]]]
            fun main() {}
            """.trimIndent(),
            "Struct field xs cannot be initialised in a struct array initialiser",
        )
    }

    @Test fun `scalar-only const struct table is allowed in reu_rodata`() {
        check("""
            struct P { var x: ubyte; var y: uword }
            @section(".reu_rodata")
            const val TABLE: P[2] = [[1, 300], [2, 400]]
            fun main() {}
        """.trimIndent())
    }
}
