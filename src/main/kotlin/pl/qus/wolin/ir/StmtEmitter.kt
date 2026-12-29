package pl.qus.wolin.ir

import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.AddrOf
import pl.qus.wolin.ast.ArrayLiteral
import pl.qus.wolin.ast.AsCast
import pl.qus.wolin.ast.AsmExpr
import pl.qus.wolin.ast.DynamicAddress
import pl.qus.wolin.ast.BoolLit
import pl.qus.wolin.ast.IntLit
import pl.qus.wolin.ast.IsCheck
import pl.qus.wolin.ast.StringLit
import pl.qus.wolin.ast.StringTemplate
import pl.qus.wolin.ast.Assign
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.BreakStmt
import pl.qus.wolin.ast.BlockStmt
import pl.qus.wolin.ast.Call
import pl.qus.wolin.ast.CaptureInfo
import pl.qus.wolin.ast.CaptureMode
import pl.qus.wolin.ast.ContinueStmt
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.DeferStmt
import pl.qus.wolin.ast.DestructuringDecl
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.ExprStmt
import pl.qus.wolin.ast.ForeignGlobal
import pl.qus.wolin.ast.FixedAddress
import pl.qus.wolin.ast.CpuRegister
import pl.qus.wolin.ast.FixedArray
import pl.qus.wolin.ast.ForKind
import pl.qus.wolin.ast.ForStmt
import pl.qus.wolin.ast.FreeClosureExpr
import pl.qus.wolin.ast.FunctionLit
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.GlobalDecl
import pl.qus.wolin.ast.HeapClosureRuntime
import pl.qus.wolin.ast.IfExpr
import pl.qus.wolin.ast.IfStmt
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.LabelStmt
import pl.qus.wolin.ast.LocalDecl
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.OwnCleanup
import pl.qus.wolin.ast.Param
import pl.qus.wolin.ast.ReturnAtAddress
import pl.qus.wolin.ast.ReturnAtLabel
import pl.qus.wolin.ast.ReturnAtStmt
import pl.qus.wolin.ast.ReturnStmt
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.StrBytesExpr
import pl.qus.wolin.ast.SliceExpr
import pl.qus.wolin.ast.Stmt
import pl.qus.wolin.ast.StructDecl
import pl.qus.wolin.ast.TupleLit
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.ast.WhenEntry
import pl.qus.wolin.ast.WhenExpr
import pl.qus.wolin.ast.WhenStmt
import pl.qus.wolin.ast.WhileStmt
import pl.qus.wolin.driver.Mangler
import pl.qus.wolin.sema.ConstOps
import pl.qus.wolin.sema.ConstValue
import pl.qus.wolin.sema.FunctionParamSpec
import pl.qus.wolin.sema.Symbol
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType
import pl.qus.wolin.sema.arrayLength
import pl.qus.wolin.sema.isManagedType
import pl.qus.wolin.sema.isOwnerType
import pl.qus.wolin.sema.isRcType
import pl.qus.wolin.sema.sizeOf
import pl.qus.wolin.sema.typeContainsManaged
import java.util.Collections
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
    private val heapClosureRuntime: HeapClosureRuntime? = null,
    private val enableOverlays: Boolean = true,
) {
    /** The expression emitter; wired by [ModuleEmitter] before any statement is emitted. */
    lateinit var expr: ExprEmitter

    /** The receiver pointer of the impl method being emitted, or null. */
    var thisValue: IrValue? = null

    /** Overlay id of the function currently being emitted, or null. */
    internal var currentOverlayId: Int? = null

    /** True when the enclosing function carries `@noUnroll`. */
    private var currentNoUnroll: Boolean = false

    /** Variable storage for the function being emitted. */
    val vars = VarScope()

    internal data class LoopEntry(val continueLabel: String, val breakLabel: String, val depth: Int)

    /** Active loops visible to unlabelled `break`/`continue` in the current lexical scope. */
    private val loops = ArrayDeque<LoopEntry>()
    private var totalLoopDepth = 0

    /** label name -> reserved block label, filled by [startFunction]. */
    private val labelBlocks = mutableMapOf<String, String>()

    /** Whether the current block already has its terminator. */
    private var terminated = false

    internal class SlotFrame(val parent: SlotFrame? = null) {
        val localSlots = IdentityHashMap<LocalDecl, IrValue>()
        val destructSlots = IdentityHashMap<DestructuringDecl, List<IrValue>>()
        val heapBoxSlots = IdentityHashMap<LocalDecl, IrValue>()
        val forVarSlots = IdentityHashMap<ForStmt, IrValue>()
        val forEndSlots = IdentityHashMap<ForStmt, IrValue>()
        val forStepSlots = IdentityHashMap<ForStmt, IrValue>()
        val traitCells = IdentityHashMap<Expr, IrValue>()
        val traitBranchCells = IdentityHashMap<Expr, List<IrValue>>()
        val traitArgCells = IdentityHashMap<Call, Array<IrValue?>>()
        val receiverTraitCells = IdentityHashMap<Call, IrValue>()
        val envSlots = IdentityHashMap<FunctionLit, IrValue>()
        val inlineResultSlots = IdentityHashMap<Call, IrValue>()
        /** Handle slots for `own` parameters of this spliced inline fun call. */
        val inlineParamSlots = IdentityHashMap<Param, IrValue>()
        /** Handle slots for `own` parameters of an inlined lambda literal, by name. */
        val inlineLambdaParamSlots = IdentityHashMap<FunctionLit, MutableMap<String, IrValue>>()
        val children = IdentityHashMap<Call, SlotFrame>()
        val defaultChildren = IdentityHashMap<Call, SlotFrame>()
    }

    private var activeSlotFrame = SlotFrame()

    /** The entry-block `alloca` of every local declaration of the function. */
    private val localSlots get() = activeSlotFrame.localSlots

    /** Entry-block `alloca` slots for `for` loop counters and non-constant bounds/steps. */
    private val forVarSlots get() = activeSlotFrame.forVarSlots
    private val forEndSlots get() = activeSlotFrame.forEndSlots
    private val forStepSlots get() = activeSlotFrame.forStepSlots

    /**
     * The trait the function being emitted returns, when it returns one.
     *
     * A struct returned as a trait needs the trait's name, to find the
     * vtable of `(struct, trait)`.
     */
    private var currentReturnTrait: String? = null
    private var currentTupleOut: IrValue? = null
    private var currentTupleElements: List<WolinType>? = null
    private var currentStructOut: IrValue? = null
    private var currentStructOutDecl: StructDecl? = null

    /**
     * The entry-block cell each trait-returning call site unpacks into.
     *
     * The cell's address is the call's value, so it escapes the function:
     * it has to be a real allocation for the whole frame, allocated where
     * every other local is.
     */
    private val traitCells get() = activeSlotFrame.traitCells

    /**
     * The entry-block cells for a trait-typed `if` or `when` expression, one
     * per branch, in branch order.
     */
    private val traitBranchCells get() = activeSlotFrame.traitBranchCells

    /** Entry-block temporary trait cells for call arguments coerced from struct or subtrait. */
    private val traitArgCells get() = activeSlotFrame.traitArgCells
    /** Entry-block temporary trait cells for extension call receivers coerced from struct or subtrait. */
    private val receiverTraitCells get() = activeSlotFrame.receiverTraitCells

    /** Active IRQ exit-target dispatch when emitting an `interrupt fun` body behind a trampoline. */
    private var irqDispatch: IrqExitDispatch? = null
    /** Whether the current function is a `naked interrupt fun`. */
    private var isNaked: Boolean = false

    /** What one active cleanup does when it leaves scope. */
    private sealed interface CleanupKind {
        /** A `defer {}` statement body. */
        data class Statement(val node: DeferStmt) : CleanupKind

        /** The release of a heap-boxed captured local. */
        data class HeapBox(val slot: IrValue, val releaseSymbol: String) : CleanupKind

        /** The release of an `own T`: `T.drop`, nested owners, then `heapFree`. */
        data class Drop(
            val handleSlot: IrValue,
            val cleanup: OwnCleanup,
        ) : CleanupKind

        /** Recursive cleanup of a local struct or array that contains owners. */
        data class Aggregate(
            val base: IrValue,
            val type: WolinType,
            val ownCleanup: OwnCleanup? = null,
        ) : CleanupKind
    }

    private data class DeferScope(
        val kind: CleanupKind,
        val loopDepth: Int,
        val varsSnapshot: List<MutableMap<String, VarStorage>>,
        val inlineLambdasSnapshot: Map<String, BoundInlinedLambda>,
        val thisValue: IrValue?,
        val modulePrefix: String,
        private val savedSlotFrame: SlotFrame,
        val scopeKey: Any?,
    ) {
        fun slotFrame(): SlotFrame = savedSlotFrame
    }

    /** Active `defer` cleanups (outermost first, innermost last). */
    private val activeDefers = ArrayDeque<DeferScope>()

    /** Mangled `T.drop` impls the module calls; declared when defined in another file. */
    internal val dropMethodSymbols = LinkedHashSet<String>()

    /** Mangled `heapFree` symbols the module calls; declared when defined in another file. */
    internal val dropFreeSymbols = LinkedHashSet<String>()

    /** REU pin helpers called by owner drops/borrows: `(i32) -> i16`. */
    internal val dropPinSymbols = LinkedHashSet<String>()

    /** REU unpin helpers: `(i32) -> void`. */
    internal val dropUnpinSymbols = LinkedHashSet<String>()

    /** REU free helpers: `(i32) -> i1`. */
    internal val dropReuFreeSymbols = LinkedHashSet<String>()

    /** Rc retain helper: `(i16) -> i16`. */
    internal val dropRcRetainSymbols = LinkedHashSet<String>()

    /** Rc release helper: `(i16) -> i1`. */
    internal val dropRcReleaseSymbols = LinkedHashSet<String>()
    /** Enclosing/preceding `DeferStmt` / heap-boxed `LocalDecl` nodes at each label's definition point. */
    private val labelDeferScopes = mutableMapOf<String, Set<Any>>()

    /** Entry-block capture environment `alloca`s for each capturing `FunctionLit`. */
    private val envSlots get() = activeSlotFrame.envSlots

    private data class InlineFrame(
        val returnLabel: String,
        val resultSlot: IrValue?,
        val retType: WolinType,
        val deferCount: Int,
        var reachedReturnLabel: Boolean = false,
    )

    private enum class ActiveInlineKind { FN_BODY, LAMBDA_BODY }

    internal data class BoundInlinedLambda(
        val lit: FunctionLit,
        val lexicalVars: List<MutableMap<String, VarStorage>>,
        val lexicalLambdas: Map<String, BoundInlinedLambda>,
        val outerThisValue: IrValue?,
        val ownerPrefix: String,
        private val lexicalSlotFrame: SlotFrame,
        val lexicalLoops: List<LoopEntry>,
        val paramModes: List<FunctionParamSpec> = emptyList(),
        val receiverType: WolinType? = null,
    ) {
        internal fun slotFrame(): SlotFrame = lexicalSlotFrame
    }

    private var currentModulePrefix = ""
    private val inlineFrames = ArrayDeque<InlineFrame>()
    private val inlineKinds = ArrayDeque<ActiveInlineKind>()
    private val inlineResultSlots get() = activeSlotFrame.inlineResultSlots
    private var inlineLambdas = mutableMapOf<String, BoundInlinedLambda>()

    fun envSlotFor(lit: FunctionLit): IrValue? = envSlots[lit]
    internal fun lookupInlinedLambda(name: String): BoundInlinedLambda? = inlineLambdas[name]
    fun activeModulePrefix(): String = currentModulePrefix.ifEmpty { expr.prefix }

    /**
     * Declares [fn]'s parameters in the current frame. A borrowed view
     * parameter arrives as the object's address, so it binds as a
     * [VarStorage.Dynamic] over that pointer. Methods carry the hidden
     * receiver first, hence the [thisValue] offset.
     */
    private fun isScalarRefParam(param: Param): Boolean =
        !param.isView && !param.type.isSlice && param.type.kind != TypeKind.STRUCT &&
            (param.isVar || param.isOut)

    private fun declareFunctionParams(params: List<IrValue>, fn: FunDecl, thisValue: IrValue?) {
        params.forEach { vars.declare(it.name.removePrefix("%"), VarStorage.Param(it)) }
        val offset = if (thisValue != null) 1 else 0
        fn.params.forEachIndexed { index, param ->
            val value = params.getOrNull(index + offset) ?: return@forEachIndexed
            if (param.isView) {
                vars.declare(param.name, VarStorage.Dynamic(value))
            } else if (isScalarRefParam(param)) {
                vars.declare(param.name, VarStorage.Local(value, isVolatile = false))
            } else if (param.isVolatile) {
                vars.declare(param.name, VarStorage.Param(value, isVolatile = true))
            } else {
                vars.declare(param.name, VarStorage.Param(value))
            }
        }
    }

    /**
     * Prepares the function: records file-scope variables and parameters,
     * allocates a stack slot for every local (all `alloca`s sit at the top of
     * `entry`, in source order), emits the body, and closes off the last
     * block.
     */
    internal fun bindDefaultInlinedLambda(
        lit: FunctionLit,
        paramModes: List<FunctionParamSpec>,
        receiverType: WolinType? = null,
    ): BoundInlinedLambda =
        BoundInlinedLambda(
            lit = lit,
            lexicalVars = vars.snapshot(),
            lexicalLambdas = HashMap(inlineLambdas),
            outerThisValue = thisValue,
            ownerPrefix = activeModulePrefix(),
            lexicalSlotFrame = activeSlotFrame,
            lexicalLoops = emptyList(),
            paramModes = paramModes,
            receiverType = receiverType,
        )

    internal inline fun <R> withDefaultEvalScope(
        call: Call,
        receiver: IrValue?,
        paramBindings: Map<String, VarStorage>,
        block: () -> R,
    ): R {
        val savedVars = vars.snapshot()
        val savedThis = thisValue
        val savedPrefix = currentModulePrefix
        val savedSlotFrame = activeSlotFrame
        vars.resetToGlobalsAndPush(paramBindings)
        thisValue = receiver
        currentModulePrefix = call.defaultOwnerPrefix.ifEmpty { savedPrefix }
        activeSlotFrame = savedSlotFrame.defaultChildren[call] ?: savedSlotFrame
        return try {
            block()
        } finally {
            vars.restore(savedVars)
            thisValue = savedThis
            currentModulePrefix = savedPrefix
            activeSlotFrame = savedSlotFrame
        }
    }

    fun startFunction(
        prefix: String,
        params: List<IrValue>,
        globals: List<GlobalDecl>,
        fn: FunDecl,
        foreignGlobals: List<ForeignGlobal> = emptyList(),
        thisValue: IrValue? = null,
        irqDispatch: IrqExitDispatch? = null,
        isNaked: Boolean = false,
        captures: List<CaptureInfo> = emptyList(),
        envParam: IrValue? = null,
        isInlineEnv: Boolean = false,
        isHeapEnv: Boolean = false,
        activePrefixOverride: String? = null,
        sharedSelfPair: Pair<IrValue, IrValue>? = null,
    ) {
        this.thisValue = thisValue
        this.irqDispatch = irqDispatch
        this.isNaked = isNaked
        vars.reset()
        terminated = false
        loops.clear()
        totalLoopDepth = 0
        activeSlotFrame = SlotFrame()
        labelBlocks.clear()
        activeDefers.clear()
        labelDeferScopes.clear()
        inlineFrames.clear()
        inlineKinds.clear()
        inlineLambdas.clear()
        currentModulePrefix = activePrefixOverride?.ifEmpty { prefix } ?: prefix
        currentOverlayId = if (enableOverlays) fn.overlayId else null
        currentNoUnroll = fn.noUnroll
        currentReturnTrait = fn.retType?.takeIf { it.kind == TypeKind.TRAIT }?.traitName
        currentTupleElements = fn.retType?.takeIf { it.kind == TypeKind.TUPLE }?.tupleTypes
        currentTupleOut = if (currentTupleElements != null) {
            params.lastOrNull() ?: error("Tuple-returning function ${fn.name} has no out parameter")
        } else {
            null
        }
        currentStructOutDecl = fn.retType?.takeIf { it.kind == TypeKind.STRUCT }?.let { structOf(it) }
        currentStructOut = if (currentStructOutDecl != null) {
            if (fn.isSharedTraitDefault) {
                params.getOrNull(params.size - 2)
                    ?: error("Value-struct-returning shared trait default ${fn.name} has no sret parameter")
            } else {
                params.lastOrNull()
                    ?: error("Value-struct-returning function ${fn.name} has no sret parameter")
            }
        } else {
            null
        }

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
        // Keep level 0 strictly for globals so inline higher-order frames
        // can isolate parameters without picking up caller parameters.
        vars.push()
        val sharedSelfCell = if (sharedSelfPair != null) {
            b.alloca(IrType.Array(IrType.I8, 4))
        } else {
            null
        }
        val boundParams = if (sharedSelfCell != null) {
            listOf(sharedSelfCell) + params.subList(1, params.size - 1)
        } else {
            params
        }
        declareFunctionParams(boundParams, fn, thisValue)

        allocateFrameSlots(fn.body, activeSlotFrame)
        if (sharedSelfCell != null && sharedSelfPair != null) {
            val (dataParam, vtParam) = sharedSelfPair
            b.instr(IrType.Void, "store ptr ${dataParam.name}, ptr ${sharedSelfCell.name}")
            val vtSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${sharedSelfCell.name}, i16 2")
            b.instr(IrType.Void, "store ptr ${vtParam.name}, ptr ${vtSlot.name}")
        }

        // One block per label, in source order, reserved before the body
        // emits so a forward jump can name its target.
        collectLabelNames(fn.body).forEach { name -> labelBlocks[name] = reserveLabel(name) }
        // An own parameter's cleanup is outermost, but it is still active at
        // every label: a jump within the function must not drop it.
        collectLabelDeferScopes(fn.body, fn.params.filter { it.type.isManagedType }.toSet())

        if (captures.isNotEmpty() && envParam != null) {
            if (isInlineEnv) {
                val (_, offsets) = captureEnvLayout(captures)
                val inlineSlots = captures.map { cap -> b.alloca(TypeMapper.ir(cap.type)) }
                val env16 = b.instr(IrType.I16, "ptrtoint ptr ${envParam.name} to i16")
                captures.forEachIndexed { idx, cap ->
                    val offset = offsets[idx]
                    val shifted = if (offset == 0) env16 else {
                        b.instr(IrType.I16, "lshr i16 ${env16.name}, ${offset * 8}")
                    }
                    val ty = TypeMapper.ir(cap.type)
                    val unpacked = when (ty) {
                        IrType.I16 -> shifted
                        IrType.I8 -> b.instr(IrType.I8, "trunc i16 ${shifted.name} to i8")
                        IrType.I1 -> b.instr(IrType.I1, "trunc i16 ${shifted.name} to i1")
                        IrType.Ptr -> b.instr(IrType.Ptr, "inttoptr i16 ${shifted.name} to ptr")
                        else -> error("Unsupported inline-env capture type ${cap.type}")
                    }
                    val slot = inlineSlots[idx]
                    b.instr(IrType.Void, "store ${ty.llvmName()} ${unpacked.name}, ptr ${slot.name}")
                    vars.declare(cap.name, VarStorage.Local(slot, isVolatile = false))
                }
            } else {
                val offsets = if (isHeapEnv) heapEnvLayout(captures).offsets else captureEnvLayout(captures).second
                val boxSlots = captures.map { cap -> if (cap.isHeapBoxed) b.alloca(IrType.Ptr) else null }
                captures.forEachIndexed { idx, cap ->
                    val offset = offsets[idx]
                    val slotPtr = if (offset == 0) envParam else {
                        b.instr(IrType.Ptr, "getelementptr i8, ptr ${envParam.name}, i16 $offset")
                    }
                    if (cap.isHeapBoxed) {
                        val box16 = b.instr(IrType.I16, "load i16, ptr ${slotPtr.name}")
                        val boxPtr = b.instr(IrType.Ptr, "inttoptr i16 ${box16.name} to ptr")
                        val boxSlot = boxSlots[idx]!!
                        b.instr(IrType.Void, "store ptr ${boxPtr.name}, ptr ${boxSlot.name}")
                        vars.declare(cap.name, VarStorage.HeapBox(boxSlot))
                    } else if (cap.mode == CaptureMode.BY_VALUE) {
                        vars.declare(cap.name, VarStorage.Local(slotPtr, isVolatile = false))
                    } else {
                        val targetPtr = b.instr(IrType.Ptr, "load ptr, ptr ${slotPtr.name}")
                        val storage = when {
                            cap.isDynamic -> VarStorage.Dynamic(targetPtr)
                            cap.isParam -> VarStorage.Param(targetPtr, isVolatile = cap.isVolatile)
                            else -> VarStorage.Local(targetPtr, isVolatile = cap.isVolatile)
                        }
                        vars.declare(cap.name, storage)
                    }
                }
            }
            // Lambda parameters shadow outer captures of the same name.
            declareFunctionParams(boundParams, fn, thisValue)
        }

        withDeferBlock {
            spillOwnParameters(fn, boundParams)
            if (returnsLastExpression) {
                // A function literal's value is its last expression: the
                // expression is emitted once, and its value is returned.
                val last = fn.body.lastOrNull()
                val head = if (last is ExprStmt) fn.body.dropLast(1) else fn.body
                head.forEach { emit(it) }
                if (!terminated && last is ExprStmt) {
                    val retVal = emitReturnValue(last.expr)
                    emitDefersDownTo(0)
                    b.ret(retVal)
                    terminated = true
                }
            } else {
                fn.body.forEach { emit(it) }
            }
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
    private fun emitReturnValue(value: Expr): IrValue = emitCoercedReturnValue(value, currentReturnTrait)

    private fun emitTupleReturn(value: TupleLit, out: IrValue, elements: List<WolinType>) {
        var offset = 0
        value.elements.forEachIndexed { index, element ->
            val elementType = elements[index]
            val irType = TypeMapper.ir(elementType)
            val address = if (offset == 0) {
                out
            } else {
                b.instr(IrType.Ptr, "getelementptr i8, ptr ${out.name}, i16 $offset")
            }
            val emitted = expr.emit(element)
            b.instr(IrType.Void, "store ${irType.llvmName()} ${emitted.name}, ptr ${address.name}")
            offset += sizeOf(elementType)
        }
    }

    private fun emitDestructuring(s: DestructuringDecl) {
        val init = s.init ?: error("Destructuring declaration has no initializer")
        val tuplePtr = expr.emit(init)
        val slots = activeSlotFrame.destructSlots[s]
            ?: error("No slots for destructuring declaration")
        var offset = 0
        s.names.forEachIndexed { index, name ->
            val componentType = s.componentTypes[index]
            val irType = TypeMapper.ir(componentType)
            val address = if (offset == 0) {
                tuplePtr
            } else {
                b.instr(IrType.Ptr, "getelementptr i8, ptr ${tuplePtr.name}, i16 $offset")
            }
            val loaded = b.instr(irType, "load ${irType.llvmName()}, ptr ${address.name}")
            val slot = slots[index]
            b.instr(IrType.Void, "store ${irType.llvmName()} ${loaded.name}, ptr ${slot.name}")
            vars.declare(name, VarStorage.Local(slot))
            offset += sizeOf(componentType)
        }
    }

    private fun emitCoercedReturnValue(value: Expr, targetTrait: String?): IrValue = when {
        value.type.isOwnerType ->
            // A return moves the handle: the callee must not drop it.
            expr.emitMove(value)
        value.type.isRcType ->
            // A return hands the caller a retained handle.
            expr.emitRcAcquire(value)
        value.type.kind == TypeKind.STRUCT && targetTrait != null ->
            expr.packStructAsTrait(value, targetTrait)
        value.type.kind == TypeKind.TRAIT ->
            expr.packTraitCell(expr.emit(value), value.type.traitName, targetTrait)
        value.type.kind == TypeKind.FUNCTION ->
            expr.packClosureValue(value)
        else -> expr.emit(value)
    }

    /**
     * Spills every `own T` parameter into an entry `alloca` and registers its
     * drop at function scope. The parameter arrives as a handle; the slot is
     * the same storage a local uses, so moving it out nulls the slot and the
     * exit drop becomes a no-op.
     */
    private fun spillOwnParameters(fn: FunDecl, params: List<IrValue>) {
        fn.params.forEach { param ->
            if (!param.type.isManagedType) return@forEach
            val cleanup = param.ownCleanup
                ?: error("own parameter ${param.name} has no Drop cleanup")
            val handleTy = TypeMapper.ir(param.type)
            val slot = b.alloca(handleTy)
            // A method's parameter list starts with the hidden receiver.
            val value = params.firstOrNull { it.name.removePrefix("%") == param.name }
                ?: error("own parameter ${param.name} has no IR value")
            b.instr(IrType.Void, "store ${handleTy.llvmName()} ${value.name}, ptr ${slot.name}")
            vars.declare(param.name, VarStorage.Owned(slot, cleanup = cleanup))
            activeDefers.addLast(
                DeferScope(
                    kind = dropKind(slot, cleanup),
                    loopDepth = 0,
                    varsSnapshot = vars.snapshot(),
                    inlineLambdasSnapshot = HashMap(inlineLambdas),
                    thisValue = thisValue,
                    modulePrefix = currentModulePrefix,
                    savedSlotFrame = activeSlotFrame,
                    scopeKey = param,
                ),
            )
        }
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
            is DestructuringDecl -> emitDestructuring(s)
            is ExprStmt -> {
                expr.emit(s.expr)
            }
            is DeferStmt -> {
                activeDefers.addLast(
                    DeferScope(
                        kind = CleanupKind.Statement(s),
                        loopDepth = totalLoopDepth,
                        varsSnapshot = vars.snapshot(),
                        inlineLambdasSnapshot = HashMap(inlineLambdas),
                        thisValue = thisValue,
                        modulePrefix = currentModulePrefix,
                        savedSlotFrame = activeSlotFrame,
                        scopeKey = s,
                    )
                )
            }
            is BlockStmt -> {
                vars.push()
                try {
                    withDeferBlock {
                        s.body.forEach { emit(it) }
                    }
                } finally {
                    vars.pop()
                }
            }
            is IfStmt -> emitIf(s)
            is WhileStmt -> emitWhile(s)
            is ForStmt -> emitFor(s)
            is WhenStmt -> emitWhen(s)
            is ReturnStmt -> {
                if (inlineKinds.lastOrNull() == ActiveInlineKind.FN_BODY) {
                    val frame = inlineFrames.last()
                    val targetTrait = frame.retType.takeIf { it.kind == TypeKind.TRAIT }?.traitName
                    val retVal = s.value?.let { emitCoercedReturnValue(it, targetTrait) }
                    if (!terminated) {
                        if (retVal != null && frame.resultSlot != null && frame.retType.kind != TypeKind.UNIT) {
                            val slotTy = TypeMapper.irReturn(frame.retType)
                            b.instr(IrType.Void, "store ${slotTy.llvmName()} ${retVal.name}, ptr ${frame.resultSlot.name}")
                        }
                        emitDefersDownToNonDestructive(frame.deferCount)
                        frame.reachedReturnLabel = true
                        unconditionalBranch(frame.returnLabel)
                    }
                    return
                }
                if (isNaked) {
                    emitNakedRti()
                    terminated = true
                    return
                }
                val tupleOut = currentTupleOut
                if (tupleOut != null) {
                    val tuple = s.value as? TupleLit
                        ?: error("Tuple return requires a tuple literal")
                    emitTupleReturn(tuple, tupleOut, currentTupleElements ?: error("Missing tuple return types"))
                    emitAllDefers()
                    b.ret(null)
                    terminated = true
                    return
                }
                val structOut = currentStructOut
                if (structOut != null) {
                    val decl = currentStructOutDecl ?: error("Missing value struct return decl")
                    val retExpr = s.value ?: error("Value struct return missing expression")
                    expr.emitValueStructInto(retExpr, structOut, decl)
                    if (terminated) return
                    emitAllDefers()
                    b.ret(null)
                    terminated = true
                    return
                }
                val value = s.value
                val ret = value?.let { emitReturnValue(it) }
                // Evaluating the value may itself be a non-local `return` from
                // an inlined lambda: that path already flushed every cleanup
                // and terminated the block.
                if (terminated) return
                emitAllDefers()
                irqDispatch?.let { dispatch ->
                    val idx = dispatch.plainReturnIndex
                        ?: error("plain return in single-target return@ interrupt handler")
                    emitIrqTargetStore(dispatch, idx)
                    b.ret(null)
                    terminated = true
                    return
                }
                b.ret(ret)
                terminated = true
            }
            is ReturnAtStmt -> {
                when (val target = s.target) {
                    is ReturnAtAddress -> {
                        emitAllDefers()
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
                        emitDefersUntilLabel(target.name)
                        b.branch(labelBlocks[target.name]!!)
                        terminated = true
                    }
                }
            }
            is BreakStmt -> {
                s.label?.let { name ->
                    emitDefersUntilLabel(name)
                    b.branch(labelBlocks[name]!!)
                    terminated = true
                    return
                }
                if (loops.isEmpty()) throw error("break outside a loop")
                val target = loops.last()
                emitLoopDefers(target.depth)
                b.branch(target.breakLabel)
                terminated = true
            }
            is ContinueStmt -> {
                s.label?.let { name ->
                    emitDefersUntilLabel(name)
                    b.branch(labelBlocks[name]!!)
                    terminated = true
                    return
                }
                if (loops.isEmpty()) throw error("continue outside a loop")
                val target = loops.last()
                emitLoopDefers(target.depth)
                b.branch(target.continueLabel)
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
                if (d.type.kind == TypeKind.STRUCT) {
                    vars.declare(d.name, VarStorage.Fixed(loc.address))
                    val decl = structOf(d.type)
                    val base = b.instr(IrType.Ptr, "inttoptr i64 ${loc.address} to i8*")
                    if (expr.structNeedsInitialisation(decl)) {
                        expr.emitStructDefaults(base, decl, volatile = true)
                    }
                    d.init?.let { init -> expr.emitStructCtorInit(init, base, decl, volatile = true) }
                } else {
                    d.init?.let { init ->
                        val v = expr.emit(init)
                        expr.emitStoreFixed(loc.address, v, TypeMapper.ir(d.type))
                    }
                    vars.declare(d.name, VarStorage.Fixed(loc.address))
                }
            }
            is FixedArray -> {
                val element = d.type.elementType
                if (element?.kind == TypeKind.STRUCT) {
                    val decl = structOf(element)
                    if (expr.structNeedsInitialisation(decl)) {
                        val base = b.instr(IrType.Ptr, "inttoptr i64 ${loc.address} to i8*")
                        expr.emitArrayStructDefaults(base, d.type, volatile = true)
                    }
                }
                d.init?.let { init -> emitArrayInit(init, loc.address, d.type) }
                vars.declare(d.name, VarStorage.Fixed(loc.address))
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
                val element = d.type.elementType
                if (d.type.kind == TypeKind.ARRAY && element?.kind == TypeKind.STRUCT) {
                    val decl = structOf(element)
                    if (expr.structNeedsInitialisation(decl)) {
                        expr.emitArrayStructDefaults(ptr, d.type, volatile = true)
                    }
                }
                if (d.type.kind == TypeKind.STRUCT) {
                    val decl = structOf(d.type)
                    if (expr.structNeedsInitialisation(decl)) {
                        expr.emitStructDefaults(ptr, decl, volatile = true)
                    }
                    d.init?.let { init -> expr.emitStructCtorInit(init, ptr, decl, volatile = true) }
                } else {
                    d.init?.let { init ->
                        if (d.type.kind == TypeKind.ARRAY) {
                            emitLocalArrayInit(init, ptr, d.type, volatile = true)
                        } else {
                            val v = expr.emit(init)
                            val ty = TypeMapper.ir(d.type)
                            b.instr(IrType.Void, "store volatile ${ty.llvmName()} ${v.name}, ptr ${ptr.name}")
                        }
                    }
                }
            }
            else -> {
                if (d.isHeapBoxed) {
                    val boxSlot = activeSlotFrame.heapBoxSlots[d]
                        ?: throw error("Heap-boxed local ${d.name} has no box slot")
                    val rt = heapClosureRuntime
                        ?: throw error("Missing HeapClosureRuntime for heap-boxed local ${d.name}")
                    val boxAllocFn = Mangler.functionSymbol(rt.boxAlloc.prefix.ifEmpty { activeModulePrefix() }, rt.boxAlloc.decl)
                    val boxReleaseFn = Mangler.functionSymbol(rt.boxRelease.prefix.ifEmpty { activeModulePrefix() }, rt.boxRelease.decl)
                    val payloadSize = pl.qus.wolin.sema.sizeOf(d.type)
                    val initVal = d.init?.let { expr.emit(it) }
                    val box16 = b.call(IrType.I16, boxAllocFn, listOf(IrValue(payloadSize.toString(), IrType.I16)))
                    val boxPtr = b.instr(IrType.Ptr, "inttoptr i16 ${box16.name} to ptr")
                    b.instr(IrType.Void, "store ptr ${boxPtr.name}, ptr ${boxSlot.name}")
                    if (initVal != null) {
                        val nonNull = b.instr(IrType.I1, "icmp ne i16 ${box16.name}, 0")
                        val okL = reserveLabel("box.init")
                        val endL = reserveLabel("box.end")
                        conditionalBranch(nonNull, okL, endL)
                        openReserved(okL)
                        val valPtr = b.instr(IrType.Ptr, "getelementptr i8, ptr ${boxPtr.name}, i16 1")
                        val ty = TypeMapper.ir(d.type)
                        b.instr(IrType.Void, "store ${ty.llvmName()} ${initVal.name}, ptr ${valPtr.name}")
                        unconditionalBranch(endL)
                        openReserved(endL)
                    }
                    vars.declare(d.name, VarStorage.HeapBox(boxSlot))
                    activeDefers.addLast(
                        DeferScope(
                            kind = CleanupKind.HeapBox(boxSlot, boxReleaseFn),
                            loopDepth = totalLoopDepth,
                            varsSnapshot = vars.snapshot(),
                            inlineLambdasSnapshot = HashMap(inlineLambdas),
                            thisValue = thisValue,
                            modulePrefix = currentModulePrefix,
                            savedSlotFrame = activeSlotFrame,
                            scopeKey = d,
                        ),
                    )
                    return
                }
                if (d.type.isManagedType) {
                    val ptr = localSlots[d]
                        ?: throw error("Owner local ${d.name} has no slot")
                    val init = d.init
                        ?: error("Owner local ${d.name} has no initializer")
                    val cleanup = d.ownCleanup
                        ?: error("Owner local ${d.name} has no Drop cleanup")
                    val handleTy = TypeMapper.ir(d.type)
                    val handle = if (d.type.isRcType) expr.emitRcAcquire(init) else expr.emitMove(init)
                    b.instr(IrType.Void, "store ${handleTy.llvmName()} ${handle.name}, ptr ${ptr.name}")
                    vars.declare(d.name, VarStorage.Owned(ptr, cleanup = cleanup))
                    activeDefers.addLast(
                        DeferScope(
                            kind = dropKind(ptr, cleanup),
                            loopDepth = totalLoopDepth,
                            varsSnapshot = vars.snapshot(),
                            inlineLambdasSnapshot = HashMap(inlineLambdas),
                            thisValue = thisValue,
                            modulePrefix = currentModulePrefix,
                            savedSlotFrame = activeSlotFrame,
                            scopeKey = d,
                        ),
                    )
                    return
                }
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
                    val owning = containsOwn(d.type)
                    if (owning) zeroOwnSlots(ptr, d.type, d.isVolatile)
                    expr.emitArrayStructDefaults(ptr, d.type, volatile = d.isVolatile)
                    d.init?.let { init -> emitLocalArrayInit(init, ptr, d.type, d.isVolatile) }
                    if (owning) pushAggregateCleanup(d, ptr, d.type, d.ownCleanup)
                    return
                }
                if (d.type.kind == TypeKind.STRUCT) {
                    vars.declare(d.name, localStorage)
                    val decl = structOf(d.type)
                    val owning = containsOwn(d.type)
                    if (owning) zeroOwnSlots(ptr, d.type, d.isVolatile)
                    val init = d.init
                    if (init != null && !(init is Call && init.resolvedStructCtor != null)) {
                        expr.emitValueStructInto(init, ptr, decl)
                    } else {
                        expr.emitStructDefaults(ptr, decl, volatile = d.isVolatile)
                        init?.let { expr.emitStructCtorInit(it, ptr, decl, volatile = d.isVolatile) }
                    }
                    if (owning) pushAggregateCleanup(d, ptr, d.type)
                    return
                }
                if (d.type.kind == TypeKind.TRAIT) {
                    vars.declare(d.name, localStorage)
                    d.init?.let { expr.storeTraitRef(ptr, d.type, it) }
                    return
                }
                if (d.type.kind == TypeKind.FUNCTION) {
                    vars.declare(d.name, localStorage)
                    d.init?.let { expr.storeClosureCell(ptr, d.type, it) }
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
            TypeKind.TRAIT, TypeKind.FUNCTION -> IrType.Array(IrType.I8, 4)
            TypeKind.OWN, TypeKind.RC -> TypeMapper.ir(element)
            else -> TypeMapper.ir(element)
        }
        return IrType.Array(elementType, arrayLength(type))
    }

    /** Stores a local stack array's list or string initialiser at [base]. */
    private fun emitLocalArrayInit(init: Expr, base: IrValue, type: WolinType, volatile: Boolean = false) {
        val element = type.elementType ?: throw error("Array $type has no element type")
        if (element.kind == TypeKind.STRUCT) {
            expr.emitStructArrayInit(init, base, type, volatile)
            return
        }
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
            val value = when (element.kind) {
                TypeKind.OWN -> expr.emitMove(expression)
                TypeKind.RC -> expr.emitRcAcquire(expression)
                else -> expr.emit(expression)
            }
            b.instr(IrType.Void, "store $vol${ty.llvmName()} ${value.name}, ptr ${p.name}")
        }
    }

    private fun emitArrayInit(init: Expr, address: Int, type: WolinType) {
        val ety = type.elementType ?: throw error("Array ${type} has no element type")
        if (ety.kind == TypeKind.STRUCT) {
            val base = b.instr(IrType.Ptr, "inttoptr i64 $address to i8*")
            expr.emitStructArrayInit(init, base, type, volatile = true)
            return
        }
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
        withDeferBlock { s.then.forEach { emit(it) } }
        ensureTerminatedOr(endL)
        if (elseL != null) {
            openReserved(elseL)
            withDeferBlock { s.otherwise.forEach { emit(it) } }
            ensureTerminatedOr(endL)
        }
        openReserved(endL)
    }

    private fun emitWhile(s: WhileStmt) {
        val loopMd = if (currentNoUnroll || s.noUnroll) b.noUnrollLoopMetadata() else null
        if (!s.isDoWhile) {
            val loopL = reserveLabel("loop")
            val bodyL = reserveLabel("body")
            val endL = reserveLabel("end")
            unconditionalBranch(loopL)
            openReserved(loopL)
            totalLoopDepth++
            loops.addLast(LoopEntry(loopL, endL, totalLoopDepth))
            try {
                conditionalBranch(expr.emit(s.cond), bodyL, endL)
                openReserved(bodyL)
                withDeferBlock { s.body.forEach { emit(it) } }
                ensureTerminatedOr(loopL, loopMd)
                openReserved(endL)
            } finally {
                loops.removeLast()
                totalLoopDepth--
            }
        } else {
            val bodyL = reserveLabel("body")
            val loopL = reserveLabel("loop")
            val endL = reserveLabel("end")
            unconditionalBranch(bodyL)
            openReserved(bodyL)
            totalLoopDepth++
            loops.addLast(LoopEntry(loopL, endL, totalLoopDepth))
            try {
                withDeferBlock { s.body.forEach { emit(it) } }
                ensureTerminatedOr(loopL)
                openReserved(loopL)
                conditionalBranch(expr.emit(s.cond), bodyL, endL, loopMd)
                openReserved(endL)
            } finally {
                loops.removeLast()
                totalLoopDepth--
            }
        }
    }

    private fun emitFor(s: ForStmt) {
        val loopMd = if (currentNoUnroll || s.noUnroll) b.noUnrollLoopMetadata() else null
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
        totalLoopDepth++
        loops.addLast(LoopEntry(stepL, endL, totalLoopDepth))
        try {
            withDeferBlock { s.body.forEach { emit(it) } }
            ensureTerminatedOr(stepL)
        } finally {
            loops.removeLast()
            totalLoopDepth--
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
                    unconditionalBranch(bodyL, loopMd)
                }
                ForKind.DOWN_INCLUSIVE -> {
                    val atEnd = b.instr(IrType.I1, "icmp eq $tyName ${cur.name}, $endOp")
                    val nextL = reserveLabel("for.next")
                    conditionalBranch(atEnd, endL, nextL)
                    openReserved(nextL)
                    val next = b.instr(ty, "sub $tyName ${cur.name}, 1")
                    b.instr(IrType.Void, "store $tyName ${next.name}, ptr ${varSlot.name}")
                    unconditionalBranch(bodyL, loopMd)
                }
                ForKind.UP_EXCLUSIVE -> {
                    val next = b.instr(ty, "add $tyName ${cur.name}, 1")
                    b.instr(IrType.Void, "store $tyName ${next.name}, ptr ${varSlot.name}")
                    val ltPred = if (signed) "slt" else "ult"
                    val more = b.instr(IrType.I1, "icmp $ltPred $tyName ${next.name}, $endOp")
                    conditionalBranch(more, bodyL, endL, loopMd)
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
            unconditionalBranch(bodyL, loopMd)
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
            withDeferBlock { entry.body.forEach { emit(it) } }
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
        val base = activeDefers.size
        var produced: IrValue? = null
        try {
            stmts.dropLast(1).forEach { emit(it) }
            // A terminator among the earlier statements makes the whole value
            // position dead: the branch leaves through the jump, and nothing is
            // emitted for the last expression. A trailing label still opens its
            // block, though: a forward jump may target it.
            if (terminated) {
                (stmts.last() as? LabelStmt)?.let { emit(it) }
                return null
            }
            produced = when (val last = stmts.last()) {
                is ExprStmt -> {
                    if (traitCell == null) {
                        expr.emit(last.expr)
                    } else {
                        if (traitCell.second.kind == TypeKind.FUNCTION) {
                            expr.storeClosureCell(traitCell.first, traitCell.second, last.expr)
                        } else {
                            expr.storeTraitRef(traitCell.first, traitCell.second, last.expr)
                        }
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
            if (!terminated) emitDefersDownTo(base)
        } finally {
            while (activeDefers.size > base) activeDefers.removeLast()
        }
        return produced
    }

    // ---- block plumbing -----------------------------------------------------

    /**
     * Reserves [name] as a block label: the name itself when it is free in
     * this function, the next free `bbN` when it is taken. The label can be
     * branched to before [openReserved] creates the block.
     */
    fun reserveLabel(name: String): String = b.labelFor(name)

    /** Opens a previously reserved label as the next block. */
    fun openReserved(label: String) {
        b.addBlockAt(label)
        terminated = false
    }

    fun unconditionalBranch(target: String, loopMdId: Int? = null) {
        b.branch(target, loopMdId)
        terminated = true
    }

    fun conditionalBranch(cond: IrValue, ifTrue: String, ifFalse: String, loopMdId: Int? = null) {
        b.condBranch(cond, ifTrue, ifFalse, loopMdId)
        terminated = true
    }

    /** Branches to [target] unless the current block is already terminated. */
    fun ensureTerminatedOr(target: String, loopMdId: Int? = null) {
        if (!terminated) unconditionalBranch(target, loopMdId)
    }

    // ---- entry-block slot allocation -----------------------------------------

    /**
     * Allocates every entry-block `alloca` slot for [stmts] into [frame] and
     * recurses into each higher-order inline expansion with its own child
     * [SlotFrame] so nested activations of the same `inline fun` never alias.
     */
    private fun allocateFrameSlots(
        stmts: List<Stmt>,
        frame: SlotFrame,
        activeInlines: MutableSet<FunDecl> = Collections.newSetFromMap(IdentityHashMap()),
        activeDefaults: MutableSet<Expr> = Collections.newSetFromMap(IdentityHashMap()),
    ) {
        fun cell() = b.alloca(IrType.Array(IrType.I8, 4))

        fun allocLocal(s: LocalDecl) {
            if (s.isConst) return
            if (s.isHeapBoxed) {
                if (s !in frame.heapBoxSlots) {
                    frame.heapBoxSlots[s] = b.alloca(IrType.Ptr)
                }
                return
            }
            val validLoc = s.location !is FixedAddress && s.location !is FixedArray &&
                (s.location !is CpuRegister || s.isVal) && s.location !is DynamicAddress
            if (validLoc && s !in frame.localSlots) {
                frame.localSlots[s] = when (s.type.kind) {
                    TypeKind.STRUCT -> b.alloca(IrType.Array(IrType.I8, structOf(s.type).size))
                    TypeKind.TRAIT, TypeKind.FUNCTION -> cell()
                    TypeKind.ARRAY -> if (s.type.isSlice) b.alloca(IrType.Ptr) else b.alloca(arraySlotType(s.type))
                    else -> b.alloca(TypeMapper.ir(s.type))
                }
            }
        }

        fun allocFor(s: ForStmt) {
            if (s !in frame.forVarSlots) {
                val ty = TypeMapper.ir(s.type)
                frame.forVarSlots[s] = b.alloca(ty)
                if (s.endConst == null) frame.forEndSlots[s] = b.alloca(ty)
                if (s.step != null && s.stepConst == null) frame.forStepSlots[s] = b.alloca(ty)
            }
        }

        fun walkExpr(e: Expr) {
            when (e) {
                is IfExpr -> {
                    if ((e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) && e !in frame.traitBranchCells) {
                        frame.traitBranchCells[e] = List(2) { cell() }
                    }
                    walkExpr(e.cond)
                    allocateFrameSlots(e.then, frame, activeInlines)
                    allocateFrameSlots(e.otherwise, frame, activeInlines)
                }
                is WhenExpr -> {
                    if ((e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) && e !in frame.traitBranchCells) {
                        frame.traitBranchCells[e] = List(e.entries.size) { cell() }
                    }
                    e.subject?.let(::walkExpr)
                    e.entries.forEach { entry ->
                        entry.conditions.forEach(::walkExpr)
                        allocateFrameSlots(entry.body, frame, activeInlines)
                    }
                }
                is UnaryOp -> walkExpr(e.operand)
                is BinaryOp -> {
                    walkExpr(e.left)
                    walkExpr(e.right)
                }
                is IsCheck -> walkExpr(e.value)
                is AsCast -> {
                    walkExpr(e.value)
                    if (e.type.kind == TypeKind.TRAIT &&
                        e.value.type.kind == TypeKind.TRAIT &&
                        e.type.traitName != e.value.type.traitName &&
                        e !in frame.traitCells
                    ) {
                        frame.traitCells[e] = cell()
                    }
                }
                is Call -> {
                    if ((e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) && e !in frame.traitCells) {
                        frame.traitCells[e] = cell()
                    }
                    if (e.receiverTraitTarget != null && e !in frame.receiverTraitCells) {
                        frame.receiverTraitCells[e] = cell()
                    }
                    if (e.argTraitTargets.any { it != null } && e !in frame.traitArgCells) {
                        frame.traitArgCells[e] = Array(e.argTraitTargets.size) { i ->
                            if (e.argTraitTargets[i] != null) cell() else null
                        }
                    }
                    if (e.inlinedCallee != null && e.type.kind != TypeKind.UNIT && e !in frame.inlineResultSlots) {
                        frame.inlineResultSlots[e] = b.alloca(TypeMapper.irReturn(e.type))
                    }
                    if (e.callee !is VarRef || expr.resolved[e.callee] !is Symbol.FunSymbol) {
                        walkExpr(e.callee)
                    }
                    e.args.forEach(::walkExpr)
                    if (e.defaultArgs.isNotEmpty()) {
                        val defChild = frame.defaultChildren.getOrPut(e) { SlotFrame(parent = frame) }
                        e.defaultArgs.forEach { (_, defExpr) ->
                            if (activeDefaults.add(defExpr)) {
                                try {
                                    allocateFrameSlots(listOf(ExprStmt(defExpr)), defChild, activeInlines, activeDefaults)
                                } finally {
                                    activeDefaults.remove(defExpr)
                                }
                            }
                        }
                    }
                    e.inlinedCallee?.let { inlined ->
                        if (activeInlines.add(inlined)) {
                            try {
                                val child = frame.children.getOrPut(e) { SlotFrame() }
                                inlined.params.forEach { param ->
                                        if (param.type.isManagedType && param !in child.inlineParamSlots) {
                                            child.inlineParamSlots[param] = b.alloca(TypeMapper.ir(param.type))
                                        }
                                }
                                allocateFrameSlots(inlined.body, child, activeInlines, activeDefaults)
                            } finally {
                                activeInlines.remove(inlined)
                            }
                        }
                    }
                }
                is FunctionLit -> {
                    if (e.isInlined) {
                        val ownIndices = e.paramTypes.indices.filter { i ->
                            e.paramTypes[i].isManagedType
                        }
                        if (ownIndices.isNotEmpty()) {
                            val slots = frame.inlineLambdaParamSlots.getOrPut(e) { mutableMapOf() }
                            ownIndices.forEach { i ->
                                val name = e.params[i]
                                if (name !in slots) slots[name] = b.alloca(TypeMapper.ir(e.paramTypes[i]))
                            }
                        }
                        allocateFrameSlots(e.body, frame, activeInlines)
                    } else {
                        if (e !in frame.traitCells) frame.traitCells[e] = cell()
                        if (e.captures.isNotEmpty() && !e.isInlineEnv && !e.isHeapEnv && e !in frame.envSlots) {
                            val (envSize, _) = captureEnvLayout(e.captures)
                            if (envSize > 0) {
                                frame.envSlots[e] = b.alloca(IrType.Array(IrType.I8, envSize))
                            }
                        }
                    }
                }
                is VarRef -> if (e.type.kind == TypeKind.FUNCTION && expr.resolved[e] is Symbol.FunSymbol && e !in frame.traitCells) {
                    frame.traitCells[e] = cell()
                }
                is Assign -> {
                    when (val t = e.target) {
                        is ArrayAccess -> {
                            walkExpr(t.array)
                            walkExpr(t.index)
                        }
                        is MemberAccess -> walkExpr(t.receiver)
                        else -> Unit
                    }
                    walkExpr(e.value)
                }
                is ArrayAccess -> {
                    walkExpr(e.array)
                    walkExpr(e.index)
                }
                is MemberAccess -> walkExpr(e.receiver)
                is Convert -> walkExpr(e.value)
                is AsmExpr -> e.args.forEach(::walkExpr)
                is AddrOf -> walkExpr(e.target)
                is SliceExpr -> {
                    walkExpr(e.array)
                    walkExpr(e.offset)
                }
                is StrBytesExpr -> walkExpr(e.value)
                is RotateExpr -> {
                    walkExpr(e.value)
                    e.count?.let(::walkExpr)
                }
                is JoinWordsExpr -> {
                    walkExpr(e.hi)
                    walkExpr(e.lo)
                }
                is FreeClosureExpr -> walkExpr(e.target)
                is ArrayLiteral -> e.elements.forEach(::walkExpr)
                is StringTemplate -> e.parts.forEach {
                    if (it is Ast.StringTemplate.Value) walkExpr(it.expr)
                }
                else -> Unit
            }
        }

        fun walkStmt(s: Stmt) {
            when (s) {
                is LocalDecl -> {
                    allocLocal(s)
                    (s.location as? DynamicAddress)?.expr?.let(::walkExpr)
                    s.init?.let(::walkExpr)
                }
                is DestructuringDecl -> {
                    if (s !in frame.destructSlots) {
                        frame.destructSlots[s] = s.componentTypes.map { ty -> b.alloca(TypeMapper.ir(ty)) }
                    }
                    s.init?.let(::walkExpr)
                }
                is DeferStmt -> allocateFrameSlots(s.body, frame, activeInlines)
                is BlockStmt -> allocateFrameSlots(s.body, frame, activeInlines)
                is IfStmt -> {
                    walkExpr(s.cond)
                    allocateFrameSlots(s.then, frame, activeInlines)
                    allocateFrameSlots(s.otherwise, frame, activeInlines)
                }
                is WhileStmt -> {
                    walkExpr(s.cond)
                    allocateFrameSlots(s.body, frame, activeInlines)
                }
                is ForStmt -> {
                    allocFor(s)
                    walkExpr(s.start)
                    walkExpr(s.end)
                    s.step?.let(::walkExpr)
                    allocateFrameSlots(s.body, frame, activeInlines)
                }
                is WhenStmt -> {
                    s.subject?.let(::walkExpr)
                    s.entries.forEach { entry ->
                        entry.conditions.forEach(::walkExpr)
                        allocateFrameSlots(entry.body, frame, activeInlines)
                    }
                }
                is ExprStmt -> walkExpr(s.expr)
                is ReturnStmt -> s.value?.let(::walkExpr)
                else -> Unit
            }
        }
        stmts.forEach(::walkStmt)
    }

    fun traitCellFor(call: Expr): IrValue? = traitCells[call]

    /** The entry-block cells for a trait-typed if/when expression's branches. */
    fun traitBranchCellsFor(e: Expr): List<IrValue>? = traitBranchCells[e]

    /** The entry-block temporary trait cell for argument [index] of [call]. */
    fun traitArgCellFor(call: Call, index: Int): IrValue? =
        traitArgCells[call]?.getOrNull(index) ?: activeSlotFrame.parent?.traitArgCells?.get(call)?.getOrNull(index)

    /** The entry-block temporary trait cell for the coerced receiver of extension [call]. */
    fun receiverTraitCellFor(call: Call): IrValue? =
        receiverTraitCells[call] ?: activeSlotFrame.parent?.receiverTraitCells?.get(call)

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
                is DeferStmt -> collectLabelNamesIn(s.body, out)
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
            is IsCheck -> collectLabelNamesInExpr(e.value, out)
            is AsCast -> collectLabelNamesInExpr(e.value, out)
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
            is StrBytesExpr -> collectLabelNamesInExpr(e.value, out)
            is RotateExpr -> {
                collectLabelNamesInExpr(e.value, out)
                e.count?.let { collectLabelNamesInExpr(it, out) }
            }
            is JoinWordsExpr -> {
                collectLabelNamesInExpr(e.hi, out)
                collectLabelNamesInExpr(e.lo, out)
            }
            is FreeClosureExpr -> collectLabelNamesInExpr(e.target, out)
            is StringTemplate -> e.parts.forEach {
                if (it is Ast.StringTemplate.Value) collectLabelNamesInExpr(it.expr, out)
            }
            else -> Unit
        }
    }

    private inline fun withDeferBlock(block: () -> Unit) {
        val base = activeDefers.size
        try {
            block()
            if (!terminated) emitDefersDownTo(base)
        } finally {
            while (activeDefers.size > base) activeDefers.removeLast()
        }
    }

    /** Builds the cleanup kind for an owner, requiring the library's `heapFree`. */
    private fun dropKind(handleSlot: IrValue, cleanup: OwnCleanup): CleanupKind.Drop =
        CleanupKind.Drop(handleSlot, cleanup)

    private fun pushAggregateCleanup(key: Any, ptr: IrValue, type: WolinType, ownCleanup: OwnCleanup? = null) {
        activeDefers.addLast(
            DeferScope(
                kind = CleanupKind.Aggregate(ptr, type, ownCleanup),
                loopDepth = totalLoopDepth,
                varsSnapshot = vars.snapshot(),
                inlineLambdasSnapshot = HashMap(inlineLambdas),
                thisValue = thisValue,
                modulePrefix = currentModulePrefix,
                savedSlotFrame = activeSlotFrame,
                scopeKey = key,
            ),
        )
    }

    private fun containsOwn(type: WolinType): Boolean =
        typeContainsManaged(type) { name -> structs.firstOrNull { it.name == name } }

    /**
     * Emits the release of one `own T` handle: a null test on the 2-byte
     * handle, `drop()` on the object while its fields are still live, then
     * any owner fields of the dropped struct, then `heapFree`. A zero handle
     * (moved-from or OOM) skips the whole cleanup.
     */
    internal fun emitDropHandle(handleSlot: IrValue, cleanup: OwnCleanup) {
        dropMethodSymbols += cleanup.dropSymbol
        if (cleanup.isRc) {
            val releaseSymbol = cleanup.releaseSymbol
                ?: error("Rc owner cleanup has no release symbol")
            dropRcReleaseSymbols += releaseSymbol
            dropFreeSymbols += cleanup.freeSymbol
            val handle = b.instr(IrType.Ptr, "load ptr, ptr ${handleSlot.name}")
            val handle16 = b.instr(IrType.I16, "ptrtoint ptr ${handle.name} to i16")
            val nonNull = b.instr(IrType.I1, "icmp ne i16 ${handle16.name}, 0")
            val checkL = reserveLabel("rc.release")
            val afterL = reserveLabel("rc.after")
            conditionalBranch(nonNull, checkL, afterL)
            openReserved(checkL)
            val released = b.instr(IrType.I1, "call i1 @\"$releaseSymbol\"(i16 ${handle16.name})")
            val dropL = reserveLabel("rc.drop")
            conditionalBranch(released, dropL, afterL)
            openReserved(dropL)
            val payload = b.instr(IrType.Ptr, "getelementptr i8, ptr ${handle.name}, i16 2")
            b.instr(IrType.Void, "call void @\"${cleanup.dropSymbol}\"(ptr ${payload.name})")
            val element = cleanup.elementType
            if (element != null && element.kind == TypeKind.STRUCT && containsOwn(element)) {
                emitAggregateDrop(payload, element)
            }
            b.instr(IrType.Void, "call void @\"${cleanup.freeSymbol}\"(i16 ${handle16.name})")
            unconditionalBranch(afterL)
            openReserved(afterL)
            return
        }
        if (cleanup.isReu) {
            val pinSymbol = cleanup.pinWriteSymbol
                ?: error("REU owner cleanup has no pinWrite symbol")
            val unpinSymbol = cleanup.unpinSymbol
                ?: error("REU owner cleanup has no unpin symbol")
            dropPinSymbols += pinSymbol
            dropUnpinSymbols += unpinSymbol
            dropReuFreeSymbols += cleanup.freeSymbol
            val handle = b.instr(IrType.I32, "load i32, ptr ${handleSlot.name}")
            val nonNull = b.instr(IrType.I1, "icmp ne i32 ${handle.name}, 0")
            val dropL = reserveLabel("own.drop")
            val afterL = reserveLabel("own.after")
            conditionalBranch(nonNull, dropL, afterL)
            openReserved(dropL)
            val ptr16 = b.instr(IrType.I16, "call i16 @\"$pinSymbol\"(i32 ${handle.name})")
            val ptr = b.instr(IrType.Ptr, "inttoptr i16 ${ptr16.name} to ptr")
            b.instr(IrType.Void, "call void @\"${cleanup.dropSymbol}\"(ptr ${ptr.name})")
            val element = cleanup.elementType
            if (element != null && element.kind == TypeKind.STRUCT && containsOwn(element)) {
                emitAggregateDrop(ptr, element)
            }
            b.instr(IrType.Void, "call void @\"$unpinSymbol\"(i32 ${handle.name})")
            b.instr(IrType.I1, "call i1 @\"${cleanup.freeSymbol}\"(i32 ${handle.name})")
            unconditionalBranch(afterL)
            openReserved(afterL)
            return
        }
        dropFreeSymbols += cleanup.freeSymbol
        val handle = b.instr(IrType.Ptr, "load ptr, ptr ${handleSlot.name}")
        val handle16 = b.instr(IrType.I16, "ptrtoint ptr ${handle.name} to i16")
        val nonNull = b.instr(IrType.I1, "icmp ne i16 ${handle16.name}, 0")
        val dropL = reserveLabel("own.drop")
        val afterL = reserveLabel("own.after")
        conditionalBranch(nonNull, dropL, afterL)
        openReserved(dropL)
        b.instr(IrType.Void, "call void @\"${cleanup.dropSymbol}\"(ptr ${handle.name})")
        val element = cleanup.elementType
        if (element != null && element.kind == TypeKind.STRUCT && containsOwn(element)) {
            emitAggregateDrop(handle, element)
        }
        b.instr(IrType.Void, "call void @\"${cleanup.freeSymbol}\"(i16 ${handle16.name})")
        unconditionalBranch(afterL)
        openReserved(afterL)
    }

    /** Emits recursive cleanup for a struct or array containing owner handles. */
    internal fun emitAggregateDrop(base: IrValue, type: WolinType, ownCleanup: OwnCleanup? = null) {
        when (type.kind) {
            TypeKind.STRUCT -> {
                val decl = structOf(type)
                for (field in decl.fields.asReversed()) {
                    if (!containsOwn(field.type)) continue
                    val offset = decl.fieldOffsets[field.name] ?: continue
                    val fieldBase = b.instr(
                        IrType.Ptr,
                        "getelementptr i8, ptr ${base.name}, i16 $offset",
                    )
                    when (field.type.kind) {
                        TypeKind.OWN, TypeKind.RC -> {
                            val cleanup = field.ownCleanup
                                ?: error("Owner field ${decl.name}.${field.name} has no cleanup")
                            emitDropHandle(fieldBase, cleanup)
                        }
                        TypeKind.ARRAY -> emitAggregateDrop(fieldBase, field.type, field.ownCleanup)
                        TypeKind.STRUCT -> emitAggregateDrop(fieldBase, field.type)
                        else -> Unit
                    }
                }
            }
            TypeKind.ARRAY -> {
                val element = type.elementType ?: return
                if (!containsOwn(element)) return
                emitReverseIndexLoop(arrayLength(type)) { idx ->
                    val elemTy = when (element.kind) {
                        TypeKind.OWN, TypeKind.RC -> IrType.Ptr
                        TypeKind.STRUCT -> IrType.Array(IrType.I8, structOf(element).size)
                        else -> error("Unsupported owner array element $element")
                    }
                    val elemBase = b.instr(
                        IrType.Ptr,
                        "getelementptr ${elemTy.llvmName()}, ptr ${base.name}, i16 ${idx.name}",
                    )
                    when (element.kind) {
                        TypeKind.OWN, TypeKind.RC -> {
                            val cleanup = ownCleanup ?: error("Owner array ${type} has no cleanup")
                            emitDropHandle(elemBase, cleanup)
                        }
                        TypeKind.STRUCT -> emitAggregateDrop(elemBase, element)
                        else -> Unit
                    }
                }
            }
            else -> Unit
        }
    }

    /** Zeroes every owner handle slot in a local struct or array before defaults. */
    private fun zeroOwnSlots(base: IrValue, type: WolinType, volatile: Boolean = false) {
        when (type.kind) {
            TypeKind.STRUCT -> {
                val decl = structOf(type)
                for (field in decl.fields) {
                    if (!containsOwn(field.type)) continue
                    val offset = decl.fieldOffsets[field.name] ?: continue
                    val fieldBase = b.instr(
                        IrType.Ptr,
                        "getelementptr i8, ptr ${base.name}, i16 $offset",
                    )
                    val fieldVolatile = volatile || decl.isVolatile || field.isVolatile
                    when (field.type.kind) {
                        TypeKind.OWN, TypeKind.RC -> {
                            val vol = if (fieldVolatile) "volatile " else ""
                            b.instr(IrType.Void, "store ${vol}ptr null, ptr ${fieldBase.name}")
                        }
                        else -> zeroOwnSlots(fieldBase, field.type, fieldVolatile)
                    }
                }
            }
            TypeKind.ARRAY -> {
                val element = type.elementType ?: return
                if (!containsOwn(element)) return
                emitReverseIndexLoop(arrayLength(type)) { idx ->
                    val elemTy = when (element.kind) {
                        TypeKind.OWN, TypeKind.RC -> IrType.Ptr
                        TypeKind.STRUCT -> IrType.Array(IrType.I8, structOf(element).size)
                        else -> error("Unsupported owner array element $element")
                    }
                    val elemBase = b.instr(
                        IrType.Ptr,
                        "getelementptr ${elemTy.llvmName()}, ptr ${base.name}, i16 ${idx.name}",
                    )
                    if (element.kind == TypeKind.OWN || element.kind == TypeKind.RC) {
                        val vol = if (volatile) "volatile " else ""
                        b.instr(IrType.Void, "store ${vol}ptr null, ptr ${elemBase.name}")
                    } else {
                        zeroOwnSlots(elemBase, element, volatile)
                    }
                }
            }
            else -> Unit
        }
    }

    /** Emits [body] once with a reverse index from length-1 down to 0. */
    private fun emitReverseIndexLoop(length: Int, body: (IrValue) -> Unit) {
        if (length <= 0) return
        if (length == 1) {
            body(IrValue("0", IrType.I16))
            return
        }
        val idxSlot = b.alloca(IrType.I16)
        b.instr(IrType.Void, "store i16 ${length - 1}, ptr ${idxSlot.name}")
        val bodyL = reserveLabel("own.loop")
        val nextL = reserveLabel("own.next")
        val endL = reserveLabel("own.end")
        unconditionalBranch(bodyL)
        openReserved(bodyL)
        val cur = b.instr(IrType.I16, "load i16, ptr ${idxSlot.name}")
        body(cur)
        val atZero = b.instr(IrType.I1, "icmp eq i16 ${cur.name}, 0")
        conditionalBranch(atZero, endL, nextL)
        openReserved(nextL)
        val next = b.instr(IrType.I16, "sub i16 ${cur.name}, 1")
        b.instr(IrType.Void, "store i16 ${next.name}, ptr ${idxSlot.name}")
        unconditionalBranch(bodyL)
        openReserved(endL)
    }

    private fun emitDeferBody(scope: DeferScope) {
        val savedVars = vars.snapshot()
        val savedLambdas = HashMap(inlineLambdas)
        val savedThis = thisValue
        val savedPrefix = currentModulePrefix
        val savedSlotFrame = activeSlotFrame
        val savedTerminated = terminated
        vars.restore(scope.varsSnapshot)
        inlineLambdas = HashMap(scope.inlineLambdasSnapshot)
        thisValue = scope.thisValue
        currentModulePrefix = scope.modulePrefix
        activeSlotFrame = scope.slotFrame()
        terminated = false
        try {
            when (val kind = scope.kind) {
                is CleanupKind.Drop ->
                    emitDropHandle(kind.handleSlot, kind.cleanup)
                is CleanupKind.Aggregate ->
                    emitAggregateDrop(kind.base, kind.type, kind.ownCleanup)
                is CleanupKind.HeapBox -> {
                    val boxPtr = b.instr(IrType.Ptr, "load ptr, ptr ${kind.slot.name}")
                    val box16 = b.instr(IrType.I16, "ptrtoint ptr ${boxPtr.name} to i16")
                    b.instr(IrType.Void, "call void @\"${kind.releaseSymbol}\"(i16 ${box16.name})")
                }
                is CleanupKind.Statement -> kind.node.body.forEach { emit(it) }
            }
        } finally {
            terminated = savedTerminated
            activeSlotFrame = savedSlotFrame
            currentModulePrefix = savedPrefix
            thisValue = savedThis
            inlineLambdas = savedLambdas
            vars.restore(savedVars)
        }
    }

    private fun emitDefersDownTo(base: Int) {
        while (activeDefers.size > base) {
            val scope = activeDefers.removeLast()
            if (!terminated) emitDeferScopeAndAppended(scope)
        }
    }

    /**
     * Emits [scope] and then any cleanup scopes its body registered, newest
     * first. A defer body may declare an `own` local, whose drop is pushed
     * onto [activeDefers] while the body runs; it must run as the body exits,
     * before the next enclosing cleanup. Appended scopes are transient, so
     * they are removed as they are emitted.
     */
    private fun emitDeferScopeAndAppended(scope: DeferScope) {
        val base = activeDefers.size
        emitDeferBody(scope)
        while (activeDefers.size > base) {
            emitDeferBody(activeDefers.removeLast())
        }
    }

    private fun emitDefersDownToNonDestructive(base: Int) {
        var idx = activeDefers.size - 1
        while (idx >= base) {
            emitDeferScopeAndAppended(activeDefers[idx])
            idx--
        }
    }

    private fun emitAllDefers() {
        var idx = activeDefers.size - 1
        while (idx >= 0) {
            emitDeferScopeAndAppended(activeDefers[idx])
            idx--
        }
    }

    private fun emitLoopDefers(targetLoopDepth: Int) {
        var idx = activeDefers.size - 1
        while (idx >= 0) {
            val scope = activeDefers[idx]
            if (scope.loopDepth < targetLoopDepth) break
            emitDeferScopeAndAppended(scope)
            idx--
        }
    }

    private fun emitDefersUntilLabel(labelName: String) {
        val targetScopes = labelDeferScopes[labelName] ?: emptySet()
        var idx = activeDefers.size - 1
        while (idx >= 0) {
            val scope = activeDefers[idx]
            if (scope.scopeKey != null && scope.scopeKey in targetScopes) break
            emitDeferScopeAndAppended(scope)
            idx--
        }
    }

    // ---- higher-order inline splicing ----------------------------------------

    private inline fun withScopedLocalLabels(stmts: List<Stmt>, block: () -> Unit) {
        val localLabels = collectLabelNames(stmts)
        val savedBlocks = HashMap<String, String?>(localLabels.size)
        val savedDeferScopes = HashMap<String, Set<Any>?>(localLabels.size)
        localLabels.forEach { name ->
            savedBlocks[name] = labelBlocks[name]
            savedDeferScopes[name] = labelDeferScopes[name]
            labelBlocks[name] = reserveLabel(name)
        }
        val baseDefers = activeDefers.mapNotNullTo(mutableSetOf()) { it.scopeKey }
        collectLabelDeferScopes(stmts, baseDefers)
        try {
            block()
        } finally {
            localLabels.forEach { name ->
                val prevB = savedBlocks[name]
                if (prevB != null) labelBlocks[name] = prevB else labelBlocks.remove(name)
                val prevD = savedDeferScopes[name]
                if (prevD != null) labelDeferScopes[name] = prevD else labelDeferScopes.remove(name)
            }
        }
    }

    private fun deadPlaceholder(ty: IrType): IrValue = when (ty) {
        IrType.Void -> IrValue("", IrType.Void)
        IrType.I1 -> IrValue("false", IrType.I1)
        IrType.I8, IrType.I16, IrType.I32 -> IrValue("0", ty)
        IrType.Float -> IrValue("0.0", IrType.Float)
        IrType.Ptr -> IrValue("null", IrType.Ptr)
        else -> IrValue("undef", ty)
    }

    internal fun emitInlinedCall(
        call: Call,
        fn: FunDecl,
        valueArgs: Map<Int, IrValue>,
        lambdaArgs: Map<Int, FunctionLit>,
        forwardedLambdas: Map<Int, BoundInlinedLambda> = emptyMap(),
        receiverValue: IrValue? = null,
    ): IrValue {
        val callerVars = vars.snapshot()
        val callerLambdas = HashMap(inlineLambdas)
        val callerThis = thisValue
        val callerPrefix = currentModulePrefix
        val callerSlotFrame = activeSlotFrame
        val callerLoops = ArrayList(loops)

        val boundLambdas = mutableMapOf<String, BoundInlinedLambda>()
        for ((idx, lit) in lambdaArgs) {
            val param = fn.params[idx]
            boundLambdas[param.name] = BoundInlinedLambda(
                lit, callerVars, callerLambdas, callerThis, callerPrefix, callerSlotFrame, callerLoops,
                paramModes = param.type.paramModes,
                receiverType = param.type.receiverType,
            )
        }
        for ((idx, fwd) in forwardedLambdas) {
            val param = fn.params[idx]
            boundLambdas[param.name] = fwd
        }
        val childSlotFrame = callerSlotFrame.children.getValue(call)
        val paramBindings = mutableMapOf<String, VarStorage>()
        val ownParamDrops = mutableListOf<Triple<Param, IrValue, OwnCleanup>>()
        for ((idx, value) in valueArgs) {
            val param = fn.params[idx]
            if (param.type.isManagedType) {
                val cleanup = param.ownCleanup
                    ?: error("own parameter ${param.name} of inlined ${fn.name} has no Drop cleanup")
                val slot = childSlotFrame.inlineParamSlots.getValue(param)
                val handleTy = TypeMapper.ir(param.type)
                b.instr(IrType.Void, "store ${handleTy.llvmName()} ${value.name}, ptr ${slot.name}")
                paramBindings[param.name] = VarStorage.Owned(slot, cleanup = cleanup)
                ownParamDrops += Triple(param, slot, cleanup)
            } else {
                paramBindings[param.name] = when {
                    param.isView -> VarStorage.Dynamic(value)
                    param.isOut || isScalarRefParam(param) -> VarStorage.Local(value, isVolatile = false)
                    else -> VarStorage.Param(value, isVolatile = param.isVolatile)
                }
            }
        }

        val endL = reserveLabel("inline.end")
        val retType = fn.retType ?: Types.unit
        val resultSlot = callerSlotFrame.inlineResultSlots[call]
        val frame = InlineFrame(endL, resultSlot, retType, activeDefers.size)

        vars.resetToGlobalsAndPush(paramBindings)
        inlineLambdas = boundLambdas
        thisValue = receiverValue
        currentModulePrefix = call.inlinedCalleePrefix.ifEmpty { callerPrefix }
        activeSlotFrame = childSlotFrame
        loops.clear()

        inlineFrames.addLast(frame)
        inlineKinds.addLast(ActiveInlineKind.FN_BODY)
        try {
            // The spliced callee owns its `own` parameters: their drops sit
            // past the frame base, so every exit from the spliced body —
            // fall-through, `return`, and non-local return from a lambda —
            // drops them exactly once.
            ownParamDrops.forEach { (param, slot, cleanup) ->
                activeDefers.addLast(
                    DeferScope(
                        kind = dropKind(slot, cleanup),
                        loopDepth = totalLoopDepth,
                        varsSnapshot = vars.snapshot(),
                        inlineLambdasSnapshot = HashMap(inlineLambdas),
                        thisValue = thisValue,
                        modulePrefix = currentModulePrefix,
                        savedSlotFrame = activeSlotFrame,
                        scopeKey = param,
                    )
                )
            }
            withScopedLocalLabels(fn.body) {
                fn.body.forEach { emit(it) }
                if (!terminated) emitDefersDownTo(frame.deferCount)
            }
            if (!terminated) {
                frame.reachedReturnLabel = true
                unconditionalBranch(endL)
            }
        } finally {
            while (activeDefers.size > frame.deferCount) activeDefers.removeLast()
            inlineKinds.removeLast()
            inlineFrames.removeLast()
            loops.clear()
            loops.addAll(callerLoops)
            activeSlotFrame = callerSlotFrame
            currentModulePrefix = callerPrefix
            thisValue = callerThis
            inlineLambdas = callerLambdas
            vars.restore(callerVars)
        }

        if (!frame.reachedReturnLabel) {
            val fallbackTy = if (call.type.kind == TypeKind.TRAIT || call.type.kind == TypeKind.FUNCTION) IrType.Ptr else TypeMapper.ir(call.type)
            return deadPlaceholder(fallbackTy)
        }
        openReserved(endL)
        if (retType.kind == TypeKind.UNIT) {
            return IrValue("", IrType.Void)
        }
        val slotTy = TypeMapper.irReturn(retType)
        val loaded = b.instr(slotTy, "load ${slotTy.llvmName()}, ptr ${resultSlot!!.name}")
        if (call.type.kind == TypeKind.TRAIT || call.type.kind == TypeKind.FUNCTION) {
            val cell = traitCellFor(call) ?: error("No cell for inline call returning ${call.type}")
            expr.unpackTraitCell(loaded, cell)
            return cell
        }
        return loaded
    }

    internal fun emitInlinedLambdaCall(
        call: Call,
        bound: BoundInlinedLambda,
        argVals: List<IrValue>,
        receiverValue: IrValue? = null,
    ): IrValue {
        val savedVars = vars.snapshot()
        val savedLambdas = HashMap(inlineLambdas)
        val savedThis = thisValue
        val savedPrefix = currentModulePrefix
        val savedSlotFrame = activeSlotFrame
        val savedLoops = ArrayList(loops)

        vars.restore(bound.lexicalVars)
        vars.push()
        val newLambdas = HashMap(bound.lexicalLambdas)
        val ownLambdaDrops = mutableListOf<Triple<String, IrValue, OwnCleanup>>()
        val lambdaSlotFrame = bound.slotFrame()
        bound.lit.params.forEachIndexed { idx, paramName ->
            newLambdas.remove(paramName)
            val mode = bound.paramModes.getOrNull(idx)
            argVals.getOrNull(idx)?.let { value ->
                val storage = if (bound.lit.paramTypes.getOrNull(idx)?.isManagedType == true) {
                    val cleanup = bound.lit.paramOwnCleanups.getOrNull(idx)
                        ?: error("own lambda parameter $paramName has no Drop cleanup")
                    val slot = lambdaSlotFrame.inlineLambdaParamSlots
                        .getValue(bound.lit).getValue(paramName)
                    val handleTy = TypeMapper.ir(bound.lit.paramTypes[idx])
                    b.instr(IrType.Void, "store ${handleTy.llvmName()} ${value.name}, ptr ${slot.name}")
                    ownLambdaDrops += Triple(paramName, slot, cleanup)
                    VarStorage.Owned(slot, cleanup = cleanup)
                } else if (mode?.isView == true) {
                    VarStorage.Dynamic(value)
                } else {
                    VarStorage.Param(value)
                }
                vars.declare(paramName, storage)
            }
        }
        inlineLambdas = newLambdas
        thisValue = receiverValue ?: bound.outerThisValue
        currentModulePrefix = bound.ownerPrefix
        activeSlotFrame = lambdaSlotFrame
        loops.clear()
        loops.addAll(bound.lexicalLoops)

        // The spliced lambda owns its `own` parameters for the body's scope.
        val base = activeDefers.size
        ownLambdaDrops.forEach { (paramName, slot, cleanup) ->
            activeDefers.addLast(
                DeferScope(
                    kind = dropKind(slot, cleanup),
                    loopDepth = totalLoopDepth,
                    varsSnapshot = vars.snapshot(),
                    inlineLambdasSnapshot = HashMap(inlineLambdas),
                    thisValue = thisValue,
                    modulePrefix = currentModulePrefix,
                    savedSlotFrame = activeSlotFrame,
                    scopeKey = paramName,
                )
            )
        }

        inlineKinds.addLast(ActiveInlineKind.LAMBDA_BODY)
        var result: IrValue? = null
        val expectedType = call.type
        try {
            withScopedLocalLabels(bound.lit.body) {
                try {
                    val last = bound.lit.body.lastOrNull()
                    val head = if (last is ExprStmt) bound.lit.body.dropLast(1) else bound.lit.body
                    head.forEach { emit(it) }
                    if (!terminated && last is ExprStmt) {
                        result = if (expectedType.kind == TypeKind.UNIT) {
                            expr.emit(last.expr)
                            IrValue("", IrType.Void)
                        } else if (last.expr.type.kind == TypeKind.STRUCT && expectedType.kind == TypeKind.TRAIT) {
                            val packed = expr.packStructAsTrait(last.expr, expectedType.traitName!!)
                            val cell = savedSlotFrame.traitCells[call] ?: error("No cell for struct-to-trait inlined lambda result")
                            expr.unpackTraitCell(packed, cell)
                            cell
                        } else if (expectedType.isOwnerType) {
                            // The spliced lambda's result may be a caller
                            // owner: move it so the source handle is zeroed.
                            expr.emitMove(last.expr)
                        } else if (expectedType.isRcType) {
                            expr.emitRcAcquire(last.expr)
                        } else {
                            expr.emit(last.expr)
                        }
                    }
                    if (!terminated) emitDefersDownTo(base)
                } finally {
                    while (activeDefers.size > base) activeDefers.removeLast()
                }
            }
        } finally {
            inlineKinds.removeLast()
            loops.clear()
            loops.addAll(savedLoops)
            activeSlotFrame = savedSlotFrame
            currentModulePrefix = savedPrefix
            thisValue = savedThis
            inlineLambdas = savedLambdas
            vars.restore(savedVars)
        }
        return result ?: deadPlaceholder(TypeMapper.ir(expectedType))
    }

    private fun collectLabelDeferScopes(stmts: List<Stmt>, enclosing: Set<Any>) {
        val cur = enclosing.toMutableSet()
        for (s in stmts) {
            when (s) {
                is LabelStmt -> labelDeferScopes[s.name] = cur.toSet()
                is DeferStmt -> {
                    collectLabelDeferScopes(s.body, cur)
                    cur += s
                }
                is LocalDecl -> {
                    (s.location as? DynamicAddress)?.expr?.let { collectLabelDeferScopesInExpr(it, cur) }
                    s.init?.let { collectLabelDeferScopesInExpr(it, cur) }
                    if (s.isHeapBoxed || s.type.isManagedType) cur += s
                }
                is BlockStmt -> collectLabelDeferScopes(s.body, cur)
                is IfStmt -> {
                    collectLabelDeferScopesInExpr(s.cond, cur)
                    collectLabelDeferScopes(s.then, cur)
                    collectLabelDeferScopes(s.otherwise, cur)
                }
                is WhileStmt -> {
                    collectLabelDeferScopesInExpr(s.cond, cur)
                    collectLabelDeferScopes(s.body, cur)
                }
                is ForStmt -> {
                    collectLabelDeferScopesInExpr(s.start, cur)
                    collectLabelDeferScopesInExpr(s.end, cur)
                    s.step?.let { collectLabelDeferScopesInExpr(it, cur) }
                    collectLabelDeferScopes(s.body, cur)
                }
                is WhenStmt -> {
                    s.subject?.let { collectLabelDeferScopesInExpr(it, cur) }
                    s.entries.forEach { entry ->
                        entry.conditions.forEach { collectLabelDeferScopesInExpr(it, cur) }
                        collectLabelDeferScopes(entry.body, cur)
                    }
                }
                is ExprStmt -> collectLabelDeferScopesInExpr(s.expr, cur)
                is ReturnStmt -> s.value?.let { collectLabelDeferScopesInExpr(it, cur) }
                else -> Unit
            }
        }
    }

    private fun collectLabelDeferScopesInExpr(e: Expr, enclosing: Set<Any>) {
        when (e) {
            is IfExpr -> {
                collectLabelDeferScopesInExpr(e.cond, enclosing)
                collectLabelDeferScopes(e.then, enclosing)
                collectLabelDeferScopes(e.otherwise, enclosing)
            }
            is WhenExpr -> {
                e.subject?.let { collectLabelDeferScopesInExpr(it, enclosing) }
                e.entries.forEach { entry ->
                    entry.conditions.forEach { collectLabelDeferScopesInExpr(it, enclosing) }
                    collectLabelDeferScopes(entry.body, enclosing)
                }
            }
            is UnaryOp -> collectLabelDeferScopesInExpr(e.operand, enclosing)
            is BinaryOp -> {
                collectLabelDeferScopesInExpr(e.left, enclosing)
                collectLabelDeferScopesInExpr(e.right, enclosing)
            }
            is IsCheck -> collectLabelDeferScopesInExpr(e.value, enclosing)
            is AsCast -> collectLabelDeferScopesInExpr(e.value, enclosing)
            is Call -> {
                collectLabelDeferScopesInExpr(e.callee, enclosing)
                e.args.forEach { collectLabelDeferScopesInExpr(it, enclosing) }
            }
            is Assign -> {
                (e.target as? ArrayAccess)?.let { t ->
                    collectLabelDeferScopesInExpr(t.array, enclosing)
                    collectLabelDeferScopesInExpr(t.index, enclosing)
                }
                collectLabelDeferScopesInExpr(e.value, enclosing)
            }
            is ArrayAccess -> {
                collectLabelDeferScopesInExpr(e.array, enclosing)
                collectLabelDeferScopesInExpr(e.index, enclosing)
            }
            is MemberAccess -> collectLabelDeferScopesInExpr(e.receiver, enclosing)
            is Convert -> collectLabelDeferScopesInExpr(e.value, enclosing)
            is AsmExpr -> e.args.forEach { collectLabelDeferScopesInExpr(it, enclosing) }
            is AddrOf -> collectLabelDeferScopesInExpr(e.target, enclosing)
            is SliceExpr -> {
                collectLabelDeferScopesInExpr(e.array, enclosing)
                collectLabelDeferScopesInExpr(e.offset, enclosing)
            }
            is StrBytesExpr -> collectLabelDeferScopesInExpr(e.value, enclosing)
            is RotateExpr -> {
                collectLabelDeferScopesInExpr(e.value, enclosing)
                e.count?.let { collectLabelDeferScopesInExpr(it, enclosing) }
            }
            is JoinWordsExpr -> {
                collectLabelDeferScopesInExpr(e.hi, enclosing)
                collectLabelDeferScopesInExpr(e.lo, enclosing)
            }
            is FreeClosureExpr -> collectLabelDeferScopesInExpr(e.target, enclosing)
            is ArrayLiteral -> e.elements.forEach { collectLabelDeferScopesInExpr(it, enclosing) }
            is StringTemplate -> e.parts.forEach {
                if (it is Ast.StringTemplate.Value) collectLabelDeferScopesInExpr(it.expr, enclosing)
            }
            else -> Unit
        }
    }

}

/** Computes total packed size and byte offsets for a lambda's [captures]. */
internal fun captureEnvLayout(captures: List<CaptureInfo>): Pair<Int, List<Int>> {
    var offset = 0
    val offsets = ArrayList<Int>(captures.size)
    for (cap in captures) {
        offsets += offset
        offset += if (cap.isHeapBoxed || cap.mode == CaptureMode.BY_REF) 2 else sizeOf(cap.type)
    }
    return offset to offsets
}

internal data class HeapEnvLayout(
    val totalBytes: Int,
    val boxCount: Int,
    val offsets: List<Int>,
)

/**
 * Layout for a Phase 2B heap-allocated closure environment:
 *   `[boxCount: ubyte][boxPtr_0: uword, ..., boxPtr_{k-1}: uword][byValueCaptures...]`
 */
internal fun heapEnvLayout(captures: List<CaptureInfo>): HeapEnvLayout {
    var offset = 1
    val offsets = IntArray(captures.size)
    var boxCount = 0
    captures.forEachIndexed { idx, cap ->
        if (cap.isHeapBoxed) {
            offsets[idx] = offset
            offset += 2
            boxCount++
        }
    }
    captures.forEachIndexed { idx, cap ->
        if (!cap.isHeapBoxed) {
            offsets[idx] = offset
            offset += if (cap.mode == CaptureMode.BY_REF) 2 else sizeOf(cap.type)
        }
    }
    return HeapEnvLayout(offset, boxCount, offsets.toList())
}
