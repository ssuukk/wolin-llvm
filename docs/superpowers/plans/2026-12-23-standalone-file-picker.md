# Standalone File Picker Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Move the IEC file requester out of Write into a standalone `.wproc` with its own REU budget and a shared request/result protocol.

**Architecture:** A 64-byte request block and 64-byte result block live in free OS-owned REU Bank 0 (`$7E00`/`$7E40`), accessed through a new `GuiIecOp.FILE_REQ` syscall staging operation. Write launches `PICKER` via `guiIecOpExec`, polls the result block and task state, then performs Open/Save. The standalone picker uses full 240-entry `iec_dir.kt`, opens its own GUI window, and writes a structured result before exiting.

**Tech Stack:** Wolin Kotlin (`wolinc`), no-KERNAL GUI OS syscalls, REU DMA, `iec_dir.kt`, VICE/Meatloaf.

**Spec:** `docs/superpowers/plans/2026-12-23-standalone-file-picker.md`

## Global Constraints

- GUI OS runs UTF-8 only; filenames are byte strings up to 48 bytes in the picker protocol.
- Bank 0 asset/runtime ranges are single-owner; update layout docs and `ReuBank0LayoutTest` when adding the `$7E00-$7E7F` picker block.
- Write resident end must stay below `$B000`; picker must compile within the 24 KiB `.wproc` window.
- `PICKER` must be built into `examples/gui_os/meatloaf/`, `disk.d64`, `meatloaf.d81`; REU-only boot needs `PICKER` available on the boot device or a fallback.

## Review Focus

- Parent waiting when picker launch fails, crashes, or closes without selecting.
- Filename bytes containing non-ASCII UTF-8; length limits must not split/truncate unexpectedly.
- Multiple/stale request cycles: result block magic must prevent reading stale data.
- Picker's own REU allocation succeeds with 240 entries; no silent blank list.
- Write REU/ext layout after removing requester overlays must still fit and open files normally.

### Task 1: Shared Bank 0 picker block and `FILE_REQ` syscall

**Files:**
- Modify: `stdlib/wolin/gui/syscalls.kt` (`GuiIecOp`, Bank 0 offsets, wrapper)
- Modify: `stdlib/wolin/gui/iec_io.kt` (op dispatch)
- Test: `src/test/kotlin/pl/qus/wolin/it/ReuBank0LayoutTest.kt`

**Interfaces:**
- Produces: `GUI_FILE_PICK_REQ_REU_OFF=0x7E00`, `GUI_FILE_PICK_RES_REU_OFF=0x7E40`, `GUI_FILE_PICK_BLOCK_SIZE=64`, `guiIecOpFilePick(which: ubyte, len: ubyte): ubyte`.
- Produces: `GuiIecOp.FILE_REQ = 7` with subops store/load request/result.

- [ ] **Step 1:** Add layout guard regions for request/result blocks in `ReuBank0LayoutTest` and confirm they sit between BAM and boot path with no overlap.
- [ ] **Step 2:** Implement syscalls constants/wrapper and kernel dispatch using `osLock` + `swapOut`/`swapIn` through `$0300`.
- [ ] **Step 3:** Run `./gradlew test --tests pl.qus.wolin.it.ReuBank0LayoutTest` and build kernel.

### Task 2: File picker IPC client library

**Files:**
- Create: `stdlib/wolin/gui/client/file_pick.kt`

**Interfaces:**
- Produces: `FILE_REQ_*` status/mode constants, `FILE_PICK_*` block constants.
- Produces: `filePickStoreBlock`, `filePickLoadBlock`, `filePickRun(mode, device, nameBuf, nameLen, bootDev, outName, maxName): ubyte`, `filePickLastDevice`, `filePickLastLen`.

- [ ] **Step 1:** Implement block marshal/unmarshal using `guiSysBatchLock`/`sysGuiBatchLock`.
- [ ] **Step 2:** Implement launch (`guiIecOpBootPath(0)` + `PICKER` + `guiIecOpExec`) and result polling with task-free detection.
- [ ] **Step 3:** Compile against Write app after Task 4 wiring.

### Task 3: Standalone picker app

**Files:**
- Create: `examples/gui_os/app_picker.kt` (adapted from `file_req.kt` UI)
- Modify: `examples/gui_os/build.sh` (build `app_picker.prg`, deploy `PICKER`, add to disk images)
- Delete obsolete: `stdlib/wolin/gui/client/file_req.kt`

- [ ] **Step 1:** Receive request block, open `Open`/`Save` window, load directory with full `IEC_DIR_MAX_ENTRIES` + parent row.
- [ ] **Step 2:** Handle keyboard/mouse/close; on accept/cancel store result block; exit.
- [ ] **Step 3:** Compile test `GuiClientCompileTest` for picker, verify size and no resident overflow.

### Task 4: Wire Write to standalone picker

**Files:**
- Modify: `examples/gui_os/app_write.kt` (replace modal state/event branches with synchronous `filePickRun`)
- Modify: `examples/gui_os/build.sh` (remove `iec_dir.kt`/`--file-section`, add `file_pick.kt`)
- Modify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`

- [ ] **Step 1:** Replace `beginFileReq`/`finishFileReq`/event-loop picker branches.
- [ ] **Step 2:** Rebuild Write and verify resident/overlay sizes and no file-request references remain.
- [ ] **Step 3:** Run compile tests and existing file/browser tests.

### Task 5: Docs and final verification

**Files:**
- Modify: `reference/Multitasking OS.md`, `examples/gui_os/README.md`
- Possibly `docs/superpowers/plans/...` ledger

- [ ] **Step 1:** Document picker block, `FILE_REQ` op, standalone picker launch, memory layout.
- [ ] **Step 2:** Run build + targeted Gradle tests; verify binaries and remote deployment requirements.
