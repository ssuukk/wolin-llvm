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

// --- Foreground display ownership ---
internal var osDisplayOwner: ubyte = TASK_NONE

private var osHiresDd00: ubyte^0xdd00
private var osHiresD018: ubyte^0xd018
private var osHiresD011: ubyte^0xd011
private var osHiresD016: ubyte^0xd016

private fun osSysEnsureInit() {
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
    osYield()
}

internal fun sysSleepImpl() {
    osSleep(uword(osSysArgX, osSysArgA))
}

internal fun sysExitImpl() {
    osTaskExit()
}

internal fun sysTicksImpl() {
    val t: uword = osTicks()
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
    val tid: ubyte = osSpawn(entry, 0, prio)
    if (tid != TASK_NONE) {
        osLock()
        osTcbProcBank[tid] = osActiveProcBank
        osTcbProcBaseHi[tid] = osActiveProcBaseHi
        osTcbProcPages[tid] = osActiveProcPages
        if (osActiveProcBank != PROC_RESIDENT) {
            osProcAddThread(osActiveProcBank)
        }
        osUnlock()
    }
    osSysRetA = tid
    osSysRetX = 0
    osSysRetC = 0
}

internal fun sysSendImpl() {
    val id: ubyte = osSysArgY & 7
    val msg: uword = uword(osSysArgX, osSysArgA)
    osLock()
    osSysEnsureInit()
    osUnlock()
    val ok: bool = osSysMailboxes[id].send(msg, 0)
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysRecvImpl() {
    val id: ubyte = osSysArgY & 7
    osLock()
    osSysEnsureInit()
    osUnlock()
    var msg: uword = 0
    val ok: bool = osSysMailboxes[id].recv(msg, 0)
    osSysRetA = msg.lo
    osSysRetX = msg.hi
    osSysRetC = if (ok) 1 else 0
}

internal fun sysSemWaitImpl() {
    val id: ubyte = osSysArgA & 7
    osLock()
    osSysEnsureInit()
    osUnlock()
    val ok: bool = osSysSemaphores[id].wait(0)
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysSemSignalImpl() {
    val id: ubyte = osSysArgA & 7
    osLock()
    osSysEnsureInit()
    osUnlock()
    osSysSemaphores[id].signal()
}

internal fun sysPrintChImpl() {
    osKernalLock()
    kernalChrout(osSysArgA)
    osKernalUnlock()
}

internal fun sysGrowMemImpl() {
    val newPages: ubyte = osSysArgA
    val ok: bool = osActiveProcBank != PROC_RESIDENT &&
        newPages >= osActiveProcPages &&
        newPages <= 136
    if (ok) {
        osLock()
        osActiveProcPages = newPages
        osTcbProcPages[osCurTask] = newPages
        osUnlock()
    }
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysExecReuImpl() {
    val tid: ubyte = osLoadProcessFromReu(osSysArgA, osSysArgX)
    osSysRetA = tid
    osSysRetX = 0
    osSysRetC = 0
}

internal fun sysAcquireDisplayImpl() {
    val ok: bool = osDisplayOwner == TASK_NONE || osDisplayOwner == osCurTask
    if (ok) {
        osDisplayOwner = osCurTask
    }
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}

internal fun sysReleaseDisplayImpl() {
    if (osDisplayOwner == osCurTask) {
        osDisplayOwner = TASK_NONE
        osHiresDd00 = (osHiresDd00 & 0xfc) | 0x03
        osHiresD011 = osHiresD011 & 0xdf
        osHiresD016 = osHiresD016 & 0xef
    }
}

internal fun sysAllocHiresImpl() {
    val ok: bool = osDisplayOwner == osCurTask &&
        osActiveProcBank != PROC_RESIDENT &&
        osActiveProcPages >= 128
    if (ok) {
        osHiresDd00 = (osHiresDd00 & 0xfc) | 0x01
        osHiresD018 = 0x08
        osHiresD011 = osHiresD011 | 0x20
        osHiresD016 = osHiresD016 & 0xef
    }
    osSysRetA = 0
    osSysRetX = 0
    osSysRetC = if (ok) 1 else 0
}
