# REU-Swapped Executable Processes & Overlays (`wolin.os` Phase 2) Design

**Status:** proposed 2026-12-15 (context-switch bank-swap hooks prepared in `wolin.os` Phase 1).
**Predecessors:**
- `docs/superpowers/specs/2026-12-15-reu-multitasking-os-design.md`
- `docs/superpowers/plans/2026-12-15-reu-multitasking-os.md`

**Scope:** extend `wolin.os` from resident threads (single linked `.prg` in C64 RAM)
to **independently compiled executable processes** that share a swappable C64
RAM window (`$3000–$C7FF`, 38 KiB) backed by 64 KiB REU banks, communicating
with a resident kernel (`$0801–$2FFF`) through a fixed-address syscall jump
table (`$0900`).

---

## 1. Intent

In `wolin.os` Phase 1, all tasks live in one `.prg` inside `$0801–$C7FF` (~48 KiB
total for code, shared globals, and heap) and only execution state (stacks,
`__rc0..__rc31`, `.zp.noinit`, `.noinit`) swaps through REU Bank 1.

Many C64 OS workloads — a shell + editor + Meatloaf HTTP client + file manager,
or multiple large games/tools — exceed 48 KiB of combined code and data. With a
Commodore REU (512 KiB–16 MiB), each process can own a **dedicated 64 KiB REU
bank** holding its own executable code, constants, globals, process-private zero
page, and private heap. On a process switch, the resident kernel swaps the
active `[0x3000 .. procEnd)` window in and out via REU DMA (~1 cycle/byte:
~16 ms for an 8 KiB process at 1 MHz, or near-instant with Ultimate 64 turbo +
fast REU).

Threads belonging to the **same** process share `procBank` and still switch in
~0.6 ms with zero code/data image swapping.

---

## 2. Goals

- **Resident kernel / swappable process split:**
  - Resident kernel (`stdlib/link/c64-os-kernel.ld`): `$0801–$2FFF` (~10 KiB
    max) containing the scheduler, `OsSwitchRuntime`, IPC, drivers, process
    loader, and a fixed syscall jump table at `$0900`.
  - User process image (`stdlib/link/c64-os-proc.ld`): `$3000–$C7FF` (38 KiB)
    compiled independently as a loadable `.wproc` binary with a small fixed
    header at `$3000`.
- **Disjoint Zero Page split:**
  - `$0002–$0021` (32 B): `__rc0..__rc31` (shared ABI, swapped per task).
  - `$0022–$004F` (46 B): Kernel-only `.zp.data`/`.zp.bss`/`.zp.noinit` (never
    swapped during user process switches).
  - `$0050–$008F` (64 B): Process-private `.zp.data`/`.zp.bss`/`.zp.noinit`
    (swapped per process into the process's REU bank).
  - `$0090–$00FA`: KERNAL ZP (preserved when `$01 = $36`).
  - `$00FB–$00FE` + `$02A7–$02A8`: Unswapped `OsSwitchRuntime` scratch.
- **Zero-overhead thread vs. process switching:**
  - Already prepared in `OsSwitchRuntime.kt` + `kernel.kt`: TCBs carry
    `osTcbProcBank`, `osTcbProcBaseHi`, `osTcbProcPages`; when
    `incoming.procBank == osActiveProcBank`, the `$3000–$C7FF` image swap is
    skipped in ~10 cycles.
- **Fixed-address syscall ABI (`$0900`):**
  - User processes import `stdlib/wolin/os/syscalls.kt`, which declares kernel
    entries using Wolin's native fixed-address ROM-call syntax
    (`fun sysYield^0x0900()`, `fun sysSleep^0x0903(ticks: uword^CPU.AX)`, ...).
  - No custom compiler ABI needed for basic register-argument syscalls; larger
    payloads pass a small struct via a fixed resident transfer buffer (e.g.
    `$02B0–$02FF`) or REU handle.
- **Process loader (`osLoadProcessFromReu`, `osLoadProcessFromFile`):**
  - Loads a `.wproc` binary into a newly allocated REU bank (Bank 2..N),
    validates its `"WP"` header, initializes `.bss`/`.zp.data`, and spawns its
    entry task.
- **Cross-process IPC:**
  - Resident `Mailbox`es / `EventFlags` / `Semaphore`s referenced by kernel
    handle IDs (`ubyte`), plus `sysReuAlloc`/`sysReuFree` or resident shared
    transfer buffers so processes can exchange data safely despite separate
    `$3000–$C7FF` address spaces.

---

## 3. Non-goals / anti-goals

- **No hardware MMU / memory protection** — the 6510 has no page tables or
  privilege rings; isolation is cooperative/logical via REU bank swapping.
- **No position-independent code (PIC) or dynamic relocation** — every user
  process links at the fixed virtual base `$3000` (`ORIGIN = 0x3000`), avoiding
  6502 relocation overhead completely.
- **No direct C64-RAM pointer sharing between different processes** — pointers
  in `$3000–$C7FF` are process-local; cross-process data uses kernel IPC buffers
  or REU handles (`udword`).
- **No demand paging of single 256-byte pages** — a process swaps its contiguous
  active region `[$3000 .. procEnd)` in one DMA transfer.

---

## 4. Memory Map & REU Bank Layout

### 4.1 C64 RAM Layout (Phase 2 Kernel + User Process)

```
$0002-$0021  (32 B)   __rc0..__rc31          Swapped per task
$0022-$004F  (46 B)   Kernel ZP              Resident (kernel-only .zp.data/.bss/.noinit)
$0050-$008F  (64 B)   Process ZP             Swapped per process (.zp.data/.bss/.noinit)
$0090-$00FA           KERNAL ZP              Preserved when $01 = $36
$00FB-$00FE  ( 4 B)   OsSwitchRuntime ZP     Unswapped scratch
$0100-$01FF  (256 B)  HW 6502 stack          Active slice swapped per task
$02A7-$02A8  ( 2 B)   OsSwitchRuntime tmp    Unswapped scratch
$02B0-$02FF  (80 B)   Syscall copy buffer    Resident cross-process IPC/args buffer
$0400-$07FF  (1 KiB)  Screen RAM             Shared (managed by kernel/console)
$0801-$08FF  (255 B)  BASIC header + crt0    Resident kernel startup
$0900-$097F  (128 B)  Syscall jump table     Fixed JMP entries (3 bytes each, up to 42 syscalls)
$0980-$2FFF  (~9.6K)  Resident kernel        Scheduler, switcher, IPC, loader, drivers
$3000-$C7FF  (38 KiB) Active Process Window  Swapped per process (code + data + bss + proc heap)
$C800-$CFFF  (2 KiB)  Active Task Soft Stack Active slice swapped per task
$D000-$DFFF  (4 KiB)  I/O (VIC/SID/CIA/REU)  Hardware I/O
$E000-$FFFF  (8 KiB)  KERNAL ROM ($36) / RAM ($35)
```

### 4.2 REU Bank Allocation

```
Bank 0 ($000000-$00FFFF): reuScratch ($000000) + reu_heap BAM + shared REU data
Bank 1 ($010000-$01FFFF): 16 x 4 KiB task context slots (stacks + __rc* + kernel/resident static frames)
Bank 2+ ($020000+):       1 x 64 KiB REU bank per loaded process:
  +$0120..$015F  ( 64 B)  Process ZP mirror ($0050-$008F)
  +$3000..$C7FF  (38 KiB) Process RAM image mirror (swapped up to procPages * 256 B)
```

*Note: Only the **actually used** pages (`$3000 .. procMemEnd`, rounded up to
256-byte pages) are swapped on a process switch, NOT all 38 KiB. An 8 KiB user
program swaps only 32 pages (`$2000` bytes).*

---

## 5. Process Binary Format (`.wproc`, Linked at `$3000`)

`stdlib/link/c64-os-proc.ld` links standalone user programs without a BASIC
header (`OUTPUT_FORMAT` starts directly at `$3000`) and emits a 16-byte header
at `$3000`:

| Offset | Size | Field | Meaning |
|---|---|---|---|
| `$3000` | 2 B | `magic` | `'W'`, `'P'` (`0x57, 0x50`) |
| `$3002` | 1 B | `abiVersion` | Syscall ABI version (`1`) |
| `$3003` | 1 B | `flags` | Bit 0: uses process heap; Bit 1: needs KERNAL |
| `$3004` | 2 B | `entryAddr` | Address of `_proc_start` (zeroes `.bss`, copies `.zp.data`, calls `main`, calls `sysExit`) |
| `$3006` | 2 B | `loadEnd` | End of `.data`/`.rodata`/`.text` bytes present in the `.wproc` file |
| `$3008` | 2 B | `memEnd` | Initial top of process memory (`.bss`/`.noinit` + reserved process heap, rounded to 256 B page) |
| `$300A` | 2 B | `zpDataLma` | Load address of `.zp.data` initializers |
| `$300C` | 1 B | `zpDataSize` | Byte size of `.zp.data` (`0..64`) |
| `$300D` | 1 B | `zpBssSize` | Byte size of `.zp.bss` |
| `$300E` | 2 B | `reserved` | `0x0000` |

User code starts at `$3010`.

---

## 6. Fixed Syscall Jump Table (`$0900`)

The resident kernel places a `.kernel_syscalls` section at `$0900` containing
3-byte `jmp` vectors, and user programs import `stdlib/wolin/os/syscalls.kt`:

| Vector | Wolin declaration (user side) | Semantics |
|---|---|---|
| `$0900` | `fun sysYield^0x0900()` | Cooperative yield |
| `$0903` | `fun sysSleep^0x0903(ticks: uword^CPU.AX)` | Sleep `ticks` |
| `$0906` | `fun sysExit^0x0906()` | Terminate current task/process (never returns) |
| `$0909` | `fun sysTicks^0x0909(): uword^CPU.AX` | Read 16-bit OS tick counter |
| `$090C` | `fun sysCurrentTask^0x090C(): ubyte^CPU.A` | Current task ID |
| `$090F` | `fun sysSpawnThread^0x090F(entry: uword^CPU.AX, prio: ubyte^CPU.Y): ubyte^CPU.A` | Spawn another thread in the **same** process (`procBank` inherited) |
| `$0912` | `fun sysSend^0x0912(mboxId: ubyte^CPU.Y, msg: uword^CPU.AX): bool^CPU.C` | Send `uword` to kernel mailbox `0..7` |
| `$0915` | `fun sysRecv^0x0915(mboxId: ubyte^CPU.Y, out ok: bool^CPU.C): uword^CPU.AX` | Receive from kernel mailbox `0..7` |
| `$0918` | `fun sysSemWait^0x0918(semId: ubyte^CPU.A): bool^CPU.C` | Wait on kernel semaphore |
| `$091B` | `fun sysSemSignal^0x091B(semId: ubyte^CPU.A)` | Signal kernel semaphore |
| `$091E` | `fun sysPrintCh^0x091E(ch: ubyte^CPU.A)` | Serialized KERNAL `CHROUT` under `osKernalMutex` |
| `$0921` | `fun sysGrowMem^0x0921(newPages: ubyte^CPU.A): bool^CPU.C` | Expand/shrink active process's swapped page count (`osTcbProcPages`) |
| `$0924` | `fun sysExecReu^0x0924(bank: ubyte^CPU.A, prio: ubyte^CPU.X): ubyte^CPU.A` | Spawn a new process from a preloaded REU bank |

Because Wolin's fixed-address ROM calls already inform LLVM that `A/X/Y/flags/memory`
are clobbered, LLVM-MOS spills live values into the process's own `__rc20..__rc31`
or soft stack across syscalls automatically.

---

## 7. What Is Prepared Now (Phase 1.5) vs. Deferred to Phase 2

### Prepared Now
1. **TCB process-window metadata in `stdlib/wolin/os/kernel.kt`:**
   - `const val PROC_RESIDENT: ubyte = 0`
   - `const val OS_PROC_WINDOW_BASE: uword = 0x3000`
   - `const val OS_SYSCALL_TABLE_BASE: uword = 0x0900`
   - `osActiveProcBank`, `osActiveProcBaseHi`, `osActiveProcPages` (`@zeropage`)
   - `osTcbProcBank[16]`, `osTcbProcBaseHi[16]`, `osTcbProcPages[16]`
   - `osSetTaskProcess(tid, procBank, baseHi, pages)` helper for testing & loader use.
2. **Process-window REU swap engine in `OsSwitchRuntime.kt`:**
   - Inside `.Los_fetch_and_resume`, compares `osTcbProcBank[osCurTask]` against
     `osActiveProcBank` (~10-cycle skip when equal — zero DMA cost for resident
     threads and intra-process threads!).
   - When different: `STASH`es outgoing active process pages (if `osActiveProcBank != 0`
     and `osActiveProcPages != 0`), updates `osActiveProc*`, and `FETCH`es
     incoming process pages (if `newBank != 0` and `newPages != 0`).
   - Verified on real 6502/VICE by a two-task bank-swap test sharing the same
     C64 RAM address window across REU Banks 2 and 3.

### Deferred to Phase 2 (Tracked in `TODO.md`)
1. `stdlib/link/c64-os-kernel.ld` (ZP `$0022-$004F`, RAM `$0801-$2FFF`, fixed `.kernel_syscalls` at `$0900`) and `stdlib/link/c64-os-proc.ld` (ZP `$0050-$008F`, RAM `$3000-$C7FF`, 16-byte `.wproc` header).
2. `OsSwitchRuntime` process-ZP slice (`$0050-$008F` ↔ `procBank:$0120`) when switching `procBank`.
3. Resident syscall jump table emitter + `stdlib/wolin/os/syscalls.kt` user bindings.
4. Process loader (`osLoadProcessFromReu`, `osLoadProcessFromFile` via IEC/Meatloaf) + `wolinc --os-kernel` / `--os-proc` CLI profiles + `wolin-build` support.
5. Multi-process VICE test and shell/multi-app example.
