package wolin.gui

import c64.reu.*

// REU-backed UTF-8-ready `WFN1` font backend (`REU Bank 0, $8000`).
//
// Keeps a 32-slot direct-mapped glyph cache (352 B in .bss) inside
// `gui_server.wproc`, replacing the 864 B resident `.rodata` font table while
// supporting arbitrary multi-bank BMP Unicode ranges in REU.
//
// WFN1 header at REU Bank 0:$8000 (8 bytes):
//   [0..1] 'W', 'F' (0x57, 0x46)
//   [2]    version = 1
//   [3]    rangeCount (0..8)
//   [4..5] asciiOff (u16 LE, offset from $8000 to 96 x 9-byte ASCII records)
//   [6..7] rangesOff (u16 LE, offset from $8000 to rangeCount x 8-byte RangeEntry)
//
// RangeEntry (8 bytes):
//   [0..1] firstCp (u16 LE)
//   [2..3] count   (u16 LE)
//   [4..5] reuOff  (u16 LE, absolute offset inside reuBank)
//   [6]    reuBank (ubyte)
//   [7]    flags   (ubyte)
//
// Glyph record (9 bytes): [advance: ubyte, row0..row7: ubyte[8]].

const val GUI_FONT_FIRST: ubyte = 0x20
const val GUI_FONT_LAST: ubyte = 0x7f
const val GUI_FONT_COUNT: ubyte = 96
const val GUI_FONT_HEIGHT: ubyte = 8

const val GUI_FONT_REU_BANK: ubyte = 0
const val GUI_FONT_REU_BASE: uword = 0x8000
const val GUI_FONT_CACHE_SLOTS: ubyte = 32
const val GUI_FONT_CACHE_MASK: ubyte = 31
const val GUI_FONT_MAX_RANGES: ubyte = 8

@section(".bss") internal var guiFontReady: bool = false
@section(".bss") internal var guiFontAsciiBase: uword = 0
@section(".bss") internal var guiFontRangeCount: ubyte = 0
// Placed in unused VIC Bank 3 RAM ($C680-$C7FF and $FF40-$FF88) to preserve
// $6000-$BFFF code headroom inside `gui_server.wproc`.
internal var guiFontCacheRows: ubyte[256]^0xc680  // 32 x 8 scanlines ($C680-$C77F)
internal var guiFontCacheCpLo: ubyte[32]^0xc780   // ($C780-$C79F)
internal var guiFontCacheCpHi: ubyte[32]^0xc7a0   // ($C7A0-$C7BF)
internal var guiFontCacheAdv: ubyte[32]^0xc7c0    // ($C7C0-$C7DF)
private var guiFontFetchBuf: ubyte[9]^0xc7e0      // ($C7E0-$C7E8)
internal var guiFontRanges: ubyte[64]^0xff40      // 8 x 8-byte RangeEntry ($FF40-$FF7F)

// Initialize REU WFN1 font header + range directory and clear the 32-glyph cache.
noinline fun guiFontInit() {
    var i: ubyte = 0
    while (i < GUI_FONT_CACHE_SLOTS) {
        guiFontCacheCpLo[i] = 0xff
        guiFontCacheCpHi[i] = 0xff
        guiFontCacheAdv[i] = 5
        i++
    }
    guiFontReady = false
    guiFontRangeCount = 0
    guiFontAsciiBase = GUI_FONT_REU_BASE + 8

    swapIn(addrOf(guiFontFetchBuf), udword(GUI_FONT_REU_BANK.toUword(), GUI_FONT_REU_BASE), 8)
    if (guiFontFetchBuf[0] != 0x57 || guiFontFetchBuf[1] != 0x46 || guiFontFetchBuf[2] != 1) {
        return
    }
    var nRanges: ubyte = guiFontFetchBuf[3]
    if (nRanges > GUI_FONT_MAX_RANGES) nRanges = GUI_FONT_MAX_RANGES
    val asciiOff: uword = uword(guiFontFetchBuf[5], guiFontFetchBuf[4])
    val rangesOff: uword = uword(guiFontFetchBuf[7], guiFontFetchBuf[6])
    guiFontAsciiBase = GUI_FONT_REU_BASE + asciiOff
    guiFontRangeCount = nRanges
    if (nRanges > 0) {
        swapIn(
            addrOf(guiFontRanges),
            udword(GUI_FONT_REU_BANK.toUword(), GUI_FONT_REU_BASE + rangesOff),
            nRanges.toUword() shl 3
        )
    }
    guiFontReady = true
}

// Ensure Unicode BMP codepoint [cp] is resident in the 32-glyph RAM cache and
// return its slot index (0..31). Hits take O(1) with zero REU DMA; misses issue
// a single 9-byte REU FETCH (~9 us).
noinline fun guiFontLoadSlot(cp: uword): ubyte {
    val slot: ubyte = cp.lo & GUI_FONT_CACHE_MASK
    if (guiFontCacheCpLo[slot] == cp.lo && guiFontCacheCpHi[slot] == cp.hi) {
        return slot
    }

    val rowBase: ubyte = slot shl 3
    if (!guiFontReady) {
        guiFontCacheCpLo[slot] = cp.lo
        guiFontCacheCpHi[slot] = cp.hi
        guiFontCacheAdv[slot] = 5
        var r: ubyte = 0
        while (r < 7) {
            guiFontCacheRows[rowBase + r] = if (r == 0 || r == 6) 0xf0 else 0x90
            r++
        }
        guiFontCacheRows[rowBase + 7] = 0x00
        return slot
    }

    var bank: ubyte = GUI_FONT_REU_BANK
    var off: uword = 0
    var found: bool = false

    if (cp.hi == 0 && cp.lo >= GUI_FONT_FIRST && cp.lo <= GUI_FONT_LAST) {
        val idx: uword = (cp.lo - GUI_FONT_FIRST).toUword()
        off = guiFontAsciiBase + (idx shl 3) + idx
        found = true
    } else {
        var rIdx: ubyte = 0
        while (rIdx < guiFontRangeCount) {
            val eOff: ubyte = rIdx shl 3
            val firstCp: uword = uword(guiFontRanges[eOff + 1], guiFontRanges[eOff])
            val count: uword = uword(guiFontRanges[eOff + 3], guiFontRanges[eOff + 2])
            if (cp >= firstCp) {
                val delta: uword = cp - firstCp
                if (delta < count) {
                    val baseOff: uword = uword(guiFontRanges[eOff + 5], guiFontRanges[eOff + 4])
                    bank = guiFontRanges[eOff + 6]
                    off = baseOff + (delta shl 3) + delta
                    found = true
                    break
                }
            }
            rIdx++
        }
    }

    if (!found) {
        // Fallback glyph: '?' (0x3F) in ASCII block.
        val qIdx: uword = (0x3f - GUI_FONT_FIRST).toUword()
        bank = GUI_FONT_REU_BANK
        off = guiFontAsciiBase + (qIdx shl 3) + qIdx
    }

    swapIn(addrOf(guiFontFetchBuf), udword(bank.toUword(), off), 9)
    guiFontCacheCpLo[slot] = cp.lo
    guiFontCacheCpHi[slot] = cp.hi
    guiFontCacheAdv[slot] = guiFontFetchBuf[0]
    var r: ubyte = 0
    while (r < 8) {
        guiFontCacheRows[rowBase + r] = guiFontFetchBuf[1 + r]
        r++
    }
    return slot
}

inline fun guiFontSlotAdv(slot: ubyte): ubyte {
    return guiFontCacheAdv[slot]
}

inline fun guiFontSlotRow(slot: ubyte, row: ubyte): ubyte {
    return guiFontCacheRows[(slot shl 3) + row]
}
