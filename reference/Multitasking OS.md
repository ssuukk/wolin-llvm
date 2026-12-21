## REU-backed multitasking OS (`wolin.os` + `wolin.gui`)

`package wolin.os` provides a `pico]OS`-inspired preemptive and cooperative
multitasking kernel for the Commodore 64 with a RAM Expansion Unit (1700 /
1764 / 1750 / Ultimate 64 / VICE `-reu`).

> **Current status (2026-12-17):**
> - **Current graphical OS (`wolin.gui`):** built with `--os-gui-kernel` and
>   `--os-gui-proc`. **No C64 KERNAL or BASIC ROM at runtime** (`$01 = $35`
>   throughout), hardware IRQ at `$FFFE`, VIC Bank 3 320×200 hires, resident
>   microkernel (`$0801-$5FFF`) plus standalone `gui_server.wproc` display
>   server in REU Bank 5, and no-KERNAL IEC/JiffyDOS loading via the
>   `c64-nokernal` bridge (`tools/c64-iec-bridge`). See
>   `../docs/superpowers/specs/2026-12-17-hires-gui-os-design.md` and
>   `../examples/gui_os/`.
> - **Legacy/raw OS profiles (`--os`, `--os-kernel`, `--os-proc`,
>   `--os-proc-hires`):** the original `wolin.os` single-image and
>   process-window profiles. These remain supported and may optionally use
>   KERNAL IRQ (`$01 = $36`) or KERNAL `LOAD`; KERNAL references in the
>   "Phase 2" sections below describe those legacy profiles unless explicitly
>   marked as the current GUI OS.

Build legacy OS programs with `--os` (which links `stdlib/link/c64-os.ld` and
enables `--stack-interp`), or set `os: true` in a `wolin-build` YAML file:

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
  legacy default) or all-RAM hardware `$FFFE` (`$01 = $35`, always used by
  `--os-gui-kernel`) IRQ dispatch, and when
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

- **Profiles:** legacy `--os` (single-image OS), legacy `--os-kernel`
  (`stdlib/link/c64-os-kernel.ld`: ZP `$0022-$004F`, RAM `$0801-$4FFF`, syscall
  jump table at `$0900`, kernel text from `$0980`), legacy `--os-proc`
  (`stdlib/link/c64-os-proc.ld`: ZP `$0050-$008F`, `.wproc` header at `$5000`,
  code at `$5010`, window `$5000-$C7FF`), and legacy `--os-proc-hires`
  (`stdlib/link/c64-os-proc-hires.ld`: adds VIC bank 2 screen `$8000-$83FF` and
  bitmap `$A000-$BFFF`, flags bit 2). Current GUI profiles are
  `--os-gui-kernel` (`stdlib/link/c64-gui-kernel.ld`, `$01 = $35`,
  microkernel `$0801-$5FFF`, VIC Bank 3) and `--os-gui-proc`
  (`stdlib/link/c64-gui-proc.ld`, header `$6000`, code `$6010`, window
  `$6000-$BFFF`, flags bit 3). All enable `--stack-interp`.
- **Resident system tasks** are linked into the kernel image with `procBank = 0`
  and switch only task-state slices (no code/data window swap). **Process tasks**
  live in a dedicated 64 KiB REU bank, are linked at fixed `$5000`, and switch
  by DMA-swapping their window + process ZP.
- **Fixed syscall ABI (`$0900-$092D`, plus GUI vectors `$0930-$095D`):**
  `stdlib/wolin/os/syscalls.kt` declares
  `sysYield`, `sysSleep`, `sysExit`, `sysTicks`, `sysCurrentTask`,
  `sysSpawnThread`, `sysSend`, `sysRecv(mboxId, out msg): bool`,
  `sysSemWait`, `sysSemSignal`, `sysPrintCh`, `sysGrowMem` (grow-only, max 120
  pages), `sysExecReu`, `sysAllocHires`, `sysAcquireDisplay`, and
  `sysReleaseDisplay`. `OsSyscallRuntime.kt` emits the 3-byte JMP table and
  A/X/Y/carry marshalling stubs; kernel helpers live in
  `stdlib/wolin/os/syscall_impl.kt`.
- **Loader (`stdlib/wolin/os/loader.kt`):** `osAllocProcBank()` /
  `osFreeProcBank(bank)` manage first-free REU banks from `__osProcMinBank()`
  upward (legacy: banks `2..maxBank-1`; GUI kernel: min bank `5`), with
  banks 0/1 reserved; `osLoadProcessFromReu(bank, prio)` validates the 16-byte
  `"WP"` header, seeds ZP mirror/color shadow/bss, and spawns the entry task.
  Legacy `osLoadProcessFromFile(bank, nameAddr, nameLen, prio, dev)` loads a
  PRG `.wproc` via **KERNAL LOAD** (temporarily maps `$01 = $36`); GUI kernels
  instead use `wolin.gui.osLoadGuiProcessFromIec()` backed by the no-KERNAL
  `c64-iec-bridge` and keep `$01 = $35` throughout. A bank is freed when its
  last thread exits (`osTaskExit`).
- **Legacy Hires UI (`--os-proc-hires`):** a process holding display ownership
  and with at least 112 swapped pages calls `sysAllocHires()` to program VIC
  bank 2. Screen/bitmap live in the process window and swap automatically; the
  1 KiB color shadow at process bank `+$0160` is saved/restored on foreground
  switches.
- **Current GUI Hires UI (`--os-gui-kernel` / `--os-gui-proc`):** VIC Bank 3
  screen/bitmap sprites are owned by the resident OS (`$C000/$E000`) and are
  **never** part of the swapped process window; see the `wolin.gui` section
  below.
- **Legacy `.wproc` file format:** 2-byte load address `$5000` followed by
  header at `$5000` and code at `$5010`. Process images do not re-bank `$01`
  and discard the C64 lowercase-constructor `.init.250`, so they work in both
  KERNAL-IRQ and all-RAM IRQ modes. Current GUI `.wproc` uses load address
  `$6000`, header `$6000`, code `$6010` (see below).

#### Legacy Phase 2 memory map (`--os-kernel` / `--os-proc`, KERNAL-capable)

```
$0002-$0021  rc0..rc31          per task (Bank 1 slot +$0100)
$0022-$004F  kernel ZP          resident (.zp.data/.zp.bss/.zp.noinit)
$0050-$008F  process ZP         per process (bank +$0120)
$0090-$00FA  KERNAL ZP          preserved ($01 = $36)
$00FB-$00FE  switcher ZP        unswapped scratch
$0100-$01FF  HW stack           per task (Bank 1 slot)
$02A7-$02A8  switcher temp      unswapped scratch
$02B0-$02FF  syscall scratch    $02B0..$02B5 args/results; $02B6 file-loader P save
$033C-$03FB  tape buffer        free
$0400-$07FF  text screen        shared console (VIC bank 0)
$0801-$08FF  BASIC header/boot  resident
$0900-$097F  syscall vectors    16 x 3-byte JMP (padded to $0980)
$0980-$4FFF  resident kernel    scheduler, switcher, IPC, loader, system tasks
$5000-$C7FF  process window     30 KiB, swapped per process bank (max 120 pages)
$C800-$CFFF  soft stack         active slice swapped per task (2 KiB)
$D000-$DFFF  I/O
$E000-$FFFF  KERNAL ROM ($01=$36) / RAM ($01=$35)
```

Process REU bank layout (`bank >= 2`, 64 KiB):

```
+$0120..$015F  64 B    process ZP mirror ($0050-$008F)
+$0160..$055F  1 KiB   hires color RAM shadow ($D800-$DBFF)
+$5000..$C7FF  30 KiB  process window mirror
```

Banks 0 (scratch/BAM) and 1 (16 task context slots) are reserved. Process
allocation scans banks `2..maxBank-1` first-free; the bank is freed when its
last thread exits.

#### `.wproc` header (`$5000`, 16 bytes)

| Offset | Size | Field | Meaning |
|---|---|---|---|
| `$5000` | 2 | `magic` | `'W'`, `'P'` (`0x57, 0x50`) |
| `$5002` | 1 | `abiVersion` | `1` |
| `$5003` | 1 | `flags` | bit 0 heap; bit 1 needs KERNAL; bit 2 hires UI |
| `$5004` | 2 | `entryAddr` | task entry (`_start`) |
| `$5006` | 2 | `loadEnd` | end of file-backed image bytes |
| `$5008` | 2 | `memEnd` | end of process memory, rounded to 256 B |
| `$500A` | 2 | `zpDataLma` | load address of `.zp.data` initializers |
| `$500C` | 1 | `zpDataSize` | `.zp.data` size (`0..64`) |
| `$500D` | 1 | `zpBssSize` | `.zp.bss` size |
| `$500E` | 2 | `reserved` | must be `0` |

Loader validation: file/KERNAL load address `$5000`; `entryAddr >= $5010`;
`$5010 <= loadEnd <= memEnd <= $C800`; `entryAddr < memEnd`;
`zpDataSize + zpBssSize <= 64`; if `zpDataSize > 0`,
`$5010 <= zpDataLma` and `zpDataLma + zpDataSize <= loadEnd`; hires flag
requires `memEnd >= $C000`; file image must be at least `loadEnd - $5000`
bytes (truncated files rejected).

> **GUI `.wproc` variant (`--os-gui-proc`):** same 16-byte header format, but
> placed at `$6000` with code at `$6010`, window `$6000-$BFFF`, 122-byte
> process ZP (`$0080-$00F9`), and `flags` bit 3 (`0x08`) set. Validation uses
> the linker-provided `__osProcWindowBase/End` and `__osProcZpSize()`;
> `osLoadProcessFromReu` enforces the bank floor `__osProcMinBank()` (Bank 5
> in the GUI kernel).

#### Loader API (`stdlib/wolin/os/loader.kt`)

- `osAllocProcBank(): ubyte` — first-free bank `2..maxBank-1` (0 on failure);
  `osFreeProcBank(bank: ubyte): bool` — free only if no threads attached.
- `osLoadProcessFromReu(bank: ubyte, prio: ubyte): ubyte` — bank already
  contains the image at `+$5000`; validates, seeds ZP mirror/color shadow/bss,
  spawns task, returns task ID or `TASK_NONE`.
- `osLoadProcessFromFile(bank: ubyte, nameAddr: uword, nameLen: ubyte, prio: ubyte = 2, dev: ubyte = 8): ubyte` —
  loads a PRG `.wproc` from IEC device via KERNAL `LOAD`, preserving any active
  process window/ZP, rejecting truncated files. Returns task ID or `TASK_NONE`.
- `osLoadLastError: ubyte` — last loader failure code: `0` ok, `1` invalid
  bank/ownership, `2` KERNAL load error, `3` image end past `$C800`, `4` header
  validation, `5` truncated image, `6` spawn failure.
- `sysExecReu(bank, prio)` wraps `osLoadProcessFromReu`; success transfers bank
  ownership to the new process, failure leaves ownership with the caller (which
  can retry or call `osFreeProcBank`).

#### Syscall ABI (`stdlib/wolin/os/syscalls.kt`)

| Vector | Declaration |
|---|---|
| `$0900` | `sysYield()` |
| `$0903` | `sysSleep(ticks: uword^CPU.AX)` |
| `$0906` | `sysExit()` |
| `$0909` | `sysTicks(): uword^CPU.AX` |
| `$090C` | `sysCurrentTask(): ubyte^CPU.A` |
| `$090F` | `sysSpawnThread(entryAddr: uword^CPU.AX, prio: ubyte^CPU.Y): ubyte^CPU.A` |
| `$0912` | `sysSend(mboxId: ubyte^CPU.Y, msg: uword^CPU.AX): bool` |
| `$0915` | `sysRecv(mboxId: ubyte^CPU.Y, out msg: uword^CPU.AX): bool` |
| `$0918` | `sysSemWait(semId: ubyte^CPU.A): bool` |
| `$091B` | `sysSemSignal(semId: ubyte^CPU.A)` |
| `$091E` | `sysPrintCh(ch: ubyte^CPU.A)` |
| `$0921` | `sysGrowMem(newPages: ubyte^CPU.A): bool` (grow-only, `<= 120`) |
| `$0924` | `sysExecReu(bank: ubyte^CPU.A, prio: ubyte^CPU.X): ubyte^CPU.A` |
| `$0927` | `sysAllocHires(): bool` |
| `$092A` | `sysAcquireDisplay(): bool` |
| `$092D` | `sysReleaseDisplay()` |

`bool` returns use Carry. `sysSpawnThread`/`sysExecReu` return `TASK_NONE`
(`0xFF`) on failure. `sysAllocHires` requires display ownership, a process
task (`procBank != 0`), and at least 112 swapped pages. Syscall stubs save and
restore all 32 LLVM-MOS imaginary registers (`$0002-$0021`) around each kernel
helper call, so user code may keep live values in ZP across syscalls.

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
- **Legacy KERNAL serialization:** `osKernalLock()`, `osKernalUnlock()`, and
  `inline fun osWithKernal(body: () -> Unit)` (legacy profiles only; GUI
  profiles do not map KERNAL ROM).
- **GUI IEC serialization:** `guiIecMutex` inside `wolin.gui.iec_io` serializes
  all `c64-iec-bridge` bus operations and applies the 1 MHz turbo guard.
- **GUI staging lock:** `guiBatchMutex` (`sysGuiBatchLock/Unlock`) serializes
  construction/submission of `guiSysBatchBuf`.

### Rules for multitasking programs

1. **Never share stack pointers across tasks.** Because all tasks reuse
   `$C800-$CFFF`, never pass `addrOf(local)` to another task; share globals,
   C64 heap blocks (`own`/`Rc`/`heapAlloc`), or REU handles (`reuOwn`).
2. **Legacy profiles: serialize KERNAL & screen I/O with `osWithKernal { ... }`.**
   The C64 KERNAL (`chrout`, `print`, `printAt`, `getin`, IEC/Meatloaf) is not
   reentrant. **Current GUI profiles (`--os-gui-*`) have no KERNAL ROM:** use
   `wolin.gui.iec_io` (`guiIec*` / `osLoadGuiProcessFromIec`) for IEC/Meatloaf,
   and never call KERNAL vectors.
3. **Use `--os` / `--os-gui-*` (or `--stack-interp`)** when formatting
   `"${expr}"` strings across tasks so interpolation buffers live on each task's
   soft stack instead of shared static `.bss`.
4. **GUI apps: serialize `guiSysBatchBuf` access.** `GuiWindow.open/draw/menuBar`
   already use `sysGuiBatchLock/Unlock`; raw code writing `$0300-$04FF` must
   bracket staging + RPC with the same pair to avoid cross-app batch crosstalk.
5. **Reserve the OS REU bank when combining `wolin.os` with `wolin/reu_heap.kt`.**
   Legacy `--os`: call `reuHeapInit()` first (it probes REU banks for
   wraparound), reserve the OS's 64 KiB bank in the shared BAM, then call
   `osInit()`. GUI profiles reserve Bank 0 (heap BAM/scratch), Bank 1 (task
   slots), Banks 2..4 (12 window surfaces), Bank 5 (display server), and Banks
   6+ for `.wproc` apps.

   ```kotlin
   reuHeapInit()
   reuReserveBlocks(256, OS_REU_SLOT_BLOCKS)   // reserve Bank 1 ($010000-$01FFFF)
   osInit(reuBase = 0x010000)
   ```

   Also do not block (`osSleep`/`wait`) while holding an explicit
   `reuRead`/`reuWrite` cache pin so tasks cannot starve the shared 8-slot REU
   cache.

### Current no-KERNAL graphical OS (`wolin.gui`)

The current graphical OS is built from `--os-gui-kernel` (resident microkernel)
plus `--os-gui-proc` (standalone display server and user apps). It **never uses
the C64 KERNAL or BASIC ROM**: `$01 = $35` from boot, hardware IRQ at `$FFFE`,
no `$0314` vector, and no KERNAL `LOAD`/`CHROUT`.

#### Architecture

- **Resident microkernel (`kernel.prg`, `$0801-$5FFF`):**
  `wolin.os` scheduler/switcher, 50 Hz Input Driver (`prio 6`, CIA1 keyboard
  matrix + 1351 mouse + Joystick Port 2 fallback + ±1 LSB ADC jitter deadzone),
  hardware Sprite 0/1 cursor, `GuiEvent` queues, GUI RPC bridge, kernel task/REU
  snapshot syscalls, and no-KERNAL IEC service (`wolin.gui.iec_io`).
- **Display Server (`gui_server.wproc`, REU Bank 5, `$6000-$BFFF`, `prio 5`):**
  standalone `.wproc` owning window table/z-order, 8×8 cell-snapped windows,
  title bars/close gadgets, Top Menu Bar + dropdowns, resident 864-byte
  proportional/monospace font, 2D draw-batch engine, zero-copy REU→VIC span
  compositor, the server-owned `W -> Task Info` popup (auto-refreshes every
  3 s), and the `W -> Launcher` popup. Communicates with the microkernel via
  synchronous RPC (`$02C4-$02CB` header + `$0300-$04FF` staging buffer) and
  server syscalls `$0948-$0951`.
- **GUI apps (`.wproc`, REU Banks 6+, `prio 1..3`):** linked with
  `--os-gui-proc` at `$6000`, block in `guiWaitEvent(ev, timeout)` loops, and
  use the client toolkit in `stdlib/wolin/gui/client/` (`GuiWindow`,
  `DrawBatch`, `MenuBarBuilder`, `Label`, `Button`, `CheckBox`, `TextBox`,
  `ListView`, `Canvas`). `TextBox` supports cursor `LEFT`/`RIGHT`, mid-string
  insert, and `BACKSPACE`; Wolin `a"..."` ASCII literals, receiver lambdas,
  and named-field struct constructors are used throughout.
- **VIC Bank 3 hires (`$C000-$FFFF`):** screen matrix `$C000-$C3FF` (40×25
  fg/bg cells), sprites `$C400-$C7FF`, bitmap `$E000-$FF3F`, vectors
  `$FFFA-$FFFF`; VIC Bank 3 is outside every `.wproc` window, so process swaps
  never touch or flicker the display.
- **No-KERNAL IEC / Meatloaf (`tools/c64-iec-bridge`):** selectively adapted
  from `c64-nokernal` as `libc64_iec_bridge.a` (JiffyDOS-aware). Serialized by
  `guiIecMutex`; each IEC transfer temporarily drops Ultimate 64 turbo to
  1 MHz with badlines enabled, then restores the caller's turbo setting.
  Public helpers live in `stdlib/wolin/gui/iec_io.kt`: `guiIecInit`,
  `guiIecAnyDevice`, `guiIecOpen/Read/Write/Close`, `guiIecCommand`,
  `guiIecReadStatus`, `guiIecReadToReu`, `guiMeatloafFetchToReu`, and
  `osLoadGuiProcessFromIec` (streams a PRG `.wproc` directly into a newly
  allocated REU bank, preserving `$01 = $35` and the active `$6000-$BFFF`
  process window).
- **UTF-8 everywhere (no PETSCII conversion):** Wolin GUI OS operates strictly
  in UTF-8 end-to-end. The REU-backed `WFN1` system font (`SYSFONT`) renders
  UTF-8 directly, and Meatloaf is switched into `UTF8:1` mode at boot (`boot.kt`)
  so Meatloaf I/O — filenames, directory listings, URLs, and full-mode HTTP
  `j`/`hq` query responses — is delivered directly in UTF-8 without PETSCII
  conversion.

#### Current GUI memory map

```text
$0002-$0021  __rc0..__rc31       swapped per task (Bank 1 slot +$0100)
$0022-$007F  Resident kernel/GUI ZP (94 B; .zp.data/.zp.bss/.zp.noinit)
$0080-$00F9  Process ZP          swapped per process (122 B; bank +$0120)
$00FB-$00FE  OsSwitchRuntime ZP  unswapped scratch
$0100-$01FF  HW stack            active slice swapped per task
$0200-$02A6  Input/cursor state  resident driver state
$02A7-$02A8  OsSwitchRuntime tmp unswapped scratch
$02B0-$02B5  Syscall args/results
$02B8-$02BF  Client GuiEvent exchange buffer ($02D0-$02D7 server copy)
$02C4-$02CB  Microkernel <-> Display Server RPC header
$0300-$04FF  GUI staging buffer  512 B; guarded by guiBatchMutex
$0500-$063F  GUI cell-row draw cache (320 B)
$0640-$075F  Window titles        12 x 24 B
$0760-$07DC  Dirty-cell bitmask   125 B (40x25 bits)
$0801-$08FF  BASIC boot stub/init sets $01=$35 and turbo then jumps to kernel
$0900-$092F  Kernel syscall vectors (16 x 3-byte JMP)
$0930-$097F  GUI/IO syscall vectors (26 x 3-byte JMP slots; $0930-$095D used)
$0980-$5FFF  Resident microkernel (~21.5 KiB)
$6000-$BFFF  24 KiB process window (Bank 5 server, Banks 6+ apps)
$C000-$C3FF  VIC Bank 3 screen matrix (40x25 color cells + sprite ptrs)
$C400-$C7FF  VIC Bank 3 sprites (cursor, hourglass, I-beam)
$C800-$CFFF  Active task soft stack (2 KiB, swapped)
$D000-$DFFF  VIC-II / SID / CIA / REU / U64 turbo I/O
$E000-$FF3F  VIC Bank 3 hires bitmap (320x200 direct R/W)
$FFFA-$FFFF  Hardware NMI / RESET / IRQ ($FFFE = __osTickIrqHw)
```

GUI REU bank layout (window `winId` `0..11`, 12 windows max):

```text
Bank 0       scratch + reu_heap BAM
Bank 1       16 x 4 KiB task context slots
Banks 2..4   12 x 16 KiB window surfaces:
               bank = 2 + (winId >> 2), base = (winId & 3) << 14
               +$0000  client bitmap (cell-row layout)
               +$2000  client color cells
               +$2400  per-window menu data
Bank 5       gui_server.wproc ($6000-$BFFF)
Banks 6+     user GUI .wproc apps (24 KiB window + 122 B ZP mirror at +$0120)
```

#### GUI syscall ABI (`$0930-$095D`)

| Vector | Declaration |
|---|---|
| `$0930` | `sysGuiCreateWindow(arg: uword^CPU.AX, flags: ubyte^CPU.Y): ubyte^CPU.A` |
| `$0933` | `sysGuiDestroyWindow(winId: ubyte^CPU.A)` |
| `$0936` | `sysGuiWaitEventRaw(timeout: uword^CPU.AX): bool` |
| `$0939` | `sysGuiPollEventRaw(): bool` |
| `$093C` | `sysGuiPostUserEvent(targetTid: ubyte^CPU.Y, param: uword^CPU.AX): bool` |
| `$093F` | `sysGuiDraw(winId: ubyte^CPU.Y, len: uword^CPU.AX): bool` |
| `$0942` | `sysGuiSetMenu(winId: ubyte^CPU.Y, len: uword^CPU.AX): bool` |
| `$0945` | `sysGuiMeasureText(len: ubyte^CPU.A, style: ubyte^CPU.Y): uword^CPU.AX` |
| `$0948` | `sysGuiServerWait(): ubyte^CPU.A` |
| `$094B` | `sysGuiServerPopInput(): bool` |
| `$094E` | `sysGuiServerReply()` |
| `$0951` | `sysGuiServerPostApp(targetTid: ubyte^CPU.Y): bool` |
| `$0954` | `sysGuiTaskInfo(taskId: ubyte^CPU.A): uword^CPU.AX` (`A=(prio<<4)|state`, `X=procBank`) |
| `$0957` | `sysGuiMemInfo(kind: ubyte^CPU.A): uword^CPU.AX` (`0` total REU banks, `1` used proc banks, `2` free proc banks) |
| `$095A` | `sysGuiBatchLock()` (locks resident `guiSysBatchBuf`) |
| `$095D` | `sysGuiBatchUnlock()` |

`GuiWindow.open()`, `draw()`, and `menuBar()` hold `sysGuiBatchLock` /
`sysGuiBatchUnlock` around staging-buffer construction and the RPC. This is
required because `$0300-$04FF` is shared by all preempting apps; without it one
app can overwrite another's in-progress batch and flush mixed commands to its
own window surface.

#### ASCII keyboard map (`stdlib/wolin/gui/input_driver.kt`)

The 50 Hz CIA1 matrix driver decodes physical C64 keys (via `guiKbdDecode`) to
standard printable ASCII (`0x20..0x7E`, matching the 96-glyph resident
proportional font in `stdlib/wolin/gui/font_data.kt`) and `GuiKey` control
codes delivered in `GuiEvent.param.lo` (`KEY_DOWN` / `KEY_UP`). Modifier bits
are reported in `GuiEvent.mods` (`GuiMod.SHIFT = 0x04`, `GuiMod.CTRL = 0x08`,
`GuiMod.CBM = 0x10`, alongside `GuiMod.LMB = 0x01` and `GuiMod.RMB = 0x02`).

- **Letters (`A`–`Z`):** unshifted lowercase `a`–`z` (`0x61..0x7A`), `Shift` uppercase `A`–`Z` (`0x41..0x5A`).
- **Digits (`1`–`9`, `0`):**

| C64 key | Unshifted | `Shift` | `C=` |
|---|---|---|---|
| `1` | `1` (`0x31`) | `!` (`0x21`) | — |
| `2` | `2` (`0x32`) | `"` (`0x22`) | — |
| `3` | `3` (`0x33`) | `#` (`0x23`) | — |
| `4` | `4` (`0x34`) | `$` (`0x24`) | — |
| `5` | `5` (`0x35`) | `%` (`0x25`) | — |
| `6` | `6` (`0x36`) | `&` (`0x26`) | — |
| `7` | `7` (`0x37`) | `'` (`0x27`) | `` ` `` (`0x60`) |
| `8` | `8` (`0x38`) | `(` (`0x28`) | — |
| `9` | `9` (`0x39`) | `)` (`0x29`) | — |
| `0` | `0` (`0x30`) | `0` (`0x30`) | — |

- **Symbols & programming/JSON punctuation** (covers all 95 printable ASCII codes):

| C64 key | Unshifted | `Shift` | `C=` |
|---|---|---|---|
| `←` (left arrow, PETSCII `0x5F`) | `_` (`0x5F`) | `~` (`0x7E`) | `` ` `` (`0x60`) |
| `+` | `+` (`0x2B`) | `+` (`0x2B`) | — |
| `-` | `-` (`0x2D`) | `_` (`0x5F`) | `_` (`0x5F`) |
| `£` | `\` (`0x5C`) | `\|` (`0x7C`) | `\|` (`0x7C`) |
| `@` | `@` (`0x40`) | `{` (`0x7B`) | `` ` `` (`0x60`) |
| `*` | `*` (`0x2A`) | `}` (`0x7D`) | `}` (`0x7D`) |
| `↑` (up arrow, PETSCII `0x5E`) | `^` (`0x5E`) | `~` (`0x7E`) | `~` (`0x7E`) |
| `:` | `:` (`0x3A`) | `[` (`0x5B`) | `{` (`0x7B`) |
| `;` | `;` (`0x3B`) | `]` (`0x5D`) | `}` (`0x7D`) |
| `=` | `=` (`0x3D`) | `=` (`0x3D`) | — |
| `,` | `,` (`0x2C`) | `<` (`0x3C`) | — |
| `.` | `.` (`0x2E`) | `>` (`0x3E`) | — |
| `/` | `/` (`0x2F`) | `?` (`0x3F`) | — |
| `SPACE` | ` ` (`0x20`) | ` ` (`0x20`) | — |

*(Keys with `—` in the `C=` column fall through to their `Shift`/unshifted ASCII code.)*

- **Control, navigation & function keys (`GuiKey`):**

| C64 key | Unshifted | `Shift` |
|---|---|---|
| `INST/DEL` | `GuiKey.BACKSPACE` (`0x08`) | `GuiKey.BACKSPACE` (`0x08`) |
| `RETURN` | `GuiKey.RETURN` (`0x0D`) | `GuiKey.RETURN` (`0x0D`) |
| `RUN/STOP` | `GuiKey.ESC` (`0x1B`) | `GuiKey.ESC` (`0x1B`) |
| `CRSR U/D` | `GuiKey.DOWN` (`0x81`) | `GuiKey.UP` (`0x80`) |
| `CRSR L/R` | `GuiKey.RIGHT` (`0x83`) | `GuiKey.LEFT` (`0x82`) |
| `CLR/HOME` | `GuiKey.HOME` (`0x84`) | `GuiKey.HOME` (`0x84`) |
| `F1` / `F3` / `F5` / `F7` | `GuiKey.F1`..`F7` (`0x85..0x88`) | `GuiKey.F1`..`F7` (`0x85..0x88`) |

#### Graphical OS examples & build

- `sh examples/gui_os/build.sh` builds `kernel.prg`, `gui_server.prg`,
  `app_hello.prg`, `app_clock.prg`, `app_notes.prg`, `app_calc.prg`, packs
  `gui_os.reu` (Bank 5 server, Banks 6..9 fallback apps), and creates
  `disk.d64` (`HELLO`, `CLOCK`, `NOTES`, `CALC`) when `c1541` is available.
- Run in VICE with `-reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu`
  and either `-drive8type 1541 -drive8truedrive -8 examples/gui_os/disk.d64`
  (disk-loaded apps without KERNAL) or instant REU-only boot; full commands are
  in `examples/gui_os/README.md`.
- See `../examples/gui_os/` for the desktop demo and
  `../docs/superpowers/specs/2026-12-17-hires-gui-os-design.md` for design
  rationale.

See `../examples/multitask_os.kt` for a complete legacy `--os` 4-task C64
screen demo, `../examples/multiprocess_os/` for a resident legacy kernel plus
two disk-loaded `.wproc` processes communicating through `sysSend`/`sysRecv`,
and `../examples/gui_os/` for the current no-KERNAL 320×200 hires graphical OS
desktop (microkernel + display server + disk-loaded apps).
