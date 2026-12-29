package wolin

// Integer-only 7-significant-digit decimal floating-point library.
//
// Value = (-1)^neg * mantissa * 10^exp
//   - Canonical zero: mantissa == 0, exp == 0, neg == 0.
//   - Non-zero canonical form: 1 <= mantissa <= 9,999,999 with no trailing
//     decimal zeros; both `exp` and scientific exponent (`exp + digits - 1`)
//     stay in -99..99.
//   - Never uses IEEE-754 `float` or 32-bit hardware division/multiplication
//     helpers, keeping `.wproc` code size minimal on 6502.

const val DEC_OK: ubyte = 0
const val DEC_ERR_SYNTAX: ubyte = 1
const val DEC_ERR_OVERFLOW: ubyte = 2
const val DEC_ERR_DIV0: ubyte = 3
const val DEC_ERR_RANGE: ubyte = 4

const val DEC_MAX_DIGITS: ubyte = 7
const val DEC_EXP_MIN: byte = -99
const val DEC_EXP_MAX: byte = 99

private const val DEC_POW10: udword[10] = [
    1000000000, 100000000, 10000000, 1000000, 100000,
    10000, 1000, 100, 10, 1
]

value struct Dec {
    var mantissa: udword = 0
    var exp: byte = 0
    var neg: ubyte = 0
}

private noinline fun decMul10(v: udword): udword {
    return (v shl 3) + (v shl 1)
}

// Split a positive udword into MSB-first decimal digits in `dst[0..n-1]`.
// Returns 0 when v == 0. Uses subtraction by DEC_POW10 (no __udivsi3).
private noinline fun decSplitDigits(v: udword, var dst: ubyte[]): ubyte {
    if (v == 0) return 0
    var rem: udword = v
    var n: ubyte = 0
    var i: ubyte = 0
    while (i < 10) {
        val p: udword = DEC_POW10[i]
        var d: ubyte = 0
        while (rem >= p) {
            rem = rem - p
            d++
        }
        if (d != 0 || n != 0) {
            dst[n] = d
            n++
        }
        i++
    }
    return n
}

// Round `d[0..n-1]` up by 1 at index `n-1`. Returns true if carry overflowed
// past `d[0]` (meaning value became 10^n).
private noinline fun decRoundUpDigits(var d: ubyte[], n: ubyte): bool {
    var i: ubyte = n
    while (i > 0) {
        i--
        if (d[i] < 9) {
            d[i] = d[i] + 1
            return false
        }
        d[i] = 0
    }
    return true
}

// Normalize a raw MSB-first digit buffer `d[0..rawLen-1]` with decimal scale
// `rawExp` and sign `neg` into canonical `Dec`.
private noinline fun decTrimTrailing(d: ubyte[], nIn: ubyte, var expRef: word): ubyte {
    var n: ubyte = nIn
    while (n > 1 && d[n - 1] == 0) {
        n--
        expRef = expRef + 1
    }
    return n
}

private noinline fun decTruncRound(var d: ubyte[], nIn: ubyte, keep: ubyte, var expRef: word): ubyte {
    val drop: ubyte = nIn - keep
    val rUp: bool = d[keep] >= 5
    expRef = expRef + drop.toUword().toWord()
    var n: ubyte = keep
    if (rUp && decRoundUpDigits(d, n)) {
        d[0] = 1
        n = 1
        expRef = expRef + keep.toUword().toWord()
    }
    return decTrimTrailing(d, n, expRef)
}

private noinline fun decFromDigits(
    var d: ubyte[],
    rawLen: ubyte,
    rawExp: word,
    neg: ubyte,
    var out: Dec
): ubyte {
    var start: ubyte = 0
    while (start < rawLen && d[start] == 0) start++
    if (start >= rawLen) {
        decZero(out)
        return DEC_OK
    }
    var n: ubyte = rawLen - start
    if (start > 0) {
        var i: ubyte = 0
        while (i < n) { d[i] = d[start + i]; i++ }
    }
    var expRef: word = rawExp

    if (n > DEC_MAX_DIGITS) {
        n = decTruncRound(d, n, DEC_MAX_DIGITS, expRef)
    } else {
        n = decTrimTrailing(d, n, expRef)
    }

    var sciExp: word = expRef + (n - 1).toUword().toWord()
    if (sciExp > 99) { decZero(out); return DEC_ERR_OVERFLOW }
    if (sciExp < -99) { decZero(out); return DEC_OK }

    if (expRef < -99) {
        val drop2: ubyte = (-99 - expRef).toUword().toUbyte()
        n = decTruncRound(d, n, n - drop2, expRef)
        sciExp = expRef + (n - 1).toUword().toWord()
        if (sciExp > 99) { decZero(out); return DEC_ERR_OVERFLOW }
    }

    var m: udword = 0
    var k: ubyte = 0
    while (k < n) {
        m = decMul10(m) + d[k].toUdword()
        k++
    }
    out.mantissa = m
    out.exp = expRef.toByte()
    out.neg = if (m == 0) 0 else neg
    return DEC_OK
}

noinline fun decZero(var out: Dec) {
    out.mantissa = 0
    out.exp = 0
    out.neg = 0
}

noinline fun decCopy(var dst: Dec, src: Dec) {
    dst.mantissa = src.mantissa
    dst.exp = src.exp
    dst.neg = src.neg
}

noinline fun decIsZero(d: Dec): bool {
    return d.mantissa == 0
}

noinline fun decNeg(var d: Dec) {
    if (d.mantissa == 0) {
        d.neg = 0
    } else {
        d.neg = if (d.neg == 0) 1 else 0
    }
}

noinline fun decAbs(var d: Dec) {
    d.neg = 0
}

noinline fun decFromU32(v: udword, var out: Dec): ubyte {
    if (v == 0) {
        decZero(out)
        return DEC_OK
    }
    var dig: ubyte[10]
    val n: ubyte = decSplitDigits(v, dig)
    return decFromDigits(dig, n, 0, 0, out)
}

private noinline fun decDigitsAndSci(d: Dec, var dig: ubyte[], out nOut: ubyte): word {
    val n: ubyte = decSplitDigits(d.mantissa, dig)
    nOut = n
    return d.exp.toWord() + (n - 1).toUword().toWord()
}

// Compare magnitudes of two non-zero Dec values: -1 if |a|<|b|, 0 if eq, 1 if |a|>|b|.
private noinline fun decCmpMag(a: Dec, b: Dec): byte {
    var da: ubyte[10]
    var db: ubyte[10]
    var na: ubyte = 0
    var nb: ubyte = 0
    val sciA: word = decDigitsAndSci(a, da, na)
    val sciB: word = decDigitsAndSci(b, db, nb)
    if (sciA < sciB) return -1
    if (sciA > sciB) return 1
    val maxN: ubyte = if (na > nb) na else nb
    var i: ubyte = 0
    while (i < maxN) {
        val ca: ubyte = if (i < na) da[i] else 0
        val cb: ubyte = if (i < nb) db[i] else 0
        if (ca < cb) return -1
        if (ca > cb) return 1
        i++
    }
    return 0
}

noinline fun decCmp(a: Dec, b: Dec): byte {
    val az: bool = a.mantissa == 0
    val bz: bool = b.mantissa == 0
    if (az && bz) return 0
    if (az) return if (b.neg != 0) 1 else -1
    if (bz) return if (a.neg != 0) -1 else 1
    if (a.neg != b.neg) return if (a.neg != 0) -1 else 1
    val m: byte = decCmpMag(a, b)
    return if (a.neg != 0) (0 - m) else m
}

// Internal add where both inputs are non-zero and |hi| >= |lo|.
private noinline fun decAddOrdered(hi: Dec, lo: Dec, var out: Dec): ubyte {
    var dh: ubyte[10]
    var dl: ubyte[10]
    var nh: ubyte = 0
    var nl: ubyte = 0
    val sciH: word = decDigitsAndSci(hi, dh, nh)
    val sciL: word = decDigitsAndSci(lo, dl, nl)
    val sciDiff: word = sciH - sciL
    if (sciDiff > 8) {
        decCopy(out, hi)
        return DEC_OK
    }
    val diffU: ubyte = sciDiff.toUword().toUbyte()
    val loEnd: ubyte = diffU + nl
    val width: ubyte = if (nh > loEnd) nh else loEnd
    val total: ubyte = width + 1

    var ah: ubyte[17]
    var i: ubyte = 0
    while (i < total) {
        ah[i] = 0
        i++
    }
    i = 0
    while (i < nh) {
        ah[1 + i] = dh[i]
        i++
    }

    val sameSign: bool = hi.neg == lo.neg
    var cb: ubyte = 0
    var idx: ubyte = total
    while (idx > 0) {
        idx--
        var lv: ubyte = 0
        if (idx >= 1 + diffU) {
            val li: ubyte = idx - (1 + diffU)
            if (li < nl) lv = dl[li]
        }
        if (sameSign) {
            var sum: ubyte = ah[idx] + lv + cb
            if (sum >= 10) { sum = sum - 10; cb = 1 } else { cb = 0 }
            ah[idx] = sum
        } else {
            val sub: ubyte = lv + cb
            if (ah[idx] < sub) { ah[idx] = (ah[idx] + 10) - sub; cb = 1 }
            else { ah[idx] = ah[idx] - sub; cb = 0 }
        }
    }
    val baseExp: word = sciH - (width - 1).toUword().toWord()
    return decFromDigits(ah, total, baseExp, hi.neg, out)
}

noinline fun decAdd(a: Dec, b: Dec, var out: Dec): ubyte {
    if (a.mantissa == 0) {
        decCopy(out, b)
        return DEC_OK
    }
    if (b.mantissa == 0) {
        decCopy(out, a)
        return DEC_OK
    }
    val cmp: byte = decCmpMag(a, b)
    if (cmp >= 0) {
        return decAddOrdered(a, b, out)
    }
    return decAddOrdered(b, a, out)
}

noinline fun decSub(a: Dec, b: Dec, var out: Dec): ubyte {
    var nb: Dec
    decCopy(nb, b)
    decNeg(nb)
    return decAdd(a, nb, out)
}

private noinline fun decMulDigit(a: ubyte, b: ubyte): uword {
    var prod: uword = 0
    var k: ubyte = b
    while (k > 0) {
        prod = prod + a.toUword()
        k--
    }
    return prod
}

private noinline fun decScaleTo7(v: udword, var expOut: word): udword {
    var x: udword = v
    while (x < 1000000) {
        x = decMul10(x)
        expOut = expOut - 1
    }
    return x
}

private noinline fun decAddSmallAt(var dig: ubyte[], pos: ubyte, addVal: ubyte) {
    var p: ubyte = pos
    var carry: ubyte = addVal
    while (carry > 0) {
        var v: ubyte = dig[p] + carry
        carry = 0
        while (v >= 10) {
            v = v - 10
            carry++
        }
        dig[p] = v
        if (p == 0) break
        p--
    }
}

noinline fun decMul(a: Dec, b: Dec, var out: Dec): ubyte {
    if (a.mantissa == 0 || b.mantissa == 0) {
        decZero(out)
        return DEC_OK
    }
    var da: ubyte[10]
    var db: ubyte[10]
    val na: ubyte = decSplitDigits(a.mantissa, da)
    val nb: ubyte = decSplitDigits(b.mantissa, db)
    val neg: ubyte = if (a.neg != b.neg) 1 else 0
    val expSum: word = a.exp.toWord() + b.exp.toWord()
    val total: ubyte = na + nb

    var dig: ubyte[16]
    var i: ubyte = 0
    while (i < total) {
        dig[i] = 0
        i++
    }
    i = 0
    while (i < na) {
        val ai: ubyte = da[i]
        var j: ubyte = 0
        while (j < nb) {
            val prod: ubyte = decMulDigit(ai, db[j]).toUbyte()
            if (prod != 0) decAddSmallAt(dig, i + j + 1, prod)
            j++
        }
        i++
    }
    return decFromDigits(dig, total, expSum, neg, out)
}

private noinline fun decDivStep(var remRef: udword, div: udword): ubyte {
    var rem: udword = remRef
    var d: ubyte = 0
    while (rem >= div) {
        rem = rem - div
        d++
    }
    remRef = decMul10(rem)
    return d
}

noinline fun decDiv(a: Dec, b: Dec, var out: Dec): ubyte {
    if (b.mantissa == 0) {
        decZero(out)
        return DEC_ERR_DIV0
    }
    if (a.mantissa == 0) {
        decZero(out)
        return DEC_OK
    }
    val neg: ubyte = if (a.neg != b.neg) 1 else 0
    var expA: word = a.exp.toWord()
    var expB: word = b.exp.toWord()
    var remRef: udword = decScaleTo7(a.mantissa, expA)
    val div: udword = decScaleTo7(b.mantissa, expB)
    var expQ: word = expA - expB
    if (remRef < div) {
        remRef = decMul10(remRef)
        expQ--
    }
    var q: ubyte[8]
    var n: ubyte = 0
    while (n < 8) {
        q[n] = decDivStep(remRef, div)
        n++
    }
    return decFromDigits(q, 8, expQ - 7, neg, out)
}

noinline fun decParse(src: ubyte[], len: ubyte, var out: Dec): ubyte {
    var s: ubyte = 0
    var e: ubyte = len
    while (s < e && (src[s] == a' ' || src[s] == 9)) s++
    while (e > s && (src[e - 1] == a' ' || src[e - 1] == 9)) e--
    if (s >= e) {
        decZero(out)
        return DEC_ERR_SYNTAX
    }

    var neg: ubyte = 0
    if (src[s] == a'-') {
        neg = 1
        s++
    } else if (src[s] == a'+') {
        s++
    }

    var dig: ubyte[8]
    var digLen: ubyte = 0
    var expAdj: word = 0
    var sawDigit: bool = false
    var inFrac: bool = false

    while (s < e) {
        val ch: ubyte = src[s]
        if (ch >= a'0' && ch <= a'9') {
            sawDigit = true
            val d: ubyte = ch - a'0'
            if (digLen == 0 && d == 0) {
                if (inFrac) expAdj--
            } else if (digLen < 8) {
                dig[digLen] = d
                digLen++
                if (inFrac) expAdj--
            } else {
                if (!inFrac) expAdj++
            }
            s++
        } else if (ch == a'.') {
            if (inFrac) {
                decZero(out)
                return DEC_ERR_SYNTAX
            }
            inFrac = true
            s++
        } else if (ch == a'e' || ch == a'E') {
            break
        } else {
            decZero(out)
            return DEC_ERR_SYNTAX
        }
    }

    if (!sawDigit) {
        decZero(out)
        return DEC_ERR_SYNTAX
    }

    var expPart: word = 0
    if (s < e) {
        // Must be 'e' or 'E'.
        s++
        var expNeg: bool = false
        if (s < e && (src[s] == a'-' || src[s] == a'+')) {
            expNeg = src[s] == a'-'
            s++
        }
        var sawExpDigit: bool = false
        while (s < e) {
            val ch: ubyte = src[s]
            if (ch < a'0' || ch > a'9') {
                decZero(out)
                return DEC_ERR_SYNTAX
            }
            sawExpDigit = true
            if (expPart < 1000) {
                expPart = (expPart shl 3) + (expPart shl 1) + (ch - a'0').toUword().toWord()
            }
            s++
        }
        if (!sawExpDigit) {
            decZero(out)
            return DEC_ERR_SYNTAX
        }
        if (expNeg) expPart = 0 - expPart
    }

    if (digLen == 0) {
        decZero(out)
        return DEC_OK
    }
    return decFromDigits(dig, digLen, expAdj + expPart, neg, out)
}

private struct DecFmtBuf {
    var addr: uword = 0
    var pos: ubyte = 0
    var cap: ubyte = 0
}

private noinline fun decEmit(var fb: DecFmtBuf, ch: ubyte) {
    if (fb.cap == 0 || fb.pos >= fb.cap - 1) return
    var p: ubyte^(fb.addr + fb.pos.toUword())
    p = ch
    fb.pos++
}

private noinline fun decPutZeros(var fb: DecFmtBuf, count: ubyte) {
    var z: ubyte = count
    while (z > 0) {
        decEmit(fb, a'0')
        z--
    }
}

private noinline fun decPutDigits(var fb: DecFmtBuf, dig: ubyte[], start: ubyte, end: ubyte) {
    var i: ubyte = start
    while (i < end) {
        decEmit(fb, a'0' + dig[i])
        i++
    }
}

private noinline fun decFormatMode(d: Dec, var dst: ubyte[], cap: ubyte, widePlain: bool): ubyte {
    if (cap == 0) return 0
    var fb: DecFmtBuf
    fb.addr = addrOf(dst)
    fb.pos = 0
    fb.cap = cap
    if (d.mantissa == 0) {
        decEmit(fb, a'0')
        dst[fb.pos] = 0
        return fb.pos
    }
    var dig: ubyte[10]
    val n: ubyte = decSplitDigits(d.mantissa, dig)
    val expW: word = d.exp.toWord()
    val sciExp: word = expW + (n - 1).toUword().toWord()
    var usePlain: bool = sciExp >= -4 && sciExp <= 6
    if (widePlain && !usePlain && sciExp >= -9 && sciExp <= 12) {
        var plainLen: word = (if (d.neg != 0) 1 else 0) + n.toUword().toWord()
        if (expW >= 0) plainLen = plainLen + expW
        else if (sciExp >= 0) plainLen = plainLen + 1
        else plainLen = plainLen + 1 - sciExp
        usePlain = plainLen < cap.toUword().toWord()
    }
    if (d.neg != 0) decEmit(fb, a'-')
    if (usePlain) {
        if (expW >= 0) {
            decPutDigits(fb, dig, 0, n)
            decPutZeros(fb, expW.toUword().toUbyte())
        } else if (sciExp >= 0) {
            val intD: ubyte = (sciExp + 1).toUword().toUbyte()
            decPutDigits(fb, dig, 0, intD)
            decEmit(fb, a'.')
            decPutDigits(fb, dig, intD, n)
        } else {
            decEmit(fb, a'0')
            decEmit(fb, a'.')
            decPutZeros(fb, ((0 - sciExp) - 1).toUword().toUbyte())
            decPutDigits(fb, dig, 0, n)
        }
    } else {
        decEmit(fb, a'0' + dig[0])
        if (n > 1) {
            decEmit(fb, a'.')
            decPutDigits(fb, dig, 1, n)
        }
        decEmit(fb, a'E')
        var eAbs: ubyte = 0
        if (sciExp < 0) {
            decEmit(fb, a'-')
            eAbs = (0 - sciExp).toUword().toUbyte()
        } else {
            decEmit(fb, a'+')
            eAbs = sciExp.toUword().toUbyte()
        }
        var tens: ubyte = 0
        while (eAbs >= 10) { eAbs = eAbs - 10; tens++ }
        decEmit(fb, a'0' + tens)
        decEmit(fb, a'0' + eAbs)
    }
    dst[fb.pos] = 0
    return fb.pos
}

// Format `d` for display (plain decimal for [1e-4, 1e7), scientific outside).
// NUL-terminates `dst` when `cap > 0`; returns length written.
noinline fun decFormat(d: Dec, var dst: ubyte[], cap: ubyte): ubyte {
    return decFormatMode(d, dst, cap, false)
}

// Format `d` as plain decimal when it fits cleanly (sciExp in -9..12 and fits
// inside `cap - 1`), otherwise fall back to scientific notation.
noinline fun decPlain(d: Dec, var dst: ubyte[], cap: ubyte): ubyte {
    return decFormatMode(d, dst, cap, true)
}
