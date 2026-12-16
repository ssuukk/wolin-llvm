package wolin.os

// Fixed-address resident syscall ABI (`$0900-$092D`). Import this file to call
// the kernel from a `.wproc` process image. Each declaration emits `jsr` to
// its vector; the kernel preserves the hardware stack contract.

fun sysYield^0x0900()

fun sysSleep^0x0903(ticks: uword^CPU.AX)

fun sysExit^0x0906()

fun sysTicks^0x0909(): uword^CPU.AX

fun sysCurrentTask^0x090c(): ubyte^CPU.A

fun sysSpawnThread^0x090f(entryAddr: uword^CPU.AX, prio: ubyte^CPU.Y): ubyte^CPU.A

fun sysSend^0x0912(mboxId: ubyte^CPU.Y, msg: uword^CPU.AX): bool

fun sysRecv^0x0915(mboxId: ubyte^CPU.Y, out msg: uword^CPU.AX): bool

fun sysSemWait^0x0918(semId: ubyte^CPU.A): bool

fun sysSemSignal^0x091b(semId: ubyte^CPU.A)

fun sysPrintCh^0x091e(ch: ubyte^CPU.A)

fun sysGrowMem^0x0921(newPages: ubyte^CPU.A): bool

fun sysExecReu^0x0924(bank: ubyte^CPU.A, prio: ubyte^CPU.X): ubyte^CPU.A

fun sysAllocHires^0x0927(): bool

fun sysAcquireDisplay^0x092a(): bool

fun sysReleaseDisplay^0x092d()
