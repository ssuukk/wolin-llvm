package demo.app_sheet

import wolin.*
import wolin.gui.*

// REU-backed 26x100 spreadsheet storage model.
//
// Memory layout inside the process's private 64 KiB REU bank:
//   - Region A ($0200..$5FFF, 24,064 B): `sheetCellBuf` = 2,600 x 8 B = 20,800 B.
//   - Region B ($C000+ext_len..$FF7F):   `sheetPoolBuf` = up to 14,000 B append-only
//     payload pool for UTF-8 text and formula source + RPN bytecode.
//
// 8-byte Cell Record layout:
//   [0]    kind (bits 0..2) | FLAG_NEG (bit 3) | FLAG_DIRTY (bit 5) |
//          FLAG_VISITING (bit 6) | FLAG_ERROR (bit 7)
//   [1..4] Dec.mantissa little-endian (or [1] = SHEET_ERR_* when FLAG_ERROR set)
//   [5]    Dec.exp (signed byte)
//   [6..7] payloadOff little-endian uword (offset in sheetPoolBuf for TEXT/FORMULA)

const val SHEET_COLS: ubyte = 26
const val SHEET_ROWS: ubyte = 100
const val SHEET_CELLS: uword = 2600
const val SHEET_CELL_BYTES: ubyte = 8
const val SHEET_ROW_BYTES: uword = 208
const val SHEET_CELL_TABLE_BYTES: uword = 20800
const val SHEET_POOL_CAP: uword = 14000

const val CELL_EMPTY: ubyte = 0
const val CELL_NUMBER: ubyte = 1
const val CELL_TEXT: ubyte = 2
const val CELL_FORMULA: ubyte = 3
const val CELL_ERROR: ubyte = 4

const val CELL_KIND_MASK: ubyte = 0x07
const val CELL_FLAG_NEG: ubyte = 0x08
const val CELL_FLAG_DIRTY: ubyte = 0x20
const val CELL_FLAG_VISITING: ubyte = 0x40
const val CELL_FLAG_ERROR: ubyte = 0x80

const val SHEET_ERR_NONE: ubyte = 0
const val SHEET_ERR_SYNTAX: ubyte = 1
const val SHEET_ERR_REF: ubyte = 2
const val SHEET_ERR_DIV0: ubyte = 3
const val SHEET_ERR_CYCLE: ubyte = 4
const val SHEET_ERR_OVERFLOW: ubyte = 5
const val SHEET_ERR_VALUE: ubyte = 6
const val SHEET_ERR_FULL: ubyte = 7

private const val REGION_A_REMAINDER: uword = (PROC_REU_LO_END - PROC_REU_LO_START) - SHEET_CELL_TABLE_BYTES

@section(".bss") var sheetCellBuf: ReuByteBuf
@section(".bss") var sheetPoolBuf: ReuByteBuf
@section(".bss") var sheetMaxRow: ubyte = 0
@section(".bss") var sheetMaxCol: ubyte = 0
@section(".bss") var sheetHasData: bool = false
@section(".bss") var sheetRowScratch: ubyte[208]
@section(".bss") var sheetBcScratch: ubyte[128]
@section(".bss") private var sheetRecTmp: ubyte[8]
@section(".bss") private var sheetLenHdr: ubyte[1]

noinline fun sheetInBounds(row: ubyte, col: ubyte): bool {
    return row < SHEET_ROWS && col < SHEET_COLS
}

// row * 208 = row * (128 + 64 + 16), avoiding 16-bit multiplication.
noinline fun sheetRowOffset(row: ubyte): uword {
    val r: uword = row.toUword()
    return (r shl 7) + (r shl 6) + (r shl 4)
}

noinline fun sheetCellOffset(row: ubyte, col: ubyte): uword {
    return sheetRowOffset(row) + (col.toUword() shl 3)
}

noinline fun sheetInit(): bool {
    if (!sheetCellBuf.ensureAlloc(SHEET_CELL_TABLE_BYTES)) return false
    sheetCellBuf.len = SHEET_CELL_TABLE_BYTES
    if (sheetPoolBuf.base == 0) {
        val totalFree: uword = procReuFreeBytes()
        val hiFree: uword = if (totalFree > REGION_A_REMAINDER) totalFree - REGION_A_REMAINDER else 0
        val bestFree: uword = if (hiFree >= REGION_A_REMAINDER) hiFree else REGION_A_REMAINDER
        var cap: uword = if (bestFree > SHEET_POOL_CAP) SHEET_POOL_CAP else bestFree
        if (cap < 256) return false
        if (!sheetPoolBuf.ensureAlloc(cap)) return false
    }
    sheetClear()
    return true
}

noinline fun sheetClear() {
    if (sheetCellBuf.base != 0) {
        sheetCellBuf.fillRange(0, SHEET_CELL_TABLE_BYTES, 0)
        sheetCellBuf.len = SHEET_CELL_TABLE_BYTES
    }
    sheetPoolBuf.clear()
    sheetMaxRow = 0
    sheetMaxCol = 0
    sheetHasData = false
}

noinline fun sheetPoolUsed(): uword {
    return sheetPoolBuf.len
}

noinline fun sheetPoolCapacity(): uword {
    return sheetPoolBuf.cap
}

private noinline fun sheetTrackBounds(row: ubyte, col: ubyte) {
    if (!sheetHasData) {
        sheetHasData = true
        sheetMaxRow = row
        sheetMaxCol = col
    } else {
        if (row > sheetMaxRow) sheetMaxRow = row
        if (col > sheetMaxCol) sheetMaxCol = col
    }
}

noinline fun sheetRowFetch(row: ubyte, var dst: ubyte[]): bool {
    if (row >= SHEET_ROWS || sheetCellBuf.base == 0) return false
    procReuRead(sheetCellBuf.base + sheetRowOffset(row), addrOf(dst), SHEET_ROW_BYTES)
    return true
}

noinline fun sheetReadRaw(row: ubyte, col: ubyte, var dst: ubyte[]): bool {
    if (!sheetInBounds(row, col) || sheetCellBuf.base == 0) return false
    procReuRead(sheetCellBuf.base + sheetCellOffset(row, col), addrOf(dst), SHEET_CELL_BYTES.toUword())
    return true
}

noinline fun sheetWriteRaw(row: ubyte, col: ubyte, src: ubyte[]): bool {
    if (!sheetInBounds(row, col) || sheetCellBuf.base == 0) return false
    procReuWrite(sheetCellBuf.base + sheetCellOffset(row, col), addrOf(src), SHEET_CELL_BYTES.toUword())
    return true
}

noinline fun sheetUnpackDec(rec: ubyte[], base: ubyte, var out: Dec) {
    val lo: uword = uword(rec[base + 2], rec[base + 1])
    val hi: uword = uword(rec[base + 4], rec[base + 3])
    out.mantissa = udword(hi, lo)
    out.exp = rec[base + 5].toByte()
    out.neg = if ((rec[base] & CELL_FLAG_NEG) != 0) 1 else 0
}

noinline fun sheetPackDec(var rec: ubyte[], d: Dec, baseFlags: ubyte, payloadOff: uword) {
    var f: ubyte = baseFlags & ~CELL_FLAG_NEG
    if (d.neg != 0 && d.mantissa != 0) f = f | CELL_FLAG_NEG
    rec[0] = f
    val lo: uword = d.mantissa.lo
    val hi: uword = d.mantissa.hi
    rec[1] = lo.lo
    rec[2] = lo.hi
    rec[3] = hi.lo
    rec[4] = hi.hi
    rec[5] = d.exp.toUbyte()
    rec[6] = payloadOff.lo
    rec[7] = payloadOff.hi
}

noinline fun sheetRowCellKind(rowBuf: ubyte[], col: ubyte): ubyte {
    if (col >= SHEET_COLS) return CELL_EMPTY
    return rowBuf[col shl 3] & CELL_KIND_MASK
}

noinline fun sheetRowCellFlags(rowBuf: ubyte[], col: ubyte): ubyte {
    if (col >= SHEET_COLS) return 0
    return rowBuf[col shl 3]
}

noinline fun sheetRowCellErr(rowBuf: ubyte[], col: ubyte): ubyte {
    if (col >= SHEET_COLS) return SHEET_ERR_REF
    val base: ubyte = col shl 3
    if ((rowBuf[base] & CELL_FLAG_ERROR) == 0) return SHEET_ERR_NONE
    return rowBuf[base + 1]
}

noinline fun sheetRowCellDec(rowBuf: ubyte[], col: ubyte, var out: Dec) {
    if (col >= SHEET_COLS) {
        decZero(out)
        return
    }
    sheetUnpackDec(rowBuf, col shl 3, out)
}

noinline fun sheetRowCellPayloadOff(rowBuf: ubyte[], col: ubyte): uword {
    if (col >= SHEET_COLS) return 0
    val base: ubyte = col shl 3
    return uword(rowBuf[base + 7], rowBuf[base + 6])
}

noinline fun sheetCellKind(row: ubyte, col: ubyte): ubyte {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return CELL_EMPTY
    return sheetRecTmp[0] & CELL_KIND_MASK
}

noinline fun sheetCellFlags(row: ubyte, col: ubyte): ubyte {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return 0
    return sheetRecTmp[0]
}

noinline fun sheetCellError(row: ubyte, col: ubyte): ubyte {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return SHEET_ERR_REF
    if ((sheetRecTmp[0] & CELL_FLAG_ERROR) == 0) return SHEET_ERR_NONE
    return sheetRecTmp[1]
}

noinline fun sheetGetDec(row: ubyte, col: ubyte, var out: Dec): ubyte {
    if (!sheetReadRaw(row, col, sheetRecTmp)) {
        decZero(out)
        return SHEET_ERR_REF
    }
    val flags: ubyte = sheetRecTmp[0]
    val kind: ubyte = flags & CELL_KIND_MASK
    if ((flags & CELL_FLAG_ERROR) != 0) {
        decZero(out)
        return sheetRecTmp[1]
    }
    if (kind == CELL_EMPTY) {
        decZero(out)
        return SHEET_ERR_NONE
    }
    if (kind == CELL_NUMBER || kind == CELL_FORMULA) {
        sheetUnpackDec(sheetRecTmp, 0, out)
        return SHEET_ERR_NONE
    }
    decZero(out)
    return SHEET_ERR_VALUE
}

private noinline fun sheetZeroRecTmp() {
    var i: ubyte = 0
    while (i < SHEET_CELL_BYTES) {
        sheetRecTmp[i] = 0
        i++
    }
}

noinline fun sheetClearCell(row: ubyte, col: ubyte): ubyte {
    if (!sheetInBounds(row, col)) return SHEET_ERR_REF
    sheetZeroRecTmp()
    sheetWriteRaw(row, col, sheetRecTmp)
    return SHEET_ERR_NONE
}

noinline fun sheetSetNumber(row: ubyte, col: ubyte, value: Dec): ubyte {
    if (!sheetInBounds(row, col)) return SHEET_ERR_REF
    sheetPackDec(sheetRecTmp, value, CELL_NUMBER, 0)
    sheetWriteRaw(row, col, sheetRecTmp)
    sheetTrackBounds(row, col)
    return SHEET_ERR_NONE
}

noinline fun sheetSetError(row: ubyte, col: ubyte, errCode: ubyte): ubyte {
    if (!sheetInBounds(row, col)) return SHEET_ERR_REF
    sheetZeroRecTmp()
    sheetRecTmp[0] = CELL_ERROR | CELL_FLAG_ERROR
    sheetRecTmp[1] = errCode
    sheetWriteRaw(row, col, sheetRecTmp)
    sheetTrackBounds(row, col)
    return SHEET_ERR_NONE
}

noinline fun sheetSetText(row: ubyte, col: ubyte, src: ubyte[], len: ubyte): ubyte {
    if (!sheetInBounds(row, col)) return SHEET_ERR_REF
    var n: ubyte = len
    if (n > 254) n = 254
    val need: uword = 1 + n.toUword()
    if (sheetPoolBuf.len + need > sheetPoolBuf.cap) return SHEET_ERR_FULL
    val off: uword = sheetPoolBuf.len
    sheetLenHdr[0] = n
    sheetPoolBuf.appendSlice(sheetLenHdr, 1)
    if (n > 0) {
        sheetPoolBuf.appendSlice(src, n)
    }
    sheetZeroRecTmp()
    sheetRecTmp[0] = CELL_TEXT
    sheetRecTmp[6] = off.lo
    sheetRecTmp[7] = off.hi
    sheetWriteRaw(row, col, sheetRecTmp)
    sheetTrackBounds(row, col)
    return SHEET_ERR_NONE
}

noinline fun sheetSetFormulaSource(
    row: ubyte,
    col: ubyte,
    src: ubyte[],
    srcLen: ubyte,
    bc: ubyte[],
    bcLen: ubyte
): ubyte {
    if (!sheetInBounds(row, col)) return SHEET_ERR_REF
    var sn: ubyte = srcLen
    if (sn > 127) sn = 127
    var bn: ubyte = bcLen
    if (bn > 127) bn = 127
    val need: uword = 2 + sn.toUword() + bn.toUword()
    if (sheetPoolBuf.len + need > sheetPoolBuf.cap) return SHEET_ERR_FULL
    val off: uword = sheetPoolBuf.len
    sheetLenHdr[0] = sn
    sheetPoolBuf.appendSlice(sheetLenHdr, 1)
    if (sn > 0) {
        sheetPoolBuf.appendSlice(src, sn)
    }
    sheetLenHdr[0] = bn
    sheetPoolBuf.appendSlice(sheetLenHdr, 1)
    if (bn > 0) {
        sheetPoolBuf.appendSlice(bc, bn)
    }
    sheetZeroRecTmp()
    sheetRecTmp[0] = CELL_FORMULA | CELL_FLAG_DIRTY
    sheetRecTmp[6] = off.lo
    sheetRecTmp[7] = off.hi
    sheetWriteRaw(row, col, sheetRecTmp)
    sheetTrackBounds(row, col)
    return SHEET_ERR_NONE
}

noinline fun sheetSetFormulaResult(row: ubyte, col: ubyte, value: Dec, errCode: ubyte): ubyte {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return SHEET_ERR_REF
    val payloadOff: uword = uword(sheetRecTmp[7], sheetRecTmp[6])
    if (errCode != SHEET_ERR_NONE) {
        sheetRecTmp[0] = CELL_FORMULA | CELL_FLAG_ERROR
        sheetRecTmp[1] = errCode
        sheetRecTmp[2] = 0
        sheetRecTmp[3] = 0
        sheetRecTmp[4] = 0
        sheetRecTmp[5] = 0
        sheetRecTmp[6] = payloadOff.lo
        sheetRecTmp[7] = payloadOff.hi
    } else {
        sheetPackDec(sheetRecTmp, value, CELL_FORMULA, payloadOff)
    }
    sheetWriteRaw(row, col, sheetRecTmp)
    return SHEET_ERR_NONE
}

noinline fun sheetSetVisiting(row: ubyte, col: ubyte, visiting: bool) {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return
    if (visiting) {
        sheetRecTmp[0] = sheetRecTmp[0] | CELL_FLAG_VISITING
    } else {
        sheetRecTmp[0] = sheetRecTmp[0] & ~CELL_FLAG_VISITING
    }
    sheetWriteRaw(row, col, sheetRecTmp)
}

noinline fun sheetClearDirty(row: ubyte, col: ubyte) {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return
    sheetRecTmp[0] = sheetRecTmp[0] & ~(CELL_FLAG_DIRTY | CELL_FLAG_VISITING)
    sheetWriteRaw(row, col, sheetRecTmp)
}

noinline fun sheetPayloadLenAt(off: uword): ubyte {
    if (off >= sheetPoolBuf.len) return 0
    procReuRead(sheetPoolBuf.base + off, addrOf(sheetLenHdr), 1)
    return sheetLenHdr[0]
}

noinline fun sheetGetPayloadAt(off: uword, var dst: ubyte[], cap: ubyte): ubyte {
    if (cap == 0) return 0
    if (off >= sheetPoolBuf.len) {
        dst[0] = 0
        return 0
    }
    val rawLen: ubyte = sheetPayloadLenAt(off)
    var n: ubyte = rawLen
    if (n > cap - 1) n = cap - 1
    if (n > 0) {
        procReuRead(sheetPoolBuf.base + off + 1, addrOf(dst), n.toUword())
    }
    dst[n] = 0
    return n
}

noinline fun sheetPayloadLen(row: ubyte, col: ubyte): ubyte {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return 0
    val kind: ubyte = sheetRecTmp[0] & CELL_KIND_MASK
    if (kind != CELL_TEXT && kind != CELL_FORMULA) return 0
    val off: uword = uword(sheetRecTmp[7], sheetRecTmp[6])
    return sheetPayloadLenAt(off)
}

noinline fun sheetGetPayload(row: ubyte, col: ubyte, var dst: ubyte[], cap: ubyte): ubyte {
    if (cap == 0) return 0
    if (!sheetReadRaw(row, col, sheetRecTmp)) {
        dst[0] = 0
        return 0
    }
    val kind: ubyte = sheetRecTmp[0] & CELL_KIND_MASK
    if (kind != CELL_TEXT && kind != CELL_FORMULA) {
        dst[0] = 0
        return 0
    }
    val off: uword = uword(sheetRecTmp[7], sheetRecTmp[6])
    return sheetGetPayloadAt(off, dst, cap)
}

noinline fun sheetGetFormulaBcStart(row: ubyte, col: ubyte): uword {
    if (!sheetReadRaw(row, col, sheetRecTmp)) return 0xffff
    if ((sheetRecTmp[0] & CELL_KIND_MASK) != CELL_FORMULA) return 0xffff
    val off: uword = uword(sheetRecTmp[7], sheetRecTmp[6])
    val srcLen: ubyte = sheetPayloadLenAt(off)
    val bcOff: uword = off + 1 + srcLen.toUword()
    if (bcOff >= sheetPoolBuf.len) return 0xffff
    return bcOff + 1
}

noinline fun sheetGetFormulaBytecode(row: ubyte, col: ubyte, var dst: ubyte[], cap: ubyte): ubyte {
    if (cap == 0) return 0
    if (!sheetReadRaw(row, col, sheetRecTmp)) return 0
    if ((sheetRecTmp[0] & CELL_KIND_MASK) != CELL_FORMULA) return 0
    val off: uword = uword(sheetRecTmp[7], sheetRecTmp[6])
    val srcLen: ubyte = sheetPayloadLenAt(off)
    val bcOff: uword = off + 1 + srcLen.toUword()
    if (bcOff >= sheetPoolBuf.len) return 0
    procReuRead(sheetPoolBuf.base + bcOff, addrOf(sheetLenHdr), 1)
    var bcLen: ubyte = sheetLenHdr[0]
    if (bcLen > cap) bcLen = cap
    if (bcLen > 0) {
        procReuRead(sheetPoolBuf.base + bcOff + 1, addrOf(dst), bcLen.toUword())
    }
    return bcLen
}

noinline fun sheetMarkFormulaDirty() {
    if (!sheetHasData) return
    var r: ubyte = 0
    while (r <= sheetMaxRow) {
        sheetRowFetch(r, sheetRowScratch)
        var changed: bool = false
        var c: ubyte = 0
        while (c < SHEET_COLS) {
            val base: ubyte = c shl 3
            if ((sheetRowScratch[base] & CELL_KIND_MASK) == CELL_FORMULA) {
                sheetRowScratch[base] = (sheetRowScratch[base] | CELL_FLAG_DIRTY) & ~CELL_FLAG_VISITING
                changed = true
            }
            c++
        }
        if (changed) {
            procReuWrite(sheetCellBuf.base + sheetRowOffset(r), addrOf(sheetRowScratch), SHEET_ROW_BYTES)
        }
        r++
    }
}

// --- Display formatting (resident so redraw never switches formula overlay) ---

noinline fun sheetErrorText(errCode: ubyte): string {
    if (errCode == SHEET_ERR_DIV0) return a"#DIV/0"
    if (errCode == SHEET_ERR_CYCLE) return a"#CYCLE"
    if (errCode == SHEET_ERR_REF) return a"#REF"
    if (errCode == SHEET_ERR_VALUE) return a"#VALUE"
    if (errCode == SHEET_ERR_FULL) return a"#FULL"
    if (errCode == SHEET_ERR_OVERFLOW) return a"#OVF"
    return a"#ERR"
}

private noinline fun sheetCopyErrStr(errCode: ubyte, var dst: ubyte[], cap: ubyte): ubyte {
    if (cap == 0) return 0
    val s: string = sheetErrorText(errCode)
    var i: ubyte = 0
    while (i < cap - 1 && s[i] != 0) {
        dst[i] = s[i]
        i++
    }
    dst[i] = 0
    return i
}

// Format a cell already fetched in `rowBuf` (avoids per-cell REU fetch during redraw).
noinline fun sheetFormatRowCell(rowBuf: ubyte[], col: ubyte, var dst: ubyte[], cap: ubyte): ubyte {
    if (cap == 0) return 0
    val flags: ubyte = sheetRowCellFlags(rowBuf, col)
    val kind: ubyte = flags & CELL_KIND_MASK
    if (kind == CELL_EMPTY) {
        dst[0] = 0
        return 0
    }
    if ((flags & CELL_FLAG_ERROR) != 0) {
        return sheetCopyErrStr(sheetRowCellErr(rowBuf, col), dst, cap)
    }
    if (kind == CELL_NUMBER || kind == CELL_FORMULA) {
        var d: Dec
        sheetRowCellDec(rowBuf, col, d)
        return decFormat(d, dst, cap)
    }
    if (kind == CELL_TEXT) {
        val off: uword = sheetRowCellPayloadOff(rowBuf, col)
        return sheetGetPayloadAt(off, dst, cap)
    }
    dst[0] = 0
    return 0
}

noinline fun sheetFormatValue(row: ubyte, col: ubyte, var dst: ubyte[], cap: ubyte): ubyte {
    if (cap == 0) return 0
    if (!sheetInBounds(row, col)) return sheetCopyErrStr(SHEET_ERR_REF, dst, cap)
    val flags: ubyte = sheetCellFlags(row, col)
    val kind: ubyte = flags & CELL_KIND_MASK
    if (kind == CELL_EMPTY) {
        dst[0] = 0
        return 0
    }
    if ((flags & CELL_FLAG_ERROR) != 0) {
        return sheetCopyErrStr(sheetCellError(row, col), dst, cap)
    }
    if (kind == CELL_NUMBER || kind == CELL_FORMULA) {
        var d: Dec
        sheetGetDec(row, col, d)
        return decFormat(d, dst, cap)
    }
    if (kind == CELL_TEXT) {
        return sheetGetPayload(row, col, dst, cap)
    }
    dst[0] = 0
    return 0
}

