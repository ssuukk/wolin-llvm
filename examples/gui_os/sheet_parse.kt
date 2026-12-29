package demo.app_sheet

import wolin.*

// Recursive-descent spreadsheet formula compiler -> RPN bytecode.
//
// Kept in its own source file so `app_sheet` can place the parser in a
// dedicated code overlay (`.ovl4`) separate from the hot evaluator (`.ovl1`)
// while remaining standalone-testable in non-overlay VICE tests.

const val OP_END: ubyte = 0x00
const val OP_PUSH_NUM: ubyte = 0x01
const val OP_PUSH_CELL: ubyte = 0x02
const val OP_PUSH_RANGE: ubyte = 0x03
const val OP_ADD: ubyte = 0x10
const val OP_SUB: ubyte = 0x11
const val OP_MUL: ubyte = 0x12
const val OP_DIV: ubyte = 0x13
const val OP_NEG: ubyte = 0x14
const val OP_FUNC: ubyte = 0x20

const val FN_NONE: ubyte = 0
const val FN_SUM: ubyte = 1
const val FN_AVG: ubyte = 2
const val FN_MIN: ubyte = 3
const val FN_MAX: ubyte = 4
const val FN_COUNT: ubyte = 5

private const val MAX_BC_LEN: ubyte = 127
private const val MAX_PARSE_DEPTH: ubyte = 12

@section(".bss") private var pSrcAddr: uword = 0
@section(".bss") private var pSrcLen: ubyte = 0
@section(".bss") private var pPos: ubyte = 0
@section(".bss") private var pOutAddr: uword = 0
@section(".bss") private var pOutCap: ubyte = 0
@section(".bss") private var pOutLen: ubyte = 0
@section(".bss") private var pErr: ubyte = 0
@section(".bss") private var pDepth: ubyte = 0
@section(".bss") private var pNumBuf: ubyte[24]
@section(".bss") private var pIdentBuf: ubyte[12]
@section(".bss") private var pCellRow: ubyte = 0
@section(".bss") private var pCellCol: ubyte = 0
@section(".bss") var sheetCompiledLen: ubyte = 0

private noinline fun pByteAt(idx: ubyte): ubyte {
    val p: ubyte^(pSrcAddr + idx.toUword())
    return p
}

private noinline fun pSkipSpaces() {
    while (pPos < pSrcLen) {
        val c: ubyte = pByteAt(pPos)
        if (c != a' ' && c != 9) break
        pPos++
    }
}

private noinline fun pPeek(): ubyte {
    pSkipSpaces()
    if (pPos >= pSrcLen) return 0
    return pByteAt(pPos)
}

private noinline fun pUpper(c: ubyte): ubyte {
    if (c >= a'a' && c <= a'z') return c - 32
    return c
}

private noinline fun pIsAlpha(c: ubyte): bool {
    val u: ubyte = pUpper(c)
    return u >= a'A' && u <= a'Z'
}

private noinline fun pIsDigit(c: ubyte): bool {
    return c >= a'0' && c <= a'9'
}

private noinline fun pEmit(b: ubyte) {
    if (pErr != SHEET_ERR_NONE) return
    if (pOutLen >= pOutCap || pOutLen >= MAX_BC_LEN) {
        pErr = SHEET_ERR_OVERFLOW
        return
    }
    var p: ubyte^(pOutAddr + pOutLen.toUword())
    p = b
    pOutLen++
}

private noinline fun pEmitDec(d: Dec) {
    pEmit(OP_PUSH_NUM)
    val lo: uword = d.mantissa.lo
    val hi: uword = d.mantissa.hi
    pEmit(lo.lo)
    pEmit(lo.hi)
    pEmit(hi.lo)
    pEmit(hi.hi)
    pEmit(d.exp.toUbyte())
    pEmit(d.neg)
}

private noinline fun pMatchFunc(len: ubyte): ubyte {
    if (len == 3) {
        val c0: ubyte = pIdentBuf[0]
        val c1: ubyte = pIdentBuf[1]
        val c2: ubyte = pIdentBuf[2]
        if (c0 == a'S' && c1 == a'U' && c2 == a'M') return FN_SUM
        if (c0 == a'A' && c1 == a'V' && c2 == a'G') return FN_AVG
        if (c0 == a'M' && c1 == a'I' && c2 == a'N') return FN_MIN
        if (c0 == a'M' && c1 == a'A' && c2 == a'X') return FN_MAX
    } else if (len == 5) {
        if (pIdentBuf[0] == a'C' && pIdentBuf[1] == a'O' &&
            pIdentBuf[2] == a'U' && pIdentBuf[3] == a'N' && pIdentBuf[4] == a'T'
        ) return FN_COUNT
    }
    return FN_NONE
}

private noinline fun pParseCellRef(): bool {
    pSkipSpaces()
    if (pPos >= pSrcLen) return false
    val first: ubyte = pUpper(pByteAt(pPos))
    if (first < a'A' || first > a'Z') return false
    if (pPos + 1 >= pSrcLen) return false
    if (!pIsDigit(pByteAt(pPos + 1))) return false
    val col: ubyte = first - a'A'
    pPos++
    var rowVal: uword = 0
    var digits: ubyte = 0
    while (pPos < pSrcLen && pIsDigit(pByteAt(pPos))) {
        val d: ubyte = pByteAt(pPos) - a'0'
        if (rowVal < 1000) {
            rowVal = (rowVal shl 3) + (rowVal shl 1) + d.toUword()
        }
        digits++
        pPos++
    }
    if (pPos < pSrcLen && pIsAlpha(pByteAt(pPos))) {
        pErr = SHEET_ERR_SYNTAX
        return false
    }
    if (digits == 0 || rowVal == 0 || rowVal > SHEET_ROWS.toUword()) {
        pErr = SHEET_ERR_REF
        return false
    }
    pCellRow = (rowVal - 1).toUbyte()
    pCellCol = col
    return true
}

private noinline fun pParseNumber() {
    pSkipSpaces()
    var n: ubyte = 0
    while (pPos < pSrcLen) {
        val ch: ubyte = pByteAt(pPos)
        val isNumCh: bool = pIsDigit(ch) || ch == a'.'
        val isExp: bool = (ch == a'e' || ch == a'E') && n > 0
        if (isNumCh) {
            if (n >= 23) { pErr = SHEET_ERR_SYNTAX; return }
            pNumBuf[n] = ch
            n++
            pPos++
        } else if (isExp) {
            if (n >= 23) { pErr = SHEET_ERR_SYNTAX; return }
            pNumBuf[n] = ch
            n++
            pPos++
            if (pPos < pSrcLen) {
                val sc: ubyte = pByteAt(pPos)
                if (sc == a'+' || sc == a'-') {
                    if (n >= 23) { pErr = SHEET_ERR_SYNTAX; return }
                    pNumBuf[n] = sc
                    n++
                    pPos++
                }
            }
        } else {
            break
        }
    }
    var d: Dec
    val st: ubyte = decParse(pNumBuf, n, d)
    if (st == DEC_ERR_OVERFLOW) {
        pErr = SHEET_ERR_OVERFLOW
        return
    }
    if (st != DEC_OK) {
        pErr = SHEET_ERR_SYNTAX
        return
    }
    pEmitDec(d)
}

private noinline fun pParseArg() {
    val savedPos: ubyte = pPos
    val savedErr: ubyte = pErr
    if (pParseCellRef()) {
        val r0: ubyte = pCellRow
        val c0: ubyte = pCellCol
        if (pPeek() == a':') {
            pPos++
            if (!pParseCellRef()) {
                if (pErr == SHEET_ERR_NONE) pErr = SHEET_ERR_SYNTAX
                return
            }
            val r1: ubyte = pCellRow
            val c1: ubyte = pCellCol
            val next: ubyte = pPeek()
            if (next != a',' && next != a')') {
                pErr = SHEET_ERR_SYNTAX
                return
            }
            pEmit(OP_PUSH_RANGE)
            pEmit(if (r0 <= r1) r0 else r1)
            pEmit(if (c0 <= c1) c0 else c1)
            pEmit(if (r0 <= r1) r1 else r0)
            pEmit(if (c0 <= c1) c1 else c0)
            return
        }
    }
    pPos = savedPos
    pErr = savedErr
    pParseExpr()
}

private noinline fun pParsePrimary() {
    if (pErr != SHEET_ERR_NONE) return
    val ch: ubyte = pPeek()
    if (ch == 0) {
        pErr = SHEET_ERR_SYNTAX
        return
    }
    if (ch == a'(') {
        pPos++
        if (pDepth >= MAX_PARSE_DEPTH) {
            pErr = SHEET_ERR_SYNTAX
            return
        }
        pDepth++
        pParseExpr()
        pDepth--
        if (pErr != SHEET_ERR_NONE) return
        if (pPeek() != a')') {
            pErr = SHEET_ERR_SYNTAX
            return
        }
        pPos++
        return
    }
    if (pIsDigit(ch) || ch == a'.') {
        pParseNumber()
        return
    }
    if (pIsAlpha(ch)) {
        val savedPos: ubyte = pPos
        var idLen: ubyte = 0
        while (pPos < pSrcLen) {
            val c: ubyte = pByteAt(pPos)
            if (pIsAlpha(c) || pIsDigit(c)) {
                if (idLen < 12) {
                    pIdentBuf[idLen] = pUpper(c)
                    idLen++
                }
                pPos++
            } else {
                break
            }
        }
        if (pPeek() == a'(') {
            val fnId: ubyte = pMatchFunc(idLen)
            if (fnId == FN_NONE) {
                pErr = SHEET_ERR_SYNTAX
                return
            }
            pPos++
            if (pDepth >= MAX_PARSE_DEPTH) {
                pErr = SHEET_ERR_SYNTAX
                return
            }
            pDepth++
            var argCount: ubyte = 0
            if (pPeek() == a')') {
                pDepth--
                pErr = SHEET_ERR_SYNTAX
                return
            }
            while (true) {
                pParseArg()
                if (pErr != SHEET_ERR_NONE) {
                    pDepth--
                    return
                }
                argCount++
                if (argCount > 16) {
                    pDepth--
                    pErr = SHEET_ERR_SYNTAX
                    return
                }
                val sep: ubyte = pPeek()
                if (sep == a',') {
                    pPos++
                } else if (sep == a')') {
                    pPos++
                    break
                } else {
                    pDepth--
                    pErr = SHEET_ERR_SYNTAX
                    return
                }
            }
            pDepth--
            pEmit(OP_FUNC)
            pEmit(fnId)
            pEmit(argCount)
            return
        }
        pPos = savedPos
        if (!pParseCellRef()) {
            if (pErr == SHEET_ERR_NONE) pErr = SHEET_ERR_SYNTAX
            return
        }
        if (pPeek() == a':') {
            pErr = SHEET_ERR_SYNTAX
            return
        }
        pEmit(OP_PUSH_CELL)
        pEmit(pCellRow)
        pEmit(pCellCol)
        return
    }
    pErr = SHEET_ERR_SYNTAX
}

private noinline fun pParseUnary() {
    if (pErr != SHEET_ERR_NONE) return
    val ch: ubyte = pPeek()
    if (ch == a'-') {
        pPos++
        if (pDepth >= MAX_PARSE_DEPTH) { pErr = SHEET_ERR_SYNTAX; return }
        pDepth++
        pParseUnary()
        pDepth--
        pEmit(OP_NEG)
        return
    }
    if (ch == a'+') {
        pPos++
        if (pDepth >= MAX_PARSE_DEPTH) { pErr = SHEET_ERR_SYNTAX; return }
        pDepth++
        pParseUnary()
        pDepth--
        return
    }
    pParsePrimary()
}

private noinline fun pParseTerm() {
    pParseUnary()
    while (pErr == SHEET_ERR_NONE) {
        val ch: ubyte = pPeek()
        if (ch == a'*') {
            pPos++
            pParseUnary()
            pEmit(OP_MUL)
        } else if (ch == a'/') {
            pPos++
            pParseUnary()
            pEmit(OP_DIV)
        } else {
            break
        }
    }
}

private noinline fun pParseExpr() {
    pParseTerm()
    while (pErr == SHEET_ERR_NONE) {
        val ch: ubyte = pPeek()
        if (ch == a'+') {
            pPos++
            pParseTerm()
            pEmit(OP_ADD)
        } else if (ch == a'-') {
            pPos++
            pParseTerm()
            pEmit(OP_SUB)
        } else {
            break
        }
    }
}

noinline fun sheetCompileFormula(
    src: ubyte[],
    len: ubyte,
    var outBc: ubyte[],
    cap: ubyte
): ubyte {
    pSrcAddr = addrOf(src)
    pSrcLen = len
    pPos = 0
    pOutAddr = addrOf(outBc)
    pOutCap = cap
    pOutLen = 0
    pErr = SHEET_ERR_NONE
    pDepth = 0
    sheetCompiledLen = 0

    if (pPeek() == a'=') {
        pPos++
    }
    if (pPeek() == 0) {
        return SHEET_ERR_SYNTAX
    }
    pParseExpr()
    if (pErr == SHEET_ERR_NONE && pPeek() != 0) {
        pErr = SHEET_ERR_SYNTAX
    }
    if (pErr == SHEET_ERR_NONE) {
        pEmit(OP_END)
    }
    if (pErr != SHEET_ERR_NONE) {
        sheetCompiledLen = 0
        return pErr
    }
    sheetCompiledLen = pOutLen
    return SHEET_ERR_NONE
}
