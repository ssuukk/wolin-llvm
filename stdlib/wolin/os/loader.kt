package wolin.os

import c64.reu.*

// Process loader and `.wproc` validation for `wolin.os` Phase 2.
//
// A `.wproc` image is placed in a process REU bank at offset $4000
// (header at $4000, code at $4010). The loader validates the header, seeds
// the process ZP mirror at +$0120, clears `.bss` and the hires color shadow,
// and spawns the entry task with the process bank attached.

@section(".bss") private var osLoadHdr: ubyte[16]
@section(".bss") private var osLoadStage: ubyte[32]
@section(".bss") private var osLoadZero: ubyte = 0
/** Last osLoadProcessFrom* failure: 0 ok, 1 bank, 2 KERNAL, 3 size, 4 header, 5 truncated, 6 spawn. */
@section(".bss") var osLoadLastError: ubyte = 0

// KERNAL LOAD path used by osLoadProcessFromFile.
private fun kSetlfs^0xffba(lfn: ubyte^CPU.A, dev: ubyte^CPU.X, sa: ubyte^CPU.Y)
private fun kSetnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)
private fun kLoad^0xffd5(
    loadFlag: ubyte^CPU.A,
    loadAddr: uword^CPU.XY,
    out endAddr: uword^CPU.XY
): bool

private var osFileCpuPort: ubyte^0x0001
private var osFileSavedP: ubyte^0x02b6

fun osAllocProcBank(): ubyte {
    return osProcAllocBank()
}

fun osFreeProcBank(bank: ubyte): bool {
    return osProcFreeBank(bank)
}

private fun hdrU16(lo: ubyte): uword {
    return uword(osLoadHdr[lo + 1], osLoadHdr[lo])
}

private noinline fun reuXfer(c64Addr: uword, bank: ubyte, offset: uword, length: uword, cmd: ubyte) {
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
    if ((flags & 0xf0) != 0) return false
    if (osLoadHdr[14] != 0 || osLoadHdr[15] != 0) return false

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
    if ((flags & 0x04) != 0 && memEnd < 0xc000) return false
    return true
}

private noinline fun osSeedProcess(
    bank: ubyte,
    loadEnd: uword,
    memEnd: uword,
    zpDataLma: uword,
    zpDataSize: ubyte
) {
    val bankWord: uword = bank.toUword()
    val zpSize: uword = __osProcZpSize()
    // Zero the full process ZP mirror, then copy zpData initializers.
    if (zpSize > 0) {
        reuZeroRange(bank, 0x0120, zpSize)
    }
    var zpOff: ubyte = 0
    while (zpOff < zpDataSize) {
        val rem: ubyte = zpDataSize - zpOff
        val chunk: ubyte = if (rem > 32) 32 else rem
        reuXfer(addrOf(osLoadStage), bank, zpDataLma + zpOff.toUword(), chunk.toUword(), ReuCommand.FETCH)
        reuXfer(addrOf(osLoadStage), bank, 0x0120 + zpOff.toUword(), chunk.toUword(), ReuCommand.STASH)
        zpOff = zpOff + chunk
    }
    // Clear the legacy 1 KiB hires color shadow when it does not overlap process ZP.
    if (zpSize <= 64) {
        reuZeroRange(bank, 0x0160, 1024)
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
    reuXfer(addrOf(osLoadHdr), bank, __osProcWindowBase(), 16, ReuCommand.FETCH)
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

private fun osCopyFileHdr(winBase: uword) {
    var hdrWin: ubyte[16]^winBase
    var i: ubyte = 0
    while (i < 16) {
        osLoadHdr[i] = hdrWin[i]
        i++
    }
}

private fun osFileStashActive(
    activeBank: ubyte,
    activeBase: ubyte,
    activePages: ubyte
) {
    if (activeBank == PROC_RESIDENT) return
    val zpSize: uword = __osProcZpSize()
    if (zpSize > 0) {
        swapOut(
            __osProcZpStart(),
            udword(activeBank.toUword(), 0x0120),
            zpSize
        )
    }
    if (activePages != 0) {
        swapOut(
            uword(activeBase, 0x00),
            udword(activeBank.toUword(), uword(activeBase, 0x00)),
            uword(activePages, 0x00)
        )
    }
}

private fun osFileRestoreActive(
    activeBank: ubyte,
    activeBase: ubyte,
    activePages: ubyte
) {
    if (activeBank == PROC_RESIDENT) return
    val zpSize: uword = __osProcZpSize()
    if (zpSize > 0) {
        swapIn(
            __osProcZpStart(),
            udword(activeBank.toUword(), 0x0120),
            zpSize
        )
    }
    if (activePages != 0) {
        swapIn(
            uword(activeBase, 0x00),
            udword(activeBank.toUword(), uword(activeBase, 0x00)),
            uword(activePages, 0x00)
        )
    }
}

/**
 * Load a PRG-format `.wproc` (`$4000` load address) from [dev] into an
 * already allocated process [bank], validate it, and spawn its entry task.
 *
 * KERNAL LOAD writes the image into the process window (`$4000-$C7FF`).
 * If a process is currently active, its window and ZP are stashed to its
 * own bank first and restored afterward. KERNAL ROM is temporarily mapped
 * with interrupts disabled, so this works in all-RAM IRQ mode too.
 *
 * Returns the new task ID, or `TASK_NONE` leaving the bank owned by the
 * caller.
 */
fun osLoadProcessFromFile(
    bank: ubyte,
    nameAddr: uword,
    nameLen: ubyte,
    prio: ubyte = 2,
    dev: ubyte = 8
): ubyte {
    osLoadLastError = 0
    if (bank < __osProcMinBank().toUbyte()) {
        osLoadLastError = 1
        return TASK_NONE
    }
    osLock()
    val slot: ubyte = osProcFindSlot(bank)
    if (slot == TASK_NONE || osProcThreads[slot] != 0) {
        osLoadLastError = 1
        osUnlock()
        return TASK_NONE
    }
    val winBase: uword = __osProcWindowBase()
    val winEnd: uword = __osProcWindowEnd()
    val activeBank: ubyte = osActiveProcBank
    val activeBase: ubyte = osActiveProcBaseHi
    val activePages: ubyte = osActiveProcPages
    osFileStashActive(activeBank, activeBase, activePages)

    // Expose KERNAL ROM for SETLFS/SETNAM/LOAD, then restore CPU port.
    val oldPort: ubyte = osFileCpuPort
    osFileCpuPort = 0x36
    kSetlfs(1, dev, 0)
    kSetnam(nameLen, nameAddr)
    var fileEnd: uword = 0
    val kernalErr: bool = kLoad(0, winBase, fileEnd)
    osFileCpuPort = oldPort

    if (kernalErr) {
        osLoadLastError = 2
        osFileRestoreActive(activeBank, activeBase, activePages)
        osUnlock()
        return TASK_NONE
    }
    // PRG load with SA=0 lands the image at winBase and returns end+1 in XY.
    if (fileEnd > winEnd) {
        osLoadLastError = 3
        osFileRestoreActive(activeBank, activeBase, activePages)
        osUnlock()
        return TASK_NONE
    }
    osCopyFileHdr(winBase)
    if (!osValidateHeader()) {
        osLoadLastError = 4
        osFileRestoreActive(activeBank, activeBase, activePages)
        osUnlock()
        return TASK_NONE
    }
    val entry: uword = hdrU16(4)
    val loadEnd: uword = hdrU16(6)
    val memEnd: uword = hdrU16(8)
    val zpDataLma: uword = hdrU16(10)
    val zpDataSize: ubyte = osLoadHdr[12]
    if (fileEnd < loadEnd) {
        // Truncated image: reject before touching the target bank.
        osLoadLastError = 5
        osFileRestoreActive(activeBank, activeBase, activePages)
        osUnlock()
        return TASK_NONE
    }

    // Copy the loaded image into the process bank at +winBase.
    swapOut(
        winBase,
        udword(bank.toUword(), winBase),
        loadEnd - winBase
    )
    osSeedProcess(bank, loadEnd, memEnd, zpDataLma, zpDataSize)
    osFileRestoreActive(activeBank, activeBase, activePages)

    val tid: ubyte = osSpawnLoadedProcess(bank, slot, prio, entry, memEnd)
    if (tid == TASK_NONE) osLoadLastError = 6
    osUnlock()
    return tid
}
