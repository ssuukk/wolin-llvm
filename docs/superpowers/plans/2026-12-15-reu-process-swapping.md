# REU-Swapped Executable Processes (`wolin.os` Phase 2) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Enable independently compiled Wolin user programs (`.wproc`, linked at `$3000–$C7FF`) to be loaded into dedicated 64 KiB REU banks and preemptively multitasked by a resident `wolin.os` kernel (`$0801–$2FFF`) via a fixed `$0900` syscall jump table.

**Architecture:** Builds directly on Phase 1's REU active-slice switcher (`OsSwitchRuntime.kt`, which already swaps `[baseHi<<8 .. +pages<<8)` whenever `osTcbProcBank[next] != osActiveProcBank`). Phase 2 splits the linker scripts into kernel (`$0801–$2FFF`, ZP `$0022–$004F`) and user process (`$3000–$C7FF`, ZP `$0050–$008F`), adds process-ZP swapping (`$0050–$008F`), exposes a fixed `$0900` syscall jump table (`stdlib/wolin/os/syscalls.kt`), and implements a `.wproc` loader from REU and IEC/Meatloaf files.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), LLVM-MOS SDK (`mos-c64-clang`), 6502 GAS assembly, VICE (`x64sc -reu`), JUnit 5, Rust (`tools/wolin-build`).

**Spec:** `docs/superpowers/specs/2026-12-15-reu-process-swapping-design.md`

## Prerequisite Already Completed (Phase 1.5)

- `osTcbProcBank`, `osTcbProcBaseHi`, `osTcbProcPages`, `osActiveProcBank`, `osActiveProcBaseHi`, `osActiveProcPages`, `osSetTaskProcess`, `OS_PROC_WINDOW_BASE = 0x3000`, `OS_SYSCALL_TABLE_BASE = 0x0900` are in `stdlib/wolin/os/kernel.kt`.
- `OsSwitchRuntime.kt` already swaps the active process RAM window when `osTcbProcBank` changes, and skips in ~10 cycles when equal.

---

### Task 1: Split Linker Scripts (`c64-os-kernel.ld` & `c64-os-proc.ld`) and CLI Profiles (`--os-kernel`, `--os-proc`)

**Files:**
- Create: `stdlib/link/c64-os-kernel.ld`
- Create: `stdlib/link/c64-os-proc.ld`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Linker.kt` (pass `-mllvm -zp-avail=...` matching split ZP budgets!)
- Test: `src/test/kotlin/pl/qus/wolin/driver/OsProcLinkerTest.kt` (new)

**Interfaces:**
- `c64-os-kernel.ld`: ZP `$0022–$004F` (`-zp-avail=46`), RAM `$0801–$2FFF`, places `.kernel_syscalls` at fixed `$0900`.
- `c64-os-proc.ld`: ZP `$0050–$008F` (`-zp-avail=64`), RAM `$3000–$C7FF`, emits 16-byte `.wproc` header at `$3000` (no BASIC header), code starts at `$3010`, exports `__proc_load_end` / `__proc_mem_end`.
- `Main.kt`: `--os-kernel` and `--os-proc` mutually exclusive linker profiles (both enable `--stack-interp`).

- [ ] **Step 1: Write failing `OsProcLinkerTest`** verifying disjoint ZP ranges, `.kernel_syscalls` at `$0900`, `.wproc` `"WP"` header at `$3000`, and zero ZP overflow under LTO.
- [ ] **Step 2: Implement `c64-os-kernel.ld`, `c64-os-proc.ld`, `Linker.kt` `-zp-avail`, and `Main.kt` flags.**
- [ ] **Step 3: Run `OsProcLinkerTest` and existing driver tests; commit** `feat(driver): add split kernel/process linker scripts and --os-kernel/--os-proc`.

---

### Task 2: Process-Private Zero-Page Swapping (`$0050–$008F`) in `OsSwitchRuntime.kt`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/OsSwitchRuntime.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/OsProcRunTest.kt` (new)

**Interfaces:**
- Inside `.Los_proc_swap` (only when `incoming.procBank != osActiveProcBank`):
  - If `osActiveProcBank != 0`: also `STASH` 64 bytes `$0050–$008F` to `osActiveProcBank:$0120`.
  - If `newBank != 0`: also `FETCH` 64 bytes `$0050–$008F` from `newBank:$0120`.
- Zero extra cycles when `procBank` doesn't change.

- [ ] **Step 1: Write VICE test** proving two processes with different `procBank`s have isolated `$0050–$008F` zero-page globals as well as isolated `$3000+` RAM.
- [ ] **Step 2: Update `OsSwitchRuntime.kt` and run test.**
- [ ] **Step 3: Commit** `feat(ir): swap process-private zero page ($0050-$008F) on procBank change`.

---

### Task 3: Resident Syscall Jump Table (`$0900`) & User Bindings (`stdlib/wolin/os/syscalls.kt`)

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/ir/OsSyscallRuntime.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt`
- Create: `stdlib/wolin/os/syscalls.kt`
- Create: `stdlib/wolin/os/syscall_impl.kt` (kernel-side fixed table of 8 mailboxes, 8 semaphores, `sysPrintCh`, `sysSpawnThread`, `sysGrowMem`, `sysExecReu`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/OsSyscallCompileTest.kt` (new)

**Interfaces:**
- `$0900` `.kernel_syscalls` jump table: 3-byte `jmp` entries for `sysYield`, `sysSleep`, `sysExit`, `sysTicks`, `sysCurrentTask`, `sysSpawnThread`, `sysSend`, `sysRecv`, `sysSemWait`, `sysSemSignal`, `sysPrintCh`, `sysGrowMem`, `sysExecReu`.
- `stdlib/wolin/os/syscalls.kt`: fixed-address ROM-style declarations callable from any `--os-proc` program with zero kernel source dependency.

- [ ] **Step 1: Write compile/link tests** for both a kernel binary (`--os-kernel`, verifying `$0900` jump vectors in `.map`) and a standalone user `.wproc` (`--os-proc`, calling `sysYield`, `sysSleep`, `sysSend`, `sysPrintCh`).
- [ ] **Step 2: Implement `OsSyscallRuntime.kt`, `syscall_impl.kt`, and `syscalls.kt`.**
- [ ] **Step 3: Run tests and commit** `feat(os): add fixed $0900 syscall jump table and user bindings`.

---

### Task 4: Process Loader (`loader.kt`), Multi-Process VICE Tests, and `wolin-build` Support

**Files:**
- Create: `stdlib/wolin/os/loader.kt` (`osAllocProcBank`, `osFreeProcBank`, `osLoadProcessFromReu`, `osLoadProcessFromFile`, `osSpawnProcess`)
- Modify: `tools/wolin-build/src/{config.rs,build.rs,resolve.rs}` (`os_kernel: true`, `os_proc: true`)
- Test: `src/test/kotlin/pl/qus/wolin/it/OsProcRunTest.kt` (expand with full 2-process `.wproc` execution test on VICE `-reu -reusize 512`)
- Create: `examples/multiprocess_os/` (kernel + 2 standalone `.wproc` apps communicating over `sysSend`/`sysRecv`!)
- Modify: `reference/Multitasking OS.md`, `TODO.md`

- [ ] **Step 1: Implement `loader.kt` with `"WP"` header validation, `.bss`/`.zp.data` init, and bank reclamation when the last thread of a process exits.**
- [ ] **Step 2: Write end-to-end VICE test** compiling kernel (`--os-kernel`) + two standalone user `.wproc` programs (`--os-proc`, each using its own globals, local functions, and `sysSend`/`sysRecv`/`sysSleep`), staging both `.wproc` images into REU Banks 2 & 3, and verifying concurrent execution and IPC on real 6502 hardware.
- [ ] **Step 3: Add `examples/multiprocess_os/`, update `reference/Multitasking OS.md` and `TODO.md`, and commit** `feat(os): add REU process loader and multi-process example`.
