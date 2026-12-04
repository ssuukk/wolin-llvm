package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.Assign
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.BoolLit
import pl.qus.wolin.ast.BreakStmt
import pl.qus.wolin.ast.Call
import pl.qus.wolin.ast.ContinueStmt
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.ExprStmt
import pl.qus.wolin.ast.FunctionLit
import pl.qus.wolin.ast.IfExpr
import pl.qus.wolin.ast.IfStmt
import pl.qus.wolin.ast.IntLit
import pl.qus.wolin.ast.LocalDecl
import pl.qus.wolin.ast.RealLit
import pl.qus.wolin.ast.ReturnStmt
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.ast.WhenEntry
import pl.qus.wolin.ast.WhenExpr
import pl.qus.wolin.ast.WhileStmt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConstEvaluatorTest {

    private fun evalInt(lit: FunctionLit, elem: WolinType, index: WolinType, count: Int, consts: Map<String, ConstValue> = emptyMap()): List<Long> {
        val arr = ConstEvaluator.evaluateArray(lit, Types.array(elem, index, count), consts)
        return arr.elements.map { (it as ConstValue.IntValue).bits }
    }

    @Test fun `evaluates rowTable formula`() {
        val yUword = Convert(VarRef("y", Types.ubyte), Types.uword, Types.uword)
        val expr = BinaryOp(
            "+",
            BinaryOp("*", BinaryOp("/", yUword, IntLit(8, Types.uword), Types.uword), IntLit(320, Types.uword), Types.uword),
            BinaryOp("%", yUword, IntLit(8, Types.uword), Types.uword),
            Types.uword,
        )
        val lit = FunctionLit(listOf("y"), listOf(ExprStmt(expr)), Types.unit)
        val result = evalInt(lit, Types.uword, Types.ubyte, 200)
        assertEquals(200, result.size)
        assertEquals(0L, result[0])
        assertEquals(7L, result[7])
        assertEquals(320L, result[8])
        assertEquals(0x1e07L, result[199])
    }

    @Test fun `evaluates shifts bitwise and signed byte wrapping`() {
        val expr = BinaryOp("shr", IntLit(0x80, Types.ubyte), VarRef("i", Types.ubyte), Types.ubyte)
        val lit = FunctionLit(listOf("i"), listOf(ExprStmt(expr)), Types.unit)
        assertEquals(listOf(0x80L, 0x40L, 0x20L, 0x10L), evalInt(lit, Types.ubyte, Types.ubyte, 4))

        val signedExpr = UnaryOp("-", BinaryOp("+", VarRef("i", Types.byte), IntLit(127, Types.byte), Types.byte), Types.byte)
        val signedLit = FunctionLit(listOf("i"), listOf(ExprStmt(signedExpr)), Types.unit)
        val signedArr = ConstEvaluator.evaluateArray(signedLit, Types.array(Types.byte, Types.ubyte, 3), emptyMap())
        assertEquals(listOf("-127", "-128", "127"), signedArr.elements.map { it.spelling })
    }

    @Test fun `evaluates float arithmetic`() {
        val expr = BinaryOp("*", RealLit(1.5, Types.float), RealLit(2.0, Types.float), Types.float)
        val lit = FunctionLit(listOf("i"), listOf(ExprStmt(expr)), Types.unit)
        val arr = ConstEvaluator.evaluateArray(lit, Types.array(Types.float, Types.ubyte, 2), emptyMap())
        assertEquals(listOf(ConstValue.FloatValue(3.0), ConstValue.FloatValue(3.0)), arr.elements)
    }

    @Test fun `evaluates locals while break continue if when and return`() {
        // rightMask via loop, plus early return for k == 0
        val body = listOf(
            IfStmt(
                BinaryOp("==", VarRef("k", Types.ubyte), IntLit(0, Types.ubyte), Types.bool),
                listOf(ReturnStmt(IntLit(0x80, Types.ubyte))),
                emptyList(),
            ),
            LocalDecl("m", Types.ubyte, IntLit(0x80, Types.ubyte), isVal = false),
            LocalDecl("i", Types.ubyte, IntLit(0, Types.ubyte), isVal = false),
            WhileStmt(
                BoolLit(true, Types.bool),
                listOf(
                    IfStmt(
                        BinaryOp(">=", VarRef("i", Types.ubyte), VarRef("k", Types.ubyte), Types.bool),
                        listOf(BreakStmt(null)),
                        emptyList(),
                    ),
                    ExprStmt(Assign(VarRef("i", Types.ubyte), IntLit(1, Types.ubyte), Types.ubyte, "+=")),
                    IfStmt(
                        BinaryOp("==", VarRef("i", Types.ubyte), IntLit(0, Types.ubyte), Types.bool),
                        listOf(ContinueStmt(null)),
                        emptyList(),
                    ),
                    ExprStmt(
                        Assign(
                            VarRef("m", Types.ubyte),
                            BinaryOp("|", BinaryOp("shr", VarRef("m", Types.ubyte), IntLit(1, Types.ubyte), Types.ubyte), IntLit(0x80, Types.ubyte), Types.ubyte),
                            Types.ubyte,
                        )
                    ),
                ),
                isDoWhile = false,
            ),
            ExprStmt(
                WhenExpr(
                    null,
                    listOf(WhenEntry(emptyList(), listOf(ExprStmt(VarRef("m", Types.ubyte))), isElse = true)),
                    Types.ubyte,
                )
            ),
        )
        val lit = FunctionLit(listOf("k"), body, Types.unit)
        assertEquals(listOf(0x80L, 0xc0L, 0xe0L, 0xf0L), evalInt(lit, Types.ubyte, Types.ubyte, 4))
    }

    @Test fun `evaluates reads from earlier const val and const array`() {
        val prev = ConstValue.ArrayValue(
            listOf(ConstValue.IntValue(10, Types.ubyte), ConstValue.IntValue(20, Types.ubyte)),
            Types.ubyte,
            Types.ubyte,
            4,
        )
        val expr = BinaryOp(
            "+",
            ArrayAccess(VarRef("P", Types.array(Types.ubyte, Types.ubyte, 4)), VarRef("i", Types.ubyte), Types.ubyte),
            VarRef("K", Types.ubyte),
            Types.ubyte,
        )
        val lit = FunctionLit(listOf("i"), listOf(ExprStmt(expr)), Types.unit)
        val res = evalInt(lit, Types.ubyte, Types.ubyte, 4, mapOf("P" to prev, "K" to ConstValue.IntValue(5, Types.ubyte)))
        assertEquals(listOf(15L, 25L, 5L, 5L), res)
    }

    @Test fun `evaluates if expression and bit assignment`() {
        val body = listOf(
            LocalDecl("v", Types.ubyte, IntLit(0x0f, Types.ubyte), isVal = false),
            ExprStmt(Assign(VarRef("v", Types.ubyte), IntLit(0x03, Types.ubyte), Types.ubyte, ".=")),
            ExprStmt(Assign(VarRef("v", Types.ubyte), IntLit(0x80, Types.ubyte), Types.ubyte, ":=")),
            ExprStmt(
                IfExpr(
                    BinaryOp("==", VarRef("i", Types.ubyte), IntLit(0, Types.ubyte), Types.bool),
                    listOf(ExprStmt(VarRef("v", Types.ubyte))),
                    listOf(ExprStmt(UnaryOp("++", VarRef("v", Types.ubyte), Types.ubyte, prefix = false))),
                    Types.ubyte,
                )
            ),
        )
        val lit = FunctionLit(listOf("i"), body, Types.unit)
        assertEquals(listOf(0x8cL, 0x8cL), evalInt(lit, Types.ubyte, Types.ubyte, 2))
    }

    @Test fun `rejects runtime reference`() {
        val lit = FunctionLit(listOf("i"), listOf(ExprStmt(VarRef("runtimeVar", Types.ubyte))), Types.unit)
        val e = assertThrows<SemaException> { evalInt(lit, Types.ubyte, Types.ubyte, 2) }
        assertTrue(e.message!!.contains("Array generator cannot reference runtime entity"))
    }

    @Test fun `rejects function call`() {
        val lit = FunctionLit(listOf("i"), listOf(ExprStmt(Call(VarRef("foo", Types.unit), emptyList(), Types.ubyte))), Types.unit)
        val e = assertThrows<SemaException> { evalInt(lit, Types.ubyte, Types.ubyte, 2) }
        assertTrue(e.message!!.contains("Array generator cannot call functions at compile time"))
    }

    @Test fun `rejects division by zero`() {
        val lit = FunctionLit(
            listOf("i"),
            listOf(ExprStmt(BinaryOp("/", IntLit(10, Types.ubyte), VarRef("i", Types.ubyte), Types.ubyte))),
            Types.unit,
        )
        val e = assertThrows<SemaException> { evalInt(lit, Types.ubyte, Types.ubyte, 2) }
        assertTrue(e.message!!.contains("Division by zero in array generator"))
    }

    @Test fun `rejects out of bounds const array read`() {
        val prev = ConstValue.ArrayValue(listOf(ConstValue.IntValue(1, Types.ubyte)), Types.ubyte, Types.ubyte, 2)
        val lit = FunctionLit(
            listOf("i"),
            listOf(ExprStmt(ArrayAccess(VarRef("P", Types.array(Types.ubyte, Types.ubyte, 2)), IntLit(2, Types.ubyte), Types.ubyte))),
            Types.unit,
        )
        val e = assertThrows<SemaException> { evalInt(lit, Types.ubyte, Types.ubyte, 2, mapOf("P" to prev)) }
        assertTrue(e.message!!.contains("Constant array index 2 out of bounds"))
    }

    @Test fun `rejects runaway loop`() {
        val lit = FunctionLit(
            listOf("i"),
            listOf(
                WhileStmt(BoolLit(true, Types.bool), emptyList(), isDoWhile = false),
                ExprStmt(IntLit(0, Types.ubyte)),
            ),
            Types.unit,
        )
        val e = assertThrows<SemaException> { evalInt(lit, Types.ubyte, Types.ubyte, 2) }
        assertTrue(e.message!!.contains("step limit exceeded"))
    }
}
