package pl.qus.wolin.sema

/**
 * Shared compile-time scalar and constant-array operations used by both
 * [ConstFolder] and [ConstEvaluator], so 8/16-bit wrapping, signedness,
 * shift masking, and explicit integer conversions stay identical everywhere.
 */
internal object ConstOps {

    fun evalUnary(op: String, operand: ConstValue, resultType: WolinType): ConstValue? = when (op) {
        "-", "+" -> when (operand) {
            is ConstValue.IntValue ->
                ConstValue.IntValue(if (op == "-") -operand.bits else operand.bits, resultType)
            is ConstValue.FloatValue ->
                finiteFloat(if (op == "-") -operand.value else operand.value)
            else -> null
        }
        "!" -> (operand as? ConstValue.BoolValue)?.let { ConstValue.BoolValue(!it.value) }
        else -> null
    }

    fun evalBinary(op: String, left: ConstValue, right: ConstValue, resultType: WolinType): ConstValue? = when {
        left is ConstValue.IntValue && right is ConstValue.IntValue -> evalIntBinary(op, left, right, resultType)
        left is ConstValue.FloatValue && right is ConstValue.FloatValue -> evalFloatBinary(op, left, right)
        left is ConstValue.BoolValue && right is ConstValue.BoolValue -> when (op) {
            "==" -> ConstValue.BoolValue(left.value == right.value)
            "!=" -> ConstValue.BoolValue(left.value != right.value)
            else -> null
        }
        else -> null
    }

    fun evalConvert(value: ConstValue, to: WolinType): ConstValue.IntValue? {
        val v = value as? ConstValue.IntValue ?: return null
        val signed = isSigned(v.type)
        val src = signedOrUnsigned(v)
        val bits = when {
            width(to) == 16 && width(v.type) == 8 -> if (signed) (src shl 24) shr 24 else src
            else -> src
        }
        return ConstValue.IntValue(mask(bits, to), to)
    }

    fun evalArrayRead(array: ConstValue.ArrayValue, index: ConstValue.IntValue): ConstValue? {
        val length = array.count
            ?: if (array.indexType.kind == TypeKind.UWORD || array.indexType.kind == TypeKind.WORD) 65536 else 256
        val idx = signedOrUnsigned(index)
        if (idx < 0 || idx >= length) return null
        return array.elements.getOrElse(idx.toInt()) { zeroFor(array.elementType) }
    }

    fun finiteFloat(value: Double): ConstValue.FloatValue? =
        if (value.isFinite()) ConstValue.FloatValue(value) else null

    /** The bits of [v] masked to the width of [t]. */
    fun mask(v: Long, t: WolinType): Long =
        v and ((1L shl width(t)) - 1)

    fun width(t: WolinType): Int =
        if (t.kind == TypeKind.UWORD || t.kind == TypeKind.WORD) 16 else 8

    fun isSigned(t: WolinType): Boolean =
        t.kind == TypeKind.BYTE || t.kind == TypeKind.WORD

    /** The signed view of [bits] of [t]'s width. */
    fun signedView(bits: Long, t: WolinType): Long {
        val max = 1L shl width(t)
        return if (bits >= max / 2) bits - max else bits
    }

    fun signedOrUnsigned(v: ConstValue.IntValue): Long {
        val w = mask(v.bits, v.type)
        return if (isSigned(v.type)) signedView(w, v.type) else w
    }

    private fun evalIntBinary(
        op: String,
        l: ConstValue.IntValue,
        r: ConstValue.IntValue,
        resultType: WolinType,
    ): ConstValue? {
        val lw = mask(l.bits, l.type)
        val rw = mask(r.bits, r.type)
        val ls = if (isSigned(l.type)) signedView(lw, l.type) else lw
        val rs = if (isSigned(r.type)) signedView(rw, r.type) else rw
        return when (op) {
            "<" -> ConstValue.BoolValue(ls < rs)
            "<=" -> ConstValue.BoolValue(ls <= rs)
            ">" -> ConstValue.BoolValue(ls > rs)
            ">=" -> ConstValue.BoolValue(ls >= rs)
            "==" -> ConstValue.BoolValue(lw == rw)
            "!=" -> ConstValue.BoolValue(lw != rw)
            else -> {
                // The shift count is taken modulo the width, as the runtime mask does.
                val count = (rw and (width(resultType) - 1L)).toInt()
                val result = when (op) {
                    "+" -> ls + rs
                    "-" -> ls - rs
                    "*" -> ls * rs
                    "/" -> if (rs == 0L) return null else ls / rs
                    "%" -> if (rs == 0L) return null else ls % rs
                    "&" -> ls and rs
                    "|" -> ls or rs
                    "xor" -> ls xor rs
                    "shl" -> lw shl count
                    "shr" -> if (isSigned(l.type)) ls shr count else lw shr count
                    "ushr" -> lw shr count
                    else -> return null
                }
                ConstValue.IntValue(mask(result, resultType), resultType)
            }
        }
    }

    private fun evalFloatBinary(op: String, l: ConstValue.FloatValue, r: ConstValue.FloatValue): ConstValue? = when (op) {
        "+" -> finiteFloat(l.value + r.value)
        "-" -> finiteFloat(l.value - r.value)
        "*" -> finiteFloat(l.value * r.value)
        "/" -> finiteFloat(l.value / r.value)
        "%" -> finiteFloat(l.value % r.value)
        "<" -> ConstValue.BoolValue(l.value < r.value)
        "<=" -> ConstValue.BoolValue(l.value <= r.value)
        ">" -> ConstValue.BoolValue(l.value > r.value)
        ">=" -> ConstValue.BoolValue(l.value >= r.value)
        "==" -> ConstValue.BoolValue(l.value == r.value)
        "!=" -> ConstValue.BoolValue(l.value != r.value)
        else -> null
    }
}
