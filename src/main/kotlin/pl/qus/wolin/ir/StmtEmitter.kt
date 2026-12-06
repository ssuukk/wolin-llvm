package pl.qus.wolin.ir

import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.AddrOf
import pl.qus.wolin.ast.ArrayLiteral
import pl.qus.wolin.ast.AsmExpr
import pl.qus.wolin.ast.DynamicAddress
import pl.qus.wolin.ast.BoolLit
import pl.qus.wolin.ast.IntLit
import pl.qus.wolin.ast.StringLit
import pl.qus.wolin.ast.StringTemplate
import pl.qus.wolin.ast.Assign
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.BreakStmt
import pl.qus.wolin.ast.BlockStmt
import pl.qus.wolin.ast.Call
import pl.qus.wolin.ast.ContinueStmt
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.ExprStmt
import pl.qus.wolin.ast.ForeignGlobal
import pl.qus.wolin.ast.FixedAddress
import pl.qus.wolin.ast.CpuRegister
import pl.qus.wolin.ast.FixedArray
import pl.qus.wolin.ast.ForKind
import pl.qus.wolin.ast.ForStmt
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.GlobalDecl
import pl.qus.wolin.ast.IfExpr
import pl.qus.wolin.ast.IfStmt
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.LabelStmt
import pl.qus.wolin.ast.LocalDecl
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.ReturnAtAddress
import pl.qus.wolin.ast.ReturnAtLabel
import pl.qus.wolin.ast.ReturnAtStmt
import pl.qus.wolin.ast.ReturnStmt
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.SliceExpr
import pl.qus.wolin.ast.Stmt
import pl.qus.wolin.ast.StructDecl
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.WhenEntry
import pl.qus.wolin.ast.WhenExpr
import pl.qus.wolin.ast.WhenStmt
import pl.qus.wolin.ast.WhileStmt
import pl.qus.wolin.sema.ConstOps
import pl.qus.wolin.sema.ConstValue
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.WolinType
import pl.qus.wolin.sema.arrayLength
import java.util.IdentityHashMap

/**
 * Exit-target dispatch for an `interrupt fun` emitted as an internal
 * `"interrupt"` body behind a `naked` trampoline.
 *
 * When [targetGlobal] is non-null, every exit path stores its exit index
 * into [targetGlobal] before returning with `ret void` (`rti` to the
 * trampoline).
 */
data class IrqExitDispatch(
    val targetGlobal: String?,
    val plainReturnIndex: Int?,
    val addressIndices: Map<Int, Int>,
)

/**
 * Emits statements into the current function of [b].
 *
 * Owns the per-function state: the [vars] scope stack, the enclosing-loop
 * labels for `break`/`continue`, and a mirror of the builder's label table,
 * which lets a block label be reserved before the block that carries it is
 * opened (forward branches).
 */
class StmtEmitter(
    private val b: IrBuilder,
    private val structs: List<StructDecl> = emptyList(),
) {
    /** The expression emitter; wired by [ModuleEmitter] before any statement is emitted. */
    lateinit var expr: ExprEmitter

    /** The receiver pointer of the impl method being emitted, or null. */
    var thisValue: IrValue? = null

    /** Variable storage for the function being emitted. */
    val vars = VarScope()

    /** (condition-block, end-block) labels of the enclosing loops, innermost last. */
    private val loops = ArrayDeque<Pair<String, String>>()

    /** label name -> reserved block label, filled by [startFunction]. */
    private val labelBlocks = mutableMapOf<String, String>()

    /** Mirrors the builder's used labels so labels can be reserved ahead of time. */
    private val usedLabels = mutableSetOf("entry")
    private var nextLabel = 1

    /** Whether the current block already has its terminator. */
    private var terminated = false

    /** The entry-block `alloca` of every local declaration of the function. */
    private val localSlots = IdentityHashMap<LocalDecl, IrValue>()

    /** Entry-block `alloca` slots for `for` loop counters and non-constant bounds/steps. */
    private val forVarSlots = IdentityHashMap<ForStmt, IrValue>()
    private val forEndSlots = IdentityHashMap<ForStmt, IrValue>()
    private val forStepSlots = IdentityHashMap<ForStmt, IrValue>()

    /**
     * The trait the function being emitted returns, when it returns one.
     *
     * A struct returned as a trait needs the trait's name, to find the
     * vtable of `(struct, trait)`.
     */
    private var currentReturnTrait: String? = null

    /**
     * The entry-block cell each trait-returning call site unpacks into.
     *
     * The cell's address is the call's value, so it escapes the function:
     * it has to be a real allocation for the whole frame, allocated where
     * every other local is.
     */
    private val traitCells = IdentityHashMap<Expr, IrValue>()

    /**
     * The entry-block cells for a trait-typed `if` or `when` expression, one
     * per branch, in branch order.
     */
    private val traitBranchCells = IdentityHashMap<Expr, List<IrValue>>()

    /** Entry-block temporary trait cells for call arguments coerced from struct or subtrait. */
    private val traitArgCells = IdentityHashMap<Call, Array<IrValue?>>()

    /** Active IRQ exit-target dispatch when emitting an `interrupt fun` body behind a trampoline. */
    private var irqDispatch: IrqExitDispatch? = null
    /** Whether the current function is a `naked interrupt fun`. */
    private var isNaked: Boolean = false

    /**
     * Prepares the function: records file-scope variables and parameters,
     * allocates a stack slot for every local (all `alloca`s sit at the top of
     * `entry`, in source order), emits the body, and closes off the last
     * block.
     */
    fun startFunction(
        prefix: String,
        params: List<IrValue>,
        globals: List<GlobalDecl>,
        fn: FunDecl,
        foreignGlobals: List<ForeignGlobal> = emptyList(),
        thisValue: IrValue? = null,
        irqDispatch: IrqExitDispatch? = null,
        isNaked: Boolean = false,
    ) {
        this.thisValue = thisValue
        this.irqDispatch = irqDispatch
        this.isNaked = isNaked
        vars.reset()
        usedLabels.clear()
        usedLabels += "entry"
        nextLabel = 1
        terminated = false
        loops.clear()
        localSlots.clear()
        forVarSlots.clear()
        forEndSlots.clear()
        forStepSlots.clear()
        labelBlocks.clear()
        traitCells.clear()
        traitBranchCells.clear()
        traitArgCells.clear()
        currentReturnTrait = fn.retType?.takeIf { it.kind == TypeKind.TRAIT }?.traitName

        // A global of another file lives under that file's prefix, so the
        // reference names the file that declares it. These are declared
        // first: the file's own globals shadow them.
        for (foreign in foreignGlobals) {
            // A scalar `const` has no storage to name: every use is inlined.
            if (foreign.decl.isConst && foreign.decl.type.kind != TypeKind.ARRAY) continue
            val storage = when (val loc = foreign.decl.location) {
                is FixedAddress -> VarStorage.Fixed(loc.address)
                is FixedArray -> VarStorage.Fixed(loc.address)
                is CpuRegister -> VarStorage.CpuFlag(loc.name)
                else -> VarStorage.Global("${foreign.prefix}.${foreign.decl.name}", foreign.decl.isVolatile)
            }
            vars.declare(foreign.decl.name, storage)
        }
        for (g in globals) {
            // A scalar `const` has no storage to name: every use is inlined.
            if (g.isConst && g.type.kind != TypeKind.ARRAY) continue
            val storage = when (val loc = g.location) {
                is FixedAddress -> VarStorage.Fixed(loc.address)
                is FixedArray -> VarStorage.Fixed(loc.address)
                is CpuRegister -> VarStorage.CpuFlag(loc.name)
                else -> VarStorage.Global("$prefix.${g.name}", g.isVolatile)
            }
            vars.declare(g.name, storage)
        }
        params.forEach { vars.declare(it.name.removePrefix("%"), VarStorage.Param(it)) }

        val decls = mutableListOf<LocalDecl>()
        collectLocalDecls(fn.body, decls)
        decls.filter {
            it.location !is FixedAddress && it.location !is FixedArray &&
                (it.location !is CpuRegister || it.isVal) && it.location !is DynamicAddress
        }
             .filter { !it.isConst }
             .forEach { local ->
                 localSlots[local] = when (local.type.kind) {
                     TypeKind.STRUCT ->
                         b.alloca(IrType.Array(IrType.I8, structOf(local.type).size))
                     TypeKind.TRAIT -> b.alloca(IrType.Array(IrType.I8, 4))
                     TypeKind.ARRAY ->
                         if (local.type.isSlice) b.alloca(IrType.Ptr) else b.alloca(arraySlotType(local.type))
                     else -> b.alloca(TypeMapper.ir(local.type))
                 }
             }

        val forStmts = mutableListOf<ForStmt>()
        collectForStmts(fn.body, forStmts)
        forStmts.forEach { f ->
            val ty = TypeMapper.ir(f.type)
            forVarSlots[f] = b.alloca(ty)
            if (f.endConst == null) {
                forEndSlots[f] = b.alloca(ty)
            }
            if (f.step != null && f.stepConst == null) {
                forStepSlots[f] = b.alloca(ty)
            }
        }

        // A trait cell's address is the value of the expression it backs —
        // so it escapes the expression and has to live for the whole frame.
        // The cells are allocated here, with the locals, rather than at the
        // site that fills them.
        collectTraitCells(fn.body).forEach { site ->
            fun cell() = b.alloca(IrType.Array(IrType.I8, 4))
            when (site) {
                is IfExpr -> traitBranchCells[site] = List(2) { cell() }
                is WhenExpr -> traitBranchCells[site] = List(site.entries.size) { cell() }
                is Call -> {
                    if (site.type.kind == TypeKind.TRAIT) traitCells[site] = cell()
                    if (site.argTraitTargets.any { it != null }) {
                        traitArgCells[site] = Array(site.argTraitTargets.size) { i ->
                            if (site.argTraitTargets[i] != null) cell() else null
                        }
                    }
                }
                else -> traitCells[site] = cell()
            }
        }

        // One block per label, in source order, reserved before the body
        // emits so a forward jump can name its target.
        collectLabelNames(fn.body).forEach { name -> labelBlocks[name] = reserveLabel(name) }

        if (returnsLastExpression) {
            // A function literal's value is its last expression: the
            // expression is emitted once, and its value is returned.
            val last = fn.body.lastOrNull()
            val head = if (last is ExprStmt) fn.body.dropLast(1) else fn.body
            head.forEach { emit(it) }
            if (!terminated && last is ExprStmt) {
                b.ret(emitReturnValue(last.expr))
                terminated = true
            }
        } else {
            fn.body.forEach { emit(it) }
        }

        if (!terminated) {
            val void = fn.retType == null || fn.retType.kind == TypeKind.UNIT
            if (void) {
                if (isNaked) {
                    emitNakedRti()
                } else {
                    irqDispatch?.let { dispatch ->
                        val idx = dispatch.plainReturnIndex
                            ?: error("fall-through in single-target return@ interrupt handler")
                        emitIrqTargetStore(dispatch, idx)
                    }
                    b.ret(null)
                }
            } else if (!returnsLastExpression) {
                throw error("Function ${fn.name} must return a value")
            }
        }
    }

    /** Emits [value] in return position, packing struct/subtrait values into trait returns. */
    private fun emitReturnValue(value: Expr): IrValue = when {
        value.type.kind == TypeKind.STRUCT && currentReturnTrait != null ->
            expr.packStructAsTrait(value, currentReturnTrait!!)
        value.type.kind == TypeKind.TRAIT ->
            expr.packTraitCell(expr.emit(value), value.type.traitName, currentReturnTrait)
        else -> expr.emit(value)
    }

    /**
     * Whether the current function returns the value of its last expression
     * instead of a `return` statement: a function literal does.
     */
    var returnsLastExpression: Boolean = false

    /** Emits one statement into the current block. */
    fun emit(s: Stmt) {
        // A label opens its block even where the block is already terminated:
        // a label after a `return` is dead code, but its block still exists.
        if (s is LabelStmt) {
            val target = labelBlocks[s.name]!!
            ensureTerminatedOr(target)
            openReserved(target)
            return
        }
        // A block that already carries its terminator cannot take more code:
        // statements after a `return@` or a `break` are dead. They still parse
        // and type-check; they are just not emitted.
        if (terminated) return
        when (s) {
            is LocalDecl -> emitLocalDecl(s)
            is ExprStmt -> {
                expr.emit(s.expr)
            }
            is BlockStmt -> {
                vars.push()
                try {
                    s.body.forEach { emit(it) }
                } finally {
                    vars.pop()
                }
            }
            is IfStmt -> emitIf(s)
            is WhileStmt -> emitWhile(s)
            is ForStmt -> emitFor(s)
            is WhenStmt -> emitWhen(s)
            is ReturnStmt -> {
                if (isNaked) {
                    emitNakedRti()
                    terminated = true
                    return
                }
                irqDispatch?.let { dispatch ->
                    val idx = dispatch.plainReturnIndex
                        ?: error("plain return in single-target return@ interrupt handler")
                    emitIrqTargetStore(dispatch, idx)
                    b.ret(null)
                    terminated = true
                    return
                }
                val value = s.value
                val ret = value?.let { emitReturnValue(it) }
                b.ret(ret)
                terminated = true
            }
            is ReturnAtStmt -> {
                when (val target = s.target) {
                    is ReturnAtAddress -> {
                        val dispatch = irqDispatch
                        if (dispatch != null) {
                            val idx = dispatch.addressIndices[target.address]
                                ?: error("missing IRQ dispatch index for address ${target.address}")
                            emitIrqTargetStore(dispatch, idx)
                            b.ret(null)
                        } else {
                            ReturnAtEmitter(b).emit(target.address)
                        }
                        terminated = true
                    }
                    is ReturnAtLabel -> {
                        b.branch(labelBlocks[target.name]!!)
                        terminated = true
                    }
                }
            }
            is BreakStmt -> {
                s.label?.let { name ->
                    b.branch(labelBlocks[name]!!)
                    terminated = true
                    return
                }
                val target = loops.lastOrNull() ?: throw error("break outside a loop")
                b.branch(target.second)
                terminated = true
            }
            is ContinueStmt -> {
                s.label?.let { name ->
                    b.branch(labelBlocks[name]!!)
                    terminated = true
                    return
                }
                val target = loops.lastOrNull() ?: throw error("continue outside a loop")
                b.branch(target.first)
                terminated = true
            }
            else -> throw error("Unknown statement ${s::class.simpleName}")
        }
    }

    private fun emitNakedRti() {
        b.instr(IrType.Void, "call void asm sideeffect \"rti\", \"\"()")
        b.unreachable()
    }

    private fun emitIrqTargetStore(dispatch: IrqExitDispatch, index: Int) {
        dispatch.targetGlobal?.let { global ->
            b.instr(IrType.Void, "store volatile i8 $index, ptr @\"$global\"")
        }
    }

    private fun emitLocalDecl(d: LocalDecl) {
        // A `const` is inlined at every use: it has no slot and no store.
        if (d.isConst) return
        when (val loc = d.location) {
            is FixedAddress -> {
                d.init?.let { init ->
                    val v = expr.emit(init)
                    expr.emitStoreFixed(loc.address, v, TypeMapper.ir(d.type))
                }
                vars.declare(d.name, VarStorage.Fixed(loc.address))
                if (d.type.kind == TypeKind.STRUCT) {
                    val decl = structOf(d.type)
                    if (expr.structNeedsInitialisation(decl)) {
                        val base = b.instr(IrType.Ptr, "inttoptr i64 ${loc.address} to i8*")
                        expr.emitStructDefaults(base, decl, volatile = true)
                    }
                }
            }
            is FixedArray -> {
                d.init?.let { init -> emitArrayInit(init, loc.address, d.type) }
                vars.declare(d.name, VarStorage.Fixed(loc.address))
                val element = d.type.elementType
                if (element?.kind == TypeKind.STRUCT) {
                    val decl = structOf(element)
                    if (expr.structNeedsInitialisation(decl)) {
                        val base = b.instr(IrType.Ptr, "inttoptr i64 ${loc.address} to i8*")
                        expr.emitArrayStructDefaults(base, d.type, volatile = true)
                    }
                }
            }
            is CpuRegister -> {
                if (d.isVal) {
                    val slot = localSlots.getValue(d)
                    val captured = when {
                        d.type.kind == TypeKind.BOOL -> CpuAccessors.flagRead(b, loc.name)
                        d.type.kind == TypeKind.UWORD -> CpuAccessors.readRegisterPair(b, loc.name)
                        else -> CpuAccessors.readRegister(b, loc.name)
                    }
                    b.instr(
                        IrType.Void,
                        "store ${TypeMapper.ir(d.type).llvmName()} ${captured.name}, ptr ${slot.name}",
                    )
                    vars.declare(d.name, VarStorage.Local(slot, isVolatile = false))
                } else {
                    d.init?.let { init ->
                        CpuAccessors.writeFlag(b, loc.name, expr.emit(init))
                    }
                    vars.declare(d.name, VarStorage.CpuFlag(loc.name))
                }
            }
            is DynamicAddress -> {
                val addr = expr.emit(loc.expr)
                val ptr = b.instr(IrType.Ptr, "inttoptr i16 ${addr.name} to ptr")
                vars.declare(d.name, VarStorage.Dynamic(ptr))
                d.init?.let { init ->
                    if (d.type.kind == TypeKind.ARRAY) {
                        emitLocalArrayInit(init, ptr, d.type, volatile = true)
                    } else {
                        val v = expr.emit(init)
                        val ty = TypeMapper.ir(d.type)
                        b.instr(IrType.Void, "store volatile ${ty.llvmName()} ${v.name}, ptr ${ptr.name}")
                    }
                }
                val element = d.type.elementType
                if (d.type.kind == TypeKind.STRUCT) {
                    val decl = structOf(d.type)
                    if (expr.structNeedsInitialisation(decl)) {
                        expr.emitStructDefaults(ptr, decl, volatile = true)
                    }
                } else if (d.type.kind == TypeKind.ARRAY && element?.kind == TypeKind.STRUCT) {
                    val decl = structOf(element)
                    if (expr.structNeedsInitialisation(decl)) {
                        expr.emitArrayStructDefaults(ptr, d.type, volatile = true)
                    }
                }
            }
            else -> {
                val ptr = localSlots[d] ?: throw error("Local ${d.name} has no slot")
                val localStorage = VarStorage.Local(ptr, d.isVolatile)
                if (d.type.kind == TypeKind.ARRAY) {
                    if (d.type.isSlice) {
                        vars.declare(d.name, localStorage)
                        val v = d.init?.let { expr.emit(it) }
                            ?: error("Slice local ${d.name} has no initialiser")
                        val vol = if (d.isVolatile) "volatile " else ""
                        b.instr(IrType.Void, "store ${vol}ptr ${v.name}, ptr ${ptr.name}")
                        return
                    }
                    vars.declare(d.name, localStorage)
                    d.init?.let { init -> emitLocalArrayInit(init, ptr, d.type, d.isVolatile) }
                    expr.emitArrayStructDefaults(ptr, d.type, volatile = d.isVolatile)
                    return
                }
                if (d.type.kind == TypeKind.STRUCT) {
                    vars.declare(d.name, localStorage)
                    expr.emitStructDefaults(ptr, structOf(d.type), volatile = d.isVolatile)
                    return
                }
                if (d.type.kind == TypeKind.TRAIT) {
                    vars.declare(d.name, localStorage)
                    d.init?.let { expr.storeTraitRef(ptr, d.type, it) }
                    return
                }
                d.init?.let { init ->
                    val v = expr.emit(init)
                    val vol = if (d.isVolatile) "volatile " else ""
                    b.instr(IrType.Void, "store $vol${TypeMapper.ir(d.type).llvmName()} ${v.name}, ptr ${ptr.name}")
                }
                vars.declare(d.name, localStorage)
            }
}
    }

    /**
     * The per-element stores of an array initialiser on a fixed-address
     * local. The checker has already typed every element and rewritten a
     * string initialiser into byte elements, so each element is an
     * [IntLit] / [BoolLit] / [RealLit] / [UnaryOp] / [BinaryOp] / [Convert]
     * / [VarRef] / [Call] — any expression the ExprEmitter can evaluate.
     */
    private fun structOf(type: WolinType): StructDecl {
        val name = type.structName ?: throw error("Struct type $type has no name")
        return structs.firstOrNull { it.name == name } ?: throw error("Unknown struct $name")
    }

    /** The stack slot type of a local array: one element type repeated by count. */
    private fun arraySlotType(type: WolinType): IrType {
        val element = type.elementType ?: throw error("Array $type has no element type")
        val elementType = when (element.kind) {
            TypeKind.STRUCT -> IrType.Array(IrType.I8, structOf(element).size)
            TypeKind.TRAIT -> IrType.Array(IrType.I8, 4)
            else -> TypeMapper.ir(element)
        }
        return IrType.Array(elementType, arrayLength(type))
    }

    /** Stores a local stack array's list or string initialiser at [base]. */
    private fun emitLocalArrayInit(init: Expr, base: IrValue, type: WolinType, volatile: Boolean = false) {
        val element = type.elementType ?: throw error("Array $type has no element type")
        val ty = TypeMapper.ir(element)
        val vol = if (volatile) "volatile " else ""
        val elements: List<Expr> = when (init) {
            is ArrayLiteral -> init.elements
            is StringLit -> init.bytes.map { IntLit(it.toLong(), element) } + IntLit(0, element)
            else -> throw error("local array initialiser must be a list or a string")
        }
        elements.forEachIndexed { index, expression ->
            val p = b.instr(
                IrType.Ptr,
                "getelementptr ${ty.llvmName()}, ptr ${base.name}, i16 $index",
            )
            val value = expr.emit(expression)
            b.instr(IrType.Void, "store $vol${ty.llvmName()} ${value.name}, ptr ${p.name}")
        }
    }

    private fun emitArrayInit(init: Expr, address: Int, type: WolinType) {
        val ety = type.elementType ?: throw error("Array ${type} has no element type")
        val ity = TypeMapper.ir(ety)
        val elemSize = when (ity) {
            IrType.I32, IrType.Float -> 4
            IrType.I16 -> 2
            else -> 1
        }
        val elements: List<Expr> = when (init) {
            is ArrayLiteral -> init.elements
            is StringLit -> init.bytes.map { IntLit(it.toLong(), ety) } + IntLit(0, ety)
            else -> throw error("fixed array locals take no initialiser")
        }
        if (elements.size > 4) {
            val spellings = elements.map { elem ->
                when (elem) {
                    is IntLit -> elem.value.toString()
                    is BoolLit -> if (elem.value) "1" else "0"
                    else -> null
                }
            }
            if (spellings.all { it != null }) {
                expr.emitFixedArrayConstantLoop(address, ity, spellings.filterNotNull())
                return
            }
        }
        elements.forEachIndexed { i, e ->
            val v = expr.emit(e)
            expr.emitStoreFixed(address + i * elemSize, v, ity)
        }
    }

    private fun emitIf(s: IfStmt) {
        val c = expr.emit(s.cond)
        val thenL = reserveLabel("if.then")
        val elseL = if (s.otherwise.isNotEmpty()) reserveLabel("if.else") else null
        val endL = reserveLabel("if.end")
        conditionalBranch(c, thenL, elseL ?: endL)
        openReserved(thenL)
        s.then.forEach { emit(it) }
        ensureTerminatedOr(endL)
        if (elseL != null) {
            openReserved(elseL)
            s.otherwise.forEach { emit(it) }
            ensureTerminatedOr(endL)
        }
        openReserved(endL)
    }

    private fun emitWhile(s: WhileStmt) {
        if (!s.isDoWhile) {
            val loopL = reserveLabel("loop")
            val bodyL = reserveLabel("body")
            val endL = reserveLabel("end")
            unconditionalBranch(loopL)
            openReserved(loopL)
            loops.addLast(loopL to endL)
            try {
                conditionalBranch(expr.emit(s.cond), bodyL, endL)
                openReserved(bodyL)
                s.body.forEach { emit(it) }
                ensureTerminatedOr(loopL)
                openReserved(endL)
            } finally {
                loops.removeLast()
            }
        } else {
            val bodyL = reserveLabel("body")
            val loopL = reserveLabel("loop")
            val endL = reserveLabel("end")
            unconditionalBranch(bodyL)
            openReserved(bodyL)
            loops.addLast(loopL to endL)
            try {
                s.body.forEach { emit(it) }
                ensureTerminatedOr(loopL)
                openReserved(loopL)
                conditionalBranch(expr.emit(s.cond), bodyL, endL)
                openReserved(endL)
            } finally {
                loops.removeLast()
            }
        }
    }

    private fun emitFor(s: ForStmt) {
        val ty = TypeMapper.ir(s.type)
        val tyName = ty.llvmName()
        val signed = s.type.kind == TypeKind.BYTE || s.type.kind == TypeKind.WORD || s.type.kind == TypeKind.DWORD

        val varSlot = forVarSlots.getValue(s)
        val startVal = expr.emit(s.start)
        val endVal = expr.emit(s.end)
        val stepVal = s.step?.let { expr.emit(it) }

        b.instr(IrType.Void, "store $tyName ${startVal.name}, ptr ${varSlot.name}")
        forEndSlots[s]?.let { endSlot ->
            b.instr(IrType.Void, "store $tyName ${endVal.name}, ptr ${endSlot.name}")
        }
        forStepSlots[s]?.let { stepSlot ->
            b.instr(IrType.Void, "store $tyName ${stepVal!!.name}, ptr ${stepSlot.name}")
        }

        val bodyL = reserveLabel("for.body")
        val stepL = reserveLabel("for.step")
        val endL = reserveLabel("for.end")

        if (s.step != null && s.stepConst == null) {
            val stepCheckL = reserveLabel("for.check")
            val stepPos = if (signed) {
                b.instr(IrType.I1, "icmp sgt $tyName ${stepVal!!.name}, 0")
            } else {
                b.instr(IrType.I1, "icmp ne $tyName ${stepVal!!.name}, 0")
            }
            conditionalBranch(stepPos, stepCheckL, endL)
            openReserved(stepCheckL)
        }

        val emptyPred = when (s.kind) {
            ForKind.UP_INCLUSIVE -> if (signed) "sgt" else "ugt"
            ForKind.UP_EXCLUSIVE -> if (signed) "sge" else "uge"
            ForKind.DOWN_INCLUSIVE -> if (signed) "slt" else "ult"
        }
        val isEmpty = b.instr(IrType.I1, "icmp $emptyPred $tyName ${startVal.name}, ${endVal.name}")
        conditionalBranch(isEmpty, endL, bodyL)

        openReserved(bodyL)
        vars.push()
        vars.declare(s.varName, VarStorage.Local(varSlot, isVolatile = false))
        loops.addLast(stepL to endL)
        try {
            s.body.forEach { emit(it) }
            ensureTerminatedOr(stepL)
        } finally {
            loops.removeLast()
            vars.pop()
        }

        openReserved(stepL)
        val cur = b.instr(ty, "load $tyName, ptr ${varSlot.name}")
        val endOp = s.endConst?.let { ConstValue.IntValue(it, s.type).spelling }
            ?: b.instr(ty, "load $tyName, ptr ${forEndSlots.getValue(s).name}").name

        if (s.step == null || s.stepConst == 1L) {
            when (s.kind) {
                ForKind.UP_INCLUSIVE -> {
                    val atEnd = b.instr(IrType.I1, "icmp eq $tyName ${cur.name}, $endOp")
                    val nextL = reserveLabel("for.next")
                    conditionalBranch(atEnd, endL, nextL)
                    openReserved(nextL)
                    val next = b.instr(ty, "add $tyName ${cur.name}, 1")
                    b.instr(IrType.Void, "store $tyName ${next.name}, ptr ${varSlot.name}")
                    unconditionalBranch(bodyL)
                }
                ForKind.DOWN_INCLUSIVE -> {
                    val atEnd = b.instr(IrType.I1, "icmp eq $tyName ${cur.name}, $endOp")
                    val nextL = reserveLabel("for.next")
                    conditionalBranch(atEnd, endL, nextL)
                    openReserved(nextL)
                    val next = b.instr(ty, "sub $tyName ${cur.name}, 1")
                    b.instr(IrType.Void, "store $tyName ${next.name}, ptr ${varSlot.name}")
                    unconditionalBranch(bodyL)
                }
                ForKind.UP_EXCLUSIVE -> {
                    val next = b.instr(ty, "add $tyName ${cur.name}, 1")
                    b.instr(IrType.Void, "store $tyName ${next.name}, ptr ${varSlot.name}")
                    val ltPred = if (signed) "slt" else "ult"
                    val more = b.instr(IrType.I1, "icmp $ltPred $tyName ${next.name}, $endOp")
                    conditionalBranch(more, bodyL, endL)
                }
            }
        } else {
            val stepOp = s.stepConst?.let { ConstValue.IntValue(ConstOps.mask(it, s.type), s.type).spelling }
                ?: b.instr(ty, "load $tyName, ptr ${forStepSlots.getValue(s).name}").name
            val rem = when (s.kind) {
                ForKind.UP_INCLUSIVE, ForKind.UP_EXCLUSIVE ->
                    b.instr(ty, "sub $tyName $endOp, ${cur.name}")
                ForKind.DOWN_INCLUSIVE ->
                    b.instr(ty, "sub $tyName ${cur.name}, $endOp")
            }
            val morePred = if (s.kind == ForKind.UP_EXCLUSIVE) "ugt" else "uge"
            val more = b.instr(IrType.I1, "icmp $morePred $tyName ${rem.name}, $stepOp")
            val nextL = reserveLabel("for.next")
            conditionalBranch(more, nextL, endL)
            openReserved(nextL)
            val nextOp = if (s.kind == ForKind.DOWN_INCLUSIVE) "sub" else "add"
            val next = b.instr(ty, "$nextOp $tyName ${cur.name}, $stepOp")
            b.instr(IrType.Void, "store $tyName ${next.name}, ptr ${varSlot.name}")
            unconditionalBranch(bodyL)
        }

        openReserved(endL)
    }

    private fun emitWhen(s: WhenStmt) {
        val subject = s.subject?.let { expr.emit(it) }
        whenFlow(subject, s.entries) { entry, endL ->
            emitWhenEntryBody(entry, endL)
            null
        }
    }

    /**
     * Emits a `when`'s control flow, shared by the statement and the
     * expression forms. [emitBody] is called once per branch at that branch's
     * body label, given the end label the body falls through to; it returns
     * the value of the branch's last expression, or null when the branch does
     * not produce one. The result is each producing branch's value with its
     * body label, or null when no branch produced a value: the expression form
     * phi-merges those into the value, the statement form ignores it.
     */
    fun whenFlow(
        subject: IrValue?,
        entries: List<WhenEntry>,
        emitBody: (WhenEntry, String) -> IrValue?,
    ): List<Pair<IrValue, String>>? {
        val nonElse = entries.filter { !it.isElse }
        val elseEntry = entries.lastOrNull { it.isElse }

        if (nonElse.isEmpty()) {
            if (elseEntry == null) return null
            val elseL = reserveLabel("when.e")
            val endL = reserveLabel("when.end")
            unconditionalBranch(elseL)
            openReserved(elseL)
            val v = emitBody(elseEntry, endL)
            val block = b.block()
            openReserved(endL)
            return if (v != null) listOf(v to block) else null
        }

        val endL = reserveLabel("when.end")
        // The else body is the fall-through target of the last comparison.
        val elseL = if (elseEntry != null) reserveLabel("when.e") else null

        // The first comparison sits in the current block; the false target of
        // entry i is `when.n<i>`, where entry i + 1 is tested.
        val bodyLabels = mutableListOf<String>()
        val testLabels = mutableListOf<String>()
        for ((i, entry) in nonElse.withIndex()) {
            if (i > 0) openReserved(testLabels[i - 1])
            val m = matchValue(entry, subject)
            val bodyL = reserveLabel("when.b$i")
            bodyLabels += bodyL
            val nextL = if (i == nonElse.lastIndex) elseL ?: endL
            else reserveLabel("when.n$i").also { testLabels += it }
            conditionalBranch(m, bodyL, nextL)
        }
        val values = mutableListOf<Pair<IrValue, String>>()
        for ((i, entry) in nonElse.withIndex()) {
            openReserved(bodyLabels[i])
            // A branch can leave through a labelled jump, so the phi must
            // name the block that actually produced the value.
            emitBody(entry, endL)?.let { values += it to b.block() }
        }
        if (elseL != null) {
            openReserved(elseL)
            emitBody(elseEntry!!, endL)?.let { values += it to b.block() }
        }
        openReserved(endL)
        return values.ifEmpty { null }
    }

    /**
     * The match test of a non-`else` entry. Subject form: an `icmp eq` chain
     * against the subject, OR-ed when the entry has several conditions.
     * Condition form: the boolean conditions OR-ed as is.
     */
    private fun matchValue(entry: WhenEntry, subject: IrValue?): IrValue {
        var m: IrValue? = null
        for (condition in entry.conditions) {
            val c = if (subject != null) {
                val v = expr.emit(condition)
                b.instr(IrType.I1, "icmp eq ${subject.type.llvmName()} ${subject.name}, ${v.name}")
            } else {
                val v = expr.emit(condition)
                check(v.type == IrType.I1) { "when condition must be bool" }
                v
            }
            m = if (m == null) c else b.instr(IrType.I1, "or i1 ${m.name}, ${c.name}")
        }
        return m ?: throw error("when entry has no conditions")
    }

    private fun emitWhenEntryBody(entry: WhenEntry, endL: String) {
        vars.push()
        try {
            entry.body.forEach { emit(it) }
        } finally {
            vars.pop()
        }
        ensureTerminatedOr(endL)
    }

    /**
     * Emits a branch body and returns the value of its last expression, or
     * null when the body does not end in an expression (a jump, a block that
     * ends elsewhere, or an empty body).
     *
     * When [traitCell] is given, the branch's value is a trait value: the
     * expression is stored into that cell and the cell's address is
     * returned. The branch's own expression may be a struct that implements
     * the trait, in which case the cell holds the struct's address and its
     * vtable.
     */
    fun emitValue(
        stmts: List<Stmt>,
        traitCell: Pair<IrValue, WolinType>? = null,
    ): IrValue? {
        if (stmts.isEmpty()) return null
        stmts.dropLast(1).forEach { emit(it) }
        // A terminator among the earlier statements makes the whole value
        // position dead: the branch leaves through the jump, and nothing is
        // emitted for the last expression. A trailing label still opens its
        // block, though: a forward jump may target it.
        if (terminated) {
            (stmts.last() as? LabelStmt)?.let { emit(it) }
            return null
        }
        return when (val last = stmts.last()) {
            is ExprStmt -> {
                if (traitCell == null) {
                    expr.emit(last.expr)
                } else {
                    expr.storeTraitRef(traitCell.first, traitCell.second, last.expr)
                    traitCell.first
                }
            }
            is BlockStmt -> {
                vars.push()
                try {
                    emitValue(last.body, traitCell)
                } finally {
                    vars.pop()
                }
            }
            else -> {
                emit(last)
                null
            }
        }
    }

    // ---- block plumbing -----------------------------------------------------

    /**
     * Reserves [name] as a block label: the name itself when it is free in
     * this function, the next free `bbN` when it is taken. The label can be
     * branched to before [openReserved] creates the block.
     */
    fun reserveLabel(name: String): String {
        if (name !in usedLabels) {
            usedLabels += name
            return name
        }
        while ("bb$nextLabel" in usedLabels) nextLabel++
        val label = "bb$nextLabel"
        nextLabel++
        usedLabels += label
        return label
    }

    /** Opens a previously reserved label as the next block. */
    fun openReserved(label: String) {
        b.addBlock(label)
        terminated = false
    }

    fun unconditionalBranch(target: String) {
        b.branch(target)
        terminated = true
    }

    fun conditionalBranch(cond: IrValue, ifTrue: String, ifFalse: String) {
        b.condBranch(cond, ifTrue, ifFalse)
        terminated = true
    }

    /** Branches to [target] unless the current block is already terminated. */
    fun ensureTerminatedOr(target: String) {
        if (!terminated) unconditionalBranch(target)
    }

    // ---- local pre-scan ------------------------------------------------------

    /** Collects every [LocalDecl] in source order, so its `alloca` lands in `entry`. */
    private fun collectLocalDecls(stmts: List<Stmt>, out: MutableList<LocalDecl>) {
        for (s in stmts) {
            when (s) {
                is LocalDecl -> {
                    out += s
                    (s.location as? DynamicAddress)?.expr?.let { collectLocalDeclsInExpr(it, out) }
                    s.init?.let { collectLocalDeclsInExpr(it, out) }
                }
                is BlockStmt -> collectLocalDecls(s.body, out)
                is IfStmt -> {
                    collectLocalDeclsInExpr(s.cond, out)
                    collectLocalDecls(s.then, out)
                    collectLocalDecls(s.otherwise, out)
                }
                is WhileStmt -> {
                    collectLocalDeclsInExpr(s.cond, out)
                    collectLocalDecls(s.body, out)
                }
                is ForStmt -> {
                    collectLocalDeclsInExpr(s.start, out)
                    collectLocalDeclsInExpr(s.end, out)
                    s.step?.let { collectLocalDeclsInExpr(it, out) }
                    collectLocalDecls(s.body, out)
                }
                is WhenStmt -> {
                    s.subject?.let { collectLocalDeclsInExpr(it, out) }
                    s.entries.forEach { entry ->
                        entry.conditions.forEach { collectLocalDeclsInExpr(it, out) }
                        collectLocalDecls(entry.body, out)
                    }
                }
                is ExprStmt -> collectLocalDeclsInExpr(s.expr, out)
                is ReturnStmt -> s.value?.let { collectLocalDeclsInExpr(it, out) }
                else -> Unit
            }
        }
    }

    /** An `if` or `when` in expression position can nest statements anywhere an expression nests. */
    private fun collectLocalDeclsInExpr(e: Expr, out: MutableList<LocalDecl>) {
        when (e) {
            is IfExpr -> {
                collectLocalDeclsInExpr(e.cond, out)
                collectLocalDecls(e.then, out)
                collectLocalDecls(e.otherwise, out)
            }
            is WhenExpr -> {
                e.subject?.let { collectLocalDeclsInExpr(it, out) }
                e.entries.forEach { entry ->
                    entry.conditions.forEach { collectLocalDeclsInExpr(it, out) }
                    collectLocalDecls(entry.body, out)
                }
            }
            is UnaryOp -> collectLocalDeclsInExpr(e.operand, out)
            is BinaryOp -> {
                collectLocalDeclsInExpr(e.left, out)
                collectLocalDeclsInExpr(e.right, out)
            }
            is Call -> e.args.forEach { collectLocalDeclsInExpr(it, out) }
            is Assign -> {
                (e.target as? ArrayAccess)?.let { t ->
                    collectLocalDeclsInExpr(t.array, out)
                    collectLocalDeclsInExpr(t.index, out)
                }
                collectLocalDeclsInExpr(e.value, out)
            }
            is ArrayAccess -> {
                collectLocalDeclsInExpr(e.array, out)
                collectLocalDeclsInExpr(e.index, out)
            }
            is Convert -> collectLocalDeclsInExpr(e.value, out)
            is AsmExpr -> e.args.forEach { collectLocalDeclsInExpr(it, out) }
            is AddrOf -> collectLocalDeclsInExpr(e.target, out)
            is SliceExpr -> {
                collectLocalDeclsInExpr(e.array, out)
                collectLocalDeclsInExpr(e.offset, out)
            }
            is RotateExpr -> {
                collectLocalDeclsInExpr(e.value, out)
                e.count?.let { collectLocalDeclsInExpr(it, out) }
            }
            is JoinWordsExpr -> {
                collectLocalDeclsInExpr(e.hi, out)
                collectLocalDeclsInExpr(e.lo, out)
            }
            is ArrayLiteral -> e.elements.forEach { collectLocalDeclsInExpr(it, out) }
            is StringTemplate -> e.parts.forEach {
                if (it is Ast.StringTemplate.Value) collectLocalDeclsInExpr(it.expr, out)
            }
            else -> Unit
        }
    }

    private fun collectForStmts(stmts: List<Stmt>, out: MutableList<ForStmt>) {
        for (s in stmts) {
            when (s) {
                is ForStmt -> {
                    out += s
                    collectForStmtsInExpr(s.start, out)
                    collectForStmtsInExpr(s.end, out)
                    s.step?.let { collectForStmtsInExpr(it, out) }
                    collectForStmts(s.body, out)
                }
                is LocalDecl -> {
                    (s.location as? DynamicAddress)?.expr?.let { collectForStmtsInExpr(it, out) }
                    s.init?.let { collectForStmtsInExpr(it, out) }
                }
                is BlockStmt -> collectForStmts(s.body, out)
                is IfStmt -> {
                    collectForStmtsInExpr(s.cond, out)
                    collectForStmts(s.then, out)
                    collectForStmts(s.otherwise, out)
                }
                is WhileStmt -> {
                    collectForStmtsInExpr(s.cond, out)
                    collectForStmts(s.body, out)
                }
                is WhenStmt -> {
                    s.subject?.let { collectForStmtsInExpr(it, out) }
                    s.entries.forEach { entry ->
                        entry.conditions.forEach { collectForStmtsInExpr(it, out) }
                        collectForStmts(entry.body, out)
                    }
                }
                is ExprStmt -> collectForStmtsInExpr(s.expr, out)
                is ReturnStmt -> s.value?.let { collectForStmtsInExpr(it, out) }
                else -> Unit
            }
        }
    }

    private fun collectForStmtsInExpr(e: Expr, out: MutableList<ForStmt>) {
        when (e) {
            is IfExpr -> {
                collectForStmtsInExpr(e.cond, out)
                collectForStmts(e.then, out)
                collectForStmts(e.otherwise, out)
            }
            is WhenExpr -> {
                e.subject?.let { collectForStmtsInExpr(it, out) }
                e.entries.forEach { entry ->
                    entry.conditions.forEach { collectForStmtsInExpr(it, out) }
                    collectForStmts(entry.body, out)
                }
            }
            is UnaryOp -> collectForStmtsInExpr(e.operand, out)
            is BinaryOp -> {
                collectForStmtsInExpr(e.left, out)
                collectForStmtsInExpr(e.right, out)
            }
            is Call -> e.args.forEach { collectForStmtsInExpr(it, out) }
            is Assign -> {
                (e.target as? ArrayAccess)?.let { t ->
                    collectForStmtsInExpr(t.array, out)
                    collectForStmtsInExpr(t.index, out)
                }
                collectForStmtsInExpr(e.value, out)
            }
            is ArrayAccess -> {
                collectForStmtsInExpr(e.array, out)
                collectForStmtsInExpr(e.index, out)
            }
            is Convert -> collectForStmtsInExpr(e.value, out)
            is AsmExpr -> e.args.forEach { collectForStmtsInExpr(it, out) }
            is AddrOf -> collectForStmtsInExpr(e.target, out)
            is SliceExpr -> {
                collectForStmtsInExpr(e.array, out)
                collectForStmtsInExpr(e.offset, out)
            }
            is RotateExpr -> {
                collectForStmtsInExpr(e.value, out)
                e.count?.let { collectForStmtsInExpr(it, out) }
            }
            is JoinWordsExpr -> {
                collectForStmtsInExpr(e.hi, out)
                collectForStmtsInExpr(e.lo, out)
            }
            is ArrayLiteral -> e.elements.forEach { collectForStmtsInExpr(it, out) }
            is StringTemplate -> e.parts.forEach {
                if (it is Ast.StringTemplate.Value) collectForStmtsInExpr(it.expr, out)
            }
            else -> Unit
        }
    }

    // ---- trait-return call pre-scan ------------------------------------------
    /**
     * The entry-block cell for a trait-returning call site.
     *
     * Null when the call site was not seen by the pre-scan, which would be
     * a bug in the scan rather than in the program.
     */
    fun traitCellFor(call: Expr): IrValue? = traitCells[call]

    /** The entry-block cells for a trait-typed if/when expression's branches. */
    fun traitBranchCellsFor(e: Expr): List<IrValue>? = traitBranchCells[e]

    /** The entry-block temporary trait cell for argument [index] of [call]. */
    fun traitArgCellFor(call: Call, index: Int): IrValue? = traitArgCells[call]?.getOrNull(index)

    /**
     * Every position in the body that needs trait cells, in source order: a
     * call whose result is a trait value (one cell), and a trait-typed
     * if/when expression (one cell per branch).
     *
     * Every cell is allocated in the entry block, so the sites have to be
     * known before the body is emitted.
     */
    private fun collectTraitCells(stmts: List<Stmt>): List<Expr> {
        val out = mutableListOf<Expr>()
        collectTraitCellsIn(stmts, out)
        return out
    }

    private fun collectTraitCellsIn(stmts: List<Stmt>, out: MutableList<Expr>) {
        for (s in stmts) {
            when (s) {
                is LocalDecl -> {
                    (s.location as? DynamicAddress)?.expr?.let { collectTraitCellsInExpr(it, out) }
                    s.init?.let { collectTraitCellsInExpr(it, out) }
                }
                is BlockStmt -> collectTraitCellsIn(s.body, out)
                is IfStmt -> {
                    collectTraitCellsInExpr(s.cond, out)
                    collectTraitCellsIn(s.then, out)
                    collectTraitCellsIn(s.otherwise, out)
                }
                is WhileStmt -> {
                    collectTraitCellsInExpr(s.cond, out)
                    collectTraitCellsIn(s.body, out)
                }
                is ForStmt -> {
                    collectTraitCellsInExpr(s.start, out)
                    collectTraitCellsInExpr(s.end, out)
                    s.step?.let { collectTraitCellsInExpr(it, out) }
                    collectTraitCellsIn(s.body, out)
                }
                is WhenStmt -> {
                    s.subject?.let { collectTraitCellsInExpr(it, out) }
                    s.entries.forEach { entry ->
                        entry.conditions.forEach { collectTraitCellsInExpr(it, out) }
                        collectTraitCellsIn(entry.body, out)
                    }
                }
                is ExprStmt -> collectTraitCellsInExpr(s.expr, out)
                is ReturnStmt -> s.value?.let { collectTraitCellsInExpr(it, out) }
                else -> Unit
            }
        }
    }

    private fun collectTraitCellsInExpr(e: Expr, out: MutableList<Expr>) {
        when (e) {
            is Call -> {
                if (e.type.kind == TypeKind.TRAIT || e.argTraitTargets.any { it != null }) out += e
                // The callee may be a member access on a call:
                // `pick().held()`.
                collectTraitCellsInExpr(e.callee, out)
                e.args.forEach { collectTraitCellsInExpr(it, out) }
            }
            is IfExpr -> {
                // A trait-typed if-expression gives each branch a cell.
                if (e.type.kind == TypeKind.TRAIT) out += e
                collectTraitCellsInExpr(e.cond, out)
                collectTraitCellsIn(e.then, out)
                collectTraitCellsIn(e.otherwise, out)
            }
            is WhenExpr -> {
                if (e.type.kind == TypeKind.TRAIT) out += e
                e.subject?.let { collectTraitCellsInExpr(it, out) }
                e.entries.forEach { entry ->
                    entry.conditions.forEach { collectTraitCellsInExpr(it, out) }
                    collectTraitCellsIn(entry.body, out)
                }
            }
            is UnaryOp -> collectTraitCellsInExpr(e.operand, out)
            is BinaryOp -> {
                collectTraitCellsInExpr(e.left, out)
                collectTraitCellsInExpr(e.right, out)
            }
            is Assign -> {
                // The target may be a member access on a call:
                // `pick().field = x`, or an indexed access on one.
                when (val t = e.target) {
                    is ArrayAccess -> {
                        collectTraitCellsInExpr(t.array, out)
                        collectTraitCellsInExpr(t.index, out)
                    }
                    is MemberAccess -> collectTraitCellsInExpr(t.receiver, out)
                    else -> Unit
                }
                collectTraitCellsInExpr(e.value, out)
            }
            is ArrayAccess -> {
                collectTraitCellsInExpr(e.array, out)
                collectTraitCellsInExpr(e.index, out)
            }
            // A member access's receiver can be a call: `pick().held()`.
            is MemberAccess -> collectTraitCellsInExpr(e.receiver, out)
            is Convert -> collectTraitCellsInExpr(e.value, out)
            is AsmExpr -> e.args.forEach { collectTraitCellsInExpr(it, out) }
            is AddrOf -> collectTraitCellsInExpr(e.target, out)
            is SliceExpr -> {
                collectTraitCellsInExpr(e.array, out)
                collectTraitCellsInExpr(e.offset, out)
            }
            is RotateExpr -> {
                collectTraitCellsInExpr(e.value, out)
                e.count?.let { collectTraitCellsInExpr(it, out) }
            }
            is JoinWordsExpr -> {
                collectTraitCellsInExpr(e.hi, out)
                collectTraitCellsInExpr(e.lo, out)
            }
            is ArrayLiteral -> e.elements.forEach { collectTraitCellsInExpr(it, out) }
            is StringTemplate -> e.parts.forEach {
                if (it is Ast.StringTemplate.Value) collectTraitCellsInExpr(it.expr, out)
            }
            else -> Unit
        }
    }

    // ---- label pre-scan ------------------------------------------------------

    /** Collects every label name in source order, so its block can be reserved up front. */
    private fun collectLabelNames(stmts: List<Stmt>): List<String> {
        val out = LinkedHashSet<String>()
        collectLabelNamesIn(stmts, out)
        return out.toList()
    }

    private fun collectLabelNamesIn(stmts: List<Stmt>, out: MutableSet<String>) {
        for (s in stmts) {
            when (s) {
                is LabelStmt -> out += s.name
                is LocalDecl -> {
                    (s.location as? DynamicAddress)?.expr?.let { collectLabelNamesInExpr(it, out) }
                    s.init?.let { collectLabelNamesInExpr(it, out) }
                }
                is BlockStmt -> collectLabelNamesIn(s.body, out)
                is IfStmt -> {
                    collectLabelNamesInExpr(s.cond, out)
                    collectLabelNamesIn(s.then, out)
                    collectLabelNamesIn(s.otherwise, out)
                }
                is WhileStmt -> {
                    collectLabelNamesInExpr(s.cond, out)
                    collectLabelNamesIn(s.body, out)
                }
                is ForStmt -> {
                    collectLabelNamesInExpr(s.start, out)
                    collectLabelNamesInExpr(s.end, out)
                    s.step?.let { collectLabelNamesInExpr(it, out) }
                    collectLabelNamesIn(s.body, out)
                }
                is WhenStmt -> {
                    s.subject?.let { collectLabelNamesInExpr(it, out) }
                    s.entries.forEach { collectLabelNamesIn(it.body, out) }
                }
                is ExprStmt -> collectLabelNamesInExpr(s.expr, out)
                is ReturnStmt -> s.value?.let { collectLabelNamesInExpr(it, out) }
                else -> Unit
            }
        }
    }

    /** An `if` or `when` in expression position can nest statements anywhere an expression nests. */
    private fun collectLabelNamesInExpr(e: Expr, out: MutableSet<String>) {
        when (e) {
            is IfExpr -> {
                collectLabelNamesInExpr(e.cond, out)
                collectLabelNamesIn(e.then, out)
                collectLabelNamesIn(e.otherwise, out)
            }
            is WhenExpr -> {
                e.subject?.let { collectLabelNamesInExpr(it, out) }
                e.entries.forEach { collectLabelNamesIn(it.body, out) }
            }
            is UnaryOp -> collectLabelNamesInExpr(e.operand, out)
            is BinaryOp -> {
                collectLabelNamesInExpr(e.left, out)
                collectLabelNamesInExpr(e.right, out)
            }
            is Call -> {
                collectLabelNamesInExpr(e.callee, out)
                e.args.forEach { collectLabelNamesInExpr(it, out) }
            }
            is Assign -> {
                collectLabelNamesInExpr(e.target, out)
                collectLabelNamesInExpr(e.value, out)
            }
            is ArrayAccess -> {
                collectLabelNamesInExpr(e.array, out)
                collectLabelNamesInExpr(e.index, out)
            }
            is Convert -> collectLabelNamesInExpr(e.value, out)
            is AsmExpr -> e.args.forEach { collectLabelNamesInExpr(it, out) }
            is AddrOf -> collectLabelNamesInExpr(e.target, out)
            is SliceExpr -> {
                collectLabelNamesInExpr(e.array, out)
                collectLabelNamesInExpr(e.offset, out)
            }
            is RotateExpr -> {
                collectLabelNamesInExpr(e.value, out)
                e.count?.let { collectLabelNamesInExpr(it, out) }
            }
            is JoinWordsExpr -> {
                collectLabelNamesInExpr(e.hi, out)
                collectLabelNamesInExpr(e.lo, out)
            }
            is StringTemplate -> e.parts.forEach {
                if (it is Ast.StringTemplate.Value) collectLabelNamesInExpr(it.expr, out)
            }
            else -> Unit
        }
    }
}
