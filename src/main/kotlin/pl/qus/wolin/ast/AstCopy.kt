package pl.qus.wolin.ast

import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.WolinType

/**
 * A deep copy of a statement list.
 *
 * A trait's default body is one AST shared by every implementor. The checker
 * resolves a body in place — it records the method a `this.call()` reaches,
 * the struct a field access belongs to, the type of every literal — so
 * sharing the nodes would let the last implementor's resolution decide for
 * all of them. Each implementor therefore checks its own copy.
 *
 * The copy keeps the syntax and drops what the checker fills in: a call's
 * resolved method and prefix, a member access's owner and enum value, a
 * function literal's parameter types. Types are copied as well, because the
 * checker retags them in place.
 */
internal fun copyBody(stmts: List<Stmt>): List<Stmt> = stmts.map { copyStmt(it, emptyMap()) }

/** Deep copy of [stmts] replacing every `this` expression with a reference to [selfName]. */
internal fun copyBodyReplacingThis(stmts: List<Stmt>, selfName: String): List<Stmt> =
    stmts.map { copyStmt(it, emptyMap(), selfName) }

internal fun substituteFunDecl(
    decl: FunDecl,
    typeMap: Map<String, WolinType>,
    concreteTypeArgs: List<WolinType>,
): FunDecl = FunDecl(
    name = decl.name,
    params = decl.params.map { p ->
        val subType = substituteType(p.type, typeMap)
        val subLoc = (p.location as? DynamicAddress)?.let {
            DynamicAddress(copyExpr(it.expr, typeMap), subType.kind == TypeKind.ARRAY)
        } ?: p.location
        Param(
            p.name,
            subType,
            subLoc,
            isOut = p.isOut,
            isVar = p.isVar,
            isView = p.isView,
            isVolatile = p.isVolatile,
            defaultValue = p.defaultValue?.let { copyExpr(it, typeMap) },
        )
    },
    retType = decl.retType?.let { substituteType(it, typeMap) },
    body = decl.body.map { copyStmt(it, typeMap) },
    isInterrupt = decl.isInterrupt,
    fixedAddress = decl.fixedAddress,
    returnAt = decl.returnAt,
    retLocation = decl.retLocation,
    isAbstract = decl.isAbstract,
    isExternal = decl.isExternal,
    owner = decl.owner,
    traitName = decl.traitName,
    isInline = decl.isInline,
    isNoinline = decl.isNoinline,
    isNaked = decl.isNaked,
    typeParams = emptyList(),
    visibility = decl.visibility,
    receiverType = decl.receiverType?.let { substituteType(it, typeMap) },
    section = decl.section,
    noUnroll = decl.noUnroll,
).apply {
    overlayId = decl.overlayId
    monomorphizedTypeArgs = concreteTypeArgs
}

private fun substituteType(t: WolinType, typeMap: Map<String, WolinType>): WolinType {
    if (t.kind == TypeKind.TYPE_PARAM && typeMap.isNotEmpty()) {
        val mapped = typeMap[t.typeParamName]
        if (mapped != null) return copyType(mapped, emptyMap()).let {
            if (t.nullable) it.copy(nullable = true) else it
        }
    }
    return copyType(t, typeMap)
}

private fun copyType(t: WolinType, typeMap: Map<String, WolinType> = emptyMap()): WolinType = WolinType(
    kind = t.kind,
    nullable = t.nullable,
    elementType = t.elementType?.let { substituteType(it, typeMap) },
    indexType = t.indexType?.let { substituteType(it, typeMap) },
    count = t.count,
    params = t.params.map { substituteType(it, typeMap) },
    retType = t.retType?.let { substituteType(it, typeMap) },
    structName = t.structName,
    traitName = t.traitName,
    isSlice = t.isSlice,
    typeParamName = t.typeParamName,
    paramModes = t.paramModes.toList(),
    receiverType = t.receiverType?.let { substituteType(it, typeMap) },
    enumName = t.enumName,
    tupleTypes = t.tupleTypes.map { substituteType(it, typeMap) },
)

private fun copyEntry(e: WhenEntry, typeMap: Map<String, WolinType>, replaceThis: String? = null): WhenEntry = WhenEntry(
    conditions = e.conditions.map { copyExpr(it, typeMap, replaceThis) },
    body = e.body.map { copyStmt(it, typeMap, replaceThis) },
    isElse = e.isElse,
)

private fun copyStmt(s: Stmt, typeMap: Map<String, WolinType>, replaceThis: String? = null): Stmt = when (s) {
    is LocalDecl -> {
        val subType = substituteType(s.type, typeMap)
        LocalDecl(
            name = s.name,
            type = subType,
            init = s.init?.let { copyExpr(it, typeMap, replaceThis) },
            isVal = s.isVal,
            location = (s.location as? DynamicAddress)?.let {
                DynamicAddress(copyExpr(it.expr, typeMap, replaceThis), subType.kind == TypeKind.ARRAY)
            } ?: s.location,
            declaredType = s.declaredType?.let { substituteType(it, typeMap) },
            line = s.line,
            isConst = s.isConst,
            isVolatile = s.isVolatile,
        )
    }
    is DestructuringDecl -> DestructuringDecl(
        names = s.names,
        declaredTypes = s.declaredTypes.map { it?.let { t -> substituteType(t, typeMap) } },
        init = s.init?.let { copyExpr(it, typeMap, replaceThis) },
        isVal = s.isVal,
        line = s.line,
        componentTypes = s.componentTypes.map { substituteType(it, typeMap) },
    )
    is ExprStmt -> ExprStmt(copyExpr(s.expr, typeMap, replaceThis))
    is IfStmt -> IfStmt(copyExpr(s.cond, typeMap, replaceThis), s.then.map { copyStmt(it, typeMap, replaceThis) }, s.otherwise.map { copyStmt(it, typeMap, replaceThis) })
    is WhileStmt -> WhileStmt(copyExpr(s.cond, typeMap, replaceThis), s.body.map { copyStmt(it, typeMap, replaceThis) }, s.isDoWhile, s.noUnroll)
    is ForStmt -> ForStmt(
        varName = s.varName,
        declaredType = s.declaredType?.let { substituteType(it, typeMap) },
        start = copyExpr(s.start, typeMap, replaceThis),
        end = copyExpr(s.end, typeMap, replaceThis),
        step = s.step?.let { copyExpr(it, typeMap, replaceThis) },
        kind = s.kind,
        body = s.body.map { copyStmt(it, typeMap, replaceThis) },
        line = s.line,
        varLocation = s.varLocation,
        noUnroll = s.noUnroll,
    )
    is BreakStmt -> s
    is ContinueStmt -> s
    is ReturnStmt -> ReturnStmt(s.value?.let { copyExpr(it, typeMap, replaceThis) })
    is ReturnAtStmt -> s
    is LabelStmt -> s
    is DeferStmt -> DeferStmt(s.body.map { copyStmt(it, typeMap, replaceThis) }, s.line)
    is BlockStmt -> BlockStmt(s.body.map { copyStmt(it, typeMap, replaceThis) })
    is WhenStmt -> WhenStmt(s.subject?.let { copyExpr(it, typeMap, replaceThis) }, s.entries.map { copyEntry(it, typeMap, replaceThis) })
    is WhenEntry -> copyEntry(s, typeMap, replaceThis)
}

private fun copyExpr(e: Expr, typeMap: Map<String, WolinType>, replaceThis: String? = null): Expr = when (e) {
    is IntLit -> IntLit(e.value, substituteType(e.type, typeMap))
    is RealLit -> RealLit(e.value, substituteType(e.type, typeMap))
    is BoolLit -> BoolLit(e.value, substituteType(e.type, typeMap))
    is CharLit -> CharLit(e.value, substituteType(e.type, typeMap))
    is StringLit -> StringLit(e.bytes, substituteType(e.type, typeMap))
    is StringTemplate -> StringTemplate(
        parts = e.parts.map { part ->
            when (part) {
                is Ast.StringTemplate.Literal -> Ast.StringTemplate.Literal(part.bytes)
                is Ast.StringTemplate.Value -> Ast.StringTemplate.Value(copyExpr(part.expr, typeMap, replaceThis))
            }
        },
        type = substituteType(e.type, typeMap),
        ascii = e.ascii,
    )
    is VarRef -> VarRef(e.name, substituteType(e.type, typeMap))
    is UnaryOp -> UnaryOp(e.op, copyExpr(e.operand, typeMap, replaceThis), substituteType(e.type, typeMap), e.prefix)
    is BinaryOp -> BinaryOp(e.op, copyExpr(e.left, typeMap, replaceThis), copyExpr(e.right, typeMap, replaceThis), substituteType(e.type, typeMap))
    is IsCheck -> IsCheck(
        copyExpr(e.value, typeMap, replaceThis),
        substituteType(e.targetType, typeMap),
        e.negated,
        substituteType(e.type, typeMap),
    )
    is AsCast -> AsCast(
        copyExpr(e.value, typeMap, replaceThis),
        substituteType(e.targetType, typeMap),
        substituteType(e.type, typeMap),
    )
    is Call -> Call(
        copyExpr(e.callee, typeMap, replaceThis),
        e.args.map { copyExpr(it, typeMap, replaceThis) },
        substituteType(e.type, typeMap),
        e.line,
        e.typeArgs.map { substituteType(it, typeMap) },
        e.argNames.toList(),
        e.trailingLambdaCount,
    )
    is ThisRef -> if (replaceThis != null) VarRef(replaceThis, substituteType(e.type, typeMap)) else ThisRef(substituteType(e.type, typeMap))
    is MemberAccess -> MemberAccess(copyExpr(e.receiver, typeMap, replaceThis), e.name, substituteType(e.type, typeMap))
    is Assign -> Assign(copyExpr(e.target, typeMap, replaceThis), copyExpr(e.value, typeMap, replaceThis), substituteType(e.type, typeMap), e.op)
    is FunctionLit -> FunctionLit(e.params, e.body.map { copyStmt(it, typeMap, replaceThis) }, substituteType(e.type, typeMap))
    is IfExpr -> IfExpr(
        copyExpr(e.cond, typeMap, replaceThis),
        e.then.map { copyStmt(it, typeMap, replaceThis) },
        e.otherwise.map { copyStmt(it, typeMap, replaceThis) },
        substituteType(e.type, typeMap),
    )
    is WhenExpr -> WhenExpr(
        e.subject?.let { copyExpr(it, typeMap, replaceThis) },
        e.entries.map { copyEntry(it, typeMap, replaceThis) },
        substituteType(e.type, typeMap),
    )
    is ArrayAccess -> ArrayAccess(copyExpr(e.array, typeMap, replaceThis), copyExpr(e.index, typeMap, replaceThis), substituteType(e.type, typeMap))
    is ArrayLiteral -> ArrayLiteral(e.elements.map { copyExpr(it, typeMap, replaceThis) }, substituteType(e.type, typeMap), e.isIncbin)
    is TupleLit -> TupleLit(e.elements.map { copyExpr(it, typeMap, replaceThis) }, substituteType(e.type, typeMap))
    is Convert -> Convert(copyExpr(e.value, typeMap, replaceThis), substituteType(e.to, typeMap), substituteType(e.type, typeMap))
    is NullLit -> NullLit(substituteType(e.type, typeMap))
    is AsmExpr -> AsmExpr(e.template, e.constraints, e.args.map { copyExpr(it, typeMap, replaceThis) }, substituteType(e.type, typeMap))
    is AddrOf -> AddrOf(copyExpr(e.target, typeMap, replaceThis), substituteType(e.type, typeMap))
    is SliceExpr -> SliceExpr(copyExpr(e.array, typeMap, replaceThis), copyExpr(e.offset, typeMap, replaceThis), substituteType(e.type, typeMap))
    is StrBytesExpr -> StrBytesExpr(copyExpr(e.value, typeMap, replaceThis), substituteType(e.type, typeMap))
    is RotateExpr -> RotateExpr(e.left, copyExpr(e.value, typeMap, replaceThis), e.count?.let { copyExpr(it, typeMap, replaceThis) }, substituteType(e.type, typeMap))
    is JoinWordsExpr -> JoinWordsExpr(copyExpr(e.hi, typeMap, replaceThis), copyExpr(e.lo, typeMap, replaceThis), substituteType(e.targetType, typeMap), substituteType(e.type, typeMap))
    is SizeOfExpr -> SizeOfExpr(e.targetType?.let { substituteType(it, typeMap) }, e.targetExpr?.let { copyExpr(it, typeMap, replaceThis) }, substituteType(e.type, typeMap), e.line)
    is FreeClosureExpr -> FreeClosureExpr(copyExpr(e.target, typeMap, replaceThis), substituteType(e.type, typeMap), e.line)
}
