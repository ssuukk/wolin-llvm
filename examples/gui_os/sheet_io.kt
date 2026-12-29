package demo.app_sheet

import wolin.*
import wolin.gui.*

// RFC4180 CSV serializer/parser and IEC/Meatloaf SEQ file I/O for app_sheet.
//
// Pure row helpers (`sheetCsvEncodeRow`, `sheetCsvDecodeRow`, `sheetFindLastUsed`)
// are independent of IEC syscalls so they can be verified directly in VICE.
// `sheetSaveCsv` / `sheetLoadCsv` stream rows through a 256-byte resident line
// buffer using `iec_client.kt` SEQ channel-2 operations (zero heap).

const val CSV_IO_OK: ubyte = 0
const val CSV_IO_ERR_OPEN: ubyte = 1
const val CSV_IO_ERR_RW: ubyte = 2
const val CSV_IO_ERR_STATUS: ubyte = 3
const val CSV_IO_ERR_FULL: ubyte = 4

@section(".bss") private var csvLineBuf: ubyte[uword, 256]
@section(".bss") private var csvFieldBuf: ubyte[128]
@section(".bss") private var csvChunkBuf: ubyte[64]
@section(".bss") var csvLastBytes: uword = 0

// Scan sheet to find actual last non-empty row/col.
// Returns uword(lastCol, lastRow), or 0xffff when the sheet is completely empty.
noinline fun sheetFindLastUsed(): uword {
    if (!sheetHasData) return 0xffff
    var found: bool = false
    var maxR: ubyte = 0
    var maxC: ubyte = 0
    var r: ubyte = 0
    while (r <= sheetMaxRow) {
        sheetRowFetch(r, sheetRowScratch)
        var c: ubyte = 0
        while (c < SHEET_COLS) {
            if (sheetRowCellKind(sheetRowScratch, c) != CELL_EMPTY) {
                found = true
                if (r > maxR) maxR = r
                if (c > maxC) maxC = c
            }
            c++
        }
        r++
    }
    if (!found) return 0xffff
    return uword(maxC, maxR)
}

private noinline fun csvNeedsQuote(buf: ubyte[], len: ubyte): bool {
    var i: ubyte = 0
    while (i < len) {
        val c: ubyte = buf[i]
        if (c == a',' || c == a'"' || c == 0x0d || c == 0x0a) return true
        i++
    }
    return false
}

private noinline fun csvPut(var dst: ubyte[], pos: uword, cap: uword, b: ubyte): uword {
    if (pos < cap) {
        dst[pos] = b
        return pos + 1
    }
    return pos
}

private noinline fun csvAppendField(
    var dst: ubyte[],
    start: uword,
    cap: uword,
    src: ubyte[],
    len: ubyte,
    prependEq: bool
): uword {
    var p: uword = start
    val quote: bool = csvNeedsQuote(src, len)
    if (quote) p = csvPut(dst, p, cap, a'"')
    if (prependEq) p = csvPut(dst, p, cap, a'=')
    var i: ubyte = 0
    while (i < len) {
        val c: ubyte = src[i]
        if (quote && c == a'"') {
            p = csvPut(dst, p, cap, a'"')
        }
        p = csvPut(dst, p, cap, c)
        i++
    }
    if (quote) p = csvPut(dst, p, cap, a'"')
    return p
}

// Encode row [row] columns 0..[lastCol] as one CRLF-terminated RFC4180 CSV line
// into `dst[0..cap-1]`. Returns bytes written.
noinline fun sheetCsvEncodeRow(
    row: ubyte,
    lastCol: ubyte,
    var dst: ubyte[],
    cap: uword
): uword {
    if (cap < 2 || row >= SHEET_ROWS) return 0
    sheetRowFetch(row, sheetRowScratch)
    val limit: uword = cap - 2
    var p: uword = 0
    var c: ubyte = 0
    while (c <= lastCol && c < SHEET_COLS) {
        if (c > 0) p = csvPut(dst, p, limit, a',')
        val flags: ubyte = sheetRowCellFlags(sheetRowScratch, c)
        val kind: ubyte = flags & CELL_KIND_MASK
        if (kind == CELL_NUMBER) {
            var d: Dec
            sheetRowCellDec(sheetRowScratch, c, d)
            val n: ubyte = decPlain(d, csvFieldBuf, 24)
            p = csvAppendField(dst, p, limit, csvFieldBuf, n, false)
        } else if (kind == CELL_TEXT) {
            val off: uword = sheetRowCellPayloadOff(sheetRowScratch, c)
            val n: ubyte = sheetGetPayloadAt(off, csvFieldBuf, 127)
            p = csvAppendField(dst, p, limit, csvFieldBuf, n, false)
        } else if (kind == CELL_FORMULA) {
            val off: uword = sheetRowCellPayloadOff(sheetRowScratch, c)
            val n: ubyte = sheetGetPayloadAt(off, csvFieldBuf, 127)
            val needEq: bool = n == 0 || csvFieldBuf[0] != a'='
            p = csvAppendField(dst, p, limit, csvFieldBuf, n, needEq)
        } else if (kind == CELL_ERROR) {
            val errTxt: string = sheetErrorText(sheetRowCellErr(sheetRowScratch, c))
            var ei: ubyte = 0
            while (ei < 12 && errTxt[ei] != 0) {
                csvFieldBuf[ei] = errTxt[ei]
                ei++
            }
            p = csvAppendField(dst, p, limit, csvFieldBuf, ei, false)
        }
        c++
    }
    p = csvPut(dst, p, cap, 0x0d)
    p = csvPut(dst, p, cap, 0x0a)
    return p
}

private noinline fun csvStoreField(row: ubyte, col: ubyte, len: ubyte): ubyte {
    if (col >= SHEET_COLS || len == 0) return SHEET_ERR_NONE
    if (csvFieldBuf[0] == a'=') {
        val ce: ubyte = sheetCompileFormula(csvFieldBuf, len, sheetBcScratch, 127)
        if (ce == SHEET_ERR_NONE) {
            return sheetSetFormulaSource(row, col, csvFieldBuf, len, sheetBcScratch, sheetCompiledLen)
        }
        return sheetSetText(row, col, csvFieldBuf, len)
    }
    var d: Dec
    if (decParse(csvFieldBuf, len, d) == DEC_OK) {
        return sheetSetNumber(row, col, d)
    }
    return sheetSetText(row, col, csvFieldBuf, len)
}

// Parse one CSV line (CR/LF already stripped) into [row] columns 0..25.
// Returns SHEET_ERR_NONE or SHEET_ERR_FULL if the payload pool fills up.
noinline fun sheetCsvDecodeRow(row: ubyte, line: ubyte[], lineLen: uword): ubyte {
    if (row >= SHEET_ROWS || lineLen == 0) return SHEET_ERR_NONE
    var col: ubyte = 0
    var pos: uword = 0
    while (pos <= lineLen) {
        var fLen: ubyte = 0
        if (pos < lineLen && line[pos] == a'"') {
            // Quoted RFC4180 field.
            pos++
            while (pos < lineLen) {
                val ch: ubyte = line[pos]
                pos++
                if (ch == a'"') {
                    if (pos < lineLen && line[pos] == a'"') {
                        if (fLen < 126) {
                            csvFieldBuf[fLen] = a'"'
                            fLen++
                        }
                        pos++
                    } else {
                        break
                    }
                } else if (fLen < 126) {
                    csvFieldBuf[fLen] = ch
                    fLen++
                }
            }
            // Skip any trailing chars until comma.
            while (pos < lineLen && line[pos] != a',') pos++
        } else {
            while (pos < lineLen && line[pos] != a',') {
                if (fLen < 126) {
                    csvFieldBuf[fLen] = line[pos]
                    fLen++
                }
                pos++
            }
        }
        if (col < SHEET_COLS && fLen > 0) {
            val st: ubyte = csvStoreField(row, col, fLen)
            if (st == SHEET_ERR_FULL) return SHEET_ERR_FULL
        }
        col++
        if (pos >= lineLen) break
        pos++ // skip ','
    }
    return SHEET_ERR_NONE
}

// --- IEC / Meatloaf SEQ Save & Load ---

private noinline fun csvStageName(
    var dst: ubyte[],
    nameBuf: ubyte[],
    nameLen: ubyte,
    suffix: string,
    utf8Mode: bool
): ubyte {
    var p: ubyte = 0
    var i: ubyte = 0
    while (i < nameLen && p < 56) {
        val c: ubyte = nameBuf[i]
        dst[p] = if (utf8Mode) c else iecAsciiToPetscii(c)
        p++; i++
    }
    return guiBufAppendStr(dst, p, suffix, 63)
}

noinline fun sheetSaveCsv(
    dev: ubyte,
    nameBuf: ubyte[],
    nameLen: ubyte,
    utf8Mode: bool,
    var statusOut: ubyte[],
    statusCap: ubyte
): ubyte {
    csvLastBytes = 0
    if (nameLen == 0) return CSV_IO_ERR_OPEN

    // Scratch existing file first (safe on 1541 and Meatloaf).
    val pfx: ubyte = guiBufSetStr(csvChunkBuf, a"S:", 63)
    var k: ubyte = 0
    while (k < nameLen && k < 58) {
        val c: ubyte = nameBuf[k]
        csvChunkBuf[pfx + k] = if (utf8Mode) c else iecAsciiToPetscii(c)
        k++
    }
    iecWriteCh15Bytes(dev, csvChunkBuf, pfx + k)
    val (sErr, sLen) = iecReadCh15Status(dev, statusOut, statusCap)

    val openLen: ubyte = csvStageName(csvChunkBuf, nameBuf, nameLen, a",S,W", utf8Mode)
    if (iecStageOpen(dev, 2, csvChunkBuf, openLen) != 0) {
        return CSV_IO_ERR_OPEN
    }

    val bounds: uword = sheetFindLastUsed()
    var writeErr: ubyte = 0
    if (bounds != 0xffff) {
        val lastRow: ubyte = bounds.lo
        val lastCol: ubyte = bounds.hi
        var r: ubyte = 0
        while (r <= lastRow && writeErr == 0) {
            val lineLen: uword = sheetCsvEncodeRow(r, lastCol, csvLineBuf, 256)
            var off: uword = 0
            while (off < lineLen) {
                val rem: uword = lineLen - off
                val n: ubyte = if (rem > 64) 64 else rem.lo
                var j: ubyte = 0
                while (j < n) {
                    csvChunkBuf[j] = csvLineBuf[off + j.toUword()]
                    j++
                }
                writeErr = iecStageWrite(dev, 2, csvChunkBuf, n)
                if (writeErr != 0) break
                csvLastBytes = csvLastBytes + n.toUword()
                off = off + n.toUword()
            }
            r++
        }
    }
    guiIecOpClose(dev, 2)

    val (stErr, stLen) = iecReadCh15Status(dev, statusOut, statusCap)
    if (writeErr != 0) return CSV_IO_ERR_RW
    if (stLen >= 2 && !(statusOut[0] == a'0' && statusOut[1] == a'0')) {
        return CSV_IO_ERR_STATUS
    }
    return CSV_IO_OK
}

noinline fun sheetLoadCsv(
    dev: ubyte,
    nameBuf: ubyte[],
    nameLen: ubyte,
    utf8Mode: bool,
    var statusOut: ubyte[],
    statusCap: ubyte
): ubyte {
    csvLastBytes = 0
    if (nameLen == 0) return CSV_IO_ERR_OPEN

    val openLen: ubyte = csvStageName(csvChunkBuf, nameBuf, nameLen, a",S,R", utf8Mode)
    if (iecStageOpen(dev, 2, csvChunkBuf, openLen) != 0) {
        return CSV_IO_ERR_OPEN
    }

    var cleared: bool = false
    var row: ubyte = 0
    var lineLen: uword = 0
    var prevCr: bool = false
    var fullHit: bool = false
    var err: ubyte = 0

    while (true) {
        val r: uword = iecReadChunk(dev, 2, 64, csvChunkBuf, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi
        err = hi ushr 4
        val eof: bool = (hi & 1) != 0

        if (got > 0) {
            if (!cleared) {
                sheetClear()
                cleared = true
            }
            csvLastBytes = csvLastBytes + got.toUword()
            var i: ubyte = 0
            while (i < got) {
                val ch: ubyte = csvChunkBuf[i]
                i++
                if (ch == 0x0a && prevCr) {
                    prevCr = false
                    continue
                }
                prevCr = false
                if (ch == 0x0d || ch == 0x0a) {
                    if (ch == 0x0d) prevCr = true
                    if (!fullHit && row < SHEET_ROWS) {
                        if (sheetCsvDecodeRow(row, csvLineBuf, lineLen) == SHEET_ERR_FULL) {
                            fullHit = true
                        }
                        row++
                    }
                    lineLen = 0
                } else if (lineLen < 255) {
                    csvLineBuf[lineLen] = ch
                    lineLen++
                }
            }
        }
        if (err != 0 || eof || got == 0 || fullHit) break
    }
    guiIecOpClose(dev, 2)

    if (!cleared) {
        val (stErr, stLen) = iecReadCh15Status(dev, statusOut, statusCap)
        if (stLen >= 2 && !(statusOut[0] == a'0' && statusOut[1] == a'0')) {
            return CSV_IO_ERR_STATUS
        }
        sheetClear()
    } else if (!fullHit && lineLen > 0 && row < SHEET_ROWS) {
        if (sheetCsvDecodeRow(row, csvLineBuf, lineLen) == SHEET_ERR_FULL) {
            fullHit = true
        }
    }

    sheetRecalcAll()
    if (fullHit) return CSV_IO_ERR_FULL
    if (err != 0) return CSV_IO_ERR_RW
    return CSV_IO_OK
}
