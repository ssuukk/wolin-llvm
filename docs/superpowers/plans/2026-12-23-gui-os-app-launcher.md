# GUI OS Application Launcher Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an icon-grid application launcher `.wproc`, reusable icon blit client helper, two new icons, and Files/build integration.

**Architecture:** Launcher app fetches 24x16 icons from REU Bank 0, blits via new `DrawBatch.blitCellsAt` -> existing server `BLIT_CELLS`, and launches targets via REU bank or IEC EXEC. No kernel/server changes.

**Tech Stack:** Wolin language, LLVM-MOS, Gradle/JUnit, Python icon generator, VICE.

**Spec:** `docs/superpowers/specs/2026-12-23-gui-os-app-launcher-design.md`

## Global Constraints

- Icon cache/table data fits in app 24 KiB window; no kernel growth.
- Icons 0..6 stay at existing indices; add 7 Write, 8 Prefs.
- Launcher accessible via Files `/Apps`; pack REU Bank 9 and ship on disk.
- Use shared `StatusBar` and UTF-8/ASCII text.

## Review Focus

- `blitCellsAt` batch auto-flush when 9 icons + labels exceed one 832-byte chunk.
- Icon storage layout (3 cells x 2 rows, row-major cell rows) matches `BLIT_CELLS`.
- REU fetch from Bank 0 leaves app usable; cache loaded before draw.
- Tile hit-testing excludes gaps and status bar.
- Files `/Apps` row count/index shift matches draw/activate branches.

---

### Task 1: `DrawBatch.blitCellsAt`

**Files:**
- Modify: `stdlib/wolin/gui/client/batch.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`

- [ ] Add compile test using `b.blitCellsAt(3, 1, 3, 2, addrOf(iconBuf), 0)` inside `win.draw`.
- [ ] Verify RED (missing method).
- [ ] Implement method emitting `GuiDrawOp.BLIT_CELLS`, copying raw bytes from address.
- [ ] Verify GREEN.

### Task 2: Write/Prefs icons

**Files:**
- Modify: `tools/gen_sysfont.py`

- [ ] Add 24x16 Write icon and Prefs icon as entries 7 and 8.
- [ ] Regenerate sysfont via build (or python) and verify file size `6576` B and 9 icons ending before `$9A00`.

### Task 3: Launcher app

**Files:**
- Create: `examples/gui_os/app_launcher.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/HeadlessUtilityCompileTest.kt` or `GuiClientCompileTest.kt`

- [ ] Write compile test for `app_launcher.kt` -> RED.
- [ ] Implement launcher: window, icon fetch/cache, label measurement, grid draw, StatusBar, mouse double-click/keyboard launch, REU/disk launch.
- [ ] Verify compile test GREEN.

### Task 4: Files + build/deploy integration

**Files:**
- Modify: `examples/gui_os/app_files.kt`
- Modify: `examples/gui_os/build.sh`
- Modify: `examples/gui_os/README.md`

- [ ] Add `Launcher` row 10 to Files `/Apps` view and launch with `launchBootApp(a"LAUNCHER", 9)`; totalRows=10.
- [ ] Add build command (reu + syscalls + batch + widget + controls + launcher), deploy copy `LAUNCHER`, REU image bank 9, D64/D81 entries.
- [ ] Update README app table and virtual `/Apps` list.
- [ ] Run `GuiClientCompileTest`, launcher test, `sh examples/gui_os/build.sh`, targeted VICE regressions.
