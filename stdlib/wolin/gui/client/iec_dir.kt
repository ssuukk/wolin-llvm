package wolin.gui

// Reusable no-KERNAL IEC / Meatloaf directory listing parser & command helpers
// for `--os-gui-proc` apps.
//
// Communicates with the resident microkernel via `sysGuiIec` ($0960) and the
// locked shared `guiSysBatchBuf` ($0300-$063F).
//
// Features:
//   - Streams BASIC V2 binary `"$"` directory listings across arbitrary chunk sizes.
//   - Stores up to 240 directory entries (64 B/entry = 15 KiB) inside the
//     calling process's private REU bank via `ReuSlotTable` (`reu_buf.kt`),
//     keeping `.bss` lean while supporting full 1541 disks (144 files) and large
//     Meatloaf / SD2IEC directories with long filenames up to 55 bytes.
//   - Skips Meatloaf non-standard `NFO` header lines automatically.
//   - Extracts disk/volume header text and `BLOCKS FREE` footer counts.
//   - Sends CBM DOS / SD2IEC / Meatloaf `CD:<path>` and `CD←` commands via ch 15.
//   - `iecDirLoad(device, maxEntries, includeParent)` lets the file requester
//     reuse the same parser with a smaller REU table and a synthetic `..` row.
//
// Apps with tight resident budgets can compile this file into an overlay with
// `--file-section iec_dir.kt=.ovl6` (app_write does this; see file_req.kt).
// Keep overlay code calls inside the same overlay or go via resident wrappers.

const val IEC_DIR_MAX_ENTRIES: ubyte = 240
const val IEC_ENTRY_STRIDE: ubyte = 64  // 56 B raw name (55+NUL) + len + kind + blocks(2) + type(4)
const val IEC_NAME_MAX: ubyte = 55

// Record layout shared by callers that read `iecDirTable` directly from an
// overlay (the file requester renders rows without crossing overlay windows).
const val IEC_REC_OFF_NAMELEN: ubyte = 56
const val IEC_REC_OFF_KIND: ubyte = 57
const val IEC_REC_OFF_BLK_LO: ubyte = 58
const val IEC_REC_OFF_BLK_HI: ubyte = 59
const val IEC_REC_OFF_TYPE: ubyte = 60
private const val REC_OFF_NAMELEN: ubyte = IEC_REC_OFF_NAMELEN
private const val REC_OFF_KIND: ubyte = IEC_REC_OFF_KIND
private const val REC_OFF_BLK_LO: ubyte = IEC_REC_OFF_BLK_LO
private const val REC_OFF_BLK_HI: ubyte = IEC_REC_OFF_BLK_HI
private const val REC_OFF_TYPE: ubyte = IEC_REC_OFF_TYPE

enum IecEntryKind {
    PARENT = 0,
    VOLUME = 1,
    DIR = 2,     // DIR, D64, D71, D81, DNP, T64, M2I, ZIP, URL, LNK
    PRG = 3,     // PRG (launchable via guiIecOpExec)
    FILE = 4,    // SEQ, USR, REL, TXT, etc.
    REU_APP = 5  // Built-in REU bank app
}

// Default Wolin string literals are automatically PETSCII-encoded by the compiler.
// Note: "$" ($24), "cd:" ($43 $44 $3A), "cd←" ($43 $44 $5F = ASCII "CD_"), and
// a"UTF8:1" ($55 $54 $46 $38 $3A $31) are byte-identical in unshifted PETSCII and ASCII.
private val IEC_CMD_DIR: string = "$"
private val IEC_CMD_CD: string = "cd:"
private val IEC_CMD_CD_PARENT: string = "cd←" // PETSCII $43 $44 $5F / UTF-8 "CD_"
private val IEC_CMD_PROBE_X: string = a"X?"
private val IEC_CMD_UTF8_ON: string = a"UTF8:1"

// --- Directory result tables (REU-backed 240 x 64 B = 15 KiB; tiny .bss) ---

@section(".bss") var iecDirUtf8Mode: bool = false
@section(".bss") var iecUtf8ProbedDev: ubyte = 0
@section(".bss") var iecDirCount: ubyte = 0
@section(".bss") var iecDirTotalSeen: uword = 0
@section(".bss") var iecDirFreeBlocks: uword = 0
@section(".bss") var iecDirHasFreeBlocks: bool = false
@section(".bss") var iecDirHeaderLen: ubyte = 0
@section(".bss") var iecDirHeader: ubyte[56]
@section(".bss") var iecDirTable: ReuSlotTable
@section(".bss") private var iecEntryBuf: ubyte[64]
@section(".bss") private var iecCachedIdx: ubyte = 0
@section(".bss") var iecDirStatusLen: ubyte = 0
@section(".bss") var iecDirStatusBuf: ubyte[64]
@section(".bss") var iecDirLastErr: ubyte = 0

private noinline fun loadEntryCache(idx: ubyte): bool {
    if (idx >= iecDirCount) return false
    if (iecCachedIdx != idx) {
        iecDirTable.readSlot(idx, iecEntryBuf, IEC_ENTRY_STRIDE)
        iecCachedIdx = idx
    }
    return true
}

noinline fun iecEntryNameLen(idx: ubyte): ubyte {
    if (!loadEntryCache(idx)) return 0
    return iecEntryBuf[REC_OFF_NAMELEN]
}

noinline fun iecEntryKind(idx: ubyte): ubyte {
    if (!loadEntryCache(idx)) return IecEntryKind.FILE
    return iecEntryBuf[REC_OFF_KIND]
}

noinline fun iecEntryBlocks(idx: ubyte): uword {
    if (!loadEntryCache(idx)) return 0
    return uword(iecEntryBuf[REC_OFF_BLK_HI], iecEntryBuf[REC_OFF_BLK_LO])
}

noinline fun iecEntryTypeChar(idx: ubyte, pos: ubyte): ubyte {
    if (pos >= 3 || !loadEntryCache(idx)) return 0
    return iecEntryBuf[REC_OFF_TYPE + pos]
}

// --- Streaming BASIC V2 directory parser state ---

private const val PARSE_HDR_LO: ubyte = 0
private const val PARSE_HDR_HI: ubyte = 1
private const val PARSE_NEXT_LO: ubyte = 2
private const val PARSE_NEXT_HI: ubyte = 3
private const val PARSE_BLK_LO: ubyte = 4
private const val PARSE_BLK_HI: ubyte = 5
private const val PARSE_LINE: ubyte = 6
private const val PARSE_DONE: ubyte = 7

@section(".bss") private var pCapacity: ubyte
@section(".bss") private var pState: ubyte = 0
@section(".bss") private var pNextLo: ubyte = 0
@section(".bss") private var pBlkLo: ubyte = 0
@section(".bss") private var pBlocks: uword = 0
@section(".bss") private var pLineIdx: uword = 0
@section(".bss") private var pLineLen: ubyte = 0
@section(".bss") private var pLineBuf: ubyte[128]
@section(".bss") private var pChunkBuf: ubyte[128]

// --- PETSCII <-> ASCII conversion helpers ---

// Convert one PETSCII/UTF-8 file-type byte into uppercase ASCII ('A'..'Z', '0'..'9', etc.).
private fun petsciiTypeToUpper(b: ubyte): ubyte {
    if (!iecDirUtf8Mode && b >= 0xc1 && b <= 0xda) return b - 0x80
    if (b >= 0x61 && b <= 0x7a) return b - 0x20
    return b
}

// Convert entry [idx]'s raw filename into NUL-terminated display UTF-8/ASCII.
// When `iecDirUtf8Mode` is active (Meatloaf UTF8:1), raw UTF-8 bytes are copied
// verbatim for direct WFN1 UTF-8 rendering (preserving Polish/Unicode & case).
// Otherwise (1541 / SD2IEC PETSCII), shifted PETSCII ($C1-$DA) displays as
// uppercase and $41-$5A displays as lowercase if mixed-case or uppercase on 1541.
noinline fun iecEntryNameToAscii(
    idx: ubyte,
    var dst: ubyte[],
    maxDst: ubyte
): ubyte {
    if (!loadEntryCache(idx)) {
        dst[0] = 0
        return 0
    }
    val srcLen: ubyte = iecEntryBuf[REC_OFF_NAMELEN]
    if (iecDirUtf8Mode) {
        var outLen: ubyte = if (srcLen < maxDst) srcLen else maxDst
        // Avoid splitting a multi-byte UTF-8 sequence when clamped to maxDst.
        if (outLen < srcLen) {
            while (outLen > 0 && (iecEntryBuf[outLen] & 0xc0) == 0x80) {
                outLen--
            }
        }
        var k: ubyte = 0
        while (k < outLen) {
            dst[k] = iecEntryBuf[k]
            k++
        }
        dst[outLen] = 0
        return outLen
    }
    var hasShifted: bool = false
    var i: ubyte = 0
    while (i < srcLen) {
        val b: ubyte = iecEntryBuf[i]
        if (b >= 0xc1 && b <= 0xda) {
            hasShifted = true
            break
        }
        i++
    }
    var outLen: ubyte = 0
    i = 0
    while (i < srcLen && outLen < maxDst) {
        val b: ubyte = iecEntryBuf[i]
        var ch: ubyte = a'?'
        if (b >= 0xc1 && b <= 0xda) {
            ch = b - 0x80
        } else if (b >= 0x41 && b <= 0x5a) {
            ch = if (hasShifted) b + 0x20 else b
        } else if (b == 0xa0) {
            ch = 0x20
        } else if (b >= 0x20 && b <= 0x7e) {
            ch = b
        }
        dst[outLen] = ch
        outLen++
        i++
    }
    dst[outLen] = 0
    return outLen
}

// Convert user-typed ASCII into PETSCII matching Wolin's PetsciiConverter
// ('a'..'z' -> $41-$5A, 'A'..'Z' -> $C1-$DA, punctuation/digits unchanged).
fun iecAsciiCharToPetscii(c: ubyte): ubyte {
    if (c >= 0x61 && c <= 0x7a) return c - 0x20
    if (c >= 0x41 && c <= 0x5a) return c + 0x80
    return c
}

// --- Entry classification ---

private fun isType3(t0: ubyte, t1: ubyte, t2: ubyte, a0: ubyte, a1: ubyte, a2: ubyte): bool {
    return t0 == a0 && t1 == a1 && t2 == a2
}

private noinline fun classifyType(tLen: ubyte, t0: ubyte, t1: ubyte, t2: ubyte): ubyte {
    if (tLen == 3) {
        if (isType3(t0, t1, t2, a'P', a'R', a'G')) return IecEntryKind.PRG
        if (isType3(t0, t1, t2, a'D', a'I', a'R')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'D', a'6', a'4')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'D', a'7', a'1')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'D', a'8', a'1')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'D', a'N', a'P')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'T', a'6', a'4')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'M', a'2', a'I')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'Z', a'I', a'P')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'U', a'R', a'L')) return IecEntryKind.DIR
        if (isType3(t0, t1, t2, a'L', a'N', a'K')) return IecEntryKind.DIR
    }
    return IecEntryKind.FILE
}

// --- Streaming BASIC V2 directory parser ---

noinline fun iecDirParserReset(
    maxEntries: ubyte = IEC_DIR_MAX_ENTRIES,
    includeParent: bool = false
) {
    iecDirTable.ensureAlloc(maxEntries, IEC_ENTRY_STRIDE)
    iecCachedIdx = 0xff
    iecDirCount = 0
    iecDirTotalSeen = 0
    iecDirFreeBlocks = 0
    iecDirHasFreeBlocks = false
    iecDirHeaderLen = 0
    iecDirHeader[0] = 0
    pCapacity = maxEntries
    pState = PARSE_HDR_LO
    pNextLo = 0
    pBlkLo = 0
    pBlocks = 0
    pLineIdx = 0
    pLineLen = 0
    if (includeParent && maxEntries > 0) {
        var z: ubyte = 0
        while (z < IEC_ENTRY_STRIDE) {
            iecEntryBuf[z] = 0
            z++
        }
        iecEntryBuf[0] = a'.'
        iecEntryBuf[1] = a'.'
        iecEntryBuf[REC_OFF_NAMELEN] = 2
        iecEntryBuf[REC_OFF_KIND] = IecEntryKind.PARENT
        iecDirTable.writeSlot(0, iecEntryBuf, IEC_ENTRY_STRIDE)
        iecDirCount = 1
    }
}

private noinline fun parseCompleteLine() {
    val len: ubyte = pLineLen
    val lineIdx: uword = pLineIdx
    pLineIdx++

    // Detect disk/volume header: first line or starts with PETSCII RVS ON ($12).
    var firstNonSpace: ubyte = 0
    while (firstNonSpace < len && (pLineBuf[firstNonSpace] == 0x20 || pLineBuf[firstNonSpace] == 0xa0)) {
        firstNonSpace++
    }
    val isHeader: bool = (lineIdx == 0) || (firstNonSpace < len && pLineBuf[firstNonSpace] == 0x12)

    // Locate opening quote (") and closing quote (").
    var q1: ubyte = 0xff
    var i: ubyte = 0
    while (i < len) {
        if (pLineBuf[i] == 0x22) {
            q1 = i
            break
        }
        i++
    }
    if (q1 == 0xff) {
        // Non-quoted line (e.g. "664 BLOCKS FREE."): record free blocks count.
        if (!isHeader) {
            iecDirFreeBlocks = pBlocks
            iecDirHasFreeBlocks = true
        }
        return
    }
    var q2: ubyte = 0xff
    i = q1 + 1
    while (i < len) {
        if (pLineBuf[i] == 0x22) {
            q2 = i
            break
        }
        i++
    }
    if (q2 == 0xff) return

    var nameLen: ubyte = q2 - q1 - 1
    // Trim trailing shifted-space padding ($A0) sometimes emitted on 1541 disks (never in UTF-8 mode).
    if (!iecDirUtf8Mode) {
        while (nameLen > 0 && pLineBuf[q1 + nameLen] == 0xa0) {
            nameLen--
        }
    }

    if (isHeader) {
        // Trim trailing regular spaces on disk header label.
        while (nameLen > 0 && pLineBuf[q1 + nameLen] == 0x20) {
            nameLen--
        }
        if (nameLen > IEC_NAME_MAX) nameLen = IEC_NAME_MAX
        if (iecDirUtf8Mode) {
            var k: ubyte = 0
            while (k < nameLen) {
                iecDirHeader[k] = pLineBuf[q1 + 1 + k]
                k++
            }
            iecDirHeader[nameLen] = 0
            iecDirHeaderLen = nameLen
            return
        }
        var k: ubyte = 0
        var hasShifted: bool = false
        while (k < nameLen) {
            val b: ubyte = pLineBuf[q1 + 1 + k]
            if (b >= 0xc1 && b <= 0xda) {
                hasShifted = true
                break
            }
            k++
        }
        k = 0
        while (k < nameLen) {
            val b: ubyte = pLineBuf[q1 + 1 + k]
            var ch: ubyte = a'?'
            if (b >= 0xc1 && b <= 0xda) {
                ch = b - 0x80
            } else if (b >= 0x41 && b <= 0x5a) {
                ch = if (hasShifted) b + 0x20 else b
            } else if (b == 0xa0) {
                ch = 0x20
            } else if (b >= 0x20 && b <= 0x7e) {
                ch = b
            }
            iecDirHeader[k] = ch
            k++
        }
        iecDirHeader[nameLen] = 0
        iecDirHeaderLen = nameLen
        return
    }

    // Parse file type following the closing quote: skip spaces, $A0 (PETSCII), and '*' splat.
    var p: ubyte = q2 + 1
    while (p < len) {
        val c: ubyte = pLineBuf[p]
        if (c == 0x20 || (!iecDirUtf8Mode && c == 0xa0) || c == 0x2a) {
            p++
        } else {
            break
        }
    }
    var t0: ubyte = 0
    var t1: ubyte = 0
    var t2: ubyte = 0
    var tLen: ubyte = 0
    while (p < len && tLen < 3) {
        val c: ubyte = pLineBuf[p]
        if (c == 0x20 || c == 0xa0 || c == 0x3c) break
        val up: ubyte = petsciiTypeToUpper(c)
        if (tLen == 0) t0 = up
        else if (tLen == 1) t1 = up
        else t2 = up
        tLen++
        p++
    }

    // Skip Meatloaf informational header entries of type "NFO".
    if (tLen == 3 && isType3(t0, t1, t2, a'N', a'F', a'O')) {
        return
    }
    if (nameLen == 0) return

    iecDirTotalSeen++
    if (iecDirCount >= pCapacity) return

    val idx: ubyte = iecDirCount
    if (nameLen > IEC_NAME_MAX) nameLen = IEC_NAME_MAX
    var k: ubyte = 0
    while (k < nameLen) {
        iecEntryBuf[k] = pLineBuf[q1 + 1 + k]
        k++
    }
    iecEntryBuf[nameLen] = 0
    iecEntryBuf[REC_OFF_NAMELEN] = nameLen
    iecEntryBuf[REC_OFF_KIND] = classifyType(tLen, t0, t1, t2)
    iecEntryBuf[REC_OFF_BLK_LO] = pBlocks.lo
    iecEntryBuf[REC_OFF_BLK_HI] = pBlocks.hi
    iecEntryBuf[REC_OFF_TYPE] = t0
    iecEntryBuf[REC_OFF_TYPE + 1] = t1
    iecEntryBuf[REC_OFF_TYPE + 2] = t2
    iecEntryBuf[REC_OFF_TYPE + 3] = 0
    iecDirTable.writeSlot(idx, iecEntryBuf, IEC_ENTRY_STRIDE)
    iecCachedIdx = idx
    iecDirCount++
}

// Feed raw bytes from a `"$"` directory stream into the parser.
// Returns true while more bytes are expected, or false once the BASIC
// end-of-program ($00 $00 next-link) marker has been reached.
noinline fun iecDirParserFeed(buf: ubyte[], len: ubyte): bool {
    var i: ubyte = 0
    while (i < len && pState != PARSE_DONE) {
        val b: ubyte = buf[i]
        i++
        if (pState == PARSE_HDR_LO) {
            pState = PARSE_HDR_HI
        } else if (pState == PARSE_HDR_HI) {
            pState = PARSE_NEXT_LO
        } else if (pState == PARSE_NEXT_LO) {
            pNextLo = b
            pState = PARSE_NEXT_HI
        } else if (pState == PARSE_NEXT_HI) {
            if (pNextLo == 0 && b == 0) {
                pState = PARSE_DONE
            } else {
                pState = PARSE_BLK_LO
            }
        } else if (pState == PARSE_BLK_LO) {
            pBlkLo = b
            pState = PARSE_BLK_HI
        } else if (pState == PARSE_BLK_HI) {
            pBlocks = uword(b, pBlkLo)
            pLineLen = 0
            pState = PARSE_LINE
        } else if (pState == PARSE_LINE) {
            if (b == 0) {
                parseCompleteLine()
                pState = PARSE_NEXT_LO
            } else if (pLineLen < 127) {
                pLineBuf[pLineLen] = b
                pLineLen++
            }
        }
    }
    return pState != PARSE_DONE
}

// --- IEC bus client operations via sysGuiIec ($0960) ---

// Read channel 15 DOS/Meatloaf status string into `iecDirStatusBuf` (ASCII).
noinline fun iecReadStatus(device: ubyte): ubyte {
    sysGuiBatchLock()
    val r: uword = guiIecOpRead(device, 15, 63)
    val n: ubyte = r.lo
    val err: ubyte = r.hi ushr 4
    var i: ubyte = 0
    while (i < n && i < 63) {
        val b: ubyte = guiSysBatchBuf[i.toUword()]
        if (b == 0x0d || b == 0x0a) break
        var ch: ubyte = a' '
        if (b >= 0xc1 && b <= 0xda) ch = b - 0x80
        else if (b >= 0x20 && b <= 0x7e) ch = b
        iecDirStatusBuf[i] = ch
        i++
    }
    iecDirStatusBuf[i] = 0
    iecDirStatusLen = i
    sysGuiBatchUnlock()
    iecDirLastErr = err
    return err
}

// Send `CD←` (PETSCII $43 $44 $5F) on channel 15 to ascend one directory/image.
noinline fun iecCdParent(device: ubyte): ubyte {
    sysGuiBatchLock()
    var p: ubyte = 0
    while (IEC_CMD_CD_PARENT[p] != 0 && p < 8) {
        guiSysBatchBuf[p.toUword()] = IEC_CMD_CD_PARENT[p]
        p++
    }
    val err: ubyte = guiIecOpWrite(device, 15, p)
    sysGuiBatchUnlock()
    iecDirLastErr = err
    if (err == 0) {
        iecReadStatus(device)
    }
    return err
}

// Send `CD:<rawEntryName>` on channel 15 using the exact PETSCII bytes parsed from `$`.
noinline fun iecCdEntry(device: ubyte, idx: ubyte): ubyte {
    if (!loadEntryCache(idx)) return 1
    val argLen: ubyte = iecEntryBuf[REC_OFF_NAMELEN]
    sysGuiBatchLock()
    var p: ubyte = 0
    while (IEC_CMD_CD[p] != 0 && p < 16) {
        guiSysBatchBuf[p.toUword()] = IEC_CMD_CD[p]
        p++
    }
    var k: ubyte = 0
    while (k < argLen && p < 250) {
        guiSysBatchBuf[p.toUword()] = iecEntryBuf[k]
        p++
        k++
    }
    val err: ubyte = guiIecOpWrite(device, 15, p)
    sysGuiBatchUnlock()
    iecDirLastErr = err
    if (err == 0) {
        iecReadStatus(device)
    }
    return err
}

// Probe/enable Meatloaf native UTF-8 passthrough (`UTF8:1`) once per IEC device.
// IMPORTANT: Always probe `X?` first and only send `UTF8:1` when the drive
// answers `09,...` (SD2IEC/Meatloaf long-version). A real Commodore 1541 treats
// any command starting with `U` via its User jump table (`U4` for `UT`), which
// jumps into uninitialized 1541 RAM and resets the drive!
noinline fun iecEnsureUtf8Probed(device: ubyte) {
    if (iecUtf8ProbedDev == device) return
    iecUtf8ProbedDev = device
    iecDirUtf8Mode = false

    // Step 1: 1541-safe `X?` probe (1541 returns 31,SYNTAX ERROR; Meatloaf returns 09,MEATLOAF...).
    sysGuiBatchLock()
    guiSysBatchBuf[0] = IEC_CMD_PROBE_X[0]
    guiSysBatchBuf[1] = IEC_CMD_PROBE_X[1]
    val xErr: ubyte = guiIecOpWrite(device, 15, 2)
    sysGuiBatchUnlock()
    if (xErr != 0) return
    if (iecReadStatus(device) != 0) return
    if (iecDirStatusLen < 3 || iecDirStatusBuf[0] != a'0' || iecDirStatusBuf[1] != a'9') {
        return
    }

    // Step 2: Drive is SD2IEC/Meatloaf-class (`09,...`); request `UTF8:1`.
    sysGuiBatchLock()
    var p: ubyte = 0
    while (IEC_CMD_UTF8_ON[p] != 0 && p < 8) {
        guiSysBatchBuf[p.toUword()] = IEC_CMD_UTF8_ON[p]
        p++
    }
    val err: ubyte = guiIecOpWrite(device, 15, p)
    sysGuiBatchUnlock()
    if (err != 0) return
    if (iecReadStatus(device) != 0) return
    if (iecDirStatusLen >= 7 && iecDirStatusBuf[0] == a'0' && iecDirStatusBuf[1] == a'0') {
        var i: ubyte = 2
        while (i + 3 < iecDirStatusLen) {
            val c0: ubyte = iecDirStatusBuf[i]
            val c1: ubyte = iecDirStatusBuf[i + 1]
            val c2: ubyte = iecDirStatusBuf[i + 2]
            val c3: ubyte = iecDirStatusBuf[i + 3]
            if ((c0 == a'U' || c0 == a'u') &&
                (c1 == a'T' || c1 == a't') &&
                (c2 == a'F' || c2 == a'f') &&
                c3 == a'8'
            ) {
                iecDirUtf8Mode = true
                return
            }
            i++
        }
    }
}

// Send `CD:<asciiOrUtf8Path>` on channel 15. Sends raw UTF-8 when `iecDirUtf8Mode`
// is active, or converts ASCII to PETSCII for standard 1541/SD2IEC drives.
noinline fun iecCdAsciiPath(device: ubyte, asciiBuf: ubyte[], asciiLen: ubyte): ubyte {
    iecEnsureUtf8Probed(device)
    sysGuiBatchLock()
    var p: ubyte = 0
    while (IEC_CMD_CD[p] != 0 && p < 8) {
        guiSysBatchBuf[p.toUword()] = IEC_CMD_CD[p]
        p++
    }
    var i: ubyte = 0
    while (i < asciiLen && p < 250) {
        val ch: ubyte = asciiBuf[i]
        guiSysBatchBuf[p.toUword()] = if (iecDirUtf8Mode) ch else iecAsciiCharToPetscii(ch)
        p++
        i++
    }
    val err: ubyte = guiIecOpWrite(device, 15, p)
    sysGuiBatchUnlock()
    iecDirLastErr = err
    if (err == 0) {
        iecReadStatus(device)
    }
    return err
}

// Open `"$"` on IEC [device] (channel 0), stream & parse the directory listing,
// and close channel 0. Returns 0 on success or `IecStatus` error code.
noinline fun iecDirLoad(
    device: ubyte,
    maxEntries: ubyte = IEC_DIR_MAX_ENTRIES,
    includeParent: bool = false
): ubyte {
    iecEnsureUtf8Probed(device)
    iecDirParserReset(maxEntries, includeParent)
    sysGuiBatchLock()
    guiSysBatchBuf[0] = IEC_CMD_DIR[0]
    val openErr: ubyte = guiIecOpOpen(device, 0, 1)
    sysGuiBatchUnlock()
    iecDirLastErr = openErr
    if (openErr != 0) {
        return openErr
    }

    var err: ubyte = 0
    while (true) {
        sysGuiBatchLock()
        val r: uword = guiIecOpRead(device, 0, 128)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi
        var i: ubyte = 0
        while (i < got) {
            pChunkBuf[i] = guiSysBatchBuf[i.toUword()]
            i++
        }
        sysGuiBatchUnlock()

        err = hi ushr 4
        val eof: bool = (hi & 1) != 0
        var wantMore: bool = true
        if (got > 0) {
            wantMore = iecDirParserFeed(pChunkBuf, got)
        }
        if (err != 0 || eof || got == 0 || !wantMore) {
            break
        }
    }
    guiIecOpClose(device, 0)
    iecDirLastErr = err
    return err
}

// Load and spawn a standalone `.wproc` app from IEC [device] using entry [idx]'s
// exact raw PETSCII filename. Returns uword(hi=(iecErr<<4)|loadErr, lo=tid).
noinline fun iecExecEntry(device: ubyte, idx: ubyte, prio: ubyte = 2): uword {
    if (!loadEntryCache(idx)) return uword(0x10, 0xff)
    val len: ubyte = iecEntryBuf[REC_OFF_NAMELEN]
    sysGuiBatchLock()
    var k: ubyte = 0
    while (k < len) {
        guiSysBatchBuf[k.toUword()] = iecEntryBuf[k]
        k++
    }
    val res: uword = guiIecOpExec(device, prio, len)
    sysGuiBatchUnlock()
    return res
}
