# REU-Swapped Executable Processes (`wolin.os` Phase 2) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Enable two task classes under one resident `wolin.os` kernel (`$0801–$4FFF`):

- **Resident system tasks** (`procBank = 0`) linked into the kernel image; cheap switches with no code/data window swap.
- **Process tasks** (big/foreground apps) compiled independently as `.wproc` at fixed `$5000–$C7FF`, loaded into dedicated 64 KiB REU banks, swapped on process change, with optional hires UI inside their own window.

**Architecture:** Extends Phase 1's REU active-slice switcher (`OsSwitchRuntime.kt`) with process-window swapping (`$5000–$C7FF`), process-ZP swapping (`$0050–$008F`), and VIC bank 2 hires buffers (`$8000–$83FF` screen, `$A000–$BFFF` bitmap) that swap with the process automatically.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), LLVM-MOS SDK (`mos-c64-clang`), 6502 GAS assembly, VICE (`x64sc -reu`), JUnit 5, Rust (`tools/wolin-build`).

**Spec:** `docs/superpowers/specs/2026-12-15-reu-process-swapping-design.md`

## Locked design decisions

- `sysGrowMem`: **grow-only**, `currentPages <= newPages <= 120`; shrink rejected.
- `sysRecv`: `fun sysRecv^0x0915(mboxId: ubyte^CPU.Y, out msg: uword^CPU.AX): bool^CPU.C`.
- Spawn failure: `TASK_NONE` (`0xFF`) returned in `A` by `sysSpawnThread` / `sysExecReu`.
- Display token: explicit `sysAcquireDisplay` (`$092A`) / `sysReleaseDisplay` (`$092D`); auto-release on `sysExit`.
- Color RAM shadow: fixed process-bank slot `+$0160..$055F` (1 KiB), kernel save/restore on foreground switch; loader zeroes.
- Initial ZP seeding: loader copies `zpData` to `procBank+$0120` and zeroes `zpBss`; `_proc_start` only zeroes RAM `.bss`.
- Hires build: separate profile `--os-proc-hires` → `c64-os-proc-hires.ld`, header `flags` bit 2.
- Matrix: process banks first-free in `2..maxBank-1`; banks 0/1 reserved; free bank when last thread exits.

## Prerequisite Already Completed (Phase 1.5)

- `osTcbProcBank`, `osTcbProcBaseHi`, `osTcbProcPages`, `osActiveProcBank`, `osActiveProcBaseHi`, `osActiveProcPages`, `osSetTaskProcess`, `OS_PROC_WINDOW_BASE = 0x5000`, `OS_SYSCALL_TABLE_BASE = 0x0900` are in `stdlib/wolin/os/kernel.kt`.
- `OsSwitchRuntime.kt` swaps the active process RAM window when `osTcbProcBank` changes and skips in ~10 cycles when equal.

---

### Task 1: Split Linker Scripts and CLI Profiles (`--os-kernel`, `--os-proc`, `--os-proc-hires`)

**Files:**
- Create: `stdlib/link/c64-os-kernel.ld`
- Create: `stdlib/link/c64-os-proc.ld`
- Create: `stdlib/link/c64-os-proc-hires.ld`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Linker.kt`
- Test: `src/test/kotlin/pl/qus/wolin/driver/OsProcLinkerTest.kt` (new)

**Interfaces:**
- `c64-os-kernel.ld`: ZP `$0022–$004F` (`-zp-avail=46`), RAM `$0801–$4FFF`, `.kernel_syscalls` fixed at `$0900`; overflow past `$4FFF` fails at link.
- `c64-os-proc.ld`: ZP `$0050–$008F` (`-zp-avail=64`), RAM `$5000–$C7FF`, 16-byte header at `$5000`, code at `$5010`; exports `__proc_load_end` / `__proc_mem_end`, `__zp_data_*` symbols; output starts with load address `$5000`.
- `c64-os-proc-hires.ld`: same header with `flags` bit 2 (`0x04`), holes `$8000–$83FF` and `$A000–$BFFF`, code regions `$5010–$7FFF`, `$8400–$9FFF`, `$C000–$C7FF`; `memEnd >= $C000`.
- `Main.kt`: `--os-kernel`, `--os-proc`, `--os-proc-hires` mutually exclusive profiles; all enable `--stack-interp`.

- [x] **Step 1: Write failing `OsProcLinkerTest`** covering disjoint ZP ranges, `.kernel_syscalls` at `$0900`, `"WP"` header at `$5000`, hires flags/holes, and zero ZP overflow under LTO.
- [x] **Step 2: Implement linker scripts, `Linker.kt` `-zp-avail`, and `Main.kt` flags.**
- [x] **Step 3: Run `OsProcLinkerTest` and existing driver tests; commit** `feat(driver): add split kernel/process linker scripts and profiles`.

---

### Task 2: Process-Private Zero-Page Swapping (`$0050–$008F`)

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/OsSwitchRuntime.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/OsProcRunTest.kt` (new)

**Interfaces:**
- Inside `.Los_proc_swap` (only when `incoming.procBank != osActiveProcBank`):
  - If `osActiveProcBank != 0`: STASH 64 bytes `$0050–$008F` to `osActiveProcBank:$0120`.
  - If `newBank != 0`: FETCH 64 bytes `$0050–$008F` from `newBank:$0120`.
- Ordering: process ZP swap runs before incoming task-slice FETCH, so per-task `.zp.noinit` from the Bank 1 slot wins.
- Zero extra cycles when `procBank` doesn't change; resident tasks skip (bank 0).

- [x] **Step 1: Write VICE test** proving two processes isolated `$0050–$008F` + `$5000+` RAM, and resident `procBank = 0` leaves process ZP untouched.
- [x] **Step 2: Update `OsSwitchRuntime.kt` and run test.**
- [x] **Step 3: Commit** `feat(ir): swap process-private zero page on procBank change`.

---

### Task 3: Resident Syscall Jump Table (`$0900`) and User Bindings

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/ir/OsSyscallRuntime.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt`
- Create: `stdlib/wolin/os/syscalls.kt`
- Create: `stdlib/wolin/os/syscall_impl.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OsSyscallCompileTest.kt` (new)

**Interfaces (15 vectors `$0900–$092D`):**
- `sysYield`, `sysSleep`, `sysExit`, `sysTicks`, `sysCurrentTask`
- `sysSpawnThread(entry: uword^CPU.AX, prio: ubyte^CPU.Y): ubyte^CPU.A` (failure `0xFF`)
- `sysSend(mboxId: ubyte^CPU.Y, msg: uword^CPU.AX): bool^CPU.C`
- `sysRecv(mboxId: ubyte^CPU.Y, out msg: uword^CPU.AX): bool^CPU.C`
- `sysSemWait`, `sysSemSignal`, `sysPrintCh`
- `sysGrowMem(newPages: ubyte^CPU.A): bool^CPU.C` (grow-only, `<= 120`)
- `sysExecReu(bank: ubyte^CPU.A, prio: ubyte^CPU.X): ubyte^CPU.A` (failure `0xFF`)
- `sysAllocHires`: `fun sysAllocHires^0x0927(): bool^CPU.C` (requires display ownership, process task `procBank >= 2`, `memEnd >= $C000`)
- `sysAcquireDisplay(): bool^CPU.C`, `sysReleaseDisplay()`

- [x] **Step 1: Write compile/link tests** for kernel map `$0900` vectors and standalone `.wproc` calling `sysYield`, `sysRecv`, `sysGrowMem`, `sysAcquireDisplay`, `sysAllocHires`.
- [x] **Step 2: Implement runtime, kernel syscall impl (mailboxes, semaphores, print mutex), and `syscalls.kt`.**
- [x] **Step 3: Run tests and commit** `feat(os): add fixed $0900 syscall jump table and user bindings`.

---

### Task 4: Process Loader, Lifecycle, Bank Ownership, and System Tasks

**Files:**
- Create: `stdlib/wolin/os/loader.kt` (`osAllocProcBank`, `osFreeProcBank`, `osLoadProcessFromReu`, `osLoadProcessFromFile`, `osSpawnProcess`, process table)
- Modify: `stdlib/wolin/os/kernel.kt` (`sysExit` ordering, grow-only `sysGrowMem`, display token, hires VIC/color shadow)
- Modify: `tools/wolin-build/src/{config.rs,build.rs,resolve.rs}` (`os_kernel`, `os_proc`, `os_proc_hires`)
- Test: `src/test/kotlin/pl/qus/wolin/it/OsProcRunTest.kt` (expand)

**Interfaces:**
- Header validation per spec §5: load address `$5000`, magic/version/reserved, bounds `loadEnd <= memEnd <= $C800`, file size, ZP bounds, hires `memEnd >= $C000`.
- Loader seeds `bank+$0120` with `zpData` and zeroed `zpBss`, zeroes `bank+$0160..$055F`, zeroes window `.bss`.
- Bank allocation first-free `2..maxBank-1`; process table refcounts threads; free only when last thread exits.
- `sysExecReu` ownership transfer on success; `TASK_NONE` failure keeps ownership with caller.
- `sysExit`: STASH outgoing process before freeing bank; never free while switcher may stash.
- Resident system tasks spawned from kernel boot via `osCreateTask` (`procBank = 0`); no syscall needed.

- [x] **Step 1: Implement loader, validation, bank allocator, process table, ZP/color seeding.**
- [x] **Step 2: Implement lifecycle syscalls and exit ordering in kernel.**
- [x] **Step 3: Write VICE tests** for truncated/bad headers, grow-only `sysGrowMem`, two processes + intra-process threads, `sysExecReu` failure/success ownership, and resident system task switching with no window DMA.

---

### Task 5: Hires UI Service, Multi-Process Example, and `wolin-build`

**Files:**
- Modify: `stdlib/wolin/os/kernel.kt` (VIC bank 2 setup, color save/restore, display token)
- Create: `examples/multiprocess_os/` (kernel + 2 `.wproc` apps + 1 hires `.wproc` demo)
- Modify: `reference/Multitasking OS.md`, `TODO.md`

**Interfaces:**
- `sysAcquireDisplay` / `sysReleaseDisplay`; auto-release + text mode restore on `sysExit`.
- `sysAllocHires` programs `$DD00` bank 2, `$D018 = $08`, bitmap mode; rejects without display, resident task (`procBank == 0`), or `memEnd < $C000`.
- Foreground switch saves/restores `$D800–$DBFF` via bank `+$0160`.
- Hires app linker profile + bitmap clear in app entry.

- [x] **Step 1: Implement hires service and color shadow save/restore.**
- [ ] **Step 2: Write end-to-end VICE tests**: two process apps over `sysSend`/`sysRecv`, resident system task + process concurrency, hires app drawing via bank 2 then switching to text task and back preserving colors/bitmap.
  [x] resident system task + process concurrency and hires save/restore switching covered in `OsProcRunTest`; two-process `sysSend`/`sysRecv` IPC test still open.
- [ ] **Step 3: Add examples, docs, `TODO.md`, and commit** `feat(os): add REU process loader, system tasks, and hires UI`.
  [x] docs and `TODO.md` updated; `examples/multiprocess_os/` still open.
