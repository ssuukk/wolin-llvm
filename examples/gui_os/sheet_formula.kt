package demo.app_sheet

import wolin.*
import wolin.gui.*

// Reentrant RPN formula evaluator with cycle detection and range aggregates.
//
// Zero float, zero heap allocation. Bytecode is read directly from the REU
// pool cache during evaluation so recursive cell evaluation uses minimal stack.

private const val MAX_EVAL_DEPTH: ubyte = 24
private const val EVAL_STACK_CAP: ubyte = 16
private const val STK_NUM: ubyte = 0
private const val STK_RANGE: ubyte = 1

@section(".bss") private var stMant: udword[16]
@section(".bss") private var stExp: byte[16]
@section(".bss") private var stNeg: ubyte[16]
@section(".bss") private var stTag: ubyte[16]
@section(".bss") private var evalSp: ubyte = 0

private noinline fun stPushDec(d: Dec): ubyte {
    if (evalSp >= EVAL_STACK_CAP) return SHEET_ERR_OVERFLOW
    stMant[evalSp] = d.mantissa
    stExp[evalSp] = d.exp
    stNeg[evalSp] = d.neg
    stTag[evalSp] = STK_NUM
    evalSp++
    return SHEET_ERR_NONE
}

private noinline fun stPushRange(r0: ubyte, c0: ubyte, r1: ubyte, c1: ubyte): ubyte {
    if (evalSp >= EVAL_STACK_CAP) return SHEET_ERR_OVERFLOW
    stMant[evalSp] = udword(uword(c1, r1), uword(c0, r0))
    stExp[evalSp] = 0
    stNeg[evalSp] = 0
    stTag[evalSp] = STK_RANGE
    evalSp++
    return SHEET_ERR_NONE
}

private noinline fun stPopDec(baseSp: ubyte, var out: Dec): ubyte {
    if (evalSp <= baseSp) return SHEET_ERR_SYNTAX
    evalSp--
    if (stTag[evalSp] != STK_NUM) return SHEET_ERR_VALUE
    out.mantissa = stMant[evalSp]
    out.exp = stExp[evalSp]
    out.neg = stNeg[evalSp]
    return SHEET_ERR_NONE
}

private noinline fun decErrToSheetErr(decErr: ubyte): ubyte {
    if (decErr == DEC_OK) return SHEET_ERR_NONE
    if (decErr == DEC_ERR_DIV0) return SHEET_ERR_DIV0
    if (decErr == DEC_ERR_OVERFLOW) return SHEET_ERR_OVERFLOW
    return SHEET_ERR_VALUE
}

private noinline fun evalFoldNumber(
    fnId: ubyte,
    v: Dec,
    var acc: Dec,
    hasVal: bool
): ubyte {
    if (fnId == FN_SUM || fnId == FN_AVG) {
        val st: ubyte = decAdd(acc, v, acc)
        if (st != DEC_OK) return decErrToSheetErr(st)
    } else if (fnId == FN_MIN) {
        if (!hasVal || decCmp(v, acc) < 0) decCopy(acc, v)
    } else if (fnId == FN_MAX) {
        if (!hasVal || decCmp(v, acc) > 0) decCopy(acc, v)
    }
    return SHEET_ERR_NONE
}

private noinline fun evalFunc(fnId: ubyte, argCount: ubyte, baseSp: ubyte, depth: ubyte): ubyte {
    if (evalSp < baseSp + argCount) return SHEET_ERR_SYNTAX
    val firstIdx: ubyte = evalSp - argCount
    var acc: Dec
    decZero(acc)
    var hasVal: bool = false
    var count: uword = 0
    var curVal: Dec

    var idx: ubyte = firstIdx
    while (idx < evalSp) {
        if (stTag[idx] == STK_NUM) {
            curVal.mantissa = stMant[idx]
            curVal.exp = stExp[idx]
            curVal.neg = stNeg[idx]
            val fe: ubyte = evalFoldNumber(fnId, curVal, acc, hasVal)
            if (fe != SHEET_ERR_NONE) {
                evalSp = firstIdx
                return fe
            }
            hasVal = true
            count++
        } else {
            val packed: udword = stMant[idx]
            val r0: ubyte = packed.lo.lo
            val c0: ubyte = packed.lo.hi
            val r1: ubyte = packed.hi.lo
            val c1: ubyte = packed.hi.hi
            var r: ubyte = r0
            while (r <= r1) {
                var c: ubyte = c0
                while (c <= c1) {
                    val flags: ubyte = sheetCellFlags(r, c)
                    val kind: ubyte = flags & CELL_KIND_MASK
                    if (kind == CELL_NUMBER) {
                        sheetGetDec(r, c, curVal)
                        val fe: ubyte = evalFoldNumber(fnId, curVal, acc, hasVal)
                        if (fe != SHEET_ERR_NONE) { evalSp = firstIdx; return fe }
                        hasVal = true
                        count++
                    } else if (kind == CELL_ERROR) {
                        val ce: ubyte = sheetCellError(r, c)
                        evalSp = firstIdx
                        return if (ce != SHEET_ERR_NONE) ce else SHEET_ERR_VALUE
                    } else if (kind == CELL_FORMULA) {
                        val evErr: ubyte = sheetEvalCellDepth(r, c, curVal, depth + 1)
                        if (evErr != SHEET_ERR_NONE) { evalSp = firstIdx; return evErr }
                        val fe: ubyte = evalFoldNumber(fnId, curVal, acc, hasVal)
                        if (fe != SHEET_ERR_NONE) { evalSp = firstIdx; return fe }
                        hasVal = true
                        count++
                    }
                    c++
                }
                r++
            }
        }
        idx++
    }
    evalSp = firstIdx

    if (fnId == FN_COUNT) {
        decFromU32(count.toUdword(), acc)
    } else if (fnId == FN_AVG) {
        if (count == 0) return SHEET_ERR_DIV0
        var cntDec: Dec
        decFromU32(count.toUdword(), cntDec)
        val st: ubyte = decDiv(acc, cntDec, acc)
        if (st != DEC_OK) return decErrToSheetErr(st)
    }
    return stPushDec(acc)
}

private noinline fun bcReadByte(var pc: uword): ubyte {
    val off: uword = pc
    pc = off + 1
    return procReuGetByte(sheetPoolBuf.base + off)
}

private noinline fun evalBytecode(bcStart: uword, depth: ubyte, var out: Dec): ubyte {
    val baseSp: ubyte = evalSp
    var pc: uword = bcStart
    var err: ubyte = SHEET_ERR_NONE
    var lhs: Dec
    var rhs: Dec
    var res: Dec

    while (err == SHEET_ERR_NONE) {
        val op: ubyte = bcReadByte(pc)
        if (op == OP_END) {
            break
        } else if (op == OP_PUSH_NUM) {
            val b0: ubyte = bcReadByte(pc)
            val b1: ubyte = bcReadByte(pc)
            val b2: ubyte = bcReadByte(pc)
            val b3: ubyte = bcReadByte(pc)
            val expB: byte = bcReadByte(pc).toByte()
            val negB: ubyte = bcReadByte(pc)
            res.mantissa = udword(uword(b3, b2), uword(b1, b0))
            res.exp = expB
            res.neg = negB
            err = stPushDec(res)
        } else if (op == OP_PUSH_CELL) {
            val cr: ubyte = bcReadByte(pc)
            val cc: ubyte = bcReadByte(pc)
            err = sheetEvalCellDepth(cr, cc, res, depth + 1)
            if (err == SHEET_ERR_NONE) err = stPushDec(res)
        } else if (op == OP_PUSH_RANGE) {
            val r0: ubyte = bcReadByte(pc)
            val c0: ubyte = bcReadByte(pc)
            val r1: ubyte = bcReadByte(pc)
            val c1: ubyte = bcReadByte(pc)
            err = stPushRange(r0, c0, r1, c1)
        } else if (op == OP_NEG) {
            err = stPopDec(baseSp, lhs)
            if (err == SHEET_ERR_NONE) {
                decNeg(lhs)
                err = stPushDec(lhs)
            }
        } else if (op == OP_ADD || op == OP_SUB || op == OP_MUL || op == OP_DIV) {
            err = stPopDec(baseSp, rhs)
            if (err == SHEET_ERR_NONE) err = stPopDec(baseSp, lhs)
            if (err == SHEET_ERR_NONE) {
                var dst: ubyte = DEC_OK
                if (op == OP_ADD) dst = decAdd(lhs, rhs, res)
                else if (op == OP_SUB) dst = decSub(lhs, rhs, res)
                else if (op == OP_MUL) dst = decMul(lhs, rhs, res)
                else dst = decDiv(lhs, rhs, res)
                err = decErrToSheetErr(dst)
                if (err == SHEET_ERR_NONE) err = stPushDec(res)
            }
        } else if (op == OP_FUNC) {
            val fnId: ubyte = bcReadByte(pc)
            val argCount: ubyte = bcReadByte(pc)
            err = evalFunc(fnId, argCount, baseSp, depth)
        } else {
            err = SHEET_ERR_SYNTAX
        }
    }

    if (err == SHEET_ERR_NONE) {
        err = stPopDec(baseSp, out)
        if (err == SHEET_ERR_NONE && evalSp != baseSp) {
            err = SHEET_ERR_SYNTAX
        }
    }
    evalSp = baseSp
    if (err != SHEET_ERR_NONE) decZero(out)
    return err
}

private noinline fun sheetEvalCellDepth(row: ubyte, col: ubyte, var out: Dec, depth: ubyte): ubyte {
    if (!sheetInBounds(row, col)) {
        decZero(out)
        return SHEET_ERR_REF
    }
    val flags: ubyte = sheetCellFlags(row, col)
    val kind: ubyte = flags & CELL_KIND_MASK
    if (kind == CELL_EMPTY) {
        decZero(out)
        return SHEET_ERR_NONE
    }
    if (kind == CELL_NUMBER) {
        return sheetGetDec(row, col, out)
    }
    if (kind == CELL_TEXT) {
        decZero(out)
        return SHEET_ERR_VALUE
    }
    if (kind == CELL_ERROR) {
        decZero(out)
        return sheetCellError(row, col)
    }
    if ((flags & CELL_FLAG_VISITING) != 0) {
        decZero(out)
        return SHEET_ERR_CYCLE
    }
    if ((flags & CELL_FLAG_DIRTY) == 0) {
        return sheetGetDec(row, col, out)
    }
    if (depth >= MAX_EVAL_DEPTH) {
        decZero(out)
        return SHEET_ERR_CYCLE
    }
    val bcStart: uword = sheetGetFormulaBcStart(row, col)
    if (bcStart == 0xffff) {
        decZero(out)
        sheetSetFormulaResult(row, col, out, SHEET_ERR_SYNTAX)
        return SHEET_ERR_SYNTAX
    }
    sheetSetVisiting(row, col, true)
    var valOut: Dec
    decZero(valOut)
    val err: ubyte = evalBytecode(bcStart, depth, valOut)
    sheetSetFormulaResult(row, col, valOut, err)
    decCopy(out, valOut)
    return err
}

noinline fun sheetEvalCell(row: ubyte, col: ubyte, var out: Dec): ubyte {
    evalSp = 0
    return sheetEvalCellDepth(row, col, out, 0)
}

noinline fun sheetRecalcAll() {
    if (!sheetHasData) return
    var r: ubyte = 0
    while (r <= sheetMaxRow) {
        sheetRowFetch(r, sheetRowScratch)
        var c: ubyte = 0
        while (c < SHEET_COLS) {
            val f: ubyte = sheetRowCellFlags(sheetRowScratch, c)
            if ((f & CELL_KIND_MASK) == CELL_FORMULA && (f & CELL_FLAG_DIRTY) != 0) {
                var tmp: Dec
                sheetEvalCell(r, c, tmp)
                sheetRowFetch(r, sheetRowScratch)
            }
            c++
        }
        r++
    }
}
