package wolin

import c64.reu.*

// 24-bit REU heap allocator and C64 RAM cache manager.
//
// Manages installed REU memory (128 KiB .. 16 MiB) in 256-byte blocks using
// a two-level Block Allocation Map (BAM) stored in REU Bank 0 (starting at
// block 1, leaving block 0 at 0x000000 reserved for `c64.reu.reuScratch`).
//
// C64 RAM holds a 256-byte active BAM page buffer and a 2 KiB cache pool
// (`8 x 256`-byte contiguous slots) supporting both single-slot (1..256 B) and
// multi-slot (257..2048 B) objects and arrays.
//
// Handle layout (`udword`, `REU_NULL = 0`):
//   - low word  (`handle.lo`): REU start block index (1..65535)
//   - high word (`handle.hi`): exact byte size of the allocation (1..65535)
//
// Link order: `stdlib/c64/reu.kt stdlib/wolin/reu_heap.kt`

const val REU_NULL: udword = 0
const val REU_BLOCK_SIZE: uword = 256

internal external fun <T> __reuOwnFromUword(handle: udword): reuOwn T
const val REU_CACHE_SLOTS: ubyte = 8
const val REU_CACHE_BYTES: uword = 2048

internal const val BAM_BIT_MASKS: ubyte[8] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80]

// --- Probed REU geometry & BAM state ---

internal var heapAvailable: bool = false
internal var totalBanksCount: uword = 0
internal var totalBlocksCount: udword = 0
internal var freeBlocksCount: udword = 0
internal var bamPagesCount: ubyte = 0

internal var bamBuf: ubyte[256]
internal var loadedBamPage: ubyte = 0xff
internal var bamDirty: bool = false
// Bit `p` (0..31) is 1 when BAM page `p` has zero free blocks.
internal var bamFullMask: udword = 0

// Probe scratch in C64 RAM (must be addressable by DMA; never stack-only).
volatile var heapProbeWord: uword = 0

// --- C64 cache pool (2048 bytes = 8 contiguous 256-byte slots) ---

internal var reuCache: ubyte[uword, 2048]
internal var slotBlock: uword[8]
internal var slotHead: ubyte[8]
internal var slotSpan: ubyte[8]
internal var slotPinCount: ubyte[8]
internal var slotDirty: bool[8]
internal var slotByteSize: uword[8]
internal var slotStamp: uword[8]
internal var lruClock: uword = 0
private var reuHeapIrqMask: bool^CPU.I

// --- Internal address & block helpers ---

internal inline fun blockToReuAddr(block: uword): udword {
    return udword(0, block) shl 8
}

internal inline fun blocksForBytes(bytes: uword): uword {
    return (bytes - 1).hi.toUword() + 1
}

internal inline fun cacheSlotAddr(slot: ubyte): uword {
    return addrOf(reuCache) + (slot.toUword() shl 8)
}

internal fun flushBamPage() {
    if (bamDirty && loadedBamPage < bamPagesCount) {
        val reuAddr: udword = blockToReuAddr(1.toUword() + loadedBamPage.toUword())
        swapOut(addrOf(bamBuf), reuAddr, 256)
        bamDirty = false
    }
}

internal fun loadBamPage(page: ubyte) {
    if (loadedBamPage == page) {
        return
    }
    flushBamPage()
    val reuAddr: udword = blockToReuAddr(1.toUword() + page.toUword())
    swapIn(addrOf(bamBuf), reuAddr, 256)
    loadedBamPage = page
    bamDirty = false
}

internal fun updateBamPageFullBit(page: ubyte) {
    val pageMask: udword = 1.toUdword() shl page.toUdword()
    for (i: uword in 0 until 256) {
        if (bamBuf[i] != 0xff) {
            bamFullMask = bamFullMask & ~pageMask
            return
        }
    }
    bamFullMask = bamFullMask | pageMask
}

internal fun isBamPageFull(page: ubyte): bool {
    val pageMask: udword = 1.toUdword() shl page.toUdword()
    return (bamFullMask & pageMask) != 0
}

internal fun setBamBlocks(startBlock: uword, count: uword, allocated: bool) {
    var i: uword = 0
    while (i < count) {
        val blk: uword = startBlock + i
        val page: ubyte = (blk shr 11).toUbyte()
        val inPage: uword = blk & 0x07ff
        val byteIdx: ubyte = (inPage shr 3).toUbyte()
        val bitIdx: ubyte = (inPage & 0x0007).toUbyte()
        loadBamPage(page)
        val mask: ubyte = BAM_BIT_MASKS[bitIdx]
        if (allocated) {
            bamBuf[byteIdx] = bamBuf[byteIdx] | mask
        } else {
            bamBuf[byteIdx] = bamBuf[byteIdx] & ~mask
        }
        bamDirty = true

        // Recompute page full bit when leaving this page or finishing the run.
        val nextBlk: uword = blk + 1
        val nextPage: ubyte = (nextBlk shr 11).toUbyte()
        if (i + 1 == count || nextPage != page) {
            updateBamPageFullBit(page)
        }
        i++
    }
    flushBamPage()
}

// --- Initialization & probing ---

fun reuHeapInit(): bool {
    heapAvailable = false
    totalBanksCount = 0
    totalBlocksCount = 0
    freeBlocksCount = 0
    bamPagesCount = 0
    loadedBamPage = 0xff
    bamDirty = false
    bamFullMask = 0
    lruClock = 0

    for (s: ubyte in 0 until REU_CACHE_SLOTS) {
        slotBlock[s] = 0
        slotHead[s] = 0
        slotSpan[s] = 0
        slotPinCount[s] = 0
        slotDirty[s] = false
        slotByteSize[s] = 0
        slotStamp[s] = 0
    }

    // Ensure scratch sits in reserved Block 0 (0x000000).
    reuScratch = 0x000000

    // Two-pattern probe at Bank 0 offset 0 to detect real REU RAM.
    heapProbeWord = 0x5aa5
    swapOut(addrOf(heapProbeWord), 0x000000, 2)
    heapProbeWord = 0x0000
    swapIn(addrOf(heapProbeWord), 0x000000, 2)
    if (heapProbeWord != 0x5aa5) {
        return false
    }
    heapProbeWord = 0xa55a
    swapOut(addrOf(heapProbeWord), 0x000000, 2)
    heapProbeWord = 0x0000
    swapIn(addrOf(heapProbeWord), 0x000000, 2)
    if (heapProbeWord != 0xa55a) {
        return false
    }

    // Probe REU size by detecting address wraparound back into Bank 0.
    heapProbeWord = 0x5a5a
    swapOut(addrOf(heapProbeWord), 0x000000, 2)
    var detectedBanks: uword = 256
    var testBank: uword = 1
    while (testBank < 256) {
        heapProbeWord = 0xa5a5
        swapOut(addrOf(heapProbeWord), udword(testBank, 0), 2)
        heapProbeWord = 0x0000
        swapIn(addrOf(heapProbeWord), 0x000000, 2)
        if (heapProbeWord == 0xa5a5) {
            detectedBanks = testBank
            break
        }
        testBank = testBank shl 1
    }

    totalBanksCount = detectedBanks
    totalBlocksCount = detectedBanks.toUdword() shl 8
    bamPagesCount = (((totalBlocksCount - 1) shr 11).toUbyte()) + 1

    // Initialise every BAM page in REU Bank 0 starting at block 1.
    // Valid blocks per page: 2048 blocks = 256 bytes, except possibly the last page.
    val tailBlocks: uword = (totalBlocksCount & 0x07ff).toUword()
    val lastValidBytes: uword = if (tailBlocks == 0) 256 else (tailBlocks shr 3)

    var p: ubyte = 0
    while (p < bamPagesCount) {
        for (i: uword in 0 until 256) {
            bamBuf[i] = 0
        }
        if (p == bamPagesCount - 1 && lastValidBytes < 256) {
            var b: uword = lastValidBytes
            while (b < 256) {
                bamBuf[b] = 0xff
                b++
            }
        }
        loadedBamPage = p
        bamDirty = true
        updateBamPageFullBit(p)
        flushBamPage()
        p++
    }

    // Reserve Block 0 (reuScratch) and Blocks 1..bamPagesCount (the BAM itself).
    val reserved: uword = 1.toUword() + bamPagesCount.toUword()
    setBamBlocks(0, reserved, true)
    freeBlocksCount = totalBlocksCount - reserved.toUdword()

    // Keep BAM page 0 hot in C64 RAM.
    loadBamPage(0)
    heapAvailable = true
    return true
}

// --- Allocation and deallocation ---

fun reuAlloc(bytes: uword): udword {
    val savedI: bool = reuHeapIrqMask
    reuHeapIrqMask = true
    defer { reuHeapIrqMask = savedI }
    if (!heapAvailable || bytes == 0) {
        return REU_NULL
    }
    val needed: uword = blocksForBytes(bytes)
    if (needed.toUdword() > freeBlocksCount) {
        return REU_NULL
    }

    var runStart: uword = 0
    var runLen: uword = 0
    var page: ubyte = 0
    while (page < bamPagesCount) {
        if (isBamPageFull(page)) {
            runLen = 0
            page++
            continue
        }
        loadBamPage(page)
        var byteIdx: uword = 0
        while (byteIdx < 256) {
            val byteVal: ubyte = bamBuf[byteIdx]
            if (byteVal == 0xff) {
                runLen = 0
                byteIdx++
                continue
            }
            if (byteVal == 0x00 && runLen + 8 <= needed) {
                if (runLen == 0) {
                    runStart = (page.toUword() shl 11) + (byteIdx shl 3)
                }
                runLen += 8
                if (runLen == needed) {
                    setBamBlocks(runStart, needed, true)
                    freeBlocksCount -= needed.toUdword()
                    return udword(bytes, runStart)
                }
                byteIdx++
                continue
            }
            var bit: ubyte = 0
            while (bit < 8) {
                if ((byteVal & BAM_BIT_MASKS[bit]) == 0) {
                    if (runLen == 0) {
                        runStart = (page.toUword() shl 11) + (byteIdx shl 3) + bit.toUword()
                    }
                    runLen++
                    if (runLen == needed) {
                        setBamBlocks(runStart, needed, true)
                        freeBlocksCount -= needed.toUdword()
                        return udword(bytes, runStart)
                    }
                } else {
                    runLen = 0
                }
                bit++
            }
            byteIdx++
        }
        page++
    }
    return REU_NULL
}

internal fun findCacheSlot(startBlock: uword): ubyte {
    for (i: ubyte in 0 until REU_CACHE_SLOTS) {
        if (slotSpan[i] > 0 && slotBlock[i] == startBlock) {
            return i
        }
    }
    return REU_CACHE_SLOTS
}

internal fun evictSlotHead(head: ubyte) {
    val span: ubyte = slotSpan[head]
    if (span == 0) {
        return
    }
    if (slotDirty[head]) {
        swapOut(cacheSlotAddr(head), blockToReuAddr(slotBlock[head]), slotByteSize[head])
    }
    val end: ubyte = head + span
    var m: ubyte = head
    while (m < end) {
        slotBlock[m] = 0
        slotHead[m] = 0
        slotSpan[m] = 0
        slotPinCount[m] = 0
        slotDirty[m] = false
        slotByteSize[m] = 0
        slotStamp[m] = 0
        m++
    }
}

fun reuFree(handle: udword): bool {
    val savedI: bool = reuHeapIrqMask
    reuHeapIrqMask = true
    defer { reuHeapIrqMask = savedI }
    if (!heapAvailable || handle == REU_NULL) {
        return false
    }
    val startBlock: uword = handle.lo
    val byteSize: uword = handle.hi
    if (startBlock == 0 || byteSize == 0) {
        return false
    }
    val needed: uword = blocksForBytes(byteSize)
    if (startBlock.toUdword() + needed.toUdword() > totalBlocksCount) {
        return false
    }

    val cached: ubyte = findCacheSlot(startBlock)
    if (cached < REU_CACHE_SLOTS) {
        if (slotPinCount[cached] > 0) {
            return false
        }
        // Discard without writing dead bytes back to REU.
        slotDirty[cached] = false
        evictSlotHead(cached)
    }

    setBamBlocks(startBlock, needed, false)
    freeBlocksCount += needed.toUdword()
    return true
}

// Reserve a contiguous range of REU 256-byte blocks [startBlock .. startBlock + count - 1]
// in the BAM so `reuAlloc`/`reuNew` never hand them out (e.g. for `wolin.os` task
// context slots at Bank 1 = blocks 256..511). Atomic: returns false without modifying
// the BAM if unavailable, out of bounds, or any block in the range is already allocated.
fun reuReserveBlocks(startBlock: uword, count: uword): bool {
    val savedI: bool = reuHeapIrqMask
    reuHeapIrqMask = true
    defer { reuHeapIrqMask = savedI }
    if (!heapAvailable || count == 0) {
        return false
    }
    if (startBlock.toUdword() + count.toUdword() > totalBlocksCount) {
        return false
    }
    var i: uword = 0
    while (i < count) {
        val blk: uword = startBlock + i
        val page: ubyte = (blk shr 11).toUbyte()
        val inPage: uword = blk & 0x07ff
        val byteIdx: ubyte = (inPage shr 3).toUbyte()
        val bitIdx: ubyte = (inPage & 0x0007).toUbyte()
        loadBamPage(page)
        if ((bamBuf[byteIdx] & BAM_BIT_MASKS[bitIdx]) != 0) {
            return false
        }
        i++
    }
    setBamBlocks(startBlock, count, true)
    freeBlocksCount -= count.toUdword()
    return true
}

// --- Cache pinning, unpinning, and flushing ---

internal fun pinInternal(handle: udword, isWrite: bool): uword {
    val savedI: bool = reuHeapIrqMask
    reuHeapIrqMask = true
    defer { reuHeapIrqMask = savedI }
    if (!heapAvailable || handle == REU_NULL) {
        return 0
    }
    val startBlock: uword = handle.lo
    val byteSize: uword = handle.hi
    if (startBlock == 0 || byteSize == 0 || byteSize > REU_CACHE_BYTES) {
        return 0
    }

    lruClock++
    val existing: ubyte = findCacheSlot(startBlock)
    if (existing < REU_CACHE_SLOTS) {
        if (slotPinCount[existing] == 255) {
            return 0
        }
        slotPinCount[existing]++
        if (isWrite) {
            slotDirty[existing] = true
        }
        slotStamp[existing] = lruClock
        return cacheSlotAddr(existing)
    }

    val neededSlots: ubyte = blocksForBytes(byteSize).toUbyte()
    var bestCand: ubyte = REU_CACHE_SLOTS
    var bestStamp: uword = 0xffff

    var cand: ubyte = 0
    val maxCand: ubyte = REU_CACHE_SLOTS - neededSlots
    while (cand <= maxCand) {
        var pinned: bool = false
        var maxWinStamp: uword = 0
        var j: ubyte = cand
        val end: ubyte = cand + neededSlots
        while (j < end) {
            if (slotBlock[j] != 0) {
                val h: ubyte = slotHead[j]
                if (slotPinCount[h] > 0) {
                    pinned = true
                    break
                }
                if (slotStamp[h] >= maxWinStamp) {
                    maxWinStamp = slotStamp[h]
                }
            }
            j++
        }
        if (!pinned && (bestCand == REU_CACHE_SLOTS || maxWinStamp < bestStamp)) {
            bestCand = cand
            bestStamp = maxWinStamp
        }
        cand++
    }

    if (bestCand == REU_CACHE_SLOTS) {
        return 0
    }

    // Evict any unpinned cached entries overlapping [bestCand .. bestCand + neededSlots - 1].
    var k: ubyte = bestCand
    val winEnd: ubyte = bestCand + neededSlots
    while (k < winEnd) {
        if (slotBlock[k] != 0) {
            evictSlotHead(slotHead[k])
        }
        k++
    }

    val c64Addr: uword = cacheSlotAddr(bestCand)
    swapIn(c64Addr, blockToReuAddr(startBlock), byteSize)

    slotSpan[bestCand] = neededSlots
    slotPinCount[bestCand] = 1
    slotDirty[bestCand] = isWrite
    slotByteSize[bestCand] = byteSize
    slotStamp[bestCand] = lruClock
    var m: ubyte = bestCand
    while (m < winEnd) {
        slotBlock[m] = startBlock
        slotHead[m] = bestCand
        m++
    }
    return c64Addr
}

fun reuPinRead(handle: udword): uword {
    return pinInternal(handle, false)
}

fun reuPinWrite(handle: udword): uword {
    return pinInternal(handle, true)
}

fun reuUnpin(handle: udword) {
    val savedI: bool = reuHeapIrqMask
    reuHeapIrqMask = true
    defer { reuHeapIrqMask = savedI }
    if (handle == REU_NULL) {
        return
    }
    val s: ubyte = findCacheSlot(handle.lo)
    if (s < REU_CACHE_SLOTS && slotPinCount[s] > 0) {
        slotPinCount[s]--
    }
}

fun reuFlush(handle: udword) {
    val savedI: bool = reuHeapIrqMask
    reuHeapIrqMask = true
    defer { reuHeapIrqMask = savedI }
    if (!heapAvailable || handle == REU_NULL) {
        return
    }
    val s: ubyte = findCacheSlot(handle.lo)
    if (s < REU_CACHE_SLOTS && slotDirty[s]) {
        swapOut(cacheSlotAddr(s), blockToReuAddr(slotBlock[s]), slotByteSize[s])
        // A pinned view can still mutate the slot after this flush, so only
        // clear dirty once no view can write it any more.
        if (slotPinCount[s] == 0) {
            slotDirty[s] = false
        }
    }
}

fun reuFlushAll() {
    val savedI: bool = reuHeapIrqMask
    reuHeapIrqMask = true
    defer { reuHeapIrqMask = savedI }
    if (!heapAvailable) {
        return
    }
    for (s: ubyte in 0 until REU_CACHE_SLOTS) {
        if (slotSpan[s] > 0 && slotDirty[s]) {
            swapOut(cacheSlotAddr(s), blockToReuAddr(slotBlock[s]), slotByteSize[s])
            // Same as reuFlush: keep dirty while the entry is pinned.
            if (slotPinCount[s] == 0) {
                slotDirty[s] = false
            }
        }
    }
}

// --- Introspection ---

fun reuHeapAvailable(): bool {
    return heapAvailable
}

fun reuTotalBanks(): uword {
    return totalBanksCount
}

fun reuTotalBlocks(): udword {
    return totalBlocksCount
}

fun reuFreeBlocks(): udword {
    return freeBlocksCount
}

// --- Scoped borrows and ergonomic closure helpers ---

inline fun <T> reuRead(handle: udword, body: (val view: T^) -> unit): bool {
    val addr: uword = reuPinRead(handle)
    if (addr == 0) {
        return false
    }
    defer { reuUnpin(handle) }
    var view: T^addr
    body(view)
    return true
}

inline fun <T> reuWrite(handle: udword, body: (var view: T^) -> unit): bool {
    val addr: uword = reuPinWrite(handle)
    if (addr == 0) {
        return false
    }
    defer { reuUnpin(handle) }
    var view: T^addr
    body(view)
    return true
}

inline fun <T> reuAllocFor(): udword {
    return reuAlloc(sizeOf<T>())
}

inline fun <T> reuAllocInit(body: (var view: T^) -> unit): udword {
    val h: udword = reuAlloc(sizeOf<T>())
    if (h == REU_NULL) {
        return REU_NULL
    }
    if (!reuWrite<T>(h) { v -> body(v) }) {
        reuFree(h)
        return REU_NULL
    }
    return h
}

inline fun <T> reuTryNew(body: (var view: T^) -> unit): reuOwn T? {
    val h: udword = reuAlloc(sizeOf<T>())
    if (h == REU_NULL) {
        return null
    }
    val addr: uword = reuPinWrite(h)
    if (addr == 0) {
        reuFree(h)
        return null
    }
    defer { reuUnpin(h) }
    fill(addr, sizeOf<T>(), 0)
    var view: T^addr
    body(view)
    return __reuOwnFromUword<T>(h)
}

inline fun <T> reuNew(body: (var view: T^) -> unit): reuOwn T {
    val e: reuOwn T? = reuTryNew<T>(body)
    if (e == null) {
        return __reuOwnFromUword<T>(REU_NULL)
    }
    return e
}

inline fun <T> reuForEach(handles: udword[], count: ubyte, body: (ubyte, val view: T^) -> unit): ubyte {
    var visited: ubyte = 0
    for (i: ubyte in 0 until count) {
        val h: udword = handles[i]
        if (h != REU_NULL) {
            if (reuRead<T>(h) { v -> body(i, v) }) {
                visited++
            }
        }
    }
    return visited
}

inline fun <T> reuForEachWrite(handles: udword[], count: ubyte, body: (ubyte, var view: T^) -> unit): ubyte {
    var visited: ubyte = 0
    for (i: ubyte in 0 until count) {
        val h: udword = handles[i]
        if (h != REU_NULL) {
            if (reuWrite<T>(h) { v -> body(i, v) }) {
                visited++
            }
        }
    }
    return visited
}

inline fun <T> reuWithTemp(body: (var view: T^) -> unit): bool {
    val h: udword = reuAlloc(sizeOf<T>())
    if (h == REU_NULL) {
        return false
    }
    defer { reuFree(h) }
    return reuWrite<T>(h) { v -> body(v) }
}
