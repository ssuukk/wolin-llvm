package wolin.os

// Kernel-side implementations of the fixed `$0900` syscall table.
//
// The OsSyscallRuntime assembly stubs move hardware A/X/Y and Carry through
// the fixed scratch block at $02B0-$02B5 and call these no-argument Wolin
// helpers. Helpers may block or switch tasks through the normal scheduler.

internal external fun __osSyscallTable()

private fun kernalChrout^0xffd2(c: ubyte^CPU.A)

// --- Syscall scratch block ($02B0-$02B5) ---
internal var osSysArgA: ubyte^0x02b0
internal var osSysArgX: ubyte^0x02b1
internal var osSysArgY: ubyte^0x02b2
internal var osSysRetA: ubyte^0x02b3
internal var osSysRetX: ubyte^0x02b4
internal var osSysRetC: ubyte^0x02b5

// --- Resident IPC objects ---
private const val OS_SYS_OBJECTS: ubyte = 8
private var osSysMailboxes: Mailbox[8]
private var osSysSemaphores: Semaphore[8]
private var osSysInitDone: bool = false

private noinline fun osSysEnsureInit() {
    if (!osSysInitDone) {
        var i: ubyte = 0
        while (i < OS_SYS_OBJECTS) {
            osSysMailboxes[i].init()
            osSysSemaphores[i].init()
            i++
        }
        osSysInitDone = true
    }
}

internal fun sysYieldImpl() {
    osIrqEnable()
    osYield()
}

internal fun sysSleepImpl() {
    val ticks: uword = uword(osSysArgX, osSysArgA)
    osIrqEnable()
    osSleep(ticks)
}

internal fun sysExitImpl() {
    osIrqEnable()
    osTaskExit()
}

internal fun sysTicksImpl() {
    osIrqEnable()
    val t: uword = osTicks()
    osIrqDisable()
    osSysRetA = t.lo
    osSysRetX = t.hi
    osSysRetC = 0
}

internal fun sysCurrentTaskImpl() {
    osSysRetA = osCurrentTask()
    osSysRetX = 0
    osSysRetC = 0
}

internal fun sysSpawnThreadImpl() {
    val entry: uword = uword(osSysArgX, osSysArgA)
    val prio: ubyte = osSysArgY
    osIrqEnable()
    val tid: ubyte = osSpawn(entry, 0, prio)
    if (tid != TASK_NONE) {
        osLock()
        val curBank: ubyte = osTcbProcBank[osCurTask]
        osTcbProcBank[tid] = curBank
        osTcbProcBaseHi[tid] = osTcbProcBaseHi[osCurTask]
        osTcbProcPages[tid] = osTcbProcPages[osCurTask]
        if (curBank != PROC_RESIDENT) {
            osProcAddThread(curBank)
        }
        osUnlock()
    }
    osIrqDisable()
    osSysRetA = tid
    osSysRetX = 0
    osSysRetC = 0
}

internal fun sysSendImpl() {
    val id: ubyte = osSysArgY & 7
    val msg: uword = uword(osSysArgX, osSysArgA)
    osIrqEnable()
    osLock()
    osSysEnsureInit()
    osUnlock()
    val ok: bool = osSysMailboxes[id].send(msg, 0)
    osIrqDisable()
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysRecvImpl() {
    val id: ubyte = osSysArgY & 7
    osIrqEnable()
    osLock()
    osSysEnsureInit()
    osUnlock()
    var msg: uword = 0
    val ok: bool = osSysMailboxes[id].recv(msg, 0)
    osIrqDisable()
    osSysRetA = msg.lo
    osSysRetX = msg.hi
    osSysRetC = if (ok) 1 else 0
}

internal fun sysSemWaitImpl() {
    val id: ubyte = osSysArgA & 7
    osIrqEnable()
    osLock()
    osSysEnsureInit()
    osUnlock()
    val ok: bool = osSysSemaphores[id].wait(0)
    osIrqDisable()
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysSemSignalImpl() {
    val id: ubyte = osSysArgA & 7
    osIrqEnable()
    osLock()
    osSysEnsureInit()
    osUnlock()
    osSysSemaphores[id].signal()
}

internal fun sysPrintChImpl() {
    val ch: ubyte = osSysArgA
    osIrqEnable()
    osKernalLock()
    kernalChrout(ch)
    osKernalUnlock()
}

internal fun sysGrowMemImpl() {
    val newPages: ubyte = osSysArgA
    osIrqEnable()
    val maxPages: ubyte = ((__osProcWindowEnd() - __osProcWindowBase()) shr 8).toUbyte()
    val curBank: ubyte = osTcbProcBank[osCurTask]
    val ok: bool = curBank != PROC_RESIDENT &&
        newPages >= osTcbProcPages[osCurTask] &&
        newPages <= maxPages
    if (ok) {
        osLock()
        if (osActiveProcBank == curBank) {
            osActiveProcPages = newPages
        }
        osTcbProcPages[osCurTask] = newPages
        osUnlock()
    }
    osIrqDisable()
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysExecReuImpl() {
    val bank: ubyte = osSysArgA
    val prio: ubyte = osSysArgX
    osIrqEnable()
    val tid: ubyte = osLoadProcessFromReu(bank, prio)
    osIrqDisable()
    osSysRetA = tid
    osSysRetX = 0
    osSysRetC = 0
}

internal fun sysAcquireDisplayImpl() {
    osIrqEnable()
    val ok: bool = osAcquireDisplay()
    osIrqDisable()
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysReleaseDisplayImpl() {
    osIrqEnable()
    osReleaseDisplay()
}

internal fun sysAllocHiresImpl() {
    osIrqEnable()
    val ok: bool = osAllocHires()
    osIrqDisable()
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

// Public snapshot helpers for the GUI display server (wolin.gui package).
fun osKernelTaskInfo(tid: ubyte): uword {
    var packed: ubyte = 0
    var bank: ubyte = 0
    if (tid < MAX_TASKS) {
        packed = (osTcbPrio[tid] shl 4) | (osTcbState[tid] & 0x0f)
        bank = osTcbProcBank[tid]
    }
    return uword(bank, packed)
}

fun osKernelMemInfo(kind: ubyte): uword {
    var value: uword = 0
    if (kind == 0) {
        value = osProcMaxBank
    } else if (kind == 1 || kind == 2) {
        var used: ubyte = 0
        var i: ubyte = 0
        while (i < MAX_PROCS) {
            if (osProcBanks[i] != 0) used++
            i++
        }
        if (kind == 1) {
            value = used.toUword()
        } else {
            val minBank: uword = __osProcMinBank()
            if (osProcMaxBank > minBank + used.toUword()) {
                value = osProcMaxBank - minBank - used.toUword()
            }
        }
    }
    return value
}
