package pl.qus.wolin.sema

import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.ArrayLiteral
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.BoolLit
import pl.qus.wolin.ast.CharLit
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.IntLit
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.NullLit
import pl.qus.wolin.ast.RealLit
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.SizeOfExpr
import pl.qus.wolin.ast.StringLit
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.driver.Mangler

/**
 * Folds a global initialiser to its compile-time [ConstValue], or returns
 * null when it is not a constant expression:
 *
 * - a literal (integer, character, real, boolean, string, `null`);
 * - a reference to a global checked earlier (its constant), or to a
 *   function (whose address the init function computes at startup);
 * - an element read from a folded constant array at a constant index;
 * - a unary or binary operation over constants, applied in the type's width
 *   exactly as the runtime instructions wrap.
 *
 * Division or remainder by zero, and out-of-bounds constant array indexing,
 * fold to null so they are reported as compile errors rather than guesses.
 */
object ConstFolder {

    fun fold(
        expr: Expr,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ): ConstValue? = when (expr) {
        is IntLit -> ConstValue.IntValue(expr.value, expr.type)
        is CharLit -> ConstValue.IntValue(expr.value.toLong(), expr.type)
        is RealLit -> ConstOps.finiteFloat(expr.value)
        is BoolLit -> ConstValue.BoolValue(expr.value)
        is NullLit -> ConstValue.NullValue
        is StringLit -> ConstValue.StringValue(expr.bytes)
        is VarRef -> {
            val fns = functionNames[expr.name]
            when {
                fns != null && fns.size == 1 -> {
                    val fn = fns.single()
                    ConstValue.FunctionValue(Mangler.functionBase(fn.decl), fn.prefix)
                }
                fns != null && fns.size > 1 ->
                    throw SemaException("Ambiguous function reference ${expr.name}")
                else -> constSoFar[expr.name]
            }
        }
        is MemberAccess -> expr.enumValue?.let { ConstValue.IntValue(it, expr.type) }
            ?: if (expr.owner == null && (expr.name == "lo" || expr.name == "hi")) {
                fold(expr.receiver, constSoFar, functionNames)?.let {
                    ConstOps.evalExtractPart(expr.name, it, expr.type)
                }
            } else {
                null
            }
        is UnaryOp -> foldUnary(expr, constSoFar, functionNames)
        is BinaryOp -> foldBinary(expr, constSoFar, functionNames)
        is Convert -> foldConvert(expr, constSoFar, functionNames)
        is RotateExpr -> {
            val v = fold(expr.value, constSoFar, functionNames) ?: return null
            val c = expr.count?.let { fold(it, constSoFar, functionNames) ?: return null }
            ConstOps.evalRotate(expr.left, v, c, expr.type)
        }
        is JoinWordsExpr -> {
            val hi = fold(expr.hi, constSoFar, functionNames) ?: return null
            val lo = fold(expr.lo, constSoFar, functionNames) ?: return null
            ConstOps.evalJoinWords(hi, lo, expr.type)
        }
        is SizeOfExpr -> ConstValue.IntValue(expr.byteSize.toLong(), Types.uword)
        is ArrayAccess -> foldArrayAccess(expr, constSoFar, functionNames)
        is ArrayLiteral -> foldArray(expr, constSoFar, functionNames)
        else -> null
    }

    private fun foldUnary(
        e: UnaryOp,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ): ConstValue? {
        val v = fold(e.operand, constSoFar, functionNames) ?: return null
        return ConstOps.evalUnary(e.op, v, e.type)
    }

    private fun foldBinary(
        e: BinaryOp,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ): ConstValue? {
        if (e.op == "&&") {
            val l = fold(e.left, constSoFar, functionNames) as? ConstValue.BoolValue ?: return null
            if (!l.value) return ConstValue.BoolValue(false)
            return fold(e.right, constSoFar, functionNames) as? ConstValue.BoolValue
        }
        if (e.op == "||") {
            val l = fold(e.left, constSoFar, functionNames) as? ConstValue.BoolValue ?: return null
            if (l.value) return ConstValue.BoolValue(true)
            return fold(e.right, constSoFar, functionNames) as? ConstValue.BoolValue
        }
        val l = fold(e.left, constSoFar, functionNames) ?: return null
        val r = fold(e.right, constSoFar, functionNames) ?: return null
        return ConstOps.evalBinary(e.op, l, r, e.type)
    }

    private fun foldConvert(
        e: Convert,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ): ConstValue? {
        val v = fold(e.value, constSoFar, functionNames) ?: return null
        return ConstOps.evalConvert(v, e.to)
    }

    private fun foldArrayAccess(
        e: ArrayAccess,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ): ConstValue? {
        val arr = fold(e.array, constSoFar, functionNames) as? ConstValue.ArrayValue ?: return null
        val idx = fold(e.index, constSoFar, functionNames) as? ConstValue.IntValue ?: return null
        return ConstOps.evalArrayRead(arr, idx)
    }

    /**
     * A list of constant expressions: each element folds, and any
     * [ConstValue.FunctionValue] or [ConstValue.NullValue] element makes the
     * whole list non-constant (the same rule a scalar initialiser follows).
     */
    private fun foldArray(
        e: ArrayLiteral,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ): ConstValue? {
        if (e.type.kind != TypeKind.ARRAY) return null
        val ety = e.type.elementType ?: return null
        val ity = e.type.indexType ?: return null
        val elements = e.elements.map { fold(it, constSoFar, functionNames) ?: return null }
        if (elements.any { it is ConstValue.FunctionValue || it is ConstValue.NullValue }) return null
        return ConstValue.ArrayValue(elements, ety, ity, e.type.count)
    }
}
