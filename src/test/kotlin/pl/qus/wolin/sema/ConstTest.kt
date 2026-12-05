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
            "A const declaration must be initialised with a constant expression",
        )
    }

    @Test fun `a constant initialised with a variable is rejected`() {
        assertRejected(
            "var y: ubyte = 1\nconst val X: ubyte = y\nfun main() {}",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "val y: ubyte = 1\nconst val X: ubyte = y + 1\nfun main() {}",
            "A const declaration must be initialised with a constant expression",
        )
    }

    @Test fun `a constant initialised with a constant expression folds at compile time`() {
        val program = check(
            """
            const val VIC_BASE: uword = 0xd000
            const val BORDER = VIC_BASE + 0x20
            const val BG0: uword = 0xd000 + 0x21
            const val HI_BYTE = BORDER.hi
            const val JOINED = uword(0xd0, 0x20)
            const val SHIFTED: uword = 1.toUword() shl 8
            const val INVERTED: ubyte = ~0x0f
            const val OK = (BORDER > VIC_BASE) && true
            const val SUM: float = 1.5 + 2.5
            const val TABLE: ubyte[4] = [10, 20, 30, 40]
            const val ELEM = TABLE[2] + 5
            fun main() {}
            """.trimIndent(),
        )
        val byName = program.globals.associateBy { it.name }
        assertEquals(Types.uword, byName["BORDER"]!!.type)
        assertEquals(ConstValue.IntValue(0xd020, Types.uword), byName["BORDER"]!!.constValue)
        assertEquals(ConstValue.IntValue(0xd021, Types.uword), byName["BG0"]!!.constValue)
        assertEquals(ConstValue.IntValue(0xd0, Types.ubyte), byName["HI_BYTE"]!!.constValue)
        assertEquals(ConstValue.IntValue(0xd020, Types.uword), byName["JOINED"]!!.constValue)
        assertEquals(ConstValue.IntValue(256, Types.uword), byName["SHIFTED"]!!.constValue)
        assertEquals(ConstValue.IntValue(0xf0, Types.ubyte), byName["INVERTED"]!!.constValue)
        assertEquals(ConstValue.BoolValue(true), byName["OK"]!!.constValue)
        assertEquals(ConstValue.FloatValue(4.0), byName["SUM"]!!.constValue)
        assertEquals(ConstValue.IntValue(35, Types.ubyte), byName["ELEM"]!!.constValue)
    }

    @Test fun `a constant can reference enum entries and named enum type`() {
        val program = check(
            """
            enum SpriteMask { SPRITE0 = 1, SPRITE1 = 2 }
            enum { FLAG_A = 4, FLAG_B = 8 }
            const val BOTH: SpriteMask = SpriteMask.SPRITE0 | SpriteMask.SPRITE1
            const val ALL = FLAG_A | FLAG_B
            fun main() {}
            """.trimIndent(),
        )
        val byName = program.globals.associateBy { it.name }
        assertEquals(ConstValue.IntValue(3, Types.ubyte), byName["BOTH"]!!.constValue)
        assertEquals(ConstValue.IntValue(12, Types.ubyte), byName["ALL"]!!.constValue)
    }

    @Test fun `a local constant folds expressions and respects shadowing`() {
        val program = check(
            """
            const val X: ubyte = 10
            fun main() {
                const val X: ubyte = 20
                const val Y = X + 5
            }
            """.trimIndent(),
        )
        val locals = program.functions.single().body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(ConstValue.IntValue(25, Types.ubyte), locals[1].constValue)
    }

    @Test fun `a local constant referencing a local variable or parameter is rejected`() {
        assertRejected(
            "fun main(p: ubyte) { const val X = p + 1 }",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "fun main() { var x: ubyte = 1; const val Y = x + 1 }",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "const val X: ubyte = 10\nfun main() { var X: ubyte = 20; const val Y = X + 1 }",
            "A const declaration must be initialised with a constant expression",
        )
    }

    @Test fun `a constant expression with non-constant dependencies or failures is rejected`() {
        assertRejected(
            "fun f(): ubyte { return 1 }\nconst val X: ubyte = f()\nfun main() {}",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "fun f() {}\nconst val X: uword = f\nfun main() {}",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "var flag: bool = true\nconst val B: bool = false && flag\nfun main() {}",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "const val X: ubyte = 1 / 0\nfun main() {}",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "const val T: ubyte[2] = [1, 2]\nconst val X: ubyte = T[5]\nfun main() {}",
            "A const declaration must be initialised with a constant expression",
        )
        assertRejected(
            "const val X: ubyte = Y + 1\nconst val Y: ubyte = 2\nfun main() {}",
            "initialiser references a global that is not yet initialised",
        )
    }

    @Test fun `const val expressions work across files in any order`() {
        val prog = pl.qus.wolin.driver.ProgramBuilder().build(
            listOf(
                pl.qus.wolin.driver.SourceFile(
                    "app.wtk",
                    "package app\nimport lib.BORDER\nconst val NEXT = BORDER + 1\nfun main() {}",
                ),
                pl.qus.wolin.driver.SourceFile(
                    "lib.wtk",
                    "package lib\nconst val VIC_BASE: uword = 0xd000\nconst val BORDER = VIC_BASE + 0x20",
                ),
            ),
        )
        val appNext = prog.files[0].globals.single { it.name == "NEXT" }
        assertEquals(ConstValue.IntValue(0xd021, Types.uword), appNext.constValue)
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
