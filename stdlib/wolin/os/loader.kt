package wolin.os

import c64.reu.*

// Process loader and `.wproc` validation for Wolin GUI OS (`--os-gui-kernel` / `--os-gui-proc`).
//
// A `.wproc` image is placed in a process REU bank at offset `$6000`
// (header at `$6000`, code at `$6010`). The loader validates the header, seeds
// the 122-byte process ZP mirror at `+$0120`, clears `.bss`, and spawns the
// entry task with the process bank attached.

@section(".bss") private var osLoadHdr: ubyte[16]
@section(".bss") private var osLoadStage: ubyte[32]
@section(".bss") private var osLoadZero: ubyte = 0
/** Last osLoadProcessFrom* failure: 0 ok, 1 bank, 2 io, 3 size, 4 header, 5 truncated, 6 spawn. */
@section(".bss") var osLoadLastError: ubyte = 0

fun osAllocProcBank(): ubyte {
    return osProcAllocBank()
}

fun osFreeProcBank(bank: ubyte): bool {
    return osProcFreeBank(bank)
}

private fun hdrU16(lo: ubyte): uword {
    return uword(osLoadHdr[lo + 1], osLoadHdr[lo])
}

noinline fun osReuXfer(c64Addr: uword, bank: ubyte, offset: uword, length: uword, cmd: ubyte) {
    if (length == 0) return
    asm("")
    reuAddressControl = 0x3f
    reuC64Base = c64Addr
    reuBaseLow = offset.lo
    reuBaseHigh = offset.hi
    reuBaseBank = bank
    reuTransferLength = length
    reuCommand = cmd
    asm("")
}

private noinline fun reuZeroRange(bank: ubyte, offset: uword, length: uword) {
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

private noinline fun osValidateHeader(): bool {
    if (osLoadHdr[0] != 0x57 || osLoadHdr[1] != 0x50) return false
    if (osLoadHdr[2] != 1) return false
    val flags: ubyte = osLoadHdr[3]
    if ((flags & 0xe0) != 0) return false
    val extSize: uword = hdrU16(14)
    if ((flags & 0x10) == 0) {
        if (extSize != 0) return false
    } else if (extSize > 0x3f80) {
        return false
    }

    val winBase: uword = __osProcWindowBase()
    val winEnd: uword = __osProcWindowEnd()
    val codeBase: uword = winBase + 0x0010
    val maxZp: uword = __osProcZpSize()

    val entry: uword = hdrU16(4)
    val loadEnd: uword = hdrU16(6)
    val memEnd: uword = hdrU16(8)
    val zpDataLma: uword = hdrU16(10)
    val zpDataSize: ubyte = osLoadHdr[12]
    val zpBssSize: ubyte = osLoadHdr[13]

    if (loadEnd < codeBase) return false
    if (loadEnd > memEnd) return false
    if (memEnd > winEnd) return false
    if (entry < codeBase || entry >= memEnd) return false

    val zpTotal: uword = zpDataSize.toUword() + zpBssSize.toUword()
    if (zpTotal > maxZp) return false
    if (zpDataSize > 0) {
        if (zpDataLma < codeBase) return false
        if (zpDataLma + zpDataSize.toUword() > loadEnd) return false
    }
    return true
}

private noinline fun osSeedProcess(
    bank: ubyte,
    loadEnd: uword,
    memEnd: uword,
    zpDataLma: uword,
    zpDataSize: ubyte
) {
    val zpSize: uword = __osProcZpSize()
    // Zero the full process ZP mirror, then copy zpData initializers.
    if (zpSize > 0) {
        reuZeroRange(bank, 0x0120, zpSize)
    }
    var zpOff: ubyte = 0
    while (zpOff < zpDataSize) {
        val rem: ubyte = zpDataSize - zpOff
        val chunk: ubyte = if (rem > 32) 32 else rem
        osReuXfer(addrOf(osLoadStage), bank, zpDataLma + zpOff.toUword(), chunk.toUword(), ReuCommand.FETCH)
        osReuXfer(addrOf(osLoadStage), bank, 0x0120 + zpOff.toUword(), chunk.toUword(), ReuCommand.STASH)
        zpOff = zpOff + chunk
    }
    // Clear window .bss/.noinit between loadEnd and memEnd.
    if (memEnd > loadEnd) {
        reuZeroRange(bank, loadEnd, memEnd - loadEnd)
    }
}

private fun osSpawnLoadedProcess(
    bank: ubyte,
    slot: ubyte,
    prio: ubyte,
    entryAddr: uword,
    memEnd: uword
): ubyte {
    val winBase: uword = __osProcWindowBase()
    val pagesWord: uword = ((memEnd - winBase) + 0xff) shr 8
    val pages: ubyte = pagesWord.toUbyte()
    val tid: ubyte = osSpawn(entryAddr, 0, prio)
    if (tid == TASK_NONE) {
        return TASK_NONE
    }
    osTcbProcBank[tid] = bank
    osTcbProcBaseHi[tid] = winBase.hi
    osTcbProcPages[tid] = pages
    osProcThreads[slot] = 1
    return tid
}

fun osLoadProcessFromReu(bank: ubyte, prio: ubyte): ubyte {
    osLoadLastError = 0
    if (bank < __osProcMinBank().toUbyte()) {
        osLoadLastError = 1
        return TASK_NONE
    }
    osLock()
    var slot: ubyte = osProcFindSlot(bank)
    var claimedSlot: bool = false
    if (slot == TASK_NONE) {
        slot = osProcClaimBank(bank)
        claimedSlot = (slot != TASK_NONE)
    }
    if (slot == TASK_NONE || osProcThreads[slot] != 0) {
        osLoadLastError = 1
        osUnlock()
        return TASK_NONE
    }
    osReuXfer(addrOf(osLoadHdr), bank, __osProcWindowBase(), 16, ReuCommand.FETCH)
    if (!osValidateHeader()) {
        if (claimedSlot) osProcBanks[slot] = 0
        osLoadLastError = 4
        osUnlock()
        return TASK_NONE
    }
    val entry: uword = hdrU16(4)
    val loadEnd: uword = hdrU16(6)
    val memEnd: uword = hdrU16(8)
    val zpDataLma: uword = hdrU16(10)
    val zpDataSize: ubyte = osLoadHdr[12]

    osSeedProcess(bank, loadEnd, memEnd, zpDataLma, zpDataSize)

    val tid: ubyte = osSpawnLoadedProcess(bank, slot, prio, entry, memEnd)
    if (tid == TASK_NONE) {
        if (claimedSlot) osProcBanks[slot] = 0
        osLoadLastError = 6
    }
    osUnlock()
    return tid
}

// Probe the 8 x 8 KiB shared library slots (0..7) in REU [bank] for valid
// `WL1` headers (`'W','L', version=1, slot==i, pages in 1..32`) and enable
// demand-paged `.wlib` execution in `$A000-$BFFF`. Returns count of found libs.
noinline fun osLibInit(bank: ubyte): ubyte {
    osLock()
    osActiveLib = OS_LIB_NONE
    osLibBank = bank
    var found: ubyte = 0
    var slot: ubyte = 0
    while (slot < OS_MAX_LIBS) {
        val off: uword = uword(slot shl 5, 0)
        osReuXfer(addrOf(osLoadHdr), bank, off, 8, ReuCommand.FETCH)
        val pages: ubyte = osLoadHdr[6]
        if (osLoadHdr[0] == 0x57 && osLoadHdr[1] == 0x4c &&
            osLoadHdr[2] == 1 && osLoadHdr[3] == slot &&
            pages >= 1 && pages <= 32
        ) {
            osLibPages[slot] = pages
            found++
        } else {
            osLibPages[slot] = 0
        }
        slot++
    }
    osUnlock()
    return found
}
