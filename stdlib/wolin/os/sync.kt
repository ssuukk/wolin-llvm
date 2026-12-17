package wolin.os

// Synchronization primitives for `wolin.os`:
//   - Semaphore (counting semaphore with optional timeout)
//   - Mutex (binary ownership lock with `inline fun withLock`)
//   - EventFlags (16-bit bitmask wait-any / wait-all with optional timeout)
//   - osKernalMutex / osWithKernal (serializes non-reentrant C64 KERNAL calls)

// --- Counting Semaphore ---

struct Semaphore {
    var count: ubyte
    var waiters: WaitQueue
}

impl Semaphore {
    fun init(initial: ubyte = 0) {
        this.count = initial
        osWaitQueueInit(this.waiters)
    }

    fun tryWait(): bool {
        osLock()
        defer { osUnlock() }
        if (this.count > 0) {
            this.count--
            return true
        }
        return false
    }

    fun wait(timeout: uword = 0): bool {
        osLock()
        defer { osUnlock() }
        if (this.count > 0) {
            this.count--
            return true
        }
        val res: ubyte = osBlockOnQueue(addrOf(this.waiters), timeout)
        return res == WaitResult.OK
    }

    fun signal() {
        osLock()
        defer { osUnlock() }
        val waiter: ubyte = osWaitQueuePop(addrOf(this.waiters))
        if (waiter != TASK_NONE) {
            osWakeTask(waiter)
        } else if (this.count < 0xff) {
            this.count++
        }
    }
}

// --- Binary Ownership Mutex ---

struct Mutex {
    var locked: bool
    var owner: ubyte
    var waiters: WaitQueue
}

impl Mutex {
    fun init() {
        this.locked = false
        this.owner = TASK_NONE
        osWaitQueueInit(this.waiters)
    }

    fun tryLock(): bool {
        osLock()
        defer { osUnlock() }
        if (!this.locked) {
            this.locked = true
            this.owner = osCurTask
            return true
        }
        return false
    }

    fun lock() {
        osLock()
        defer { osUnlock() }
        if (!this.locked) {
            this.locked = true
            this.owner = osCurTask
            return
        }
        osBlockOnQueue(addrOf(this.waiters), 0)
    }

    fun unlock() {
        osLock()
        defer { osUnlock() }
        if (!this.locked) {
            return
        }
        val next: ubyte = osWaitQueuePop(addrOf(this.waiters))
        if (next != TASK_NONE) {
            // Transfer ownership directly to the next waiter so no third task can barge in.
            this.owner = next
            osWakeTask(next)
        } else {
            this.locked = false
            this.owner = TASK_NONE
        }
    }
}

inline fun osWithLock(var mutex: Mutex^, body: () -> unit) {
    mutex.lock()
    defer { mutex.unlock() }
    body()
}

// --- 16-bit Event Flags ---

struct EventFlags {
    var bits: uword
    var waiters: WaitQueue
}

impl EventFlags {
    fun init() {
        this.bits = 0
        osWaitQueueInit(this.waiters)
    }

    fun get(): uword {
        osLock()
        val v: uword = this.bits
        osUnlock()
        return v
    }

    fun clear(mask: uword) {
        osLock()
        this.bits = this.bits & ~mask
        osUnlock()
    }

    noinline fun set(mask: uword) {
        osLock()
        defer { osUnlock() }
        this.bits = this.bits | mask
        val qAddr: uword = addrOf(this.waiters)
        var cur: ubyte = this.waiters.head
        while (cur != TASK_NONE) {
            val nxt: ubyte = osTcbNext[cur]
            val req: uword = osTcbEventMask[cur]
            val matched: uword = this.bits & req
            val ready: bool = if (osTcbEventAll[cur]) matched == req else matched != 0
            if (ready) {
                osWaitQueueRemove(qAddr, cur)
                osTcbEventMatched[cur] = matched
                osWakeTask(cur)
            }
            cur = nxt
        }
    }

    private fun waitInternal(mask: uword, all: bool, clearOnExit: bool, timeout: uword): uword {
        if (mask == 0) {
            return 0
        }
        osLock()
        defer { osUnlock() }
        val immediate: uword = this.bits & mask
        val satisfied: bool = if (all) immediate == mask else immediate != 0
        if (satisfied) {
            if (clearOnExit) {
                this.bits = this.bits & ~immediate
            }
            return immediate
        }
        val tid: ubyte = osCurTask
        osTcbEventMask[tid] = mask
        osTcbEventAll[tid] = all
        osTcbEventMatched[tid] = 0
        val res: ubyte = osBlockOnQueue(addrOf(this.waiters), timeout)
        if (res != WaitResult.OK) {
            return 0
        }
        val matched: uword = osTcbEventMatched[tid]
        if (clearOnExit) {
            this.bits = this.bits & ~matched
        }
        return matched
    }

    fun waitAny(mask: uword, clearOnExit: bool = false, timeout: uword = 0): uword {
        return this.waitInternal(mask, false, clearOnExit, timeout)
    }

    fun waitAll(mask: uword, clearOnExit: bool = false, timeout: uword = 0): uword {
        return this.waitInternal(mask, true, clearOnExit, timeout)
    }
}

// --- Shared KERNAL serialization lock ---

var osKernalMutex: Mutex
private var osKernalMutexReady: bool = false

fun osKernalLock() {
    osLock()
    if (!osKernalMutexReady) {
        osKernalMutex.init()
        osKernalMutexReady = true
    }
    osUnlock()
    osKernalMutex.lock()
}

fun osKernalUnlock() {
    osKernalMutex.unlock()
}

inline fun osWithKernal(body: () -> unit) {
    osKernalLock()
    defer { osKernalUnlock() }
    body()
}
