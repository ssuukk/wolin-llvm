package pl.qus.wolin.sema

import pl.qus.wolin.ast.AddrOf
import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.ArrayLiteral
import pl.qus.wolin.ast.AsCast
import pl.qus.wolin.ast.AsmExpr
import pl.qus.wolin.ast.Assign
import pl.qus.wolin.ast.Ast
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
import pl.qus.wolin.ast.DynamicAddress
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.ExprStmt
import pl.qus.wolin.ast.ForStmt
import pl.qus.wolin.ast.FreeClosureExpr
import pl.qus.wolin.ast.TupleLit
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.FunctionLit
import pl.qus.wolin.ast.IfExpr
import pl.qus.wolin.ast.IfStmt
import pl.qus.wolin.ast.IntLit
import pl.qus.wolin.ast.IsCheck
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.LabelStmt
import pl.qus.wolin.ast.LocalDecl
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.NullLit
import pl.qus.wolin.ast.Program
import pl.qus.wolin.ast.RealLit
import pl.qus.wolin.ast.ReturnAtStmt
import pl.qus.wolin.ast.ReturnStmt
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.SizeOfExpr
import pl.qus.wolin.ast.SliceExpr
import pl.qus.wolin.ast.Stmt
import pl.qus.wolin.ast.StrBytesExpr
import pl.qus.wolin.ast.StringLit
import pl.qus.wolin.ast.StringTemplate
import pl.qus.wolin.ast.ThisRef
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.ast.WhenEntry
import pl.qus.wolin.ast.WhenExpr
import pl.qus.wolin.ast.WhenStmt
import pl.qus.wolin.ast.WhileStmt
import pl.qus.wolin.driver.Mangler
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Whole-program Rapid Type Analysis (RTA) for vtable slot pruning.
 *
 * Starting from program entry points (`main()`, `interrupt fun` handlers, and
 * global/field initialisers), computes the fixpoint of:
 *  - reachable functions, methods, closures, and `own T` `Drop.drop` cleanups;
 *  - concrete `(Struct, Trait)` coercions (and transitive supertrait upcasts);
 *  - dynamic trait method dispatches `(Trait, slotIndex)`.
 *
 * Populates [Ast.VTableInfo.liveMethodSlots] and [Ast.VTableInfo.liveSuperTraits]
 * so [pl.qus.wolin.ir.ModuleEmitter] emits `ptr null` for every vtable slot and
 * supertrait pointer that can never be invoked dynamically, letting LLVM-MOS LTO
 * dead-strip unused trait methods.
 *
 * When a program has no `main()` (e.g., library-only compilation), leaves
 * `liveMethodSlots` and `liveSuperTraits` null so all slots stay populated.
 */
object VTablePruner {

    /** Runs RTA and returns the set of reachable functions/methods (empty if skipped). */
    fun analyze(program: Program): Set<FunDecl> {
        if (program.vtables.isEmpty()) return emptySet()

        val mains = program.functions.filter {
            it.receiverType == null && it.name == "main" && it.params.isEmpty() && it.monomorphizedTypeArgs.isEmpty()
        }
        if (mains.isEmpty()) return emptySet()

        val vtablesByKey = program.vtables.associateBy { it.structName to it.traitName }
        val methodsBySymbol = HashMap<String, FunDecl>(program.methods.size)
        for (binding in program.methods) {
            methodsBySymbol[Mangler.methodSymbol(binding.prefix, binding.decl)] = binding.decl
        }

        val visitedFuns = Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
        val visitedLits = Collections.newSetFromMap(IdentityHashMap<FunctionLit, Boolean>())
        val worklist = ArrayDeque<FunDecl>()

        val liveStructsForTrait = mutableMapOf<String, MutableSet<String>>()
        val liveDynamicSlots = mutableMapOf<String, MutableSet<Int>>()
        val liveUpcasts = mutableMapOf<String, MutableSet<String>>()

        fun enqueue(fn: FunDecl) {
            if (visitedFuns.add(fn)) {
                worklist.addLast(fn)
            }
        }

        fun enqueueOwnCleanup(cleanup: Ast.OwnCleanup?) {
            if (cleanup == null) return
            methodsBySymbol[cleanup.dropSymbol]?.let(::enqueue)
        }

        fun markTraitInstantiated(structName: String, traitName: String) {
            if (!liveStructsForTrait.getOrPut(traitName) { mutableSetOf() }.add(structName)) return
            val vt = vtablesByKey[structName to traitName] ?: return
            liveDynamicSlots[traitName]?.forEach { slot ->
                vt.slots.getOrNull(slot)?.let(::enqueue)
            }
            liveUpcasts[traitName]?.forEach { sup ->
                markTraitInstantiated(structName, sup)
            }
        }

        fun markDynamicCall(traitName: String, slot: Int) {
            if (!liveDynamicSlots.getOrPut(traitName) { mutableSetOf() }.add(slot)) return
            liveStructsForTrait[traitName]?.forEach { structName ->
                val vt = vtablesByKey[structName to traitName] ?: return@forEach
                vt.slots.getOrNull(slot)?.let(::enqueue)
            }
        }

        fun markUpcast(sourceTrait: String, targetTrait: String) {
            if (sourceTrait == targetTrait) return
            if (!liveUpcasts.getOrPut(sourceTrait) { mutableSetOf() }.add(targetTrait)) return
            liveStructsForTrait[sourceTrait]?.forEach { structName ->
                markTraitInstantiated(structName, targetTrait)
            }
        }

        fun recordTraitCoercion(sourceType: WolinType, targetTraitName: String) {
            when (sourceType.kind) {
                TypeKind.STRUCT -> sourceType.structName?.let { markTraitInstantiated(it, targetTraitName) }
                TypeKind.TRAIT -> sourceType.traitName?.let { markUpcast(it, targetTraitName) }
                else -> Unit
            }
        }

        fun recordTraitBranchCoercion(stmts: List<Stmt>, targetTraitName: String) {
            val last = stmts.lastOrNull() as? ExprStmt ?: return
            val expr = last.expr
            recordTraitCoercion(expr.type, targetTraitName)
            when (expr) {
                is IfExpr -> {
                    recordTraitBranchCoercion(expr.then, targetTraitName)
                    recordTraitBranchCoercion(expr.otherwise, targetTraitName)
                }
                is WhenExpr -> {
                    expr.entries.forEach { recordTraitBranchCoercion(it.body, targetTraitName) }
                }
                else -> Unit
            }
        }

        lateinit var walkExpr: (Expr, WolinType?) -> Unit
        lateinit var walkStmt: (Stmt, WolinType?) -> Unit

        walkStmt = { stmt, returnType ->
            when (stmt) {
                is LocalDecl -> {
                    enqueueOwnCleanup(stmt.ownCleanup)
                    (stmt.location as? DynamicAddress)?.let { walkExpr(it.expr, returnType) }
                    stmt.init?.let { init ->
                        walkExpr(init, returnType)
                        val elemType = stmt.type.elementType
                        if (stmt.type.kind == TypeKind.TRAIT) {
                            stmt.type.traitName?.let { recordTraitCoercion(init.type, it) }
                        } else if (stmt.type.kind == TypeKind.ARRAY &&
                            elemType?.kind == TypeKind.TRAIT &&
                            init is ArrayLiteral
                        ) {
                            elemType.traitName?.let { traitName ->
                                init.elements.forEach { elem -> recordTraitCoercion(elem.type, traitName) }
                            }
                        }
                    }
                }
                is DestructuringDecl -> stmt.init?.let { walkExpr(it, returnType) }
                is ExprStmt -> walkExpr(stmt.expr, returnType)
                is IfStmt -> {
                    walkExpr(stmt.cond, returnType)
                    stmt.then.forEach { walkStmt(it, returnType) }
                    stmt.otherwise.forEach { walkStmt(it, returnType) }
                }
                is WhileStmt -> {
                    walkExpr(stmt.cond, returnType)
                    stmt.body.forEach { walkStmt(it, returnType) }
                }
                is ForStmt -> {
                    walkExpr(stmt.start, returnType)
                    walkExpr(stmt.end, returnType)
                    stmt.step?.let { walkExpr(it, returnType) }
                    stmt.body.forEach { walkStmt(it, returnType) }
                }
                is ReturnStmt -> {
                    stmt.value?.let { v ->
                        walkExpr(v, returnType)
                        if (returnType?.kind == TypeKind.TRAIT) {
                            returnType.traitName?.let { recordTraitCoercion(v.type, it) }
                        }
                    }
                }
                is WhenStmt -> {
                    stmt.subject?.let { walkExpr(it, returnType) }
                    stmt.entries.forEach { entry ->
                        entry.conditions.forEach { walkExpr(it, returnType) }
                        entry.body.forEach { walkStmt(it, returnType) }
                    }
                }
                is WhenEntry -> {
                    stmt.conditions.forEach { walkExpr(it, returnType) }
                    stmt.body.forEach { walkStmt(it, returnType) }
                }
                is BlockStmt -> stmt.body.forEach { walkStmt(it, returnType) }
                is DeferStmt -> stmt.body.forEach { walkStmt(it, returnType) }
                is BreakStmt, is ContinueStmt, is ReturnAtStmt, is LabelStmt -> Unit
            }
        }

        walkExpr = { expr, returnType ->
            when (expr) {
                is TupleLit -> expr.elements.forEach { walkExpr(it, returnType) }
                is Call -> {
                    walkExpr(expr.callee, returnType)
                    expr.args.forEach { walkExpr(it, returnType) }
                    expr.defaultArgs.forEach { (_, defExpr) -> walkExpr(defExpr, returnType) }
                    expr.inlinedCallee?.let(::enqueue)
                    expr.resolvedMethod?.let(::enqueue)
                    expr.resolvedExtension?.let(::enqueue)
                    expr.receiverTraitTarget?.traitName?.let { targetTrait ->
                        (expr.callee as? MemberAccess)?.receiver?.type?.let { recvType ->
                            recordTraitCoercion(recvType, targetTrait)
                        }
                    }
                    if (expr.callee is VarRef) {
                        (program.resolved[expr.callee] as? Symbol.FunSymbol)?.decl?.let(::enqueue)
                    }
                    if (expr.traitSlot >= 0) {
                        val recvTrait = (expr.callee as? MemberAccess)?.receiver?.type?.traitName
                        if (recvTrait != null) {
                            markDynamicCall(recvTrait, expr.traitSlot)
                        }
                    }
                    expr.args.forEachIndexed { argIdx, arg ->
                        val paramIdx = expr.argMapping?.get(argIdx) ?: argIdx
                        expr.argTraitTargets.getOrNull(paramIdx)?.traitName?.let { targetTrait ->
                            recordTraitCoercion(arg.type, targetTrait)
                        }
                    }
                    expr.defaultArgs.forEach { (paramIdx, defExpr) ->
                        expr.argTraitTargets.getOrNull(paramIdx)?.traitName?.let { targetTrait ->
                            recordTraitCoercion(defExpr.type, targetTrait)
                        }
                    }
                }
                is VarRef -> {
                    (program.resolved[expr] as? Symbol.FunSymbol)?.decl?.let(::enqueue)
                }
                is FunctionLit -> {
                    if (visitedLits.add(expr)) {
                        expr.paramOwnCleanups.forEach(::enqueueOwnCleanup)
                        val litRet = expr.type.retType
                        val bodyReturnType = if (expr.isInlined) returnType else litRet
                        expr.body.forEach { walkStmt(it, bodyReturnType) }
                        if (litRet?.kind == TypeKind.TRAIT) {
                            litRet.traitName?.let { recordTraitBranchCoercion(expr.body, it) }
                        }
                    }
                }
                is Assign -> {
                    walkExpr(expr.target, returnType)
                    walkExpr(expr.value, returnType)
                    if (expr.type.kind == TypeKind.TRAIT) {
                        expr.type.traitName?.let { recordTraitCoercion(expr.value.type, it) }
                    }
                }
                is UnaryOp -> walkExpr(expr.operand, returnType)
                is BinaryOp -> {
                    walkExpr(expr.left, returnType)
                    walkExpr(expr.right, returnType)
                }
                is MemberAccess -> walkExpr(expr.receiver, returnType)
                is IsCheck -> walkExpr(expr.value, returnType)
                is AsCast -> {
                    walkExpr(expr.value, returnType)
                    if (expr.type.kind == TypeKind.TRAIT) {
                        expr.type.traitName?.let { recordTraitCoercion(expr.value.type, it) }
                    }
                }
                is ArrayAccess -> {
                    walkExpr(expr.array, returnType)
                    walkExpr(expr.index, returnType)
                }
                is ArrayLiteral -> expr.elements.forEach { walkExpr(it, returnType) }
                is Convert -> walkExpr(expr.value, returnType)
                is IfExpr -> {
                    walkExpr(expr.cond, returnType)
                    expr.then.forEach { walkStmt(it, returnType) }
                    expr.otherwise.forEach { walkStmt(it, returnType) }
                    if (expr.type.kind == TypeKind.TRAIT) {
                        expr.type.traitName?.let {
                            recordTraitBranchCoercion(expr.then, it)
                            recordTraitBranchCoercion(expr.otherwise, it)
                        }
                    }
                }
                is WhenExpr -> {
                    expr.subject?.let { walkExpr(it, returnType) }
                    expr.entries.forEach { entry ->
                        entry.conditions.forEach { walkExpr(it, returnType) }
                        entry.body.forEach { walkStmt(it, returnType) }
                    }
                    if (expr.type.kind == TypeKind.TRAIT) {
                        expr.type.traitName?.let { targetTrait ->
                            expr.entries.forEach { recordTraitBranchCoercion(it.body, targetTrait) }
                        }
                    }
                }
                is StringTemplate -> expr.parts.forEach { part ->
                    if (part is Ast.StringTemplate.Value) walkExpr(part.expr, returnType)
                }
                is AsmExpr -> expr.args.forEach { walkExpr(it, returnType) }
                is AddrOf -> walkExpr(expr.target, returnType)
                is SliceExpr -> {
                    walkExpr(expr.array, returnType)
                    walkExpr(expr.offset, returnType)
                }
                is StrBytesExpr -> walkExpr(expr.value, returnType)
                is RotateExpr -> {
                    walkExpr(expr.value, returnType)
                    expr.count?.let { walkExpr(it, returnType) }
                }
                is JoinWordsExpr -> {
                    walkExpr(expr.hi, returnType)
                    walkExpr(expr.lo, returnType)
                }
                is SizeOfExpr -> expr.targetExpr?.let { walkExpr(it, returnType) }
                is FreeClosureExpr -> walkExpr(expr.target, returnType)
                is IntLit, is RealLit, is BoolLit, is CharLit, is StringLit, is NullLit, is ThisRef -> Unit
            }
        }

        // Seed roots: main(), all interrupt handlers, global initialisers, and struct field defaults.
        mains.forEach(::enqueue)
        program.functions.filter { it.isInterrupt }.forEach(::enqueue)
        program.impls.flatMap { it.methods }.filter { it.isInterrupt }.forEach(::enqueue)

        for (g in program.globals) {
            val init = g.init ?: continue
            walkExpr(init, null)
            val elemType = g.type.elementType
            if (g.type.kind == TypeKind.TRAIT) {
                g.type.traitName?.let { recordTraitCoercion(init.type, it) }
            } else if (g.type.kind == TypeKind.ARRAY &&
                elemType?.kind == TypeKind.TRAIT &&
                init is ArrayLiteral
            ) {
                elemType.traitName?.let { traitName ->
                    init.elements.forEach { elem -> recordTraitCoercion(elem.type, traitName) }
                }
            }
        }
        for (s in program.structs) {
            for (field in s.fields) {
                field.init?.let { walkExpr(it, null) }
            }
        }

        while (worklist.isNotEmpty()) {
            val fn = worklist.removeFirst()
            val shared = fn.sharedDefaultTarget
            if (shared != null) {
                enqueue(shared.sharedFn)
                fn.owner?.let { markTraitInstantiated(it, shared.traitName) }
                continue
            }
            fn.params.forEach { enqueueOwnCleanup(it.ownCleanup) }
            fn.body.forEach { walkStmt(it, fn.retType) }
        }

        for (vt in program.vtables) {
            val isLiveStruct = liveStructsForTrait[vt.traitName]?.contains(vt.structName) == true
            if (isLiveStruct) {
                vt.liveMethodSlots = liveDynamicSlots[vt.traitName].orEmpty().toSet()
                vt.liveSuperTraits = liveUpcasts[vt.traitName].orEmpty().toSet()
            } else {
                vt.liveMethodSlots = emptySet()
                vt.liveSuperTraits = emptySet()
            }
        }
        return visitedFuns
    }
}
