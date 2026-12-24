package pl.qus.wolin.sema

import pl.qus.wolin.ast.StructDecl

enum class TypeKind {
    UBYTE, BYTE, UWORD, WORD, UDWORD, DWORD, BOOL, UNIT, FLOAT, STRING, ARRAY, FUNCTION, STRUCT, TRAIT, TYPE_PARAM, OWN, REU_OWN, RC, TUPLE,
}

/** True for either owning handle kind (`own T` or `reuOwn T`). */
val WolinType.isOwnerType: Boolean
    get() = kind == TypeKind.OWN || kind == TypeKind.REU_OWN

/** True for a reference-counted shared handle (`Rc<T>`). */
val WolinType.isRcType: Boolean
    get() = kind == TypeKind.RC

/** True for any compiler-managed handle: move owners and reference-counted shared handles. */
val WolinType.isManagedType: Boolean
    get() = isOwnerType || isRcType

/** True for a C64 heap owner (`own T`). */
val WolinType.isHeapOwner: Boolean
    get() = kind == TypeKind.OWN

/** True for a REU-backed owner (`reuOwn T`). */
val WolinType.isReuOwner: Boolean
    get() = kind == TypeKind.REU_OWN

data class FunctionParamSpec(
    val isView: Boolean = false,
    val isReadOnly: Boolean = false,
)

data class WolinType(
    /**
     * The kind of the type. The checker retags a named type from [TypeKind.STRUCT]
     * to [TypeKind.TRAIT] once the name resolves to a visible trait.
     */
    var kind: TypeKind,
    val nullable: Boolean = false,
    val elementType: WolinType? = null,
    val indexType: WolinType? = null,
    /** An explicit array length, or null to size the array by the index domain. */
    val count: Int? = null,
    val params: List<WolinType> = emptyList(),
    val retType: WolinType? = null,
    /** The struct this type names, for [TypeKind.STRUCT]. */
    var structName: String? = null,
    /** The trait this type names, for [TypeKind.TRAIT]. */
    var traitName: String? = null,
    /** Whether an array type is an unsized slice/view (`T[]`). */
    val isSlice: Boolean = false,
    /** Type parameter name, for [TypeKind.TYPE_PARAM]. */
    val typeParamName: String? = null,
    /** View/mutability modes per parameter for [TypeKind.FUNCTION]. */
    val paramModes: List<FunctionParamSpec> = emptyList(),
    /** Optional receiver type `R.(...) -> T` for [TypeKind.FUNCTION] on `inline fun` parameters. */
    val receiverType: WolinType? = null,
    /** Named enum identity for exhaustiveness checks; enums remain integer aliases. */
    var enumName: String? = null,
    /** Ordered component types of a return tuple. */
    val tupleTypes: List<WolinType> = emptyList(),
) {
    /** True for the six integer types, which take part in arithmetic. */
    val isInteger: Boolean
        get() = kind == TypeKind.UBYTE || kind == TypeKind.BYTE ||
                kind == TypeKind.UWORD || kind == TypeKind.WORD ||
                kind == TypeKind.UDWORD || kind == TypeKind.DWORD

    /** True for the types that can be bit-manipulated with `&`, `|` and `xor`. */
    val isBitwise: Boolean
        get() = isInteger

    override fun toString(): String = when (kind) {
        TypeKind.ARRAY -> {
            if (isSlice) "${elementType ?: "?"}[]"
            else {
                val suffix = count?.let { ", $it" } ?: ""
                "${elementType ?: "?"}[${indexType ?: "?"}$suffix]"
            }
        }
        TypeKind.FUNCTION -> {
            val recv = receiverType?.let { "$it." } ?: ""
            "$recv(${params.joinToString(", ")})->${retType ?: "unit"}"
        }
        TypeKind.OWN -> "own ${elementType ?: "?"}" + if (nullable) "?" else ""
        TypeKind.REU_OWN -> "reuOwn ${elementType ?: "?"}" + if (nullable) "?" else ""
        TypeKind.RC -> "Rc<${elementType ?: "?"}>" + if (nullable) "?" else ""
        TypeKind.STRUCT -> structName ?: "struct?"
        TypeKind.TRAIT -> traitName ?: "trait?"
        TypeKind.TYPE_PARAM -> typeParamName ?: "?"
        TypeKind.TUPLE -> "(${tupleTypes.joinToString(", ")})"
        else -> kind.name.lowercase() + if (nullable) "?" else ""
    }
}

/**
 * Whether [type] is or contains an `own T` handle: an owner, an array whose
 * element contains one, or a struct with a field containing one.
 */
fun typeContainsOwn(type: WolinType, lookupStruct: (String) -> StructDecl?): Boolean {
    val visited = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<StructDecl, Boolean>(),
    )
    fun walk(t: WolinType): Boolean {
        return when (t.kind) {
            TypeKind.OWN, TypeKind.REU_OWN -> true
            TypeKind.ARRAY -> t.elementType?.let(::walk) == true
            TypeKind.STRUCT -> {
                val decl = lookupStruct(t.structName ?: return false) ?: return false
                if (!visited.add(decl)) return false
                decl.fields.any { walk(it.type) }
            }
            else -> false
        }
    }
    return walk(type)
}

/** Whether [type] is or contains a `reuOwn T` handle. */
fun typeContainsReuOwn(type: WolinType, lookupStruct: (String) -> StructDecl?): Boolean {
    val visited = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<StructDecl, Boolean>(),
    )
    fun walk(t: WolinType): Boolean {
        return when (t.kind) {
            TypeKind.REU_OWN -> true
            TypeKind.ARRAY -> t.elementType?.let(::walk) == true
            TypeKind.STRUCT -> {
                val decl = lookupStruct(t.structName ?: return false) ?: return false
                if (!visited.add(decl)) return false
                decl.fields.any { walk(it.type) }
            }
            else -> false
        }
    }
    return walk(type)
}

/** Whether [type] is or contains an `Rc<T>` handle. */
fun typeContainsRc(type: WolinType, lookupStruct: (String) -> StructDecl?): Boolean {
    val visited = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<StructDecl, Boolean>(),
    )
    fun walk(t: WolinType): Boolean {
        return when (t.kind) {
            TypeKind.RC -> true
            TypeKind.ARRAY -> t.elementType?.let(::walk) == true
            TypeKind.STRUCT -> {
                val decl = lookupStruct(t.structName ?: return false) ?: return false
                if (!visited.add(decl)) return false
                decl.fields.any { walk(it.type) }
            }
            else -> false
        }
    }
    return walk(type)
}

/** Whether [type] is or contains any compiler-managed handle. */
fun typeContainsManaged(type: WolinType, lookupStruct: (String) -> StructDecl?): Boolean {
    val visited = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<StructDecl, Boolean>(),
    )
    fun walk(t: WolinType): Boolean {
        return when (t.kind) {
            TypeKind.OWN, TypeKind.REU_OWN, TypeKind.RC -> true
            TypeKind.ARRAY -> t.elementType?.let(::walk) == true
            TypeKind.STRUCT -> {
                val decl = lookupStruct(t.structName ?: return false) ?: return false
                if (!visited.add(decl)) return false
                decl.fields.any { walk(it.type) }
            }
            else -> false
        }
    }
    return walk(type)
}

/** The number of elements an array type names. */
fun arrayLength(t: WolinType): Int =
    t.count ?: if (t.indexType?.kind == TypeKind.UWORD || t.indexType?.kind == TypeKind.WORD) 65536 else 256

/** The size in bytes of a scalar type. */
fun tupleByteSize(t: WolinType): Int = t.tupleTypes.sumOf { sizeOf(it) }

fun isScalarTupleElement(t: WolinType): Boolean = when (t.kind) {
    TypeKind.UBYTE, TypeKind.BYTE, TypeKind.UWORD, TypeKind.WORD,
    TypeKind.UDWORD, TypeKind.DWORD, TypeKind.BOOL, TypeKind.FLOAT, TypeKind.STRING -> true
    else -> false
}

fun sizeOf(t: WolinType): Int = when (t.kind) {
    TypeKind.UBYTE, TypeKind.BYTE, TypeKind.BOOL -> 1
    TypeKind.UWORD, TypeKind.WORD, TypeKind.STRING -> 2
    TypeKind.TUPLE -> tupleByteSize(t)
    // A heap owner is a 2-byte pointer; a REU owner is a 4-byte udword handle.
    TypeKind.OWN -> 2
    TypeKind.REU_OWN -> 4
    TypeKind.RC -> 2
    TypeKind.UDWORD, TypeKind.DWORD, TypeKind.FLOAT -> 4
    // A trait value or typed function closure is an addressed 4-byte cell.
    TypeKind.TRAIT, TypeKind.FUNCTION -> 4
    else -> throw IllegalArgumentException("Type $t has no scalar size")
}

/** Whether two types are identical for assignment and call checking. */
fun sameType(a: WolinType, b: WolinType): Boolean =
    a.kind == b.kind && a.nullable == b.nullable && when (a.kind) {
        TypeKind.ARRAY -> {
            if (a.isSlice || b.isSlice) {
                a.isSlice == b.isSlice &&
                    sameType(a.elementType ?: Types.unit, b.elementType ?: Types.unit)
            } else {
                sameType(a.elementType ?: Types.unit, b.elementType ?: Types.unit) &&
                    sameType(a.indexType ?: Types.ubyte, b.indexType ?: Types.ubyte) &&
                    a.count == b.count
            }
        }
        TypeKind.FUNCTION ->
            ((a.receiverType == null && b.receiverType == null) ||
                (a.receiverType != null && b.receiverType != null && sameType(a.receiverType, b.receiverType))) &&
                a.params.size == b.params.size &&
                a.params.zip(b.params).all { (x, y) -> sameType(x, y) } &&
                sameType(a.retType ?: Types.unit, b.retType ?: Types.unit) &&
                (0 until a.params.size).all { idx ->
                    val am = a.paramModes.getOrNull(idx) ?: FunctionParamSpec()
                    val bm = b.paramModes.getOrNull(idx) ?: FunctionParamSpec()
                    am == bm
                }
        TypeKind.OWN ->
            sameType(a.elementType ?: Types.unit, b.elementType ?: Types.unit)
        TypeKind.REU_OWN ->
            sameType(a.elementType ?: Types.unit, b.elementType ?: Types.unit)
        TypeKind.RC ->
            sameType(a.elementType ?: Types.unit, b.elementType ?: Types.unit)
        TypeKind.STRUCT -> a.structName == b.structName
        TypeKind.TRAIT -> a.traitName == b.traitName
        TypeKind.TYPE_PARAM -> a.typeParamName == b.typeParamName
        TypeKind.TUPLE -> a.tupleTypes.size == b.tupleTypes.size &&
            a.tupleTypes.zip(b.tupleTypes).all { (x, y) -> sameType(x, y) }
        else -> true
    }

/**
 * Whether [source] can be passed or assigned to [target].
 *
 * Unsized slice/view targets (`T[]`) accept any array whose element type is `T`,
 * and `ubyte[]` also accepts `string` (read-only/mutability rules are enforced
 * by the checker).
 */
fun assignableTo(source: WolinType, target: WolinType): Boolean =
    when {
        target.kind == TypeKind.OWN && target.nullable -> {
            if (source.kind == TypeKind.UNIT && source.nullable) {
                true
            } else if (source.kind == TypeKind.OWN) {
                sameType(source.elementType ?: Types.unit, target.elementType ?: Types.unit)
            } else {
                false
            }
        }
        target.kind == TypeKind.REU_OWN && target.nullable -> {
            if (source.kind == TypeKind.UNIT && source.nullable) {
                true
            } else if (source.kind == TypeKind.REU_OWN) {
                sameType(source.elementType ?: Types.unit, target.elementType ?: Types.unit)
            } else {
                false
            }
        }
        target.kind == TypeKind.RC && target.nullable -> {
            if (source.kind == TypeKind.UNIT && source.nullable) {
                true
            } else if (source.kind == TypeKind.RC) {
                sameType(source.elementType ?: Types.unit, target.elementType ?: Types.unit)
            } else {
                false
            }
        }
        target.kind == TypeKind.ARRAY && target.isSlice -> {
            (source.kind == TypeKind.ARRAY &&
                sameType(source.elementType ?: Types.unit, target.elementType ?: Types.unit)) ||
                (source.kind == TypeKind.STRING && target.elementType?.kind == TypeKind.UBYTE)
        }
        else -> sameType(source, target)
    }

/**
 * The smallest type that holds [value].
 *
 * Shared by the checker (which types a literal) and the builder (which
 * types a `const` initialiser), so both agree on the inferred type.
 */
internal fun smallestType(value: Long): WolinType = when {
    value in 0..255 -> Types.ubyte
    value in 256..65535 -> Types.uword
    value in 65536L..4294967295L -> Types.udword
    value in -128..-1 -> Types.byte
    value in -32768..-129 -> Types.word
    value in -2147483648L..-32769L -> Types.dword
    else -> throw SemaException("Value out of range")
}

/** Whether [value] fits into [type]. */
internal fun fits(value: Long, type: WolinType): Boolean = when (type.kind) {
    TypeKind.UBYTE -> value in 0..255
    TypeKind.BYTE -> value in -128..127
    TypeKind.UWORD -> value in 0..65535
    TypeKind.WORD -> value in -32768..32767
    TypeKind.UDWORD -> value in 0L..4294967295L
    TypeKind.DWORD -> value in -2147483648L..2147483647L
    else -> false
}

object Types {
    val ubyte = WolinType(TypeKind.UBYTE)
    val byte = WolinType(TypeKind.BYTE)
    val uword = WolinType(TypeKind.UWORD)
    val word = WolinType(TypeKind.WORD)
    val udword = WolinType(TypeKind.UDWORD)
    val dword = WolinType(TypeKind.DWORD)
    val bool = WolinType(TypeKind.BOOL)
    val unit = WolinType(TypeKind.UNIT)
    val float = WolinType(TypeKind.FLOAT)
    val string = WolinType(TypeKind.STRING)

    /** The array type `element[index]` or `element[index, count]`. */
    fun array(element: WolinType, index: WolinType, count: Int? = null): WolinType =
        WolinType(TypeKind.ARRAY, elementType = element, indexType = index, count = count)

    /** An unsized array slice/view type `element[]`. */
    fun slice(element: WolinType): WolinType =
        WolinType(TypeKind.ARRAY, elementType = element, indexType = uword, count = null, isSlice = true)

    /** The function type `[receiverType.](params)->ret`. */
    fun function(
        params: List<WolinType>,
        ret: WolinType,
        paramModes: List<FunctionParamSpec> = emptyList(),
        receiverType: WolinType? = null,
    ): WolinType = WolinType(
        TypeKind.FUNCTION,
        params = params,
        retType = ret,
        paramModes = paramModes,
        receiverType = receiverType,
    )

    /** A named type parameter `T`. */
    fun typeParam(name: String): WolinType =
        WolinType(TypeKind.TYPE_PARAM, typeParamName = name)

    /** A named struct type. */
    fun struct(name: String): WolinType =
        WolinType(TypeKind.STRUCT, structName = name)

    /** An owning 2-byte handle to a heap `element`. */
    fun own(element: WolinType): WolinType =
        WolinType(TypeKind.OWN, elementType = element)

    /** A 4-byte owning handle to a REU-heap `element`. */
    fun reuOwn(element: WolinType): WolinType =
        WolinType(TypeKind.REU_OWN, elementType = element)

    /** A 2-byte reference-counted shared handle to a heap `element`. */
    fun rc(element: WolinType): WolinType =
        WolinType(TypeKind.RC, elementType = element)
}
