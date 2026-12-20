package wolin.gui

import wolin.os.*

// Kernel-side structured GuiEvent queues with MOUSE_MOVE coalescing and
// blocking wait/timeout built on wolin.os WaitQueue primitives.

const val GUI_MAX_QUEUES: ubyte = 8
const val GUI_QUEUE_CAP: ubyte = 4
const val GUI_QUEUE_MASK: ubyte = 3
const val GUI_QUEUE_NONE: ubyte = 0xff

struct GuiEventQueue {
    var buf: GuiEvent[4]
    var head: ubyte
    var tail: ubyte
    var len: ubyte
    var waiters: WaitQueue
}

private noinline fun copyEvent(var dst: GuiEvent^, src: GuiEvent^) {
    dst.type = src.type
    dst.winId = src.winId
    dst.x = src.x
    dst.y = src.y
    dst.mods = src.mods
    dst.param = src.param
}

impl GuiEventQueue {
    fun init() {
        this.head = 0
        this.tail = 0
        this.len = 0
        osWaitQueueInit(this.waiters)
    }

    fun count(): ubyte {
        osLock()
        val n: ubyte = this.len
        osUnlock()
        return n
    }

    // Non-blocking enqueue so the Input Driver and Window Server never stall on
    // a slow app. Consecutive unread MOUSE_MOVE events for the same window are
    // coalesced in place at the tail.
    noinline fun post(ev: GuiEvent^): bool {
        osLock()
        defer { osUnlock() }

        if (ev.type == GuiEventType.MOUSE_MOVE && this.len > 0) {
            val prevIdx: ubyte = (this.tail - 1) & GUI_QUEUE_MASK
            if (this.buf[prevIdx].type == GuiEventType.MOUSE_MOVE &&
                this.buf[prevIdx].winId == ev.winId
            ) {
                copyEvent(this.buf[prevIdx], ev)
                return true
            }
        }
        if (this.len >= GUI_QUEUE_CAP) {
            return false
        }
        copyEvent(this.buf[this.tail], ev)
        this.tail = (this.tail + 1) & GUI_QUEUE_MASK
        this.len++
        val waiter: ubyte = osWaitQueuePop(addrOf(this.waiters))
        if (waiter != TASK_NONE) {
            osWakeTask(waiter)
        }
        return true
    }

    noinline fun tryPop(var outEv: GuiEvent^): bool {
        osLock()
        defer { osUnlock() }
        if (this.len == 0) {
            return false
        }
        copyEvent(outEv, this.buf[this.head])
        this.head = (this.head + 1) & GUI_QUEUE_MASK
        this.len--
        return true
    }

    noinline fun waitPop(var outEv: GuiEvent^, timeout: uword = 0): bool {
        osLock()
        defer { osUnlock() }
        while (this.len == 0) {
            val res: ubyte = osBlockOnQueue(addrOf(this.waiters), timeout)
            if (res != WaitResult.OK) {
                return false
            }
        }
        copyEvent(outEv, this.buf[this.head])
        this.head = (this.head + 1) & GUI_QUEUE_MASK
        this.len--
        return true
    }
}

// --- Resident kernel event queue registry ---

@section(".bss") var guiServerInputQueue: GuiEventQueue
@section(".bss") internal var guiServerWakeFlags: EventFlags
@section(".bss") internal var guiRpcMutex: Mutex
@section(".bss") internal var guiBatchMutex: Mutex
@section(".bss") internal var guiRpcDoneSem: Semaphore
@section(".bss") internal var guiAppQueues: GuiEventQueue[8]
@section(".bss") internal var guiTaskQueueMap: ubyte[16]
@section(".bss") internal var guiQueueOwnerTask: ubyte[8]
@section(".bss") internal var guiEventsReady: bool = false

fun guiEventsInit() {
    osLock()
    guiServerInputQueue.init()
    guiServerWakeFlags.init()
    guiRpcMutex.init()
    guiBatchMutex.init()
    guiRpcDoneSem.init(0)
    var i: ubyte = 0
    while (i < GUI_MAX_QUEUES) {
        guiAppQueues[i].init()
        guiQueueOwnerTask[i] = TASK_NONE
        i++
    }
    var t: ubyte = 0
    while (t < MAX_TASKS) {
        guiTaskQueueMap[t] = GUI_QUEUE_NONE
        t++
    }
    guiEventsReady = true
    osUnlock()
}

internal fun guiEnsureEventsInit() {
    if (!guiEventsReady) {
        guiEventsInit()
    }
}

// Return existing queue index for [tid], or allocate a free one (0..7).
fun guiEnsureQueueForTask(tid: ubyte): ubyte {
    if (tid >= MAX_TASKS) return GUI_QUEUE_NONE
    osLock()
    defer { osUnlock() }
    guiEnsureEventsInit()
    val existing: ubyte = guiTaskQueueMap[tid]
    if (existing != GUI_QUEUE_NONE) {
        return existing
    }
    var i: ubyte = 0
    while (i < GUI_MAX_QUEUES) {
        val owner: ubyte = guiQueueOwnerTask[i]
        if (owner == TASK_NONE || osTaskIsFree(owner)) {
            if (owner != TASK_NONE) {
                guiTaskQueueMap[owner] = GUI_QUEUE_NONE
            }
            guiQueueOwnerTask[i] = tid
            guiTaskQueueMap[tid] = i
            guiAppQueues[i].init()
            return i
        }
        i++
    }
    return GUI_QUEUE_NONE
}

fun guiFreeQueueForTask(tid: ubyte) {
    if (tid >= MAX_TASKS) return
    osLock()
    defer { osUnlock() }
    if (!guiEventsReady) return
    val idx: ubyte = guiTaskQueueMap[tid]
    if (idx != GUI_QUEUE_NONE && idx < GUI_MAX_QUEUES) {
        guiTaskQueueMap[tid] = GUI_QUEUE_NONE
        guiQueueOwnerTask[idx] = TASK_NONE
        guiAppQueues[idx].init()
    }
}

noinline fun guiPostServerInput(ev: GuiEvent^): bool {
    guiEnsureEventsInit()
    val ok: bool = guiServerInputQueue.post(ev)
    if (ok) {
        guiServerWakeFlags.set(uword(0, GuiWakeBit.INPUT))
    }
    return ok
}

fun guiPostToTask(tid: ubyte, ev: GuiEvent^): bool {
    val idx: ubyte = guiEnsureQueueForTask(tid)
    if (idx == GUI_QUEUE_NONE) return false
    return guiAppQueues[idx].post(ev)
}

fun guiTaskQueueCount(tid: ubyte): ubyte {
    val idx: ubyte = guiEnsureQueueForTask(tid)
    if (idx == GUI_QUEUE_NONE) return 0
    return guiAppQueues[idx].count()
}

fun guiWaitEventForCurrent(var outEv: GuiEvent^, timeout: uword = 0): bool {
    val idx: ubyte = guiEnsureQueueForTask(osCurrentTask())
    if (idx == GUI_QUEUE_NONE) return false
    return guiAppQueues[idx].waitPop(outEv, timeout)
}

fun guiPollEventForCurrent(var outEv: GuiEvent^): bool {
    val idx: ubyte = guiEnsureQueueForTask(osCurrentTask())
    if (idx == GUI_QUEUE_NONE) return false
    return guiAppQueues[idx].tryPop(outEv)
}
