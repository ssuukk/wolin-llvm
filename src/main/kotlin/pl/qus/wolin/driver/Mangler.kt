package pl.qus.wolin.driver

import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType

/**
 * Mangles Wolin symbols as `<package>.<file>.<symbol>`, with empty parts
 * omitted — a file with no `package` declaration mangles to
 * `"<file>.<symbol>"`.
 *
 * Functions and methods include an injective parameter-type signature suffix
 * (e.g. `add$u8$u8`, `Counter.bump$u8`) so overloads never collide in LLVM IR.
 * The 0-argument entry point `main()` and `external fun` declarations keep
 * their plain `<prefix>.<name>` symbol for [DriverModule] and [RustMap].
 *
 * The mangled name is emitted in LLVM as a quoted identifier,
 * e.g. `@"game.demo.main"`; quoting is the emitter's job.
 */
object Mangler {
    /** File name without a Wolin (`.kt`), corpus (`.ktk`), or Kotlin (`.kt`) suffix. */
    fun fileStem(fileName: String): String =
        fileName.removeSuffix(".kt").removeSuffix(".ktk").removeSuffix(".kt")

    fun mangle(packageName: String, fileName: String, symbol: String): String =
        listOf(packageName, fileName, symbol).filter { it.isNotEmpty() }.joinToString(".")

    /** Prefix-free, injective LLVM-safe tag for [type]. */
    fun typeTag(type: WolinType): String = when (type.kind) {
        TypeKind.UBYTE -> "u8"
        TypeKind.BYTE -> "i8"
        TypeKind.UWORD -> "u16"
        TypeKind.WORD -> "i16"
        TypeKind.UDWORD -> "u32"
        TypeKind.DWORD -> "i32"
        TypeKind.BOOL -> "bool"
        TypeKind.UNIT -> "unit"
        TypeKind.FLOAT -> "f32"
        TypeKind.STRING -> "str"
        TypeKind.OWN -> {
            val elem = type.elementType?.let { typeTag(it) } ?: "unit"
            "O_$elem"
        }
        TypeKind.REU_OWN -> {
            val elem = type.elementType?.let { typeTag(it) } ?: "unit"
            "R_$elem"
        }
        TypeKind.RC -> {
            val elem = type.elementType?.let { typeTag(it) } ?: "unit"
            "C_$elem"
        }
        TypeKind.STRUCT -> {
            val name = type.structName ?: ""
            "S${name.length}_$name"
        }
        TypeKind.TRAIT -> {
            val name = type.traitName ?: ""
            "T${name.length}_$name"
        }
        TypeKind.TYPE_PARAM -> {
            val name = type.typeParamName ?: ""
            "P${name.length}_$name"
        }
        TypeKind.ARRAY -> {
            val elem = type.elementType?.let { typeTag(it) } ?: "unit"
            if (type.isSlice) {
                "V_$elem"
            } else {
                val len = type.count?.toString() ?: "d"
                val idx = type.indexType?.let { typeTag(it) } ?: "u8"
                "A${len}_$elem$idx"
            }
        }
        TypeKind.FUNCTION -> {
            val params = type.params.joinToString("") { typeTag(it) }
            val ret = typeTag(type.retType ?: Types.unit)
            "F${type.params.size}_$params$ret"
        }
        TypeKind.TUPLE -> {
            val elems = type.tupleTypes.joinToString("") { typeTag(it) }
            "U${type.tupleTypes.size}_$elems"
        }
    }

    /** Parameter signature tag for [decl], with `$`-separated parameter type tags. */
    fun signatureTag(decl: FunDecl): String =
        decl.params.joinToString("$") {
            val tag = typeTag(it.type)
            when {
                it.isOut -> "out_$tag"
                it.isView -> "view_$tag"
                it.isVar && !it.type.isSlice && it.type.kind != TypeKind.STRUCT -> "var_$tag"
                else -> tag
            }
        }

    /** Base symbol name (without file prefix) for free or extension function [decl]. */
    fun functionBase(decl: FunDecl): String {
        val extPrefix = decl.receiverType?.let { "E_${typeTag(it)}\$" } ?: ""
        return if (decl.isExternal ||
            (decl.receiverType == null && decl.name == "main" && decl.params.isEmpty() && decl.monomorphizedTypeArgs.isEmpty())
        ) {
            decl.name
        } else if (decl.monomorphizedTypeArgs.isNotEmpty()) {
            val gTag = decl.monomorphizedTypeArgs.joinToString("_", transform = ::typeTag)
            "${decl.name}\$${extPrefix}G_$gTag\$${signatureTag(decl)}"
        } else {
            "${decl.name}\$${extPrefix}${signatureTag(decl)}"
        }
    }

    /** Full mangled symbol name for free function [decl] under [prefix]. */
    fun functionSymbol(prefix: String, decl: FunDecl): String =
        listOfNotNull(prefix.ifEmpty { null }, functionBase(decl)).joinToString(".")

    /** Full mangled symbol name for method [decl] under [prefix]. */
    fun methodSymbol(prefix: String, decl: FunDecl): String =
        listOfNotNull(
            prefix.ifEmpty { null },
            decl.owner,
            decl.mangledTraitQualifier?.takeIf { it.isNotEmpty() },
            "${decl.name}\$${signatureTag(decl)}",
        ).joinToString(".")
}
