## REU-backed multitasking OS (`wolin.os` + `wolin.gui`)

`package wolin.os` provides a `pico]OS`-inspired preemptive and cooperative
multitasking kernel for the Commodore 64 with a RAM Expansion Unit (1700 /
1764 / 1750 / Ultimate 64 / VICE `-reu`).

> **Current status:**
> - **Graphical OS (`wolin.gui`, `--os-gui-kernel` / `--os-gui-proc`):**
>   **No C64 KERNAL or BASIC ROM at runtime** (`$01 = $35` throughout), hardware
>   IRQ at `$FFFE`, VIC Bank 3 320×200 hires, resident microkernel
>   (`$0801-$5FFF`), standalone `.wproc` processes in the `$6000-$BFFF` window
>   (`gui_server.wproc` in REU Bank 5 + apps in Banks 6+), and no-KERNAL
>   IEC/JiffyDOS loading via the `c64-nokernal` bridge (`tools/c64-iec-bridge`).
>   See `../docs/superpowers/specs/2026-12-17-hires-gui-os-design.md` and
>   `../examples/gui_os/`.
> - **Single-image multitasking (`--os`):** lightweight single-PRG `wolin.os`
>   multitasking profile (`stdlib/link/c64-os.ld`, e.g. `examples/multitask_os.kt`)
>   supporting optional KERNAL IRQ (`$01 = $36`).

Build single-image multitasking programs with `--os` (which links
`stdlib/link/c64-os.ld` and enables `--stack-interp`), or set `os: true` in a
`wolin-build` YAML file:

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
- **Process-window swap:** `PROC_RESIDENT = 0`,
  `OS_PROC_WINDOW_BASE = 0x6000`, `OS_SYSCALL_TABLE_BASE = 0x0900`, and
  `osSetTaskProcess(tid, procBank, baseHi, pages): bool` associate a task with
  a REU-backed RAM window (`$6000-$BFFF`, 24 KiB, in `procBank`). When switching
  between tasks with different `procBank`s, `OsSwitchRuntime` swaps the window
  and the 122-byte process ZP (`$0080-$00F9` ↔ `procBank:$0120`); resident
  threads (`0`) and threads sharing the same `procBank` skip both in ~12
  cycles.

### Multiprocess kernel, `.wproc` processes, and syscall ABI

- **Profiles:** `--os` (single-image multitasking, `stdlib/link/c64-os.ld`),
  `--os-gui-kernel` (`stdlib/link/c64-gui-kernel.ld`: `$01 = $35`, ZP
  `$0022-$007F`, resident microkernel `$0801-$5FFF`, syscall jump tables at
  `$0900-$097F`, kernel text from `$0980`, VIC Bank 3 screen/bitmap at
  `$C000/$E000`), and `--os-gui-proc` (`stdlib/link/c64-gui-proc.ld`: ZP
  `$0080-$00F9`, `.wproc` header at `$6000`, code at `$6010`, window
  `$6000-$BFFF`, flags bit 3). All enable `--stack-interp`.
- **Resident system tasks** are linked into the kernel image with `procBank = 0`
  and switch only task-state slices (no code/data window swap). **Process tasks**
  live in a dedicated 64 KiB REU bank (`bank >= 5`), are linked at fixed
  `$6000`, and switch by DMA-swapping their window + process ZP.
- **Fixed syscall ABI (`$0900-$0926`, plus GUI vectors `$0930-$097D`):**
  `stdlib/wolin/os/syscalls.kt` declares
  `sysYield`, `sysSleep`, `sysExit`, `sysTicks`, `sysCurrentTask`,
  `sysSpawnThread`, `sysSend`, `sysRecv(mboxId, out msg): bool`,
  `sysSemWait`, `sysSemSignal`, `sysGrowMem`, and `sysExecReu` (`$091E` is a
  reserved 3-byte `RTS` slot preserving `$0921`/`$0924` ABI alignment).
  `OsSyscallRuntime.kt` emits the 3-byte JMP table and A/X/Y/carry marshalling
  stubs; kernel helpers live in `stdlib/wolin/os/syscall_impl.kt`.
- **Loader (`stdlib/wolin/os/loader.kt`):** `osAllocProcBank()` /
  `osFreeProcBank(bank)` manage first-free REU banks from `__osProcMinBank()`
  upward (min bank `5` in the GUI kernel; banks 0..4 reserved for kernel/REU
  slots/scratch); `osLoadProcessFromReu(bank, prio)` validates the 16-byte
  `"WP"` header, seeds the process ZP mirror and `.bss`, and spawns the entry
  task. Disk loading uses `wolin.gui.osLoadGuiProcessFromIec()` backed by the
  no-KERNAL `c64-iec-bridge`, keeping `$01 = $35` throughout. A bank is freed
  when its last thread exits (`osTaskExit`).
- **GUI Hires UI (`--os-gui-kernel` / `--os-gui-proc`):** VIC Bank 3
  screen/bitmap/sprites are owned by the resident OS (`$C000/$E000`) and are
  **never** part of the swapped process window; see the `wolin.gui` section
  below.
- **`.wproc` file format:** 2-byte load address `$6000`, followed by the
  16-byte header at `$6000` and resident image bytes up to `loadEnd`, optionally
  followed immediately by `reuExtSize` trailing REU extension bytes (`.reu_rodata`
  + `.ovl0`–`.ovl7`) loaded into `procBank:$C000..$FF7F`. Process images do not
  re-bank `$01` and discard the C64 lowercase-constructor `.init.250`.

#### `.wproc` header (`$6000`, 16 bytes)

| Offset | Size | Field | Meaning |
|---|---|---|---|
| `$6000` | 2 | `magic` | `'W'`, `'P'` (`0x57, 0x50`) |
| `$6002` | 1 | `abiVersion` | `1` |
| `$6003` | 1 | `flags` | bit 3 (`0x08`) GUI process (`$6000-$BFFF`); bit 4 (`0x10`) REU extension present at `procBank:$C000` |
| `$6004` | 2 | `entryAddr` | task entry (`_start`, `$6010`) |
| `$6006` | 2 | `loadEnd` | end of resident file-backed image bytes (`$6010..$C000`) |
| `$6008` | 2 | `memEnd` | end of swapped process window, rounded to 256 B (`ALIGN($B000 + maxOvlSize, 256)` when overlays are used) |
| `$600A` | 2 | `zpDataLma` | load address of `.zp.data` initializers |
| `$600C` | 1 | `zpDataSize` | `.zp.data` size (`0..122`) |
| `$600D` | 1 | `zpBssSize` | `.zp.bss` size |
| `$600E` | 2 | `reuExtSize` | byte length of trailing `.reu_rodata` + `.ovl0`–`.ovl7` payload (`0..16256`; must be `0` when `flags` bit 4 is clear) |

Loader validation uses the linker-provided `__osProcWindowBase` (`$6000`),
`__osProcWindowEnd` (`$C000`), `__osProcZpSize()` (`122`), and
`__osProcMinBank()` (`5`): `(flags & 0xe0) == 0`; if `(flags & 0x10) == 0`
then `reuExtSize == 0`, else `reuExtSize <= $3F80`; `entryAddr >= $6010`;
`$6010 <= loadEnd <= memEnd <= $C000`; `entryAddr < memEnd`;
`zpDataSize + zpBssSize <= 122`; if `zpDataSize > 0`,
`$6010 <= zpDataLma` and `zpDataLma + zpDataSize <= loadEnd`.

#### Loader API (`stdlib/wolin/os/loader.kt`)

- `osAllocProcBank(): ubyte` — first-free bank `__osProcMinBank()..maxBank-1`
  (0 on failure); `osFreeProcBank(bank: ubyte): bool` — free only if no threads
  attached.
- `osLoadProcessFromReu(bank: ubyte, prio: ubyte): ubyte` — bank already
  contains the image at `+$6000`; validates, seeds ZP mirror and `.bss`,
  spawns task, returns task ID or `TASK_NONE`.
- `osLoadLastError: ubyte` — last loader failure code: `0` ok, `1` invalid
  bank/ownership, `2` I/O load error, `3` image end past window end, `4` header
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
| `$091E` | *(reserved — `RTS`)* |
| `$0921` | `sysGrowMem(newPages: ubyte^CPU.A): bool` (grow-only, `<= 96`) |
| `$0924` | `sysExecReu(bank: ubyte^CPU.A, prio: ubyte^CPU.X): ubyte^CPU.A` |

`bool` returns use Carry. `sysSpawnThread`/`sysExecReu` return `TASK_NONE`
(`0xFF`) on failure. Syscall stubs save and restore all 32 LLVM-MOS imaginary
registers (`$0002-$0021`) around each kernel helper call, so user code may
keep live values in ZP across syscalls.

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
  title bars/close gadgets, Top Menu Bar (`Wolin` menu, app menus, right-aligned
  `Win` open-window switcher menu, and live `MM:SS` uptime clock), global
  Alt-Tab window cycling (`C= + Space` / `Ctrl + Space` forward, add `Shift`
  for reverse), REU-backed UTF-8 font rendering, 2D draw-batch engine, and
  zero-copy REU→VIC span compositor. Communicates with the microkernel via
  synchronous RPC (`$02C4-$02CB` header + `$0300-$04FF` staging buffer) and
  server syscalls `$0948-$0951`.
- **GUI apps (`.wproc`, REU Banks 6+, `prio 1..3`):** linked with
  `--os-gui-proc` at `$6000` and use the client toolkit in
  `stdlib/wolin/gui/client/`: `GuiWindow`, `DrawBatch`, `MenuBarBuilder`,
  `Label`, `Button`, `CheckBox`, `TextBox`, `ListView`, `ScrollBar`,
  `StatusBar`, `Canvas`, plus shared `fmt.kt` (bounded ASCII buffer and
  zero-padded date/time formatting), `iec_client.kt` (channel-2/channel-15
  staging, chunk reads, Meatloaf/UTF-8 probes, path joins, and consistent
  status/load-error messages), and `app_catalog.kt` (`GUI_APPS` const table
  shared by Launcher and Files). `StatusBar.setText/setStatusMsg/appendText/
  appendDec/appendBytes/clear` own status text mutation and enforce
  `maxChars`/64-byte bounds with NUL termination. `GuiWindow.eventLoop(timeout)`
  delivers a `GuiEventType.TIMER` event (`GuiEvent.isTimeout()`) when the wait
  expires; `app_clock`, `app_tasks`, and `app_timeprefs` use this form.
  `withBatch { ... }` scopes short `guiSysBatchLock` sections with `defer`.
  Vertical scrollbars share the server-side
  `GuiDrawOp.DRAW_SCROLLBAR` (`8`) primitive via `DrawBatch.scrollBar(...)` and
  `guiScrollBarClick(...)` (8-byte batch op rendering a 10 px Classic Mac
  scrollbar with pixel arrows, 50% dither track, and proportional thumb).
  `TextBox` supports cursor `LEFT`/`RIGHT`, mid-string insert, and `BACKSPACE`;
  Wolin `a"..."` ASCII literals, receiver lambdas, and named-field struct
  constructors are used throughout.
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
Bank 0       OS-owned layout (single owner per range; no overlaps):
               $0100-$20FF  reu_heap BAM (32 pages)
               $7E00-$7E3F  standalone file picker request block (64 B)
               $7E40-$7E7F  standalone file picker result block (64 B)
               $7F80-$7FDF  boot path scratch (96 B; PWD URL/dir written by BOOT,
                            read via guiIecOpBootPath / sysGuiIec BOOT_PATH)
               $8000-$99AF  SYSFONT payload: WFN1 font + 9 icons at $9800-$99AF
               $9A00-$9C0F  WKM1 keyboard map (528 B; KEYMAP_US/PL/DE)
               $9D00-$9FFF  WMD1 mouse driver slot (<=768 B; M1351/MJOY2/MAMIGA)
Bank 1       16 x 4 KiB task context slots
Banks 2..4   12 x 16 KiB window surfaces:
               bank = 2 + (winId >> 2), base = (winId & 3) << 14
               +$0000  client bitmap (cell-row layout)
               +$2000  client color cells
               +$2400  per-window menu data
Bank 5       gui_server.wproc ($6000-$BFFF resident + $C000+ code overlays)
Banks 6+     user GUI .wproc apps (64 KiB bank per app):
               +$0120..+$0199  (   122 B)  process ZP mirror ($0080-$00F9)
               +$0200..+$5FFF  (24,064 B)  private REU buffer Region A (23.5 KiB)
               +$6000..+$BFFF  (24,576 B)  swapped .wproc window (resident + $B000-$BFFF overlay slot)
               +$C000..+$FF7F  (16,256 B)  optional static REU ext (.reu_rodata + .ovl0-.ovl7)
                                           followed by private REU buffer Region B
```

Bank 0 is a fixed, single-owner map. Asset payloads must never overlap the
file-picker blocks or boot path scratch at `$7E00-$7FDF`; the heap BAM ends at
`$20FF` and SYSFONT starts at `$8000`. Any change to an asset size or Bank 0
address must keep the ranges above disjoint. `ReuBank0LayoutTest` guards the
overlap and production constants, and `ReuBank0BootPathRunTest` loads real
`SYSFONT`, `KEYMAP_US`, and `M1351` into Bank 0 and verifies the boot URL
survives.

The standalone picker protocol uses two 64-byte blocks in Bank 0:
`[0..1]` magic `'F','P'`, `[2]` mode or status, `[3]` device, `[4]` name
length, `[5..52]` filename bytes. `file_pick.kt` stages them through `$0300`
under `guiBatchMutex` and copies with direct REU DMA (`swapOut`/`swapIn`);
Write launches `PICKER`, polls the result block and task state, then consumes
the accepted filename.

#### Large App Buffers in Process REU (`stdlib/wolin/gui/client/reu_buf.kt`)

Do **not** call `reuHeapInit()` from a `--os-gui-proc` app (it formats Bank 0
and conflicts with OS bank ownership). Instead, link `stdlib/c64/reu.kt` and
`stdlib/wolin/gui/client/reu_buf.kt` (linked by default in
`examples/gui_os/build.sh`) to use the **~39.4 KiB (`40,320 B`) of private,
automatically reclaimed REU RAM** already inside every app's own 64 KiB bank
(`+$0200..+$5FFF` and `+$C000..+$FF7F`). When the `.wproc` header advertises a
static REU extension (`flags` bit 4 + `$600E–$600F`), `procReuInitBank()` /
`procReuEnsureInit()` automatically start Region B at `$C000 + reuExtSize`, so
runtime allocations never clobber `.reu_rodata` or code overlays. Keeping large
buffers out of `.bss` both relieves the `$6000-$BFFF` window limit and speeds
up context switches (`__proc_mem_end` stays smaller):

- **`procReuAlloc(bytes)` / `procReuFreeBytes()`** — zero-config bump allocator
  across Regions A & B (auto-detects the app's own bank via
  `sysGuiTaskInfo(sysCurrentTask()).hi`, falling back to Bank 2 in standalone
  VICE tests).
- **`ReuByteBuf`** — large linear byte buffer backed by a shared 4×64 B
  (`256 B` `.bss`) write-back cache (`ensureAlloc`, `get`, `set`, `append`,
  `readSlice`, `writeSlice`, `appendSlice`, `insertGap`, `deleteRange`,
  `fillRange`). Used by `text_doc.kt` (`app_write`: 10 KiB text + 10 KiB attrs
  + 2 KiB clipboard) and `web_doc.kt` (`app_web`: 16 KiB rendered document).
- **`ReuSlotTable`** — fixed-stride record store with `0 B` persistent cache
  (`ensureAlloc`, `readSlot`, `writeSlot`), ideal for wrapped-line indices
  (`app_write` / `text_doc.kt`: 200 × 5 B; `app_web`: 250 × 4 B), URL history
  (`app_web`: 16 × 128 B slots), directory caches (`app_files` / `iec_dir.kt`:
  240 × 64 B entries), or undo snapshots.

```kotlin
@section(".bss") var doc: ReuByteBuf
@section(".bss") var hist: ReuSlotTable

fun initBuffers() {
    doc.ensureAlloc(16384)       // 16 KiB in process REU bank (0 B .bss!)
    hist.ensureAlloc(16, 128)    // 16 x 128 B records in process REU bank
}
```

#### Static `.reu_rodata` Tables & Per-Process Code Overlays (`stdlib/wolin/gui/client/overlay.kt`)

Large `--os-gui-proc` binaries (`gui_server`, `app_write`, `app_web`) can scale
well past the 24 KiB C64 RAM window by placing read-only tables in
`.reu_rodata` and up to **8 mutually exclusive code overlays (`.ovl0`–`.ovl7`)**
in the process's own REU bank (`+$C000..+$FF7F`, 16,256 B combined):

- **Static `.reu_rodata` tables:** Tag a `const val` array with
  `@section(".reu_rodata")`. The linker (`c64-gui-proc.ld`) places it at
  `procBank:$C000+` so `addrOf(TBL)` is its exact 16-bit REU offset within
  `procReuBank`; read it on demand via `procReuRead(addrOf(TBL), dstAddr, len)`
  (never index it directly from C64 RAM, where `$C000` is VIC screen memory).
  - **Code overlays (`.ovl0`–`.ovl7`):** Tag cold functions and overlay-private
  `const val` tables with `@section(".ovlN")` (`N` = `0..7`). The compiler
  automatically marks `@section` functions `noinline` so LTO never pulls them
  into resident `.text`.
  - **Per-file default section (`--file-section <file>=<section>`):** Place
    every function from one source file in a section without editing shared
    library source. This keeps a single shared source file usable both
    resident (file browser/picker) and in an overlay (tight apps) without
    copying code.
  - All 8 overlays share the 4 KiB C64 RAM window at `__ovl_win_base` (default
    `$B000–$BFFF`, overridable via `--defsym __ovl_win_base_param=...`), using
    distinct 24-bit LLD `MEMORY` origins (`__ovl_win_base + 0x010000` ..
    `+ 0x080000`) so 6502 16-bit relocations resolve to `$B000+` while `ld.lld`
    packs them contiguously after `.reu_rodata` in one single LTO link.
  - `NOCROSSREFS(.ovl0 ... .ovl7)` rejects accidental direct cross-overlay
    calls at link time; cross-overlay calls go through resident wrappers.
  - When overlays are empty, `__reu_ext_size == 0` and the `.wproc` image is
    byte-for-byte identical to a plain process image.
  - **Non-OS / standalone unit-test builds:** Outside `--os-gui-proc` (for
    example plain C64 VICE unit tests), `@overlay(N)` and `@section(".ovlN")`
    collapse cleanly into ordinary `.text`/`.rodata` symbols with direct calls
    and no `overlay.kt` / `procOvlEnter` dependency, so annotated app modules
    can be tested directly without splitting files.
- **Runtime API (`stdlib/wolin/gui/client/overlay.kt`, 3 B `.bss`):**
  Link `stdlib/c64/reu.kt` and `stdlib/wolin/gui/client/overlay.kt` (driver
  intrinsics `__ovlWinBase`, `__ovlReuOff`, `__ovlSize` are emitted only when
  `overlay.kt` is linked):
  - `procOvlEnter(id: ubyte): ubyte` — pages overlay `id` (`0..7`) from
    `ovlBank:__ovlN_reu_off` into `$B000` via an IRQ-masked REU `FETCH` if not
    already loaded, and returns the caller's active overlay ID (`0xFF` for
    resident).
  - `procOvlLeave(prev: ubyte)` — restores overlay `prev` if unwinding into an
    outer overlay (enabling arbitrary nested `resident → .ovlA → resident → .ovlB`
    calls); when returning to resident (`prev == 0xFF`), keeps the loaded
    overlay cached in `$B000` so repeat calls hit with **zero REU DMA**.
  - **Preemption safety:** Because `c64-gui-proc.ld` sets
    `__proc_mem_end = ALIGN($B000 + maxOvlSize, 256)`, `OsSwitchRuntime`
    automatically preserves and restores the currently mapped overlay bytes in
    `$B000..` on every 50 Hz task switch with zero kernel switcher changes.
  - **Loaders:** `osLoadGuiProcessFromIec` (`iec_io.kt`), `boot.kt` (staging
    `GUI_SERVER` at `$2000`), and `examples/gui_os/build.sh` (`gui_os.reu`)
    all stream resident bytes to `bank:$6000` and trailing `reuExtSize` bytes
    to `bank:$C000`.

```kotlin
@section(".reu_rodata")
private const val MENU_BLOB: ubyte[174] = [ /* loaded once at startup via procReuRead */ ]

@section(".ovl0")
private fun saveDocumentOvl(name: ubyte[], len: ubyte) {
    // Runs at $B000; full access to resident globals, .bss, and resident functions
}

private noinline fun saveDocument(name: ubyte[], len: ubyte) {
    val prev: ubyte = procOvlEnter(0)
    defer { procOvlLeave(prev) }
    saveDocumentOvl(name, len)
}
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

See `../examples/multitask_os.kt` for a complete single-image `--os` 4-task C64
screen demo, and `../examples/gui_os/` for the no-KERNAL 320×200 hires graphical
OS desktop (microkernel + display server + disk-loaded apps).
