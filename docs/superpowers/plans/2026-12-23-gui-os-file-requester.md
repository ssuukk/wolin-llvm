# GUI OS File Requester Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** Add reusable modal IEC file requester library with device 8..30 selection and wire it into app_write Open/Save As.

**Architecture:** `stdlib/wolin/gui/client/file_req.kt` keeps small resident state + wrappers, puts parser/core in `.ovl6` and UI in `.ovl7`, stores up to 64 entries in `ReuSlotTable`. app_write passes its client area rect and routes events while active.

**Tech Stack:** Wolin, LLVM-MOS, Gradle/JUnit, VICE.

**Spec:** `docs/superpowers/specs/2026-12-23-gui-os-file-requester-design.md`

## Global Constraints

- Requester code in `.ovl6`/`.ovl7`; callers must leave both overlays free.
- Device range 8..30 inclusive (Meatloaf multi-device support).
- Use `sysGuiBatchLock` around `guiSysBatchBuf`/IEC operations.
- 1541-safe device probe: only send `UTF8:1` after `X?` returns `09`.
- Preserve app_write overlay0/1/2 budgets and resident headroom ($B000 limit).
- No dead unused prompt branches after migration unless harmless.

## Review Focus

- Device editing/commit and wrap around 8..30; invalid entries rejected.
- Directory parser handles 1541/Meatloaf `$` headers, quoted names, DIR/PRG/SEQ,
  chunk-split lines, and `00 00` terminator.
- Requester file list scroll keeps selected row visible for >9 entries.
- Save mode name editing vs Open mode read-only name.
- Channel 0 closed before CD/status/reload; UTF8 probe state resets per device.

---

### Task 1: Library compile API

**Files:**
- Create: `stdlib/wolin/gui/client/file_req.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`

- [x] Add compile test using `fileReqBegin/Active/Mode/Device/CopyName/Draw/Key/Mouse/End`.
- [x] Verify RED (missing file).
- [x] Implement resident wrappers + overlay7 stubs/build.

### Task 2: Requester parser/UI/events

- [x] Implement REU table + compact `$` parser and `freqLoadDir`.
- [x] Implement panel draw: device row, list/scrollbar, name field, buttons.
- [x] Implement key/mouse events: device edit/step, list nav, dir enter/parent,
  open/save accept, cancel, filename edit.
- [x] Verify compile test GREEN and both overlay sizes <=4096.

### Task 3: app_write integration + build

**Files:**
- Modify: `examples/gui_os/app_write.kt`
- Modify: `examples/gui_os/build.sh`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`
- Modify: `examples/gui_os/README.md`

- [x] Add `file_req.kt` to app_write compile test and build inputs.
- [x] Route File→Open, File→Save As, unnamed Save, filename-box click to requester.
- [x] Add redraw overlay draw and event-loop dispatch while active; accept applies
  selected device/name to existing doOpenFile/doSaveFile; Find prompt unchanged.
- [x] Update README/library docs.

### Task 4: Verify

- [x] `GuiClientCompileTest` (library + app_write) passes.
- [x] `sh examples/gui_os/build.sh` passes (resident/overlay/REU budgets).
- [x] Run targeted VICE regressions (`BootScriptRunTest`, `GuiClockRunTest`).
