package wolin.os

import c64.cia.*
import c64.reu.*
import c64.ultimate.*

// REU-backed minimal preemptive and cooperative multitasking kernel for C64.
//
// Each task owns a 4 KiB (16 x 256-byte blocks) REU slot holding its hardware
// stack mirror, LLVM-MOS __rc0..__rc31 imaginary registers, .zp.noinit and
// .noinit static-stack frames, and 2 KiB soft-stack mirror. Context switches
// STASH/FETCH only the active slices via REU DMA (1 cycle/byte), preserving
// LLVM-MOS -O2 LTO static-stack optimization across concurrent tasks.
//
// Build with `--os` (selects `stdlib/link/c64-os.ld` and `--stack-interp`).

const val MAX_TASKS: ubyte = 16
const val TASK_NONE: ubyte = 0xff
const val NUM_PRIORITIES: ubyte = 8
const val TASK_SLOT_SIZE: uword = 4096
const val OS_REU_SLOT_BLOCKS: uword = 256         // 16 tasks x 4 KiB = 64 KiB = 256 REU blocks
const val PROC_RESIDENT: ubyte = 0                // resident task (no process RAM window swap)
const val OS_PROC_WINDOW_BASE: uword = 0x5000     // Phase 2 user-process load base ($5000-$C7FF)
const val OS_SYSCALL_TABLE_BASE: uword = 0x0900   // reserved Phase 2 fixed syscall jump table
const val OS_HIRES_MIN_PAGES: ubyte = 112         // $5000..$BFFF covers screen $8000 + bitmap $A000
const val OS_COLOR_SHADOW_OFFSET: uword = 0x0160  // per-process color RAM shadow (1 KiB)
const val DEFAULT_SLICE_TICKS: ubyte = 2
const val DEFAULT_TICK_LATCH_PAL: uword = 19704   // ~50 Hz on PAL C64 (985,248 Hz)
const val DEFAULT_TICK_LATCH_NTSC: uword = 20454  // ~50 Hz on NTSC C64 (1,022,727 Hz)

enum TaskState {
    FREE = 0,
    READY = 1,
    RUNNING = 2,
    SLEEPING = 3,
    WAITING = 4
}

enum OsError {
    STACK_OVERFLOW = 1,
    NO_REU = 2,
    NO_READY_TASK = 3,
    INVALID_TASK = 4
}

enum WaitResult {
    OK = 0,
    TIMEOUT = 1
}

// Intrusive FIFO wait queue embedded inside Semaphore, Mutex, and EventFlags.
struct WaitQueue {
    var head: ubyte
    var tail: ubyte
}

// --- Compiler/runtime intrinsics (emitted by DriverModule / OsSwitchRuntime) ---

internal external fun __osSoftSwitch()
internal external fun __osTickIrqKernal()
internal external fun __osTickIrqHw()
internal external fun __osStartFirst()

internal external fun __zpNoinitStart(): uword
internal external fun __zpNoinitSize(): uword
internal external fun __noinitStart(): uword
internal external fun __noinitSize(): uword
internal external fun __osStackTop(): uword
internal external fun __osProcZpStart(): uword
internal external fun __osProcZpSize(): uword
internal external fun __osProcWindowBase(): uword
internal external fun __osProcWindowEnd(): uword
internal external fun __osProcMinBank(): uword

// --- Hardware vectors and CPU registers ---

private var osIrqMask: bool^CPU.I
private var osCpuPort: ubyte^0x0001
private var osKernalIrqVec: uword^0x0314
private var osHwIrqVec: uword^0xfffe

// --- Priority lookup tables ---

internal const val OS_BIT_MASK: ubyte[8] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80]

internal const val OS_HIGHEST_BIT: ubyte[256] = { i ->
    if ((i & 0x80) != 0) 7
    else if ((i & 0x40) != 0) 6
    else if ((i & 0x20) != 0) 5
    else if ((i & 0x10) != 0) 4
    else if ((i & 0x08) != 0) 3
    else if ((i & 0x04) != 0) 2
    else if ((i & 0x02) != 0) 1
    else 0
}

// --- Switcher-shared state (@zeropage -> .zp.bss, NEVER swapped!) ---

@zeropage internal var osCurTask: ubyte = 0
@zeropage internal var osLockDepth: ubyte = 0
@zeropage internal var osSliceLeft: ubyte = DEFAULT_SLICE_TICKS
@zeropage internal var osSleepPending: ubyte = 0
@zeropage internal var osReschedFlag: ubyte = 0
@zeropage internal var osNextWakeLo: ubyte = 0
@zeropage internal var osNextWakeHi: ubyte = 0
@zeropage internal var osTicksLo: ubyte = 0
@zeropage internal var osTicksHi: ubyte = 0
@zeropage internal var osActiveProcBank: ubyte = PROC_RESIDENT
@zeropage internal var osActiveProcBaseHi: ubyte = 0
@zeropage internal var osActiveProcPages: ubyte = 0
@zeropage internal var osActiveZpBank: ubyte = PROC_RESIDENT

// --- Switcher-shared TCB arrays (.bss, NEVER swapped!) ---

internal var osTcbHwSp: ubyte[16]
internal var osTcbReuHi: ubyte[16]
internal var osTcbReuBank: ubyte[16]
internal var osTcbProcBank: ubyte[16]
internal var osTcbProcBaseHi: ubyte[16]
internal var osTcbProcPages: ubyte[16]

// --- Process bank table (.bss, NEVER swapped; max MAX_PROCS processes) ---

const val MAX_PROCS: ubyte = 16

@section(".bss") internal var osProcBanks: ubyte[16]
@section(".bss") internal var osProcThreads: ubyte[16]
@section(".bss") internal var osProcMaxBank: uword = 0
@section(".bss") private volatile var osProcProbeWord: uword = 0

// --- Display ownership, hires VIC state, color shadow staging (.bss) ---
@section(".bss") internal var osDisplayOwner: ubyte = 0
@section(".bss") internal var osHiresEnabled: bool = false
@section(".bss") internal var osHiresShown: bool = false
@section(".bss") internal var osHiresOwnerBank: ubyte = 0
@section(".bss") private var osVicSavedDd00: ubyte = 0
@section(".bss") private var osVicSavedD011: ubyte = 0
@section(".bss") private var osVicSavedD016: ubyte = 0
@section(".bss") private var osVicSavedD018: ubyte = 0
@section(".bss") private var osColorStage: ubyte[32]
private var osVicDd00: ubyte^0xdd00
private var osVicD011: ubyte^0xd011
private var osVicD016: ubyte^0xd016
private var osVicD018: ubyte^0xd018
private var osColorRam: ubyte[uword]^0xd800

// --- Scheduler-only SoA TCB arrays (.bss, NEVER swapped!) ---

internal var osTcbState: ubyte[16]
internal var osTcbPrio: ubyte[16]
internal var osTcbNext: ubyte[16]
internal var osTcbWakeLo: ubyte[16]
internal var osTcbWakeHi: ubyte[16]
internal var osTcbHasTimeout: bool[16]
internal var osTcbWaitResult: ubyte[16]
internal var osTcbWaitQueue: uword[16]
internal var osTcbEventMask: uword[16]
internal var osTcbEventAll: bool[16]
internal var osTcbEventMatched: uword[16]

// --- Scheduler queues & kernel configuration ---

internal var osReadyMask: ubyte = 0
internal var osReadyHead: ubyte[8]
internal var osReadyTail: ubyte[8]

internal var osInitialized: bool = false
internal var osRunning: bool = false
internal var osUseKernalIrq: bool = true
internal var osTickLatch: uword = DEFAULT_TICK_LATCH_PAL
internal var osQuantum: ubyte = DEFAULT_SLICE_TICKS
internal var osReuBaseAddr: udword = 0x010000
internal var osPanicCallback: uword = 0
internal var osPanicCode: ubyte = 0

// Staging buffers in C64 .bss (DMA-addressable, never on task stack).
private volatile var osProbeWord: uword = 0
private var osStageBuf: ubyte[32]

// --- Critical section & lock helpers ---

@section(".bss") private var osSavedBootIrq: bool = false

noinline fun osLock() {
    val wasMasked: bool = osIrqMask
    osIrqMask = true
    if (osLockDepth == 0) {
        osSavedBootIrq = wasMasked
    }
    osLockDepth++
}

noinline fun osUnlock() {
    if (osLockDepth > 0) {
        osLockDepth--
        if (osLockDepth == 0) {
            if (osRunning) {
                if (osReschedFlag != 0) {
                    osSwitchFromLocked()
                }
                osIrqMask = false
            } else {
                osIrqMask = osSavedBootIrq
            }
        }
    }
}

inline fun osCritical(body: () -> unit) {
    osLock()
    defer { osUnlock() }
    body()
}

// Mask/unmask hardware IRQs without modifying osLockDepth. Used by resident
// syscall helpers to guard shared $02B0-$02BF scratch across __rc save/restore
// without interfering with osLock()/osUnlock() nesting depth.
inline fun osIrqDisable() {
    osIrqMask = true
}

inline fun osIrqEnable() {
    osIrqMask = false
}

// Defer/re-enable preemptive context switches without masking hardware IRQs
// (keeps 50 Hz osTicks incrementing while blocking 1 MHz REU bank swaps).
fun osPreemptDisable() {
    osLockDepth++
}

fun osPreemptEnable() {
    if (osLockDepth > 0) {
        osLockDepth--
    }
}

// Caller holds IRQs disabled (I = true) and osLockDepth >= 0.
// Temporarily zeroes osLockDepth so the incoming task runs with preemption
// enabled, performs a cooperative context switch, and restores osLockDepth
// when this task eventually resumes (still with I = true from its saved P).
internal noinline fun osSwitchFromLocked() {
    val savedDepth: ubyte = osLockDepth
    osLockDepth = 0
    __osSoftSwitch()
    osLockDepth = savedDepth
}

// --- Ready queue & wait queue internals (caller must hold IRQs disabled) ---

internal noinline fun osEnqueueReady(tid: ubyte) {
    val p: ubyte = osTcbPrio[tid]
    osTcbState[tid] = TaskState.READY
    osTcbNext[tid] = TASK_NONE
    val tail: ubyte = osReadyTail[p]
    if (tail == TASK_NONE) {
        osReadyHead[p] = tid
        osReadyTail[p] = tid
        osReadyMask = osReadyMask | OS_BIT_MASK[p]
    } else {
        osTcbNext[tail] = tid
        osReadyTail[p] = tid
    }
}

internal noinline fun osDequeueReady(prio: ubyte): ubyte {
    val tid: ubyte = osReadyHead[prio]
    if (tid == TASK_NONE) {
        return TASK_NONE
    }
    val nxt: ubyte = osTcbNext[tid]
    osReadyHead[prio] = nxt
    osTcbNext[tid] = TASK_NONE
    if (nxt == TASK_NONE) {
        osReadyTail[prio] = TASK_NONE
        osReadyMask = osReadyMask & ~OS_BIT_MASK[prio]
    }
    return tid
}

fun osWaitQueueInit(var q: WaitQueue^) {
    q.head = TASK_NONE
    q.tail = TASK_NONE
}

internal noinline fun osWaitQueuePush(qAddr: uword, tid: ubyte) {
    var q: WaitQueue^qAddr
    osTcbNext[tid] = TASK_NONE
    osTcbWaitQueue[tid] = qAddr
    val tail: ubyte = q.tail
    if (tail == TASK_NONE) {
        q.head = tid
        q.tail = tid
    } else {
        osTcbNext[tail] = tid
        q.tail = tid
    }
}

noinline fun osWaitQueuePop(qAddr: uword): ubyte {
    var q: WaitQueue^qAddr
    val tid: ubyte = q.head
    if (tid == TASK_NONE) {
        return TASK_NONE
    }
    val nxt: ubyte = osTcbNext[tid]
    q.head = nxt
    if (nxt == TASK_NONE) {
        q.tail = TASK_NONE
    }
    osTcbNext[tid] = TASK_NONE
    osTcbWaitQueue[tid] = 0
    return tid
}

internal noinline fun osWaitQueueRemove(qAddr: uword, target: ubyte) {
    if (qAddr == 0) {
        return
    }
    var q: WaitQueue^qAddr
    var prev: ubyte = TASK_NONE
    var cur: ubyte = q.head
    while (cur != TASK_NONE) {
        val nxt: ubyte = osTcbNext[cur]
        if (cur == target) {
            if (prev == TASK_NONE) {
                q.head = nxt
            } else {
                osTcbNext[prev] = nxt
            }
            if (q.tail == target) {
                q.tail = prev
            }
            osTcbNext[target] = TASK_NONE
            osTcbWaitQueue[target] = 0
            return
        }
        prev = cur
        cur = nxt
    }
}

// Recompute osNextWakeLo/Hi and osSleepPending across all timed tasks.
internal noinline fun osRecomputeNextWake() {
    val now: uword = uword(osTicksHi, osTicksLo)
    var found: bool = false
    var bestRem: uword = 0xffff
    var bestWake: uword = 0
    var i: ubyte = 0
    while (i < MAX_TASKS) {
        if (osTcbHasTimeout[i]) {
            val wake: uword = uword(osTcbWakeHi[i], osTcbWakeLo[i])
            val rem: uword = wake - now
            // If already expired (diff >= 0 modularly -> rem >= 0x8000 or rem == 0),
            // schedule immediate wakeup on next tick.
            if (rem == 0 || (rem.hi & 0x80) != 0) {
                osNextWakeLo = now.lo
                osNextWakeHi = now.hi
                osSleepPending = 1
                return
            }
            if (!found || rem < bestRem) {
                found = true
                bestRem = rem
                bestWake = wake
            }
        }
        i++
    }
    if (found) {
        osNextWakeLo = bestWake.lo
        osNextWakeHi = bestWake.hi
        osSleepPending = 1
    } else {
        osSleepPending = 0
    }
}

// Block the current task on wait queue [qAddr] with optional [timeout] ticks
// (0 = infinite wait). Caller must hold osLock(). Returns WaitResult.
noinline fun osBlockOnQueue(qAddr: uword, timeout: uword): ubyte {
    val tid: ubyte = osCurTask
    osTcbState[tid] = TaskState.WAITING
    osTcbWaitResult[tid] = WaitResult.OK
    osWaitQueuePush(qAddr, tid)
    if (timeout > 0) {
        val wake: uword = uword(osTicksHi, osTicksLo) + timeout
        osTcbWakeLo[tid] = wake.lo
        osTcbWakeHi[tid] = wake.hi
        osTcbHasTimeout[tid] = true
        osRecomputeNextWake()
    } else {
        osTcbHasTimeout[tid] = false
    }
    osSwitchFromLocked()
    return osTcbWaitResult[tid]
}

// Wake a specific waiting task with WaitResult.OK. Caller holds IRQs disabled.
// Returns true if the woken task has strictly higher priority than osCurTask.
noinline fun osWakeTask(tid: ubyte): bool {
    if (osTcbHasTimeout[tid]) {
        osTcbHasTimeout[tid] = false
        osRecomputeNextWake()
    }
    osTcbWaitQueue[tid] = 0
    osTcbWaitResult[tid] = WaitResult.OK
    osEnqueueReady(tid)
    if (osRunning && osTcbPrio[tid] > osTcbPrio[osCurTask]) {
        osReschedFlag = 1
        return true
    }
    return false
}

// --- Core scheduler (called by OsSwitchRuntime on clean scratchpad stack!) ---

internal noinline fun osSchedule() {
    // 1. Process any expired sleeps or wait timeouts.
    if (osSleepPending != 0) {
        val now: uword = uword(osTicksHi, osTicksLo)
        var i: ubyte = 0
        while (i < MAX_TASKS) {
            if (osTcbHasTimeout[i]) {
                val wake: uword = uword(osTcbWakeHi[i], osTcbWakeLo[i])
                val diff: uword = now - wake
                if ((diff.hi & 0x80) == 0) {
                    osTcbHasTimeout[i] = false
                    val st: ubyte = osTcbState[i]
                    if (st == TaskState.SLEEPING) {
                        osEnqueueReady(i)
                    } else if (st == TaskState.WAITING) {
                        osWaitQueueRemove(osTcbWaitQueue[i], i)
                        osTcbWaitResult[i] = WaitResult.TIMEOUT
                        osEnqueueReady(i)
                    }
                }
            }
            i++
        }
        osRecomputeNextWake()
    }

    // 2. If the outgoing task was still RUNNING (preempted or yielded), put it
    //    at the tail of its priority queue for round-robin fairness.
    val prev: ubyte = osCurTask
    if (osTcbState[prev] == TaskState.RUNNING) {
        osEnqueueReady(prev)
    }

    // 3. O(1) priority bitmap lookup for the next highest-priority READY task.
    if (osReadyMask == 0) {
        osPanic(OsError.NO_READY_TASK)
    }
    val topPrio: ubyte = OS_HIGHEST_BIT[osReadyMask]
    val next: ubyte = osDequeueReady(topPrio)
    osTcbState[next] = TaskState.RUNNING
    osCurTask = next
    osSliceLeft = osQuantum
    osReschedFlag = 0
    osDisplayOnSwitch(next)
}

// --- Display ownership and hires UI ---

private noinline fun osSaveColorToBank(bank: ubyte) {
    var off: uword = 0
    while (off < 1024) {
        var i: ubyte = 0
        while (i < 32) {
            osColorStage[i] = osColorRam[off + i.toUword()]
            i++
        }
        swapOut(
            addrOf(osColorStage),
            udword(bank.toUword(), OS_COLOR_SHADOW_OFFSET + off),
            32
        )
        off = off + uword(0, 32)
    }
}

private noinline fun osRestoreColorFromBank(bank: ubyte) {
    var off: uword = 0
    while (off < 1024) {
        swapIn(
            addrOf(osColorStage),
            udword(bank.toUword(), OS_COLOR_SHADOW_OFFSET + off),
            32
        )
        var i: ubyte = 0
        while (i < 32) {
            osColorRam[off + i.toUword()] = osColorStage[i]
            i++
        }
        off = off + uword(0, 32)
    }
}

private fun osProgramHiresVic() {
    osVicDd00 = (osVicDd00 & 0xfc) | 0x01
    osVicD018 = 0x08
    osVicD011 = osVicSavedD011 | 0x20
    osVicD016 = osVicSavedD016 & 0xef
}

private fun osProgramTextVic() {
    osVicDd00 = osVicSavedDd00
    osVicD018 = osVicSavedD018
    osVicD011 = osVicSavedD011
    osVicD016 = osVicSavedD016
}

internal fun osDisplayOnSwitch(next: ubyte) {
    val want: bool = osHiresEnabled && osDisplayOwner == next
    if (want && !osHiresShown) {
        osRestoreColorFromBank(osHiresOwnerBank)
        osProgramHiresVic()
        osHiresShown = true
    } else if (!want && osHiresShown) {
        osSaveColorToBank(osHiresOwnerBank)
        osProgramTextVic()
        osHiresShown = false
    }
}

internal fun osAcquireDisplay(): bool {
    if (osDisplayOwner == TASK_NONE || osDisplayOwner == osCurTask) {
        osDisplayOwner = osCurTask
        return true
    }
    return false
}

internal fun osReleaseDisplay() {
    if (osDisplayOwner != osCurTask) return
    if (osHiresEnabled) {
        if (osHiresShown) {
            osSaveColorToBank(osHiresOwnerBank)
        }
        osProgramTextVic()
        osHiresEnabled = false
        osHiresShown = false
        osHiresOwnerBank = 0
    }
    osDisplayOwner = TASK_NONE
}

internal fun osAllocHires(): bool {
    if (osDisplayOwner != osCurTask) return false
    val curBank: ubyte = osTcbProcBank[osCurTask]
    if (curBank == PROC_RESIDENT) return false
    if (osTcbProcPages[osCurTask] < OS_HIRES_MIN_PAGES) return false
    osHiresOwnerBank = curBank
    osHiresEnabled = true
    if (!osHiresShown) {
        osRestoreColorFromBank(osHiresOwnerBank)
        osProgramHiresVic()
        osHiresShown = true
    }
    return true
}

// --- Panic & idle task ---

fun osSetPanicHandler(handler: uword) {
    osPanicCallback = handler
}

fun osLastPanicCode(): ubyte {
    return osPanicCode
}

noinline fun osPanic(code: ubyte) {
    osIrqMask = true
    osPanicCode = code
    if (osPanicCallback != 0) {
        val cb: uword = osPanicCallback
        cb(code)
    }
    while (true) {
        nop()
    }
}

private fun osIdleTask(arg: uword) {
    while (true) {
        nop()
    }
}

// --- Public lifecycle API ---

fun osInit(
    reuBase: udword = 0x010000,
    useKernalIrq: bool = true,
    tickLatch: uword = DEFAULT_TICK_LATCH_PAL,
    quantum: ubyte = DEFAULT_SLICE_TICKS,
    turbo: bool = true
): bool {
    osInitialized = false
    osRunning = false
    osLockDepth = 0
    osSleepPending = 0
    osReschedFlag = 0
    osTicksLo = 0
    osTicksHi = 0
    osNextWakeLo = 0
    osNextWakeHi = 0
    osReadyMask = 0
    osActiveProcBank = PROC_RESIDENT
    osActiveProcBaseHi = 0
    osActiveProcPages = 0
    osActiveZpBank = PROC_RESIDENT
    osDisplayOwner = TASK_NONE
    osHiresEnabled = false
    osHiresShown = false
    osHiresOwnerBank = 0
    osVicSavedDd00 = osVicDd00
    osVicSavedD011 = osVicD011
    osVicSavedD016 = osVicD016
    osVicSavedD018 = osVicD018
    osPanicCode = 0
    osUseKernalIrq = useKernalIrq
    osTickLatch = tickLatch
    osQuantum = if (quantum == 0) 1 else quantum
    osSliceLeft = osQuantum

    // Enforce 4 KiB slot alignment (low 12 bits of reuBase must be 0).
    if ((reuBase.lo & 0x0fff) != 0) {
        return false
    }

    // Two-pattern REU probe at reuBase to confirm hardware REU RAM is present.
    osProbeWord = 0x5aa5
    swapOut(addrOf(osProbeWord), reuBase, 2)
    osProbeWord = 0x0000
    swapIn(addrOf(osProbeWord), reuBase, 2)
    if (osProbeWord != 0x5aa5) {
        return false
    }
    osProbeWord = 0xa55a
    swapOut(addrOf(osProbeWord), reuBase, 2)
    osProbeWord = 0x0000
    swapIn(addrOf(osProbeWord), reuBase, 2)
    if (osProbeWord != 0xa55a) {
        return false
    }

    osReuBaseAddr = reuBase

    var p: ubyte = 0
    while (p < NUM_PRIORITIES) {
        osReadyHead[p] = TASK_NONE
        osReadyTail[p] = TASK_NONE
        p++
    }

    var i: ubyte = 0
    while (i < MAX_TASKS) {
        val slotAddr: udword = reuBase + (i.toUdword() shl 12)
        osTcbHwSp[i] = 0xff
        osTcbReuHi[i] = slotAddr.lo.hi
        osTcbReuBank[i] = slotAddr.hi.toUbyte()
        osTcbProcBank[i] = PROC_RESIDENT
        osTcbProcBaseHi[i] = 0
        osTcbProcPages[i] = 0
        osTcbState[i] = TaskState.FREE
        osTcbPrio[i] = 0
        osTcbNext[i] = TASK_NONE
        osTcbWakeLo[i] = 0
        osTcbWakeHi[i] = 0
        osTcbHasTimeout[i] = false
        osTcbWaitResult[i] = WaitResult.OK
        osTcbWaitQueue[i] = 0
        osTcbEventMask[i] = 0
        osTcbEventAll[i] = false
        osTcbEventMatched[i] = 0
        i++
    }

    if (turbo) {
        // Enable Ultimate 64 48 MHz turbo mode (badlines disabled).
        // Sets both $D030 and $D031 so turbo activates under both 'Turbo Enable Bit'
        // and 'U64 Turbo Registers' menu modes; harmless no-op on stock C64 / VICE.
        turboEnableBit = TurboEnableWrite.MENU
        setTurbo(TurboSpeedU64.MHZ_48, TurboBadline.DISABLED)
    }

    osInitialized = true
    return true
}

// Allocate a free TCB, synthesize its initial HW stack + __rc0..__rc31 frame in
// REU, and mark it READY. Returns task ID (0..15) or TASK_NONE (0xFF) on failure.
noinline fun osSpawn(entryAddr: uword, arg: uword = 0, prio: ubyte = 1): ubyte {
    if (!osInitialized) {
        return TASK_NONE
    }
    val clampedPrio: ubyte = if (prio >= NUM_PRIORITIES) NUM_PRIORITIES - 1 else prio

    osLock()
    var tid: ubyte = TASK_NONE
    var i: ubyte = 0
    while (i < MAX_TASKS) {
        if (osTcbState[i] == TaskState.FREE) {
            tid = i
            break
        }
        i++
    }
    if (tid == TASK_NONE) {
        osUnlock()
        return TASK_NONE
    }

    val slotAddr: udword = udword(osTcbReuBank[tid].toUword(), uword(osTcbReuHi[tid], 0))
    val exitAddr: uword = osTaskExit
    val exitRet: uword = exitAddr - 1

    // Initial HW stack tail at $01F8..$01FF:
    //   $F8: Y=0, $F9: X=arg.hi, $FA: A=arg.lo, $FB: P=0 (I=0, D=0),
    //   $FC: entryAddr.lo, $FD: entryAddr.hi, $FE: (osTaskExit-1).lo, $FF: (osTaskExit-1).hi
    osStageBuf[0] = 0
    osStageBuf[1] = arg.hi
    osStageBuf[2] = arg.lo
    osStageBuf[3] = 0x00
    osStageBuf[4] = entryAddr.lo
    osStageBuf[5] = entryAddr.hi
    osStageBuf[6] = exitRet.lo
    osStageBuf[7] = exitRet.hi
    swapOut(addrOf(osStageBuf), slotAddr + 0x00f8, 8)
    osTcbHwSp[tid] = 0xf7

    // Initial __rc0..__rc31 at slot + $0100: __rs0 = __stack, rest zeroed.
    var k: ubyte = 0
    while (k < 32) {
        osStageBuf[k] = 0
        k++
    }
    val stackTop: uword = __osStackTop()
    osStageBuf[0] = stackTop.lo
    osStageBuf[1] = stackTop.hi
    swapOut(addrOf(osStageBuf), slotAddr + 0x0100, 32)

    osTcbPrio[tid] = clampedPrio
    osTcbProcBank[tid] = PROC_RESIDENT
    osTcbProcBaseHi[tid] = 0
    osTcbProcPages[tid] = 0
    osTcbHasTimeout[tid] = false
    osTcbWaitQueue[tid] = 0
    osTcbWaitResult[tid] = WaitResult.OK
    osEnqueueReady(tid)

    if (osRunning && clampedPrio > osTcbPrio[osCurTask]) {
        osReschedFlag = 1
    }
    osUnlock()
    return tid
}

// Start the multitasking scheduler. Never returns.
fun osStart() {
    if (!osInitialized) {
        osPanic(OsError.NO_REU)
    }

    // Spawn the always-ready priority-0 idle task.
    osSpawn(osIdleTask, 0, 0)

    osIrqMask = true
    osLockDepth = 0

    // Silence all CIA1/CIA2 interrupt sources and acknowledge pending flags.
    cia1InterruptControl = 0x7f
    cia2InterruptControl = 0x7f
    val ack1: ubyte = cia1InterruptControl
    val ack2: ubyte = cia2InterruptControl

    // Program CIA1 Timer A continuous periodic tick.
    cia1TimerALow = osTickLatch.lo
    cia1TimerAHigh = osTickLatch.hi
    cia1ControlA = CiaControl.START | CiaControl.LOAD

    // Install tick IRQ vector in KERNAL-mapped ($0314) or all-RAM ($FFFE) mode.
    if (osUseKernalIrq) {
        osCpuPort = 0x36
        osKernalIrqVec = __osTickIrqKernal
    } else {
        osCpuPort = 0x35
        osHwIrqVec = __osTickIrqHw
    }

    // Pick initial highest-priority task.
    if (osReadyMask == 0) {
        osPanic(OsError.NO_READY_TASK)
    }
    val topPrio: ubyte = OS_HIGHEST_BIT[osReadyMask]
    val first: ubyte = osDequeueReady(topPrio)
    osTcbState[first] = TaskState.RUNNING
    osCurTask = first
    osSliceLeft = osQuantum
    osReschedFlag = 0
    osRunning = true

    // Enable CIA1 Timer A IRQ and launch first task (RTI clears I flag).
    cia1InterruptControl = InterruptMask.SET | CiaInterruptSource.TIMER_A
    __osStartFirst()
}

fun osYield() {
    __osSoftSwitch()
}

noinline fun osSleep(ticks: uword) {
    if (ticks == 0) {
        osYield()
        return
    }
    osLock()
    val tid: ubyte = osCurTask
    val wake: uword = uword(osTicksHi, osTicksLo) + ticks
    osTcbWakeLo[tid] = wake.lo
    osTcbWakeHi[tid] = wake.hi
    osTcbHasTimeout[tid] = true
    osTcbState[tid] = TaskState.SLEEPING
    osRecomputeNextWake()
    osSwitchFromLocked()
    osUnlock()
}

// Terminate the current task and release its TCB and REU slot for reuse.
// Also reached automatically via RTS if a task entry function returns.
fun osTaskExit() {
    osIrqMask = true
    osLock()
    val tid: ubyte = osCurTask
    val bank: ubyte = osTcbProcBank[tid]
    if (osDisplayOwner == tid) {
        osReleaseDisplay()
    }
    osTcbHasTimeout[tid] = false
    osTcbWaitQueue[tid] = 0
    osTcbProcBank[tid] = PROC_RESIDENT
    osTcbProcBaseHi[tid] = 0
    osTcbProcPages[tid] = 0
    osTcbState[tid] = TaskState.FREE
    if (bank != PROC_RESIDENT) {
        val last: bool = osProcReleaseTask(bank)
        if (last && osActiveProcBank == bank) {
            // Dead process window need not be stashed; disable outgoing swap
            // before the switcher runs on the way to the next task.
            osActiveProcBank = PROC_RESIDENT
            osActiveProcBaseHi = 0
            osActiveProcPages = 0
        }
        if (last && osActiveZpBank == bank) {
            osActiveZpBank = PROC_RESIDENT
        }
    }
    osLockDepth = 0
    __osSoftSwitch()
    // Unreachable: osSchedule will never re-enqueue a FREE task.
    while (true) {
        nop()
    }
}

fun osTicks(): uword {
    val savedI: bool = osIrqMask
    osIrqMask = true
    val lo: ubyte = osTicksLo
    val hi: ubyte = osTicksHi
    osIrqMask = savedI
    return uword(hi, lo)
}

fun osCurrentTask(): ubyte {
    return osCurTask
}

fun osTaskIsFree(tid: ubyte): bool {
    if (tid >= MAX_TASKS) return true
    return osTcbState[tid] == TaskState.FREE
}

// Start 256-byte REU block index of the OS task-slot region (default 256 = Bank 1).
fun osReuStartBlock(): uword {
    return (osReuBaseAddr shr 8).toUword()
}

// Associate task [tid] with a REU-backed process RAM window `[baseHi<<8 .. +pages<<8)`
// mirrored in REU bank [procBank] (0 = PROC_RESIDENT, no window swap).
// Prepared hook for Phase 2 REU-swapped executable processes and overlays.
private noinline fun osProcReuProbe2(bank: ubyte, cmd: ubyte) {
    asm("")
    reuC64Base = addrOf(osProcProbeWord)
    reuBaseLow = 0
    reuBaseHigh = 0
    reuBaseBank = bank
    reuTransferLength = 2
    reuAddressControl = 0x3f
    reuCommand = cmd
    asm("")
}

private noinline fun osProcDetectMaxBank(): uword {
    osProcProbeWord = 0x5a5a
    osProcReuProbe2(0, ReuCommand.STASH)
    var testBank: uword = 2
    var detected: uword = 256
    while (testBank < 256) {
        osProcProbeWord = 0xa5a5
        osProcReuProbe2(testBank.lo, ReuCommand.STASH)
        osProcProbeWord = 0
        osProcReuProbe2(0, ReuCommand.FETCH)
        if (osProcProbeWord == 0xa5a5) {
            detected = testBank
            break
        }
        testBank = testBank shl 1
    }
    return detected
}

internal noinline fun osProcFindSlot(bank: ubyte): ubyte {
    if (bank == 0) return TASK_NONE
    var i: ubyte = 0
    while (i < MAX_PROCS) {
        if (osProcBanks[i] == bank) return i
        i++
    }
    return TASK_NONE
}

internal fun osProcBankInUse(bank: ubyte): bool {
    return osProcFindSlot(bank) != TASK_NONE
}

internal fun osProcAllocBank(): ubyte {
    osLock()
    if (osProcMaxBank == 0) {
        osProcMaxBank = osProcDetectMaxBank()
    }
    var slot: ubyte = TASK_NONE
    var i: ubyte = 0
    while (i < MAX_PROCS) {
        if (osProcBanks[i] == 0) {
            slot = i
            break
        }
        i++
    }
    var chosen: ubyte = 0
    if (slot != TASK_NONE) {
        var b: uword = __osProcMinBank()
        while (b < osProcMaxBank) {
            val bankId: ubyte = b.toUbyte()
            if (!osProcBankInUse(bankId)) {
                chosen = bankId
                break
            }
            b++
        }
    }
    if (chosen != 0) {
        osProcBanks[slot] = chosen
        osProcThreads[slot] = 0
    }
    osUnlock()
    return chosen
}

internal fun osProcClaimBank(bank: ubyte): ubyte {
    if (osProcMaxBank == 0) {
        osProcMaxBank = osProcDetectMaxBank()
    }
    if (bank.toUword() >= osProcMaxBank) return TASK_NONE
    var i: ubyte = 0
    while (i < MAX_PROCS) {
        if (osProcBanks[i] == 0) {
            osProcBanks[i] = bank
            osProcThreads[i] = 0
            return i
        }
        i++
    }
    return TASK_NONE
}

internal fun osProcFreeBank(bank: ubyte): bool {
    osLock()
    val slot: ubyte = osProcFindSlot(bank)
    var ok: bool = false
    if (slot != TASK_NONE && osProcThreads[slot] == 0) {
        osProcBanks[slot] = 0
        osProcThreads[slot] = 0
        ok = true
    }
    osUnlock()
    return ok
}

internal fun osProcAddThread(bank: ubyte): bool {
    val slot: ubyte = osProcFindSlot(bank)
    if (slot == TASK_NONE) return false
    if (osProcThreads[slot] == 0xff) return false
    osProcThreads[slot] = osProcThreads[slot] + 1
    return true
}

// Called by osTaskExit under osLock(). Returns true when the last thread of
// the process exited and the bank was released.
internal fun osProcReleaseTask(bank: ubyte): bool {
    val slot: ubyte = osProcFindSlot(bank)
    if (slot == TASK_NONE) return false
    if (osProcThreads[slot] > 0) {
        osProcThreads[slot] = osProcThreads[slot] - 1
    }
    if (osProcThreads[slot] == 0) {
        osProcBanks[slot] = 0
        return true
    }
    return false
}

fun osSetTaskProcess(tid: ubyte, procBank: ubyte, baseHi: ubyte, pages: ubyte): bool {
    if (!osInitialized || tid >= MAX_TASKS || osTcbState[tid] == TaskState.FREE) {
        return false
    }
    osLock()
    osTcbProcBank[tid] = procBank
    osTcbProcBaseHi[tid] = baseHi
    osTcbProcPages[tid] = pages
    osUnlock()
    return true
}
