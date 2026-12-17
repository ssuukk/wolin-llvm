package pl.qus.wolin.ir

import pl.qus.wolin.ast.AddrOf
import pl.qus.wolin.ast.BinaryOp
import pl.qus.wolin.ast.StrBytesExpr
import pl.qus.wolin.ast.SliceExpr
import pl.qus.wolin.ast.Convert
import pl.qus.wolin.ast.CpuRegister
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.FixedAddress
import pl.qus.wolin.ast.FixedArray
import pl.qus.wolin.ast.GlobalDecl
import pl.qus.wolin.ast.JoinWordsExpr
import pl.qus.wolin.ast.MemberAccess
import pl.qus.wolin.ast.Program
import pl.qus.wolin.ast.RotateExpr
import pl.qus.wolin.ast.StructDecl
import pl.qus.wolin.ast.UnaryOp
import pl.qus.wolin.ast.VarRef
import pl.qus.wolin.driver.Mangler
import pl.qus.wolin.sema.ConstValue
import pl.qus.wolin.sema.Symbol
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.WolinType

/**
 * Emits the per-file global init function, `__wolin_init_file_<mangled>`.
 *
 * Only globals whose initialiser references something else (an earlier
 * global, a function) need runtime code; a pure-literal initialiser is
 * static data in the global section. The stores run in source order, so a
 * global that references an earlier one sees its final value.
 *
 * The function is defined with the default (external) linkage: the driver
 * module is a separate input module that calls it, and a per-module LTO
 * compile would drop an `internal` definition before the cross-module call
 * could resolve. It is emitted even when it stores nothing, so the driver's
 * call list is uniform across files.
 */
class GlobalInitEmitter(
    private val b: IrBuilder,
    private val expr: ExprEmitter,
    private val structs: List<StructDecl> = emptyList(),
) {

    /** Emits the init function into [b] and returns its name. */
    fun emitFile(program: Program, mangledName: String): String {
        val fnName = "__wolin_init_file_$mangledName"
        b.startFunction(fnName, IrType.Void, emptyList())
        for (g in program.globals) {
            if (g.enumValue != null) continue
            // A `const` is inlined at every use: it has no storage to fill.
            if (g.isConst) continue
            if (g.type.kind == TypeKind.TRAIT) {
                if (g.init != null) storeTrait(g, program, mangledName)
                continue
            }
            if (g.type.kind == TypeKind.FUNCTION) {
                if (g.init != null) storeFunctionGlobal(g, program, mangledName)
                continue
            }
            // A struct is storage: its field initialisers run at declaration.
            // The same applies to every element of an array of structs,
            // whether the storage is a module global or a fixed address.
            if (g.type.kind == TypeKind.STRUCT) {
                val decl = structOf(g.type)
                val volatile = isFixed(g) || g.isVolatile
                if (g.init != null || expr.structNeedsInitialisation(decl)) {
                    val base = storageBase(g, mangledName)
                    if (expr.structNeedsInitialisation(decl)) {
                        expr.emitStructDefaults(base, decl, volatile = volatile)
                    }
                    g.init?.let { init -> expr.emitStructCtorInit(init, base, decl, volatile = volatile) }
                }
                continue
            }
            if (g.type.kind == TypeKind.ARRAY && g.type.elementType?.kind == TypeKind.STRUCT) {
                val decl = structOf(g.type.elementType!!)
                val volatile = isFixed(g) || g.isVolatile
                if (g.init != null || expr.structNeedsInitialisation(decl)) {
                    val base = storageBase(g, mangledName)
                    if (expr.structNeedsInitialisation(decl)) {
                        expr.emitArrayStructDefaults(base, g.type, volatile)
                    }
                    g.init?.let { expr.emitStructArrayInit(it, base, g.type, volatile) }
                }
                continue
            }
            val init = g.init
            if (init == null || g.constValue == null) continue
            if (g.location is FixedAddress) continue
            // A CPU flag variable has no storage: it is the register itself.
            if (g.location is CpuRegister) continue
            // A string global's pointer is static data, even when its folded
            // value came from an earlier global.
            if (g.type.kind == TypeKind.STRING) continue
            if (g.location is FixedArray) {
                val v = g.constValue
                if (v is ConstValue.ArrayValue && v.elements.isNotEmpty()) {
                    storeArray(g, v, mangledName)
                }
                continue
            }
            if (!referencesAnotherEntity(init, program.resolved)) continue
            store(g, mangledName)
        }
        b.ret(null)
        b.endFunction()
        return fnName
    }

    /** The storage base of a global struct or struct array. */
    private fun storageBase(g: GlobalDecl, mangledName: String): IrValue =
        when (val location = g.location) {
            is FixedAddress -> b.instr(
                IrType.Ptr,
                "inttoptr i64 ${location.address} to i8*",
            )
            is FixedArray -> b.instr(
                IrType.Ptr,
                "inttoptr i64 ${location.address} to i8*",
            )
            else -> IrValue("@\"$mangledName.${g.name}\"", IrType.Ptr)
        }

    private fun isFixed(g: GlobalDecl): Boolean =
        g.location is FixedAddress || g.location is FixedArray

    private fun structOf(type: WolinType): StructDecl {
        val name = type.structName ?: throw error("Struct type $type has no name")
        return structs.firstOrNull { it.name == name } ?: throw error("Unknown struct $name")
    }

    /**
     * A file-scope trait value initialised from a struct or from another
     * trait value. The cell is static storage; the two pointers are stored
     * by the init function.
     */
    private fun storeTrait(g: GlobalDecl, program: Program, mangledName: String) {
        val init = g.init ?: return
        val target = when (val loc = g.location) {
            is FixedAddress -> b.instr(
                IrType.Ptr,
                "inttoptr i64 ${loc.address} to i8*",
            )
            else -> IrValue("@\"$mangledName.${g.name}\"", IrType.Ptr)
        }
        val ref = init as? VarRef
            ?: throw IllegalArgumentException(
                "global trait initialiser must name a variable",
            )
        val source = program.resolved[ref] as? Symbol.DataSymbol
            ?: throw IllegalArgumentException("unresolved global trait initialiser")
        val prefix = source.prefix.ifEmpty { mangledName }
        val sourceCell = when (val loc = source.location) {
            is FixedAddress -> b.instr(
                IrType.Ptr,
                "inttoptr i64 ${loc.address} to i8*",
            )
            else -> IrValue("@\"$prefix.${ref.name}\"", IrType.Ptr)
        }
        when (init.type.kind) {
            TypeKind.STRUCT -> {
                val structName = init.type.structName
                    ?: throw IllegalArgumentException("struct value has no name")
                val traitName = g.type.traitName
                    ?: throw IllegalArgumentException("trait type has no name")
                val vt = program.vtables.firstOrNull {
                    it.structName == structName && it.traitName == traitName
                } ?: throw IllegalArgumentException(
                    "no vtable for $structName as $traitName",
                )
                b.instr(IrType.Void, "store ptr ${sourceCell.name}, ptr ${target.name}")
                val slot = b.instr(
                    IrType.Ptr,
                    "getelementptr i8, ptr ${target.name}, i16 2",
                )
                val symbol = vtableSymbol(vt.prefix, vt.structName, vt.traitName)
                b.instr(IrType.Void, "store ptr @\"$symbol\", ptr ${slot.name}")
            }
            TypeKind.TRAIT -> {
                val data = b.instr(IrType.Ptr, "load ptr, ptr ${sourceCell.name}")
                val srcSlot = b.instr(
                    IrType.Ptr,
                    "getelementptr i8, ptr ${sourceCell.name}, i16 2",
                )
                val rawVt = b.instr(IrType.Ptr, "load ptr, ptr ${srcSlot.name}")
                val vtable = upcastTraitVtable(b, program.traits, rawVt, init.type.traitName, g.type.traitName)
                b.instr(IrType.Void, "store ptr ${data.name}, ptr ${target.name}")
                val dstSlot = b.instr(
                    IrType.Ptr,
                    "getelementptr i8, ptr ${target.name}, i16 2",
                )
                b.instr(IrType.Void, "store ptr ${vtable.name}, ptr ${dstSlot.name}")
            }
            else -> throw IllegalArgumentException(
                "global trait initialiser must be a struct or trait value",
            )
        }
    }

    private fun store(g: GlobalDecl, mangledName: String) {
        val target = "ptr @\"$mangledName.${g.name}\""
        val vol = if (g.isVolatile) "volatile " else ""
        when (val v = g.constValue) {
            is ConstValue.FunctionValue -> {
                // The function is emitted under the prefix of the file that
                // declares it, which is not necessarily this file's.
                val prefix = if (v.prefix.isEmpty()) mangledName else v.prefix
                val symbol = Mangler.mangle(prefix, "", v.symbol)
                val addr = b.instr(
                    IrType.I16,
                    "ptrtoint i8* @\"$symbol\" to i16"
                )
                b.instr(IrType.Void, "store ${vol}i16 ${addr.name}, $target")
            }
            else -> b.instr(IrType.Void, "store $vol${TypeMapper.ir(g.type).llvmName()} ${v!!.spelling}, $target")
        }
    }

    /** Stores `(fn_ptr, env_ptr)` into a global `(A) -> R` closure cell. */
    private fun storeFunctionGlobal(g: GlobalDecl, program: Program, mangledName: String) {
        val init = g.init ?: return
        val target = storageBase(g, mangledName)
        val envSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${target.name}, i16 2")
        if (init is VarRef) {
            when (val sym = program.resolved[init]) {
                is Symbol.FunSymbol -> {
                    val symPrefix = sym.prefix.ifEmpty { mangledName }
                    val targetSym = Mangler.functionSymbol(symPrefix, sym.decl)
                    val wrapper = expr.requestFnWrapper(targetSym, sym.decl)
                    b.instr(IrType.Void, "store ptr @\"$wrapper\", ptr ${target.name}")
                    b.instr(IrType.Void, "store ptr null, ptr ${envSlot.name}")
                    return
                }
                is Symbol.DataSymbol -> {
                    val srcPrefix = sym.prefix.ifEmpty { mangledName }
                    val srcCell = IrValue("@\"$srcPrefix.${init.name}\"", IrType.Ptr)
                    val fnPtr = b.instr(IrType.Ptr, "load ptr, ptr ${srcCell.name}")
                    val srcEnvSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${srcCell.name}, i16 2")
                    val envPtr = b.instr(IrType.Ptr, "load ptr, ptr ${srcEnvSlot.name}")
                    b.instr(IrType.Void, "store ptr ${fnPtr.name}, ptr ${target.name}")
                    b.instr(IrType.Void, "store ptr ${envPtr.name}, ptr ${envSlot.name}")
                    return
                }
                else -> Unit
            }
        }
        error("Unsupported global function initialiser: $init")
    }

    /**
     * A fixed-address global array: store each element to
     * `address + i × elementSize`. The stores are volatile, like every
     * other fixed-address store.
     */
    private fun storeArray(g: GlobalDecl, v: ConstValue.ArrayValue, mangledName: String) {
        val address = (g.location as FixedArray).address
        val ty = TypeMapper.ir(v.elementType)
        if (v.elements.size > 4) {
            expr.emitFixedArrayConstantLoop(address, ty, v.elements.map { it.spelling })
            return
        }
        v.elements.forEachIndexed { i, elem ->
            val elemBytes = when (ty) {
                IrType.I32, IrType.Float -> 4
                IrType.I16 -> 2
                else -> 1
            }
            val target = b.instr(
                IrType.Ptr,
                "inttoptr i64 ${address + i * elemBytes} to ${ty.llvmName()}*"
            )
            b.instr(IrType.Void, "store volatile ${ty.llvmName()} ${elem.spelling}, ptr ${target.name}")
        }
    }
}

/**
 * True when the initialiser names an entity (a global or a function)
 * rather than being a pure literal over constants. Both the module emitter
 * (which decides static data versus zero-plus-store) and the init emitter
 * (which decides which stores to run) ask the same question of the same
 * expression.
 */
internal fun referencesAnotherEntity(
    e: Expr,
    resolved: Map<VarRef, Symbol>,
): Boolean = when (e) {
    is VarRef -> {
        val symbol = resolved[e] as? Symbol.DataSymbol
        // An enum entry and a `const` are both literals, not entities.
        symbol?.enumValue == null && symbol?.constValue == null
    }
    is UnaryOp -> referencesAnotherEntity(e.operand, resolved)
    is BinaryOp -> referencesAnotherEntity(e.left, resolved) || referencesAnotherEntity(e.right, resolved)
    is Convert -> referencesAnotherEntity(e.value, resolved)
    is MemberAccess -> e.enumValue == null && referencesAnotherEntity(e.receiver, resolved)
    is RotateExpr -> referencesAnotherEntity(e.value, resolved) || (e.count != null && referencesAnotherEntity(e.count, resolved))
    is JoinWordsExpr -> referencesAnotherEntity(e.hi, resolved) || referencesAnotherEntity(e.lo, resolved)
    is AddrOf -> true
    is SliceExpr -> true
    is StrBytesExpr -> true
    else -> false
}
