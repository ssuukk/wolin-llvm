package pl.qus.wolin.ast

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
internal fun copyBody(stmts: List<Stmt>): List<Stmt> = stmts.map { copyStmt(it) }

private fun copyType(t: WolinType): WolinType = WolinType(
    kind = t.kind,
    nullable = t.nullable,
    elementType = t.elementType?.let { copyType(it) },
    indexType = t.indexType?.let { copyType(it) },
    count = t.count,
    params = t.params.map { copyType(it) },
    retType = t.retType?.let { copyType(it) },
    structName = t.structName,
    traitName = t.traitName,
    isSlice = t.isSlice,
)

private fun copyEntry(e: WhenEntry): WhenEntry = WhenEntry(
    conditions = e.conditions.map { copyExpr(it) },
    body = copyBody(e.body),
    isElse = e.isElse,
)

private fun copyStmt(s: Stmt): Stmt = when (s) {
    is LocalDecl -> LocalDecl(
        name = s.name,
        type = copyType(s.type),
        init = s.init?.let { copyExpr(it) },
        isVal = s.isVal,
        location = (s.location as? DynamicAddress)?.let { DynamicAddress(copyExpr(it.expr), it.isArray) }
            ?: s.location,
        declaredType = s.declaredType?.let { copyType(it) },
        line = s.line,
        isConst = s.isConst,
        isVolatile = s.isVolatile,
    )
    is ExprStmt -> ExprStmt(copyExpr(s.expr))
    is IfStmt -> IfStmt(copyExpr(s.cond), copyBody(s.then), copyBody(s.otherwise))
    is WhileStmt -> WhileStmt(copyExpr(s.cond), copyBody(s.body), s.isDoWhile)
    is ForStmt -> ForStmt(
        varName = s.varName,
        declaredType = s.declaredType?.let { copyType(it) },
        start = copyExpr(s.start),
        end = copyExpr(s.end),
        step = s.step?.let { copyExpr(it) },
        kind = s.kind,
        body = copyBody(s.body),
        line = s.line,
        varLocation = s.varLocation,
    )
    is BreakStmt -> s
    is ContinueStmt -> s
    is ReturnStmt -> ReturnStmt(s.value?.let { copyExpr(it) })
    is ReturnAtStmt -> s
    is LabelStmt -> s
    is BlockStmt -> BlockStmt(copyBody(s.body))
    is WhenStmt -> WhenStmt(s.subject?.let { copyExpr(it) }, s.entries.map { copyEntry(it) })
    is WhenEntry -> copyEntry(s)
}

private fun copyExpr(e: Expr): Expr = when (e) {
    is IntLit -> IntLit(e.value, copyType(e.type))
    is RealLit -> RealLit(e.value, copyType(e.type))
    is BoolLit -> BoolLit(e.value, copyType(e.type))
    is CharLit -> CharLit(e.value, copyType(e.type))
    is StringLit -> StringLit(e.bytes, copyType(e.type))
    is StringTemplate -> StringTemplate(
        parts = e.parts.map { part ->
            when (part) {
                is Ast.StringTemplate.Literal -> Ast.StringTemplate.Literal(part.bytes)
                is Ast.StringTemplate.Value -> Ast.StringTemplate.Value(copyExpr(part.expr))
            }
        },
        type = copyType(e.type),
    )
    is VarRef -> VarRef(e.name, copyType(e.type))
    is UnaryOp -> UnaryOp(e.op, copyExpr(e.operand), copyType(e.type), e.prefix)
    is BinaryOp -> BinaryOp(e.op, copyExpr(e.left), copyExpr(e.right), copyType(e.type))
    is Call -> Call(copyExpr(e.callee), e.args.map { copyExpr(it) }, copyType(e.type))
    is ThisRef -> ThisRef(copyType(e.type))
    is MemberAccess -> MemberAccess(copyExpr(e.receiver), e.name, copyType(e.type))
    is Assign -> Assign(copyExpr(e.target), copyExpr(e.value), copyType(e.type), e.op)
    is FunctionLit -> FunctionLit(e.params, copyBody(e.body), copyType(e.type))
    is IfExpr -> IfExpr(
        copyExpr(e.cond),
        copyBody(e.then),
        copyBody(e.otherwise),
        copyType(e.type),
    )
    is WhenExpr -> WhenExpr(
        e.subject?.let { copyExpr(it) },
        e.entries.map { copyEntry(it) },
        copyType(e.type),
    )
    is ArrayAccess -> ArrayAccess(copyExpr(e.array), copyExpr(e.index), copyType(e.type))
    is ArrayLiteral -> ArrayLiteral(e.elements.map { copyExpr(it) }, copyType(e.type), e.isIncbin)
    is Convert -> Convert(copyExpr(e.value), copyType(e.to), copyType(e.type))
    is NullLit -> NullLit(copyType(e.type))
    is AsmExpr -> AsmExpr(e.template, e.constraints, e.args.map { copyExpr(it) }, copyType(e.type))
    is AddrOf -> AddrOf(copyExpr(e.target), copyType(e.type))
    is SliceExpr -> SliceExpr(copyExpr(e.array), copyExpr(e.offset), copyType(e.type))
    is RotateExpr -> RotateExpr(e.left, copyExpr(e.value), e.count?.let { copyExpr(it) }, copyType(e.type))
    is JoinWordsExpr -> JoinWordsExpr(copyExpr(e.hi), copyExpr(e.lo), copyType(e.targetType), copyType(e.type))
}
