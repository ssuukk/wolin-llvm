package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConstArrayTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException>("should reject: $src") { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `const val array with literal list is accepted`() {
        val program = check("const val A: ubyte[4] = [1, 2, 3]\nfun main() {}")
        val global = program.globals.single()
        assertTrue(global.isConst)
        assertEquals(3, (global.constValue as ConstValue.ArrayValue).elements.size)
    }

    @Test fun `const val array with string initialiser is accepted`() {
        val program = check("const val S: ubyte[8] = \"HI\"\nfun main() {}")
        assertTrue(program.globals.single().isConst)
    }

    @Test fun `const var array is rejected`() {
        assertRejected("const var A: ubyte[4] = [1]\nfun main() {}", "A const declaration must be a val")
    }

    @Test fun `const val array at fixed address is rejected`() {
        assertRejected("const val A: ubyte[4]^0x3000 = [1]\nfun main() {}", "A const declaration cannot have a fixed address")
    }

    @Test fun `const val array without initialiser is rejected`() {
        assertRejected("const val A: ubyte[4]\nfun main() {}", "A const array must have an initialiser")
    }

    @Test fun `local const val array is rejected`() {
        assertRejected("fun main() { const val A: ubyte[4] = [1] }", "A const declaration must have a scalar type")
    }

    @Test fun `constant index into const val array folds in global initialiser`() {
        val program = check("""
            const val A: uword[4] = [10, 20, 30]
            var x: uword = A[1] + A[3]
            fun main() {}
        """.trimIndent())
        val x = program.globals.last()
        assertEquals(ConstValue.IntValue(20, Types.uword), x.constValue)
    }

    @Test fun `out-of-bounds constant index into const val array is rejected in global initialiser`() {
        assertRejected(
            "const val A: uword[4] = [10, 20]\nvar x: uword = A[4]\nfun main() {}",
            "global initialiser must be a constant expression",
        )
    }

    @Test fun `boolean and comparison ops fold in global initialiser`() {
        val program = check("""
            const val A: ubyte = 3
            var b: bool = !(A < 2) && (A == 3)
            fun main() {}
        """.trimIndent())
        val b = program.globals.last()
        assertEquals(ConstValue.BoolValue(true), b.constValue)
    }

    @Test fun `const val computed array evaluates rowTable formula`() {
        val program = check("""
            const val rowTable: uword[ubyte, 200] = { y ->
                (y.toUword() / 8) * 320 + (y.toUword() % 8)
            }
            fun main() {}
        """.trimIndent())
        val v = program.globals.single().constValue as ConstValue.ArrayValue
        assertEquals(200, v.elements.size)
        assertEquals(ConstValue.IntValue(0, Types.uword), v.elements[0])
        assertEquals(ConstValue.IntValue(320, Types.uword), v.elements[8])
        assertEquals(ConstValue.IntValue(0x1e07, Types.uword), v.elements[199])
    }

    @Test fun `var and val global arrays accept generators`() {
        val program = check("""
            var a: ubyte[4] = { i -> i shl 1 }
            val b: ubyte[4] = { i -> i + 10 }
            fun main() {
                a[0] = 99
                b[0] = 88
            }
        """.trimIndent())
        assertEquals(listOf("0", "2", "4", "6"), (program.globals[0].constValue as ConstValue.ArrayValue).elements.map { it.spelling })
        assertEquals(listOf("10", "11", "12", "13"), (program.globals[1].constValue as ConstValue.ArrayValue).elements.map { it.spelling })
    }

    @Test fun `contextual literal typing works in generator tail and if branches`() {
        val program = check("""
            const val Z: uword[4] = { i -> 0 }
            const val C: uword[4] = { i -> if (i < 2) 1 else 2 }
            const val W: uword[4] = { i ->
                when (i) {
                    0 -> 10
                    else -> 20
                }
            }
            fun main() {}
        """.trimIndent())
        assertEquals(listOf("0", "0", "0", "0"), (program.globals[0].constValue as ConstValue.ArrayValue).elements.map { it.spelling })
        assertEquals(listOf("1", "1", "2", "2"), (program.globals[1].constValue as ConstValue.ArrayValue).elements.map { it.spelling })
        assertEquals(listOf("10", "20", "20", "20"), (program.globals[2].constValue as ConstValue.ArrayValue).elements.map { it.spelling })
    }

    @Test fun `const val array accepts named enum elements`() {
        val program = check("""
            enum Mode { OFF, ON }
            const val M: Mode[2] = [Mode.OFF, Mode.ON]
            fun main() {}
        """.trimIndent())
        val v = program.globals.single().constValue as ConstValue.ArrayValue
        assertEquals(listOf("0", "1"), v.elements.map { it.spelling })
    }

    @Test fun `const val struct array is accepted`() {
        val program = check("struct P { var x: ubyte }\nconst val A: P[2] = []\nfun main() {}")
        assertTrue(program.globals.single().constValue is ConstValue.StructArrayValue)
    }

    @Test fun `generator with wrong parameter count is rejected`() {
        assertRejected(
            "const val A: ubyte[4] = { 1 }\nfun main() {}",
            "Array generator must take 1 index parameter",
        )
        assertRejected(
            "const val A: ubyte[4] = { a, b -> a + b }\nfun main() {}",
            "Array generator must take 1 index parameter",
        )
    }

    @Test fun `generator parameter shadows later global of the same name`() {
        check("""
            const val A: ubyte[4] = { y -> y + 1 }
            var y: ubyte = 7
            fun main() {}
        """.trimIndent())
    }

    @Test fun `generator referencing later global is rejected`() {
        assertRejected(
            "const val A: ubyte[4] = { i -> i + y }\nvar y: ubyte = 7\nfun main() {}",
            "initialiser references a global that is not yet initialised",
        )
    }

    @Test fun `generator referencing runtime variable or function call is rejected`() {
        assertRejected(
            "var r: ubyte\nconst val A: ubyte[4] = { i -> i + r }\nfun main() {}",
            "Array generator cannot reference runtime entity",
        )
        assertRejected(
            "var r: ubyte^0xd020\nconst val A: ubyte[4] = { i -> i + r }\nfun main() {}",
            "Array generator cannot reference runtime entity",
        )
        assertRejected(
            "fun f(): ubyte { return 1 }\nconst val A: ubyte[4] = { i -> f() }\nfun main() {}",
            "Array generator cannot call functions at compile time",
        )
    }

    @Test fun `const val array element writes and increments are rejected`() {
        assertRejected(
            "const val A: ubyte[4] = [1, 2, 3]\nfun main() { A[0] = 9 }",
            "Cannot assign to constant A",
        )
        assertRejected(
            "const val A: ubyte[4] = [1, 2, 3]\nfun main() { A[0] += 1 }",
            "Cannot assign to constant A",
        )
        assertRejected(
            "const val A: ubyte[4] = [1, 2, 3]\nfun main() { A[0]++ }",
            "Cannot increment a constant A",
        )
        assertRejected(
            "const val A: ubyte[4] = [1, 2, 3]\nfun main() { A[0]-- }",
            "Cannot decrement a constant A",
        )
    }
}
