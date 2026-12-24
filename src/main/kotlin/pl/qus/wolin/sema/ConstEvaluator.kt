package pl.qus.wolin.sema

import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.Assign
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.BlockStmt
import pl.qus.wolin.ast.BoolLit
import pl.qus.wolin.ast.BreakStmt
import pl.qus.wolin.ast.Call
import pl.qus.wolin.ast.CharLit
import pl.qus.wolin.ast.ContinueStmt
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.DeferStmt
import pl.qus.wolin.ast.DestructuringDecl
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.ExprStmt
import pl.qus.wolin.ast.ForKind
import pl.qus.wolin.ast.ForStmt
import pl.qus.wolin.ast.FunctionLit
import pl.qus.wolin.ast.IfExpr
import pl.qus.wolin.ast.IfStmt
import pl.qus.wolin.ast.IntLit
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.LabelStmt
import pl.qus.wolin.ast.LocalDecl
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.RealLit
import pl.qus.wolin.ast.ReturnAtStmt
import pl.qus.wolin.ast.ReturnStmt
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.SizeOfExpr
import pl.qus.wolin.ast.Stmt
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.ast.WhenEntry
import pl.qus.wolin.ast.WhenExpr
import pl.qus.wolin.ast.WhenStmt
import pl.qus.wolin.ast.WhileStmt

/**
 * Compile-time evaluator for `{ index -> ... }` array generator bodies.
 *
 * Runs each index `0 until arrayLength(arrayType)` through a bounded AST
 * interpreter over Wolin's expressions and structured local statements,
 * sharing arithmetic, bitwise, shift, comparison, and conversion rules with
 * [ConstFolder] via [ConstOps].
 */
object ConstEvaluator {

    private const val DEFAULT_STEP_LIMIT_PER_ELEMENT = 10_000
    private const val DEFAULT_TOTAL_STEP_LIMIT = 2_000_000

    private class ReturnSignal(val value: ConstValue) : RuntimeException(null, null, false, false)
    private class BreakSignal : RuntimeException(null, null, false, false)
    private class ContinueSignal : RuntimeException(null, null, false, false)

    private class Slot(var value: ConstValue)

    private class EvalScope(private val parent: EvalScope? = null) {
        private val vars = mutableMapOf<String, Slot>()

        fun declare(name: String, value: ConstValue) {
            vars[name] = Slot(value)
        }

        fun lookup(name: String): Slot? = vars[name] ?: parent?.lookup(name)
    }

    /**
     * Evaluates [lit] for every index `0 until arrayLength(arrayType)` and
     * returns the resulting [ConstValue.ArrayValue].
     */
    fun evaluateArray(
        lit: FunctionLit,
        arrayType: WolinType,
        constSoFar: Map<String, ConstValue>,
        stepLimitPerElement: Int = DEFAULT_STEP_LIMIT_PER_ELEMENT,
        totalStepLimit: Int = DEFAULT_TOTAL_STEP_LIMIT,
    ): ConstValue.ArrayValue {
        val elementType = arrayType.elementType
            ?: throw SemaException("Array type $arrayType has no element type")
        val indexType = arrayType.indexType ?: Types.ubyte
        val length = arrayLength(arrayType)
        val paramName = lit.params.singleOrNull()
            ?: throw SemaException("Array generator must take 1 index parameter")

        val evaluator = Evaluator(constSoFar, stepLimitPerElement, totalStepLimit)
        val elements = ArrayList<ConstValue>(length)
        for (index in 0 until length) {
            evaluator.resetElementSteps()
            val scope = EvalScope()
            scope.declare(paramName, ConstValue.IntValue(ConstOps.mask(index.toLong(), indexType), indexType))
            val value = evaluator.evalFunctionBody(lit.body, scope, elementType)
            elements += value
        }
        return ConstValue.ArrayValue(elements, elementType, indexType, arrayType.count)
    }

    private class Evaluator(
        private val constSoFar: Map<String, ConstValue>,
        private val stepLimitPerElement: Int,
        private val totalStepLimit: Int,
    ) {
        private var elementSteps = 0
        private var totalSteps = 0

        fun resetElementSteps() {
            elementSteps = 0
        }

        private fun step() {
            elementSteps++
            totalSteps++
            if (elementSteps > stepLimitPerElement || totalSteps > totalStepLimit) {
                throw SemaException("Compile-time evaluation step limit exceeded in array generator")
            }
        }

        fun evalFunctionBody(body: List<Stmt>, scope: EvalScope, expectedType: WolinType): ConstValue {
            return try {
                evalBlockValue(body, scope)
                    ?: throw SemaException("Array generator must return a value of type $expectedType")
            } catch (ret: ReturnSignal) {
                ret.value
            } catch (_: BreakSignal) {
                throw SemaException("break outside of loop in array generator")
            } catch (_: ContinueSignal) {
                throw SemaException("continue outside of loop in array generator")
            }
        }

        private fun evalBlockValue(stmts: List<Stmt>, scope: EvalScope): ConstValue? {
            if (stmts.isEmpty()) return null
            for (i in 0 until stmts.lastIndex) {
                evalStmt(stmts[i], scope)
            }
            return evalTailStmt(stmts.last(), scope)
        }

        private fun evalTailStmt(stmt: Stmt, scope: EvalScope): ConstValue? = when (stmt) {
            is ExprStmt -> evalExpr(stmt.expr, scope)
            is BlockStmt -> evalBlockValue(stmt.body, EvalScope(scope))
            is IfStmt -> {
                step()
                val branch = if (evalBool(stmt.cond, scope)) stmt.then else stmt.otherwise
                evalBlockValue(branch, EvalScope(scope))
            }
            is WhenStmt -> evalWhen(stmt.subject, stmt.entries, scope)
            else -> {
                evalStmt(stmt, scope)
                null
            }
        }

        private fun evalStmt(stmt: Stmt, scope: EvalScope) {
            step()
            when (stmt) {
                is LocalDecl -> {
                    if (stmt.location != null) {
                        throw SemaException("Array generator cannot use fixed-address storage", stmt.line)
                    }
                    val value = stmt.init?.let { evalExpr(it, scope) } ?: zeroFor(stmt.type)
                    scope.declare(stmt.name, value)
                }
                is ExprStmt -> evalExpr(stmt.expr, scope)
                is BlockStmt -> {
                    val inner = EvalScope(scope)
                    stmt.body.forEach { evalStmt(it, inner) }
                }
                is DeferStmt -> {
                    val inner = EvalScope(scope)
                    stmt.body.forEach { evalStmt(it, inner) }
                }
                is IfStmt -> {
                    val branch = if (evalBool(stmt.cond, scope)) stmt.then else stmt.otherwise
                    val inner = EvalScope(scope)
                    branch.forEach { evalStmt(it, inner) }
                }
                is WhenStmt -> evalWhen(stmt.subject, stmt.entries, scope)
                is WhileStmt -> evalWhile(stmt, scope)
                is ForStmt -> evalFor(stmt, scope)
                is DestructuringDecl -> throw SemaException(
                    "Destructuring is not supported in array generators",
                    stmt.line,
                )
                is BreakStmt -> {
                    if (stmt.label != null) {
                        throw SemaException("Labelled jump in array generator is not supported")
                    }
                    throw BreakSignal()
                }
                is ContinueStmt -> {
                    if (stmt.label != null) {
                        throw SemaException("Labelled jump in array generator is not supported")
                    }
                    throw ContinueSignal()
                }
                is ReturnStmt -> {
                    val value = stmt.value?.let { evalExpr(it, scope) }
                        ?: throw SemaException("Array generator return must produce a value")
                    throw ReturnSignal(value)
                }
                is ReturnAtStmt -> throw SemaException("return@ in array generator is not supported")
                is LabelStmt -> throw SemaException("Labels in array generator are not supported")
                is WhenEntry -> Unit
            }
        }

        private fun evalWhile(stmt: WhileStmt, scope: EvalScope) {
            if (stmt.isDoWhile) {
                do {
                    step()
                    try {
                        val inner = EvalScope(scope)
                        stmt.body.forEach { evalStmt(it, inner) }
                    } catch (_: ContinueSignal) {
                        // continue to loop condition check
                    } catch (_: BreakSignal) {
                        break
                    }
                } while (evalBool(stmt.cond, scope))
                return
            }
            while (evalBool(stmt.cond, scope)) {
                step()
                try {
                    val inner = EvalScope(scope)
                    stmt.body.forEach { evalStmt(it, inner) }
                } catch (_: ContinueSignal) {
                    // continue to next iteration
                } catch (_: BreakSignal) {
                    break
                }
            }
        }

        private fun evalFor(stmt: ForStmt, scope: EvalScope) {
            val startVal = evalExpr(stmt.start, scope) as? ConstValue.IntValue
                ?: throw SemaException("For loop start must be an integer", stmt.line)
            val endVal = evalExpr(stmt.end, scope) as? ConstValue.IntValue
                ?: throw SemaException("For loop end must be an integer", stmt.line)
            val stepVal = stmt.step?.let {
                evalExpr(it, scope) as? ConstValue.IntValue
                    ?: throw SemaException("For loop step must be an integer", stmt.line)
            }
            val start = ConstOps.signedOrUnsigned(startVal)
            val end = ConstOps.signedOrUnsigned(endVal)
            val inc = stepVal?.let { ConstOps.signedOrUnsigned(it) } ?: 1L
            if (inc <= 0L) {
                throw SemaException("For loop step must be positive", stmt.line)
            }
            var cur = start
            while (when (stmt.kind) {
                    ForKind.UP_INCLUSIVE -> cur <= end
                    ForKind.UP_EXCLUSIVE -> cur < end
                    ForKind.DOWN_INCLUSIVE -> cur >= end
                }
            ) {
                step()
                val loopScope = EvalScope(scope)
                loopScope.declare(stmt.varName, ConstValue.IntValue(ConstOps.mask(cur, stmt.type), stmt.type))
                try {
                    stmt.body.forEach { evalStmt(it, loopScope) }
                } catch (_: ContinueSignal) {
                    // advance loop counter
                } catch (_: BreakSignal) {
                    break
                }
                when (stmt.kind) {
                    ForKind.UP_INCLUSIVE -> {
                        if (end - cur < inc) break
                        cur += inc
                    }
                    ForKind.UP_EXCLUSIVE -> {
                        if (end - cur <= inc) break
                        cur += inc
                    }
                    ForKind.DOWN_INCLUSIVE -> {
                        if (cur - end < inc) break
                        cur -= inc
                    }
                }
            }
        }

        private fun evalWhen(subject: Expr?, entries: List<WhenEntry>, scope: EvalScope): ConstValue? {
            val subjectValue = subject?.let { evalExpr(it, scope) }
            for (entry in entries) {
                step()
                val matched = if (entry.isElse) {
                    true
                } else {
                    entry.conditions.any { cond ->
                        if (subjectValue != null) {
                            val cv = evalExpr(cond, scope)
                            (ConstOps.evalBinary("==", subjectValue, cv, Types.bool) as? ConstValue.BoolValue)?.value
                                ?: false
                        } else {
                            evalBool(cond, scope)
                        }
                    }
                }
                if (matched) {
                    return evalBlockValue(entry.body, EvalScope(scope))
                }
            }
            return null
        }

        private fun evalBool(expr: Expr, scope: EvalScope): Boolean {
            val v = evalExpr(expr, scope) as? ConstValue.BoolValue
                ?: throw SemaException("Expected boolean value in array generator")
            return v.value
        }

        private fun evalExpr(expr: Expr, scope: EvalScope): ConstValue {
            step()
            return when (expr) {
                is IntLit -> ConstValue.IntValue(ConstOps.mask(expr.value, expr.type), expr.type)
                is CharLit -> ConstValue.IntValue(expr.value.toLong(), expr.type)
                is RealLit -> ConstOps.finiteFloat(expr.value)
                    ?: throw SemaException("Non-finite float in array generator")
                is BoolLit -> ConstValue.BoolValue(expr.value)
                is VarRef -> evalVarRef(expr, scope)
                is MemberAccess -> expr.enumValue?.let { ConstValue.IntValue(it, expr.type) }
                    ?: if (expr.owner == null && (expr.name == "lo" || expr.name == "hi")) {
                        ConstOps.evalExtractPart(expr.name, evalExpr(expr.receiver, scope), expr.type)
                    } else {
                        null
                    }
                    ?: throw SemaException("Unsupported member access '${expr.name}' in array generator")
                is UnaryOp -> evalUnary(expr, scope)
                is BinaryOp -> evalBinary(expr, scope)
                is RotateExpr -> ConstOps.evalRotate(
                    expr.left,
                    evalExpr(expr.value, scope),
                    expr.count?.let { evalExpr(it, scope) },
                    expr.type,
                ) ?: throw SemaException("Unsupported rotation in array generator")
                is JoinWordsExpr -> ConstOps.evalJoinWords(
                    evalExpr(expr.hi, scope),
                    evalExpr(expr.lo, scope),
                    expr.type,
                ) ?: throw SemaException("Unsupported word join in array generator")
                is SizeOfExpr -> ConstValue.IntValue(expr.byteSize.toLong(), Types.uword)
                is Convert -> {
                    val v = evalExpr(expr.value, scope)
                    ConstOps.evalConvert(v, expr.to)
                        ?: throw SemaException("Unsupported conversion in array generator")
                }
                is ArrayAccess -> evalArrayAccess(expr, scope)
                is IfExpr -> {
                    val branch = if (evalBool(expr.cond, scope)) expr.then else expr.otherwise
                    evalBlockValue(branch, EvalScope(scope))
                        ?: throw SemaException("if expression in array generator produced no value")
                }
                is WhenExpr -> evalWhen(expr.subject, expr.entries, scope)
                    ?: throw SemaException("when expression in array generator produced no value")
                is Assign -> evalAssign(expr, scope)
                is Call -> throw SemaException("Array generator cannot call functions at compile time")
                else -> throw SemaException("Unsupported expression in array generator")
            }
        }

        private fun evalVarRef(expr: VarRef, scope: EvalScope): ConstValue {
            scope.lookup(expr.name)?.let { return it.value }
            constSoFar[expr.name]?.let { return it }
            throw SemaException("Array generator cannot reference runtime entity '${expr.name}'")
        }

        private fun evalUnary(expr: UnaryOp, scope: EvalScope): ConstValue {
            if (expr.op == "++" || expr.op == "--") {
                val target = expr.operand as? VarRef
                    ?: throw SemaException("Unsupported increment target in array generator")
                val slot = scope.lookup(target.name)
                    ?: throw SemaException("Cannot modify '${target.name}' in array generator")
                val old = slot.value as? ConstValue.IntValue
                    ?: throw SemaException("Cannot increment non-integer in array generator")
                val delta = if (expr.op == "++") 1L else -1L
                val updated = ConstValue.IntValue(ConstOps.mask(old.bits + delta, expr.type), expr.type)
                slot.value = updated
                return if (expr.prefix) updated else old
            }
            val operand = evalExpr(expr.operand, scope)
            return ConstOps.evalUnary(expr.op, operand, expr.type)
                ?: throw SemaException("Unsupported unary operator '${expr.op}' in array generator")
        }

        private fun evalBinary(expr: BinaryOp, scope: EvalScope): ConstValue {
            if (expr.op == "&&") {
                return if (!evalBool(expr.left, scope)) ConstValue.BoolValue(false)
                else ConstValue.BoolValue(evalBool(expr.right, scope))
            }
            if (expr.op == "||") {
                return if (evalBool(expr.left, scope)) ConstValue.BoolValue(true)
                else ConstValue.BoolValue(evalBool(expr.right, scope))
            }
            val left = evalExpr(expr.left, scope)
            val right = evalExpr(expr.right, scope)
            val result = ConstOps.evalBinary(expr.op, left, right, expr.type)
            if (result != null) return result
            if (expr.op == "/" || expr.op == "%") {
                throw SemaException("Division by zero in array generator")
            }
            throw SemaException("Unsupported binary operator '${expr.op}' in array generator")
        }

        private fun evalArrayAccess(expr: ArrayAccess, scope: EvalScope): ConstValue {
            val arr = evalExpr(expr.array, scope) as? ConstValue.ArrayValue
                ?: throw SemaException("Array generator cannot index non-constant array")
            val idx = evalExpr(expr.index, scope) as? ConstValue.IntValue
                ?: throw SemaException("Array index must be an integer in array generator")
            val length = arr.count
                ?: if (arr.indexType.kind == TypeKind.UWORD || arr.indexType.kind == TypeKind.WORD) 65536 else 256
            val indexVal = ConstOps.signedOrUnsigned(idx)
            return ConstOps.evalArrayRead(arr, idx)
                ?: throw SemaException("Constant array index $indexVal out of bounds 0..${length - 1}")
        }

        private fun evalAssign(expr: Assign, scope: EvalScope): ConstValue {
            val target = expr.target as? VarRef
                ?: throw SemaException("Array generator can only assign to local variables")
            val slot = scope.lookup(target.name)
                ?: throw SemaException("Array generator cannot assign to '${target.name}'")
            val rhs = evalExpr(expr.value, scope)
            val updated = when (expr.op) {
                "=" -> rhs
                "+=", "-=", "*=", "/=", "%=" -> {
                    val binOp = expr.op.removeSuffix("=")
                    ConstOps.evalBinary(binOp, slot.value, rhs, expr.type)
                        ?: if (binOp == "/" || binOp == "%") {
                            throw SemaException("Division by zero in array generator")
                        } else {
                            throw SemaException("Unsupported assignment '${expr.op}' in array generator")
                        }
                }
                ":=", "|=", "&=", ".=" -> {
                    val cur = slot.value as? ConstValue.IntValue
                        ?: throw SemaException("Bit assignment requires integer target in array generator")
                    val maskVal = rhs as? ConstValue.IntValue
                        ?: throw SemaException("Bit assignment requires integer mask in array generator")
                    val curBits = ConstOps.mask(cur.bits, expr.type)
                    val maskBits = ConstOps.mask(maskVal.bits, expr.type)
                    val nextBits = when (expr.op) {
                        ":=", "|=" -> curBits or maskBits
                        "&=" -> curBits and maskBits
                        ".=" -> curBits and maskBits.inv()
                        else -> curBits
                    }
                    ConstValue.IntValue(ConstOps.mask(nextBits, expr.type), expr.type)
                }
                else -> throw SemaException("Unsupported assignment '${expr.op}' in array generator")
            }
            slot.value = updated
            return updated
        }
    }
}
