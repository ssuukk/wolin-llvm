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
).apply {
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
)

private fun copyEntry(e: WhenEntry, typeMap: Map<String, WolinType>): WhenEntry = WhenEntry(
    conditions = e.conditions.map { copyExpr(it, typeMap) },
    body = e.body.map { copyStmt(it, typeMap) },
    isElse = e.isElse,
)

private fun copyStmt(s: Stmt, typeMap: Map<String, WolinType>): Stmt = when (s) {
    is LocalDecl -> {
        val subType = substituteType(s.type, typeMap)
        LocalDecl(
            name = s.name,
            type = subType,
            init = s.init?.let { copyExpr(it, typeMap) },
            isVal = s.isVal,
            location = (s.location as? DynamicAddress)?.let {
                DynamicAddress(copyExpr(it.expr, typeMap), subType.kind == TypeKind.ARRAY)
            } ?: s.location,
            declaredType = s.declaredType?.let { substituteType(it, typeMap) },
            line = s.line,
            isConst = s.isConst,
            isVolatile = s.isVolatile,
        )
    }
    is ExprStmt -> ExprStmt(copyExpr(s.expr, typeMap))
    is IfStmt -> IfStmt(copyExpr(s.cond, typeMap), s.then.map { copyStmt(it, typeMap) }, s.otherwise.map { copyStmt(it, typeMap) })
    is WhileStmt -> WhileStmt(copyExpr(s.cond, typeMap), s.body.map { copyStmt(it, typeMap) }, s.isDoWhile)
    is ForStmt -> ForStmt(
        varName = s.varName,
        declaredType = s.declaredType?.let { substituteType(it, typeMap) },
        start = copyExpr(s.start, typeMap),
        end = copyExpr(s.end, typeMap),
        step = s.step?.let { copyExpr(it, typeMap) },
        kind = s.kind,
        body = s.body.map { copyStmt(it, typeMap) },
        line = s.line,
        varLocation = s.varLocation,
    )
    is BreakStmt -> s
    is ContinueStmt -> s
    is ReturnStmt -> ReturnStmt(s.value?.let { copyExpr(it, typeMap) })
    is ReturnAtStmt -> s
    is LabelStmt -> s
    is DeferStmt -> DeferStmt(s.body.map { copyStmt(it, typeMap) }, s.line)
    is BlockStmt -> BlockStmt(s.body.map { copyStmt(it, typeMap) })
    is WhenStmt -> WhenStmt(s.subject?.let { copyExpr(it, typeMap) }, s.entries.map { copyEntry(it, typeMap) })
    is WhenEntry -> copyEntry(s, typeMap)
}

private fun copyExpr(e: Expr, typeMap: Map<String, WolinType>): Expr = when (e) {
    is IntLit -> IntLit(e.value, substituteType(e.type, typeMap))
    is RealLit -> RealLit(e.value, substituteType(e.type, typeMap))
    is BoolLit -> BoolLit(e.value, substituteType(e.type, typeMap))
    is CharLit -> CharLit(e.value, substituteType(e.type, typeMap))
    is StringLit -> StringLit(e.bytes, substituteType(e.type, typeMap))
    is StringTemplate -> StringTemplate(
        parts = e.parts.map { part ->
            when (part) {
                is Ast.StringTemplate.Literal -> Ast.StringTemplate.Literal(part.bytes)
                is Ast.StringTemplate.Value -> Ast.StringTemplate.Value(copyExpr(part.expr, typeMap))
            }
        },
        type = substituteType(e.type, typeMap),
    )
    is VarRef -> VarRef(e.name, substituteType(e.type, typeMap))
    is UnaryOp -> UnaryOp(e.op, copyExpr(e.operand, typeMap), substituteType(e.type, typeMap), e.prefix)
    is BinaryOp -> BinaryOp(e.op, copyExpr(e.left, typeMap), copyExpr(e.right, typeMap), substituteType(e.type, typeMap))
    is Call -> Call(
        copyExpr(e.callee, typeMap),
        e.args.map { copyExpr(it, typeMap) },
        substituteType(e.type, typeMap),
        e.line,
        e.typeArgs.map { substituteType(it, typeMap) },
        e.argNames.toList(),
        e.trailingLambdaCount,
    )
    is ThisRef -> ThisRef(substituteType(e.type, typeMap))
    is MemberAccess -> MemberAccess(copyExpr(e.receiver, typeMap), e.name, substituteType(e.type, typeMap))
    is Assign -> Assign(copyExpr(e.target, typeMap), copyExpr(e.value, typeMap), substituteType(e.type, typeMap), e.op)
    is FunctionLit -> FunctionLit(e.params, e.body.map { copyStmt(it, typeMap) }, substituteType(e.type, typeMap))
    is IfExpr -> IfExpr(
        copyExpr(e.cond, typeMap),
        e.then.map { copyStmt(it, typeMap) },
        e.otherwise.map { copyStmt(it, typeMap) },
        substituteType(e.type, typeMap),
    )
    is WhenExpr -> WhenExpr(
        e.subject?.let { copyExpr(it, typeMap) },
        e.entries.map { copyEntry(it, typeMap) },
        substituteType(e.type, typeMap),
    )
    is ArrayAccess -> ArrayAccess(copyExpr(e.array, typeMap), copyExpr(e.index, typeMap), substituteType(e.type, typeMap))
    is ArrayLiteral -> ArrayLiteral(e.elements.map { copyExpr(it, typeMap) }, substituteType(e.type, typeMap), e.isIncbin)
    is Convert -> Convert(copyExpr(e.value, typeMap), substituteType(e.to, typeMap), substituteType(e.type, typeMap))
    is NullLit -> NullLit(substituteType(e.type, typeMap))
    is AsmExpr -> AsmExpr(e.template, e.constraints, e.args.map { copyExpr(it, typeMap) }, substituteType(e.type, typeMap))
    is AddrOf -> AddrOf(copyExpr(e.target, typeMap), substituteType(e.type, typeMap))
    is SliceExpr -> SliceExpr(copyExpr(e.array, typeMap), copyExpr(e.offset, typeMap), substituteType(e.type, typeMap))
    is StrBytesExpr -> StrBytesExpr(copyExpr(e.value, typeMap), substituteType(e.type, typeMap))
    is RotateExpr -> RotateExpr(e.left, copyExpr(e.value, typeMap), e.count?.let { copyExpr(it, typeMap) }, substituteType(e.type, typeMap))
    is JoinWordsExpr -> JoinWordsExpr(copyExpr(e.hi, typeMap), copyExpr(e.lo, typeMap), substituteType(e.targetType, typeMap), substituteType(e.type, typeMap))
    is SizeOfExpr -> SizeOfExpr(e.targetType?.let { substituteType(it, typeMap) }, e.targetExpr?.let { copyExpr(it, typeMap) }, substituteType(e.type, typeMap), e.line)
    is FreeClosureExpr -> FreeClosureExpr(copyExpr(e.target, typeMap), substituteType(e.type, typeMap), e.line)
}
