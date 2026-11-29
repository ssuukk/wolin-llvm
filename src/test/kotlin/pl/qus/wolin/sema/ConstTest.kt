package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `const val` is a compile-time constant: its value is fixed by the source
 * text, and the declaration has no storage.
 */
class ConstTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException>("should reject: $src") { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `a constant global carries its value`() {
        val global = check("const val MAX: ubyte = 5\nfun main() {}").globals.single()
        assertTrue(global.isConst)
        assertEquals(ConstValue.IntValue(5, Types.ubyte), global.constValue)
    }

    @Test fun `the type is inferred when there is no declaration`() {
        val global = check("const val LIMIT = 300\nfun main() {}").globals.single()
        assertEquals(Types.uword, global.type)
        assertEquals(ConstValue.IntValue(300, Types.uword), global.constValue)
    }

    @Test fun `a negative constant keeps the declared type`() {
        val global = check("const val LOW: byte = -1\nfun main() {}").globals.single()
        assertEquals(ConstValue.IntValue(-1, Types.byte), global.constValue)
    }

    @Test fun `a boolean constant folds to a boolean`() {
        val global = check("const val ON: bool = true\nfun main() {}").globals.single()
        assertEquals(ConstValue.BoolValue(true), global.constValue)
    }

    @Test fun `a local constant carries its value`() {
        val program = check("fun main() { const val X: ubyte = 7 }")
        val local = program.functions.single().body.filterIsInstance<Ast.LocalDecl>().single()
        assertTrue(local.isConst)
        assertEquals(ConstValue.IntValue(7, Types.ubyte), local.constValue)
    }

    @Test fun `a constant cannot be assigned to`() {
        assertRejected(
            "const val X: ubyte = 5\nfun main() { X = 1 }",
            "Cannot assign to val X",
        )
    }

    @Test fun `a constant cannot be incremented`() {
        assertRejected(
            "const val X: ubyte = 5\nfun main() { X++ }",
            "Cannot increment a constant X",
        )
    }

    @Test fun `a constant cannot be decremented`() {
        assertRejected(
            "const val X: ubyte = 5\nfun main() { X-- }",
            "Cannot decrement a constant X",
        )
    }

    @Test fun `const var is rejected`() {
        assertRejected("const var X: ubyte = 5\nfun main() {}", "A const declaration must be a val")
    }

    @Test fun `a constant with a fixed address is rejected`() {
        assertRejected(
            "const val X: ubyte^0xd020 = 5\nfun main() {}",
            "A const declaration cannot have a fixed address",
        )
    }

    @Test fun `a constant of a non-scalar type is rejected`() {
        assertRejected(
            "const val X: string = \"hi\"\nfun main() {}",
            "A const declaration must have a scalar type",
        )
    }

    @Test fun `a constant without an initialiser is rejected`() {
        assertRejected(
            "const val X: ubyte\nfun main() {}",
            "A const declaration must be initialised with a literal",
        )
    }

    @Test fun `a constant initialised with an expression is rejected`() {
        assertRejected(
            "const val X: ubyte = 1 + 1\nfun main() {}",
            "A const declaration must be initialised with a literal",
        )
    }

    @Test fun `a constant initialised with a variable is rejected`() {
        assertRejected(
            "var y: ubyte = 1\nconst val X: ubyte = y\nfun main() {}",
            "A const declaration must be initialised with a literal",
        )
    }

    @Test fun `a constant whose type does not match its value is rejected`() {
        assertRejected(
            "const val X: float = 5\nfun main() {}",
            "A const declaration's type must match its value",
        )
        assertRejected(
            "const val X: ubyte = true\nfun main() {}",
            "A const declaration's type must match its value",
        )
    }

    @Test fun `a constant out of range is rejected`() {
        assertRejected("const val X: ubyte = 300\nfun main() {}", "Value out of range")
    }

    @Test fun `a constant of another file is visible in the same package`() {
        val program = check(
            "package p\nconst val MAX: ubyte = 5\nfun main() {}",
        )
        assertEquals(ConstValue.IntValue(5, Types.ubyte), program.globals.single().constValue)
    }
}
