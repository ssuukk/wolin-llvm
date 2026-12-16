# REU-Swapped Executable Processes & Overlays (`wolin.os` Phase 2) Design

**Status:** proposed 2026-12-15, updated 2026-12-16 (task classes, hires UI option, gap closure).
**Predecessors:**
- `docs/superpowers/specs/2026-12-15-reu-multitasking-os-design.md`
- `docs/superpowers/plans/2026-12-15-reu-multitasking-os.md`

**Scope:** extend `wolin.os` from resident threads (single linked `.prg` in C64 RAM)
to two task classes:

1. **Resident system tasks** — small, always resident in the kernel image; cheap
   switches with no code/data window swap.
2. **Process tasks (big / foreground apps)** — independently compiled `.wproc`
   binaries linked at fixed `$5000`, each owning a swappable C64 RAM window
   (`$5000–$C7FF`, 30 KiB) backed by its own 64 KiB REU bank, with an optional
   hires bitmap framebuffer inside that window.

Communication happens through a resident kernel (`$0801–$2FFF`) with a
fixed-address syscall jump table (`$0900`).

---

## 1. Intent

In `wolin.os` Phase 1, all tasks live in one `.prg` inside `$0801–$C7FF` (~48 KiB
total for code, shared globals, and heap) and only execution state (stacks,
`__rc0..__rc31`, `.zp.noinit`, `.noinit`) swaps through REU Bank 1.

Phase 2 separates two workloads:

- **System tasks** (drivers, timers, IPC broker, console, loader helper) are small
  and must stay cheap to schedule. They are linked into the resident kernel image
  and never swap code or globals.
- **Big / foreground application tasks** exceed the resident budget or need their
  own data space. Each is compiled at fixed `$5000` and swapped in/out as a whole
  window through REU DMA when switching between different processes. Threads of
  the same process switch in ~0.6 ms with zero window DMA.

A hires UI is optional per process: screen RAM and the 8 KiB bitmap live inside
the process's own `$5000–$C7FF` window (VIC bank 2), so they swap automatically
with the application and cost zero resident RAM.

---

## 2. Goals

- **Two task classes in one scheduler:**
  - Resident system task: `procBank = 0`, linked into the kernel image, code and
    globals always resident, per-task state swapped via Bank 1 task slot only.
  - Process task: `procBank >= 2`, linked as `.wproc` at `$5000`, window and
    process ZP swapped on process change.
- **Resident kernel / swappable process split:**
  - Resident kernel (`stdlib/link/c64-os-kernel.ld`): `$0801–$4FFF` (~14 KiB
    max) containing the scheduler, `OsSwitchRuntime`, IPC, drivers, process
    loader, and resident system task code.
  - User process image (`stdlib/link/c64-os-proc.ld`): `$5000–$C7FF` (30 KiB),
    compiled independently as a loadable `.wproc` with a 16-byte header at
    `$5000`.
- **Disjoint Zero Page split:**
  - `$0002–$0021` (32 B): `__rc0..__rc31` (shared ABI, swapped per task).
  - `$0022–$004F` (46 B): kernel-only `.zp.data`/`.zp.bss` (never swapped on
    process switches; system tasks share it deliberately).
  - `$0050–$008F` (64 B): process-private `.zp.data`/`.zp.bss`/`.zp.noinit`
    (swapped per process into the process's REU bank; see §9 ordering).
  - `$0090–$00FA`: KERNAL ZP (preserved when `$01 = $36`).
  - `$00FB–$00FE` + `$02A7–$02A8`: unswapped `OsSwitchRuntime` scratch.
- **Zero-overhead thread vs. process switching:**
  - TCBs carry `osTcbProcBank`, `osTcbProcBaseHi`, `osTcbProcPages`; when
    `incoming.procBank == osActiveProcBank`, the `$5000–$C7FF` image swap is
    skipped in ~10 cycles.
  - Resident tasks (`procBank = 0`) always skip the window swap.
- **Fixed-address syscall ABI (`$0900`):**
  - User processes import `stdlib/wolin/os/syscalls.kt`, which declares kernel
    entries using Wolin's native fixed-address ROM-call syntax
    (`fun sysYield^0x0900()`, `fun sysSleep^0x0903(ticks: uword^CPU.AX)`, ...).
- **Process loader and lifecycle:**
  - Loads a `.wproc` into an allocated REU bank (Bank 2..N), validates its header
    and bounds, zeroes `.bss`, copies `.zp.data` initializers, and spawns its
    entry task.
  - Bank ownership transfers from loader to the new process; the bank is freed
    when the last thread of that process exits.
- **Optional hires UI inside the process window:**
  - VIC bank 2: screen `$8000–$83FF`, bitmap `$A000–$BFFF`, both inside the
    swappable window. No resident RAM, no KERNAL banking tricks, no switcher
    special case.
- **Cross-process IPC:**
  - Resident mailboxes / event flags / semaphores referenced by kernel handle
    IDs (`ubyte`), plus the resident syscall copy buffer (`$02B0–$02FF`) for
    larger payloads. C64-RAM pointers are never shared across processes.

---

## 3. Non-goals / anti-goals

- **No hardware MMU / memory protection** — the 6510 has no page tables or
  privilege rings; isolation is cooperative/logical via REU bank swapping.
- **No position-independent code (PIC) or dynamic relocation** — every user
  process links at the fixed virtual base `$5000` (`ORIGIN = 0x5000`).
- **No direct C64-RAM pointer sharing between different processes** — pointers
  in `$5000–$C7FF` are process-local; cross-process data uses kernel IPC buffers
  or REU handles (`udword`).
- **No demand paging of single 256-byte pages** — a process swaps its contiguous
  active region `[$5000 .. procEnd)` in one DMA transfer.
- **No runtime relocation of resident system tasks** — they are part of the
  kernel binary and linked once with it.

---

## 4. Memory Map & REU Bank Layout

### 4.1 C64 RAM Layout (Phase 2)

```
$0002-$0021  (32 B)   __rc0..__rc31          Swapped per task (Bank 1 slot +$0100)
$0022-$004F  (46 B)   Kernel ZP              Resident (kernel-only .zp.data/.bss)
$0050-$008F  (64 B)   Process ZP             Swapped per process (procBank)
$0090-$00FA           KERNAL ZP              Preserved when $01 = $36
$00FB-$00FE  ( 4 B)   OsSwitchRuntime ZP     Unswapped scratch
$0100-$01FF  (256 B)  HW 6502 stack          Swapped per task (Bank 1 slot)
$02A7-$02A8  ( 2 B)   OsSwitchRuntime tmp    Unswapped scratch
$02B0-$02FF  (80 B)   Syscall copy buffer    Resident cross-process IPC/args buffer
$0400-$07FF  (1 KiB)  Text screen RAM        Shared (kernel console, VIC bank 0)
$0801-$08FF  (255 B)  BASIC header + crt0    Resident kernel startup
$0900-$097F  (128 B)  Syscall jump table     Fixed JMP entries (3 bytes each, up to 42 syscalls)
$0980-$4FFF  (~18K)  Resident kernel        Scheduler, switcher, IPC, loader, system tasks
$5000-$C7FF  (30 KiB) Process window         Swapped per process (code + data + bss + heap + optional UI)
$C800-$CFFF  (2 KiB)  Active task soft stack Swapped per task (Bank 1 slot)
$D000-$DFFF  (4 KiB)  I/O                    VIC/SID/CIA/REU/color RAM
$E000-$FFFF  (8 KiB)  KERNAL ROM ($36) / RAM ($35)
```

`$01` stays `$36` during normal kernel operation: KERNAL ROM at `$E000–$FFFF`
visible, BASIC ROM off so `$A000–$BFFF` is RAM. The switcher never banks RAM
over `$E000–$FFFF` and never changes `$01`.

### 4.2 Resident System Tasks vs. Process Tasks

| Property | Resident system task | Process task |
|---|---|---|
| Linker | `c64-os-kernel.ld` (kernel binary) | `c64-os-proc.ld` (`.wproc`) |
| Code/data location | `$0980–$4FFF` resident | `$5000–$C7FF` swapped |
| `osTcbProcBank` | `0` (`PROC_RESIDENT`) | allocated bank `>= 2` |
| `osTcbProcPages` | `0` | `ceil((memEnd - $5000) / 256)` |
| Code swap on switch | none | full window DMA when bank changes |
| Process ZP | not used; kernel ZP only | `$0050–$008F` per process |
| Per-task state | Stacks, rc, `.zp.noinit`, `.noinit` via Bank 1 slot | Same, via Bank 1 slot |
| Globals | Shared kernel globals (intentional) | Process-private |
| Typical use | Drivers, timer, IPC broker, console | Foreground app, game, editor |

System tasks must keep per-task state in the task slot (stack, rc, `.noinit`,
`.zp.noinit`) or pass it explicitly. They must not rely on kernel `.zp.bss`
being per-task.

### 4.3 REU Bank Allocation

```
Bank 0 ($000000-$00FFFF): reuScratch ($000000) + reu_heap BAM + shared REU data
Bank 1 ($010000-$01FFFF): 16 x 4 KiB task context slots (stacks + __rc* + kernel/resident static frames)
Bank 2+ ($020000+):       1 x 64 KiB REU bank per loaded process:
  +$0120..$015F  ( 64 B)  Process ZP mirror ($0050-$008F)
  +$0160..$055F  (1 KiB)  Hires color RAM shadow ($D800-$DBFF), zeroed by loader
  +$5000..$C7FF  (30 KiB) Process RAM image mirror (swapped up to procPages * 256 B)
```

- Banks 0 and 1 are reserved and never handed to processes.
- Process allocation scans `bank = 2 .. maxBank-1` (`maxBank = 256` with a
  `ubyte` bank ID; physically limited by REU size) and takes the first free bank.
  Maximum concurrent processes is bounded by `MAX_TASKS` (16) and available banks.
- A process bank is freed only when the last thread with that `procBank` exits.
- Only the actually used pages (`$5000 .. memEnd`, rounded up to 256-byte pages)
  are swapped, NOT all 30 KiB.

---

## 5. Process Binary Format (`.wproc`, Linked at `$5000`)

`stdlib/link/c64-os-proc.ld` links standalone user programs without a BASIC
header, emits a 16-byte header at `$5000`, and puts user code at `$5010`. The
`.wproc` file is a C64 PRG-style image: 2-byte little-endian load address
`$5000`, followed by the image bytes starting at `$5000`. Offsets below are
memory addresses after load.

| Offset | Size | Field | Meaning |
|---|---|---|---|
| `$5000` | 2 B | `magic` | `'W'`, `'P'` (`0x57, 0x50`) |
| `$5002` | 1 B | `abiVersion` | Syscall ABI version (`1`) |
| `$5003` | 1 B | `flags` | Bit 0: heap; Bit 1: needs KERNAL; Bit 2: hires UI |
| `$5004` | 2 B | `entryAddr` | Address of `_proc_start` (zeroes RAM `.bss`, calls `main`, calls `sysExit`) |
| `$5006` | 2 B | `loadEnd` | End of `.data`/`.rodata`/`.text` bytes present in the file |
| `$5008` | 2 B | `memEnd` | Initial top of process memory (`.bss`/`.noinit` + optional heap, rounded to 256 B page) |
| `$500A` | 2 B | `zpDataLma` | Load address of `.zp.data` initializers |
| `$500C` | 1 B | `zpDataSize` | Byte size of `.zp.data` (`0..64`) |
| `$500D` | 1 B | `zpBssSize` | Byte size of `.zp.bss` |
| `$500E` | 2 B | `reserved` | `0x0000` |

User code starts at `$5010`.

**Loader validation (required):**

- File has a 2-byte load address equal to `$5000` and at least 16 image bytes.
- `magic == "WP"`, `abiVersion == 1`, `reserved == 0`.
- `entryAddr >= $5010` and `< memEnd`.
- `loadEnd >= $5010`, `loadEnd <= memEnd`, `memEnd <= $C800`, both page-aligned
  where required (`memEnd` is rounded up to a 256-byte page by the linker).
- File contains at least `2 + (loadEnd - $5000)` bytes; reject truncated images.
- `zpDataSize + zpBssSize <= 64`.
- If `zpDataSize > 0`: `zpDataLma >= $5010`,
  `zpDataLma + zpDataSize <= loadEnd`.
- If `flags` bit 2 (hires): `memEnd >= $C000`, so the bitmap `$A000–$BFFF` is
  covered by the process window.
- Process ZP is seeded by the loader, not by `_proc_start`: copy
  `zpDataSize` bytes from `zpDataLma` into bank `$0120`, zero the next
  `zpBssSize` bytes, leave the rest zero. `_proc_start` only zeroes window
  `.bss` (`loadEnd..memEnd`) and calls `main`.

**Profiles:** `--os-proc` (`c64-os-proc.ld`, full `$5010–$C7FF`) and
`--os-proc-hires` (`c64-os-proc-hires.ld`, fixed holes, header `flags` bit 2
set by the script).

---

## 6. Optional Hires UI (Inside Process Window)

Hires mode uses **VIC bank 2 (`$8000–$BFFF`)**:

```
$8000-$83FF  (1 KiB)  Hires screen RAM (40x25 cell colors)
$A000-$BFFF  (8 KiB)  Hires bitmap
```

- VIC bank select: CIA2 `$DD00` low bits = `01` (bank 2).
- `$D018 = $08`: bitmap at bank offset `$2000`, screen at bank offset `$0000`.
- `$D011` bit 5 = bitmap mode; `$D016` bit 4 = 0 (hires, not multicolor).
- CPU access is direct: `$8000–$BFFF` is plain RAM (`$01 = $36` keeps BASIC ROM
  off at `$A000–$BFFF`).

Hires linker profile: `--os-proc-hires` selects `stdlib/link/c64-os-proc-hires.ld`
and sets header `flags` bit 2:

```
$5010-$7FFF  ~16 KiB  code/data
$8000-$83FF   1 KiB   screen RAM (reserved hole)
$8400-$9FFF   7 KiB   code/data
$A000-$BFFF   8 KiB   bitmap (reserved hole)
$C000-$C7FF   2 KiB   code/data
```

Non-hires processes may use the full contiguous `$5010–$C7FF` range.

**Ownership and switching:**

- Display ownership is a kernel token (one foreground task/process), managed by
  explicit `sysAcquireDisplay()` / `sysReleaseDisplay()`. `sysExit` releases it
  automatically and restores VIC text mode (bank 0, screen `$0400`).
- `sysAllocHires()` checks the caller holds display ownership, rejects resident
  system tasks (`procBank == 0`, which have no bank for the color shadow),
  verifies the caller's `memEnd >= $5000` process window reaches `$C000`,
  programs VIC bank 2 / bitmap mode, and marks the task's process as
  hires-active. Returns false on failure.
- The switcher restores text mode (VIC bank 0, screen `$0400`) when a task
  without hires becomes foreground, and re-programs bank 2 when a hires task
  returns to foreground.
- Because screen and bitmap are inside `$5000–$C7FF`, they are saved/restored
  with the process window automatically. No dedicated UI swap exists.
- **Color RAM (`$D800–$DBFF`) is global I/O and is not swapped.** Each process
  bank has a fixed 1 KiB color shadow at `+$0160..$055F`, zeroed by the loader.
  On foreground switch the kernel saves the outgoing hires owner's color RAM to
  its bank slot and restores the incoming hires process's shadow. The app
  writes color RAM directly; no extra syscall.
- Bitmap/screen initial contents: the app must clear them (`.bss`/`.noinit`
  semantics or explicit zero-fill in `_proc_start`); loader does not need to
  zero reserved holes outside `loadEnd`.

**Why not `$E000–$FFFF` under KERNAL (VIC bank 3):** saves 8 KiB of process
window, but CPU writes require toggling `$01 = $35` with IRQs off, and bitmap
state needs a separate 8 KiB swap or resident allocation. Hires-in-window is
simpler and faster at the cost of 9 KiB of the hires app's own window.

**Kernel size note:** Phase 2 kernel + loader + syscall table first exceeded
`$0980–$2FFF` by ~228 B, and adding the KERNAL file loader exceeded `$3FFF`
by ~1 KiB, so `OS_PROC_WINDOW_BASE` is `$5000`: resident is ~18 KiB
(`$0980–$4FFF`) and the process window is 30 KiB (`$5000–$C7FF`). Hires layout
uses VIC bank 2 and is unaffected; max swapped pages is 120 and hires requires
112 pages (`memEnd >= $C000`).

---

## 7. Fixed Syscall Jump Table (`$0900`)

The resident kernel places a `.kernel_syscalls` section at `$0900` containing
3-byte `jmp` vectors. User programs import `stdlib/wolin/os/syscalls.kt`.

| Vector | User declaration | Semantics |
|---|---|---|
| `$0900` | `fun sysYield^0x0900()` | Cooperative yield |
| `$0903` | `fun sysSleep^0x0903(ticks: uword^CPU.AX)` | Sleep `ticks` |
| `$0906` | `fun sysExit^0x0906()` | Terminate current task; frees process bank if last thread (never returns) |
| `$0909` | `fun sysTicks^0x0909(): uword^CPU.AX` | Read 16-bit OS tick counter |
| `$090C` | `fun sysCurrentTask^0x090C(): ubyte^CPU.A` | Current task ID |
| `$090F` | `fun sysSpawnThread^0x090F(entry: uword^CPU.AX, prio: ubyte^CPU.Y): ubyte^CPU.A` | Spawn thread in the **same** process (`procBank` inherited); returns task ID `0..15` or `TASK_NONE` (`0xFF`) on failure |
| `$0912` | `fun sysSend^0x0912(mboxId: ubyte^CPU.Y, msg: uword^CPU.AX): bool^CPU.C` | Send `uword` to kernel mailbox `0..7` |
| `$0915` | `fun sysRecv^0x0915(mboxId: ubyte^CPU.Y, out msg: uword^CPU.AX): bool^CPU.C` | Receive from kernel mailbox `0..7`; carry = ok, `msg` out in `AX` |
| `$0918` | `fun sysSemWait^0x0918(semId: ubyte^CPU.A): bool^CPU.C` | Wait on kernel semaphore |
| `$091B` | `fun sysSemSignal^0x091B(semId: ubyte^CPU.A)` | Signal kernel semaphore |
| `$091E` | `fun sysPrintCh^0x091E(ch: ubyte^CPU.A)` | Serialized KERNAL `CHROUT` under `osKernalMutex` |
| `$0921` | `fun sysGrowMem^0x0921(newPages: ubyte^CPU.A): bool^CPU.C` | Grow-only: `current <= newPages <= 120`; update `osActiveProcPages` / TCB atomically; shrink rejected |
| `$0924` | `fun sysExecReu^0x0924(bank: ubyte^CPU.A, prio: ubyte^CPU.X): ubyte^CPU.A` | Spawn process from preloaded/owned REU bank; returns task ID or `TASK_NONE` (`0xFF`); ownership transfers on success |
| `$0927` | `fun sysAllocHires^0x0927(): bool^CPU.C` | Claim hires screen/bitmap for display-owning process (see §6) |
| `$092A` | `fun sysAcquireDisplay^0x092A(): bool^CPU.C` | Claim display/keyboard focus; false if another task owns it |
| `$092D` | `fun sysReleaseDisplay^0x092D()` | Release display focus; restores VIC text mode if hires was active |

Wolin's fixed-address ROM calls already inform LLVM that `A/X/Y/flags/memory`
are clobbered, so LLVM-MOS spills live values into the process's own
`__rc20..__rc31` or soft stack across syscalls automatically.

---

## 8. Process Lifecycle & Bank Ownership

1. **Allocate:** loader calls `osAllocProcBank()` → first free bank in
   `2..maxBank-1`, or failure.
2. **Load:** `osLoadProcessFromReu(bank, ...)` / `osLoadProcessFromFile(...)`
   validates the `.wproc` header (§5), copies the image into the bank at
   `+$5000`, zeroes `.bss` (`loadEnd..memEnd`), records initial `.zp.data` and
   process ZP mirror, sets TCB `procBank`, `baseHi = $50`, `pages =
   ceil((memEnd-$5000)/256)`.
3. **Spawn:** create entry task with that `procBank`; record process thread
   count / owner in a resident process table. On failure, caller keeps and frees
   the bank.
4. **`sysExecReu(bank, prio)`:** spawns a process from a bank the caller already
   filled. Returns task ID `0..15` on success, transferring bank ownership to
   the kernel/new process (caller must not free or reuse it). Returns
   `TASK_NONE` (`0xFF`) on failure, leaving ownership with the caller.
5. **`sysSpawnThread`:** inherits `procBank`; increments process thread count.
6. **`sysExit` ordering (required):**
   - Mark task exiting and switch away while the process window and process ZP
     are still intact.
   - Only after the outgoing process has been STASHed (or when no other live
     thread uses that `procBank`) free the bank and clear the process table slot.
   - If another thread of the same process remains, keep the bank and do not
     free.
   - Then schedule next task as normal. Never free a bank that the switcher may
     still STASH into.
7. **`sysGrowMem(newPages)`:** grow-only. Only the active process may resize.
   Require `currentPages <= newPages <= 120` (`$5000-$C800`). Shrink requests
   are rejected (return false): the kernel cannot know heap liveness. Update TCB
   `osTcbProcPages` and, if active, `osActiveProcPages` in the same critical
   section so the next STASH uses the new size. Newly exposed pages are not
   zeroed (heap memory is uninitialized by contract).

---

## 9. Concurrency, Interrupts & Switch Ordering

- All REU STASH/FETCH sequences run with IRQs disabled (`I = 1`) and `$01 = $36`.
  REU DMA blocks the CPU, so no interrupt can observe a half-swapped window.
- On `procBank` change, order is:
  1. STASH outgoing task-state slices (HW stack, rc, `.zp.noinit`, `.noinit`,
     soft stack) and outgoing process window + process ZP.
  2. Run scheduler.
  3. FETCH incoming process window + process ZP.
  4. FETCH incoming task-state slices, pop registers, RTI.
- **Process ZP ordering:** process ZP STASH/FETCH copies `$0050–$008F` before
  incoming task-slice fetch. Initial process ZP is seeded by the loader (§5).
  `.zp.noinit` bytes inside that range are overwritten correctly by the
  subsequent task-slice fetch; they are owned by the task slot, not the process
  bank. (Equivalent: restrict process ZP swap to `.zp.data/.zp.bss` bytes;
  either way the task slice wins.)
- `osActiveProcPages` is the single source of truth for the outgoing STASH size
  and is updated together with `osTcbProcPages` on load, spawn, and
  `sysGrowMem`.
- The kernel never touches `$0050–$008F` while a process is active except
  through the switcher and syscall copy buffer `$02B0–$02FF`.

---

## 10. What Is Prepared Now (Phase 1.5) vs. Deferred to Phase 2

### Prepared Now
1. **TCB process-window metadata in `stdlib/wolin/os/kernel.kt`:**
   `PROC_RESIDENT`, `OS_PROC_WINDOW_BASE`, `OS_SYSCALL_TABLE_BASE`,
   `osActiveProc*`, `osTcbProc*`, `osSetTaskProcess`.
2. **Process-window REU swap engine in `OsSwitchRuntime.kt`:**
   bank-change check, STASH/FETCH of active window, zero-DMA skip for resident
   and intra-process switches; verified by two-task bank-swap test.

### Deferred to Phase 2 (Tracked in `TODO.md`)
1. `stdlib/link/c64-os-kernel.ld` and `stdlib/link/c64-os-proc.ld` (plus hires
   profile/layout); link-time check that kernel fits `$0980–$2FFF`.
2. Process-ZP slice swap (`$0050–$008F` ↔ `procBank` mirror) with ordering
   per §9.
3. Resident syscall jump table emitter + `stdlib/wolin/os/syscalls.kt`.
4. Process loader, validation, bank allocator, process table, lifecycle per §8;
   `wolinc --os-kernel` / `--os-proc` / `--os-proc-hires` profiles and
   `wolin-build` support.
5. Hires display service (`sysAllocHires`, VIC programming, color-RAM shadow
   save/restore, foreground token).
6. Multi-process VICE test and shell/multi-app/hires example.
7. `--os-proc-hires` profile, `sysAcquireDisplay` / `sysReleaseDisplay`,
   color-RAM shadow save/restore at bank `+$0160`.
