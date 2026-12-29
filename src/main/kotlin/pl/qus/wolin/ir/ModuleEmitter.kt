package pl.qus.wolin.ir

import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.AddrOf
import pl.qus.wolin.ast.ArrayAccess
import pl.qus.wolin.ast.ArrayLiteral
import pl.qus.wolin.ast.AsCast
import pl.qus.wolin.ast.AsmExpr
import pl.qus.wolin.ast.Assign
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.BlockStmt
import pl.qus.wolin.ast.BoolLit
import pl.qus.wolin.ast.BreakStmt
import pl.qus.wolin.ast.Call
import pl.qus.wolin.ast.ContinueStmt
import pl.qus.wolin.ast.DestructuringDecl
import pl.qus.wolin.ast.CpuRegister
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.DeferStmt
import pl.qus.wolin.ast.DynamicAddress
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.ExprStmt
import pl.qus.wolin.ast.FixedAddress
import pl.qus.wolin.ast.FixedArray
import pl.qus.wolin.ast.ForStmt
import pl.qus.wolin.ast.FreeClosureExpr
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.FunctionLit
import pl.qus.wolin.ast.GlobalDecl
import pl.qus.wolin.ast.IfExpr
import pl.qus.wolin.ast.IsCheck
import pl.qus.wolin.ast.IfStmt
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.LabelStmt
import pl.qus.wolin.ast.LocalDecl
import pl.qus.wolin.ast.Location
import pl.qus.wolin.ast.TupleLit
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.Program
import pl.qus.wolin.ast.ReturnAtStmt
import pl.qus.wolin.ast.ReturnStmt
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.StrBytesExpr
import pl.qus.wolin.ast.SliceExpr
import pl.qus.wolin.ast.Stmt
import pl.qus.wolin.ast.StructDecl
import pl.qus.wolin.ast.StringTemplate
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.ast.WhenExpr
import pl.qus.wolin.ast.WhenStmt
import pl.qus.wolin.ast.WhileStmt
import pl.qus.wolin.driver.Mangler
import pl.qus.wolin.sema.Symbol
import pl.qus.wolin.sema.ConstValue
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType
import pl.qus.wolin.sema.arrayLength
import pl.qus.wolin.sema.sizeOf
import pl.qus.wolin.sema.zeroFor as zeroConstFor

/**
 * Emits the whole module: the `target triple` line, the global section and
 * the functions, in that order.
 *
 * A file-scope variable without a fixed address becomes a module global
 * (D6). A fixed-address variable gets no value storage; the module carries
 * its address as a pointer constant in the `inttoptr` form every access uses.
 * Float and string constants that the [ExprEmitter] registers while the functions
 * are emitted join the same global section.
 */
/** Imported shared library export entry (slot 0..7, vector address $A010 + k*3). */
data class WlibImport(val slot: Int, val addr: Int)

class ModuleEmitter(
    private val b: IrBuilder = IrBuilder(),
    private val stackInterp: Boolean = false,
    private val defaultSection: String? = null,
    private val wlibImports: Map<String, WlibImport> = emptyMap(),
    private val enableOverlays: Boolean = true,
) {

    /** The name of the file's init function, set by [emitFile]. */
    var initFnName: String? = null
        private set

    /** Interpolation helpers this file calls. */
    var usedInterpHelpers: Set<String> = emptySet()
        private set

    /** Whether the file formats a float in a template. */
    var usesFloatInterpolation = false
        private set

    /**
     * The symbols the file's external functions are declared under: the
     * mangled names the module declares. A `--rust-map` entry names one of
     * these, so a map entry for a symbol the program does not declare is
     * a mistake the compiler can report.
     */
    var externalSymbols: Set<String> = emptySet()
        private set

    /** The program's struct declarations, for layouts and field offsets. */
    private var structs: List<StructDecl> = emptyList()

    /** Emits [program] with names mangled as `<mangledPrefix>.<symbol>`. */
    fun emitFile(program: Program, mangledPrefix: String): String {
        structs = program.structs
        val constants = mutableListOf<String>()
        val stmt = StmtEmitter(b, structs, program.heapClosureRuntime, enableOverlays = enableOverlays)
        stmt.expr = ExprEmitter(
            b, stmt, constants, mangledPrefix, program.resolved, program.globals, structs,
            program.vtables, program.traits, program.heapClosureRuntime, stackInterp,
            enableOverlays = enableOverlays,
        )

        emitGlobals(program, mangledPrefix, constants)
        emitVtables(program, mangledPrefix, constants)
        emitForeignDeclarations(program, mangledPrefix, constants)
        emitForeignGlobals(program, mangledPrefix, constants)

        val allFunctions = program.functions + program.monomorphizedFunctions
        if (enableOverlays && allFunctions.any { it.overlayId != null }) {
            val enterSym = "wolin.gui.overlay.procOvlEnter\$u8"
            val leaveSym = "wolin.gui.overlay.procOvlLeave\$u8"
            if (allFunctions.none { Mangler.functionSymbol(mangledPrefix, it) == enterSym } &&
                constants.none { it.startsWith("declare i8 @\"$enterSym\"") }
            ) {
                constants += "declare i8 @\"$enterSym\"(i8)"
            }
            if (allFunctions.none { Mangler.functionSymbol(mangledPrefix, it) == leaveSym } &&
                constants.none { it.startsWith("declare void @\"$leaveSym\"") }
            ) {
                constants += "declare void @\"$leaveSym\"(i8)"
            }
        }

        for (fn in allFunctions) {
            if (fn.typeParams.isNotEmpty()) continue
            if (fn.isInline && fn.params.any { it.type.kind == TypeKind.FUNCTION && it.type.receiverType != null }) continue
            val params = functionIrParams(fn)
            if (fn.isExternal) {
                // An external function's body lives outside the program, so
                // the module declares the symbol instead of defining it.
                // Whatever is linked in — a Rust archive, for instance —
                // provides the definition.
                emitExternalDeclaration(fn, params, mangledPrefix, constants)
                continue
            }
            val fixed = fn.fixedAddress
            if (fixed != null) {
                // A fixed-address function is a DECLARATION: the address
                // already belongs to something else — a KERNAL routine, for
                // instance. The spec emits it as a function whose body is the
                // ROM call, so a call site stays an ordinary call.
                emitFixedFunction(fn, fixed, params, mangledPrefix)
                continue
            }
            if (fn.isInterrupt && fn.isNaked) {
                b.startFunction(
                    Mangler.functionSymbol(mangledPrefix, fn),
                    TypeMapper.irReturn(fn.retType ?: Types.unit),
                    params,
                    attributes = listOf("naked"),
                )
                stmt.startFunction(mangledPrefix, params, program.globals, fn, program.visibleGlobals, isNaked = true)
                b.endFunction()
                continue
            }
            if (fn.isInterrupt && fn.returnAt.isNotEmpty() && !canEmitLeafIrq(fn)) {
                emitInterruptWithReturnAt(fn, params, program, mangledPrefix, constants, stmt)
                continue
            }
            val overlay = if (enableOverlays) fn.overlayId else null
            if (overlay != null) {
                emitOverlayFunction(fn, overlay, params, program, mangledPrefix, stmt)
                continue
            }
            val fnSym = Mangler.functionSymbol(mangledPrefix, fn)
            val wlibImp = if (!fn.isInline && !fn.isInterrupt && !fn.isNaked) wlibImports[fnSym] else null
            if (wlibImp != null) {
                emitWlibTrampoline(fnSym, TypeMapper.irReturn(fn.retType ?: Types.unit), params, wlibImp)
                continue
            }
            val attributes = functionAttributes(fn)
            b.startFunction(
                fnSym,
                TypeMapper.irReturn(fn.retType ?: Types.unit),
                params,
                attributes = attributes,
                section = effectiveSection(fn.section ?: defaultSection),
            )
            val sharedSelfPair = if (fn.isSharedTraitDefault) {
                params.first() to params.last()
            } else {
                null
            }
            val extThis = if (fn.receiverType != null) params.first() else null
            stmt.startFunction(
                mangledPrefix, params, program.globals, fn, program.visibleGlobals,
                thisValue = extThis,
                sharedSelfPair = sharedSelfPair,
            )
            b.endFunction()
        }
        // A method is an ordinary function with a hidden receiver pointer.
        // The receiver is the first parameter, so a call site passes the
        // struct storage address and the body reaches its fields through it.
        for (impl in program.impls) {
            for (fn in impl.methods) {
                if (fn.isInline && fn.params.any { it.type.kind == TypeKind.FUNCTION && it.type.receiverType != null }) continue
                val self = IrValue("%this", IrType.Ptr)
                val sretParam = if (fn.retType?.kind == TypeKind.STRUCT) {
                    listOf(IrValue("%__sret", IrType.Ptr))
                } else {
                    emptyList()
                }
                val params = listOf(self) + fn.params.map {
                    IrValue("%${it.name}", TypeMapper.irParam(it.type, it.isOut, it.isView, it.isVar))
                } + sretParam
                val retTy = TypeMapper.irReturn(fn.retType ?: Types.unit)
                val shared = fn.sharedDefaultTarget
                if (shared != null) {
                    b.startFunction(
                        Mangler.methodSymbol(mangledPrefix, fn),
                        retTy,
                        params,
                    )
                    val vtSym = vtableSymbol(mangledPrefix, fn.owner!!, shared.traitName)
                    val targetSym = Mangler.functionSymbol(shared.ownerPrefix, shared.sharedFn)
                    val forwardArgs = params + IrValue("@\"$vtSym\"", IrType.Ptr)
                    if (retTy == IrType.Void) {
                        b.tailCall(IrType.Void, targetSym, forwardArgs)
                        b.ret(null)
                    } else {
                        val res = b.tailCall(retTy, targetSym, forwardArgs)
                        b.ret(res)
                    }
                    b.endFunction()
                    continue
                }
                val methSym = Mangler.methodSymbol(mangledPrefix, fn)
                val wlibImp = if (!fn.isInline) wlibImports[methSym] else null
                if (wlibImp != null) {
                    emitWlibTrampoline(methSym, retTy, params, wlibImp)
                    continue
                }
                b.startFunction(
                    methSym,
                    retTy,
                    params,
                    attributes = functionAttributes(fn),
                    section = effectiveSection(fn.section ?: defaultSection),
                )
                stmt.startFunction(
                    mangledPrefix, params, program.globals, fn, program.visibleGlobals, self,
                )
                b.endFunction()
            }
        }
        // The function literals are their own functions, so they are emitted
        // after the file's functions: a module holds one function open at a
        // time.
        stmt.expr.lambda.emitCollected(program.globals, program.visibleGlobals)

        // The init function is emitted into the same builder, so it renders
        // with the module; the driver calls it before main, even when it
        // stores nothing.
        initFnName = GlobalInitEmitter(b, stmt.expr, structs).emitFile(program, mangledPrefix)
        stmt.expr.emitFnWrappers(b)

        // A drop calls the `T.drop` impl and `heapFree` directly. When either
        // lives in another module, this one declares it; `heapFree` is never
        // reached through a VarRef, so the foreign-declaration scan misses it.
        // REU pin/unpin/free may already be declared from call-site scanning.
        fun localSymbol(symbol: String): Boolean =
            if (mangledPrefix.isEmpty()) !symbol.contains('.')
            else symbol.startsWith("$mangledPrefix.")
        val declaredSymbols = constants
            .filter { it.startsWith("declare ") }
            .mapNotNull { Regex("@\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
            .toMutableSet()
        fun declareOnce(symbol: String, ret: String, args: String) {
            if (!localSymbol(symbol) && declaredSymbols.add(symbol)) {
                constants += "declare $ret @\"$symbol\"($args)"
            }
        }
        stmt.dropMethodSymbols.forEach { declareOnce(it, "void", "ptr") }
        stmt.dropFreeSymbols.forEach { declareOnce(it, "void", "i16") }
        stmt.dropPinSymbols.forEach { declareOnce(it, "i16", "i32") }
        stmt.dropUnpinSymbols.forEach { declareOnce(it, "void", "i32") }
        stmt.dropReuFreeSymbols.forEach { declareOnce(it, "i1", "i32") }
        stmt.dropRcRetainSymbols.forEach { declareOnce(it, "i16", "i16") }
        stmt.dropRcReleaseSymbols.forEach { declareOnce(it, "i1", "i16") }

        usedInterpHelpers = stmt.expr.usedInterpHelpers.toSet()
        usesFloatInterpolation = stmt.expr.usesFloatInterpolation
        externalSymbols = program.functions
            .filter { it.isExternal }
            .mapTo(mutableSetOf()) { Mangler.functionSymbol(mangledPrefix, it) }

        val sections = mutableListOf<String>()
        if (constants.isNotEmpty()) sections += constants.joinToString("\n")
        if (stmt.expr.helperDeclarations.isNotEmpty()) {
            sections += stmt.expr.helperDeclarations.joinToString("\n")
        }
        sections += b.render()
        return "target triple = \"mos-c64\"\n\n" + sections.joinToString("\n\n")
    }

    /**
     * The static vtable of every trait impl in this file, plus an external
     * declaration for a vtable another file defines. A vtable is a plain
     * array of code pointers; its slot order is the trait's method order,
     * which is also the order [ImplDecl.methods] was filled in.
     */
    private fun emitVtables(program: Program, prefix: String, constants: MutableList<String>) {
        for (vt in program.vtables) {
            val symbol = vtableSymbol(vt.prefix, vt.structName, vt.traitName)
            if (vt.prefix == prefix) {
                val methodEntries = vt.slots.mapIndexed { idx, method ->
                    val live = vt.liveMethodSlots
                    if (live == null || idx in live) {
                        "ptr @\"${Mangler.methodSymbol(prefix, method)}\""
                    } else {
                        "ptr null"
                    }
                }
                val superEntries = vt.superTraitNames.map { sup ->
                    val liveSupers = vt.liveSuperTraits
                    if (liveSupers == null || sup in liveSupers) {
                        "ptr @\"${vtableSymbol(prefix, vt.structName, sup)}\""
                    } else {
                        "ptr null"
                    }
                }
                val entries = (methodEntries + superEntries).joinToString(", ")
                constants += "@\"$symbol\" = constant [${vt.arity} x ptr] [$entries]"
            } else {
                constants += "@\"$symbol\" = external constant [${vt.arity} x ptr]"
            }
        }
    }

    /** The module globals: every file-scope variable without a fixed address. */
    private fun emitGlobals(program: Program, prefix: String, constants: MutableList<String>) {
        // String literals referenced by global initialisers: one private
        // NUL-terminated array per distinct (section, byte sequence) pair.
        // Propagating a global's explicit non-BSS/non-ZP `@section(...)`
        // keeps overlay tables (`@section(".ovl2") const val ...: string[N]`)
        // self-contained without leaking string payloads into resident `.rodata`
        // or creating cross-overlay references across `NOCROSSREFS`.
        val stringConstants = LinkedHashMap<Pair<String?, String>, String>()
        fun stringSectionFor(g: GlobalDecl): String? {
            val sec = effectiveSection(g.section) ?: return null
            if (sec == ".bss" || sec.startsWith(".bss.") ||
                sec == ".noinit" || sec.startsWith(".noinit.") ||
                sec.startsWith(".zp.")
            ) {
                return null
            }
            return sec
        }
        fun stringPointer(bytes: ByteArray, section: String? = null): String {
            val key = section to bytes.contentToString()
            return stringConstants.getOrPut(key) {
                val name = "@str_g_${stringConstants.size}"
                val chars = bytes.joinToString("") { llvmEscapeByte(it.toInt() and 0xFF) }
                constants += if (section != null) {
                    "$name = private constant [${bytes.size + 1} x i8] c\"$chars\\00\", section \"$section\""
                } else {
                    "$name = private unnamed_addr constant [${bytes.size + 1} x i8] c\"$chars\\00\""
                }
                name
            }
        }
        for (g in program.globals) {
            if (g.enumValue != null) continue
            // A scalar `const` is inlined at every use: it has no storage.
            // A `const` array lives in `.rodata` (`constant`) so it can be indexed.
            if (g.isConst && g.type.kind != TypeKind.ARRAY) continue
            val location = g.location
            if (location is FixedAddress || location is FixedArray) {
                constants += fixedGlobalLine(prefix, g, location)
                continue
            }
            // A CPU flag variable has no storage: it is the register itself.
            if (location is CpuRegister) continue
            // A trait value or typed function closure is a 4-byte cell.
            if (g.type.kind == TypeKind.TRAIT || g.type.kind == TypeKind.FUNCTION) {
                constants += placedGlobal(g, isZeroInit = true, "@\"$prefix.${g.name}\" = global [4 x i8] zeroinitializer")
                continue
            }
            // A string global is a pointer slot; the pointer points at the
            // literal's private byte array. It is fully initialised in the
            // data section, even when the initialiser names an earlier
            // global: the folded value is the same pointer.
            if (g.type.kind == TypeKind.STRING) {
                val strSec = stringSectionFor(g)
                val init = (g.constValue as? ConstValue.StringValue)
                    ?.let { stringPointer(it.bytes, strSec) } ?: "null"
                constants += placedGlobal(g, isZeroInit = init == "null", "@\"$prefix.${g.name}\" = global ptr $init")
                continue
            }
            if (g.type.kind == TypeKind.STRUCT) {
                val size = structOf(g.type).size
                constants += placedGlobal(g, isZeroInit = true, "@\"$prefix.${g.name}\" = global [$size x i8] zeroinitializer")
                continue
            }
            if (g.type.kind == TypeKind.ARRAY) {
                val ety = g.type.elementType ?: throw error("Array ${g.name} has no element type")
                val count = arrayCount(g.type)
                val aggregate = g.constValue
                if (aggregate is ConstValue.StringArrayValue) {
                    val strSec = stringSectionFor(g)
                    val entries = (0 until count).joinToString(", ") { i ->
                        val value = aggregate.elements.getOrNull(i)
                        if (value is ConstValue.StringValue) "ptr ${stringPointer(value.bytes, strSec)}" else "ptr null"
                    }
                    val linkage = if (g.isConst) "constant" else "global"
                    constants += placedGlobal(
                        g,
                        isZeroInit = false,
                        "@\"$prefix.${g.name}\" = $linkage [$count x ptr] [$entries]",
                    )
                    continue
                }
                if (aggregate is ConstValue.StructArrayValue) {
                    val strSec = stringSectionFor(g)
                    constants += emitStructTable(prefix, g, count, aggregate) { bytes ->
                        stringPointer(bytes, strSec)
                    }
                    continue
                }
                if (ety.kind == TypeKind.STRUCT) {
                    val size = structOf(ety).size
                    constants += placedGlobal(
                        g,
                        isZeroInit = true,
                        "@\"$prefix.${g.name}\" = global [$count x [$size x i8]] zeroinitializer",
                    )
                    continue
                }
                val ty = TypeMapper.ir(ety).llvmName()
                val body = when (val v = g.constValue) {
                    is ConstValue.ArrayValue -> if (v.elements.isNotEmpty()) v.spelling else "zeroinitializer"
                    else -> "zeroinitializer"
                }
                if (ety.kind == TypeKind.TRAIT || ety.kind == TypeKind.FUNCTION) {
                    constants += placedGlobal(
                        g,
                        isZeroInit = true,
                        "@\"$prefix.${g.name}\" = global [$count x [4 x i8]] zeroinitializer",
                    )
                    continue
                }
                val linkage = if (g.isConst) "constant" else "global"
                constants += placedGlobal(
                    g,
                    isZeroInit = body == "zeroinitializer",
                    "@\"$prefix.${g.name}\" = $linkage [$count x $ty] $body",
                )
                continue
            }
            // A pure-literal initialiser is static data; one that references
            // something else (an earlier global, a function) cannot be a
            // constant expression, so the global is zero-initialised and the
            // file's init function stores the folded value before main.
            val init = g.init?.let {
                if (referencesAnotherEntity(it, program.resolved)) zeroFor(TypeMapper.ir(g.type))
                else g.constValue!!.spelling
            } ?: zeroFor(TypeMapper.ir(g.type))
            val isZero = init == "0" || init == "0.0" || init == "false" || init == "null"
            constants += placedGlobal(g, isZeroInit = isZero, "@\"$prefix.${g.name}\" = global ${TypeMapper.ir(g.type).llvmName()} $init")
        }
    }

    private fun structContainsPointer(type: WolinType): Boolean {
        val decl = structOf(type)
        return decl.fields.any { field ->
            field.type.kind == TypeKind.STRING ||
                (field.type.kind == TypeKind.STRUCT && structContainsPointer(field.type))
        }
    }

    private fun structFieldTypeName(type: WolinType): String = when (type.kind) {
        TypeKind.STRING -> "ptr"
        TypeKind.STRUCT -> packedStructType(structOf(type))
        else -> TypeMapper.ir(type).llvmName()
    }

    private fun packedStructType(decl: StructDecl): String {
        val parts = mutableListOf<String>()
        var offset = 0
        for (member in decl.members) {
            when (member) {
                is Ast.StructMember.Pad -> {
                    parts += "[${member.bytes} x i8]"
                    offset += member.bytes
                }
                is Ast.StructMember.Field -> {
                    val field = member.decl
                    val target = decl.fieldOffsets[field.name] ?: offset
                    if (target > offset) parts += "[${target - offset} x i8]"
                    parts += structFieldTypeName(field.type)
                    offset = target + emitterTypeSize(field.type)
                }
            }
        }
        if (offset < decl.size) parts += "[${decl.size - offset} x i8]"
        return "<{ ${parts.joinToString(", ")} }>"
    }

    private fun emitterTypeSize(type: WolinType): Int = when (type.kind) {
        TypeKind.STRUCT -> structOf(type).size
        else -> sizeOf(type)
    }

    private fun emitStructTable(
        prefix: String,
        g: GlobalDecl,
        count: Int,
        table: ConstValue.StructArrayValue,
        stringPointer: (ByteArray) -> String,
    ): String {
        val decl = structOf(g.type.elementType!!)
        val linkage = if (g.isConst) "constant" else "global"
        if (!structContainsPointer(g.type.elementType!!)) {
            val rows = (0 until count).map { idx ->
                val element = table.elements.getOrNull(idx)
                val bytes = ByteArray(decl.size)
                if (element != null) writeStructBytes(bytes, 0, decl, element)
                val body = bytes.joinToString(", ") { "i8 ${it.toInt() and 0xff}" }
                "[${bytes.size} x i8] [$body]"
            }
            return placedGlobal(
                g,
                isZeroInit = false,
                "@\"$prefix.${g.name}\" = $linkage [$count x [${decl.size} x i8]] [${rows.joinToString(", ")}]",
            )
        }
        val ty = packedStructType(decl)
        val rows = (0 until count).map { idx ->
            val element = table.elements.getOrNull(idx)
            val value = if (element != null) structValueBody(decl, element, stringPointer) else "<{ ${zeroAggregateFields(decl)} }>"
            "$ty $value"
        }
        return placedGlobal(
            g,
            isZeroInit = false,
            "@\"$prefix.${g.name}\" = $linkage [$count x $ty] [${rows.joinToString(", ")}]",
        )
    }

    private fun zeroAggregateFields(decl: StructDecl): String {
        val parts = mutableListOf<String>()
        var offset = 0
        for (member in decl.members) {
            when (member) {
                is Ast.StructMember.Pad -> {
                    parts += "[${member.bytes} x i8] zeroinitializer"
                    offset += member.bytes
                }
                is Ast.StructMember.Field -> {
                    val field = member.decl
                    val target = decl.fieldOffsets[field.name] ?: offset
                    if (target > offset) parts += "[${target - offset} x i8] zeroinitializer"
                    parts += zeroFieldValue(field.type)
                    offset = target + emitterTypeSize(field.type)
                }
            }
        }
        if (offset < decl.size) parts += "[${decl.size - offset} x i8] zeroinitializer"
        return parts.joinToString(", ")
    }

    private fun zeroFieldValue(type: WolinType): String = when (type.kind) {
        TypeKind.STRING -> "ptr null"
        TypeKind.STRUCT -> {
            val decl = structOf(type)
            packedStructType(decl) + " <{ " + zeroAggregateFields(decl) + " }>"
        }
        TypeKind.FLOAT -> "float 0.0"
        TypeKind.BOOL -> "i1 false"
        else -> "${TypeMapper.ir(type).llvmName()} 0"
    }

    private fun structValueBody(
        decl: StructDecl,
        value: ConstValue.StructValue,
        stringPointer: (ByteArray) -> String,
    ): String {
        val parts = mutableListOf<String>()
        var offset = 0
        var fieldIndex = 0
        for (member in decl.members) {
            when (member) {
                is Ast.StructMember.Pad -> {
                    parts += "[${member.bytes} x i8] zeroinitializer"
                    offset += member.bytes
                }
                is Ast.StructMember.Field -> {
                    val field = member.decl
                    val target = decl.fieldOffsets[field.name] ?: offset
                    if (target > offset) parts += "[${target - offset} x i8] zeroinitializer"
                    val v = value.fields.getOrNull(fieldIndex) ?: zeroConstFor(field.type)
                    parts += fieldValueSpelling(field.type, v, stringPointer)
                    fieldIndex++
                    offset = target + emitterTypeSize(field.type)
                }
            }
        }
        if (offset < decl.size) parts += "[${decl.size - offset} x i8] zeroinitializer"
        return "<{ ${parts.joinToString(", ")} }>"
    }

    private fun fieldValueSpelling(
        type: WolinType,
        value: ConstValue,
        stringPointer: (ByteArray) -> String,
    ): String = when (type.kind) {
        TypeKind.STRING -> when (value) {
            is ConstValue.StringValue -> "ptr ${stringPointer(value.bytes)}"
            is ConstValue.NullValue -> "ptr null"
            else -> error("Bad string const field value $value")
        }
        TypeKind.STRUCT -> {
            val decl = structOf(type)
            val sv = value as? ConstValue.StructValue
                ?: error("Bad struct const field value $value")
            packedStructType(decl) + " " + structValueBody(decl, sv, stringPointer)
        }
        TypeKind.FLOAT -> "float ${constSpelling(value)}"
        TypeKind.BOOL -> "i1 ${constSpelling(value)}"
        else -> "${TypeMapper.ir(type).llvmName()} ${constSpelling(value)}"
    }

    private fun constSpelling(value: ConstValue): String = when (value) {
        is ConstValue.IntValue -> value.spelling
        is ConstValue.FloatValue -> value.spelling
        is ConstValue.BoolValue -> value.spelling
        else -> error("Unsupported const field value $value")
    }

    private fun writeStructBytes(bytes: ByteArray, base: Int, decl: StructDecl, value: ConstValue.StructValue) {
        var offset = 0
        var fieldIndex = 0
        for (member in decl.members) {
            when (member) {
                is Ast.StructMember.Pad -> offset += member.bytes
                is Ast.StructMember.Field -> {
                    val field = member.decl
                    val target = decl.fieldOffsets[field.name] ?: offset
                    val v = value.fields.getOrNull(fieldIndex) ?: zeroConstFor(field.type)
                    writeFieldBytes(bytes, base + target, field.type, v)
                    fieldIndex++
                    offset = target + emitterTypeSize(field.type)
                }
            }
        }
    }

    private fun writeFieldBytes(bytes: ByteArray, at: Int, type: WolinType, value: ConstValue) {
        when (type.kind) {
            TypeKind.STRUCT -> {
                val decl = structOf(type)
                writeStructBytes(bytes, at, decl, value as ConstValue.StructValue)
            }
            TypeKind.STRING -> Unit
            else -> {
                val size = emitterTypeSize(type)
                val bits: Long = when (value) {
                    is ConstValue.IntValue -> value.bits
                    is ConstValue.BoolValue -> if (value.value) 1L else 0L
                    is ConstValue.FloatValue -> value.value.toFloat().toRawBits().toLong()
                    else -> 0L
                }
                for (i in 0 until size) {
                    bytes[at + i] = ((bits ushr (8 * i)) and 0xff).toByte()
                }
            }
        }
    }

    /**
     * Emits an overlay function as an internal body in its `.ovlN` section
     * plus a resident wrapper that enters and leaves the overlay around the
     * body call. Callers outside the same overlay/module call the wrapper.
     */
    private fun emitOverlayFunction(
        fn: FunDecl,
        overlay: Int,
        params: List<IrValue>,
        program: Program,
        mangledPrefix: String,
        stmt: StmtEmitter,
    ) {
        val symbol = Mangler.functionSymbol(mangledPrefix, fn)
        val bodySymbol = "${symbol}__ovl_body"
        val retTy = TypeMapper.irReturn(fn.retType ?: Types.unit)
        b.startFunction(
            bodySymbol,
            retTy,
            params,
            linkage = "internal",
            attributes = listOf("noinline"),
            section = fn.section ?: defaultSection,
        )
        stmt.startFunction(mangledPrefix, params, program.globals, fn, program.visibleGlobals)
        b.endFunction()

        b.startFunction(
            symbol,
            retTy,
            params,
            attributes = listOf("noinline"),
        )
        val idValue = IrValue(overlay.toString(), IrType.I8)
        val prev = b.call(IrType.I8, "wolin.gui.overlay.procOvlEnter\$u8", listOf(idValue))
        val result = if (retTy == IrType.Void) {
            b.callVoid(bodySymbol, params)
            null
        } else {
            b.call(retTy, bodySymbol, params)
        }
        b.callVoid("wolin.gui.overlay.procOvlLeave\$u8", listOf(prev))
        b.ret(result)
        b.endFunction()
    }

    /**
     * Emits a 6-byte resident naked trampoline stub for a function or method
     * exported by a `.wlib` shared library: calls the kernel's zero-spill
     * dispatcher at `$0966` with inline `.byte slot; .word vecAddr`. All
     * arguments (`A`, `X`, `Y`, `__rc0..__rc31`, soft stack) pass straight
     * through with zero prologue/epilogue or spill overhead. Uncalled stubs
     * are dead-stripped by LTO.
     */
    private fun emitWlibTrampoline(
        symbol: String,
        retTy: IrType,
        params: List<IrValue>,
        imp: WlibImport,
    ) {
        b.startFunction(symbol, retTy, params, attributes = listOf("naked", "noinline"))
        b.instr(
            IrType.Void,
            "call void asm sideeffect \"jsr 2406\\0A.byte ${imp.slot}\\0A.word ${imp.addr}\", \"\"()",
        )
        b.unreachable()
        b.endFunction()
    }

    private fun isOverlaySection(section: String): Boolean =
        section.length == 5 && section.startsWith(".ovl") && section[4] in '0'..'7'

    private fun effectiveSection(section: String?): String? =
        if (!enableOverlays && section != null && isOverlaySection(section)) null else section

    /** Appends `@section`, `@zeropage`, and `@align` attributes to an LLVM global definition. */
    private fun placedGlobal(g: GlobalDecl, isZeroInit: Boolean, decl: String): String {
        val explicitSec = effectiveSection(g.section)
        val sec = when {
            explicitSec != null -> explicitSec
            g.isZeroPage && g.isConst -> ".zp.rodata"
            g.isZeroPage && isZeroInit -> ".zp.bss"
            g.isZeroPage -> ".zp.data"
            else -> null
        }
        val secAttr = sec?.let { ", section \"$it\"" } ?: ""
        val alignAttr = g.align?.let { ", align $it" } ?: ""
        return decl + secAttr + alignAttr
    }

    /**
     * The `declare` statements for the globals of other modules this one
     * uses: a global of another file is declared here, because its
     * definition lives in the other module.
     */
    private fun foreignGlobalType(type: WolinType): String = when {
        type.kind == TypeKind.STRUCT -> "[${structOf(type).size} x i8]"
        type.kind == TypeKind.TRAIT || type.kind == TypeKind.FUNCTION -> "[4 x i8]"
        type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.STRUCT -> {
            val ety = type.elementType!!
            val decl = structOf(ety)
            if (structContainsPointer(ety)) {
                "[${arrayCount(type)} x ${packedStructType(decl)}]"
            } else {
                "[${arrayCount(type)} x [${decl.size} x i8]]"
            }
        }
        type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.STRING ->
            "[${arrayCount(type)} x ptr]"
        type.kind == TypeKind.ARRAY && (type.elementType?.kind == TypeKind.TRAIT || type.elementType?.kind == TypeKind.FUNCTION) ->
            "[${arrayCount(type)} x [4 x i8]]"
        type.kind == TypeKind.ARRAY ->
            "[${arrayCount(type)} x ${TypeMapper.ir(type.elementType!!).llvmName()}]"
        else -> TypeMapper.ir(type).llvmName()
    }

    private fun emitForeignGlobals(program: Program, prefix: String, constants: MutableList<String>) {
        val emitted = mutableSetOf<String>()
        for (foreign in program.visibleGlobals) {
            if (foreign.decl.enumValue != null) continue
            // A scalar `const` is inlined at every use: it has no storage.
            if (foreign.decl.isConst && foreign.decl.type.kind != TypeKind.ARRAY) continue
            if (foreign.decl.location is FixedAddress || foreign.decl.location is FixedArray) continue
            // A CPU flag variable has no storage: it is the register itself.
            if (foreign.decl.location is CpuRegister) continue
            val name = "${foreign.prefix}.${foreign.decl.name}"
            if (!emitted.add(name)) continue
            val ty = foreignGlobalType(foreign.decl.type)
            val linkage = if (foreign.decl.isConst) "external constant" else "external global"
            constants += "@$name = $linkage $ty"
        }
        // An inlined higher-order function from another file can reference
        // file-scope globals of its defining module even if the caller didn't
        // import them directly.
        for ((ref, refOwnerPrefix) in collectProgramVarRefs(program)) {
            val sym = program.resolved[ref] as? Symbol.DataSymbol ?: continue
            val effectivePrefix = sym.prefix.ifEmpty { refOwnerPrefix }
            if (sym.lambdaDepth != 0 || effectivePrefix.isEmpty() || effectivePrefix == prefix) continue
            if (sym.enumValue != null) continue
            if (sym.isConst && sym.type.kind != TypeKind.ARRAY) continue
            if (sym.location is FixedAddress || sym.location is FixedArray) continue
            if (sym.location is CpuRegister) continue
            val name = "$effectivePrefix.${ref.name}"
            if (!emitted.add(name)) continue
            val ty = foreignGlobalType(sym.type)
            val linkage = if (sym.isConst) "external constant" else "external global"
            constants += "@$name = $linkage $ty"
        }
    }

    /**
     * The `declare` statements for the functions of other modules this one
     * calls.
     *
     * A module that calls into another module declares the function it
     * calls: the definition lives in the other module's object file, and the
     * declaration gives the call a signature to compile against.
     */
    private fun emitForeignDeclarations(program: Program, prefix: String, constants: MutableList<String>) {
        val foreign = linkedMapOf<String, FunDecl>()
        val extCalls = mutableListOf<Pair<FunDecl, String>>()
        val refs = collectProgramVarRefs(program, extCalls)
        for ((ref, refOwnerPrefix) in refs) {
            val symbol = program.resolved[ref] as? Symbol.FunSymbol ?: continue
            // The owner bridge is emitted as a pointer conversion, not a call.
            if (symbol.decl.isExternal &&
                (symbol.decl.name == "__ownFromUword" || symbol.decl.name == "__reuOwnFromUword" ||
                    symbol.decl.name == "__rcFromUword")
            ) continue
            val effectivePrefix = symbol.prefix.ifEmpty { refOwnerPrefix }
            if (effectivePrefix == prefix || effectivePrefix.isEmpty()) continue
            foreign[Mangler.functionSymbol(effectivePrefix, symbol.decl)] = symbol.decl
        }
        for ((extFn, effectivePrefix) in extCalls) {
            if (effectivePrefix == prefix || effectivePrefix.isEmpty()) continue
            foreign[Mangler.functionSymbol(effectivePrefix, extFn)] = extFn
        }
        program.heapClosureRuntime?.let { rt ->
            for (sym in listOf(rt.allocEnv, rt.freeEnv, rt.boxAlloc, rt.boxRetain, rt.boxRelease)) {
                if (sym.prefix != prefix && sym.prefix.isNotEmpty()) {
                    foreign[Mangler.functionSymbol(sym.prefix, sym.decl)] = sym.decl
                }
            }
        }
        for (impl in program.impls) {
            for (fn in impl.methods) {
                if (fn.isInline && fn.params.any { it.type.kind == TypeKind.FUNCTION && it.type.receiverType != null }) continue
                val shared = fn.sharedDefaultTarget ?: continue
                if (shared.ownerPrefix != prefix && shared.ownerPrefix.isNotEmpty()) {
                    foreign[Mangler.functionSymbol(shared.ownerPrefix, shared.sharedFn)] = shared.sharedFn
                }
            }
        }
        for ((name, fn) in foreign) {
            val ret = TypeMapper.irReturn(fn.retType ?: Types.unit).llvmName()
            val params = functionIrParams(fn).joinToString(", ") { p ->
                "${p.type.llvmName()} ${p.name}"
            }
            constants += "declare $ret @\"$name\"($params)"
        }
        // A method of another file needs a declaration with the hidden
        // receiver: its definition lives in the module that owns the struct.
        for (binding in program.methods) {
            if (binding.prefix == prefix || binding.prefix.isEmpty()) continue
            val fn = binding.decl
            val ret = TypeMapper.irReturn(fn.retType ?: Types.unit).llvmName()
            val sretParam = if (fn.retType?.kind == TypeKind.STRUCT) listOf("ptr %__sret") else emptyList()
            val params = (listOf("ptr %this") + fn.params.map { p ->
                "${TypeMapper.irParam(p.type, p.isOut, p.isView, p.isVar).llvmName()} %${p.name}"
            } + sretParam).joinToString(", ")
            constants += "declare $ret @\"${Mangler.methodSymbol(binding.prefix, fn)}\"($params)"
        }
    }

    private fun collectProgramVarRefs(
        program: Program,
        extOut: MutableList<Pair<FunDecl, String>>? = null,
    ): List<Pair<VarRef, String>> {
        val refs = mutableListOf<Pair<VarRef, String>>()
        val visitedInlines = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<FunDecl, Boolean>())
        val visitedDefaults = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Expr, Boolean>())
        for (g in program.globals) g.init?.let { collectVarRefs(it, refs, visitedInlines, visitedDefaults, "", extOut) }
        for (fn in (program.functions + program.monomorphizedFunctions)) {
            if (fn.typeParams.isNotEmpty()) continue
            if (fn.isInline && fn.params.any { it.type.kind == TypeKind.FUNCTION && it.type.receiverType != null }) continue
            for (stmt in fn.body) collectStmtVarRefs(stmt, refs, visitedInlines, visitedDefaults, "", extOut)
        }
        for (impl in program.impls) for (fn in impl.methods) {
            if (fn.sharedDefaultTarget != null) continue
            for (stmt in fn.body) collectStmtVarRefs(stmt, refs, visitedInlines, visitedDefaults, "", extOut)
        }
        return refs
    }

    /** Every variable reference in [expr], paired with its enclosing inlined module prefix. */
    private fun collectVarRefs(
        expr: Expr,
        out: MutableList<Pair<VarRef, String>>,
        visitedInlines: MutableSet<FunDecl>,
        visitedDefaults: MutableSet<Expr>,
        ownerPrefix: String,
        extOut: MutableList<Pair<FunDecl, String>>? = null,
    ) {
        when (expr) {
            is VarRef -> out += expr to ownerPrefix
            is UnaryOp -> collectVarRefs(expr.operand, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is BinaryOp -> {
                collectVarRefs(expr.left, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                collectVarRefs(expr.right, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            }
            is Call -> {
                val calleeExpr = expr.callee
                if (expr.inlinedCallee == null) {
                    collectVarRefs(calleeExpr, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                    expr.resolvedExtension?.let { extFn ->
                        extOut?.add(extFn to expr.extensionPrefix.ifEmpty { ownerPrefix })
                    }
                } else if (calleeExpr is MemberAccess) {
                    collectVarRefs(calleeExpr.receiver, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                }
                expr.args.forEach { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                if (expr.defaultArgs.isNotEmpty()) {
                    val defOwner = expr.defaultOwnerPrefix.ifEmpty { ownerPrefix }
                    expr.defaultArgs.forEach { (_, defExpr) ->
                        if (visitedDefaults.add(defExpr)) {
                            collectVarRefs(defExpr, out, visitedInlines, visitedDefaults, defOwner, extOut)
                        }
                    }
                }
                val inlined = expr.inlinedCallee
                if (inlined != null && visitedInlines.add(inlined)) {
                    val calleeOwner = expr.inlinedCalleePrefix.ifEmpty { ownerPrefix }
                    inlined.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, calleeOwner, extOut) }
                }
            }
            is ArrayAccess -> {
                collectVarRefs(expr.array, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                collectVarRefs(expr.index, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            }
            is Assign -> {
                collectVarRefs(expr.target, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                collectVarRefs(expr.value, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            }
            is IfExpr -> {
                collectVarRefs(expr.cond, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                expr.then.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                expr.otherwise.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            }
            is WhenExpr -> {
                expr.subject?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                expr.entries.forEach { entry ->
                    entry.conditions.forEach { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                    entry.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                }
            }
            is MemberAccess -> collectVarRefs(expr.receiver, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is IsCheck -> collectVarRefs(expr.value, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is AsCast -> collectVarRefs(expr.value, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is FunctionLit -> expr.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            is Convert -> collectVarRefs(expr.value, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is AsmExpr -> expr.args.forEach { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            is AddrOf -> collectVarRefs(expr.target, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is SliceExpr -> {
                collectVarRefs(expr.array, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                collectVarRefs(expr.offset, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            }
            is StrBytesExpr -> collectVarRefs(expr.value, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is RotateExpr -> {
                collectVarRefs(expr.value, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                expr.count?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            }
            is JoinWordsExpr -> {
                collectVarRefs(expr.hi, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                collectVarRefs(expr.lo, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            }
            is FreeClosureExpr -> collectVarRefs(expr.target, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is StringTemplate -> expr.parts.forEach {
                if (it is Ast.StringTemplate.Value) collectVarRefs(it.expr, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            }
            is TupleLit -> expr.elements.forEach { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            else -> Unit
        }
    }

    /** Every variable reference in [stmt], paired with its enclosing inlined module prefix. */
    private fun collectStmtVarRefs(
        stmt: Stmt,
        out: MutableList<Pair<VarRef, String>>,
        visitedInlines: MutableSet<FunDecl>,
        visitedDefaults: MutableSet<Expr>,
        ownerPrefix: String,
        extOut: MutableList<Pair<FunDecl, String>>? = null,
    ) {
        when (stmt) {
            is LocalDecl -> {
                (stmt.location as? DynamicAddress)?.expr?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                stmt.init?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            }
            is DestructuringDecl -> stmt.init?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            is ExprStmt -> collectVarRefs(stmt.expr, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
            is DeferStmt -> stmt.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            is BlockStmt -> stmt.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            is IfStmt -> {
                collectVarRefs(stmt.cond, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                stmt.then.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                stmt.otherwise.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            }
            is WhileStmt -> {
                collectVarRefs(stmt.cond, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                stmt.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            }
            is ForStmt -> {
                collectVarRefs(stmt.start, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                collectVarRefs(stmt.end, out, visitedInlines, visitedDefaults, ownerPrefix, extOut)
                stmt.step?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                stmt.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            }
            is ReturnStmt -> stmt.value?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
            is WhenStmt -> {
                stmt.subject?.let { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                stmt.entries.forEach { entry ->
                    entry.conditions.forEach { collectVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                    entry.body.forEach { collectStmtVarRefs(it, out, visitedInlines, visitedDefaults, ownerPrefix, extOut) }
                }
            }
            else -> Unit
        }
    }

    /**
     * A fixed-address variable owns no value storage; the module carries its
     * address as a pointer constant in the `inttoptr` form every access uses.
     */
    private fun fixedGlobalLine(prefix: String, g: GlobalDecl, location: Location): String {
        val element = if (g.type.kind == TypeKind.ARRAY)
            g.type.elementType ?: throw error("Array ${g.name} has no element type")
        else g.type
        val ptrTy = pointerType(element)
        val address = when (location) {
            is FixedAddress -> location.address
            is FixedArray -> location.address
            else -> throw error("Unsupported location $location")
        }
        return "@\"$prefix.${g.name}\" = global $ptrTy inttoptr (i64 $address to $ptrTy)"
    }

    /**
     * The declaration of an external function.
     *
     * The symbol is named `<prefix>.<name>`, the same name the file's own
     * functions get, so a call site is an ordinary call. The definition
     * comes from whatever is linked into the program; a `--rust-map` entry
     * aliases it to the name the linked object actually defines.
     */
    private fun emitExternalDeclaration(
        fn: pl.qus.wolin.ast.FunDecl,
        params: List<IrValue>,
        prefix: String,
        constants: MutableList<String>,
    ) {
        val ret = TypeMapper.irReturn(fn.retType ?: Types.unit).llvmName()
        val args = params.joinToString(", ") { "${it.type.llvmName()} ${it.name}" }
        constants += "declare $ret @\"${Mangler.functionSymbol(prefix, fn)}\"($args)"
    }

    private fun functionAttributes(fn: FunDecl): List<String> = buildList {
        if (fn.isInline) add("alwaysinline")
        if (fn.isNoinline || fn.section != null) add("noinline")
        if (fn.isInterrupt && fn.returnAt.isEmpty()) add("interrupt")
    }

    /**
     * Emits an `interrupt fun` that contains `return@<address>` sites as an
     * internal `"interrupt"` body behind a `naked` trampoline.
     *
     * The `"interrupt"` body saves and restores `A`, `X`, `Y`, `__rc0`/`__rc1`,
     * and every `__rc*` clobbered by the handler or its callees, then returns via
     * `rti` to the trampoline. The trampoline leaves the original entry stack
     * intact and either jumps directly to the single target address or dispatches
     * among `rti` and each `return@<address>` target.
     */
    private fun emitInterruptWithReturnAt(
        fn: FunDecl,
        params: List<IrValue>,
        program: Program,
        mangledPrefix: String,
        constants: MutableList<String>,
        stmt: StmtEmitter,
    ) {
        val symbol = Mangler.functionSymbol(mangledPrefix, fn)
        val bodySymbol = "$symbol.__body"
        val safeId = symbol.replace(Regex("[^A-Za-z0-9_]"), "_")
        val distinctAddresses = fn.returnAt.map { it.address }.distinct()
        val hasRti = hasPlainReturnOrFallthrough(fn.body)
        val exits = buildList<Int?> {
            if (hasRti) add(null)
            distinctAddresses.forEach { add(it) }
        }
        val targetGlobal = if (exits.size > 1) "$symbol.__irq_target" else null
        if (targetGlobal != null) {
            constants += "@\"$targetGlobal\" = internal global i8 0"
        }
        val plainReturnIndex = if (hasRti) 0 else null
        val addressIndices = distinctAddresses.withIndex().associate { (i, addr) ->
            addr to (i + if (hasRti) 1 else 0)
        }
        val dispatch = IrqExitDispatch(targetGlobal, plainReturnIndex, addressIndices)
        val bodyAttrs = buildList {
            add("interrupt")
            if (fn.isNoinline) add("noinline")
        }
        b.startFunction(
            bodySymbol,
            IrType.Void,
            params,
            linkage = "internal",
            attributes = bodyAttrs,
        )
        stmt.startFunction(mangledPrefix, params, program.globals, fn, program.visibleGlobals, irqDispatch = dispatch)
        b.endFunction()

        b.startFunction(
            symbol,
            IrType.Void,
            params,
            attributes = listOf("naked"),
        )
        emitIrqTrampoline(safeId, bodySymbol, targetGlobal, exits)
        b.endFunction()
    }

    private fun emitIrqTrampoline(
        safeId: String,
        bodySymbol: String,
        targetGlobal: String?,
        exits: List<Int?>,
    ) {
        val afterLabel = ".L__wolin_irq_${safeId}_after"
        val lines = mutableListOf(
            "lda #>($afterLabel)",
            "pha",
            "lda #<($afterLabel)",
            "pha",
            "php",
            "jmp \${0:c}",
            "$afterLabel:",
        )
        if (exits.size == 1) {
            val hex = exits.single()!!.toString(16).padStart(4, '0')
            lines += "jmp \$\$$hex"
            b.instr(
                IrType.Void,
                "call void asm sideeffect \"${lines.joinToString("\\0A")}\", \"s\"(ptr @\"$bodySymbol\")",
            )
        } else {
            lines += "pha"
            lines += "lda \${1:c}"
            for (i in 0 until exits.lastIndex) {
                val nextLabel = ".L__wolin_irq_${safeId}_chk_${i + 1}"
                if (i > 0) lines += "cmp #$i"
                lines += "bne $nextLabel"
                lines += "pla"
                lines += irqExitInstruction(exits[i])
                lines += "$nextLabel:"
            }
            lines += "pla"
            lines += irqExitInstruction(exits.last())
            b.instr(
                IrType.Void,
                "call void asm sideeffect \"${lines.joinToString("\\0A")}\", \"s,s\"(ptr @\"$bodySymbol\", ptr @\"$targetGlobal\")",
            )
        }
        b.unreachable()
    }

    private fun irqExitInstruction(address: Int?): String =
        if (address == null) "rti"
        else "jmp \$\$${address.toString(16).padStart(4, '0')}"

    private fun hasPlainReturnOrFallthrough(stmts: List<Stmt>): Boolean =
        containsReturnStmt(stmts) || canFallThrough(stmts)

    /**
     * Whether a `return@` interrupt handler can be emitted as a leaf function
     * behind the KERNAL's own register save.
     *
     * The KERNAL pushes A/X/Y before it dispatches `$0314`, so a handler that
     * allocates no stack frame can tail-jump straight to its exit address:
     * no interrupt prologue and no trampoline. This keeps the handler short
     * enough for raster work, where the cycle the first VIC write lands on
     * decides whether a split starts at the left edge or midway across a line.
     *
     * A handler that allocates storage (locals, interpolation buffers, trait
     * cells, delayed flag writes) would leak that frame on the tail jump, so
     * it keeps the trampoline that unwinds the frame before jumping.
     */
    private fun canEmitLeafIrq(fn: FunDecl): Boolean {
        if (fn.returnAt.map { it.address }.distinct().size != 1) return false
        if (hasPlainReturnOrFallthrough(fn.body)) return false
        return !usesStack(fn.body)
    }

    /** Whether a handler statement allocates storage that a tail jump would leak. */
    private fun usesStack(stmts: List<Stmt>): Boolean = stmts.any { s ->
        when (s) {
            is LocalDecl -> true
            is DestructuringDecl -> true
            is DeferStmt -> usesStack(s.body)
            is BlockStmt -> usesStack(s.body)
            is IfStmt -> usesStackExpr(s.cond) || usesStack(s.then) || usesStack(s.otherwise)
            is WhileStmt -> usesStackExpr(s.cond) || usesStack(s.body)
            is ForStmt -> true
            is WhenStmt ->
                (s.subject?.let(::usesStackExpr) == true) ||
                    s.entries.any { entry -> entry.conditions.any(::usesStackExpr) || usesStack(entry.body) }
            is ExprStmt -> usesStackExpr(s.expr)
            is ReturnStmt -> s.value?.let(::usesStackExpr) == true
            else -> false
        }
    }

    /** Whether an expression allocates storage that a tail jump would leak. */
    private fun usesStackExpr(e: Expr): Boolean {
        if (e.type.kind == TypeKind.TRAIT || e.type.kind == TypeKind.FUNCTION) return true
        return when (e) {
            is IfExpr -> usesStackExpr(e.cond) || usesStack(e.then) || usesStack(e.otherwise)
            is WhenExpr ->
                (e.subject?.let(::usesStackExpr) == true) ||
                    e.entries.any { entry -> entry.conditions.any(::usesStackExpr) || usesStack(entry.body) }
            is UnaryOp -> usesStackExpr(e.operand)
            is BinaryOp -> usesStackExpr(e.left) || usesStackExpr(e.right)
            is IsCheck -> usesStackExpr(e.value)
            is AsCast -> usesStackExpr(e.value)
            is Call ->
                e.receiverTraitTarget != null ||
                    e.argTraitTargets.any { it != null } ||
                    usesStackExpr(e.callee) ||
                    e.args.any(::usesStackExpr) ||
                    e.defaultArgs.any { usesStackExpr(it.second) } ||
                    (e.inlinedCallee != null && ((e.type.kind != TypeKind.UNIT) || usesStack(e.inlinedCallee!!.body)))
            // A non-constant flag write goes through a scratch slot.
            is Assign ->
                usesStackExpr(e.target) || usesStackExpr(e.value) ||
                    (e.target.type.kind == TypeKind.BOOL && e.value !is BoolLit)
            is ArrayAccess -> usesStackExpr(e.array) || usesStackExpr(e.index)
            is MemberAccess -> usesStackExpr(e.receiver)
            is Convert -> usesStackExpr(e.value)
            is AsmExpr -> e.args.any(::usesStackExpr)
            is AddrOf -> usesStackExpr(e.target)
            is SliceExpr -> usesStackExpr(e.array) || usesStackExpr(e.offset)
            is StrBytesExpr -> usesStackExpr(e.value)
            // The rotate helper parks the count in an alloca.
            is RotateExpr -> true
            is JoinWordsExpr -> usesStackExpr(e.hi) || usesStackExpr(e.lo)
            is FreeClosureExpr -> usesStackExpr(e.target)
            is ArrayLiteral -> e.elements.any(::usesStackExpr)
            is TupleLit -> e.elements.any(::usesStackExpr)
            is StringTemplate -> true
            is FunctionLit -> if (e.isInlined) usesStack(e.body) else true
            else -> false
        }
    }

    private fun containsReturnStmt(stmts: List<Stmt>): Boolean = stmts.any { s ->
        when (s) {
            is ReturnStmt -> true
            is BlockStmt -> containsReturnStmt(s.body)
            is IfStmt -> containsReturnStmt(s.then) || containsReturnStmt(s.otherwise)
            is WhileStmt -> containsReturnStmt(s.body)
            is ForStmt ->
                containsReturnInExpr(s.start) ||
                    containsReturnInExpr(s.end) ||
                    (s.step?.let(::containsReturnInExpr) == true) ||
                    containsReturnStmt(s.body)
            is WhenStmt -> s.entries.any { containsReturnStmt(it.body) }
            is LocalDecl ->
                (s.location as? DynamicAddress)?.expr?.let { containsReturnInExpr(it) } == true ||
                    s.init?.let { containsReturnInExpr(it) } == true
            is DestructuringDecl -> s.init?.let { containsReturnInExpr(it) } == true
            is ExprStmt -> containsReturnInExpr(s.expr)
            else -> false
        }
    }

    private fun containsReturnInExpr(e: Expr): Boolean = when (e) {
        is IfExpr -> containsReturnInExpr(e.cond) || containsReturnStmt(e.then) || containsReturnStmt(e.otherwise)
        is WhenExpr -> (e.subject?.let { containsReturnInExpr(it) } == true) ||
            e.entries.any { containsReturnStmt(it.body) }
        is UnaryOp -> containsReturnInExpr(e.operand)
        is BinaryOp -> containsReturnInExpr(e.left) || containsReturnInExpr(e.right)
        is IsCheck -> containsReturnInExpr(e.value)
        is AsCast -> containsReturnInExpr(e.value)
        is Call -> containsReturnInExpr(e.callee) || e.args.any { containsReturnInExpr(it) } ||
            e.defaultArgs.any { containsReturnInExpr(it.second) }
        is Assign -> containsReturnInExpr(e.target) || containsReturnInExpr(e.value)
        is ArrayAccess -> containsReturnInExpr(e.array) || containsReturnInExpr(e.index)
        is MemberAccess -> containsReturnInExpr(e.receiver)
        is Convert -> containsReturnInExpr(e.value)
        is AsmExpr -> e.args.any { containsReturnInExpr(it) }
        is AddrOf -> containsReturnInExpr(e.target)
        is SliceExpr -> containsReturnInExpr(e.array) || containsReturnInExpr(e.offset)
        is StrBytesExpr -> containsReturnInExpr(e.value)
        is RotateExpr -> containsReturnInExpr(e.value) || (e.count != null && containsReturnInExpr(e.count))
        is JoinWordsExpr -> containsReturnInExpr(e.hi) || containsReturnInExpr(e.lo)
        is FreeClosureExpr -> containsReturnInExpr(e.target)
        is ArrayLiteral -> e.elements.any { containsReturnInExpr(it) }
        is TupleLit -> e.elements.any { containsReturnInExpr(it) }
        is FunctionLit -> e.isInlined && containsReturnStmt(e.body)
        is StringTemplate -> e.parts.any {
            it is Ast.StringTemplate.Value && containsReturnInExpr(it.expr)
        }
        else -> false
    }

    private fun canFallThrough(stmts: List<Stmt>): Boolean {
        var reachable = true
        for (s in stmts) {
            if (s is LabelStmt) {
                reachable = true
                continue
            }
            if (!reachable) continue
            reachable = stmtCanFallThrough(s)
        }
        return reachable
    }

    private fun stmtCanFallThrough(s: Stmt): Boolean = when (s) {
        is ReturnStmt, is ReturnAtStmt, is BreakStmt, is ContinueStmt -> false
        is BlockStmt -> canFallThrough(s.body)
        is IfStmt -> s.otherwise.isEmpty() || canFallThrough(s.then) || canFallThrough(s.otherwise)
        is WhenStmt -> s.entries.none { it.isElse } || s.entries.any { canFallThrough(it.body) }
        is WhileStmt -> !(s.cond is BoolLit && s.cond.value && !containsBreak(s.body))
        else -> true
    }

    private fun containsBreak(stmts: List<Stmt>): Boolean = stmts.any { s ->
        when (s) {
            is BreakStmt -> true
            is BlockStmt -> containsBreak(s.body)
            is IfStmt -> containsBreak(s.then) || containsBreak(s.otherwise)
            is WhileStmt -> containsBreak(s.body)
            is ForStmt -> containsBreak(s.body)
            is WhenStmt -> s.entries.any { containsBreak(it.body) }
            else -> false
        }
    }

    /**
     * A fixed-address function declaration.
     *
     * The spec emits it as a function whose body is the ROM call:
     *
     * ```
     * define void @chrout(i8 %c) {
     *   call void asm sideeffect "jsr $$ffd2", "a"(i8 %c)
     *   ret void
     * }
     * ```
     *
     * Each parameter's `^CPU.X` annotation says which register the argument
     * arrives in, and the constraint list follows the declaration order.
     *
     * A return type's `^CPU.X` annotation says which register the result
     * arrives in: the body loads it and returns it, so the call site gets
     * the value as an ordinary SSA value.
     */
    private fun emitFixedFunction(
        fn: pl.qus.wolin.ast.FunDecl,
        address: Int,
        params: List<IrValue>,
        prefix: String,
    ) {
        b.startFunction(
            Mangler.functionSymbol(prefix, fn),
            TypeMapper.irReturn(fn.retType ?: Types.unit),
            params,
            attributes = functionAttributes(fn),
        )
        val regArgs = mutableListOf<Pair<IrValue, String>>()
        val outSpecs = mutableListOf<ExternalCalls.OutParamSpec>()
        val outPtrs = mutableListOf<Pair<IrValue, WolinType>>()
        var carryInput: IrValue? = null

        fn.params.forEachIndexed { index, param ->
            val reg = (param.location as? CpuRegister)?.name
            if (param.isOut) {
                val effectiveReg = reg ?: if (param.type.kind == TypeKind.BOOL) "CPU.C" else {
                    throw error("Fixed address function ${fn.name} out parameter ${param.name} needs a CPU register")
                }
                outSpecs += ExternalCalls.OutParamSpec(effectiveReg, param.type.kind)
                outPtrs += params[index] to param.type
            } else {
                val register = reg
                    ?: throw error("Fixed address function ${fn.name} needs a CPU register parameter")
                when (param.type.kind) {
                    TypeKind.BOOL -> carryInput = params[index]
                    TypeKind.UWORD -> {
                        val (loReg, hiReg) = when (register) {
                            "CPU.AX" -> "CPU.A" to "CPU.X"
                            "CPU.XY" -> "CPU.X" to "CPU.Y"
                            else -> throw error("Fixed address function ${fn.name} pair parameter needs AX/XY, not $register")
                        }
                        val wordVal = params[index]
                        val lo = b.instr(IrType.I8, "trunc i16 ${wordVal.name} to i8")
                        val shifted = b.instr(IrType.I16, "lshr i16 ${wordVal.name}, 8")
                        val hi = b.instr(IrType.I8, "trunc i16 ${shifted.name} to i8")
                        regArgs += lo to loReg
                        regArgs += hi to hiReg
                    }
                    else -> regArgs += params[index] to register
                }
            }
        }

        val resultRegister = (fn.retLocation as? CpuRegister)?.name
        val needsFlags = fn.retType?.kind == TypeKind.BOOL || outSpecs.any { it.kind == TypeKind.BOOL }
        val wantedRegCount = buildSet {
            when (fn.retType?.kind) {
                TypeKind.UBYTE -> add(resultRegister!!.constraintChar())
                TypeKind.UWORD -> {
                    if (resultRegister == "CPU.AX") { add("a"); add("x") } else { add("x"); add("y") }
                }
                else -> Unit
            }
            for (spec in outSpecs) {
                when (spec.kind) {
                    TypeKind.UBYTE -> add(spec.reg.constraintChar())
                    TypeKind.UWORD -> {
                        if (spec.reg == "CPU.AX") { add("a"); add("x") } else { add("x"); add("y") }
                    }
                    else -> Unit
                }
            }
        }.size
        val pScratchSlot = if (needsFlags && wantedRegCount == 3) b.alloca(IrType.I8) else null

        val calls = ExternalCalls()
        fun emitOneCall(preInsn: String?) {
            val res = calls.emitCallWithOuts(
                b,
                address,
                regArgs,
                fn.retType?.kind,
                resultRegister,
                outSpecs,
                preInsn = preInsn,
                pScratchSlot = pScratchSlot,
            )
            res.outValues.forEachIndexed { i, outVal ->
                val (ptr, wolinType) = outPtrs[i]
                val tyName = TypeMapper.ir(wolinType).llvmName()
                b.instr(IrType.Void, "store volatile $tyName ${outVal.name}, ptr ${ptr.name}")
            }
            b.ret(res.returnValue)
        }

        val carry = carryInput
        if (carry == null) {
            emitOneCall(preInsn = null)
        } else {
            val secLabel = b.labelFor("rom.sec")
            val clcLabel = b.labelFor("rom.clc")
            b.condBranch(carry, secLabel, clcLabel)
            b.addBlockAt(secLabel)
            emitOneCall(preInsn = "sec")
            b.addBlockAt(clcLabel)
            emitOneCall(preInsn = "clc")
        }
        b.endFunction()
    }

    /** The typed-pointer spelling of a type: `i8*`, `i16*`, `ptr`, … */
    private fun pointerType(t: WolinType): String = when (t.kind) {
        TypeKind.UBYTE, TypeKind.BYTE -> "i8*"
        TypeKind.UWORD, TypeKind.WORD -> "i16*"
        TypeKind.UDWORD, TypeKind.DWORD -> "i32*"
        TypeKind.BOOL -> "i1*"
        TypeKind.FLOAT -> "float*"
        // A string variable is already a pointer; its fixed address names
        // the slot that holds it. A struct is addressed as bytes, and a
        // trait value is a 4-byte cell.
        TypeKind.STRING, TypeKind.ARRAY, TypeKind.FUNCTION, TypeKind.STRUCT,
        TypeKind.TRAIT -> "ptr"
        else -> throw error("Cannot form a pointer to $t")
    }

    /** The struct a struct type names. */
    private fun structOf(type: WolinType): StructDecl {
        val name = type.structName ?: throw error("Struct type $type has no name")
        return structs.firstOrNull { it.name == name } ?: throw error("Unknown struct $name")
    }

    /** The element count of a global array: explicit, or the index type's domain. */
    private fun arrayCount(t: WolinType): Int {
        if (t.indexType?.kind !in setOf(TypeKind.UBYTE, TypeKind.BYTE, TypeKind.UWORD, TypeKind.WORD)) {
            throw error("Global array index must be an integer type")
        }
        return arrayLength(t)
    }

    /**
     * IR parameter list for [fn]. Shared trait defaults split their leading `__self: Trait`
     * parameter into `(ptr %__self_data, <userParams...>, ptr %__self_vt)` so per-implementor
     * thunks can forward all incoming arguments in place and sibling tail-call (`jmp`).
     */
    private fun functionIrParams(fn: FunDecl): List<IrValue> {
        if (fn.isSharedTraitDefault) {
            val userParams = fn.params.drop(1).map {
                IrValue("%${it.name}", TypeMapper.irParam(it.type, it.isOut, it.isView, it.isVar))
            }
            val sretParam = if (fn.retType?.kind == TypeKind.STRUCT) {
                listOf(IrValue("%__sret", IrType.Ptr))
            } else {
                emptyList()
            }
            return listOf(IrValue("%__self_data", IrType.Ptr)) + userParams + sretParam + listOf(IrValue("%__self_vt", IrType.Ptr))
        }
        val selfParam = fn.receiverType?.let {
            listOf(IrValue("%this", TypeMapper.irParam(it, isOut = false, isView = false)))
        }.orEmpty()
        val sretOut = when (fn.retType?.kind) {
            TypeKind.TUPLE -> listOf(IrValue("%__tuple_out", IrType.Ptr))
            TypeKind.STRUCT -> listOf(IrValue("%__sret", IrType.Ptr))
            else -> emptyList()
        }
        return selfParam + fn.params.map {
            IrValue("%${it.name}", TypeMapper.irParam(it.type, it.isOut, it.isView, it.isVar))
        } + sretOut
    }

    /** The zero value of a type, for an uninitialised global. */
    private fun zeroFor(ty: IrType): String = when (ty) {
        IrType.I1 -> "false"
        IrType.Float -> "0.0"
        IrType.Ptr -> "null"
        else -> "0"
    }
}
