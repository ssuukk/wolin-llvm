package wolin.gui

import wolin.os.*

// Resident microkernel implementations of the fixed `$0930-$0951` GUI syscall
// jump table.
//
// Preemption safety contract:
//   GuiSyscallRuntime executes SEI on syscall entry and CLI on exit (after
//   reading `$02B3..$02B5`). Helpers copy `$02B0..$02B2` into locals while
//   IRQs are masked, call `osIrqEnable()` before running kernel primitives or
//   blocking, and call `osIrqDisable()` right before writing `$02B3..$02B5`
//   (and event scratch) so no higher-priority task can clobber return values
//   across `__rc0..__rc31` restore.

internal external fun __osGuiSyscallTable()

private var guiArgA: ubyte^0x02b0
private var guiArgX: ubyte^0x02b1
private var guiArgY: ubyte^0x02b2
private var guiRetA: ubyte^0x02b3
private var guiRetX: ubyte^0x02b4
private var guiRetC: ubyte^0x02b5

private noinline fun dispatchServerRpc(op: ubyte) {
    val a: ubyte = guiArgA
    val x: ubyte = guiArgX
    val y: ubyte = guiArgY
    osIrqEnable()

    guiEnsureEventsInit()
    guiRpcMutex.lock()
    guiRpcOp = op
    guiRpcCallerTid = osCurrentTask()
    guiRpcArgA = a
    guiRpcArgX = x
    guiRpcArgY = y
    guiRpcRetA = 0
    guiRpcRetX = 0
    guiRpcRetC = 0
    guiServerWakeFlags.set(uword(0, GuiWakeBit.RPC))
    guiRpcDoneSem.wait(0)
    val ra: ubyte = guiRpcRetA
    val rx: ubyte = guiRpcRetX
    val rc: ubyte = guiRpcRetC
    guiRpcMutex.unlock()

    osIrqDisable()
    guiRetA = ra
    guiRetX = rx
    guiRetC = rc
}

internal fun sysGuiCreateWindowImpl() {
    dispatchServerRpc(GuiRpcOp.CREATE_WINDOW)
}

internal fun sysGuiDestroyWindowImpl() {
    dispatchServerRpc(GuiRpcOp.DESTROY_WINDOW)
}

internal fun sysGuiWaitEventImpl() {
    val timeout: uword = uword(guiArgX, guiArgA)
    osIrqEnable()

    var ev: GuiEvent
    val ok: bool = guiWaitEventForCurrent(ev, timeout)

    osIrqDisable()
    if (ok) {
        copyEventToSysBuf(ev)
    }
    guiRetA = 0
    guiRetX = 0
    guiRetC = if (ok) 1 else 0
}

internal fun sysGuiPollEventImpl() {
    osIrqEnable()
    var ev: GuiEvent
    val ok: bool = guiPollEventForCurrent(ev)
    osIrqDisable()
    if (ok) {
        copyEventToSysBuf(ev)
    }
    guiRetA = 0
    guiRetX = 0
    guiRetC = if (ok) 1 else 0
}

internal fun sysGuiPostUserEventImpl() {
    val targetTid: ubyte = guiArgY
    val param: uword = uword(guiArgX, guiArgA)
    osIrqEnable()
    var ev: GuiEvent
    ev.type = GuiEventType.USER
    ev.winId = 0
    ev.x = 0
    ev.y = 0
    ev.mods = 0
    ev.param = param
    val ok: bool = guiPostToTask(targetTid, ev)
    osIrqDisable()
    guiRetA = 0
    guiRetX = 0
    guiRetC = if (ok) 1 else 0
}

internal fun sysGuiDrawImpl() {
    dispatchServerRpc(GuiRpcOp.DRAW)
}

internal fun sysGuiSetMenuImpl() {
    dispatchServerRpc(GuiRpcOp.SET_MENU)
}

internal fun sysGuiMeasureTextImpl() {
    dispatchServerRpc(GuiRpcOp.MEASURE_TEXT)
}

// --- Display-server-only syscalls ($0948-$0951) ---

internal fun sysGuiServerWaitImpl() {
    osIrqEnable()
    guiEnsureEventsInit()
    // Poll briefly so the server can periodically refresh the Task Manager
    // popup even when no input/RPC wake bit arrives.
    val bits: uword = guiServerWakeFlags.waitAny(
        uword(0, GuiWakeBit.INPUT | GuiWakeBit.RPC),
        true,
        10
    )
    osIrqDisable()
    guiRetA = bits.lo
    guiRetX = 0
    guiRetC = 0
}

internal fun sysGuiServerPopInputImpl() {
    osIrqEnable()
    var ev: GuiEvent
    val ok: bool = guiServerInputQueue.tryPop(ev)
    osIrqDisable()
    if (ok) {
        copyEventToSrvBuf(ev)
    }
    guiRetA = 0
    guiRetX = 0
    guiRetC = if (ok) 1 else 0
}

internal fun sysGuiServerReplyImpl() {
    osIrqEnable()
    guiRpcDoneSem.signal()
}

internal fun sysGuiServerPostAppImpl() {
    val targetTid: ubyte = guiArgY
    var ev: GuiEvent
    copyEventFromSrvBuf(ev)
    osIrqEnable()
    val ok: bool = guiPostToTask(targetTid, ev)
    osIrqDisable()
    guiRetA = 0
    guiRetX = 0
    guiRetC = if (ok) 1 else 0
}

// --- Kernel task/memory snapshot syscalls ($0954-$0957) ---

internal fun sysGuiTaskInfoImpl() {
    val r: uword = osKernelTaskInfo(guiArgA)
    guiRetA = r.lo
    guiRetX = r.hi
    guiRetC = 0
}

internal fun sysGuiMemInfoImpl() {
    val r: uword = osKernelMemInfo(guiArgA)
    guiRetA = r.lo
    guiRetX = r.hi
    guiRetC = 0
}

internal fun sysGuiBatchLockImpl() {
    osIrqEnable()
    guiEnsureEventsInit()
    guiBatchMutex.lock()
    osIrqDisable()
    guiRetA = 0
    guiRetX = 0
    guiRetC = 0
}

internal fun sysGuiBatchUnlockImpl() {
    osIrqEnable()
    guiBatchMutex.unlock()
    osIrqDisable()
    guiRetA = 0
    guiRetX = 0
    guiRetC = 0
}

// Optional IEC syscall dispatcher installed by `guiIecInit()` in `iec_io.kt`.
// Kept decoupled so non-IEC GUI test kernels link without `c64-iec-bridge`.
@section(".bss") internal var guiIecSyscallReady: bool = false
@section(".bss") internal var guiIecSyscallHandler: (ubyte, ubyte, ubyte) -> uword

internal fun sysGuiIecImpl() {
    val a: ubyte = guiArgA
    val x: ubyte = guiArgX
    val y: ubyte = guiArgY
    osIrqEnable()
    val op: ubyte = a ushr 5
    var r: uword = uword(0x10, 1)
    if (op == GuiIecOp.EXEC) {
        r = uword(0x10, 0xff)
    } else if (op == GuiIecOp.PROBE) {
        r = uword(0x10, 0)
    }
    if (guiIecSyscallReady) {
        r = guiIecSyscallHandler(a, x, y)
    }
    osIrqDisable()
    guiRetA = r.lo
    guiRetX = r.hi
    guiRetC = 0
}

// Optional pluggable input control handler installed by `guiInputInit()` in
// `input_driver.kt`. Kept decoupled so minimal GUI test kernels link without it.
@section(".bss") internal var guiInputCtrlReady: bool = false
@section(".bss") internal var guiInputCtrlHandler: (ubyte, uword) -> bool

internal fun sysGuiInputCtrlImpl() {
    val len: uword = uword(guiArgX, guiArgA)
    val op: ubyte = guiArgY
    osIrqEnable()
    var ok: bool = false
    if (guiInputCtrlReady) {
        ok = guiInputCtrlHandler(op, len)
    }
    osIrqDisable()
    guiRetA = 0
    guiRetX = 0
    guiRetC = if (ok) 1 else 0
}
