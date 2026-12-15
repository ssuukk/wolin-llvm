# REU-Backed Minimal Multitasking OS (`wolin.os`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement a `pico]OS`-inspired preemptive and cooperative multitasking OS (`package wolin.os`) for C64 + REU, using REU active-slice DMA context swapping to preserve full per-task stacks and LLVM-MOS static-stack frames, plus preemption-safe stdlib/runtime support, VICE `-reu` tests, reference docs, and an example program.

**Architecture:** `stdlib/link/c64-os.ld` reserves `$0080-$008F` as unswapped kernel scratch and exports `__zp_noinit_start/size` and `__noinit_start/size`. `OsSwitchRuntime.kt` emits the ~130-line 6502 naked context switcher into `DriverModule` only when `wolin.os` is linked; it uses a unified `rti` frame (`.soft_resume: rts` for cooperative switches, `$0314`/`$FFFE` for CIA1 preemptive ticks) and follows strict **STASH outgoing → reset scratchpad stacks → pure-Wolin `osSchedule()` → FETCH incoming → `rti`** ordering. `stdlib/wolin/os/{kernel,sync,mailbox}.kt` implement SoA TCBs (16 tasks, 8 priorities), O(1) bitmap scheduling, `osSleep`, `Semaphore`, `Mutex.withLock`, `EventFlags`, and `Mailbox`.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), LLVM-MOS SDK (`mos-c64-clang`), 6502 GAS assembly (emitted via LLVM IR `module asm`), VICE (`x64sc -reu`), JUnit 5, Rust (`tools/wolin-build`).

**Spec:** `docs/superpowers/specs/2026-12-15-reu-multitasking-os-design.md`

## Global Constraints

- **Zero-length REU DMA guard:** On the Commodore REC, `reuTransferLength == 0` transfers **65,536 bytes**. Every variable-length DMA slice (`hwStack`, `.zp.noinit`, `.noinit`, `softStack`) MUST check for `len == 0` and skip `$DF01`.
- **Never swap shared ZP globals:** Only `$0002-$0021` (`__rc0..__rc31`) and `.zp.noinit` (`__zp_noinit_start..+size`) are swapped in zero page; `.zp.data` and `.zp.bss` hold shared globals (including LTO-promoted globals and `@zeropage` OS state) and MUST NOT be swapped.
- **Strict STASH-before-schedule ordering:** Outgoing task context MUST be stashed to REU before resetting `S = $FF` / `__rs0 = __stack` and calling `wolin.os.osSchedule$`; incoming task context MUST be fetched only after `osSchedule()` returns.
- **Fetch `__rc0..__rc31` before soft stack:** The incoming soft-stack active slice uses the incoming task's `__rs0` (`$0002-$0003`), so `__rc0..__rc31` MUST be fetched before computing `softLen = __stack - __rs0`.
- **LTO anchoring:** Every Wolin symbol referenced from `OsSwitchRuntime` assembly MUST be declared in `DriverModule` and listed in `@llvm.used` so LLVM LTO `GlobalDCE` never strips or internalizes it.
- **Zero overhead for non-OS programs:** `OsSwitchRuntime` and `__*noinit*` intrinsics are emitted only when declared by `wolin.os`. Existing examples and tests must keep passing unchanged.
- **Run focused Gradle tests after each task;** VICE tests run with `x64sc` under `xvfb-run` with `-reu -reusize 512`.

## Review Focus

- **REU zero-length guard & slice math:** Verify `S == $FF` (0 HW stack bytes), `__rs0 == __stack` (0 soft stack bytes), `__zp_noinit_size == 0`, and `__noinit_size == 0` all skip DMA; verify `softLen > 2048` calls `osPanic(OS_ERR_STACK_OVERFLOW)`. (Tasks 1, 3, 6.)
- **Unified IRQ + cooperative resume:** Verify `os_soft_switch` preserves caller's `I` flag (both `I=0` in `osYield` and `I=1` inside `osSleep`/`Semaphore.wait`), resumes via `rti` → `.soft_resume: rts` without clobbering `A/X/Y/P`, and interoperates with `$0314` (`$01=$36`) and `$FFFE` (`$01=$35`) tick IRQs. (Tasks 3, 6.)
- **Static-stack reentrancy:** Verify two preemptive tasks executing the exact same `noinline` Wolin function with locals, local structs, and 16-bit division (`__udivhi3`) do not corrupt `.zp.noinit`, `.noinit`, `__rc*`, or soft-stack slots. (Task 6.)
- **Preemption-safe stdlib:** Verify `c64/reu.kt`, `wolin/heap.kt`, `wolin/reu_heap.kt`, and `--stack-interp` string interpolation stay corruption-free under preemptive CIA1 timer ticks. (Tasks 2, 6.)
- **Scheduler & sync invariants:** Verify O(1) `HIGHEST_BIT` selection, round-robin rotation within equal priorities, idle task fallback when all app tasks sleep/wait, timeout wakeups removing tasks from wait queues cleanly, and `osTaskExit()` freeing TCB/REU slots for reuse. (Tasks 4, 5, 6.)

---

### Task 1: OS Linker Script (`c64-os.ld`), `--os` CLI Profile, and Driver Linker-Symbol Intrinsics

**Files:**
- Create: `stdlib/link/c64-os.ld`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt`
- Test: `src/test/kotlin/pl/qus/wolin/driver/OsLinkerScriptTest.kt` (new)

**Interfaces:**
- `stdlib/link/c64-os.ld`: `__basic_zp_start = 0x0002`, `__basic_zp_end = 0x0080` (reserving `$0080-$008F`), `__stack = 0xD000`, `INPUT(unmap-basic.o)`, explicitly defines output sections `.zp` (`__zp_noinit_start`, `__zp_noinit_end`, `__zp_noinit_size`) and `.noinit` (`__noinit_start`, `__noinit_end`, `__noinit_size`) so all symbols always resolve even when 0 bytes.
- `Main.kt`: `--os` flag (mutually exclusive with `--hires`, `--all-ram`, `-T`) selects `stdlib/link/c64-os.ld` and sets `stackInterp = true` (also allow standalone `--stack-interp`).
- `DriverModule.kt`: when `wolin.os.__zpNoinitStart`, `__zpNoinitSize`, `__noinitStart`, `__noinitSize`, or `__osStackTop` appear in `externals`, emit 16-bit LLVM IR wrappers returning the linker symbol values (matching `__heapStart`/`__stackBase`).

- [ ] **Step 1: Write failing `OsLinkerScriptTest`**
  Cover: `--os` mutual exclusion with `--hires`/`--all-ram`/`-T`; `DriverModule` emits `__zpNoinitStart`/`__zpNoinitSize`/`__noinitStart`/`__noinitSize`/`__osStackTop` iff declared; linking a trivial program (0-byte `.zp.noinit` and `.noinit`) and a program with non-empty `.zp.noinit` via `c64-os.ld` succeeds and `.map` shows `__basic_zp_end = 0x0080`, `__zp_noinit_start`, `__zp_noinit_size`, `__noinit_start`, `__noinit_size`.
- [ ] **Step 2: Run `OsLinkerScriptTest` and confirm failure** (`./gradlew test --tests pl.qus.wolin.driver.OsLinkerScriptTest`).
- [ ] **Step 3: Implement `stdlib/link/c64-os.ld`, `Main.kt` flags, and `DriverModule.kt` intrinsics.**
- [ ] **Step 4: Run `OsLinkerScriptTest` and existing driver/linker tests.**
- [ ] **Step 5: Commit** `feat(driver): add c64-os linker script, --os flag, and noinit intrinsics`.

---

### Task 2: Preemption-Safe Stdlib (`reu.kt`, `heap.kt`, `reu_heap.kt`) & `--stack-interp`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt`
- Modify: `stdlib/c64/reu.kt`
- Modify: `stdlib/wolin/heap.kt`
- Modify: `stdlib/wolin/reu_heap.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/StackInterpIrTest.kt` (new)

**Interfaces:**
- `ModuleEmitter` / `ExprEmitter`: accept `stackInterp: Boolean = false`. When `true`, `emitStringTemplate` allocates the 256-byte buffer with `alloca [256 x i8], align 1` instead of a module-level `@__wolin_interp_N` global in `.bss`.
- `stdlib/c64/reu.kt`: wrap register setup + `reuCommand` writes in `transfer`, `fill`, and `copy` with IRQ mask save/restore (`val savedI: bool = reuIrqMask; reuIrqMask = true; defer { reuIrqMask = savedI }`).
- `stdlib/wolin/heap.kt`: bracket `heapAlloc`, `heapFree`, `__rcRetain`, `__rcRelease`, `heapBytesUsed`, `heapBytesFree` with `CPU.I` save/restore (`sei` / restore `I`) so implicit `Drop` and `Rc` calls are atomic under preemption without indirect-call overhead.
- `stdlib/wolin/reu_heap.kt`: bracket `reuAlloc`, `reuFree`, `pinInternal`, `reuUnpin`, `reuFlush`, `reuFlushAll` with `CPU.I` save/restore so BAM and 8-slot cache metadata cannot race across preemptive switches.

- [ ] **Step 1: Write failing `StackInterpIrTest`**
  Cover: default mode still emits `@__wolin_interp_0 = internal global [256 x i8]`; `stackInterp = true` emits `alloca [256 x i8]` and zero `@__wolin_interp_*` globals; two template sites in one function get separate stack buffers or properly scoped buffers.
- [ ] **Step 2: Run `StackInterpIrTest` and confirm failure** (`./gradlew test --tests pl.qus.wolin.ir.StackInterpIrTest`).
- [ ] **Step 3: Implement `stackInterp` option in `ExprEmitter`/`ModuleEmitter`/`Main` and critical-section guards in `reu.kt`, `heap.kt`, `reu_heap.kt`.**
- [ ] **Step 4: Run focused IR and existing heap/REU/interpolation tests** (`StackInterpIrTest`, `StringInterp*`, `OwnRunTest`, `RcRunTest`, `ReuHeap*`).
- [ ] **Step 5: Commit** `feat(stdlib,ir): add --stack-interp and preemption-safe REU/heap guards`.

---

### Task 3: REU Context-Switch Runtime (`OsSwitchRuntime.kt`) & IR Verification

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/ir/OsSwitchRuntime.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/OsSwitchRuntimeTest.kt` (new)

**Interfaces:**
- `OsSwitchRuntime.emit(): String` emits LLVM IR declarations + `@llvm.used` anchor + `module asm` implementing:
  - `"wolin.os.__osSoftSwitch"`: saves caller's `P`, `sei; cld`, pushes `.Los_soft_resume`, caller's `P`, `A, X, Y`, jumps to `.Los_do_switch`; `.Los_soft_resume: rts`.
  - `"wolin.os.__osTickIrqKernal"`: `cld; jmp .Los_tick_common` (for `$0314`, after KERNAL `$FF48` pushed `A/X/Y`).
  - `"wolin.os.__osTickIrqHw"`: `cld; pha; txa; pha; tya; pha` falling into `.Los_tick_common` (for `$FFFE`, `$01 = $35`).
  - `"wolin.os.__osStartFirst"`: `sei; cld; jmp .Los_fetch_and_resume`.
  - `.Los_tick_common`: `lda $dc0d`, 16-bit increment `wolin.os.osTicksLo/Hi`, fast exit if `osLockDepth != 0`, decrement `osSliceLeft`, check `osSleepPending` / `osReschedFlag`, fast `pla/tay/pla/tax/pla/rti` or set `osTickEvent = 1; jmp .Los_do_switch`.
  - `.Los_do_switch`: save `S` → `osTcbHwSp[osCurTask]`; STASH 5 slices (HW stack active slice if `S != $FF`, `__rc0..__rc31`, `.zp.noinit` if size != 0, `.noinit` if size != 0, soft stack active slice if `softLen != 0`, calling `wolin.os.osPanic$u8` with `A = 1` if `softLen > 2048`); reset `S = $FF` and `__rc0/__rc1 = __stack`; `jsr "wolin.os.osSchedule$"`; fall into `.Los_fetch_and_resume`.
  - `.Los_fetch_and_resume`: FETCH `__rc0..__rc31` first, then active soft stack (`softLen = __stack - __rs0`), `.zp.noinit`, `.noinit`, and active HW stack; restore `S = osTcbHwSp[osCurTask]`; `pla/tay/pla/tax/pla/rti`.
- `DriverModule.kt`: emits `OsSwitchRuntime.emit()` iff `"wolin.os.__osSoftSwitch"` is in `externals`.

- [ ] **Step 1: Write failing `OsSwitchRuntimeTest`**
  Cover: non-OS programs emit zero OS runtime IR; declaring `wolin.os.__osSoftSwitch` emits all 4 symbols + `@llvm.used` anchor; validating + assembling `OsSwitchRuntime` IR through `Linker.validate` with `mos-c64-clang` produces zero assembler/LLVM errors (checking exact 6502 mnemonics, symbol quoting, and zero-length branch guards).
- [ ] **Step 2: Run `OsSwitchRuntimeTest` and confirm failure** (`./gradlew test --tests pl.qus.wolin.ir.OsSwitchRuntimeTest`).
- [ ] **Step 3: Implement `OsSwitchRuntime.kt` and wire into `DriverModule.kt`.**
- [ ] **Step 4: Run `OsSwitchRuntimeTest` and confirm `mos-c64-clang` assembles and validates cleanly.**
- [ ] **Step 5: Commit** `feat(ir): add REU active-slice 6502 context-switch runtime`.

---

### Task 4: Core `wolin.os` Kernel & O(1) Priority Scheduler

**Files:**
- Create: `stdlib/wolin/os/kernel.kt`
- Modify: `tools/wolin-build/src/resolve.rs` (`STDLIB_ORDER`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/OsKernelCompileTest.kt` (new)

**Interfaces (`package wolin.os`):**
- Constants & enums: `MAX_TASKS = 16`, `TASK_NONE = 0xff`, `NUM_PRIORITIES = 8`, `TASK_SLOT_SIZE = 4096`, `TaskState`, `OsError`.
- Switcher-shared globals (`@zeropage` scalars + `.bss` SoA TCB arrays) matching exact symbol names in `OsSwitchRuntime.kt`.
- `const val HIGHEST_BIT: ubyte[256] = { i -> ... }` compile-time priority LUT.
- Public API:
  - `osInit(reuBase: udword = 0x010000, useKernalIrq: bool = true, tickLatch: uword = 19704, quantum: ubyte = 2): bool` (probes REU, resets TCBs & queues, records IRQ mode & timer config)
  - `osSpawn(entry: uword, arg: uword = 0, prio: ubyte = 1): ubyte` (allocates free TCB + REU slot, synthesizes 8-byte HW stack frame with `osTaskExit - 1`, `PC=entry`, `P=0`, `A=arg.lo`, `X=arg.hi`, `Y=0` + 32-byte `__rc0..__rc31` with `__rs0 = __stack`, stashes to REU, enqueues READY, preempts if running and `prio > curPrio`)
  - `osStart()` (spawns priority-0 idle task, programs CIA1 Timer A, sets `$01` + `$0314` or `$FFFE`, selects initial task, calls `__osStartFirst()`)
  - `osYield()`, `osSleep(ticks: uword)`, `osTaskExit()`, `osTicks(): uword`, `osCurrentTask(): ubyte`
  - `osLock()`, `osUnlock()`, `inline fun osCritical(body: () -> unit)`
  - `osSetPanicHandler(handler: uword)` and `noinline fun osPanic(code: ubyte)`
  - Internal `noinline fun osSchedule()` and wait-queue helpers (`osBlockCurrent`, `osWakeTask`, `osRemoveFromWaitQueue`) for `sync.kt`.

- [ ] **Step 1: Write failing `OsKernelCompileTest`**
  Cover: compiling and linking a minimal program importing `wolin.os.*` with `c64-os.ld` passes sema, IR validation, and full `mos-c64-clang` link; `.map` contains `wolin.os.osSchedule$`, `wolin.os.__osSoftSwitch`, `wolin.os.__osTickIrqKernal`, `wolin.os.__osTickIrqHw`, `wolin.os.__osStartFirst`, and `@zeropage` OS scalars in `.zp.bss` (strictly below `$0080` and outside `.zp`).
- [ ] **Step 2: Run `OsKernelCompileTest` and confirm failure.**
- [ ] **Step 3: Implement `stdlib/wolin/os/kernel.kt` and add `wolin/os/*.kt` to `STDLIB_ORDER` in `tools/wolin-build/src/resolve.rs`.**
- [ ] **Step 4: Run `OsKernelCompileTest` and `cargo test --manifest-path tools/wolin-build/Cargo.toml`.**
- [ ] **Step 5: Commit** `feat(os): implement REU multitasking kernel and O(1) priority scheduler`.

---

### Task 5: Synchronization & IPC Primitives (`sync.kt`, `mailbox.kt`)

**Files:**
- Create: `stdlib/wolin/os/sync.kt`
- Create: `stdlib/wolin/os/mailbox.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OsSyncCompileTest.kt` (new)

**Interfaces (`package wolin.os`):**
- `struct Semaphore`: `init(initial: ubyte = 0)`, `wait(timeout: uword = 0): bool`, `tryWait(): bool`, `signal()`.
- `struct Mutex`: `init()`, `lock()`, `tryLock(): bool`, `unlock()`, `inline fun withLock(body: () -> unit)`.
- `struct EventFlags`: `init()`, `set(mask: uword)`, `clear(mask: uword)`, `get(): uword`, `waitAny(mask: uword, clearOnExit: bool = false, timeout: uword = 0): uword`, `waitAll(mask: uword, clearOnExit: bool = false, timeout: uword = 0): uword`.
- `osKernalMutex: Mutex` + `inline fun osWithKernal(body: () -> unit)` (initialized by `osInit`).
- `struct Mailbox`: 16-entry ring buffer of `uword` with `init()`, `send(msg: uword, timeout: uword = 0): bool`, `trySend(msg: uword): bool`, `recv(out msg: uword, timeout: uword = 0): bool`, `tryRecv(out msg: uword): bool`, `count(): ubyte`.

- [ ] **Step 1: Write failing `OsSyncCompileTest`**
  Cover: compiling and linking a program exercising `Semaphore`, `Mutex.withLock` (including early `return` unlocking via `defer`), `EventFlags`, `osWithKernal`, and `Mailbox` with `c64-os.ld`.
- [ ] **Step 2: Run `OsSyncCompileTest` and confirm failure.**
- [ ] **Step 3: Implement `stdlib/wolin/os/sync.kt` and `stdlib/wolin/os/mailbox.kt`.**
- [ ] **Step 4: Run `OsSyncCompileTest` and `OsKernelCompileTest`.**
- [ ] **Step 5: Commit** `feat(os): add Semaphore, Mutex, EventFlags, and Mailbox primitives`.

---

### Task 6: 6502 / VICE (`-reu`) Integration Tests

**Files:**
- Test: `src/test/kotlin/pl/qus/wolin/it/OsRunTest.kt` (new)

**Test Scenarios (all run on real 6502 via `ViceRunner` with `extraArgs = listOf("-reu", "-reusize", "512")`):**
1. **Cooperative `osYield()` + task argument (`A/X`):** two tasks spawned with distinct `uword` args alternate appending to a shared trace buffer in RAM, proving unified `.soft_resume: rts` switching and initial argument delivery.
2. **Preemptive CIA1 Timer A (`$0314` KERNAL-mapped AND `$FFFE` all-RAM):** two CPU-bound tasks (tight loops with zero `yield`) both increment counters past target thresholds, proving preemptive time-slicing works in both IRQ modes.
3. **Static-stack `.zp.noinit` + soft-stack + division reentrancy stress test:** two equal-priority preemptive tasks repeatedly call the *exact same* `noinline` Wolin function containing multi-word locals, a local struct/array, and 16-bit division (`/` / `%` calling `__udivhi3`); assert 100% checksum match with zero cross-task corruption!
4. **Priority preemption & `osSleep()`:** high-priority task sleeps for N ticks while low-priority task counts; high-priority task immediately preempts on wakeup and records wakeup tick >= start + N.
5. **Sync & IPC:**
   - `Semaphore` producer/consumer + timeout expiration (`wait(timeout)` returns `false` and removes waiter from queue).
   - `Mutex.withLock` guarding a multi-step read-modify-write shared counter under preemption (zero lost updates, including early-return unlock).
   - `EventFlags` (`waitAny` and `waitAll` with `clearOnExit`).
   - `Mailbox` sending a sequence of 32 `uword` messages from producer to consumer under preemption with exact order and sum verification.
6. **Preemption-safe `own T` / `Rc<T>` heap + `--stack-interp`:** two preemptive tasks concurrently allocate/drop `own T` structs and format `"T${id}:${n}"` interpolated strings; assert formatted outputs match and final `heapBytesUsed() == 0`.
7. **Normal task return (`osTaskExit`) & TCB/REU slot reuse:** spawn 20 short-lived tasks sequentially (more than `MAX_TASKS = 16`) that return normally; verify all 20 run and slots are reclaimed cleanly.
8. **Soft-stack overflow detection:** a task intentionally recursing past 2 KiB triggers custom panic handler with `OsError.STACK_OVERFLOW`.

- [ ] **Step 1: Write `OsRunTest` covering all 8 scenarios.**
- [ ] **Step 2: Run `./gradlew test --tests pl.qus.wolin.it.OsRunTest` and fix any real 6502/REU/linker defects uncovered.**
- [ ] **Step 3: Re-run `OsRunTest` plus regression tests (`OwnRunTest`, `RcRunTest`, `ReuHeap*`, `Irq*`).**
- [ ] **Step 4: Commit** `test(it): verify REU multitasking OS on 6502/VICE`.

---

### Task 7: Reference Documentation, Example Program, `wolin-build`, and Final Verification

**Files:**
- Modify: `reference/Stdlib.md`, `reference/Hardware and CPU.md`
- Create: `reference/Multitasking OS.md`
- Create: `examples/multitask_os.kt`, `examples/multitask_os.yml`
- Modify: `tools/wolin-build/src/config.rs`, `tools/wolin-build/src/build.rs`, `tools/wolin-build/README.md` (optional `os: true` / `stack_interp: true` config support, rebuild `wolin-build`)
- Modify: `README.md`

- [ ] **Step 1: Write `reference/Multitasking OS.md`** documenting the REU context-swap model, C64 RAM / ZP / REU memory maps, `c64-os.ld` and `--os` / `--stack-interp`, API reference (`wolin.os.*`), KERNAL mutex rule, no-stack-pointer-sharing rule, and cycle budget; link from `reference/Stdlib.md` and `README.md`.
- [ ] **Step 2: Create `examples/multitask_os.kt` and `examples/multitask_os.yml`** demonstrating 4 concurrent tasks on the C64 screen (two producers posting to a `Mailbox`, a display consumer printing rows under `osWithKernal`, and a periodic border/heartbeat task using `osSleep`).
- [ ] **Step 3: Build `wolin-build` (`cargo build --release --manifest-path tools/wolin-build/Cargo.toml`) and compile `examples/multitask_os.yml`.**
- [ ] **Step 4: Run full test suite (`./gradlew test`) and verify clean git status for planned deliverables.**
- [ ] **Step 5: Commit** `docs: document wolin.os multitasking kernel and add example`.
