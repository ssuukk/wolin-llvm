# Wolin GUI OS Shared Libraries (`.wlib`) Implementation Plan

> **For agentic workers:** Implement task-by-task, verifying each layer with unit and 6502 VICE integration tests before moving on.

**Goal:** Implement REU-backed, demand-paged, preemption-safe shared libraries (`.wlib`, Option 1) in `wolinc`, the GUI microkernel, `boot.prg`, and GUI OS apps (`GUIKIT` slot 0, `IECLIB` slot 1).

**Spec:** `docs/superpowers/specs/2026-12-25-gui-os-shared-libraries-design.md`

## Tasks

### Task 1: Compiler & linker support (`--os-gui-lib <slot>` and `--wlib <exports>`)
- Create `stdlib/link/c64-gui-lib.ld` (VMA `$A000–$BFFF`, 16 B `WL1` header + `JMP` table, `zpAvail = 0`, link-time `ASSERT`s for `.data`/`.bss`/`.noinit` == 0 and `<= $C000`).
- Update `stdlib/link/c64-gui-proc.ld` to support `__wlib_enabled` (`__proc_ram_limit = $A000`, `__ovl_win_base = $9000` when overlays are also used).
- Update `src/main/kotlin/pl/qus/wolin/driver/Main.kt`, `Linker.kt`, `DriverModule.kt`, and `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`:
  - Parse `--os-gui-lib <slot>` (`0..7`) and repeatable `--wlib <exports>`.
  - Reject `--os-gui-lib` combined with `--wlib` or other target profiles.
  - Collect exported symbols (non-private, non-inline, non-external, non-fixed-address, non-generic functions and struct/trait methods), emit `.wlib_header` + `JMP` table + `@llvm.used` in `DriverModule`, and write `<output>.exports`.
  - In `ModuleEmitter`, when `wlibImports` contains a function or method symbol, emit the `sysGuiLibEnter` → `call inttoptr (i16 addr)` → `sysGuiLibLeave` trampoline instead of its body.
- Add compiler unit test verifying `.wlib` build, `.exports` generation, stateless assertions, and `.wproc --wlib` trampoline codegen.

### Task 2: Kernel `.wlib` runtime, switcher hooks, and syscalls
- Optimize `OS_HIGHEST_BIT` in `stdlib/wolin/os/kernel.kt` (16-byte nibble table) to free ~220 B in `kernel.prg`.
- Add page-2 `.wlib` control block (`$0260–$0279`) initialization in `osInit`/`osSpawn` and `osLibInit(bank: ubyte): ubyte` in `stdlib/wolin/os/kernel.kt` / `loader.kt`.
- Add `__wolin_wlib_fetch` and `.Los_chk_lib` preemption-restore logic to `src/main/kotlin/pl/qus/wolin/ir/OsSwitchRuntime.kt`.
- Add fixed syscalls `sysGuiLibEnter^0x0966` and `sysGuiLibLeave^0x0969` to `src/main/kotlin/pl/qus/wolin/ir/GuiSyscallRuntime.kt` and `stdlib/wolin/gui/syscalls.kt`.

### Task 3: End-to-end 6502 VICE integration test (`GuiSharedLibRunTest.kt`)
- Build two `.wlib`s (Slot 0 and Slot 1) and two `.wproc` apps calling both libraries + `gui_server` (Bank 5, overlapping `$A000–$BFFF`).
- Verify in VICE:
  - Direct calls into Slot 0 and Slot 1 return accurate values (structs, pointers, slices, multi-arg calls).
  - Preemption mid-library call by `gui_server` (`$6000–$BFFF`) and by a peer app in Slot 1 cleanly restores Slot 0 before resuming Task A.
  - Multiple calls to the same `.wlib` hit the fast path (`osActiveLib == slot`).

### Task 4: Build `GUIKIT` (Slot 0) and `IECLIB` (Slot 1), migrate GUI OS apps & `boot.prg`
- Update `examples/gui_os/boot.kt` to clear Bank 6 slot headers and load `GUIKIT` (Bank 6:`$0000`) and `IECLIB` (Bank 6:`$2000`).
- Update `examples/gui_os/kernel.kt` to reserve Bank 6 via `osAllocProcBank()` and call `osLibInit(libBank)`.
- Update `examples/gui_os/build.sh` to build `guikit.wlib` + `ieclib.wlib`, pack them into Bank 6 of `gui_os.reu`, copy `GUIKIT`/`IECLIB` to `meatloaf/`, `disk.d64`, and `meatloaf.d81`, and link GUI apps against `--wlib`.
- Check every app's new binary size and verify all apps (including `WEB` and `TIMESYNC`!) fit cleanly onto `disk.d64` again!

### Task 5: Full build, docs, and regression test verification
- Update `examples/gui_os/README.md` and `GuiClientCompileTest.kt`.
- Run `sh examples/gui_os/build.sh` and the full Gradle test suite (`GuiSharedLibRunTest`, `GuiClipboardRunTest`, `GuiClientCompileTest`, `GuiPhase3RunTest`, `ReuBank0LayoutTest`, `TextDocRunTest`, `GuiClientToolkitRunTest`).
