# Calc and Write `--wlib` Migration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. Nothing in this plan has been implemented yet; the current environment has no LLVM-MOS SDK/linker.

**Goal:** Determine whether `app_write` and `app_calc` can switch from full 24 KiB static `.wproc` builds to `--os-gui-proc --wlib` builds, and migrate whichever fit the linker's 16 KiB/overlay limits without behavior changes.

**Architecture:** Shared `guikit.wlib` slot 0, `ieclib.wlib` slot 1, and `cliplib.wlib` slot 2 already hold the stateless GUI tools. `--wlib` imports replace shared bodies with 6-byte trampolines and force linker RAM limits from `stdlib/link/c64-gui-proc.ld`: `__proc_ram_limit = 0xA000`, `__ovl_win_base = 0x9000` when overlays exist. `app_write` currently uses overlays and `app_calc` uses none; both need separate size gates because `app_calc` carries IEEE-754 soft-float/32-bit division runtime and `app_write` has a large resident document model.

**Tech Stack:** Wolin `.kt` GUI apps, `examples/gui_os/build.sh`, LLVM-MOS linker scripts, Gradle/JUnit (`GuiClientCompileTest`), VICE runtime when available.

**Spec:** No separate spec; requirements and hard limits are in `stdlib/link/c64-gui-proc.ld`, `examples/gui_os/build.sh`, and `examples/gui_os/README.md`.

## Global Constraints

- No behavior changes to calculator or word processor functionality.
- `app_calc` has no overlays; with `--wlib`, its resident image and bss (`__noinit_end`) must fit `$6000..$9FFF` (`__proc_ram_limit = 0xA000`).
- `app_write` keeps overlays; with `--wlib`, resident data/code must end at or below `__ovl_win_base = 0x9000`, and every overlay section must be `<= 0x1000` bytes (`$9000..$9FFF`).
- REU extension remains `<= 0x3F80` bytes (`$C000..$FF7F`).
- All shared-library exports stay in `guikit.wlib` slot 0 / `ieclib.wlib` slot 1 / `cliplib.wlib` slot 2; do not add heap/GC/runtime state to a stateless `.wlib`.
- Rebuild `guikit.wlib` after the StrBuf export change and verify slot 0 is `<= 8192` bytes before measuring app migrations.
- Do not silently leave a non-building app target: if a migration fails its size gate and the remediation is not approved/implemented, revert that app's build flags to the working static configuration and record the measured numbers.

## Review Focus

- `guikit.wlib` slot 0 size after adding `strbuf.kt`: must remain `<=8192` bytes or `--wlib` apps cannot be rebuilt with StrBuf.
- `app_write` resident `__noinit_end <= $9000`: removing static `batch.kt`/`fmt.kt` may not recover enough from the current `load_end=$AAB8`; measure before claiming success.
- `app_write` overlay section size `<=0x1000`: removing `clipboard.kt`/`iec_client.kt` file-sections helps, but `file_pick.kt` in `.ovl5` and app-owned `.ovl0..ovl3` must each stay within 4 KiB.
- `app_calc` soft-float/64-bit helper footprint: `float` ops and `udword` `/`/`%` may keep `--wlib` calc above `$9FFF`; fallback to static or fixed-point must be an explicit decision.
- Compile-test header assertions: parse `.wproc` header at PRG offsets (`load_end` bytes 8..9, `mem_end` bytes 10..11, `ext_len` bytes 16..17) and assert the wlib limits, not the old 24 KiB limits.

---

### Task 1: Establish baseline and GUIKIT size gate

**Files:**
- Read: `examples/gui_os/build.sh`
- Read: `stdlib/link/c64-gui-proc.ld`
- Read: `examples/gui_os/README.md`
- No source edits

**Interfaces:**
- Consumes: existing `guikit.wlib` build including `wlib/strbuf.kt`, CLI `--wlib-export`
- Produces: baseline resident/ext sizes for static `app_calc` and `app_write`; GUIKIT slot-0 size

- [ ] **Step 1: Build shared libraries with SDK**

Run the wlib portion of `examples/gui_os/build.sh` or full `bash examples/gui_os/build.sh`. Record `guikit.wlib` size and ensure it is `<= 8192` bytes.

- [ ] **Step 2: Capture baseline headers**

Run the Python header parser used by `build.sh` over existing `examples/gui_os/meatloaf/{CALC,WRITE}` or newly built `app_{calc,write}.prg`. Record:

- `load_end`, `mem_end`, `ext_len`, flags
- current static `CALC`: `load_end=0xB68B` (22,155 resident), `mem_end=0xB700`
- current static `WRITE`: `load_end=0xAAB8` (19,128 resident), `mem_end=0xC000`, `ext_len=12,948`
- confirm `app_calc` has no `.ovl` sections and `app_write` uses `.ovl0..ovl5` file sections as listed in `build.sh`.

- [ ] **Step 3: Record gate**

If `guikit.wlib > 8192`, stop and resolve slot-0 size before app migration. Do not edit app build flags yet.

---

### Task 2: Migrate `app_write` to `--wlib` and verify limits

**Files:**
- Modify: `examples/gui_os/build.sh` (`app_write` build block)
- Modify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt` (`Write word processor app compiles cleanly...` test)
- Read/verify: `examples/gui_os/app_write.kt`, `stdlib/wolin/gui/client/file_pick.kt`, `stdlib/wolin/gui/client/clipboard.kt`, `stdlib/wolin/gui/client/iec_client.kt`

**Interfaces:**
- Consumes: `guikit.wlib.exports`, `ieclib.wlib.exports`, `cliplib.wlib.exports` from Task 1
- Produces: `app_write.prg` built with `--os-gui-proc --wlib ...` and overlays; `GuiClientCompileTest` wlib build with `__noinit_end <= 0x9000` and overlay `<= 0x1000`

- [ ] **Step 1: Update `build.sh` app_write flags**

Add `--wlib "$OUT_DIR/guikit.wlib.exports"`, `--wlib "$OUT_DIR/ieclib.wlib.exports"`, `--wlib "$OUT_DIR/cliplib.wlib.exports"` to the `app_write` command. Remove only:
- `--file-section "$STD/wolin/gui/client/clipboard.kt=.ovl4"`
- `--file-section "$STD/wolin/gui/client/iec_client.kt=.ovl5"`

Keep `file_pick.kt=.ovl5` and keep `clipboard.kt`/`iec_client.kt` in the source list for declarations/imports. Do not change app_writer behavior.

- [ ] **Step 2: Update `GuiClientCompileTest` Write test**

Replace the static `app_write` compile flags with the same wlib build inputs as `build.sh` (build guikit/ieclib/cliplib first; reuse the existing wlib-building pattern in the `Volumes browser` test or extract a test helper). Assert `rc == 0`, `flags == 0x18`, `load_end <= 0x9000`, `mem_end <= 0xA000`, `ext_len <= 0x3F80`, and the PRG length equation.

- [ ] **Step 3: Run link gate with SDK**

Run:

```bash
./gradlew test --tests '*GuiClientCompileTest*'
```

Build also with `bash examples/gui_os/build.sh` if appropriate. Expected initially: either PASS with the new `--wlib` flags, or linker diagnostics for resident/overlay limits; record exact failure and sizes.

- [ ] **Step 4: If resident/overlay limit fails, apply explicitly approved remediation**

Only if Step 3 reports a limit failure:
- Move cold **app-owned** code from `app_write.kt`/`text_doc.kt` into a free overlay slot (`@section(".ovlN")` or `--file-section`) without moving stateful `.bss` globals into `.ovl` code sections.
- Keep each overlay `<= 0x1000`; if a file is too large, split functions into a dedicated code file and assign that file to an overlay.
- Re-run Step 3. If still over `$9000` resident or overlay `> $1000`, revert the `app_write` build block to the current static configuration, record measured failure, and stop this task; do not merge a broken build.

- [ ] **Step 5: Update docs only after successful link**

If `app_write` passes with wlib, update `examples/gui_os/README.md` lines describing non-wlib apps (`CALC`, `WRITE`), overlay slots, and app table entry for `app_write`.

---

### Task 3: Migrate `app_calc` to `--wlib` and verify limits

**Files:**
- Modify: `examples/gui_os/build.sh` (`app_calc` build block)
- Modify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt` (`Calc app compiles cleanly...` test)
- Read/verify: `examples/gui_os/app_calc.kt`, `stdlib/wolin/gui/client/fmt.kt`, `stdlib/wolin/gui/client/clipboard.kt`

**Interfaces:**
- Consumes: `guikit.wlib.exports`, `cliplib.wlib.exports` from Task 1
- Produces: `app_calc.prg` built with `--os-gui-proc --wlib ...`, or a documented size-gate failure/fallback

- [ ] **Step 1: Update `build.sh` app_calc flags**

Add `--wlib "$OUT_DIR/guikit.wlib.exports"` and `--wlib "$OUT_DIR/cliplib.wlib.exports"` to the `app_calc` command. Leave source list unchanged initially. Keep no overlays for the first measurement.

- [ ] **Step 2: Update `GuiClientCompileTest` Calc test**

Build `app_calc` with the same wlib flags and assert `rc == 0`, `load_end <= 0xA000`, `mem_end <= 0xA000`, no overlays/ext (`flags == 0x08`, `ext_len == 0`) for the no-overlay attempt.

- [ ] **Step 3: Run link gate with SDK**

Run:

```bash
./gradlew test --tests '*GuiClientCompileTest*'
```

Expected: record whether `app_calc` fits `<= 0xA000` after moving GUI toolkit to wlib; include exact linker failure/header sizes if not.

- [ ] **Step 4: If only app formatting is pushing over limit, try one overlay split**

If the failure is over `$A000` but calc's own math/formatting is a small fraction:
- split formatting helpers (`appendU32`, `formatFloat`, or a cold formatting helper) into a new source file with `@section(".ovl0")` or `--file-section calc_format.kt=.ovl0`.
- Remember with any overlay, `__ovl_win_base` becomes `$9000`: resident `__noinit_end` must be `<= $9000`, and overlay `<= $1000`. Re-run Step 3 and report measured sizes.

- [ ] **Step 5: Fallback if soft-float runtime cannot fit**

If `app_calc` still exceeds the wlib resident limit and the remaining bulk is soft-float/32-bit division:
- revert `app_calc` build flags to the current static 24 KiB configuration;
- record the exact `load_end/mem_end` and the failed wlib limit;
- propose fixed-point/scaled-decimal arithmetic as a separate spec/plan (do not silently change calculator numeric behavior in this task).

- [ ] **Step 6: Update docs only after successful link**

If `app_calc` passes with wlib, update `examples/gui_os/README.md` app table and removed non-wlib references.

---

### Task 4: Full regression and rollback check

**Files:**
- Verify: `examples/gui_os/build.sh`
- Verify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`
- Verify: `examples/gui_os/README.md`

- [ ] **Step 1: Syntax and scripts**

Run: `sh -n examples/gui_os/build.sh`
Expected: exit 0.

- [ ] **Step 2: Build and test with SDK**

Run: `bash examples/gui_os/build.sh` and
`./gradlew test --tests '*GuiClientCompileTest*'`
Expected: all migrated targets link and tests pass; any reverted target passes under its original static flags.

- [ ] **Step 3: Runtime smoke when VICE exists**

Launch migrated app; verify `CALC` keypad/arithmetic/Error display and `WRITE` open/edit/save/picker behavior are unchanged. If VICE/SDK absent, record environment limitation in the handoff.

- [ ] **Step 4: Confirm docs match reality**

Only claim an app was migrated in `README.md` if its SDK build passed the wlib/overlay gates. Record measured header sizes and any reverted app in the final report.
