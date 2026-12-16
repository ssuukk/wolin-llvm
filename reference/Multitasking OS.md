## REU-backed multitasking OS (`wolin.os`)

`package wolin.os` provides a `pico]OS`-inspired preemptive and cooperative
multitasking kernel for the Commodore 64 with a RAM Expansion Unit (1700 /
1764 / 1750 / Ultimate 64 / VICE `-reu`).

Build OS programs with `--os` (which links `stdlib/link/c64-os.ld` and enables
`--stack-interp`), or set `os: true` in a `wolin-build` YAML file:

```yaml
name: multitask_os.kt
os: true
```

### How REU active-slice context swapping works

Every task runs at the **same C64 addresses**: full 256-byte hardware stack
(`$0100-$01FF`), 32 bytes of LLVM-MOS imaginary registers (`$0002-$0021`),
LLVM-MOS static-stack frames (`.zp.noinit` and `.noinit`), and a shared 2 KiB
soft-stack window (`$C800-$CFFF`).

Each task owns a 4 KiB (`0x1000`-byte), 256-byte-aligned REU slot (defaulting
to REU Bank 1, `$010000-$01FFFF`, leaving Bank 0 free for `c64.reu.reuScratch`
and `wolin/reu_heap.kt`):

```
slot + $0000..$00FF  (256 B)   HW stack mirror     (active: $0101+S .. $01FF)
slot + $0100..$011F  ( 32 B)   __rc0..__rc31       (fixed 32 B)
slot + $0120..$01FF  (224 B)   .zp.noinit mirror   (LLVM-MOS ZP static frames)
slot + $0200..$07FF  (1536 B)  .noinit mirror      (LLVM-MOS RAM static frames)
slot + $0800..$0FFF  (2048 B)  Soft stack mirror   (active: __rs0 .. $D000)
```

On every context switch (`osYield`, blocking wait, or CIA1 Timer A tick), the
driver-emitted 6502 switcher (`OsSwitchRuntime`):

1. `STASH`es only the **active** slices of the outgoing task's HW stack and
   soft stack plus `__rc0..__rc31`, `.zp.noinit`, and `.noinit` (skipping any
   zero-length slice, since REC length `0` means 65,536 bytes).
2. Checks `softLen <= 2048` and invokes `osPanic(OsError.STACK_OVERFLOW)` if a
   task exceeded its 2 KiB soft stack.
3. Resets `S = $FF` and `__rs0 = $D000` to a clean scratchpad and calls the
   pure-Wolin O(1) priority scheduler `osSchedule()`.
4. `FETCH`es the incoming task's slices (`__rc0..__rc31` first so incoming
   `__rs0` is restored before fetching the soft stack) and resumes via `rti`.

Because `.zp.data` and `.zp.bss` are **never swapped**, shared globals (and
LTO-promoted globals) stay shared across all tasks, while `.zp.noinit` and
`.noinit` stay task-private — keeping LLVM-MOS `-O2` LTO static-stack codegen
both fast and reentrant.

Unswapped switcher scratch uses Commodore's 4 free zero-page bytes
(`$00FB-$00FE`) and 2 bytes of free page-2 RAM (`$02A7-$02A8`), leaving the
full `$0002-$008F` region to LLVM-MOS and `$0090-$00FA` to the C64 KERNAL.

### Cycle budget (1 MHz PAL C64, 19,656 cycles / 50 Hz frame)

- **Non-switching timer tick (fast path):** ~45–60 cycles (~0.3% of a frame).
- **Full context switch (~200 B active context):** ~620–810 cycles (~0.6–0.8 ms,
  ~3–4% of a frame), vs. ~5,600 cycles for pure-6502 byte copying.

### Kernel API (`stdlib/wolin/os/kernel.kt`)

- **Limits & enums:** `MAX_TASKS = 16`, `TASK_NONE = 0xff`,
  `NUM_PRIORITIES = 8` (`0` = idle task, `1..7` = app priorities),
  `TASK_SLOT_SIZE = 4096`, `TaskState`, `OsError`, `WaitResult`.
- `osInit(reuBase: udword = 0x010000, useKernalIrq: bool = true, tickLatch: uword = DEFAULT_TICK_LATCH_PAL, quantum: ubyte = 2, turbo: bool = true): bool` —
  probes the REU at `reuBase` (must be 4 KiB aligned), initializes TCBs and
  ready queues, selects either KERNAL-compatible `$0314` (`$01 = $36`,
  default) or all-RAM hardware `$FFFE` (`$01 = $35`) IRQ dispatch, and when
  `turbo = true` enables Ultimate 64 48 MHz turbo mode (badlines disabled) by
  writing `TurboEnableWrite.MENU` (`$01`) to `$D030` and
  `TurboSpeedU64.MHZ_48 | TurboBadline.DISABLED` (`$8F`) to `$D031` (activates
  under both *Turbo Enable Bit* and *U64 Turbo Registers* menu modes; harmless
  no-op on stock C64 / VICE; pass `turbo = false` to stay at 1 MHz or avoid
  touching `$D030` on a C128).
- `osSpawn(entryAddr: uword, arg: uword = 0, prio: ubyte = 1): ubyte` —
  allocates a free TCB (`0..15`, or `TASK_NONE` if full), initializes its REU
  frame with `arg` in `A/X` and `osTaskExit - 1` as return address, and
  enqueues it `READY`.
- `osStart()` — spawns the priority-0 idle task, configures CIA1 Timer A,
  installs the IRQ vector, and launches the highest-priority task (never
  returns).
- `osYield()`, `osSleep(ticks: uword)`, `osTaskExit()`, `osTicks(): uword`,
  `osCurrentTask(): ubyte`.
- `osLock()`, `osUnlock()`, `inline fun osCritical(body: () -> unit)` —
  nestable IRQ-masked critical sections.
- `osSetPanicHandler(handler: uword)`, `osLastPanicCode(): ubyte`,
  `osPanic(code: ubyte)`.
- **Process-window swap (Phase 2):** `PROC_RESIDENT = 0`,
  `OS_PROC_WINDOW_BASE = 0x5000`, `OS_SYSCALL_TABLE_BASE = 0x0900`, and
  `osSetTaskProcess(tid, procBank, baseHi, pages): bool` associate a task with
  a REU-backed RAM window (`$5000-$C7FF`, 30 KiB, in `procBank`). When switching
  between tasks with different `procBank`s, `OsSwitchRuntime` swaps the window
  and the 64-byte process ZP (`$0050-$008F` ↔ `procBank:$0120`); resident
  threads (`0`) and threads sharing the same `procBank` skip both in ~12
  cycles. See `../docs/superpowers/specs/2026-12-15-reu-process-swapping-design.md`.

### Phase 2: resident kernel, `.wproc` processes, and hires UI

- **Profiles:** `--os` (legacy single-image OS), `--os-kernel`
  (`stdlib/link/c64-os-kernel.ld`: ZP `$0022-$004F`, RAM `$0801-$4FFF`, syscall
  jump table at `$0900`, kernel text from `$0980`), `--os-proc`
  (`stdlib/link/c64-os-proc.ld`: ZP `$0050-$008F`, `.wproc` header at `$5000`,
  code at `$5010`, window `$5000-$C7FF`), and `--os-proc-hires`
  (`stdlib/link/c64-os-proc-hires.ld`: adds VIC bank 2 screen `$8000-$83FF` and
  bitmap `$A000-$BFFF`, flags bit 2). All enable `--stack-interp`.
- **Resident system tasks** are linked into the kernel image with `procBank = 0`
  and switch only task-state slices (no code/data window swap). **Process tasks**
  live in a dedicated 64 KiB REU bank, are linked at fixed `$5000`, and switch
  by DMA-swapping their window + process ZP.
- **Fixed syscall ABI (`$0900-$092D`):** `stdlib/wolin/os/syscalls.kt` declares
  `sysYield`, `sysSleep`, `sysExit`, `sysTicks`, `sysCurrentTask`,
  `sysSpawnThread`, `sysSend`, `sysRecv(mboxId, out msg): bool`,
  `sysSemWait`, `sysSemSignal`, `sysPrintCh`, `sysGrowMem` (grow-only, max 120
  pages), `sysExecReu`, `sysAllocHires`, `sysAcquireDisplay`, and
  `sysReleaseDisplay`. `OsSyscallRuntime.kt` emits the 3-byte JMP table and
  A/X/Y/carry marshalling stubs; kernel helpers live in
  `stdlib/wolin/os/syscall_impl.kt`.
- **Loader (`stdlib/wolin/os/loader.kt`):** `osAllocProcBank()` /
  `osFreeProcBank(bank)` manage first-free REU banks `2..maxBank-1` (banks 0/1
  reserved);   `osLoadProcessFromReu(bank, prio)` validates the 16-byte `"WP"`
  header, seeds ZP mirror/color shadow/bss, and spawns the entry task;
  `osLoadProcessFromFile(bank, nameAddr, nameLen, prio, dev)` loads a PRG
  `.wproc` from disk via KERNAL LOAD, preserving an active process window and
  rejecting truncated images. A bank is freed when its last thread exits
  (`osTaskExit`).
- **Hires UI:** a process holding display ownership and with at least 112
  swapped pages calls `sysAllocHires()` to program VIC bank 2. Screen/bitmap
  live in the process window and swap automatically; the 1 KiB color shadow at
  process bank `+$0160` is saved/restored on foreground switches.
- **`.wproc` file format:** 2-byte load address `$5000` followed by header at
  `$5000` (magic `WP`, ABI 1, flags, entry, loadEnd, memEnd, zpDataLma/sizes)
  and code at `$5010`. Process images do not re-bank `$01` and discard the
  C64 lowercase-constructor `.init.250`, so they work in both KERNAL-IRQ and
  all-RAM IRQ modes.

### Synchronization & IPC (`sync.kt`, `mailbox.kt`)

- **`Semaphore`:** `init(initial = 0)`, `tryWait(): bool`,
  `wait(timeout = 0): bool`, `signal()`.
- **`Mutex`:** `init()`, `tryLock(): bool`, `lock()`, `unlock()`, plus
  top-level `inline fun osWithLock(var mutex: Mutex^, body: () -> unit)` with
  `defer`-guaranteed unlock on early/non-local `return`.
- **`EventFlags`:** `init()`, `get(): uword`, `clear(mask)`, `set(mask)`,
  `waitAny(mask, clearOnExit = false, timeout = 0): uword`,
  `waitAll(mask, clearOnExit = false, timeout = 0): uword`.
- **`Mailbox`:** 16-entry `uword` ring buffer with `init()`, `count()`,
  `trySend(msg)`, `send(msg, timeout = 0)`, `tryRecv(var msg: uword^)`,
  `recv(var msg: uword^, timeout = 0)`, `recvBlocking(): uword`.
- **KERNAL serialization:** `osKernalLock()`, `osKernalUnlock()`, and
  `inline fun osWithKernal(body: () -> unit)`.

### Rules for multitasking programs

1. **Never share stack pointers across tasks.** Because all tasks reuse
   `$C800-$CFFF`, never pass `addrOf(local)` to another task; share globals,
   C64 heap blocks (`own`/`Rc`/`heapAlloc`), or REU handles (`reuOwn`).
2. **Serialize KERNAL & screen I/O with `osWithKernal { ... }`.** The C64
   KERNAL (`chrout`, `print`, `printAt`, `getin`, IEC/Meatloaf) is not
   reentrant.
3. **Use `--os` (or `--stack-interp`)** when formatting `"${expr}"` strings
   across tasks so interpolation buffers live on each task's soft stack instead
   of shared static `.bss`.
4. **Reserve the OS REU bank when combining `wolin.os` with `wolin/reu_heap.kt`.**
   Call `reuHeapInit()` first (it probes REU banks for wraparound), reserve the
   OS's 64 KiB bank in the shared BAM, and then call `osInit()`:

   ```kotlin
   reuHeapInit()
   reuReserveBlocks(256, OS_REU_SLOT_BLOCKS)   // reserve Bank 1 ($010000-$01FFFF)
   osInit(reuBase = 0x010000)
   ```

   Also do not block (`osSleep`/`wait`) while holding an explicit
   `reuRead`/`reuWrite` cache pin so tasks cannot starve the shared 8-slot REU
   cache.

See `../examples/multitask_os.kt` for a complete 4-task C64 screen demo.
