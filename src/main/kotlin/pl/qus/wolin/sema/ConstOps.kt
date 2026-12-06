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
        "~" -> (operand as? ConstValue.IntValue)?.let {
            ConstValue.IntValue(mask(it.bits.inv(), resultType), resultType)
        }
        else -> null
    }

    fun evalRotate(left: Boolean, operand: ConstValue, count: ConstValue?, resultType: WolinType): ConstValue.IntValue? {
        val v = operand as? ConstValue.IntValue ?: return null
        val w = width(resultType)
        val rawBits = mask(v.bits, resultType)
        val c = if (count == null) 1 else {
            val cv = count as? ConstValue.IntValue ?: return null
            (mask(cv.bits, cv.type) and (w - 1L)).toInt()
        }
        if (c == 0) return ConstValue.IntValue(rawBits, resultType)
        val rotated = if (left) {
            (rawBits shl c) or (rawBits ushr (w - c))
        } else {
            (rawBits ushr c) or (rawBits shl (w - c))
        }
        return ConstValue.IntValue(mask(rotated, resultType), resultType)
    }

    fun evalExtractPart(name: String, operand: ConstValue, resultType: WolinType): ConstValue.IntValue? {
        val v = operand as? ConstValue.IntValue ?: return null
        val rawBits = mask(v.bits, v.type)
        val half = width(v.type) / 2
        val part = if (name == "lo") rawBits else (rawBits ushr half)
        return ConstValue.IntValue(mask(part, resultType), resultType)
    }

    fun evalJoinWords(hi: ConstValue, lo: ConstValue, resultType: WolinType): ConstValue.IntValue? {
        val hv = hi as? ConstValue.IntValue ?: return null
        val lv = lo as? ConstValue.IntValue ?: return null
        val half = width(resultType) / 2
        val hiBits = mask(hv.bits, hv.type)
        val loBits = mask(lv.bits, lv.type)
        return ConstValue.IntValue(mask((hiBits shl half) or loBits, resultType), resultType)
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

    fun evalConvert(value: ConstValue, to: WolinType): ConstValue? = when {
        value is ConstValue.IntValue && to.kind == TypeKind.FLOAT ->
            ConstValue.FloatValue(signedOrUnsigned(value).toFloat().toDouble())
        value is ConstValue.IntValue && to.isInteger ->
            ConstValue.IntValue(mask(signedOrUnsigned(value), to), to)
        value is ConstValue.FloatValue && to.kind == TypeKind.FLOAT -> value
        value is ConstValue.FloatValue && to.isInteger ->
            ConstValue.IntValue(floatToBits(value.value.toFloat(), to), to)
        else -> null
    }

    /**
     * Float to integer, matching the emitter: truncate toward zero, map NaN to
     * zero, and saturate out-of-range values to the target bound.
     */
    private fun floatToBits(value: Float, to: WolinType): Long {
        if (value.isNaN()) return 0L
        val width = width(to)
        val signed = isSigned(to)
        val firstOut = when {
            signed -> when (width) {
                8 -> 128f
                16 -> 32768f
                else -> 2147483648f
            }
            else -> when (width) {
                8 -> 256f
                16 -> 65536f
                else -> 4294967296f
            }
        }
        val converted = if (signed) {
            when {
                value >= firstOut -> (1L shl (width - 1)) - 1
                value < -firstOut -> -(1L shl (width - 1))
                else -> value.toLong()
            }
        } else {
            when {
                value >= firstOut -> (1L shl width) - 1
                value <= 0f -> 0L
                else -> value.toLong()
            }
        }
        return mask(converted, to)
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

    fun width(t: WolinType): Int = when (t.kind) {
        TypeKind.UBYTE, TypeKind.BYTE -> 8
        TypeKind.UWORD, TypeKind.WORD -> 16
        TypeKind.UDWORD, TypeKind.DWORD -> 32
        else -> 8
    }

    fun isSigned(t: WolinType): Boolean =
        t.kind == TypeKind.BYTE || t.kind == TypeKind.WORD || t.kind == TypeKind.DWORD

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
