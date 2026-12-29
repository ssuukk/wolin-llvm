package pl.qus.wolin.ir

import java.util.IdentityHashMap
import kotlin.math.abs
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.AddrOf
import pl.qus.wolin.ast.ArrayLiteral
import pl.qus.wolin.ast.AsCast
import pl.qus.wolin.ast.AsmExpr
import pl.qus.wolin.ast.Assign
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.BoolLit
import pl.qus.wolin.ast.Call
import pl.qus.wolin.ast.CaptureInfo
import pl.qus.wolin.ast.CaptureMode
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.CharLit
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.FreeClosureExpr
import pl.qus.wolin.ast.FunctionLit
import pl.qus.wolin.ast.GlobalDecl
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.HeapClosureRuntime
import pl.qus.wolin.ast.IfExpr
import pl.qus.wolin.ast.IntLit
import pl.qus.wolin.ast.IsCheck
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.NullLit
import pl.qus.wolin.ast.OwnCleanup
import pl.qus.wolin.ast.Param
import pl.qus.wolin.ast.RealLit
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.SizeOfExpr
import pl.qus.wolin.ast.StrBytesExpr
import pl.qus.wolin.ast.SliceExpr
import pl.qus.wolin.ast.StringLit
import pl.qus.wolin.ast.StringTemplate
import pl.qus.wolin.ast.TupleLit
import pl.qus.wolin.ast.StructDecl
import pl.qus.wolin.ast.TraitDecl
import pl.qus.wolin.ast.ThisRef
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.ast.WhenEntry
import pl.qus.wolin.ast.WhenExpr
import pl.qus.wolin.driver.Mangler
import pl.qus.wolin.sema.ConstValue
import pl.qus.wolin.sema.Symbol
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType
import pl.qus.wolin.sema.arrayLength
import pl.qus.wolin.sema.isManagedType
import pl.qus.wolin.sema.isOwnerType
import pl.qus.wolin.sema.isRcType
import pl.qus.wolin.sema.tupleByteSize

/**
 * Where a variable lives.
 *
 * Locals and globals are memory: a [VarRef] always emits a fresh `load` from
 * the slot, so values that cross a merge need no per-variable phi. Fixed
 * addresses are not memory at all — every access goes through an `inttoptr`
 * of the constant address.
 */
sealed interface VarStorage {
    /** A function parameter: an SSA value, used directly. */
    data class Param(val value: IrValue, val isVolatile: Boolean = false) : VarStorage

    /** A file-scope variable: a module global, named [name]. */
    data class Global(val name: String, val isVolatile: Boolean = false) : VarStorage

    /** A fixed-address variable: the [address] itself, no storage. */
    data class Fixed(val address: Int) : VarStorage

    /** A local variable: the entry-block [ptr] of its `alloca`. */
    data class Local(val ptr: IrValue, val isVolatile: Boolean = false) : VarStorage

    /**
     * An `own T`: the 2-byte handle lives in [slot] (an `alloca ptr`), and
     * every load of the handle is the object's address.
     */
    data class Owned(
        val slot: IrValue,
        val isVolatile: Boolean = false,
        val cleanup: OwnCleanup? = null,
    ) : VarStorage

    /** A runtime-computed address view (`var x: T^expr`): [ptr] from `inttoptr`. */
    data class Dynamic(val ptr: IrValue) : VarStorage

    /**
     * A CPU status-flag variable: the [reg] register (`CPU.I` in v1), no
     * storage. A read emits `CpuAccessors.flagRead`; a write emits `sei`/`cli`.
     */
    data class CpuFlag(val reg: String) : VarStorage

    /**
     * A heap-allocated refcounted upvalue box (`[rc: ubyte][value]`) whose
     * pointer is held in [boxSlot] (`alloca ptr`).
     */
    data class HeapBox(val boxSlot: IrValue) : VarStorage
}

/**
 * A stack of name-to-[VarStorage] maps. An inner map shadows the outer ones,
 * so an inner `var x` hides the outer one until the block ends.
 */
class VarScope {
    private val levels = ArrayDeque<MutableMap<String, VarStorage>>()

    init { levels.addLast(mutableMapOf()) }

    fun reset() {
        levels.clear()
        levels.addLast(mutableMapOf())
    }

    fun push() { levels.addLast(mutableMapOf()) }
    fun pop() { levels.removeLast() }
    fun declare(name: String, storage: VarStorage) { levels.last()[name] = storage }

    fun snapshot(): List<MutableMap<String, VarStorage>> = levels.map { LinkedHashMap(it) }

    fun restore(saved: List<MutableMap<String, VarStorage>>) {
        levels.clear()
        saved.forEach { levels.addLast(LinkedHashMap(it)) }
    }

    fun resetToGlobalsAndPush(bindings: Map<String, VarStorage>) {
        val globals = levels.first()
        levels.clear()
        levels.addLast(globals)
        val inner = LinkedHashMap<String, VarStorage>()
        inner.putAll(bindings)
        levels.addLast(inner)
    }

    fun lookup(name: String): VarStorage? {
        for (i in (levels.size - 1) downTo 0) {
            levels[i][name]?.let { return it }
        }
        return null
    }
}

/** Escapes one byte of an LLVM `c"…"` string literal. */
internal fun llvmEscapeByte(c: Int): String = when {
    c in 0x20..0x7e && c != '"'.code && c != '\\'.code -> c.toChar().toString()
    else -> "\\${"%02x".format(c)}"
}

/** The mangled name of the static vtable for `impl Struct : Trait`. */
internal fun vtableSymbol(prefix: String, structName: String, traitName: String): String =
    listOf("vt", prefix, structName, traitName)
        .filter { it.isNotEmpty() }
        .joinToString(".")

/**
 * Emits a GEP + load to resolve the supertrait vtable pointer for
 * [targetTraitName] from a vtable pointer [rawVt] of [sourceTraitName].
 */
internal fun upcastTraitVtable(
    b: IrBuilder,
    traits: List<TraitDecl>,
    rawVt: IrValue,
    sourceTraitName: String?,
    targetTraitName: String?,
): IrValue {
    if (sourceTraitName == null || targetTraitName == null || sourceTraitName == targetTraitName) {
        return rawVt
    }
    val sub = traits.firstOrNull { it.name == sourceTraitName }
        ?: error("Unknown trait $sourceTraitName during upcast")
    val supIdx = sub.ancestorTraits.indexOfFirst { it.name == targetTraitName }
    require(supIdx >= 0) { "$sourceTraitName does not inherit from $targetTraitName" }
    val slot = sub.effectiveMethods.size + supIdx
    val entry = b.instr(IrType.Ptr, "getelementptr i8, ptr ${rawVt.name}, i16 ${slot * 2}")
    return b.instr(IrType.Ptr, "load ptr, ptr ${entry.name}")
}

/**
 * Emits expressions into the current function of [b].
 *
 * Literals are inline constants (see `IrValue`): they are not materialised
 * into SSA names. `RealLit` is the exception — a float constant lives in a
 * module-level `@floatConst_<n>` global, loaded through a `ptr`. String
 * literals work the same way, through `@str_<n>`; both are registered in
 * [constants], which the [ModuleEmitter] prints in the global section.
 */
class ExprEmitter(
    private val b: IrBuilder,
    private val stmt: StmtEmitter,
    private val constants: MutableList<String>,
    internal val prefix: String,
    internal val resolved: Map<VarRef, Symbol>,
    /** The file's globals, so a function literal can see them. */
    private val globals: List<GlobalDecl> = emptyList(),
    /** The program's struct declarations, for layouts and field offsets. */
    private val structs: List<StructDecl> = emptyList(),
    /** The program's static vtables, for trait-to-struct coercions. */
    private val vtables: List<Ast.VTableInfo> = emptyList(),
    /** The program's trait declarations, for supertrait vtable upcasts. */
    private val traits: List<TraitDecl> = emptyList(),
    /** Runtime helpers for Phase 2B heap-boxed escaping closures, if linked. */
    private val heapClosureRuntime: HeapClosureRuntime? = null,
    /** Allocate string interpolation buffers on the soft stack instead of static .bss. */
    private val stackInterp: Boolean = false,
    /** Emit overlay body redirections when compiling `--os-gui-proc` targets. */
    private val enableOverlays: Boolean = true,
) {
    private val floatConsts = LinkedHashMap<String, String>()
    private val stringConsts = LinkedHashMap<String, String>()
    private val interpBuffers = IdentityHashMap<StringTemplate, String>()
    private val fnWrappers = LinkedHashMap<String, FunDecl>()
    private var nextInterp = 0
    private var nextArrInit = 0
    internal val helperDeclarations = LinkedHashSet<String>()
    internal val usedInterpHelpers = LinkedHashSet<String>()
    var usesFloatInterpolation = false
        private set
    /** The function literals of this module, emitted after the functions. */
    internal val lambda = LambdaEmitter(b, stmt, prefix)

    private data class ReuOwnerInfo(val root: VarRef, val handle: IrValue, val cleanup: OwnCleanup)
    private data class ReuPinRequest(val cleanup: OwnCleanup, val handle: IrValue)
    private val reuCallPinScopes = ArrayDeque<MutableList<ReuPinRequest>>()

    private fun reuRootVar(expr: Expr): VarRef? = when (expr) {
        is VarRef -> expr
        is MemberAccess -> reuRootVar(expr.receiver)
        is ArrayAccess -> reuRootVar(expr.array)
        else -> null
    }

    private fun reuOwnerInfo(expr: Expr): ReuOwnerInfo? {
        val root = reuRootVar(expr) ?: return null
        val symbol = resolved[root] as? Symbol.DataSymbol ?: return null
        if (symbol.type.kind != TypeKind.REU_OWN) return null
        val storage = resolveVarStorageOrNull(root) as? VarStorage.Owned ?: return null
        val cleanup = storage.cleanup ?: symbol.ownCleanup ?: return null
        if (!cleanup.isReu) return null
        val handle = loadVar(storage, IrType.I32)
        return ReuOwnerInfo(root, handle, cleanup)
    }

    private fun emitReuUnpin(cleanup: OwnCleanup, handle: IrValue) {
        val symbol = cleanup.unpinSymbol ?: error("REU owner cleanup has no unpin symbol")
        stmt.dropUnpinSymbols += symbol
        b.instr(IrType.Void, "call void @\"$symbol\"(i32 ${handle.name})")
    }

    private fun emitReuPin(
        cleanup: OwnCleanup,
        write: Boolean,
        handle: IrValue,
        record: Boolean,
    ): IrValue {
        val symbol = (if (write) cleanup.pinWriteSymbol else cleanup.pinReadSymbol)
            ?: error("REU owner cleanup has no pin symbol")
        stmt.dropPinSymbols += symbol
        cleanup.unpinSymbol?.let { stmt.dropUnpinSymbols += it }
        val ptr16 = b.instr(IrType.I16, "call i16 @\"$symbol\"(i32 ${handle.name})")
        if (record) {
            val scope = reuCallPinScopes.lastOrNull() ?: error("REU pin outside a call scope")
            scope += ReuPinRequest(cleanup, handle)
        }
        return b.instr(IrType.Ptr, "inttoptr i16 ${ptr16.name} to ptr")
    }

    private fun withReuPin(
        cleanup: OwnCleanup,
        write: Boolean,
        handle: IrValue,
        body: (IrValue) -> IrValue,
    ): IrValue {
        val ptr = emitReuPin(cleanup, write, handle, record = false)
        val result = body(ptr)
        emitReuUnpin(cleanup, handle)
        return result
    }

    private fun <T> withReuCallPins(block: () -> T): T {
        val pins = mutableListOf<ReuPinRequest>()
        reuCallPinScopes.addLast(pins)
        try {
            val result = block()
            for (pin in pins.asReversed()) emitReuUnpin(pin.cleanup, pin.handle)
            return result
        } finally {
            reuCallPinScopes.removeLast()
        }
    }

    private fun addressWithRoot(expr: Expr, root: VarRef, rootPtr: IrValue): IrValue = when (expr) {
        root -> rootPtr
        is MemberAccess -> {
            val owner = expr.owner ?: throw error("Member access has no owner")
            val offset = owner.fieldOffsets[expr.name]
                ?: throw error("Unknown field ${expr.name} in ${owner.name}")
            val recv = expr.receiver
            val base = if (recv === root) {
                rootPtr
            } else {
                val addr = addressWithRoot(recv, root, rootPtr)
                if (recv.type.isManagedType) {
                    val handle = b.instr(IrType.Ptr, "load ptr, ptr ${addr.name}")
                    if (recv.type.isRcType) rcPayloadPtr(handle) else handle
                } else {
                    addr
                }
            }
            b.instr(IrType.Ptr, "getelementptr i8, ptr ${base.name}, i16 $offset")
        }
        is ArrayAccess -> {
            val base = addressWithRoot(expr.array, root, rootPtr)
            val idx = promoteIndex(emit(expr.index), expr.index.type)
            val gepType = when (expr.type.kind) {
                TypeKind.STRUCT -> IrType.Array(IrType.I8, structOf(expr.type).size).llvmName()
                TypeKind.TRAIT, TypeKind.FUNCTION -> IrType.Array(IrType.I8, 4).llvmName()
                else -> TypeMapper.ir(expr.type).llvmName()
            }
            b.instr(IrType.Ptr, "getelementptr $gepType, ptr ${base.name}, i16 ${idx.name}")
        }
        else -> structBase(expr)
    }

    private fun memberAddressWithRoot(e: MemberAccess, root: VarRef, rootPtr: IrValue): IrValue =
        addressWithRoot(e, root, rootPtr)

    private fun pinnedMemberBase(expr: Expr, info: ReuOwnerInfo, ptr: IrValue): IrValue {
        if (expr === info.root) return ptr
        val addr = addressWithRoot(expr, info.root, ptr)
        return if (expr.type.isManagedType) {
            val handle = b.instr(IrType.Ptr, "load ptr, ptr ${addr.name}")
            if (expr.type.isRcType) rcPayloadPtr(handle) else handle
        } else {
            addr
        }
    }

    private fun arrayElementPtrWithRoot(
        array: Expr,
        idx: IrValue,
        elementType: WolinType,
        root: VarRef,
        ptr: IrValue,
    ): IrValue {
        val base = addressWithRoot(array, root, ptr)
        val gepType = when (elementType.kind) {
            TypeKind.STRUCT -> IrType.Array(IrType.I8, structOf(elementType).size).llvmName()
            TypeKind.TRAIT, TypeKind.FUNCTION -> IrType.Array(IrType.I8, 4).llvmName()
            else -> TypeMapper.ir(elementType).llvmName()
        }
        return b.instr(IrType.Ptr, "getelementptr $gepType, ptr ${base.name}, i16 ${idx.name}")
    }

    fun emit(e: Expr): IrValue = when (e) {
        is TupleLit -> error("Tuple literal is only valid as a return value")
        is IntLit -> IrValue(e.value.toString(), TypeMapper.ir(e.type))
        is BoolLit -> IrValue(e.value.toString(), TypeMapper.ir(e.type))
        is CharLit -> IrValue(e.value.toString(), TypeMapper.ir(e.type))
        is NullLit -> if (e.type.kind == TypeKind.REU_OWN) IrValue("0", IrType.I32) else IrValue("null", IrType.Ptr)
        is RealLit -> emitRealLit(e)
        is StringLit -> emitStringLit(e)
        is StringTemplate -> emitStringTemplate(e)
        is VarRef -> if (e.type.kind == TypeKind.STRUCT) structBase(e) else emitVarRef(e)
        is ThisRef -> {
            if (e.type.kind == TypeKind.STRUCT && !structOf(e.type).isValue) {
                throw error("this is not a value; access a field or call a method")
            }
            stmt.thisValue ?: throw error("this outside an impl method or extension function")
        }
        is UnaryOp -> emitUnary(e)
        is BinaryOp -> emitBinary(e)
        is IsCheck -> emitIsCheck(e)
        is AsCast -> emitAsCast(e)
        is Assign -> emitAssign(e)
        is ArrayAccess -> if (e.type.kind == TypeKind.STRUCT) structBase(e) else emitArrayAccess(e)
        is MemberAccess -> if (e.type.kind == TypeKind.STRUCT) structBase(e) else emitMemberAccess(e)
        is ArrayLiteral -> throw error("Array literal cannot be evaluated as an expression")
        is Call -> {
            val ctorDecl = e.resolvedStructCtor
            if (ctorDecl != null) {
                val temp = b.entryAlloca(IrType.Array(IrType.I8, ctorDecl.size))
                if (structNeedsInitialisation(ctorDecl)) {
                    emitStructDefaults(temp, ctorDecl, volatile = false)
                }
                emitStructCtorInit(e, temp, ctorDecl, volatile = false)
                temp
            } else {
                emitCall(e)
            }
        }
        is IfExpr -> emitIfExpr(e)
        is WhenExpr -> emitWhenExpr(e)
        is FunctionLit -> emitFunctionLit(e)
        is Convert -> emitConvert(e)
        is AsmExpr -> emitAsm(e)
        is AddrOf -> emitAddrOf(e)
        is SliceExpr -> emitSlice(e)
        is StrBytesExpr -> emit(e.value)
        is RotateExpr -> emitRotate(e)
        is JoinWordsExpr -> emitJoinWords(e)
        is SizeOfExpr -> IrValue(e.byteSize.toString(), IrType.I16)
        is FreeClosureExpr -> emitFreeClosure(e)
    }

    private fun emitSlice(e: SliceExpr): IrValue {
        val elem = e.type.elementType ?: throw error("Slice has no element type")
        val base = emitArrayBase(e.array)
        val idx = promoteIndex(emit(e.offset), e.offset.type)
        val gepType = when (elem.kind) {
            TypeKind.STRUCT -> IrType.Array(IrType.I8, structOf(elem).size).llvmName()
            TypeKind.TRAIT -> IrType.Array(IrType.I8, 4).llvmName()
            else -> TypeMapper.ir(elem).llvmName()
        }
        return b.instr(IrType.Ptr, "getelementptr $gepType, ptr ${base.name}, i16 ${idx.name}")
    }

    private fun emitAddrOf(e: AddrOf): IrValue {
        val t = e.target
        if (t is VarRef) {
            val sym = resolved[t]
            if (sym is Symbol.FunSymbol) {
                val target = Mangler.functionSymbol(sym.prefix.ifEmpty { prefix }, sym.decl)
                return b.instr(IrType.I16, "ptrtoint i8* @\"$target\" to i16")
            }
        }
        val ptr: IrValue = when (t) {
            is StringLit -> emitStringLit(t)
            else -> lvaluePtr(t)
        }
        return b.instr(IrType.I16, "ptrtoint ptr ${ptr.name} to i16")
    }

    private fun lvaluePtr(t: Expr): IrValue = when (t) {
        is ThisRef -> stmt.thisValue ?: error("this outside an impl method")
        is VarRef -> {
            if (t.type.kind == TypeKind.STRING || t.type.kind == TypeKind.ARRAY ||
                t.type.kind == TypeKind.TRAIT || t.type.kind == TypeKind.FUNCTION
            ) {
                emit(t)
            } else if (t.type.kind == TypeKind.STRUCT) {
                structBase(t)
            } else {
                when (val s = resolveVarStorage(t)) {
                    is VarStorage.Global -> IrValue("@${s.name}", IrType.Ptr)
                    is VarStorage.Local -> s.ptr
                    is VarStorage.Owned -> s.slot
                    is VarStorage.Fixed -> fixedPtr(s.address, IrType.I8)
                    is VarStorage.Dynamic -> s.ptr
                    is VarStorage.HeapBox -> heapBoxValuePtr(s.boxSlot)
                    else -> throw error("Cannot take address of ${t.name}")
                }
            }
        }
        is MemberAccess -> memberAddress(t)
        is AsCast -> emitAsCast(t)
        is ArrayAccess -> when (t.type.kind) {
            TypeKind.STRUCT -> structElementPtr(t)
            TypeKind.TRAIT, TypeKind.FUNCTION -> traitElementPtr(t)
            else -> arrayElementPtr(t.array, t.index, TypeMapper.ir(t.type))
        }
        else -> throw error("Cannot take address of $t")
    }

    private fun emitAsm(e: AsmExpr): IrValue {
        val hasConstraints = e.constraints != null
        val escapedTemplate = escapeAsmTemplate(e.template, hasConstraints)
        val constraints = e.constraints?.let { escapeAsmString(it) } ?: "~{a},~{x},~{y},~{flags},~{memory}"
        val args = e.args.map { emit(it) }
        val operands = args.joinToString(", ") { "${it.type.llvmName()} ${it.name}" }
        val retType = TypeMapper.irReturn(e.type)
        return b.instr(
            retType,
            "call ${retType.llvmName()} asm sideeffect \"$escapedTemplate\", \"$constraints\"($operands)",
        )
    }

    private fun escapeAsmTemplate(raw: String, preserveOperandPlaceholders: Boolean): String {
        val sb = StringBuilder(raw.length + 8)
        var i = 0
        while (i < raw.length) {
            when (val c = raw[i]) {
                '\n' -> sb.append("\\0A")
                '\r' -> Unit
                '\t' -> sb.append("\\09")
                '"' -> sb.append("\\22")
                '\\' -> sb.append("\\5C")
                '$' -> {
                    val next = raw.getOrNull(i + 1)
                    if (preserveOperandPlaceholders && next == '$') {
                        sb.append("$$")
                        i += 2
                        continue
                    } else if (preserveOperandPlaceholders && next == '{') {
                        sb.append('$')
                    } else if (
                        preserveOperandPlaceholders &&
                        next != null &&
                        next in '0'..'9' &&
                        raw.getOrNull(i + 2)?.let { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } != true
                    ) {
                        sb.append('$')
                    } else {
                        sb.append("$$")
                    }
                }
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    private fun escapeAsmString(raw: String): String = buildString {
        for (c in raw) when (c) {
            '\n' -> append("\\0A")
            '\r' -> Unit
            '\t' -> append("\\09")
            '"' -> append("\\22")
            '\\' -> append("\\5C")
            else -> append(c)
        }
    }

    /**
     * The explicit conversion.
     *
     * Integer to integer: same width is a reinterpretation (no code), widening
     * is `sext` for a signed source and `zext` for an unsigned one, narrowing
     * is `trunc` (the low bits, no range check).
     *
     * Integer to float: `sitofp`/`uitofp`, IEEE-754 round-to-nearest-even.
     *
     * Float to integer: truncate toward zero, map NaN to zero, and saturate
     * out-of-range values to the target bound (Kotlin `Float.toInt()`-style
     * saturation, applied directly to the target type). The value is clamped
     * in float before `fptosi`/`fptoui`, because an out-of-range conversion
     * is poison.
     */
    private fun emitConvert(e: Convert): IrValue {
        val v = emit(e.value)
        val vty = v.type
        val tty = TypeMapper.ir(e.to)
        if (vty == IrType.Float) {
            return if (tty == IrType.Float) v else emitFloatToInt(v, e.to, tty)
        }
        if (tty == IrType.Float) {
            val op = if (isUnsigned(e.value.type)) "uitofp" else "sitofp"
            return b.instr(tty, "$op ${vty.llvmName()} ${v.name} to float")
        }
        val srcBits = irBitWidth(vty)
        val dstBits = irBitWidth(tty)
        return when {
            srcBits == dstBits -> v
            dstBits > srcBits ->
                b.instr(tty, "${if (isUnsigned(e.value.type)) "zext" else "sext"} ${vty.llvmName()} ${v.name} to ${tty.llvmName()}")
            else -> b.instr(tty, "trunc ${vty.llvmName()} ${v.name} to ${tty.llvmName()}")
        }
    }

    /**
     * Float to integer. Clamp NaN and the range in float, convert to i32,
     * restore the exact 32-bit maximum the float clamp cannot represent, then
     * narrow.
     */
    private fun emitFloatToInt(v: IrValue, target: WolinType, tty: IrType): IrValue {
        val bits = irBitWidth(tty)
        val signed = !isUnsigned(target)
        val firstOut = when {
            signed -> when (bits) {
                8 -> 128f
                16 -> 32768f
                else -> 2147483648f
            }
            else -> when (bits) {
                8 -> 256f
                16 -> 65536f
                else -> 4294967296f
            }
        }
        // The largest float the target can represent. For 8/16-bit targets it
        // is the exact maximum; for 32-bit targets it is one step below
        // `firstOut`, and the exact maximum is selected after conversion.
        val maxFloat = when (bits) {
            8 -> if (signed) 127f else 255f
            16 -> if (signed) 32767f else 65535f
            else -> if (signed) 2147483520f else 4294967040f
        }
        val minFloat = if (signed) -firstOut else 0f
        val maxInt = when (bits) {
            8 -> if (signed) 127 else 255
            16 -> if (signed) 32767 else 65535
            else -> if (signed) 2147483647 else -1
        }
        val minConst = floatConst(minFloat)
        val outConst = floatConst(firstOut)
        val maxConst = floatConst(maxFloat)
        val zero = floatConst(0f)
        val lo = b.instr(IrType.I1, "fcmp olt float ${v.name}, ${minConst.name}")
        val hi = b.instr(IrType.I1, "fcmp oge float ${v.name}, ${outConst.name}")
        val nan = b.instr(IrType.I1, "fcmp uno float ${v.name}, ${v.name}")
        var clamped = b.instr(IrType.Float, "select i1 ${lo.name}, float ${minConst.name}, float ${v.name}")
        clamped = b.instr(IrType.Float, "select i1 ${hi.name}, float ${maxConst.name}, float ${clamped.name}")
        clamped = b.instr(IrType.Float, "select i1 ${nan.name}, float ${zero.name}, float ${clamped.name}")
        val op = if (signed) "fptosi" else "fptoui"
        var converted = b.instr(IrType.I32, "$op float ${clamped.name} to i32")
        if (bits == 32) {
            converted = b.instr(IrType.I32, "select i1 ${hi.name}, i32 $maxInt, i32 ${converted.name}")
        }
        return if (bits == 32) converted else b.instr(tty, "trunc i32 ${converted.name} to ${tty.llvmName()}")
    }

    private fun floatConst(value: Float): IrValue = floatValue(value.toString())

    private fun irBitWidth(ty: IrType): Int = when (ty) {
        IrType.I8 -> 8
        IrType.I16 -> 16
        IrType.I32 -> 32
        else -> 8
    }

    // ---- literals ---------------------------------------------------------

    private fun emitRealLit(e: RealLit): IrValue = floatValue(e.value.toString())

    /**
     * The value of a float constant.
     *
     * The LLVM IR has no float literal in an instruction, so the value
     * lives in a private global that the use site loads. One global per
     * distinct spelling.
     */
    private fun floatValue(spelling: String): IrValue {
        val name = floatConsts[spelling] ?: run {
            val global = "@floatConst_${floatConsts.size}"
            floatConsts[spelling] = global
            constants += "$global = private global float $spelling"
            global
        }
        return b.instr(IrType.Float, "load float, ptr $name")
    }

    /**
     * The IR value of a compile-time constant, inlined at the use site.
     *
     * An integer or a boolean is spelled inline in the instruction that
     * uses it; a float needs a private global, because the IR has no
     * float literal.
     */
    private fun constValue(value: ConstValue, type: WolinType): IrValue = when (value) {
        is ConstValue.IntValue -> IrValue(value.spelling, TypeMapper.ir(value.type))
        is ConstValue.BoolValue -> IrValue(value.spelling, IrType.I1)
        is ConstValue.FloatValue -> floatValue(value.spelling)
        else -> throw error("A constant of type $type has no value")
    }

    private fun emitStringLit(e: StringLit): IrValue = stringPtr(e.bytes)

    /** The pointer to a module-level NUL-terminated constant for [bytes]. */
    private fun stringPtr(bytes: ByteArray): IrValue {
        val n = bytes.size
        val key = bytes.contentToString()
        val name = stringConsts[key] ?: run {
            val global = "@str_${stringConsts.size}"
            stringConsts[key] = global
            val chars = bytes.joinToString("") { llvmEscapeByte(it.toInt() and 0xFF) }
            constants += "$global = private unnamed_addr constant [${n + 1} x i8] c\"$chars\\00\""
            global
        }
        return b.instr(
            IrType.Ptr,
            "getelementptr inbounds [${n + 1} x i8], ptr $name, i32 0, i32 0"
        )
    }

    // ---- string interpolation ---------------------------------------------

    /**
     * A template writes literal runs and rendered values into its own static
     * 256-byte buffer and returns that buffer. The buffer is never freed: a
     * later evaluation of the same site overwrites it.
     */
    private fun emitStringTemplate(e: StringTemplate): IrValue {
        val buf = interpolationBuffer(e)
        var pos = IrValue("0", IrType.I16)

        for (part in e.parts) when (part) {
            is Ast.StringTemplate.Literal -> {
                if (part.bytes.isEmpty()) continue
                pos = appendInterp(
                    "__wolin_interp_append_string",
                    "declare i16 @__wolin_interp_append_string(ptr, i16, ptr)",
                    listOf(buf, pos, stringPtr(part.bytes)),
                )
            }
            is Ast.StringTemplate.Value -> {
                val value = emit(part.expr)
                when (part.expr.type.kind) {
                    TypeKind.UBYTE -> pos = appendInterp(
                        "__wolin_interp_append_ubyte",
                        "declare i16 @__wolin_interp_append_ubyte(ptr, i16, i8)",
                        listOf(buf, pos, value),
                    )
                    TypeKind.BYTE -> pos = appendInterp(
                        "__wolin_interp_append_byte",
                        "declare i16 @__wolin_interp_append_byte(ptr, i16, i8)",
                        listOf(buf, pos, value),
                    )
                    TypeKind.UWORD -> pos = appendInterp(
                        "__wolin_interp_append_uword",
                        "declare i16 @__wolin_interp_append_uword(ptr, i16, i16)",
                        listOf(buf, pos, value),
                    )
                    TypeKind.WORD -> pos = appendInterp(
                        "__wolin_interp_append_word",
                        "declare i16 @__wolin_interp_append_word(ptr, i16, i16)",
                        listOf(buf, pos, value),
                    )
                    TypeKind.UDWORD -> pos = appendInterp(
                        "__wolin_interp_append_udword",
                        "declare i16 @__wolin_interp_append_udword(ptr, i16, i32)",
                        listOf(buf, pos, value),
                    )
                    TypeKind.DWORD -> pos = appendInterp(
                        "__wolin_interp_append_dword",
                        "declare i16 @__wolin_interp_append_dword(ptr, i16, i32)",
                        listOf(buf, pos, value),
                    )
                    TypeKind.BOOL -> pos = if (e.ascii) {
                        val tPtr = stringPtr("true".toByteArray(Charsets.US_ASCII))
                        val fPtr = stringPtr("false".toByteArray(Charsets.US_ASCII))
                        val sel = b.instr(IrType.Ptr, "select i1 ${value.name}, ptr ${tPtr.name}, ptr ${fPtr.name}")
                        appendInterp(
                            "__wolin_interp_append_string",
                            "declare i16 @__wolin_interp_append_string(ptr, i16, ptr)",
                            listOf(buf, pos, sel),
                        )
                    } else {
                        appendInterp(
                            "__wolin_interp_append_bool",
                            "declare i16 @__wolin_interp_append_bool(ptr, i16, i1)",
                            listOf(buf, pos, value),
                        )
                    }
                    TypeKind.STRING, TypeKind.ARRAY -> pos = appendInterp(
                        "__wolin_interp_append_string",
                        "declare i16 @__wolin_interp_append_string(ptr, i16, ptr)",
                        listOf(buf, pos, value),
                    )
                    TypeKind.FLOAT -> {
                        usesFloatInterpolation = true
                        pos = appendInterp(
                            "__wolin_interp_append_float",
                            "declare i16 @__wolin_interp_append_float(ptr, i16, float)",
                            listOf(buf, pos, value),
                        )
                    }
                    else -> error("checker allowed ${part.expr.type} in a template")
                }
            }
        }

        val end = b.instr(
            IrType.Ptr,
            "getelementptr i8, ptr ${buf.name}, i16 ${pos.name}",
        )
        b.instr(IrType.Void, "store i8 0, ptr ${end.name}")
        return buf
    }

    private fun interpolationBuffer(e: StringTemplate): IrValue {
        if (stackInterp) {
            val slot = b.entryAlloca(IrType.Array(IrType.I8, 256))
            return b.instr(
                IrType.Ptr,
                "getelementptr inbounds [256 x i8], ptr ${slot.name}, i32 0, i32 0",
            )
        }
        val global = interpBuffers.getOrPut(e) {
            val name = "@__wolin_interp_${nextInterp++}"
            constants += "$name = private global [256 x i8] zeroinitializer"
            name
        }
        return b.instr(
            IrType.Ptr,
            "getelementptr inbounds [256 x i8], ptr $global, i32 0, i32 0",
        )
    }

    private fun appendInterp(
        helper: String,
        declaration: String,
        args: List<IrValue>,
    ): IrValue {
        usedInterpHelpers += helper
        helperDeclarations += declaration
        return b.call(IrType.I16, helper, args)
    }

    // ---- variables --------------------------------------------------------

    private fun resolveVarStorageOrNull(ref: VarRef): VarStorage? {
        val sym = (resolved[ref] as? Symbol.DataSymbol)
        val activePrefix = stmt.activeModulePrefix()
        val effectivePrefix = sym?.prefix?.ifEmpty { activePrefix } ?: ""
        if (sym != null && sym.lambdaDepth == 0 && effectivePrefix.isNotEmpty() && effectivePrefix != prefix) {
            return when (val loc = sym.location) {
                is pl.qus.wolin.ast.FixedAddress -> VarStorage.Fixed(loc.address)
                is pl.qus.wolin.ast.FixedArray -> VarStorage.Fixed(loc.address)
                is pl.qus.wolin.ast.CpuRegister -> VarStorage.CpuFlag(loc.name)
                else -> VarStorage.Global("$effectivePrefix.${ref.name}", sym.isVolatile)
            }
        }
        return stmt.vars.lookup(ref.name)
    }

    private fun resolveVarStorage(ref: VarRef): VarStorage =
        resolveVarStorageOrNull(ref) ?: throw error("Unresolved variable ${ref.name}")

    private fun emitVarRef(e: VarRef): IrValue {
        if (e.type.kind == TypeKind.STRUCT) {
            throw error("A struct value is not first class")
        }
        (resolved[e] as? Symbol.FunSymbol)?.let { symbol ->
            if (e.type.kind == TypeKind.FUNCTION) {
                val cell = stmt.traitCellFor(e)
                    ?: error("No closure cell for function reference ${e.name}")
                storeClosureCell(cell, e.type, e)
                return cell
            }
            // A function name used as a `uword` value is its raw 16-bit address.
            val target = Mangler.functionSymbol(symbol.prefix.ifEmpty { stmt.activeModulePrefix() }, symbol.decl)
            return b.instr(IrType.I16, "ptrtoint i8* @\"$target\" to i16")
        }
        (resolved[e] as? Symbol.DataSymbol)?.enumValue?.let { value ->
            return IrValue(ConstValue.IntValue(value, e.type).spelling, TypeMapper.ir(e.type))
        }
        // A scalar `const` is a compile-time alias for a literal: the value is
        // inlined here, and the declaration has no storage to load from.
        // A `const` array has `.rodata` storage and resolves to its pointer below.
        if (e.type.kind != TypeKind.ARRAY) {
            (resolved[e] as? Symbol.DataSymbol)?.constValue?.let { value ->
                return constValue(value, e.type)
            }
        }
        val ty = TypeMapper.ir(e.type)
        val addressed = e.type.kind == TypeKind.ARRAY || e.type.kind == TypeKind.STRING ||
            e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION
        val storage = resolveVarStorage(e)
        return when (val s = storage) {
            is VarStorage.Param -> s.value
            is VarStorage.Global -> when {
                // A string variable's slot holds the pointer; its value is
                // the pointed-to bytes, not the slot.
                e.type.kind == TypeKind.STRING -> loadVar(s, IrType.Ptr)
                addressed -> IrValue("@${s.name}", IrType.Ptr)
                else -> loadVar(s, ty)
            }
            is VarStorage.Local -> when {
                e.type.kind == TypeKind.STRING || e.type.isSlice -> loadVar(s, IrType.Ptr)
                addressed -> s.ptr
                else -> loadVar(s, ty)
            }
            is VarStorage.Owned -> loadVar(s, ty)
            is VarStorage.Dynamic -> when {
                e.type.kind == TypeKind.STRING -> loadVar(s, IrType.Ptr)
                addressed -> s.ptr
                else -> loadVar(s, ty)
            }
            is VarStorage.Fixed -> when {
                // A fixed-address array is the data address itself; a string
                // is a pointer variable at the address, so its read loads
                // the pointer exactly like a global or local string.
                e.type.kind == TypeKind.ARRAY || e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION ->
                    fixedPtr(s.address, IrType.I8)
                else -> loadVar(s, ty)
            }
            is VarStorage.CpuFlag -> CpuAccessors.flagRead(b, s.reg)
            is VarStorage.HeapBox -> if (addressed) heapBoxValuePtr(s.boxSlot) else loadVar(s, ty)
        }
    }

    /**
     * Copies [e] into an owned Rc slot. Lvalue sources retain; a call result
     * already carries its +1 reference and is transferred unchanged.
     */
    internal fun emitRcAcquire(e: Expr): IrValue {
        if (e is NullLit) return IrValue("null", IrType.Ptr)
        if (e is Call) return emit(e)
        if (e !is VarRef && e !is MemberAccess && e !is ArrayAccess) {
            error("Rc source must be a call or a variable")
        }
        val cleanup = rcCleanupFor(e) ?: error("Rc value has no retain cleanup")
        val handle = emit(e)
        return rcRetain(cleanup, handle)
    }

    private fun rcCleanupFor(e: Expr): OwnCleanup? = when (e) {
        is VarRef -> {
            val storage = resolveVarStorageOrNull(e) as? VarStorage.Owned
            storage?.cleanup ?: (resolved[e] as? Symbol.DataSymbol)?.ownCleanup
        }
        is MemberAccess -> memberField(e).ownCleanup
        is ArrayAccess -> ownerArrayCleanup(e.array)
        else -> null
    }

    private fun rcRetain(cleanup: OwnCleanup, handle: IrValue): IrValue {
        val retainSymbol = cleanup.retainSymbol ?: error("Rc cleanup has no retain symbol")
        stmt.dropRcRetainSymbols += retainSymbol
        val handle16 = b.instr(IrType.I16, "ptrtoint ptr ${handle.name} to i16")
        val retained = b.instr(IrType.I16, "call i16 @\"$retainSymbol\"(i16 ${handle16.name})")
        return b.instr(IrType.Ptr, "inttoptr i16 ${retained.name} to ptr")
    }

    private fun rcPayloadPtr(handle: IrValue): IrValue =
        b.instr(IrType.Ptr, "getelementptr i8, ptr ${handle.name}, i16 2")

    /** Moves [e] out of an owner lvalue: loads the handle and zeroes the source. */
    fun emitMove(e: Expr): IrValue {
        if (e.type.isOwnerType) {
            val handleTy = TypeMapper.ir(e.type)
            val zero = if (handleTy == IrType.I32) IrValue("0", IrType.I32) else IrValue("null", IrType.Ptr)
            when (e) {
                is VarRef -> {
                    val storage = resolveVarStorage(e)
                    if (storage is VarStorage.Owned) {
                        val handle = loadVar(storage, handleTy)
                        storeVar(storage, zero, handleTy)
                        return handle
                    }
                }
                is MemberAccess -> {
                    val reu = reuOwnerInfo(e.receiver)
                    if (reu != null) {
                        return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                            val p = memberAddressWithRoot(e, reu.root, ptr)
                            val handle = b.instr(handleTy, "load ${handleTy.llvmName()}, ptr ${p.name}")
                            b.instr(IrType.Void, "store ${handleTy.llvmName()} ${zero.name}, ptr ${p.name}")
                            handle
                        }
                    }
                    val p = memberAddress(e)
                    val handle = b.instr(handleTy, "load ${handleTy.llvmName()}, ptr ${p.name}")
                    b.instr(IrType.Void, "store ${handleTy.llvmName()} ${zero.name}, ptr ${p.name}")
                    return handle
                }
                is ArrayAccess -> {
                    val reu = reuOwnerInfo(e.array)
                    if (reu != null) {
                        val idx = promoteIndex(emit(e.index), e.index.type)
                        return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                            val p = arrayElementPtrWithRoot(e.array, idx, e.type, reu.root, ptr)
                            val handle = b.instr(handleTy, "load ${handleTy.llvmName()}, ptr ${p.name}")
                            b.instr(IrType.Void, "store ${handleTy.llvmName()} ${zero.name}, ptr ${p.name}")
                            handle
                        }
                    }
                    val p = arrayElementPtr(e.array, e.index, handleTy)
                    val handle = b.instr(handleTy, "load ${handleTy.llvmName()}, ptr ${p.name}")
                    b.instr(IrType.Void, "store ${handleTy.llvmName()} ${zero.name}, ptr ${p.name}")
                    return handle
                }
                else -> Unit
            }
        }
        return emit(e)
    }

    private fun heapBoxValuePtr(boxSlot: IrValue): IrValue {
        val boxPtr = b.instr(IrType.Ptr, "load ptr, ptr ${boxSlot.name}")
        return b.instr(IrType.Ptr, "getelementptr i8, ptr ${boxPtr.name}, i16 1")
    }

    private fun loadVar(s: VarStorage, ty: IrType): IrValue = when (s) {
        is VarStorage.Param -> s.value
        is VarStorage.Global -> {
            val vol = if (s.isVolatile) "volatile " else ""
            b.instr(ty, "load $vol${ty.llvmName()}, ptr @${s.name}")
        }
        is VarStorage.Local -> {
            val vol = if (s.isVolatile) "volatile " else ""
            b.instr(ty, "load $vol${ty.llvmName()}, ptr ${s.ptr.name}")
        }
        is VarStorage.Owned -> {
            val vol = if (s.isVolatile) "volatile " else ""
            b.instr(ty, "load $vol${ty.llvmName()}, ptr ${s.slot.name}")
        }
        // A hardware register can change between reads; the raster wait
        // loop depends on seeing every new value.
        is VarStorage.Fixed -> b.instr(ty, "load volatile ${ty.llvmName()}, ptr ${fixedPtr(s.address, ty).name}")
        is VarStorage.Dynamic -> b.instr(ty, "load volatile ${ty.llvmName()}, ptr ${s.ptr.name}")
        is VarStorage.CpuFlag -> CpuAccessors.flagRead(b, s.reg)
        is VarStorage.HeapBox -> b.instr(ty, "load ${ty.llvmName()}, ptr ${heapBoxValuePtr(s.boxSlot).name}")
    }

    private fun storeVar(s: VarStorage, v: IrValue, ty: IrType) {
        when (s) {
            is VarStorage.Param -> throw error("Cannot assign to a parameter")
            is VarStorage.Global -> {
                val vol = if (s.isVolatile) "volatile " else ""
                b.instr(IrType.Void, "store $vol${ty.llvmName()} ${v.name}, ptr @${s.name}")
            }
            is VarStorage.Local -> {
                val vol = if (s.isVolatile) "volatile " else ""
                b.instr(IrType.Void, "store $vol${ty.llvmName()} ${v.name}, ptr ${s.ptr.name}")
            }
            is VarStorage.Owned -> {
                val vol = if (s.isVolatile) "volatile " else ""
                b.instr(IrType.Void, "store $vol${ty.llvmName()} ${v.name}, ptr ${s.slot.name}")
            }
            // A plain store to a hardware register would be optimised away.
            is VarStorage.Fixed ->
                b.instr(IrType.Void, "store volatile ${ty.llvmName()} ${v.name}, ptr ${fixedPtr(s.address, ty).name}")
            is VarStorage.Dynamic ->
                b.instr(IrType.Void, "store volatile ${ty.llvmName()} ${v.name}, ptr ${s.ptr.name}")
            is VarStorage.CpuFlag -> CpuAccessors.writeFlag(b, s.reg, v)
            is VarStorage.HeapBox ->
                b.instr(IrType.Void, "store ${ty.llvmName()} ${v.name}, ptr ${heapBoxValuePtr(s.boxSlot).name}")
        }
    }

    /** The `inttoptr` of a fixed address, spelled the way the backend folds it. */
    private fun fixedPtr(address: Int, element: IrType): IrValue {
        val ptrTy = when (element) {
            IrType.I32 -> "i32*"
            IrType.I16 -> "i16*"
            IrType.Float -> "float*"
            IrType.I1 -> "i1*"
            else -> "i8*"
        }
        return b.instr(IrType.Ptr, "inttoptr i64 $address to $ptrTy")
    }

    // ---- unary ------------------------------------------------------------

    private fun emitUnary(e: UnaryOp): IrValue = when (e.op) {
        "-" -> {
            val v = emit(e.operand)
            if (v.type == IrType.Float) {
                b.instr(v.type, "fneg float ${v.name}")
            } else {
                b.instr(v.type, "sub ${v.type.llvmName()} 0, ${v.name}")
            }
        }
        "+" -> emit(e.operand)
        "!" -> {
            val v = emit(e.operand)
            b.instr(IrType.I1, "xor i1 ${v.name}, true")
        }
        "~" -> {
            val v = emit(e.operand)
            b.instr(v.type, "xor ${v.type.llvmName()} ${v.name}, -1")
        }
        "++", "--" -> emitIncDec(e, if (e.op == "++") 1L else -1L)
        else -> throw error("Unknown operator ${e.op}")
    }

    private fun emitRotate(e: RotateExpr): IrValue {
        val v = emit(e.value)
        val ty = v.type
        val tyName = ty.llvmName()
        val width = irBitWidth(ty)
        val intrinsic = if (e.left) "fshl" else "fshr"
        val fnName = "llvm.$intrinsic.$tyName"
        helperDeclarations += "declare $tyName @$fnName($tyName, $tyName, $tyName)"
        val cnt = if (e.count == null) {
            IrValue("1", ty)
        } else {
            val raw = emit(e.count)
            val sized = when {
                raw.type == ty -> raw
                irBitWidth(raw.type) > width ->
                    b.instr(ty, "trunc ${raw.type.llvmName()} ${raw.name} to $tyName")
                else ->
                    b.instr(ty, "zext ${raw.type.llvmName()} ${raw.name} to $tyName")
            }
            val constVal = sized.name.toLongOrNull()
            if (constVal != null && constVal in 0 until width) {
                sized
            } else {
                b.instr(ty, "and $tyName ${sized.name}, ${width - 1}")
            }
        }
        return b.call(ty, "@$fnName", listOf(v, v, cnt))
    }

    private fun emitJoinWords(e: JoinWordsExpr): IrValue {
        val hi = emit(e.hi)
        val lo = emit(e.lo)
        val dstTy = TypeMapper.ir(e.targetType)
        val dstName = dstTy.llvmName()
        val shift = irBitWidth(hi.type)
        val hiExt = b.instr(dstTy, "zext ${hi.type.llvmName()} ${hi.name} to $dstName")
        val hiShifted = b.instr(dstTy, "shl $dstName ${hiExt.name}, $shift")
        val loExt = b.instr(dstTy, "zext ${lo.type.llvmName()} ${lo.name} to $dstName")
        return b.instr(dstTy, "or $dstName ${hiShifted.name}, ${loExt.name}")
    }

    /**
     * `++`/`--`. Postfix (the default) is the read-modify-write with the old
     * value as the result: the loaded value is returned, the updated one is
     * stored. Prefix stores the updated value and returns it. A non-variable
     * operand has no storage: postfix returns it as is, prefix the update.
     */
    private fun emitIncDec(e: UnaryOp, delta: Long): IrValue {
        val ty = TypeMapper.ir(e.type)
        val op = if (delta > 0) "add" else "sub"
        val operand = e.operand
        if (operand is VarRef) {
            val s = resolveVarStorage(operand)
            require(s !is VarStorage.Param) { "Cannot increment a parameter ${operand.name}" }
            val t = loadVar(s, ty)
            val r = b.instr(ty, "$op ${ty.llvmName()} ${t.name}, ${abs(delta)}")
            storeVar(s, r, ty)
            return if (e.prefix) r else t
        }
        if (operand is MemberAccess) {
            val field = memberField(operand)
            val reu = reuOwnerInfo(operand.receiver)
            if (reu != null) {
                return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                    val p = addressWithRoot(operand, reu.root, ptr)
                    emitRmwPointer(p, TypeMapper.ir(field.type), op, delta, isVolatileStorage(operand), e.prefix)
                }
            }
            return emitRmwPointer(
                memberAddress(operand),
                TypeMapper.ir(field.type),
                op,
                delta,
                isVolatileStorage(operand),
                e.prefix,
            )
        }
        if (operand is ArrayAccess) {
            val ety = TypeMapper.ir(operand.type)
            val reu = reuOwnerInfo(operand.array)
            if (reu != null) {
                val idx = promoteIndex(emit(operand.index), operand.index.type)
                return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                    val p = arrayElementPtrWithRoot(operand.array, idx, operand.type, reu.root, ptr)
                    emitRmwPointer(p, ety, op, delta, isVolatileStorage(operand.array), e.prefix)
                }
            }
            val p = arrayElementPtr(operand.array, operand.index, ety)
            return emitRmwPointer(p, ety, op, delta, isVolatileStorage(operand.array), e.prefix)
        }
        val v = emit(operand)
        return if (e.prefix) b.instr(ty, "$op ${ty.llvmName()} ${v.name}, ${abs(delta)}") else v
    }

    private fun emitRmwPointer(
        ptr: IrValue,
        ty: IrType,
        op: String,
        delta: Long,
        volatile: Boolean,
        prefix: Boolean,
    ): IrValue {
        val vol = if (volatile) "volatile " else ""
        val t = b.instr(ty, "load $vol${ty.llvmName()}, ptr ${ptr.name}")
        val r = b.instr(ty, "$op ${ty.llvmName()} ${t.name}, ${abs(delta)}")
        b.instr(IrType.Void, "store $vol${ty.llvmName()} ${r.name}, ptr ${ptr.name}")
        return if (prefix) r else t
    }

    // ---- binary -----------------------------------------------------------

    private fun emitBinary(e: BinaryOp): IrValue {
        if (e.op == "&&" || e.op == "||") return emitShortCircuit(e)
        if (e.op == "==" || e.op == "!=") {
            val ownerExpr = when {
                e.left is NullLit && e.right.type.isManagedType -> e.right
                e.right is NullLit && e.left.type.isManagedType -> e.left
                else -> null
            }
            if (ownerExpr != null) {
                val handle = emit(ownerExpr)
                val pred = if (e.op == "==") "eq" else "ne"
                if (ownerExpr.type.kind == TypeKind.REU_OWN) {
                    return b.instr(IrType.I1, "icmp $pred i32 ${handle.name}, 0")
                }
                val h16 = b.instr(IrType.I16, "ptrtoint ptr ${handle.name} to i16")
                return b.instr(IrType.I1, "icmp $pred i16 ${h16.name}, 0")
            }
        }
        val l = emit(e.left)
        val r = emit(e.right)
        return when (e.op) {
            "==" -> compare("eq", l, r, e.left.type)
            "!=" -> compare("ne", l, r, e.left.type)
            "<" -> compare("lt", l, r, e.left.type)
            "<=" -> compare("le", l, r, e.left.type)
            ">" -> compare("gt", l, r, e.left.type)
            ">=" -> compare("ge", l, r, e.left.type)
            "&" -> bitwise("and", l, r, e.left.type)
            "|" -> bitwise("or", l, r, e.left.type)
            "xor" -> bitwise("xor", l, r, e.left.type)
            "shl", "shr", "ushr" -> {
                val ty = TypeMapper.ir(e.left.type)
                // The backend does not mask the count, so the emitter does:
                // a count of 8 on an i8 would otherwise be `poison`.
                val width = irBitWidth(ty)
                val count = b.instr(ty, "and ${ty.llvmName()} ${r.name}, ${width - 1}")
                val name = when (e.op) {
                    "shl" -> "shl"
                    "ushr" -> "lshr"
                    else -> if (isUnsigned(e.left.type)) "lshr" else "ashr"
                }
                b.instr(ty, "$name ${ty.llvmName()} ${l.name}, ${count.name}")
            }
            else -> {
                val ty = TypeMapper.ir(e.left.type)
                val name = when (e.op) {
                    "+" -> if (ty == IrType.Float) "fadd" else "add"
                    "-" -> if (ty == IrType.Float) "fsub" else "sub"
                    "*" -> if (ty == IrType.Float) "fmul" else "mul"
                    "/" -> when {
                        ty == IrType.Float -> "fdiv"
                        isUnsigned(e.left.type) -> "udiv"
                        else -> "sdiv"
                    }
                    "%" -> when {
                        ty == IrType.Float -> "frem"
                        isUnsigned(e.left.type) -> "urem"
                        else -> "srem"
                    }
                    else -> throw error("Unknown operator ${e.op}")
                }
                b.instr(ty, "$name ${ty.llvmName()} ${l.name}, ${r.name}")
            }
        }
    }

    private fun compare(pred: String, l: IrValue, r: IrValue, operandType: WolinType): IrValue {
        val ty = TypeMapper.ir(operandType)
        return if (ty == IrType.Float) {
            b.instr(IrType.I1, "fcmp o$pred float ${l.name}, ${r.name}")
        } else {
            val p = when (pred) {
                "eq", "ne" -> pred
                else -> (if (isUnsigned(operandType)) "u" else "s") + pred
            }
            b.instr(IrType.I1, "icmp $p ${ty.llvmName()} ${l.name}, ${r.name}")
        }
    }

    private fun bitwise(name: String, l: IrValue, r: IrValue, operandType: WolinType): IrValue {
        val ty = TypeMapper.ir(operandType)
        return b.instr(ty, "$name ${ty.llvmName()} ${l.name}, ${r.name}")
    }

    private fun isUnsigned(t: WolinType): Boolean =
        t.kind == TypeKind.UBYTE || t.kind == TypeKind.UWORD || t.kind == TypeKind.UDWORD

    /**
     * Short-circuit `&&`/`||`: the left operand is tested, the right one is
     * evaluated only on the non-deciding side, and the result is an `i1` phi
     * at the merge — `true`/`false` from the short-circuit side, the right
     * operand from the evaluated side.
     */
    private fun emitShortCircuit(e: BinaryOp): IrValue {
        val c = emit(e.left)
        val trueL = stmt.reserveLabel("short.true")
        val falseL = stmt.reserveLabel("short.false")
        val endL = stmt.reserveLabel("short.end")
        stmt.conditionalBranch(c, trueL, falseL)
        val shortSide = if (e.op == "&&") falseL else trueL
        val evalSide = if (e.op == "&&") trueL else falseL
        stmt.openReserved(shortSide)
        stmt.unconditionalBranch(endL)
        stmt.openReserved(evalSide)
        val r = emit(e.right)
        // `e.right` may contain control flow (nested `&&`/`||`, `if`, `when`),
        // so the phi must name the block that actually branches to `endL`.
        val evalBlock = b.block()
        stmt.unconditionalBranch(endL)
        stmt.openReserved(endL)
        val shortValue = if (e.op == "&&") "false" else "true"
        return b.phi(IrType.I1, listOf(IrValue(shortValue, IrType.I1) to shortSide, r to evalBlock))
    }

    // ---- assignment -------------------------------------------------------

    private fun emitAssign(a: Assign): IrValue {
        return when (val target = a.target) {
            is VarRef -> {
                if (a.type.kind == TypeKind.TRAIT || a.type.kind == TypeKind.FUNCTION) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val storage = resolveVarStorage(target)
                    require(storage !is VarStorage.Param) {
                        "Cannot assign to parameter ${target.name}"
                    }
                    val cell = emit(target)
                    if (a.type.kind == TypeKind.FUNCTION) {
                        storeClosureCell(cell, a.type, a.value)
                    } else {
                        storeTraitRef(cell, a.type, a.value)
                    }
                    return cell
                }
                if (a.type.kind == TypeKind.STRUCT) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val dstPtr = structBase(target)
                    emitValueStructInto(a.value, dstPtr, structOf(a.type))
                    return dstPtr
                }
                val s = resolveVarStorage(target)
                require(s !is VarStorage.Param) { "Cannot assign to parameter ${target.name}" }
                if (a.type.isOwnerType) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val slot = (s as? VarStorage.Owned)?.slot
                        ?: error("Owner ${target.name} has no handle slot")
                    // The RHS is evaluated before the old object is dropped,
                    // so an RHS that reads the old object is well-defined.
                    val handle = emitMove(a.value)
                    val cleanup = (resolved[target] as? Symbol.DataSymbol)?.ownCleanup
                        ?: error("Owner ${target.name} has no Drop cleanup")
                    stmt.emitDropHandle(slot, cleanup)
                    storeVar(s, handle, TypeMapper.ir(a.type))
                    return handle
                }
                if (a.type.isRcType) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val slot = (s as? VarStorage.Owned)?.slot
                        ?: error("Rc ${target.name} has no handle slot")
                    val handle = emitRcAcquire(a.value)
                    val cleanup = (resolved[target] as? Symbol.DataSymbol)?.ownCleanup
                        ?: error("Rc ${target.name} has no release cleanup")
                    stmt.emitDropHandle(slot, cleanup)
                    storeVar(s, handle, TypeMapper.ir(a.type))
                    return handle
                }
                val ty = TypeMapper.ir(a.type)
                val v = fitTargetWidth(emit(a.value), a)
                if (a.op == "=") {
                    storeVar(s, v, ty)
                    return v
                }
                val t = loadVar(s, ty)
                val r = compoundResult(a, t, v)
                storeVar(s, r, ty)
                r
            }

            is ArrayAccess -> {
                val reu = reuOwnerInfo(target.array)
                if (reu != null) return assignReuArrayAt(target, reu, a)
                if (a.type.kind == TypeKind.OWN) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val p = arrayElementPtr(target.array, target.index, IrType.Ptr)
                    val handle = emitMove(a.value)
                    val cleanup = ownerArrayCleanup(target.array)
                        ?: error("Owner array ${target.array} has no cleanup")
                    stmt.emitDropHandle(p, cleanup)
                    b.instr(IrType.Void, "store ptr ${handle.name}, ptr ${p.name}")
                    return handle
                }
                if (a.type.isRcType) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val p = arrayElementPtr(target.array, target.index, IrType.Ptr)
                    val handle = emitRcAcquire(a.value)
                    val cleanup = ownerArrayCleanup(target.array)
                        ?: error("Rc array ${target.array} has no cleanup")
                    stmt.emitDropHandle(p, cleanup)
                    b.instr(IrType.Void, "store ptr ${handle.name}, ptr ${p.name}")
                    return handle
                }
                if (a.type.kind == TypeKind.TRAIT || a.type.kind == TypeKind.FUNCTION) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val cell = traitElementPtr(target)
                    if (a.type.kind == TypeKind.FUNCTION) {
                        storeClosureCell(cell, a.type, a.value)
                    } else {
                        storeTraitRef(cell, a.type, a.value)
                    }
                    return cell
                }
                if (a.type.kind == TypeKind.STRUCT) {
                    check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
                    val dstPtr = structElementPtr(target)
                    emitValueStructInto(a.value, dstPtr, structOf(a.type))
                    return dstPtr
                }
                val ety = TypeMapper.ir(a.type)
                val p = arrayElementPtr(target.array, target.index, ety)
                val vol = if (isVolatileStorage(target.array)) "volatile " else ""
                val v = fitTargetWidth(emit(a.value), a)
                if (a.op == "=") {
                    b.instr(IrType.Void, "store $vol${ety.llvmName()} ${v.name}, ptr ${p.name}")
                    return v
                }
                val t = b.instr(ety, "load $vol${ety.llvmName()}, ptr ${p.name}")
                val r = compoundResult(a, t, v)
                b.instr(IrType.Void, "store $vol${ety.llvmName()} ${r.name}, ptr ${p.name}")
                r
            }

            is MemberAccess -> {
                val field = memberField(target)
                val reu = reuOwnerInfo(target.receiver)
                if (reu != null) return assignMemberAtReu(target, field, reu, a)
                assignMemberAt(target, field, memberAddress(target), a)
            }

            else -> throw error("Invalid assignment target")
        }
    }

    /**
     * The read-modify-write result of a compound assignment, given the loaded
     * target [t] and the value [v]. `.=` clears the mask's bits: `and` the
     * target with the `NOT` of the mask.
     */
    private fun assignMemberAtReu(
        target: MemberAccess,
        field: GlobalDecl,
        reu: ReuOwnerInfo,
        a: Assign,
    ): IrValue {
        if (a.type.isOwnerType) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            val handleTy = TypeMapper.ir(a.type)
            val handle = emitMove(a.value)
            val cleanup = field.ownCleanup
                ?: error("Owner field ${target.name} has no cleanup")
            return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                val p = addressWithRoot(target, reu.root, ptr)
                stmt.emitDropHandle(p, cleanup)
                b.instr(IrType.Void, "store ${handleTy.llvmName()} ${handle.name}, ptr ${p.name}")
                handle
            }
        }
        if (a.type.isRcType) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            val handle = emitRcAcquire(a.value)
            val cleanup = field.ownCleanup
                ?: error("Rc field ${target.name} has no cleanup")
            return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                val p = addressWithRoot(target, reu.root, ptr)
                stmt.emitDropHandle(p, cleanup)
                b.instr(IrType.Void, "store ptr ${handle.name}, ptr ${p.name}")
                handle
            }
        }
        if (a.type.kind == TypeKind.TRAIT || a.type.kind == TypeKind.FUNCTION) {
            throw error("reuOwn T cannot contain trait or function fields")
        }
        if (a.type.kind == TypeKind.STRUCT) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            val decl = structOf(a.type)
            val srcPtr = emitValueStructPtr(a.value)
            return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                val p = addressWithRoot(target, reu.root, ptr)
                emitValueStructCopy(p, srcPtr, decl.size)
                p
            }
        }
        val ty = TypeMapper.ir(field.type)
        val vol = if (isVolatileStorage(target)) "volatile " else ""
        val v = fitTargetWidth(emit(a.value), a)
        return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
            val p = addressWithRoot(target, reu.root, ptr)
            if (a.op == "=") {
                b.instr(IrType.Void, "store $vol${ty.llvmName()} ${v.name}, ptr ${p.name}")
                v
            } else {
                val t = b.instr(ty, "load $vol${ty.llvmName()}, ptr ${p.name}")
                val r = compoundResult(a, t, v)
                b.instr(IrType.Void, "store $vol${ty.llvmName()} ${r.name}, ptr ${p.name}")
                r
            }
        }
    }

    private fun assignReuArrayAt(target: ArrayAccess, reu: ReuOwnerInfo, a: Assign): IrValue {
        if (a.type.kind == TypeKind.TRAIT || a.type.kind == TypeKind.FUNCTION) {
            throw error("reuOwn T cannot contain trait or function fields")
        }
        if (a.type.kind == TypeKind.STRUCT) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            val decl = structOf(a.type)
            val srcPtr = emitValueStructPtr(a.value)
            return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                val p = addressWithRoot(target, reu.root, ptr)
                emitValueStructCopy(p, srcPtr, decl.size)
                p
            }
        }
        val idx = promoteIndex(emit(target.index), target.index.type)
        if (a.type.kind == TypeKind.OWN) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            val handle = emitMove(a.value)
            val cleanup = ownerArrayCleanup(target.array)
                ?: error("Owner array ${target.array} has no cleanup")
            return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
                val p = arrayElementPtrWithRoot(target.array, idx, a.type, reu.root, ptr)
                stmt.emitDropHandle(p, cleanup)
                b.instr(IrType.Void, "store ptr ${handle.name}, ptr ${p.name}")
                handle
            }
        }
        val ety = TypeMapper.ir(a.type)
        val vol = if (isVolatileStorage(target.array)) "volatile " else ""
        val v = fitTargetWidth(emit(a.value), a)
        return withReuPin(reu.cleanup, true, reu.handle) { ptr ->
            val p = arrayElementPtrWithRoot(target.array, idx, a.type, reu.root, ptr)
            if (a.op == "=") {
                b.instr(IrType.Void, "store $vol${ety.llvmName()} ${v.name}, ptr ${p.name}")
                v
            } else {
                val t = b.instr(ety, "load $vol${ety.llvmName()}, ptr ${p.name}")
                val r = compoundResult(a, t, v)
                b.instr(IrType.Void, "store $vol${ety.llvmName()} ${r.name}, ptr ${p.name}")
                r
            }
        }
    }

    private fun assignMemberAt(target: MemberAccess, field: GlobalDecl, p: IrValue, a: Assign): IrValue {
        if (a.type.isOwnerType) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            val handleTy = TypeMapper.ir(a.type)
            val zero = if (handleTy == IrType.I32) "0" else "null"
            val handle = emitMove(a.value)
            val cleanup = field.ownCleanup
                ?: error("Owner field ${target.name} has no cleanup")
            stmt.emitDropHandle(p, cleanup)
            b.instr(IrType.Void, "store ${handleTy.llvmName()} ${handle.name}, ptr ${p.name}")
            return handle
        }
        if (a.type.isRcType) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            val handle = emitRcAcquire(a.value)
            val cleanup = field.ownCleanup
                ?: error("Rc field ${target.name} has no cleanup")
            stmt.emitDropHandle(p, cleanup)
            b.instr(IrType.Void, "store ptr ${handle.name}, ptr ${p.name}")
            return handle
        }
        // A trait field is a cell: the assignment writes the data
        // pointer and the vtable pointer into it, the same way a
        // trait local and a trait array element are written.
        if (a.type.kind == TypeKind.TRAIT || a.type.kind == TypeKind.FUNCTION) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            if (a.type.kind == TypeKind.FUNCTION) {
                storeClosureCell(p, a.type, a.value)
            } else {
                storeTraitRef(p, a.type, a.value)
            }
            return p
        }
        if (a.type.kind == TypeKind.STRUCT) {
            check(a.op == "=") { "compound assignment is not defined for ${a.type}" }
            emitValueStructInto(a.value, p, structOf(a.type))
            return p
        }
        val ty = TypeMapper.ir(field.type)
        val vol = if (isVolatileStorage(target)) "volatile " else ""
        val v = fitTargetWidth(emit(a.value), a)
        if (a.op == "=") {
            b.instr(IrType.Void, "store $vol${ty.llvmName()} ${v.name}, ptr ${p.name}")
            return v
        }
        val t = b.instr(ty, "load $vol${ty.llvmName()}, ptr ${p.name}")
        val r = compoundResult(a, t, v)
        b.instr(IrType.Void, "store $vol${ty.llvmName()} ${r.name}, ptr ${p.name}")
        return r
    }

    private fun compoundResult(a: Assign, t: IrValue, v: IrValue): IrValue {
        val ty = TypeMapper.ir(a.type)
        return when (a.op) {
            ".=" -> {
                val n = b.instr(ty, "xor ${ty.llvmName()} ${v.name}, ${allBits(ty)}")
                b.instr(ty, "and ${ty.llvmName()} ${t.name}, ${n.name}")
            }
            else -> b.instr(ty, "${assignOp(a)} ${ty.llvmName()} ${t.name}, ${v.name}")
        }
    }

    private fun assignOp(a: Assign): String = when (a.op) {
        "+=" -> "add"
        "-=" -> "sub"
        "*=" -> "mul"
        "/=" -> if (isUnsigned(a.type)) "udiv" else "sdiv"
        "%=" -> if (isUnsigned(a.type)) "urem" else "srem"
        "&=" -> "and"
        "|=", ":=" -> "or"
        else -> throw error("Unknown assignment operator ${a.op}")
    }

    private fun allBits(ty: IrType): String = if (ty == IrType.I16) "65535" else "-1"

    /**
     * A bit-assignment mask may differ from the target's width: a narrower
     * mask is extended (signedly or unsignedly, by its own type), and a wider
     * one is truncated to the target's low bits. Any other assignment is
     * type-checked to the same width, so it never reaches this conversion.
     */
    private fun fitTargetWidth(value: IrValue, a: Assign): IrValue {
        if (!a.value.type.isInteger || !a.type.isInteger) return value
        val vty = TypeMapper.ir(a.value.type)
        val tty = TypeMapper.ir(a.type)
        if (vty == tty) return value
        if (vty == IrType.I16 && tty == IrType.I8) {
            return b.instr(IrType.I8, "trunc i16 ${value.name} to i8")
        }
        val dir = if (isUnsigned(a.value.type)) "zext" else "sext"
        return b.instr(tty, "$dir ${vty.llvmName()} ${value.name} to ${tty.llvmName()}")
    }

    // ---- storage ------------------------------------------------------------

    /** Store [v] to the fixed [address] — the same volatile store fixed-address variables use. */
    fun emitStoreFixed(address: Int, v: IrValue, ty: IrType) {
        storeVar(VarStorage.Fixed(address), v, ty)
    }

    /**
     * Copies [elementSpellings] into volatile fixed memory starting at [address]
     * using a `.rodata` constant pool and counted loop to avoid instruction bloat.
     */
    internal fun emitFixedArrayConstantLoop(
        address: Int,
        ty: IrType,
        elementSpellings: List<String>,
    ) {
        val count = elementSpellings.size
        val tyName = ty.llvmName()
        val sym = "@\"__wolin_arr_init.${nextArrInit++}\""
        val arrayType = "[$count x $tyName]"
        val items = elementSpellings.joinToString(", ") { "$tyName $it" }
        constants += "$sym = private unnamed_addr constant $arrayType [$items]"

        val idxSlot = b.alloca(IrType.I16)
        b.instr(IrType.Void, "store i16 0, ptr ${idxSlot.name}")
        val loopL = b.labelFor("arrinit.loop")
        val bodyL = b.labelFor("arrinit.body")
        val endL = b.labelFor("arrinit.end")
        b.branch(loopL)

        b.addBlockAt(loopL)
        val idx = b.instr(IrType.I16, "load i16, ptr ${idxSlot.name}")
        val cond = b.instr(IrType.I1, "icmp ult i16 ${idx.name}, $count")
        b.condBranch(cond, bodyL, endL)

        b.addBlockAt(bodyL)
        val curIdx = b.instr(IrType.I16, "load i16, ptr ${idxSlot.name}")
        val srcPtr = b.instr(IrType.Ptr, "getelementptr $arrayType, ptr $sym, i16 0, i16 ${curIdx.name}")
        val value = b.instr(ty, "load $tyName, ptr ${srcPtr.name}")
        val dstBase = b.instr(IrType.Ptr, "inttoptr i64 $address to ptr")
        val dstPtr = b.instr(IrType.Ptr, "getelementptr $tyName, ptr ${dstBase.name}, i16 ${curIdx.name}")
        b.instr(IrType.Void, "store volatile $tyName ${value.name}, ptr ${dstPtr.name}")
        val nextIdx = b.instr(IrType.I16, "add i16 ${curIdx.name}, 1")
        b.instr(IrType.Void, "store i16 ${nextIdx.name}, ptr ${idxSlot.name}")
        b.branch(loopL)

        b.addBlockAt(endL)
    }

    // ---- arrays -------------------------------------------------------------

    // ---- structs ------------------------------------------------------------

    /** The base pointer of a struct instance or array element. */
    private fun structBase(expr: Expr): IrValue = when (expr) {
        is VarRef -> {
            when (val storage = resolveVarStorage(expr)) {
                is VarStorage.Global -> IrValue("@${storage.name}", IrType.Ptr)
                is VarStorage.Local -> storage.ptr
                is VarStorage.Owned -> {
                    if (storage.cleanup?.isReu == true) {
                        throw error("reuOwn receiver must be pinned before access")
                    }
                    val handle = loadVar(storage, IrType.Ptr)
                    if (storage.cleanup?.isRc == true) rcPayloadPtr(handle) else handle
                }
                is VarStorage.Fixed -> fixedPtr(storage.address, IrType.I8)
                is VarStorage.Dynamic -> storage.ptr
                is VarStorage.Param -> storage.value
                else -> throw error("Unsupported struct storage for ${expr.name}")
            }
        }
        is ArrayAccess -> if (expr.type.isManagedType) {
            val p = arrayElementPtr(expr.array, expr.index, IrType.Ptr)
            val handle = b.instr(IrType.Ptr, "load ptr, ptr ${p.name}")
            if (expr.type.isRcType) rcPayloadPtr(handle) else handle
        } else {
            structElementPtr(expr)
        }
        is MemberAccess -> if (expr.type.isManagedType) {
            val p = memberAddress(expr)
            val handle = b.instr(IrType.Ptr, "load ptr, ptr ${p.name}")
            if (expr.type.isRcType) rcPayloadPtr(handle) else handle
        } else {
            memberAddress(expr)
        }
        is ThisRef -> stmt.thisValue ?: throw error("this outside an impl method")
        is AsCast -> emitAsCast(expr)
        is Call, is IfExpr, is WhenExpr -> emit(expr)
        else -> throw error("Unsupported struct receiver")
    }

    /** Evaluates a `value struct` expression and copies/initialises its bytes into [dstPtr]. */
    internal fun emitValueStructInto(valueExpr: Expr, dstPtr: IrValue, decl: StructDecl) {
        if (valueExpr is Call && valueExpr.resolvedStructCtor != null) {
            if (structNeedsInitialisation(decl)) {
                emitStructDefaults(dstPtr, decl, volatile = false)
            }
            emitStructCtorInit(valueExpr, dstPtr, decl, volatile = false)
            return
        }
        val srcPtr = emitValueStructPtr(valueExpr)
        emitValueStructCopy(dstPtr, srcPtr, decl.size)
    }

    private fun emitValueStructPtr(valueExpr: Expr): IrValue = when (valueExpr) {
        is Call, is IfExpr, is WhenExpr -> emit(valueExpr)
        else -> structBase(valueExpr)
    }

    /** Alias-safe fixed-size copy (`if (dst != src) llvm.memcpy(dst, src, size, false)`). */
    private fun emitValueStructCopy(dstPtr: IrValue, srcPtr: IrValue, size: Int) {
        helperDeclarations += "declare void @llvm.memcpy.p0.p0.i16(ptr, ptr, i16, i1)"
        val ne = b.instr(IrType.I1, "icmp ne ptr ${dstPtr.name}, ${srcPtr.name}")
        val cpyL = stmt.reserveLabel("vstruct.cpy")
        val doneL = stmt.reserveLabel("vstruct.done")
        stmt.conditionalBranch(ne, cpyL, doneL)
        stmt.openReserved(cpyL)
        b.instr(
            IrType.Void,
            "call void @llvm.memcpy.p0.p0.i16(ptr ${dstPtr.name}, ptr ${srcPtr.name}, i16 $size, i1 false)",
        )
        stmt.unconditionalBranch(doneL)
        stmt.openReserved(doneL)
    }

    /** Loads the vtable pointer from the trait cell containing [value]. */
    private fun traitVtable(value: Expr): Pair<IrValue, IrValue> {
        val cell = traitCell(value)
        val slot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
        val vt = b.instr(IrType.Ptr, "load ptr, ptr ${slot.name}")
        return cell to vt
    }

    private fun emitIsCheck(e: IsCheck): IrValue {
        val sourceTrait = e.value.type.traitName
            ?: error("Trait value has no trait name")
        if (e.targetType.kind == TypeKind.STRUCT) {
            val (_, vt) = traitVtable(e.value)
            val structName = e.targetType.structName
                ?: error("Struct cast target has no name")
            val symbol = vtableFor(structName, sourceTrait)
            val predicate = if (e.negated) "ne" else "eq"
            return b.instr(IrType.I1, "icmp $predicate ptr ${vt.name}, @\"$symbol\"")
        }
        // Same trait and supertraits are statically true for every valid
        // trait value. Evaluate the value once for side effects.
        traitCell(e.value)
        return IrValue(if (e.negated) "false" else "true", IrType.I1)
    }

    private fun emitAsCast(e: AsCast): IrValue {
        val sourceTrait = e.value.type.traitName
            ?: error("Trait value has no trait name")
        return when (e.targetType.kind) {
            TypeKind.STRUCT -> {
                val (cell, vt) = traitVtable(e.value)
                val structName = e.targetType.structName
                    ?: error("Struct cast target has no name")
                val symbol = vtableFor(structName, sourceTrait)
                val ok = b.instr(IrType.I1, "icmp eq ptr ${vt.name}, @\"$symbol\"")
                val okLabel = stmt.reserveLabel("cast.ok")
                val failLabel = stmt.reserveLabel("cast.fail")
                stmt.conditionalBranch(ok, okLabel, failLabel)
                stmt.openReserved(failLabel)
                b.instr(IrType.Void, "call void asm sideeffect \"brk\", \"\"()")
                b.unreachable()
                stmt.openReserved(okLabel)
                b.instr(IrType.Ptr, "load ptr, ptr ${cell.name}")
            }
            TypeKind.TRAIT -> {
                if (e.targetType.traitName == sourceTrait) {
                    traitCell(e.value)
                } else {
                    val cell = stmt.traitCellFor(e)
                        ?: error("No cell for trait cast ${e.value.type} as ${e.targetType}")
                    storeTraitRef(cell, e.targetType, e.value)
                    cell
                }
            }
            else -> error("Unsupported cast target ${e.targetType}")
        }
    }

    /** The address of a struct array element. */
    private fun structElementPtr(a: ArrayAccess): IrValue {
        val owner = structOf(a.type)
        val base = emitArrayBase(a.array)
        val idx = promoteIndex(emit(a.index), a.index.type)
        val element = IrType.Array(IrType.I8, owner.size).llvmName()
        return b.instr(
            IrType.Ptr,
            "getelementptr $element, ptr ${base.name}, i16 ${idx.name}",
        )
    }

    /** The address of a 4-byte trait cell inside a trait array. */
    private fun traitElementPtr(a: ArrayAccess): IrValue {
        val base = emitArrayBase(a.array)
        val idx = promoteIndex(emit(a.index), a.index.type)
        val element = IrType.Array(IrType.I8, 4).llvmName()
        return b.instr(
            IrType.Ptr,
            "getelementptr $element, ptr ${base.name}, i16 ${idx.name}",
        )
    }

    /** The address of a trait value's 4-byte cell. */
    private fun traitCell(expr: Expr): IrValue {
        require(expr.type.kind == TypeKind.TRAIT) { "not a trait value: $expr" }
        return emit(expr)
    }

    /** The vtable symbol for the concrete [structName] as [traitName]. */
    private fun vtableFor(structName: String, traitName: String): String {
        val info = vtables.firstOrNull {
            it.structName == structName && it.traitName == traitName
        } ?: error("No vtable for $structName as $traitName")
        return vtableSymbol(info.prefix, info.structName, info.traitName)
    }

    /** Resolves the vtable pointer for [targetTraitName] from [vt] of [sourceTraitName]. */
    private fun upcastVtable(vt: IrValue, sourceTraitName: String?, targetTraitName: String?): IrValue =
        upcastTraitVtable(b, traits, vt, sourceTraitName, targetTraitName)

    /**
     * Stores a trait reference into [cell]. A struct value contributes its
     * address plus the vtable of `(struct, trait)`; another trait value
     * contributes a copy of its data and (possibly upcast) vtable pointers.
     */
    internal fun storeTraitRef(cell: IrValue, targetType: WolinType, value: Expr) {
        when (value.type.kind) {
            TypeKind.TRAIT -> {
                val src = traitCell(value)
                val data = b.instr(IrType.Ptr, "load ptr, ptr ${src.name}")
                val srcVtSlot = b.instr(
                    IrType.Ptr,
                    "getelementptr i8, ptr ${src.name}, i16 2",
                )
                val rawVt = b.instr(IrType.Ptr, "load ptr, ptr ${srcVtSlot.name}")
                val vt = upcastVtable(rawVt, value.type.traitName, targetType.traitName)
                b.instr(IrType.Void, "store ptr ${data.name}, ptr ${cell.name}")
                val dstVtSlot = b.instr(
                    IrType.Ptr,
                    "getelementptr i8, ptr ${cell.name}, i16 2",
                )
                b.instr(IrType.Void, "store ptr ${vt.name}, ptr ${dstVtSlot.name}")
            }
            TypeKind.STRUCT -> {
                val data = structBase(value)
                val structName = value.type.structName
                    ?: error("Struct value has no name")
                val traitName = targetType.traitName
                    ?: error("Trait type has no name")
                val symbol = vtableFor(structName, traitName)
                b.instr(IrType.Void, "store ptr ${data.name}, ptr ${cell.name}")
                val dstVtSlot = b.instr(
                    IrType.Ptr,
                    "getelementptr i8, ptr ${cell.name}, i16 2",
                )
                b.instr(IrType.Void, "store ptr @\"$symbol\", ptr ${dstVtSlot.name}")
            }
            else -> error("Value of type ${value.type} is not a trait reference")
        }
    }

    /**
     * The address of a struct-typed expression.
     *
     * A struct is not a value, but a trait return needs its address: the
     * returned cell holds the struct's address and its vtable.
     */
    internal fun structAddress(e: Expr): IrValue = structBase(e)

    /**
     * Packs a trait cell's two pointers into an `i32`: the data pointer in
     * the low 16 bits, the vtable pointer in the high 16.
     *
     * A trait return cannot be the cell's address — the callee's frame dies
     * with the call — so the return carries the cell's contents.
     */
    internal fun packTraitCell(
        cell: IrValue,
        sourceTraitName: String? = null,
        targetTraitName: String? = null,
    ): IrValue {
        val data = b.instr(IrType.Ptr, "load ptr, ptr ${cell.name}")
        val vtSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
        val rawVt = b.instr(IrType.Ptr, "load ptr, ptr ${vtSlot.name}")
        val vt = upcastVtable(rawVt, sourceTraitName, targetTraitName)
        val d16 = b.instr(IrType.I16, "ptrtoint ptr ${data.name} to i16")
        val v16 = b.instr(IrType.I16, "ptrtoint ptr ${vt.name} to i16")
        return packPointers(d16, v16)
    }

    /**
     * Packs a struct's address and the vtable of `(struct, trait)` into an
     * `i32`, for a trait return of a struct value.
     */
    internal fun packStructAsTrait(e: Expr, traitName: String): IrValue {
        val structName = e.type.structName
            ?: error("Struct value has no name")
        val address = structAddress(e)
        val symbol = vtableFor(structName, traitName)
        val d16 = b.instr(IrType.I16, "ptrtoint ptr ${address.name} to i16")
        val v16 = b.instr(IrType.I16, "ptrtoint ptr @\"$symbol\" to i16")
        return packPointers(d16, v16)
    }

    /** Registers a module-local `@<prefix>.__fnwrap.<target>` adapter taking `ptr %__env` first. */
    internal fun requestFnWrapper(targetSymbol: String, decl: FunDecl): String {
        fnWrappers.putIfAbsent(targetSymbol, decl)
        return fnWrapperName(targetSymbol)
    }

    private fun fnWrapperName(targetSymbol: String): String =
        listOfNotNull(prefix.ifEmpty { null }, "__fnwrap", targetSymbol).joinToString(".")

    /** Emits all registered `.__fnwrap.*` adapter functions into [builder]. */
    internal fun emitFnWrappers(builder: IrBuilder) {
        for ((targetSymbol, decl) in fnWrappers) {
            val wrapperName = fnWrapperName(targetSymbol)
            val envParam = IrValue("%__env", IrType.Ptr)
            val userParams = decl.params.map { p ->
                IrValue("%${p.name}", TypeMapper.irParam(p.type, p.isOut, p.isView, p.isVar))
            }
            val retType = TypeMapper.irReturn(decl.retType ?: Types.unit)
            builder.startFunction(wrapperName, retType, listOf(envParam) + userParams)
            val argsList = userParams.joinToString(", ") { "${it.type.llvmName()} ${it.name}" }
            if (retType == IrType.Void) {
                builder.instr(IrType.Void, "tail call void @\"$targetSymbol\"($argsList)")
                builder.ret(null)
            } else {
                val res = builder.instr(retType, "tail call ${retType.llvmName()} @\"$targetSymbol\"($argsList)")
                builder.ret(res)
            }
            builder.endFunction()
        }
    }

    /** Populates [lit]'s capture environment (inline in `env_ptr` when `<= 2` B immutable, else stack struct). */
    private fun emitCaptureEnv(lit: FunctionLit): IrValue {
        if (lit.captures.isEmpty()) return IrValue("null", IrType.Ptr)
        val (_, offsets) = captureEnvLayout(lit.captures)
        if (lit.isInlineEnv) {
            var acc: IrValue? = null
            lit.captures.forEachIndexed { idx, cap ->
                val offset = offsets[idx]
                val storage = stmt.vars.lookup(cap.name)
                    ?: error("Unresolved captured variable ${cap.name}")
                val ty = TypeMapper.ir(cap.type)
                val value = loadVar(storage, ty)
                val as16 = when (ty) {
                    IrType.I16 -> value
                    IrType.I8 -> b.instr(IrType.I16, "zext i8 ${value.name} to i16")
                    IrType.I1 -> b.instr(IrType.I16, "zext i1 ${value.name} to i16")
                    IrType.Ptr -> b.instr(IrType.I16, "ptrtoint ptr ${value.name} to i16")
                    else -> error("Unsupported inline-env capture type ${cap.type}")
                }
                val shifted = if (offset == 0) as16 else {
                    b.instr(IrType.I16, "shl i16 ${as16.name}, ${offset * 8}")
                }
                acc = if (acc == null) shifted else b.instr(IrType.I16, "or i16 ${acc!!.name}, ${shifted.name}")
            }
            return b.instr(IrType.Ptr, "inttoptr i16 ${acc!!.name} to ptr")
        }
        if (lit.isHeapEnv) {
            val layout = heapEnvLayout(lit.captures)
            val rt = heapClosureRuntime ?: error("Missing HeapClosureRuntime for heap-allocated closure")
            val modPrefix = stmt.activeModulePrefix()
            val allocEnvFn = Mangler.functionSymbol(rt.allocEnv.prefix.ifEmpty { modPrefix }, rt.allocEnv.decl)
            val boxRetainFn = Mangler.functionSymbol(rt.boxRetain.prefix.ifEmpty { modPrefix }, rt.boxRetain.decl)
            val env16 = b.call(IrType.I16, allocEnvFn, listOf(IrValue(layout.totalBytes.toString(), IrType.I16)))
            val envPtr = b.instr(IrType.Ptr, "inttoptr i16 ${env16.name} to ptr")
            val nonNull = b.instr(IrType.I1, "icmp ne i16 ${env16.name}, 0")
            val okL = stmt.reserveLabel("henv.ok")
            val endL = stmt.reserveLabel("henv.end")
            stmt.conditionalBranch(nonNull, okL, endL)
            stmt.openReserved(okL)
            b.instr(IrType.Void, "store i8 ${layout.boxCount}, ptr ${envPtr.name}")
            lit.captures.forEachIndexed { idx, cap ->
                val offset = layout.offsets[idx]
                val slotPtr = b.instr(IrType.Ptr, "getelementptr i8, ptr ${envPtr.name}, i16 $offset")
                val storage = stmt.vars.lookup(cap.name)
                    ?: error("Unresolved captured variable ${cap.name}")
                if (cap.isHeapBoxed) {
                    val boxSlot = (storage as? VarStorage.HeapBox)?.boxSlot
                        ?: error("Expected HeapBox storage for ${cap.name}")
                    val boxPtr = b.instr(IrType.Ptr, "load ptr, ptr ${boxSlot.name}")
                    val box16 = b.instr(IrType.I16, "ptrtoint ptr ${boxPtr.name} to i16")
                    b.callVoid(boxRetainFn, listOf(box16))
                    b.instr(IrType.Void, "store i16 ${box16.name}, ptr ${slotPtr.name}")
                } else {
                    val ty = TypeMapper.ir(cap.type)
                    val value = loadVar(storage, ty)
                    b.instr(IrType.Void, "store ${ty.llvmName()} ${value.name}, ptr ${slotPtr.name}")
                }
            }
            stmt.unconditionalBranch(endL)
            stmt.openReserved(endL)
            return envPtr
        }
        val envPtr = stmt.envSlotFor(lit)
            ?: error("Missing entry-block env slot for capturing lambda")
        lit.captures.forEachIndexed { idx, cap ->
            val offset = offsets[idx]
            val slotPtr = if (offset == 0) envPtr else {
                b.instr(IrType.Ptr, "getelementptr i8, ptr ${envPtr.name}, i16 $offset")
            }
            val storage = stmt.vars.lookup(cap.name)
                ?: error("Unresolved captured variable ${cap.name}")
            if (cap.isHeapBoxed) {
                val boxSlot = (storage as? VarStorage.HeapBox)?.boxSlot
                    ?: error("Expected HeapBox storage for ${cap.name}")
                val boxPtr = b.instr(IrType.Ptr, "load ptr, ptr ${boxSlot.name}")
                val box16 = b.instr(IrType.I16, "ptrtoint ptr ${boxPtr.name} to i16")
                b.instr(IrType.Void, "store i16 ${box16.name}, ptr ${slotPtr.name}")
            } else if (cap.mode == CaptureMode.BY_VALUE) {
                val ty = TypeMapper.ir(cap.type)
                val value = loadVar(storage, ty)
                b.instr(IrType.Void, "store ${ty.llvmName()} ${value.name}, ptr ${slotPtr.name}")
            } else {
                val ptr = when (storage) {
                    is VarStorage.Local -> storage.ptr
                    is VarStorage.Param -> storage.value
                    is VarStorage.Dynamic -> storage.ptr
                    is VarStorage.Global -> IrValue("@${storage.name}", IrType.Ptr)
                    else -> error("Cannot capture ${cap.name} by reference from $storage")
                }
                b.instr(IrType.Void, "store ptr ${ptr.name}, ptr ${slotPtr.name}")
            }
        }
        return envPtr
    }

    private fun emitFreeClosure(e: FreeClosureExpr): IrValue {
        val rt = heapClosureRuntime ?: error("Missing HeapClosureRuntime for freeClosure")
        val freeEnvFn = Mangler.functionSymbol(rt.freeEnv.prefix.ifEmpty { stmt.activeModulePrefix() }, rt.freeEnv.decl)
        val cell = emit(e.target)
        val envSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
        val envPtr = b.instr(IrType.Ptr, "load ptr, ptr ${envSlot.name}")
        val env16 = b.instr(IrType.I16, "ptrtoint ptr ${envPtr.name} to i16")
        b.callVoid(freeEnvFn, listOf(env16))
        if (e.target is VarRef || e.target is ArrayAccess || e.target is MemberAccess) {
            b.instr(IrType.Void, "store ptr null, ptr ${envSlot.name}")
        }
        return IrValue("", IrType.Void)
    }

    /** Stores `(fn_ptr, env_ptr)` into a 4-byte closure [cell]. */
    internal fun storeClosureCell(cell: IrValue, targetType: WolinType, value: Expr) {
        val dstEnvSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
        when {
            value is FunctionLit -> {
                val envPtr = emitCaptureEnv(value)
                val fnPtr = lambda.emit(value, globals)
                b.instr(IrType.Void, "store ptr ${fnPtr.name}, ptr ${cell.name}")
                b.instr(IrType.Void, "store ptr ${envPtr.name}, ptr ${dstEnvSlot.name}")
            }
            value is VarRef && resolved[value] is Symbol.FunSymbol -> {
                val sym = resolved[value] as Symbol.FunSymbol
                val targetSym = Mangler.functionSymbol(sym.prefix.ifEmpty { prefix }, sym.decl)
                val wrapper = requestFnWrapper(targetSym, sym.decl)
                b.instr(IrType.Void, "store ptr @\"$wrapper\", ptr ${cell.name}")
                b.instr(IrType.Void, "store ptr null, ptr ${dstEnvSlot.name}")
            }
            else -> {
                val src = emit(value)
                val fnPtr = b.instr(IrType.Ptr, "load ptr, ptr ${src.name}")
                val srcEnvSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${src.name}, i16 2")
                val envPtr = b.instr(IrType.Ptr, "load ptr, ptr ${srcEnvSlot.name}")
                b.instr(IrType.Void, "store ptr ${fnPtr.name}, ptr ${cell.name}")
                b.instr(IrType.Void, "store ptr ${envPtr.name}, ptr ${dstEnvSlot.name}")
            }
        }
    }

    /** Packs a closure value `(fn_ptr, env_ptr)` into an `i32` for function return. */
    internal fun packClosureValue(value: Expr): IrValue = when {
        value is FunctionLit -> {
            val envPtr = emitCaptureEnv(value)
            val fnPtr = lambda.emit(value, globals)
            val f16 = b.instr(IrType.I16, "ptrtoint ptr ${fnPtr.name} to i16")
            val e16 = b.instr(IrType.I16, "ptrtoint ptr ${envPtr.name} to i16")
            packPointers(f16, e16)
        }
        value is VarRef && resolved[value] is Symbol.FunSymbol -> {
            val sym = resolved[value] as Symbol.FunSymbol
            val targetSym = Mangler.functionSymbol(sym.prefix.ifEmpty { prefix }, sym.decl)
            val wrapper = requestFnWrapper(targetSym, sym.decl)
            val f16 = b.instr(IrType.I16, "ptrtoint ptr @\"$wrapper\" to i16")
            packPointers(f16, IrValue("0", IrType.I16))
        }
        else -> packTraitCell(emit(value))
    }

    /** Packs two 16-bit values into an `i32`: the first in the low half. */
    private fun packPointers(low: IrValue, high: IrValue): IrValue {
        val lo = b.instr(IrType.I32, "zext i16 ${low.name} to i32")
        val hi = b.instr(IrType.I32, "zext i16 ${high.name} to i32")
        val sh = b.instr(IrType.I32, "shl i32 ${hi.name}, 16")
        return b.instr(IrType.I32, "or i32 ${lo.name}, ${sh.name}")
    }

    /**
     * Unpacks a packed trait cell into [cell]: the data pointer and the
     * vtable pointer, 16 bits each.
     */
    internal fun unpackTraitCell(value: IrValue, cell: IrValue) {
        val d16 = b.instr(IrType.I16, "trunc i32 ${value.name} to i16")
        val hi = b.instr(IrType.I32, "lshr i32 ${value.name}, 16")
        val v16 = b.instr(IrType.I16, "trunc i32 ${hi.name} to i16")
        val data = b.instr(IrType.Ptr, "inttoptr i16 ${d16.name} to ptr")
        val vt = b.instr(IrType.Ptr, "inttoptr i16 ${v16.name} to ptr")
        b.instr(IrType.Void, "store ptr ${data.name}, ptr ${cell.name}")
        val slot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
        b.instr(IrType.Void, "store ptr ${vt.name}, ptr ${slot.name}")
    }

    /** The address of a field inside a struct. */
    private fun memberAddress(e: MemberAccess): IrValue {
        val owner = e.owner ?: throw error("Member access has no owner")
        val offset = owner.fieldOffsets[e.name]
            ?: throw error("Unknown field ${e.name} in ${owner.name}")
        val base = structBase(e.receiver)
        return b.instr(IrType.Ptr, "getelementptr i8, ptr ${base.name}, i16 $offset")
    }

    private fun memberField(e: MemberAccess): GlobalDecl {
        val owner = e.owner ?: throw error("Member access has no owner")
        return owner.fields.firstOrNull { it.name == e.name }
            ?: throw error("Unknown field ${e.name} in ${owner.name}")
    }

    private fun ownerArrayCleanup(array: Expr): OwnCleanup? = when (array) {
        is VarRef -> (resolved[array] as? Symbol.DataSymbol)?.ownCleanup
        is MemberAccess -> memberField(array).ownCleanup
        else -> null
    }

    private fun isVolatileStructType(type: WolinType): Boolean = when (type.kind) {
        TypeKind.STRUCT -> structOf(type).isVolatile
        TypeKind.ARRAY -> type.elementType?.let { isVolatileStructType(it) } == true
        else -> false
    }

    /** A fixed-address root, `volatile` declaration/struct/slice requires volatile accesses. */
    private fun isVolatileStorage(expr: Expr): Boolean {
        return when (expr) {
            is VarRef -> when (val s = resolveVarStorageOrNull(expr)) {
                is VarStorage.Fixed, is VarStorage.Dynamic -> true
                is VarStorage.Global -> s.isVolatile
                is VarStorage.Local -> s.isVolatile
                is VarStorage.Owned -> false
                is VarStorage.Param -> s.isVolatile || (expr.type.kind == TypeKind.ARRAY && !expr.type.isSlice)
                else -> false
            } || isVolatileStructType(expr.type)
            is SliceExpr -> isVolatileStorage(expr.array)
            is StrBytesExpr -> false
            is ArrayAccess -> isVolatileStorage(expr.array)
            is MemberAccess ->
                memberField(expr).isVolatile || (expr.owner?.isVolatile == true) || isVolatileStorage(expr.receiver)
            is ThisRef -> expr.type.kind == TypeKind.STRUCT && structOf(expr.type).isVolatile
            else -> false
        }
    }

    private fun emitMemberAccess(e: MemberAccess): IrValue {
        e.enumValue?.let { value ->
            return IrValue(ConstValue.IntValue(value, e.type).spelling, TypeMapper.ir(e.type))
        }
        if (e.owner == null && (e.name == "lo" || e.name == "hi")) {
            val recv = emit(e.receiver)
            val srcTy = recv.type
            val dstTy = TypeMapper.ir(e.type)
            val shifted = if (e.name == "hi") {
                val shift = irBitWidth(dstTy)
                b.instr(srcTy, "lshr ${srcTy.llvmName()} ${recv.name}, $shift")
            } else {
                recv
            }
            return b.instr(dstTy, "trunc ${srcTy.llvmName()} ${shifted.name} to ${dstTy.llvmName()}")
        }
        val field = memberField(e)
        val reu = reuOwnerInfo(e.receiver)
        // An array field is inline storage: the field is its first-element
        // address, not a pointer loaded out of the field.
        if (field.type.kind == TypeKind.ARRAY) {
            if (reu != null) throw error("reuOwn array field requires an indexed access")
            return memberAddress(e)
        }
        // A trait or closure field is a 4-byte cell, and such a value is the
        // cell's address — not the cell's contents. So the read is the field's
        // address, like a trait array element's.
        if (field.type.kind == TypeKind.TRAIT || field.type.kind == TypeKind.FUNCTION) {
            if (reu != null) throw error("reuOwn T cannot contain trait or function fields")
            return memberAddress(e)
        }
        if (field.type.kind == TypeKind.STRUCT) {
            throw error("A struct value is not first class; access a field")
        }
        val ty = TypeMapper.ir(field.type)
        if (reu != null) {
            return withReuPin(reu.cleanup, false, reu.handle) { ptr ->
                val p = memberAddressWithRoot(e, reu.root, ptr)
                val vol = if (isVolatileStorage(e)) "volatile " else ""
                b.instr(ty, "load $vol${ty.llvmName()}, ptr ${p.name}")
            }
        }
        val p = memberAddress(e)
        val vol = if (isVolatileStorage(e)) "volatile " else ""
        return b.instr(ty, "load $vol${ty.llvmName()}, ptr ${p.name}")
    }

    private fun structOf(type: WolinType): StructDecl {
        val name = type.structName ?: throw error("Struct type $type has no name")
        return structs.firstOrNull { it.name == name } ?: throw error("Unknown struct $name")
    }

    // ---- struct field defaults ---------------------------------------------

    private val structDefaultCache = IdentityHashMap<StructDecl, Boolean>()

    /**
     * Whether declaring an instance of [decl] must write any field: a field
     * has an initialiser, or a nested struct or array of structs does.
     */
    internal fun structNeedsInitialisation(decl: StructDecl): Boolean =
        structDefaultCache.getOrPut(decl) {
            decl.fields.any { field ->
                field.init != null || when (field.type.kind) {
                    TypeKind.STRUCT ->
                        structNeedsInitialisation(structOf(field.type))
                    TypeKind.ARRAY ->
                        field.type.elementType?.kind == TypeKind.STRUCT &&
                            structNeedsInitialisation(structOf(field.type.elementType!!))
                    else -> false
                }
            }
        }

    /**
     * Writes every field initialiser of one [decl] instance, recursively,
     * at the storage [base]. A fixed-address root keeps every store volatile.
     */
    internal fun emitStructDefaults(
        base: IrValue,
        decl: StructDecl,
        volatile: Boolean = false,
    ) {
        if (!structNeedsInitialisation(decl)) return
        val structVolatile = volatile || decl.isVolatile
        for (field in decl.fields) {
            val offset = decl.fieldOffsets[field.name] ?: continue
            val fieldBase = b.instr(
                IrType.Ptr,
                "getelementptr i8, ptr ${base.name}, i16 $offset",
            )
            when (field.type.kind) {
                TypeKind.STRUCT ->
                    emitStructDefaults(fieldBase, structOf(field.type), structVolatile || field.isVolatile)
                TypeKind.ARRAY ->
                    emitArrayFieldDefaults(fieldBase, field, structVolatile || field.isVolatile)
                else -> field.init?.let { init ->
                    storeField(fieldBase, field.type, emit(init), structVolatile || field.isVolatile)
                }
            }
        }
    }

    /** The defaults of one array field, or of every element of an array of structs. */
    private fun emitArrayFieldDefaults(
        base: IrValue,
        field: GlobalDecl,
        volatile: Boolean,
    ) {
        val element = field.type.elementType
            ?: throw error("Array field ${field.name} has no element type")
        if (element.kind == TypeKind.STRUCT) {
            emitArrayStructDefaults(base, field.type, volatile)
            return
        }
        val init = field.init as? ArrayLiteral ?: return
        init.elements.forEachIndexed { index, expr ->
            storeArrayElement(base, element, index, emit(expr), volatile)
        }
    }

    /** Applies the element struct's defaults to every element of an array. */
    internal fun emitArrayStructDefaults(
        base: IrValue,
        arrayType: WolinType,
        volatile: Boolean = false,
    ) {
        val element = arrayType.elementType ?: return
        if (element.kind != TypeKind.STRUCT) return
        val decl = structOf(element)
        if (!structNeedsInitialisation(decl)) return
        val elemVolatile = volatile || decl.isVolatile
        for (index in 0 until arrayLength(arrayType)) {
            val elementBase = b.instr(
                IrType.Ptr,
                "getelementptr [${decl.size} x i8], ptr ${base.name}, i16 $index",
            )
            emitStructDefaults(elementBase, decl, elemVolatile)
        }
    }

    /**
     * Stores field initializers from a struct constructor call (`StructName(x = 1, ...)`)
     * into [base]. Struct field defaults have already been applied by the caller.
     */
    internal fun emitStructCtorInit(
        init: Expr,
        base: IrValue,
        decl: StructDecl,
        volatile: Boolean = false,
    ) {
        val call = init as? Call ?: return
        if (call.resolvedStructCtor == null) return
        val structVolatile = volatile || decl.isVolatile
        for ((field, value) in call.structFieldInits) {
            val offset = decl.fieldOffsets[field.name]
                ?: error("Struct field ${field.name} has no offset")
            val fieldBase = b.instr(
                IrType.Ptr,
                "getelementptr i8, ptr ${base.name}, i16 $offset",
            )
            val fieldVolatile = structVolatile || field.isVolatile
            when {
                value is Call && value.resolvedStructCtor != null ->
                    emitStructCtorInit(value, fieldBase, structOf(field.type), fieldVolatile)
                field.type.kind == TypeKind.ARRAY && value is ArrayLiteral -> {
                    val elem = field.type.elementType
                        ?: error("Array field ${field.name} has no element type")
                    value.elements.forEachIndexed { idx, elemExpr ->
                        storeArrayElement(fieldBase, elem, idx, emit(elemExpr), fieldVolatile)
                    }
                }
                field.type.kind == TypeKind.OWN ->
                    storeField(fieldBase, field.type, emitMove(value), fieldVolatile)
                field.type.kind == TypeKind.RC ->
                    storeField(fieldBase, field.type, emitRcAcquire(value), fieldVolatile)
                else ->
                    storeField(fieldBase, field.type, emit(value), fieldVolatile)
            }
        }
    }

    /**
     * Stores the positional field lists of a struct-array initialiser into
     * [base]. Field defaults have already been applied by the caller.
     */
    internal fun emitStructArrayInit(
        init: Expr,
        base: IrValue,
        arrayType: WolinType,
        volatile: Boolean = false,
    ) {
        val element = arrayType.elementType ?: error("Array $arrayType has no element type")
        val decl = structOf(element)
        val elements = (init as? ArrayLiteral)?.elements
            ?: error("Struct array initialiser must be a list")
        val elemVolatile = volatile || decl.isVolatile
        elements.forEachIndexed { index, elementInit ->
            val elementBase = b.instr(
                IrType.Ptr,
                "getelementptr [${decl.size} x i8], ptr ${base.name}, i16 $index",
            )
            emitStructFieldValues(elementInit, elementBase, decl, elemVolatile)
        }
    }

    private fun emitStructFieldValues(
        list: Expr,
        base: IrValue,
        decl: StructDecl,
        volatile: Boolean,
    ) {
        val values = (list as? ArrayLiteral)?.elements
            ?: error("Struct array initialiser element must be a field list")
        val structVolatile = volatile || decl.isVolatile
        values.forEachIndexed { index, value ->
            val field = decl.fields[index]
            val offset = decl.fieldOffsets[field.name]
                ?: error("Struct field ${field.name} has no offset")
            val fieldBase = b.instr(
                IrType.Ptr,
                "getelementptr i8, ptr ${base.name}, i16 $offset",
            )
            val fieldVolatile = structVolatile || field.isVolatile
            when (field.type.kind) {
                TypeKind.STRUCT ->
                    emitStructFieldValues(value, fieldBase, structOf(field.type), fieldVolatile)
                TypeKind.OWN ->
                    storeField(fieldBase, field.type, emitMove(value), fieldVolatile)
                TypeKind.RC ->
                    storeField(fieldBase, field.type, emitRcAcquire(value), fieldVolatile)
                else -> storeField(fieldBase, field.type, emit(value), fieldVolatile)
            }
        }
    }

    private fun storeField(base: IrValue, type: WolinType, value: IrValue, volatile: Boolean) {
        val ty = TypeMapper.ir(type)
        val vol = if (volatile) "volatile " else ""
        b.instr(IrType.Void, "store $vol${ty.llvmName()} ${value.name}, ptr ${base.name}")
    }

    private fun storeArrayElement(
        base: IrValue,
        element: WolinType,
        index: Int,
        value: IrValue,
        volatile: Boolean,
    ) {
        val ty = TypeMapper.ir(element)
        val p = b.instr(
            IrType.Ptr,
            "getelementptr ${ty.llvmName()}, ptr ${base.name}, i16 $index",
        )
        val vol = if (volatile) "volatile " else ""
        b.instr(IrType.Void, "store $vol${ty.llvmName()} ${value.name}, ptr ${p.name}")
    }

    private fun arrayElementPtr(array: Expr, index: Expr, elementType: IrType): IrValue {
        val base = emitArrayBase(array)
        val idx = promoteIndex(emit(index), index.type)
        return b.instr(IrType.Ptr, "getelementptr ${elementType.llvmName()}, ptr ${base.name}, i16 ${idx.name}")
    }

    private fun emitArrayAccess(a: ArrayAccess): IrValue {
        if (a.type.kind == TypeKind.STRUCT) {
            throw error("A struct element is not a value; read a field")
        }
        val reu = reuOwnerInfo(a.array)
        if (a.type.kind == TypeKind.TRAIT || a.type.kind == TypeKind.FUNCTION) {
            if (reu != null) throw error("reuOwn T cannot contain trait or function fields")
            return traitElementPtr(a)
        }
        val ety = TypeMapper.ir(a.type)
        if (reu != null) {
            val idx = promoteIndex(emit(a.index), a.index.type)
            val vol = if (isVolatileStorage(a.array)) "volatile " else ""
            return withReuPin(reu.cleanup, false, reu.handle) { ptr ->
                val p = arrayElementPtrWithRoot(a.array, idx, a.type, reu.root, ptr)
                b.instr(ety, "load $vol${ety.llvmName()}, ptr ${p.name}")
            }
        }
        val p = arrayElementPtr(a.array, a.index, ety)
        val vol = if (isVolatileStorage(a.array)) "volatile " else ""
        return b.instr(ety, "load $vol${ety.llvmName()}, ptr ${p.name}")
    }

    /**
     * The base pointer of an indexed access.
     *
     * An addressed local — a `string` or an array — keeps its *pointer* in an
     * `alloca` slot, so the GEP must run on the pointer loaded out of the
     * slot, not on the slot itself. A fixed-address variable is already a
     * pointer to the data, and a string literal is a pointer to its first
     * character, so both are used as they are.
     */
    private fun emitArrayBase(array: Expr): IrValue {
        val ref = array as? VarRef
        val slot = ref?.let { resolveVarStorageOrNull(it) }
        if (slot is VarStorage.Local) {
            // A local array's slot *is* its storage. A local string or slice
            // view holds the pointer, so the GEP runs on the loaded value.
            if (ref.type.kind == TypeKind.STRING || ref.type.isSlice) {
                val vol = if (slot.isVolatile) "volatile " else ""
                return b.instr(IrType.Ptr, "load ${vol}ptr, ptr ${slot.ptr.name}")
            }
            return slot.ptr
        }
        return emit(array)
    }

    /**
     * The GEP index is always a `uword`. A variable index is extended from
     * its type (unsignedly or signedly); an inline constant takes the
     * operand's type and needs no extension.
     */
    private fun promoteIndex(idx: IrValue, indexType: WolinType): IrValue = when {
        !idx.name.startsWith("%") -> idx
        indexType.kind == TypeKind.UWORD || indexType.kind == TypeKind.WORD -> idx
        indexType.kind == TypeKind.UDWORD || indexType.kind == TypeKind.DWORD ->
            b.instr(IrType.I16, "trunc i32 ${idx.name} to i16")
        else -> {
            val dir = if (isUnsigned(indexType)) "zext" else "sext"
            b.instr(IrType.I16, "$dir ${idx.type.llvmName()} ${idx.name} to i16")
        }
    }

    // ---- calls ---------------------------------------------------------------

    /**
     * Emits a function literal as its own module-level function and returns
     * a pointer to it.
     *
     * The pointer is a `ptr`, the representation of a function-pointer-typed
     * value: the literal is called through the pointer, not by name.
     */
    private fun emitFunctionLit(e: FunctionLit): IrValue {
        val cell = stmt.traitCellFor(e)
            ?: error("No closure cell for function literal")
        storeClosureCell(cell, e.type, e)
        return cell
    }

    /**
     * Emits a call and returns its result.
     *
     * A call whose result is a trait or closure value returns a *packed* cell; the
     * caller unpacks it into a cell and yields that cell's address, so the
     * result behaves like any other trait/closure value.
     */
    private fun callWithResult(e: Call, target: String, args: List<IrValue>): IrValue {
        if (e.type.kind == TypeKind.TUPLE) {
            val temp = b.entryAlloca(IrType.Array(IrType.I8, tupleByteSize(e.type)))
            b.callVoid(target, args + temp)
            return temp
        }
        if (e.type.kind == TypeKind.STRUCT) {
            val temp = b.entryAlloca(IrType.Array(IrType.I8, structOf(e.type).size))
            b.callVoid(target, args + temp)
            return temp
        }
        if (e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) {
            val cell = stmt.traitCellFor(e)
                ?: error("No cell for a trait/closure-returning call")
            val packed = b.call(IrType.I32, target, args)
            unpackTraitCell(packed, cell)
            return cell
        }
        return b.call(TypeMapper.irReturn(e.type), target, args)
    }

    /**
     * Emits argument [index] of [call], using its pre-allocated trait cell if
     * coerced from a struct/subtrait, an lvalue pointer for `out`, or the struct
     * storage pointer for struct parameters.
     */
    private sealed class PreparedCallArg {
        data class Ready(val value: IrValue) : PreparedCallArg()
        data class Reu(val info: ReuOwnerInfo, val write: Boolean, val expr: Expr) : PreparedCallArg()
    }

    private fun prepareCallArg(
        call: Call,
        index: Int,
        arg: Expr,
        isOut: Boolean = false,
        isBorrow: Boolean = false,
        borrowWrite: Boolean = false,
        structParam: Boolean = false,
        structWrite: Boolean = false,
    ): PreparedCallArg {
        val traitTarget = call.argTraitTargets.getOrNull(index)
        if (traitTarget != null) {
            val cell = stmt.traitArgCellFor(call, index)
                ?: error("No trait arg cell for call argument $index")
            storeTraitRef(cell, traitTarget, arg)
            return PreparedCallArg.Ready(cell)
        }
        if (isBorrow) {
            return when (arg.type.kind) {
                TypeKind.OWN -> PreparedCallArg.Ready(emit(arg))
                TypeKind.RC -> PreparedCallArg.Ready(structBase(arg))
                TypeKind.REU_OWN -> {
                    val info = reuOwnerInfo(arg)
                        ?: error("REU borrow argument is not a reuOwn variable")
                    PreparedCallArg.Reu(info, borrowWrite, arg)
                }
                else -> {
                    val info = reuOwnerInfo(arg)
                    if (info != null) {
                        PreparedCallArg.Reu(info, borrowWrite, arg)
                    } else {
                        PreparedCallArg.Ready(lvaluePtr(arg))
                    }
                }
            }
        }
        if (structParam) {
            val info = reuOwnerInfo(arg)
            if (info != null && (arg.type.kind == TypeKind.REU_OWN || arg.type.kind == TypeKind.STRUCT)) {
                return PreparedCallArg.Reu(info, structWrite, arg)
            }
        }
        if (isOut) {
            val info = reuOwnerInfo(arg)
            if (info != null) return PreparedCallArg.Reu(info, true, arg)
            return PreparedCallArg.Ready(lvaluePtr(arg))
        }
        if (arg.type.kind == TypeKind.STRUCT) return PreparedCallArg.Ready(structBase(arg))
        if (arg.type.isOwnerType) return PreparedCallArg.Ready(emitMove(arg))
        if (arg.type.isRcType) return PreparedCallArg.Ready(emitRcAcquire(arg))
        return PreparedCallArg.Ready(emit(arg))
    }

    private fun resolvePreparedCallArg(p: PreparedCallArg): IrValue = when (p) {
        is PreparedCallArg.Ready -> p.value
        is PreparedCallArg.Reu -> {
            val ptr = emitReuPin(p.info.cleanup, p.write, p.info.handle, record = true)
            pinnedMemberBase(p.expr, p.info, ptr)
        }
    }

    private fun emitCallArg(
        call: Call,
        index: Int,
        arg: Expr,
        isOut: Boolean = false,
        isBorrow: Boolean = false,
        borrowWrite: Boolean = false,
        structParam: Boolean = false,
        structWrite: Boolean = false,
    ): IrValue = resolvePreparedCallArg(
        prepareCallArg(call, index, arg, isOut, isBorrow, borrowWrite, structParam, structWrite)
    )

    private fun isScalarRefParam(param: Param): Boolean =
        !param.isView && !param.type.isSlice && param.type.kind != TypeKind.STRUCT &&
            (param.isVar || param.isOut)

    private fun paramStorageForDefault(param: Param, value: IrValue): VarStorage = when {
        param.isView -> VarStorage.Dynamic(value)
        param.isOut || isScalarRefParam(param) -> VarStorage.Local(value, isVolatile = false)
        else -> VarStorage.Param(value, isVolatile = param.isVolatile)
    }

    /**
     * Emits all arguments for [call] against [params]: explicit arguments first
     * in call-site left-to-right order, then omitted defaults in parameter
     * declaration order inside the declaring file's scope with earlier
     * parameters (and [receiver] for inherent methods) bound.
     */
    private fun emitCallArgsInParamOrder(
        call: Call,
        params: List<Param>?,
        receiver: IrValue? = null,
        beforeDefaults: (() -> IrValue?)? = null,
    ): List<IrValue> {
        if (call.argMapping == null && call.defaultArgs.isEmpty()) {
            val prepared = call.args.mapIndexed { index, arg ->
                val param = params?.getOrNull(index)
                prepareCallArg(
                    call, index, arg,
                    isOut = param?.let { it.isOut || isScalarRefParam(it) } == true,
                    isBorrow = param?.isView == true,
                    borrowWrite = param?.isVar == true,
                    structParam = param?.type?.kind == TypeKind.STRUCT,
                    structWrite = param?.isVar == true || param?.isOut == true,
                )
            }
            return prepared.map(::resolvePreparedCallArg)
        }
        val paramCount = params?.size ?: call.args.size
        val prepared = arrayOfNulls<PreparedCallArg>(paramCount)
        val slotValues = arrayOfNulls<IrValue>(paramCount)
        val mapping = call.argMapping
        call.args.forEachIndexed { index, arg ->
            val paramIdx = mapping?.get(index) ?: index
            val param = params?.getOrNull(paramIdx)
            prepared[paramIdx] = prepareCallArg(
                call,
                paramIdx,
                arg,
                isOut = param?.let { it.isOut || isScalarRefParam(it) } == true,
                isBorrow = param?.isView == true,
                borrowWrite = param?.isVar == true,
                structParam = param?.type?.kind == TypeKind.STRUCT,
                structWrite = param?.isVar == true || param?.isOut == true,
            )
        }
        for (k in 0 until paramCount) {
            val p = prepared[k] ?: continue
            slotValues[k] = resolvePreparedCallArg(p)
        }
        if (call.defaultArgs.isNotEmpty() && params != null) {
            val effectiveReceiver = beforeDefaults?.invoke() ?: receiver
            val initialBindings = LinkedHashMap<String, VarStorage>()
            for (k in 0 until paramCount) {
                val v = slotValues[k] ?: continue
                val name = call.defaultParamNames.getOrElse(k) { params[k].name }
                initialBindings[name] = paramStorageForDefault(params[k], v)
            }
            stmt.withDefaultEvalScope(call, effectiveReceiver, initialBindings) {
                for ((paramIdx, defExpr) in call.defaultArgs) {
                    val param = params[paramIdx]
                    val value = resolvePreparedCallArg(
                        prepareCallArg(
                            call, paramIdx, defExpr,
                            isOut = false,
                            isBorrow = false,
                            structParam = param?.type?.kind == TypeKind.STRUCT,
                            structWrite = param?.isVar == true || param?.isOut == true,
                        )
                    )
                    slotValues[paramIdx] = value
                    val name = call.defaultParamNames.getOrElse(paramIdx) { param.name }
                    stmt.vars.declare(name, paramStorageForDefault(param, value))
                }
            }
        }
        return List(paramCount) { idx ->
            slotValues[idx] ?: error("Missing argument value for parameter $idx in call")
        }
    }

    private fun emitExtensionReceiver(call: Call, receiverExpr: Expr, ext: FunDecl): IrValue {
        val traitTarget = call.receiverTraitTarget
        if (traitTarget != null) {
            val cell = stmt.receiverTraitCellFor(call)
                ?: error("No receiver trait cell for extension call ${ext.name}")
            storeTraitRef(cell, traitTarget, receiverExpr)
            return cell
        }
        val recvType = ext.receiverType ?: error("Extension ${ext.name} has no receiver type")
        return when (recvType.kind) {
            TypeKind.STRUCT -> {
                val reu = reuOwnerInfo(receiverExpr)
                if (reu != null) {
                    val ptr = emitReuPin(reu.cleanup, true, reu.handle, record = true)
                    pinnedMemberBase(receiverExpr, reu, ptr)
                } else {
                    structBase(receiverExpr)
                }
            }
            else -> emit(receiverExpr)
        }
    }

    private fun emitInlinedHigherOrderCall(call: Call, fn: FunDecl): IrValue {
        val receiverValue = if (fn.receiverType != null) {
            val member = call.callee as? MemberAccess
                ?: throw error("Extension call without a receiver")
            emitExtensionReceiver(call, member.receiver, fn)
        } else if (call.resolvedMethod != null) {
            val member = call.callee as? MemberAccess
                ?: throw error("Method call without a receiver")
            val reu = reuOwnerInfo(member.receiver)
            if (reu != null) {
                val ptr = emitReuPin(reu.cleanup, true, reu.handle, record = true)
                pinnedMemberBase(member.receiver, reu, ptr)
            } else {
                structBase(member.receiver)
            }
        } else {
            null
        }
        val valueArgs = mutableMapOf<Int, IrValue>()
        val lambdaArgs = mutableMapOf<Int, FunctionLit>()
        val forwardedLambdas = mutableMapOf<Int, StmtEmitter.BoundInlinedLambda>()
        val preparedValueArgs = mutableListOf<Pair<Int, PreparedCallArg>>()
        val mapping = call.argMapping
        call.args.forEachIndexed { index, arg ->
            val paramIdx = mapping?.get(index) ?: index
            val param = fn.params.getOrNull(paramIdx)
            val fwd = if (arg is VarRef && param?.type?.kind == TypeKind.FUNCTION) {
                stmt.lookupInlinedLambda(arg.name)
            } else {
                null
            }
            if (arg is FunctionLit && arg.isInlined) {
                lambdaArgs[paramIdx] = arg
            } else if (fwd != null) {
                forwardedLambdas[paramIdx] = fwd
            } else {
                preparedValueArgs += paramIdx to prepareCallArg(
                    call,
                    paramIdx,
                    arg,
                    isOut = param?.let { it.isOut || isScalarRefParam(it) } == true,
                    isBorrow = param?.isView == true,
                    borrowWrite = param?.isVar == true,
                    structParam = param?.type?.kind == TypeKind.STRUCT,
                    structWrite = param?.isVar == true || param?.isOut == true,
                )
            }
        }
        for ((paramIdx, prepared) in preparedValueArgs) {
            valueArgs[paramIdx] = resolvePreparedCallArg(prepared)
        }
        if (call.defaultArgs.isNotEmpty()) {
            val initialBindings = LinkedHashMap<String, VarStorage>()
            for ((k, v) in valueArgs) {
                val name = call.defaultParamNames.getOrElse(k) { fn.params[k].name }
                initialBindings[name] = paramStorageForDefault(fn.params[k], v)
            }
            stmt.withDefaultEvalScope(call, receiverValue, initialBindings) {
                for ((paramIdx, defExpr) in call.defaultArgs) {
                    val param = fn.params[paramIdx]
                    if (defExpr is FunctionLit && defExpr.isInlined) {
                        forwardedLambdas[paramIdx] = stmt.bindDefaultInlinedLambda(
                            defExpr, param.type.paramModes, param.type.receiverType,
                        )
                    } else {
                        val value = emitCallArg(
                            call, paramIdx, defExpr,
                            isOut = false,
                            isBorrow = false,
                            structParam = param?.type?.kind == TypeKind.STRUCT,
                            structWrite = param?.isVar == true || param?.isOut == true,
                        )
                        valueArgs[paramIdx] = value
                        val name = call.defaultParamNames.getOrElse(paramIdx) { param.name }
                        stmt.vars.declare(name, paramStorageForDefault(param, value))
                    }
                }
            }
        }
        return stmt.emitInlinedCall(call, fn, valueArgs, lambdaArgs, forwardedLambdas, receiverValue = receiverValue)
    }

    private fun emitCall(e: Call): IrValue = withReuCallPins { emitCallInner(e) }

    private fun functionCallTarget(symbol: Symbol.FunSymbol): String {
        val targetPrefix = symbol.prefix.ifEmpty { stmt.activeModulePrefix() }
        val base = Mangler.functionSymbol(targetPrefix, symbol.decl)
        if (!enableOverlays) return base
        val overlay = symbol.decl.overlayId ?: return base
        val sameModule = targetPrefix == stmt.activeModulePrefix()
        return if (sameModule && stmt.currentOverlayId == overlay) "${base}__ovl_body" else base
    }

    private fun emitCallInner(e: Call): IrValue {
        e.inlinedCallee?.let { inlined ->
            return emitInlinedHigherOrderCall(e, inlined)
        }
        e.receiverLambdaName?.let { lambdaName ->
            val bound = stmt.lookupInlinedLambda(lambdaName)
                ?: throw error("Unbound receiver lambda $lambdaName")
            val recvExpr = e.receiverLambdaReceiver
                ?: throw error("Receiver lambda call $lambdaName missing receiver")
            val recvVal = when (bound.receiverType?.kind) {
                TypeKind.STRUCT -> {
                    val reu = reuOwnerInfo(recvExpr)
                    if (reu != null) {
                        val ptr = emitReuPin(reu.cleanup, true, reu.handle, record = true)
                        pinnedMemberBase(recvExpr, reu, ptr)
                    } else {
                        structBase(recvExpr)
                    }
                }
                else -> emit(recvExpr)
            }
            val valueArgs = if (e.receiverLambdaArg0) e.args.drop(1) else e.args
            val argVals = valueArgs.mapIndexed { index, arg ->
                val isView = bound.paramModes.getOrNull(index)?.isView == true
                emitCallArg(e, if (e.receiverLambdaArg0) index + 1 else index, arg, isOut = isView)
            }
            return stmt.emitInlinedLambdaCall(e, bound, argVals, receiverValue = recvVal)
        }
        if (e.traitSlot >= 0) {
            val member = e.callee as? MemberAccess
                ?: throw error("Trait call without a receiver")
            val cell = traitCell(member.receiver)
            val data = b.instr(IrType.Ptr, "load ptr, ptr ${cell.name}")
            val vtSlot = b.instr(
                IrType.Ptr,
                "getelementptr i8, ptr ${cell.name}, i16 2",
            )
            val vtable = b.instr(IrType.Ptr, "load ptr, ptr ${vtSlot.name}")
            val entry = b.instr(
                IrType.Ptr,
                "getelementptr i8, ptr ${vtable.name}, i16 ${e.traitSlot * 2}",
            )
            val fn = b.instr(IrType.Ptr, "load ptr, ptr ${entry.name}")
            val args = listOf(data) + emitCallArgsInParamOrder(e, e.resolvedMethod?.params, receiver = null)
            // A trait-returning method hands back a packed cell, like any
            // other trait-returning call.
            if (e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) {
                val out = stmt.traitCellFor(e)
                    ?: error("No cell for a trait/closure-returning method call")
                val packed = b.call(IrType.I32, fn.name, args)
                unpackTraitCell(packed, out)
                return out
            }
            return b.call(TypeMapper.irReturn(e.type), fn.name, args)
        }
        val method = e.resolvedMethod
        if (method != null) {
            val member = e.callee as? MemberAccess ?: throw error("Method call without a receiver")
            val reu = reuOwnerInfo(member.receiver)
            var finalSelf: IrValue? = if (reu == null) structBase(member.receiver) else null
            val pinSelf: (() -> IrValue)? = if (reu != null) {
                {
                    val ptr = emitReuPin(reu.cleanup, true, reu.handle, record = true)
                    val value = pinnedMemberBase(member.receiver, reu, ptr)
                    finalSelf = value
                    value
                }
            } else {
                null
            }
            val receiverForDefault = if (method.traitName == null) finalSelf else null
            val args = emitCallArgsInParamOrder(
                e,
                method.params,
                receiver = receiverForDefault,
                beforeDefaults = if (method.traitName == null) pinSelf else null,
            )
            val selfValue = finalSelf ?: pinSelf!!()
            return callWithResult(e, Mangler.methodSymbol(e.methodPrefix, method), listOf(selfValue) + args)
        }
        val ext = e.resolvedExtension
        if (ext != null) {
            val member = e.callee as? MemberAccess ?: throw error("Extension call without a receiver")
            val self = emitExtensionReceiver(e, member.receiver, ext)
            val args = listOf(self) + emitCallArgsInParamOrder(e, ext.params, receiver = self)
            val targetPrefix = e.extensionPrefix.ifEmpty { stmt.activeModulePrefix() }
            return callWithResult(e, Mangler.functionSymbol(targetPrefix, ext), args)
        }
        val callee = e.callee as? VarRef ?: throw error("Unsupported call target")
        val symbol = resolved[callee]
        if (symbol == null && (callee.name == "nop" || callee.name == "brk")) {
            return b.instr(IrType.Void, "call void asm sideeffect \"${callee.name}\", \"\"()")
        }
        stmt.lookupInlinedLambda(callee.name)?.let { bound ->
            val argVals = e.args.mapIndexed { index, arg ->
                val isView = bound.paramModes.getOrNull(index)?.isView == true
                emitCallArg(e, index, arg, isOut = isView)
            }
            return stmt.emitInlinedLambdaCall(e, bound, argVals)
        }
        if (symbol is Symbol.FunSymbol && symbol.decl.isExternal &&
            symbol.decl.name == "__ownFromUword"
        ) {
            // The owner bridge: a raw address becomes an owner handle. It is
            // compiler-recognised, so no symbol is emitted for the call.
            val addr = emit(e.args.single())
            return b.instr(IrType.Ptr, "inttoptr i16 ${addr.name} to ptr")
        }
        if (symbol is Symbol.FunSymbol && symbol.decl.isExternal &&
            symbol.decl.name == "__reuOwnFromUword"
        ) {
            // A udword REU handle becomes a reuOwn handle without conversion.
            return emit(e.args.single())
        }
        if (symbol is Symbol.FunSymbol && symbol.decl.isExternal &&
            symbol.decl.name == "__rcFromUword"
        ) {
            // A raw heap address becomes an Rc handle pointer.
            val addr = emit(e.args.single())
            return b.instr(IrType.Ptr, "inttoptr i16 ${addr.name} to ptr")
        }
        val funParams = (symbol as? Symbol.FunSymbol)?.decl?.params
        val args = emitCallArgsInParamOrder(e, funParams, receiver = null)
        return when (symbol) {
            is Symbol.FunSymbol -> callWithResult(
                e,
                functionCallTarget(symbol),
                args,
            )
            // A typed function variable holds a 4-byte `(fn_ptr, env_ptr)` cell;
            // a `uword` variable holds a raw 16-bit address.
            is Symbol.DataSymbol -> {
                if (symbol.type.kind != TypeKind.FUNCTION) {
                    val address = emit(callee)
                    val pointer = b.instr(
                        IrType.Ptr,
                        "inttoptr ${address.type.llvmName()} ${address.name} to i8*"
                    )
                    callWithResult(e, pointer.name, args)
                } else {
                    val cell = emit(callee)
                    val fnPtr = b.instr(IrType.Ptr, "load ptr, ptr ${cell.name}")
                    val envSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
                    val envPtr = b.instr(IrType.Ptr, "load ptr, ptr ${envSlot.name}")
                    callWithResult(e, fnPtr.name, listOf(envPtr) + args)
                }
            }
            // A `uword` holding a function address is called through
            // `inttoptr` — the address is a plain 16-bit number, so it is
            // converted back to a pointer before the call.
            else -> {
                val address = emit(callee)
                val pointer = b.instr(IrType.Ptr, "inttoptr ${address.type.llvmName()} ${address.name} to i8*")
                callWithResult(e, pointer.name, args)
            }
        }
    }

    // ---- if in expression position ---------------------------------------------

    private fun emitIfExpr(e: IfExpr): IrValue {
        val c = emit(e.cond)
        val cells = if (e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) stmt.traitBranchCellsFor(e) else null
        fun branchSink(index: Int) =
            cells?.getOrNull(index)?.let { it to e.type }
        val thenL = stmt.reserveLabel("if.then")
        val elseL = if (e.otherwise.isNotEmpty()) stmt.reserveLabel("if.else") else null
        val endL = stmt.reserveLabel("if.end")
        stmt.conditionalBranch(c, thenL, elseL ?: endL)
        stmt.openReserved(thenL)
        val v1 = stmt.emitValue(e.then, branchSink(0))
        // The value is produced in the current block: the branch may have
        // left `if.then` through a jump (a loop, a label), so the phi must
        // name the block that actually produced the value.
        val thenBlock = if (v1 != null) b.block() else ""
        stmt.ensureTerminatedOr(endL)
        if (elseL != null) {
            stmt.openReserved(elseL)
            val v2 = stmt.emitValue(e.otherwise, branchSink(1))
            val elseBlock = if (v2 != null) b.block() else ""
            stmt.ensureTerminatedOr(endL)
            stmt.openReserved(endL)
            // A null side means that branch leaves through a terminator (a
            // `return@` or a `break`): the value of the expression is the
            // live side's, and no phi is needed.
            return when {
                e.type.kind == TypeKind.UNIT -> IrValue("", IrType.Void)
                v1 == null -> v2 ?: IrValue("", IrType.Void)
                v2 == null -> v1
                else -> b.phi(
                    if (e.type.kind == TypeKind.STRUCT) IrType.Ptr else TypeMapper.ir(e.type),
                    listOf(v1 to thenBlock, v2 to elseBlock),
                )
            }
        }
        stmt.openReserved(endL)
        return IrValue("", IrType.Void)
    }

    private fun emitWhenExpr(e: WhenExpr): IrValue {
        val subject = e.subject?.let { emit(it) }
        val cells = if (e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) stmt.traitBranchCellsFor(e) else null
        var branch = 0
        val pairs = stmt.whenFlow(subject, e.entries) { entry, endL ->
            val sink = cells?.getOrNull(branch++)?.let { it to e.type }
            val v = stmt.emitValue(entry.body, sink)
            stmt.ensureTerminatedOr(endL)
            v
        }
        return when {
            e.type.kind == TypeKind.UNIT -> IrValue("", IrType.Void)
            pairs.isNullOrEmpty() -> IrValue("", IrType.Void)
            else -> b.phi(
                if (e.type.kind == TypeKind.STRUCT) IrType.Ptr else TypeMapper.ir(e.type),
                pairs,
            )
        }
    }
}
