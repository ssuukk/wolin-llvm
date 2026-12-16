package wolin.os

import c64.reu.*

// Process loader and `.wproc` validation for `wolin.os` Phase 2.
//
// A `.wproc` image is preloaded into a process REU bank at offset $3000
// (header at $3000, code at $3010). The loader validates the header, seeds
// the process ZP mirror at +$0120, clears `.bss` and the hires color shadow,
// and spawns the entry task with the process bank attached.

@section(".bss") private var osLoadHdr: ubyte[16]
@section(".bss") private var osLoadStage: ubyte[64]
@section(".bss") private var osLoadZero: ubyte = 0

fun osAllocProcBank(): ubyte {
    return osProcAllocBank()
}

fun osFreeProcBank(bank: ubyte): bool {
    return osProcFreeBank(bank)
}

private fun hdrU16(lo: ubyte): uword {
    return uword(osLoadHdr[lo + 1], osLoadHdr[lo])
}

private fun reuZeroRange(bank: ubyte, offset: uword, length: uword) {
    if (length == 0) return
    osLoadZero = 0
    asm("")
    reuAddressControl = 0xbf // FIX_C64: one zero source byte, REU address counts
    reuC64Base = addrOf(osLoadZero)
    reuBaseLow = offset.lo
    reuBaseHigh = offset.hi
    reuBaseBank = bank
    reuTransferLength = length
    reuCommand = 0x90 // STASH (C64 RAM -> REU)
    reuAddressControl = 0x3f
    asm("")
}

private fun osValidateHeader(): bool {
    if (osLoadHdr[0] != 0x57 || osLoadHdr[1] != 0x50) return false
    if (osLoadHdr[2] != 1) return false
    val flags: ubyte = osLoadHdr[3]
    if ((flags & 0xf8) != 0) return false
    if (osLoadHdr[14] != 0 || osLoadHdr[15] != 0) return false

    val entry: uword = hdrU16(4)
    val loadEnd: uword = hdrU16(6)
    val memEnd: uword = hdrU16(8)
    val zpDataLma: uword = hdrU16(10)
    val zpDataSize: ubyte = osLoadHdr[12]
    val zpBssSize: ubyte = osLoadHdr[13]

    if (loadEnd < 0x4010) return false
    if (loadEnd > memEnd) return false
    if (memEnd > 0xc800) return false
    if (entry < 0x4010 || entry >= memEnd) return false

    val zpTotal: uword = zpDataSize.toUword() + zpBssSize.toUword()
    if (zpTotal > 64) return false
    if (zpDataSize > 0) {
        if (zpDataLma < 0x4010) return false
        if (zpDataLma + zpDataSize.toUword() > loadEnd) return false
    }
    if ((flags & 0x04) != 0 && memEnd < 0xc000) return false
    return true
}

private fun osSeedProcess(
    bank: ubyte,
    loadEnd: uword,
    memEnd: uword,
    zpDataLma: uword,
    zpDataSize: ubyte
) {
    val bankWord: uword = bank.toUword()
    // Zero the full 64-byte process ZP mirror, then copy zpData initializers.
    reuZeroRange(bank, 0x0120, 64)
    if (zpDataSize > 0) {
        swapIn(
            addrOf(osLoadStage),
            udword(bankWord, zpDataLma),
            zpDataSize.toUword()
        )
        swapOut(
            addrOf(osLoadStage),
            udword(bankWord, 0x0120),
            zpDataSize.toUword()
        )
    }
    // Clear the 1 KiB hires color shadow.
    reuZeroRange(bank, 0x0160, 1024)
    // Clear window .bss/.noinit between loadEnd and memEnd.
    if (memEnd > loadEnd) {
        reuZeroRange(bank, loadEnd, memEnd - loadEnd)
    }
}

fun osLoadProcessFromReu(bank: ubyte, prio: ubyte): ubyte {
    if (bank < 2) return TASK_NONE
    osLock()
    val slot: ubyte = osProcFindSlot(bank)
    if (slot == TASK_NONE || osProcThreads[slot] != 0) {
        osUnlock()
        return TASK_NONE
    }
    val bankWord: uword = bank.toUword()
    swapIn(addrOf(osLoadHdr), udword(bankWord, 0x4000), 16)
    if (!osValidateHeader()) {
        osUnlock()
        return TASK_NONE
    }
    val entry: uword = hdrU16(4)
    val loadEnd: uword = hdrU16(6)
    val memEnd: uword = hdrU16(8)
    val zpDataLma: uword = hdrU16(10)
    val zpDataSize: ubyte = osLoadHdr[12]

    osSeedProcess(bank, loadEnd, memEnd, zpDataLma, zpDataSize)

    val pagesWord: uword = ((memEnd - 0x4000) + 0xff) shr 8
    val pages: ubyte = pagesWord.toUbyte()
    val tid: ubyte = osSpawn(entry, 0, prio)
    if (tid == TASK_NONE) {
        osUnlock()
        return TASK_NONE
    }
    osTcbProcBank[tid] = bank
    osTcbProcBaseHi[tid] = 0x40
    osTcbProcPages[tid] = pages
    osProcThreads[slot] = 1
    osUnlock()
    return tid
}
