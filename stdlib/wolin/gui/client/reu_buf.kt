package wolin.gui

import c64.reu.*

// Lightweight REU buffer library for `--os-gui-proc` GUI apps.
//
// Every GUI `.wproc` process already owns an entire 64 KiB REU bank (`bank >= 6`),
// while its swapped C64 RAM window only uses `+$6000..+$BFFF` (24 KiB) and its
// process ZP mirror only uses `+$0120..+$0199` (122 B). Two large contiguous
// regions inside the process's own REU bank are completely unused:
//   - Region A: +$0200..+$5FFF (24,064 B = 23.5 KiB)
//   - Region B: +$C000..+$FF7F (16,256 B = 15.9 KiB)
// Total: 40,320 B (~39.4 KiB) of private, zero-contention REU RAM per app that
// is automatically reclaimed when the process exits — with 0 bytes of kernel RAM
// and zero impact on context-switch window size (`__proc_mem_end`).
//
// Provides:
//   - `procReuAlloc(bytes)` : bump allocator across Regions A & B (returns offset or 0)
//   - `ReuByteBuf`          : large linear byte buffer (4-slot x 64 B write-back cache,
//                             256 B total C64 .bss) with cached get/set, coherent
//                             bulk DMA readSlice/writeSlice/appendSlice, and 256 B-chunked
//                             insertGap/deleteRange/fillRange.
//   - `ReuSlotTable`        : fixed-stride record table (0 B persistent cache; 1 DMA/slot)
//                             for URL histories, directory entries, undo stacks, etc.
//
// Link order: `stdlib/c64/reu.kt stdlib/wolin/gui/client/reu_buf.kt`

const val PROC_REU_NULL: uword = 0
const val PROC_REU_LO_START: uword = 0x0200
const val PROC_REU_LO_END: uword = 0x6000
const val PROC_REU_HI_START: uword = 0xc000
const val PROC_REU_HI_END: uword = 0xff80

private const val CACHE_SLOTS: ubyte = 4
private const val CACHE_PAGE_BYTES: uword = 64
private const val CACHE_TOTAL_BYTES: uword = 256

// Direct fixed-address OS syscall probes (keeps this library usable in
// standalone non-OS 6502 VICE tests without linking `wolin/os/syscalls.kt`).
private fun procReuSysCurTask^0x090c(): ubyte^CPU.A
private fun procReuSysTaskInfo^0x0954(tid: ubyte^CPU.A): uword^CPU.AX

private var wprocHdr0: ubyte^0x6000
private var wprocHdr1: ubyte^0x6001
private var wprocHdrFlags: ubyte^0x6003
private var wprocHdrExtLo: ubyte^0x600e
private var wprocHdrExtHi: ubyte^0x600f
private var sysVecCurTask: ubyte^0x090c
private var sysVecTaskInfo: ubyte^0x0954
private var procReuIrqMask: bool^CPU.I

// --- Per-process REU arena & 4x64 B write-back page cache (256 B .bss) ---

@section(".bss") var procReuBank: ubyte = 0
@section(".bss") private var arenaLoNext: uword = 0
@section(".bss") private var arenaHiNext: uword = 0

@section(".bss") private var cacheData: ubyte[uword, 256]
@section(".bss") private var cacheTag: uword[4]
@section(".bss") private var cacheDirty: bool[4]
@section(".bss") private var cacheVictim: ubyte = 0
@section(".bss") private var fillScratch: ubyte = 0

// Compact single-bank DMA helper (avoids 32-bit udword register marshalling!).
private noinline fun bankDma(c64Addr: uword, reuOff: uword, len: uword, cmd: ubyte) {
    if (len == 0) return
    val savedI: bool = procReuIrqMask
    procReuIrqMask = true
    defer { procReuIrqMask = savedI }
    asm("")
    reuAddressControl = ReuAddressControl.COUNT_BOTH
    reuC64Base = c64Addr
    reuBaseLow = reuOff.lo
    reuBaseHigh = reuOff.hi
    reuBaseBank = procReuBank
    reuTransferLength = len
    reuCommand = cmd
    asm("")
}

private noinline fun clearCacheMeta() {
    var i: ubyte = 0
    while (i < CACHE_SLOTS) {
        cacheTag[i] = 0
        cacheDirty[i] = false
        i++
    }
    cacheVictim = 0
}

// Start of free Region B ($C000..$FF7F) after any static .reu_rodata / code
// overlays advertised by the .wproc header (flags bit 4 + $600E..$600F).
private fun procReuHiBase(): uword {
    if (wprocHdr0 == 0x57 && wprocHdr1 == 0x50 && (wprocHdrFlags & 0x10) != 0) {
        val ext: uword = uword(wprocHdrExtHi, wprocHdrExtLo)
        if (ext <= PROC_REU_HI_END - PROC_REU_HI_START) {
            return PROC_REU_HI_START + ext
        }
    }
    return PROC_REU_HI_START
}

// Explicitly bind the library to a specific REU [bank] and reset the arena
// (useful in standalone non-OS VICE unit tests).
noinline fun procReuInitBank(bank: ubyte) {
    procReuBank = bank
    arenaLoNext = PROC_REU_LO_START
    arenaHiNext = procReuHiBase()
    clearCacheMeta()
}

// Auto-initialize on first use: detects the calling `.wproc`'s own REU bank
// via `sysGuiTaskInfo(sysCurrentTask()).hi`, or falls back to Bank 2 in
// standalone non-OS test builds.
noinline fun procReuEnsureInit() {
    if (procReuBank != 0) return
    var bank: ubyte = 2
    if (wprocHdr0 == 0x57 && wprocHdr1 == 0x50 &&
        sysVecCurTask == 0x4c && sysVecTaskInfo == 0x4c
    ) {
        val b: ubyte = procReuSysTaskInfo(procReuSysCurTask()).hi
        if (b >= 5) bank = b
    }
    procReuInitBank(bank)
}

noinline fun procReuResetArena() {
    procReuEnsureInit()
    arenaLoNext = PROC_REU_LO_START
    arenaHiNext = procReuHiBase()
    clearCacheMeta()
}

// Allocate [bytes] contiguous bytes inside the process's private REU bank.
// Returns the 16-bit offset within `procReuBank`, or `PROC_REU_NULL` (0) if full.
noinline fun procReuAlloc(bytes: uword): uword {
    procReuEnsureInit()
    if (bytes == 0) return PROC_REU_NULL
    if (bytes <= PROC_REU_LO_END - arenaLoNext) {
        val off: uword = arenaLoNext
        arenaLoNext = arenaLoNext + bytes
        return off
    }
    if (bytes <= PROC_REU_HI_END - arenaHiNext) {
        val off: uword = arenaHiNext
        arenaHiNext = arenaHiNext + bytes
        return off
    }
    return PROC_REU_NULL
}

noinline fun procReuFreeBytes(): uword {
    procReuEnsureInit()
    return (PROC_REU_LO_END - arenaLoNext) + (PROC_REU_HI_END - arenaHiNext)
}

// --- Coherent 4 x 64 B write-back cache ---

private inline fun cacheSlotPtr(slot: ubyte): uword {
    return addrOf(cacheData) + (slot.toUword() shl 6)
}

noinline fun procReuFlushAll() {
    if (procReuBank == 0) return
    var i: ubyte = 0
    while (i < CACHE_SLOTS) {
        if (cacheTag[i] != 0 && cacheDirty[i]) {
            bankDma(cacheSlotPtr(i), cacheTag[i], CACHE_PAGE_BYTES, ReuCommand.STASH)
            cacheDirty[i] = false
        }
        i++
    }
}

private noinline fun flushAndClearCache() {
    procReuFlushAll()
    clearCacheMeta()
}

private noinline fun loadPageSlot(reuAddr: uword): ubyte {
    procReuEnsureInit()
    val page: uword = reuAddr & 0xffc0
    var i: ubyte = 0
    while (i < CACHE_SLOTS) {
        if (cacheTag[i] == page) return i
        i++
    }

    val victim: ubyte = cacheVictim
    cacheVictim = (victim + 1) & 3
    val slotAddr: uword = cacheSlotPtr(victim)
    if (cacheTag[victim] != 0 && cacheDirty[victim]) {
        bankDma(slotAddr, cacheTag[victim], CACHE_PAGE_BYTES, ReuCommand.STASH)
    }
    bankDma(slotAddr, page, CACHE_PAGE_BYTES, ReuCommand.FETCH)
    cacheTag[victim] = page
    cacheDirty[victim] = false
    return victim
}

// --- Low-level coherent byte & bulk DMA operations ---

noinline fun procReuGetByte(off: uword): ubyte {
    val slot: ubyte = loadPageSlot(off)
    return cacheData[(slot.toUword() shl 6) + (off & 0x003f)]
}

noinline fun procReuSetByte(off: uword, value: ubyte) {
    val slot: ubyte = loadPageSlot(off)
    cacheData[(slot.toUword() shl 6) + (off & 0x003f)] = value
    cacheDirty[slot] = true
}

noinline fun procReuRead(off: uword, dstAddr: uword, len: uword) {
    if (len == 0) return
    procReuEnsureInit()
    procReuFlushAll()
    bankDma(dstAddr, off, len, ReuCommand.FETCH)
}

noinline fun procReuWrite(off: uword, srcAddr: uword, len: uword) {
    if (len == 0) return
    procReuEnsureInit()
    flushAndClearCache()
    bankDma(srcAddr, off, len, ReuCommand.STASH)
}

// Fill [len] bytes at [off] in `procReuBank` with [value] in a single REU DMA.
noinline fun procReuFill(off: uword, len: uword, value: ubyte) {
    if (len == 0) return
    procReuEnsureInit()
    flushAndClearCache()
    fillScratch = value
    val savedI: bool = procReuIrqMask
    procReuIrqMask = true
    defer { procReuIrqMask = savedI }
    asm("")
    reuAddressControl = ReuAddressControl.FIX_C64
    reuC64Base = addrOf(fillScratch)
    reuBaseLow = off.lo
    reuBaseHigh = off.hi
    reuBaseBank = procReuBank
    reuTransferLength = len
    reuCommand = ReuCommand.STASH
    reuAddressControl = ReuAddressControl.COUNT_BOTH
    asm("")
}

// Overlap-safe REU-to-REU copy inside `procReuBank` using the 256 B cache RAM
// as a bounce buffer (flushes & clears cache tags first).
noinline fun procReuMove(dstOff: uword, srcOff: uword, len: uword) {
    if (len == 0 || dstOff == srcOff) return
    procReuEnsureInit()
    flushAndClearCache()
    val tmpAddr: uword = addrOf(cacheData)
    if (dstOff < srcOff) {
        var done: uword = 0
        while (done < len) {
            val rem: uword = len - done
            val chunk: uword = if (rem > CACHE_TOTAL_BYTES) CACHE_TOTAL_BYTES else rem
            bankDma(tmpAddr, srcOff + done, chunk, ReuCommand.FETCH)
            bankDma(tmpAddr, dstOff + done, chunk, ReuCommand.STASH)
            done = done + chunk
        }
    } else {
        var rem: uword = len
        while (rem > 0) {
            val chunk: uword = if (rem > CACHE_TOTAL_BYTES) CACHE_TOTAL_BYTES else rem
            rem = rem - chunk
            bankDma(tmpAddr, srcOff + rem, chunk, ReuCommand.FETCH)
            bankDma(tmpAddr, dstOff + rem, chunk, ReuCommand.STASH)
        }
    }
}

// --- High-level ReuByteBuf (large linear byte buffer backed by process REU) ---

struct ReuByteBuf {
    var base: uword = 0
    var cap: uword = 0
    var len: uword = 0
}

impl ReuByteBuf {
    // Idempotent allocation: allocates [capacity] bytes from the process REU
    // arena on first call; subsequent calls simply reset `len = 0` without leaking.
    noinline fun ensureAlloc(capacity: uword): bool {
        if (this.base != 0 && this.cap >= capacity) {
            this.len = 0
            return true
        }
        val off: uword = procReuAlloc(capacity)
        if (off == PROC_REU_NULL) return false
        this.base = off
        this.cap = capacity
        this.len = 0
        return true
    }

    fun clear() {
        this.len = 0
    }

    noinline fun get(idx: uword): ubyte {
        return procReuGetByte(this.base + idx)
    }

    noinline fun set(idx: uword, value: ubyte) {
        procReuSetByte(this.base + idx, value)
    }

    noinline fun append(value: ubyte): bool {
        if (this.len >= this.cap) return false
        procReuSetByte(this.base + this.len, value)
        this.len++
        return true
    }

    noinline fun readSlice(off: uword, var dst: ubyte[], count: ubyte): ubyte {
        if (count == 0 || off >= this.len) return 0
        val avail: uword = this.len - off
        val n: ubyte = if (count.toUword() < avail) count else avail.toUbyte()
        if (n > 0) {
            procReuRead(this.base + off, addrOf(dst), n.toUword())
        }
        return n
    }

    noinline fun writeSlice(off: uword, src: ubyte[], count: ubyte): ubyte {
        if (count == 0 || off >= this.cap) return 0
        val avail: uword = this.cap - off
        val n: ubyte = if (count.toUword() < avail) count else avail.toUbyte()
        if (n > 0) {
            procReuWrite(this.base + off, addrOf(src), n.toUword())
        }
        return n
    }

    noinline fun appendSlice(src: ubyte[], count: ubyte): ubyte {
        val n: ubyte = this.writeSlice(this.len, src, count)
        this.len = this.len + n.toUword()
        return n
    }

    noinline fun insertGap(pos: uword, count: uword): bool {
        if (count == 0) return true
        if (pos > this.len || this.len + count > this.cap) return false
        val tail: uword = this.len - pos
        if (tail > 0) {
            procReuMove(this.base + pos + count, this.base + pos, tail)
        }
        this.len = this.len + count
        return true
    }

    noinline fun deleteRange(start: uword, end: uword) {
        if (start >= end || end > this.len) return
        val tail: uword = this.len - end
        if (tail > 0) {
            procReuMove(this.base + start, this.base + end, tail)
        }
        this.len = this.len - (end - start)
    }

    noinline fun fillRange(off: uword, count: uword, value: ubyte) {
        procReuFill(this.base + off, count, value)
    }
}

// --- High-level ReuSlotTable (fixed-stride record store in process REU) ---

struct ReuSlotTable {
    var base: uword = 0
    var stride: ubyte = 0
    var maxSlots: ubyte = 0
}

private noinline fun mulU8ToU16(a: ubyte, b: ubyte): uword {
    var acc: uword = 0
    val step: uword = b.toUword()
    var i: ubyte = a
    while (i > 0) {
        acc = acc + step
        i--
    }
    return acc
}

impl ReuSlotTable {
    noinline fun ensureAlloc(slotCount: ubyte, slotStride: ubyte): bool {
        if (this.base != 0 && this.maxSlots >= slotCount && this.stride == slotStride) {
            return true
        }
        val total: uword = mulU8ToU16(slotCount, slotStride)
        val off: uword = procReuAlloc(total)
        if (off == PROC_REU_NULL) return false
        this.base = off
        this.stride = slotStride
        this.maxSlots = slotCount
        return true
    }

    noinline fun slotOffset(idx: ubyte): uword {
        return this.base + mulU8ToU16(idx, this.stride)
    }

    noinline fun readSlot(idx: ubyte, var dst: ubyte[], count: ubyte): ubyte {
        if (idx >= this.maxSlots || count == 0) return 0
        val n: ubyte = if (count <= this.stride) count else this.stride
        procReuRead(this.slotOffset(idx), addrOf(dst), n.toUword())
        return n
    }

    noinline fun writeSlot(idx: ubyte, src: ubyte[], count: ubyte): ubyte {
        if (idx >= this.maxSlots || count == 0) return 0
        val n: ubyte = if (count <= this.stride) count else this.stride
        procReuWrite(this.slotOffset(idx), addrOf(src), n.toUword())
        return n
    }
}
