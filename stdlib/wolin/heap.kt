package wolin

// C64 RAM dynamic allocator and Phase 2B escaping-closure heap runtime.
//
// Manages free C64 RAM between `__heap_start` (end of static BSS/noinit) and
// `__stack - HEAP_STACK_RESERVE` (default 4 KiB reserved for the software
// stack at $C000-$CFFF), or an explicit RAM region via `heapInitRange`.
//
// Block layout (2-byte aligned, minimum block size 4 bytes):
//   Allocated block: [sizeAndFlag: uword (bit 0 = 1)][payload...]
//   Free block:      [sizeAndFlag: uword (bit 0 = 0)][nextFree: uword]

internal const val HEAP_STACK_RESERVE: uword = 4096

/**
 * The trait an `own T` element must implement. The compiler calls the
 * concrete `impl T : Drop` method when the owner leaves its scope, then frees
 * the block with [heapFree].
 */
trait Drop {
    fun drop()
}

/**
 * The compiler-recognised bridge from a raw heap address to an owner handle.
 * Only library code calls it; user code cannot construct an owner from an
 * arbitrary address.
 */
internal external fun <T> __ownFromUword(addr: uword): own T
internal external fun <T> __rcFromUword(addr: uword): Rc<T>

internal external fun __heapStart(): uword
internal external fun __stackBase(): uword

internal var heapInitialized: bool = false
internal var heapAvail: bool = false
internal var heapStartAddr: uword = 0
internal var heapEndAddr: uword = 0
internal var freeHead: uword = 0
internal var bytesUsedCount: uword = 0
internal var bytesFreeCount: uword = 0
private var heapIrqMask: bool^CPU.I

internal inline fun rdByte(addr: uword): ubyte {
    var p: ubyte^addr
    return p
}

internal inline fun wrByte(addr: uword, value: ubyte) {
    var p: ubyte^addr = value
}

internal inline fun rdWord(addr: uword): uword {
    var p: uword^addr
    return p
}

internal inline fun wrWord(addr: uword, value: uword) {
    var p: uword^addr = value
}

noinline fun heapInitRange(startAddr: uword, endAddr: uword): bool {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    heapInitialized = true
    heapAvail = false
    heapStartAddr = 0
    heapEndAddr = 0
    freeHead = 0
    bytesUsedCount = 0
    bytesFreeCount = 0

    val s: uword = if ((startAddr & 1) != 0) {
        if (startAddr == 0xffff) return false
        startAddr + 1
    } else {
        startAddr
    }
    val e: uword = endAddr & 0xfffe
    if (e <= s || e - s < 4) {
        return false
    }

    val total: uword = e - s
    heapStartAddr = s
    heapEndAddr = e
    freeHead = s
    bytesFreeCount = total
    bytesUsedCount = 0
    wrWord(s, total)
    wrWord(s + 2, 0)
    heapAvail = true
    return true
}

fun heapInit(): bool {
    val s: uword = __heapStart()
    val stack: uword = __stackBase()
    if (stack <= HEAP_STACK_RESERVE) {
        heapInitialized = true
        heapAvail = false
        return false
    }
    return heapInitRange(s, stack - HEAP_STACK_RESERVE)
}

noinline fun heapAlloc(bytes: uword): uword {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (!heapInitialized) {
        heapInit()
    }
    if (!heapAvail || bytes == 0 || bytes > 65530) {
        return 0
    }
    var needed: uword = (bytes + 3) & 0xfffe
    if (needed < 4) {
        needed = 4
    }

    var prev: uword = 0
    var cur: uword = freeHead
    while (cur != 0) {
        val curSize: uword = rdWord(cur) & 0xfffe
        val curNext: uword = rdWord(cur + 2)
        if (curSize >= needed) {
            val rem: uword = curSize - needed
            if (rem >= 4) {
                val split: uword = cur + needed
                wrWord(split, rem)
                wrWord(split + 2, curNext)
                if (prev == 0) {
                    freeHead = split
                } else {
                    wrWord(prev + 2, split)
                }
                wrWord(cur, needed | 1)
                bytesUsedCount += needed
                bytesFreeCount -= needed
            } else {
                if (prev == 0) {
                    freeHead = curNext
                } else {
                    wrWord(prev + 2, curNext)
                }
                wrWord(cur, curSize | 1)
                bytesUsedCount += curSize
                bytesFreeCount -= curSize
            }
            return cur + 2
        }
        prev = cur
        cur = curNext
    }
    return 0
}

internal noinline fun heapAllocZeroed(bytes: uword): uword {
    val ptr: uword = heapAlloc(bytes)
    if (ptr == 0) {
        return 0
    }
    var i: uword = 0
    while (i < bytes) {
        wrByte(ptr + i, 0)
        i++
    }
    return ptr
}

noinline fun heapIsAllocated(ptr: uword): bool {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (!heapAvail || ptr < heapStartAddr + 2 || ptr >= heapEndAddr || (ptr & 1) != 0) {
        return false
    }
    var blk: uword = heapStartAddr
    while (blk < heapEndAddr) {
        val hdr: uword = rdWord(blk)
        val sz: uword = hdr & 0xfffe
        if (sz < 4) {
            return false
        }
        val payload: uword = blk + 2
        if (payload == ptr) {
            return (hdr & 1) != 0
        }
        if (payload > ptr) {
            return false
        }
        blk += sz
    }
    return false
}

noinline fun heapFree(ptr: uword) {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (!heapIsAllocated(ptr)) {
        return
    }
    val blk: uword = ptr - 2
    val sz: uword = rdWord(blk) & 0xfffe
    wrWord(blk, sz)
    bytesUsedCount -= sz
    bytesFreeCount += sz

    var prev: uword = 0
    var cur: uword = freeHead
    while (cur != 0 && cur < blk) {
        prev = cur
        cur = rdWord(cur + 2)
    }
    wrWord(blk + 2, cur)
    if (prev == 0) {
        freeHead = blk
    } else {
        wrWord(prev + 2, blk)
    }

    if (cur != 0 && blk + sz == cur) {
        val curSz: uword = rdWord(cur) & 0xfffe
        val curNext: uword = rdWord(cur + 2)
        wrWord(blk, sz + curSz)
        wrWord(blk + 2, curNext)
    }
    if (prev != 0) {
        val prevSz: uword = rdWord(prev) & 0xfffe
        if (prev + prevSz == blk) {
            val blkSz: uword = rdWord(blk) & 0xfffe
            val blkNext: uword = rdWord(blk + 2)
            wrWord(prev, prevSz + blkSz)
            wrWord(prev + 2, blkNext)
        }
    }
}

fun heapAvailable(): bool {
    return heapAvail
}

fun heapBytesFree(): uword {
    return bytesFreeCount
}

fun heapBytesUsed(): uword {
    return bytesUsedCount
}

noinline fun heapLargestFreeBlock(): uword {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    var best: uword = 0
    var cur: uword = freeHead
    while (cur != 0) {
        val sz: uword = rdWord(cur) & 0xfffe
        if (sz >= 2) {
            val payload: uword = sz - 2
            if (payload > best) {
                best = payload
            }
        }
        cur = rdWord(cur + 2)
    }
    return best
}

// --- Generic typed views over C64 heap blocks ---

inline fun <T> heapAllocFor(): uword {
    return heapAllocZeroed(sizeOf<T>())
}

inline fun <T> heapNew(body: (var view: T^) -> unit): own T {
    val addr: uword = heapAllocZeroed(sizeOf<T>())
    if (addr == 0) {
        return __ownFromUword<T>(0)
    }
    var view: T^addr
    body(view)
    return __ownFromUword<T>(addr)
}

inline fun <T> heapTryNew(body: (var view: T^) -> unit): own T? {
    val addr: uword = heapAllocZeroed(sizeOf<T>())
    if (addr == 0) {
        return null
    }
    var view: T^addr
    body(view)
    return __ownFromUword<T>(addr)
}

inline fun <T> heapRead(addr: uword, body: (val view: T^) -> unit): bool {
    if (addr == 0) {
        return false
    }
    var view: T^addr
    body(view)
    return true
}

inline fun <T> heapWrite(addr: uword, body: (var view: T^) -> unit): bool {
    if (addr == 0) {
        return false
    }
    var view: T^addr
    body(view)
    return true
}

// --- Reference-counted shared blocks ---

internal fun __rcRetain(handle: uword): uword {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (handle != 0) {
        val rc: uword = rdWord(handle)
        if (rc != 0xffff) {
            wrWord(handle, rc + 1)
        }
    }
    return handle
}

internal fun __rcRelease(handle: uword): bool {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (handle == 0) {
        return false
    }
    val rc: uword = rdWord(handle)
    if (rc <= 1) {
        wrWord(handle, 0)
        return true
    }
    wrWord(handle, rc - 1)
    return false
}

inline fun <T> rcNew(body: (var view: T^) -> unit): Rc<T> {
    val addr: uword = heapAllocZeroed(sizeOf<T>() + 2)
    if (addr == 0) {
        return __rcFromUword<T>(0)
    }
    wrWord(addr, 1)
    val payload: uword = addr + 2
    var view: T^payload
    body(view)
    return __rcFromUword<T>(addr)
}

inline fun <T> rcTryNew(body: (var view: T^) -> unit): Rc<T>? {
    val addr: uword = heapAllocZeroed(sizeOf<T>() + 2)
    if (addr == 0) {
        return null
    }
    wrWord(addr, 1)
    val payload: uword = addr + 2
    var view: T^payload
    body(view)
    return __rcFromUword<T>(addr)
}

// --- Phase 2B escaping closure runtime ---

internal fun __closureAllocEnv(totalBytes: uword): uword {
    return heapAlloc(totalBytes)
}

internal fun __closureBoxAlloc(payloadBytes: uword): uword {
    val boxPtr: uword = heapAlloc(1 + payloadBytes)
    if (boxPtr != 0) {
        wrByte(boxPtr, 1)
    }
    return boxPtr
}

internal fun __closureBoxRetain(boxPtr: uword) {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (boxPtr != 0) {
        val rc: ubyte = rdByte(boxPtr)
        if (rc < 255) {
            wrByte(boxPtr, rc + 1)
        }
    }
}

internal fun __closureBoxRelease(boxPtr: uword) {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (boxPtr == 0) {
        return
    }
    val rc: ubyte = rdByte(boxPtr)
    if (rc <= 1) {
        heapFree(boxPtr)
    } else {
        wrByte(boxPtr, rc - 1)
    }
}

internal noinline fun __closureFreeEnv(env: uword) {
    val savedI: bool = heapIrqMask
    heapIrqMask = true
    defer { heapIrqMask = savedI }
    if (!heapIsAllocated(env)) {
        return
    }
    val boxCount: ubyte = rdByte(env)
    var i: ubyte = 0
    var off: uword = 1
    while (i < boxCount) {
        val boxPtr: uword = rdWord(env + off)
        __closureBoxRelease(boxPtr)
        off += 2
        i++
    }
    heapFree(env)
}
