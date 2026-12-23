# GUI OS Status Bar Unification Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make `StatusBar` buffer-backed and migrate `app_files`, `app_web`, `app_write`, and `app_prefs` to one bottom-bar geometry.

**Architecture:** `StatusBar` owns a 64-byte display buffer and draws via `textBytes`; apps fill `sb.buf`/`sb.len` and draw `sb`. All bars anchor to `status_y = ((hRows - 2) * 8 - 13).toUbyte()`, use text at `y + 3`, 6-dot grip at `y + 11`, and per-app `maxChars`.

**Tech Stack:** Wolin language, LLVM-MOS 6502, Gradle/JUnit, VICE.

**Spec:** `docs/superpowers/handoffs/2026-12-23-gui-os-status-bar-unification.md` plus review adjustments:
- `status_y = client_h_px - 13` (last row is compositor border; visible strip 12px).
- Text origin `x + 7, y + 3` (matches design spec); grip `gy = y + 11`.
- Keep per-app `maxChars`: files 34, web 44, write 40, prefs 40.

## Global Constraints

- Client geometry uses `((hRows - 2) * 8)` pixels (`GUI_CHROME_ROWS = 2`).
- No new runtime test-only code in production apps.
- Existing compile/size budgets in `GuiClientCompileTest` must pass.
- Buffer-backed widget must reject no existing app behavior.

## Review Focus

- Status text width overflow/collision with grip (`maxChars` per app).
- Overlay apps (`app_web`, `app_write`) accessing resident `sb` from `.ovl2` code.
- `app_write` status-message vs Ln/Col/word-count readout sharing one `sb` buffer.
- `app_prefs` now always draws divider/grip even when status text is empty.
- Derived `STATUS_Y` constants compile as constant expressions and land at 115/147/147/123.

---

### Task 1: Buffer-backed StatusBar

**Files:**
- Modify: `stdlib/wolin/gui/client/controls.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`

**Interfaces:**
- Produces: `struct StatusBar { x: uword; y: ubyte; w: uword; maxChars: ubyte; len: ubyte; buf: ubyte[64] }`; `StatusBar.draw` draws rule at `y`, text at `x+7,y+3`, 6-dot grip with `gx=x+w-3`, `gy=y+11`.

- [ ] Add compile test that instantiates `StatusBar`, writes `sb.buf`/`sb.len`, and calls `sb.draw(this)`.
- [ ] Verify it fails (missing `buf`/`maxChars`).
- [ ] Rewrite `StatusBar` struct/draw using `textBytes`, `maxChars`, `len`, `buf`.
- [ ] Re-run compile test and verify pass.

### Task 2: Migrate four apps

**Files:**
- Modify: `examples/gui_os/app_files.kt`
- Modify: `examples/gui_os/app_web.kt`
- Modify: `examples/gui_os/app_write.kt`
- Modify: `examples/gui_os/app_prefs.kt`

- [ ] `app_files`: add `WIN_H_ROWS=18` + `STATUS_Y`; replace `statusBuf/statusLen` with `sb`; delete `drawBottomStatusBar`; call `sb.draw(this)`; `maxChars=34`.
- [ ] `app_web`: derive `STATUS_Y`; add `sb` (`maxChars=44`); replace `statusBuf/statusLen` with `sb.buf/sb.len`; delete `drawStatusBar`; call `sb.draw(this)`.
- [ ] `app_write`: derive `STATUS_Y`; add `sb` (`maxChars=40`); replace `statusMsgBuf/statusMsgLen`; move Ln/Col/W/Ch formatting into `sb.buf`/`sb.len`; delete old grip/lines; call `sb.draw(this)`.
- [ ] `app_prefs`: add `WIN_W_PX=224`, `STATUS_Y`; add `sb` (`maxChars=40`); replace `statusBuf/statusLen`; drop conditional footer and always `sb.draw(this)`.

### Task 3: Verify

- [ ] Run `GuiClientCompileTest` (all four apps compile and size budgets pass).
- [ ] Run `sh examples/gui_os/build.sh`.
- [ ] Run targeted GUI regression tests (`GuiClockRunTest`, `BootScriptRunTest`).
