# REU-Backed Minimal Multitasking OS (`wolin.os`) Design

**Status:** proposed 2026-12-15.
**Predecessors:**
- `docs/superpowers/specs/2026-12-05-phase2-memory-placement-timing-design.md`
- `docs/superpowers/specs/2026-12-07-reu-heap-and-scoped-borrow-design.md`
- `docs/superpowers/specs/2026-12-08-owning-pointers-and-drop-design.md`
- `docs/superpowers/specs/2026-12-15-rc-design.md`
- `docs/superpowers/specs/2026-12-15-reu-owners-design.md`

**Scope:** a `pico]OS`-inspired preemptive and cooperative multitasking kernel
(`package wolin.os`) for the Commodore 64 with a RAM Expansion Unit (REU),
together with the minimal compiler, linker, and stdlib support needed to make
LLVM-MOS code, static stack frames, dynamic allocation, and string
interpolation safe across concurrent tasks.

---

## 1. Intent

Traditional 6502 RTOS ports (such as `pico]OS` on `cc65`) must split the
256-byte hardware stack (`$0100-$01FF`) into tiny 32- or 64-byte slices, carve
separate software stacks out of scarce C64 RAM, and give up whole-program
static-stack optimizations so shared functions stay reentrant.

With a Commodore REU (1700/1764/1750, Ultimate 64, or VICE `-reu`), DMA moves
bytes between C64 RAM and REU RAM at **1 cycle/byte** (~14× faster than a 6502
copy loop). Instead of shrinking stacks or disabling LLVM-MOS's static-stack
optimization, every task runs at the **same C64 addresses** (full 256-byte
hardware stack, full 2 KiB soft stack window, LLVM-MOS imaginary registers,
and LLVM-MOS static-stack frames), while the kernel's context switcher uses
REU DMA to `STASH` the outgoing task's **active slices** to its REU slot and
`FETCH` the incoming task's slices back.

This gives Wolin a clean, idiomatic, `pico]OS`-class RTOS (priority +
round-robin preemptive scheduler, sleep/timers, semaphores, mutexes, event
flags, mailboxes) with generous per-task stacks, near-zero C64 RAM scaling
cost, and ~0.4–0.9 ms context switches on a 1 MHz C64.

---

## 2. Goals

- **REU active-slice context switching:** `STASH` and `FETCH` only the used
  portions of each task's hardware stack and soft stack, plus `__rc0..__rc31`,
  `.zp.noinit`, and `.noinit`, keeping LLVM-MOS `-O2` LTO static-stack
  optimization intact and safe across tasks.
- **Unified preemptive + cooperative switching:** a task suspended via
  `osYield()` / blocking primitives produces the exact same stack frame as a
  task preempted by the CIA1 tick IRQ, so either path can resume any task via
  `rti`.
- **Two IRQ modes:**
  - **KERNAL-compatible (`$0314`, `$01 = $36`, default):** keeps KERNAL ROM
    mapped so `print`/`println`/`printAt`/Meatloaf work behind `osKernalLock`.
  - **All-RAM hardware IRQ (`$FFFE`, `$01 = $35`):** banks out KERNAL ROM for
    lower tick latency and access to `$E000-$FFFF` RAM.
- **`pico]OS`-class kernel API in pure Wolin (`package wolin.os`):**
  - Up to 16 tasks (`MAX_TASKS = 16`), 8 priority levels (`0..7`), O(1)
    priority bitmap + per-priority round-robin ready queues, idle task at
    priority 0.
  - `osInit`, `osSpawn`, `osStart`, `osYield`, `osSleep`, `osTaskExit`,
    `osTicks`, `osCurrentTask`, `osLock`/`osUnlock`, `osCritical { ... }`.
  - Synchronization & IPC: `Semaphore`, `Mutex` (with `inline fun withLock`),
    `EventFlags` (wait-any / wait-all), and `Mailbox` (ring buffer of `uword`,
    plus `osKernalLock` helper for KERNAL/IEC calls).
- **Preemption-safe compiler & stdlib foundation:**
  - Custom linker script `stdlib/link/c64-os.ld` exporting `.zp.noinit` and
    `.noinit` bounds and reserving `$0080-$008F` as unswapped kernel scratch.
  - Driver-emitted `OsSwitchRuntime.kt` (matching `InterpRuntime.kt` /
    `__heapStart`) so `wolinc` and `wolin-build` work with zero external `.S`
    build steps.
  - Critical-section protection in `c64/reu.kt`, overridable lock hooks in
    `wolin/heap.kt` and `wolin/reu_heap.kt`, and `--stack-interp` for reentrant
    string interpolation buffers.
- **Full verification on VICE (`x64sc -reu`),** reference documentation, and
  an interactive `examples/multitask_os.kt` demo.

---

## 3. Non-goals / anti-goals

- **No stock-C64 (no-REU) multitasking backend in this phase.** The architecture
  assumes a REU (128 KiB minimum, probed via `c64.reu`). A no-REU partitioned
  stack backend would require disabling LLVM-MOS static-stack allocation and is
  deferred.
- **No memory protection or per-task virtual address spaces.** Tasks share
  `.text`, `.rodata`, `.data`, `.bss`, `.zp.data`, `.zp.bss`, and the C64 heap.
- **No stack-pointer sharing across tasks.** Because all tasks reuse the same
  C64 soft-stack window (`$C800-$CFFF`), a task must never pass `addrOf(local)`
  to another task; shared data lives in globals, `heapAlloc`/`own`/`Rc`, or
  REU handles.
- **No dynamic task creation of arbitrary stack sizes or priority inheritance**
  in v1 (all tasks share a fixed 4 KiB REU slot geometry; `Mutex` is a binary
  ownership lock with FIFO/priority wake).
- **No preemptive blocking while holding a `reuRead`/`reuWrite` cache pin.**
  Tasks should release REU cache pins before calling `osSleep`, `wait`, or
  `osYield` to avoid starving the shared 8-slot REU cache.
- **No preemptive reentrancy inside the C64 KERNAL.** KERNAL routines (`chrout`,
  `getin`, IEC/Meatloaf) must be serialized with `osKernalLock`.

---

## 4. Approaches considered

| Approach | Verdict |
|---|---|
| **A — REU active-slice context swap (`STASH`+`FETCH`) via `OsSwitchRuntime.kt` + pure-Wolin `wolin.os`** | **Chosen.** Keeps LLVM-MOS `-O2` LTO static-stack speed, gives every task a full 256 B HW stack + 2 KiB soft stack with zero C64 RAM per-task overhead, switches in ~400–900 cycles, and integrates cleanly with `wolinc` and `wolin-build` using the existing `DriverModule` runtime pattern. |
| B — Partitioned HW stack (4×64 B) + per-task RAM soft stacks + disable static stack | Rejected for this phase: severe 64 B call-depth limit, heavy C64 RAM consumption per task, and forces slow soft-stack codegen across the entire program. |
| C — External `.S` context switcher + C `pico]OS` port via `--rust-archive` | Rejected: splits build tooling (`wolin-build` scans `.kt` only), loses Wolin idioms (`inline fun withLock`, `defer`, SoA structs), and adds C/ABI glue overhead. |
| D — Single `ReuCommand.SWAP` (`0x92`) per context switch | Rejected for general N tasks: `SWAP` exchanges C64 RAM with one REU address at 2 cycles/byte, which only fits 2-task ping-pong. `STASH` (1 cyc/B to outgoing slot) + `FETCH` (1 cyc/B from incoming slot) has the exact same 2 cycles/byte cost and generalizes to arbitrary N tasks. |

Approach A is selected.

---

## 5. LLVM-MOS Execution Context & Empirical Memory Model

Empirical inspection of compiled Wolin ELFs and linker maps (`examples/own.prg.elf`,
`examples/ball_physics.prg.elf`, `examples/io_streams.prg.map`,
`examples/openai_client.prg.map`, `examples/pinball.prg.map`) on LLVM-MOS
`sdk-v23.2.0` establishes the exact runtime state a task owns:

1. **Hardware CPU state:** `PC` (2 B), `P` (1 B), `A`, `X`, `Y` (3 B), and
   hardware stack pointer `S` indexing `$0100-$01FF`.
2. **LLVM-MOS imaginary registers (`$0002-$0021`, 32 B):**
   - `__rc0`/`__rc1` (`$0002-$0003`) = 16-bit soft stack pointer `__rs0`.
   - `__rc2..__rc19` (`$0004-$0015`) = caller-saved imaginary registers.
   - `__rc20..__rc31` (`$0016-$0021`) = callee-saved imaginary registers.
3. **LLVM-MOS static-stack frames (`.zp.noinit` and `.noinit`):**
   - Under `-O2` LTO, LLVM-MOS places non-recursive function locals/spills in
     `.zp.noinit` (linker output section `.zp`, observed 1–17 B across examples;
     e.g. `wolin.heap.heapFree$u16` begins with `STA $2f; STX $30`) and
     `.noinit` (when frames overflow ZP or are larger).
   - `ModuleEmitter.kt` emits all Wolin user globals into `.data`, `.bss`,
     `.rodata`, `.zp.data`, `.zp.bss`, or `.zp.rodata` — never `.zp.noinit` or
     `.noinit`. Therefore, **100% of `.zp.noinit` and `.noinit` is task-private
     static-stack state.**
4. **Shared globals promoted to zero page (`.zp.data`, `.zp.bss`):**
   - LLVM-MOS LTO automatically promotes hot globals (e.g. `wolin.heap.freeHead`)
     into `.zp.bss`. Therefore **`.zp.data` and `.zp.bss` MUST NOT be swapped**;
     only `__rc0..__rc31` and `.zp.noinit` are swapped in zero page.
5. **First `uword` parameter ABI:**
   - Passed in `A` (low byte) and `X` (high byte), verified on `heapFree$u16`.
   - A task entry point `fun worker(arg: uword)` receives `arg` directly from
     its initial `rti` register frame.
6. **Non-switching `interrupt fun` prologues:**
   - Standard `interrupt fun` handlers save clobbered `__rc*` onto the active
     soft stack (`STA ($02),Y`). Because each task has a 2 KiB soft stack,
     ordinary user raster/SID interrupts continue to work transparently on top
     of whichever task is running.

---

## 6. Memory Map, Linker Script, and REU Task Slot Layout

### 6.1 C64 Zero Page (`stdlib/link/c64-os.ld`)

```
$0002-$0021  (32 B)   __rc0..__rc31        SWAPPED per task (__rc0/__rc1 = __rs0)
$0022-..              .zp.data / .zp.bss   SHARED (never swapped; @zeropage OS state lives here)
..-$007F              .zp (.zp.noinit)     SWAPPED per task (__zp_noinit_start .. __zp_noinit_end)
$0080-$008F  (16 B)   OS switcher scratch  UNSWAPPED fixed ZP (__basic_zp_end = 0x0080)
$0090-$00FF           KERNAL ZP            Preserved for KERNAL when $01 = $36
```

Setting `__basic_zp_end = 0x0080` prevents LLVM-MOS from allocating anything in
`$0080-$008F`, giving `OsSwitchRuntime` 16 guaranteed unswapped zero-page bytes:

| Address | Symbol | Purpose |
|---|---|---|
| `$80` | `os_tmp_a` | Temporary `A` save in `os_soft_switch` / DMA helpers |
| `$81` | `os_tmp_p` | Temporary `P` save in `os_soft_switch` |
| `$82-$84` | `os_reu_lo/hi/bank` | Active task's 24-bit REU slot base address |
| `$85-$86` | `os_len_lo/hi` | Computed active soft-stack length (`__stack - __rs0`) |
| `$87-$88` | `os_c64_lo/hi` | Saved `__rs0` during soft-stack DMA setup |
| `$89-$8F` | reserved | Future IRQ chaining / fast-path scratch |

### 6.2 C64 Main RAM (`stdlib/link/c64-os.ld`)

```
$0100-$01FF  (256 B)  Hardware 6502 stack        SWAPPED (active slice $0101+S .. $01FF)
$0400-$07FF  (1 KiB)  Screen RAM                 SHARED
$0801-..              .text, .rodata, .data, .bss SHARED
__noinit_start..end   .noinit                    SWAPPED (LLVM-MOS main-RAM static frames)
__heap_start..$C7FF   C64 RAM Heap               SHARED (heapInit reserves 2 KiB for soft stack)
$C800-$CFFF  (2 KiB)  Active Task Soft Stack     SWAPPED (active slice __rs0 .. $D000)
$D000-$DFFF  (4 KiB)  I/O (VIC, SID, CIA, REU)   Visible under both $01=$36 and $01=$35
$E000-$FFFF  (8 KiB)  KERNAL ROM ($01=$36) or RAM ($01=$35)
```

`stdlib/link/c64-os.ld` sets:
- `__basic_zp_start = 0x0002; __basic_zp_end = 0x0080;`
- `__stack = 0xD000;`
- Exports exact section boundary symbols even when `.zp` or `.noinit` is empty:
  - `__zp_noinit_start`, `__zp_noinit_size`
  - `__noinit_start`, `__noinit_size`
  *(Verified in Task 1 against LLD for both empty and non-empty `.zp.noinit` /
  `.noinit` sections; if `INCLUDE commodore.ld` omits empty `.zp`, `c64-os.ld`
  defines the `.zp` and `.noinit` output sections explicitly so those four
  symbols always resolve.)*

Note on `heap.kt`: `HEAP_STACK_RESERVE` is 4096 B by default (`$C000-$CFFF`),
which safely keeps the C64 heap strictly below `$C000` (well clear of our 2 KiB
`$C800-$CFFF` soft-stack window).

### 6.3 REU Task Slot Layout (4 KiB = 16 × 256-byte Blocks per Task)

Each task owns one 4 KiB (`0x1000`-byte), 256-byte-aligned REU slot. By default
`osInit(reuBase: udword = 0x010000)` places up to 16 task slots contiguously in
REU Bank 1 (`$010000-$01FFFF`, 64 KiB) — leaving REU Bank 0 (`$000000-$00FFFF`,
including `reuScratch` at `$000000` and `reu_heap` BAM) untouched. Optionally,
when `reu_heap` is active, slots can be allocated via `reuAlloc(4096)` (or a
configured `reuBase` bank).

Within each 4 KiB slot (`slotBase = taskReuBase`):

```
slotBase + $0000 .. $00FF  (256 B)   HW stack mirror     (active: slotBase + S + 1 .. +$FF)
slotBase + $0100 .. $011F  ( 32 B)   __rc0..__rc31       (fixed 32 B)
slotBase + $0120 .. $01FF  (224 B)   .zp.noinit mirror   (len = __zp_noinit_size, max 224 B)
slotBase + $0200 .. $07FF  (1536 B)  .noinit mirror      (len = __noinit_size, max 1536 B)
slotBase + $0800 .. $0FFF  (2048 B)  Soft stack mirror   (active: slotBase + $1000 - len .. +$0FFF)
```

### 6.4 Active-Slice Formulas & Hardware Safety Rules

1. **Hardware stack (`$0100-$01FF`):**
   - If `S == $FF`: skip DMA (0 bytes active).
   - Otherwise: `len = $FF - S` (1..255), `c64 = $0101 + S`, `reu = slotBase + (S + 1)`.
2. **Imaginary registers (`$0002-$0021`):**
   - Always `len = 32`, `c64 = $0002`, `reu = slotBase + $0100`.
3. **`.zp.noinit`:**
   - If `__zp_noinit_size == 0`: skip DMA.
   - Otherwise: `len = __zp_noinit_size`, `c64 = __zp_noinit_start`, `reu = slotBase + $0120`.
4. **`.noinit`:**
   - If `__noinit_size == 0`: skip DMA.
   - Otherwise: `len = __noinit_size`, `c64 = __noinit_start`, `reu = slotBase + $0200`.
5. **Soft stack (`$C800-$CFFF`):**
   - Compute `softLen = __stack - __rs0`.
   - If `softLen == 0`: skip DMA.
   - If `softLen > 2048` (high byte `> 8`, or `== 8 && lo != 0`): branch to `osPanic(OS_ERR_STACK_OVERFLOW)`!
   - Otherwise: `c64 = __rs0`, `reu = slotBase + $1000 - softLen`, `len = softLen`.
6. **Zero-length DMA guard (CRITICAL):**
   - The Commodore REC treats `reuTransferLength == 0` as **65,536 bytes**.
   - Every variable-length slice (`hwStack`, `.zp.noinit`, `.noinit`, `softStack`)
     **must check for zero length and skip the `$DF01` write**.

### 6.5 Cycle Budget (PAL 1 MHz C64, 19,656 cycles / 50 Hz frame)

- **Non-switching timer tick (fast path):** ~45–60 cycles (~0.3% of a frame).
- **Full context switch** (typical 40 B HW + 32 B `__rc` + 16 B `.zp.noinit` +
  0–32 B `.noinit` + 96 B soft stack = ~184–216 B):
  - `STASH` + `FETCH` DMA: ~370–430 cycles
  - Register/DMA setup + O(1) Wolin `osSchedule()`: ~250–380 cycles
  - **Total: ~620–810 cycles (~0.6–0.8 ms, ~3–4% of one 50 Hz frame).**

---

## 7. Context-Switch Engine (`OsSwitchRuntime.kt`)

Following the exact pattern of `InterpRuntime.kt` and `__heapStart`/`__stackBase`
in `DriverModule.kt`, the low-level switcher lives in a dedicated compiler
runtime emitter `src/main/kotlin/pl/qus/wolin/ir/OsSwitchRuntime.kt` and is
emitted into the driver LLVM module **only** when `wolin.os.__osSoftSwitch` is
declared by the linked program (zero cost to non-OS programs).

### 7.1 Ordering Invariant (No Conflict with Pure-Wolin `osSchedule`)

Because `osSchedule()` is written in pure Wolin, LLVM-MOS may allocate its own
locals in `__rc*`, `.zp.noinit`, `.noinit`, and the stacks. The switcher
guarantees zero interference via strict ordering:

1. **Entry (`I = 1`):** outgoing `A, X, Y, P, PC` are already on outgoing HW stack; save `S` into `osTcbHwSp[osCurTask]`.
2. **`STASH` outgoing task's 5 slices** into `osTcbReu*[osCurTask]` (pure 6502 asm touching only `$80-$8F` and `$DF00-$DF0A`).
3. **Reset stacks to a clean scratchpad:** `ldx #$ff; txs; lda #<__stack; sta __rc0; lda #>__stack; sta __rc1`.
4. **`jsr "wolin.os.osSchedule$"`:** pure Wolin runs freely on the clean scratchpad, advances sleeping timers / round-robin rotation, picks the highest-priority `READY` task into `osCurTask`, and returns.
5. **`FETCH` incoming task's 5 slices** from `osTcbReu*[osCurTask]` (fetching `__rc0..__rc31` *before* soft stack so incoming `__rs0` is in place!).
6. **Restore incoming `S`:** `ldy osCurTask; ldx osTcbHwSp,y; txs; pla; tay; pla; tax; pla; rti`.

### 7.2 Entry Points

`OsSwitchRuntime` defines four `naked` / `module asm` symbols matching
`internal external fun` declarations in `stdlib/wolin/os/kernel.kt`:

1. **`wolin.os.__osSoftSwitch` (cooperative switch via `jsr`):**
   - Saves caller's `P` (preserving caller's `I` flag!), sets `sei; cld`, pushes
     the exact address of `.Los_soft_resume` + caller's `P` + `A, X, Y`, then
     jumps to `.Los_do_switch`.
   - When this task is later resumed by `rti`, `rti` restores caller's `P` and
     jumps to `.Los_soft_resume: rts`, which pops the original `jsr` return
     address (`RET - 1`), adds `+1`, and returns with `A/X/Y/P` untouched!
   - Works identically whether called with `I=0` (`osYield()`) or `I=1` (inside
     a `critical` block in `osSleep` / `Semaphore.wait`).
2. **`wolin.os.__osTickIrqKernal` (installed at `$0314`, `$01 = $36`):**
   - KERNAL `$FF48` has already pushed `PC_hi, PC_lo, P, A, X, Y`!
   - Simply executes `cld` and jumps to `.Los_tick_common`.
3. **`wolin.os.__osTickIrqHw` (installed at `$FFFE`, `$01 = $35`):**
   - Executes `cld; pha; txa; pha; tya; pha` and falls into `.Los_tick_common`.
   - `.Los_tick_common` acknowledges CIA1 (`lda $dc0d`), increments 16-bit
     `osTicksLo/Hi`, skips switch if `osLockDepth != 0`, decrements
     `osSliceLeft`, and checks `osSleepPending` / `osReschedFlag`. If no switch
     is needed, pops `Y, X, A` and executes `rti` (fast path, ~50 cycles).
     Otherwise sets `osTickEvent = 1` and jumps to `.Los_do_switch`.
4. **`wolin.os.__osStartFirst` (never returns):**
   - Called once by `osStart()` after `osCurTask` is set to the first ready
     task (with `I = 1`). Discards `main()`'s boot stack and jumps straight to
     `.Los_fetch_and_resume` (`FETCH` incoming task → `txs` → `pla/tay/pla/tax/pla/rti`).

### 7.3 LTO Symbol Anchoring

All Wolin globals and functions referenced by `OsSwitchRuntime` assembly
(`wolin.os.osSchedule$`, `wolin.os.osPanic$u8`, `wolin.os.osCurTask`,
`wolin.os.osTcbHwSp`, `wolin.os.osTcbReuLo`, `wolin.os.osTcbReuHi`,
`wolin.os.osTcbReuBank`, `wolin.os.osTicksLo`, `wolin.os.osTicksHi`,
`wolin.os.osLockDepth`, `wolin.os.osSliceLeft`, `wolin.os.osSleepPending`,
`wolin.os.osReschedFlag`, `wolin.os.osTickEvent`) are declared `external` in
`DriverModule.kt` and anchored in `@llvm.used` so LLVM LTO `GlobalDCE` never
internalizes, renames, or strips them.

---

## 8. Kernel Data Structures & Scheduling (`stdlib/wolin/os/kernel.kt`)

### 8.1 Configuration Constants

- `MAX_TASKS: ubyte = 16` (`TASK_NONE: ubyte = 0xff`)
- `NUM_PRIORITIES: ubyte = 8` (`0` = idle, `1..7` = application priorities)
- `TASK_SLOT_SIZE: uword = 4096` (4 KiB per task in REU)
- `DEFAULT_SLICE_TICKS: ubyte = 2` (configurable quantum for round-robin)
- `DEFAULT_TICK_HZ: ubyte = 50` (CIA1 Timer A latch = `19704` PAL / `20454` NTSC; configurable latch parameter)

### 8.2 SoA Task Control Block Storage

All hot TCB fields are Structure-of-Arrays (SoA) indexed by `tid: ubyte`
(`0..15`) for direct `LDA addr,Y` / `STA addr,Y` access from both Wolin and
assembly:

```kotlin
enum TaskState { FREE = 0, READY, RUNNING, SLEEPING, WAITING, DEAD }
enum OsError   { STACK_OVERFLOW = 1, NO_REU, NO_IDLE_TASK, INVALID_TASK }

// Hot switcher-shared globals (@zeropage -> .zp.bss, never swapped)
@zeropage internal var osCurTask: ubyte = 0
@zeropage internal var osLockDepth: ubyte = 0
@zeropage internal var osSliceLeft: ubyte = 2
@zeropage internal var osSleepPending: ubyte = 0
@zeropage internal var osReschedFlag: ubyte = 0
@zeropage internal var osTickEvent: ubyte = 0
@zeropage internal var osTicksLo: ubyte = 0
@zeropage internal var osTicksHi: ubyte = 0

// Switcher-shared TCB arrays (.bss, never swapped)
internal var osTcbHwSp: ubyte[16]
internal var osTcbReuLo: ubyte[16]
internal var osTcbReuHi: ubyte[16]
internal var osTcbReuBank: ubyte[16]

// Scheduler-only TCB arrays (.bss, never swapped)
internal var osTcbState: ubyte[16]
internal var osTcbPrio: ubyte[16]
internal var osTcbNext: ubyte[16]      // intrusive singly-linked queue index (0xFF = none)
internal var osTcbSleepLo: ubyte[16]   // remaining sleep/timeout ticks
internal var osTcbSleepHi: ubyte[16]
internal var osTcbWaitResult: ubyte[16] // 0 = OK, 1 = TIMEOUT
internal var osTcbWaitObj: uword[16]   // address of Semaphore/Mutex/EventFlags waited on
internal var osTcbEventMask: uword[16] // EventFlags mask waited on
internal var osTcbEventAll: bool[16]   // wait-all vs wait-any
```

### 8.3 O(1) Priority Bitmap + Round-Robin Ready Queues

- `readyMask: ubyte` — bit `p` (`0..7`) is `1` iff priority queue `p` is non-empty.
- `readyHead: ubyte[8]`, `readyTail: ubyte[8]` — FIFO queue per priority.
- `const val HIGHEST_BIT: ubyte[256] = { i -> ... }` — compile-time lookup table
  returning the index of the highest set bit (`0..7`) in O(1) (`LDA HIGHEST_BIT,X`).
- On `osSchedule()`:
  1. If `osTickEvent != 0`: clear `osTickEvent`, walk sleeping/timeout-waiting
     tasks once (decrementing 16-bit remaining ticks; on zero, remove from
     wait queue if needed, set `osTcbWaitResult[t] = 1` if timed out, enqueue
     into ready queue, update `osSleepPending`).
  2. If `osTcbState[osCurTask] == TaskState.RUNNING`: set to `READY` and enqueue
     at the tail of its priority queue (round-robin rotation!).
  3. Pick `topPrio = HIGHEST_BIT[readyMask]`, dequeue `next = readyHead[topPrio]`,
     set `osTcbState[next] = TaskState.RUNNING`, `osCurTask = next`,
     `osSliceLeft = osQuantum`, `osReschedFlag = 0`.

### 8.4 Task Lifecycle API

```kotlin
fun osInit(
    reuBase: udword = 0x010000,
    useKernalIrq: bool = true,
    tickLatch: uword = 19704,   // ~50 Hz PAL
    quantum: ubyte = 2
): bool

fun osSpawn(entry: uword, arg: uword = 0, prio: ubyte = 1): ubyte
fun osStart()                   // installs CIA1 + IRQ vector, starts highest-prio task
fun osYield()
fun osSleep(ticks: uword)
fun osTaskExit()                // marks task DEAD/FREE, reschedules, never returns
fun osTicks(): uword
fun osCurrentTask(): ubyte
fun osLock()                    // increments osLockDepth, sets CPU.I = true (nestable)
fun osUnlock()                  // decrements osLockDepth, clears CPU.I when 0
inline fun osCritical(body: () -> unit)
fun osSetPanicHandler(handler: uword)
```

`osSpawn` synthesizes the 8-byte initial HW stack tail (`$01F8-$01FF`: `Y=0`,
`X=arg.hi`, `A=arg.lo`, `P=0`, `PC=entry`, return address `osTaskExit - 1`) and
32-byte initial `__rc0..__rc31` (`__rs0 = __stack`), `STASH`es both to the
task's REU slot, sets `osTcbHwSp[tid] = 0xF7`, and enqueues the task as `READY`.
If `osSpawn` is called while the OS is already running and the new task has
higher priority than `osCurTask`, it triggers `__osSoftSwitch()` immediately.

---

## 9. Synchronization & IPC Primitives

### 9.1 `stdlib/wolin/os/sync.kt`

- **`struct Semaphore`** (`count: ubyte`, `waitHead: ubyte`, `waitTail: ubyte`):
  - `init(initial: ubyte = 0)`
  - `wait(timeout: uword = 0): bool` — if `count > 0`, decrements and returns
    `true`; otherwise puts `osCurTask` onto the wait queue (with optional
    timeout), marks `WAITING`, calls `__osSoftSwitch()`, returns `waitResult == 0`.
  - `tryWait(): bool` — non-blocking.
  - `signal()` — if a waiter exists, wakes the highest-priority (or head) waiter
    and requests reschedule if its priority exceeds `osCurTask`; else increments
    `count`. Safe to call from non-switching ISRs (sets `osReschedFlag = 1` if
    `osLockDepth > 0` or in ISR).
- **`struct Mutex`** (`locked: bool`, `owner: ubyte`, `waitHead: ubyte`, `waitTail: ubyte`):
  - `init()`, `lock()`, `tryLock(): bool`, `unlock()`.
  - `inline fun withLock(body: () -> unit)` — acquires lock, registers
    `defer { unlock() }`, runs `body()`. Zero overhead, early-return safe!
- **`struct EventFlags`** (`bits: uword`, `waitHead: ubyte`, `waitTail: ubyte`):
  - `init()`, `set(mask: uword)`, `clear(mask: uword)`, `get(): uword`.
  - `waitAny(mask: uword, clearOnExit: bool = false, timeout: uword = 0): uword`
  - `waitAll(mask: uword, clearOnExit: bool = false, timeout: uword = 0): uword`
- **`osKernalMutex: Mutex` + `inline fun osWithKernal(body: () -> unit)`:**
  - Shared mutex for serializing non-reentrant C64 KERNAL / screen / IEC calls.

### 9.2 `stdlib/wolin/os/mailbox.kt`

- **`struct Mailbox`** — fixed-capacity ring buffer of `uword` messages
  (`buf: uword[16]`, `head`, `tail`, `count`, `notEmpty: Semaphore`, `notFull: Semaphore`, `guard: Mutex` / critical sections):
  - `init()`
  - `send(msg: uword, timeout: uword = 0): bool`
  - `trySend(msg: uword): bool`
  - `recv(out msg: uword, timeout: uword = 0): bool` (or `recv(): uword` / `tryRecv`)
- Because `Mailbox` carries `uword` handles (or paired `udword` REU handles via
  `ReuMailbox`), tasks can safely pass heap addresses, command codes, or
  REU-backed buffers across tasks without touching each other's stacks.

---

## 10. Compiler, Driver & Stdlib Thread-Safety Changes

1. **Linker script `stdlib/link/c64-os.ld` & CLI flag `--os`:**
   - Add `--os` to `Main.kt` (mutually exclusive with `--hires`, `--all-ram`,
     `-T`), selecting `stdlib/link/c64-os.ld` and enabling `--stack-interp`.
   - Keep `-T` compatible so `wolin-build` (`linker: ../../stdlib/link/c64-os.ld`)
     works directly too.
2. **Driver intrinsics & `OsSwitchRuntime.kt` ([DriverModule.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt)):**
   - Emit `__zpNoinitStart()`, `__zpNoinitSize()`, `__noinitStart()`,
     `__noinitSize()`, `__osStackTop()` when declared by `wolin.os`.
   - Emit `OsSwitchRuntime.emit()` + `@llvm.used` anchor when
     `wolin.os.__osSoftSwitch` is declared.
3. **Reentrant string interpolation (`--stack-interp`):**
   - In `ExprEmitter.kt`, when `stackInterp = true` (enabled by `--os` or
     explicit `--stack-interp`), emit `alloca [256 x i8]` in the function entry
     block instead of a static `@__wolin_interp_N` global in `.bss`.
   - Because each task has its own 2 KiB REU-swapped soft stack, `"${expr}"`
     becomes 100% reentrant across tasks *and* eliminates 256 B/site static
     `.bss` bloat.
4. **Preemption-safe REU driver ([stdlib/c64/reu.kt](file:///home/qus/dev/_c64/wolin-new/stdlib/c64/reu.kt)):**
   - Bracket register writes + `reuCommand` store in `transfer`, `fill`, and
     `copy` with saving/restoring `CPU.I` (`val savedI = maskInterrupts;
     maskInterrupts = true; defer { maskInterrupts = savedI }`). Costs ~10
     cycles and makes every REU DMA safe under preemptive ticks.
5. **Preemption-safe heap & REU heap ([heap.kt](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/heap.kt), [reu_heap.kt](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/reu_heap.kt)):**
   - Add an internal critical-section guard around `heapAlloc`, `heapFree`,
     `__rcRetain`, `__rcRelease`, and `reuAlloc`/`reuFree`/`reuPin*`/`reuUnpin`/`reuFlush*`:
     save/restore `CPU.I` when `osHeapLockEnabled` (or simply a lightweight
     `sei`/`restore I` critical section — or an optional lock callback
     `var heapLockFn` / `var heapUnlockFn` defaulting to null, set by `osInit()`!).
   - Using an optional lock hook (`heapSetLock(lockFn, unlockFn)` / `reuHeapSetLock(...)`
     or a `@zeropage var __osActive: bool` flag checking `osLock`/`osUnlock`)
     keeps single-task programs at virtually zero overhead while making
     compiler-inserted `Drop`, `Rc`, and `reuOwn` operations safe under
     preemption!
   - Even simpler and faster: masking `CPU.I` (`save I; sei ... restore I`)
     inside `heapAlloc`/`heapFree`/`__rcRetain`/`__rcRelease` takes ~8 cycles
     with zero indirect calls and works even before `osInit()`! For `reu_heap`
     (which runs DMA), `reu.kt` already masks `CPU.I` during DMA and
     `reu_heap` guards cache table mutations with `osLock()`/`osUnlock()` (or
     `save I; sei ... restore I`, since cache lookups are short ~100-cycle
     loops).
6. **`wolin-build` stdlib ordering ([tools/wolin-build/src/resolve.rs](file:///home/qus/dev/_c64/wolin-new/tools/wolin-build/src/resolve.rs)):**
   - Add `wolin/os/kernel.kt`, `wolin/os/sync.kt`, `wolin/os/mailbox.kt` to
     `STDLIB_ORDER` (and add optional `stack_interp: true` or `os: true` config
     key in `tools/wolin-build/src/config.rs` if desired).

---

## 11. Verification Strategy

1. **Compiler & IR unit tests (`JUnit 5`):**
   - `--os` / `--stack-interp` CLI validation and IR emission (`alloca [256 x i8]`
     vs static `@__wolin_interp_N`).
   - `DriverModule` emits `OsSwitchRuntime` + `@llvm.used` + `__*noinit*`
     intrinsics iff `wolin.os` is referenced; non-OS programs emit zero OS IR.
   - `c64-os.ld` links cleanly with `mos-c64-clang` for both empty and non-empty
     `.zp.noinit` and `.noinit`, verifying `__basic_zp_end == 0x80` and exact
     symbol addresses in the `.map`.
2. **Real 6502 / VICE (`x64sc -reu -reusize 512`) integration tests (`OsRunTest.kt`):**
   - **Cooperative `osYield()`:** two tasks alternating updates into result RAM,
     verifying exact interleaving and clean return through `.soft_resume`.
   - **Preemptive CIA1 Timer A tick (`$0314` KERNAL-mapped AND `$FFFE` all-RAM):**
     two CPU-bound tasks (no `yield`) both make progress and hit target counts.
   - **Static-stack `.zp.noinit` & soft-stack isolation stress test:** two
     preemptive tasks simultaneously calling the *same* `noinline` Wolin function
     with multi-word locals + local struct/array + division (`__udivhi3`) and
     verifying every computed checksum matches expected values with zero
     cross-task corruption!
   - **Sync & IPC:** `osSleep` timing order, `Semaphore` producer/consumer,
     `Mutex.withLock` mutual exclusion under preemption, `EventFlags`
     (`waitAny` + `waitAll`), `Mailbox` message transfer.
   - **Heap + `own T` / `Rc<T>` + `--stack-interp` under preemption:** two tasks
     concurrently allocating/dropping `own T` and formatting `"t=${id}"` strings,
     ending with `heapBytesUsed() == 0`.
   - **Task exit & slot reuse:** spawning a short-lived task that returns
     normally into `osTaskExit()`, then spawning a new task that reuses its TCB
     and REU slot.
   - **Stack overflow detection:** intentionally blowing past 2 KiB soft stack
     triggers `osPanic(OS_ERR_STACK_OVERFLOW)`.
3. **Interactive example (`examples/multitask_os.kt` + `examples/multitask_os.yml`):**
   - Runs 3–4 concurrent tasks on C64 screen (e.g., two independent counters /
     producers feeding a `Mailbox`, a display task printing rows under
     `osWithKernal`, and a periodic border/heartbeat task using `osSleep`).
