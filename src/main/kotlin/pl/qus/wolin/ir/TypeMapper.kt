package pl.qus.wolin.ir

import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.WolinType

/**
 * Maps a Wolin type onto its IR type.
 *
 * `unit` has no value, so it maps to [IrType.Void]; `string` and arrays are
 * addressed, not first class, so they map to [IrType.Ptr].
 */
object TypeMapper {
    fun ir(t: WolinType): IrType = when (t.kind) {
        TypeKind.UBYTE, TypeKind.BYTE -> IrType.I8
        TypeKind.UWORD, TypeKind.WORD -> IrType.I16
        TypeKind.UDWORD, TypeKind.DWORD -> IrType.I32
        TypeKind.BOOL -> IrType.I1
        TypeKind.FLOAT -> IrType.Float
        TypeKind.UNIT -> IrType.Void
        TypeKind.STRING -> IrType.Ptr
        TypeKind.ARRAY -> IrType.Ptr
        TypeKind.FUNCTION -> IrType.Ptr
        // A heap owner is a 2-byte pointer; a REU owner is a 4-byte handle.
        TypeKind.OWN -> IrType.Ptr
        TypeKind.REU_OWN -> IrType.I32
        TypeKind.RC -> IrType.Ptr
        // A trait value is addressed: the expression emits the cell address.
        TypeKind.TRAIT -> IrType.Ptr
        TypeKind.STRUCT ->
            throw IllegalArgumentException("Struct $t is addressed as storage, not loaded as a value")
        TypeKind.TYPE_PARAM ->
            throw IllegalArgumentException("Uninstantiated type parameter $t cannot be lowered to IR")
        TypeKind.TUPLE ->
            throw IllegalArgumentException("Tuple $t is not a first-class value")
    }

    /**
     * The IR type of a value *returned* by a function.
     *
     * A trait value is the address of a 4-byte cell, so a trait return
     * cannot be that address: the callee's frame dies with the call. The
     * return therefore carries the cell's contents — the data pointer and
     * the vtable pointer, 16 bits each — packed into an `i32`. The call
     * site unpacks it into a fresh cell and yields that cell's address.
     *
     * Every other type maps as [ir] does.
     */
    fun irReturn(t: WolinType): IrType = when (t.kind) {
        TypeKind.TRAIT, TypeKind.FUNCTION -> IrType.I32
        TypeKind.TUPLE, TypeKind.STRUCT -> IrType.Void
        else -> ir(t)
    }

    /**
     * The IR type of a parameter: `out` parameters, mutable scalar `var`
     * parameters, pass-by-reference struct parameters, and borrowed view
     * parameters arrive as a 16-bit pointer to the caller's storage.
     */
    fun irParam(t: WolinType, isOut: Boolean = false, isView: Boolean = false, isVar: Boolean = false): IrType =
        if (t.kind == TypeKind.TUPLE) throw IllegalArgumentException("Tuple parameters are not supported")
        else if (isOut || isView || isVar || t.kind == TypeKind.STRUCT) IrType.Ptr else ir(t)
}
