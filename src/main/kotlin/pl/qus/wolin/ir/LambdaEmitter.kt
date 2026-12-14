package pl.qus.wolin.ir

import pl.qus.wolin.ast.ForeignGlobal
import pl.qus.wolin.ast.FunctionLit
import pl.qus.wolin.ast.GlobalDecl
import pl.qus.wolin.ast.Param
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.Types

/**
 * Emits a function literal as a module-level function and returns a pointer
 * to it.
 *
 * Each literal receives `ptr %__env` as a hidden first parameter.
 * Non-capturing literals receive `null`; capturing literals unpack their
 * captured values/pointers from `%__env` before executing the body.
 *
 * A module holds one function open at a time, so the literal's function
 * cannot be emitted while the enclosing one is open: [emit] collects the
 * literal and [emitCollected] writes the functions out once the enclosing
 * function is closed (including any nested literals discovered while emitting
 * outer literals).
 */
class LambdaEmitter(
    private val b: IrBuilder,
    private val stmt: StmtEmitter,
    private val prefix: String,
) {
    private var counter = 0
    private val collected = mutableListOf<Triple<String, FunctionLit, String>>()

    /**
     * Registers [lit] for emission and returns its `@name` function pointer.
     */
    fun emit(lit: FunctionLit, globals: List<GlobalDecl>): IrValue {
        val name = "${prefix}.lambda_function_$counter"
        counter++
        collected += Triple(name, lit, stmt.activeModulePrefix())
        return IrValue("@\"$name\"", IrType.Ptr)
    }

    /** Emits the functions of the literals collected by [emit] (including nested lambdas). */
    fun emitCollected(
        globals: List<GlobalDecl>,
        foreignGlobals: List<ForeignGlobal> = emptyList(),
    ) {
        var idx = 0
        while (idx < collected.size) {
            val (name, lit, ownerPrefix) = collected[idx]
            emitFunction(name, lit, ownerPrefix, globals, foreignGlobals)
            idx++
        }
    }

    /** Emits one literal's function under [name] with hidden `ptr %__env` first. */
    private fun emitFunction(
        name: String,
        lit: FunctionLit,
        ownerPrefix: String,
        globals: List<GlobalDecl>,
        foreignGlobals: List<ForeignGlobal>,
    ) {
        val paramTypes = lit.paramTypes
        val envParam = IrValue("%__env", IrType.Ptr)
        val userParams = lit.params.mapIndexed { index, param ->
            IrValue("%$param", TypeMapper.irParam(paramTypes.getOrElse(index) { Types.unit }))
        }
        val params = listOf(envParam) + userParams
        val retType = lit.type.retType ?: Types.unit
        b.startFunction(name, TypeMapper.irReturn(retType), params)
        val fn = pl.qus.wolin.ast.FunDecl(
            name = name,
            params = lit.params.mapIndexed { index, param ->
                Param(param, paramTypes.getOrElse(index) { Types.unit }, null)
            },
            retType = retType,
            body = lit.body,
            isInterrupt = false,
            fixedAddress = null,
            returnAt = emptyList(),
        )
        stmt.returnsLastExpression = (retType.kind != TypeKind.UNIT)
        stmt.startFunction(
            prefix = prefix,
            params = userParams,
            globals = globals,
            fn = fn,
            foreignGlobals = foreignGlobals,
            captures = lit.captures,
            envParam = envParam,
            isInlineEnv = lit.isInlineEnv,
            isHeapEnv = lit.isHeapEnv,
            activePrefixOverride = ownerPrefix,
        )
        stmt.returnsLastExpression = false
        b.endFunction()
    }
}
