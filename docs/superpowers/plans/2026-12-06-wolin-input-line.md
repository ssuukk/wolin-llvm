# Wolin Input Line Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a modern single-line text input field to `stdlib/wolin/input.wtk`.

**Architecture:** Draw the field directly into screen/colour RAM at the current KERNAL cursor position, keep a `view` index that scrolls the buffer window, render a reverse-video block cursor, and suppress the KERNAL blink while editing. Keys come from KERNAL `getin`.

**Tech Stack:** Wolin `.wtk` (Kotlin dialect for 6502), LLVM-MOS, VICE, Gradle tests.

**Spec:** `docs/superpowers/specs/2026-12-06-wolin-input-line-design.md`

## Global Constraints

- `maxLen` includes the NUL terminator; at most `maxLen - 1` characters are stored.
- `input.wtk` depends on `wolin/screen.wtk`; every compile list that includes `input.wtk` must include `screen.wtk`.
- Screen/colour RAM writes use `wolin.screen` globals, never CHROUT.
- Do not commit: the worktree already has unrelated user changes.

## Review Focus

- Field at the bottom row (row 24) must not wrap during drawing; Return must scroll exactly once.
- Cursor at the end of a full window must stay visible; the first visible character is then `view`, not the buffer start.
- Key codes that are controls (`$0D`, `$14`, `$1D`, `$9D`) must never be inserted.
- `maxLen == 0` must return without touching `buf`; `maxLen == 1` must allow editing but store nothing.
- The KERNAL blink flag must be restored even though there is no early return after it is changed.

---

### Task 1: Failing tests for `inputLine`

**Files:**
- Modify: `src/test/kotlin/pl/qus/wolin/it/InputTest.kt`

**Interfaces:**
- Consumes: `inputLine(buf: ubyte[], maxLen: uword): uword` (to be produced by Task 2).
- Produces: test expectations used by Task 2.

- [ ] **Step 1: Add the IR test**

Add a test that compiles `c64/kernal.wtk`, `wolin/screen.wtk`, `wolin/input.wtk`, and a main calling `inputLine`, then asserts the `input.wtk` module contains `define i16 @"wolin.input.inputLine$"`, a call to `c64.kernal.kernal.getin$`, and a call to `c64.kernal.kernal.plot$`.

- [ ] **Step 2: Add the emulator tests**

Use a helper that compiles the four files and calls `ViceRunner().runWithKeyboardFeed`. Read full screen RAM `$0400..$07E7`.

Test cases (program body starts with `println("")`, then a `ubyte[N]` buffer, `inputLine`, then `print(buf)` where Return is expected):

1. Visible cursor, no Return: keys `A`; assert row 13 (`$0608`) column 0 is screen code 1 and column 1 is `$A0`.
2. Editing, Return: keys `A`, `C`, `$9D` (left), `B`, `$1D` (right), `$14` (backspace), `X`, `$0D`; assert row 13 and row 14 start `1, 2, 24` (`A`, `B`, `X`).
3. Scrolling, Return: keys are `"0123456789"` repeated to 45 characters, then `$0D`; use `afterFeedMillis = 4000`; assert row 13 column 0 is `$36` (`6`), column 38 is `$34` (`4`), column 39 is space; row 14 columns 0..39 are `0..9` twice; row 15 columns 0..4 are `0..4`.

- [ ] **Step 3: Run tests to verify RED**

Run: `./gradlew test --tests 'pl.qus.wolin.it.InputTest'`
Expected: FAIL — `inputLine` is unresolved, or the IR/link lacks it.

---

### Task 2: Implement `inputLine`

**Files:**
- Modify: `stdlib/wolin/input.wtk`

**Interfaces:**
- Produces: `fun inputLine(buf: ubyte[], maxLen: uword): uword`.
- Consumes: `plot`, `getin`, `chrout` (`c64.kernal`); `SCREEN_COLS`, `SCREEN_ROWS`, `screen`, `colorRam`, `screenCode` (`wolin`, same package).

- [ ] **Step 1: Add the function**

Signature and behaviour exactly as the spec's "Chosen behaviour". Key points:

```kotlin
fun inputLine(buf: ubyte[], maxLen: uword): uword
```

- Early return 0 when `maxLen == 0`; otherwise `buf[0] = 0`.
- `pos = plot(true, 0, 0)`; `row = pos.lo`, `column = pos.hi`.
- `width = SCREEN_COLS.toUword() - column.toUword()`;
  `base = row.toUword() * SCREEN_COLS.toUword() + column.toUword()`.
- Read colour from `$0286`; save `$CC`, set `$CC = 1` and `$CF = 0`.
- Redraw loop: adjust `view`, then write `width` cells with `screenCode` or space, `| 0x80` at `cursor` while visible; write colour.
- Key handling: `$0D` finish, `$14` delete-before, `$9D` left, `$1D` right, printable `$20..$7F` or `$A0..$FF` insert when `len < maxLen - 1`.
- Insert shifts bytes right; delete shifts bytes left; keep NUL at `len`.
- On finish: redraw without cursor, then `plot(false, row + 1, 0)` when `row < SCREEN_ROWS - 1`; otherwise `plot(false, row, 0)` then `chrout(0x0d)`. Restore `$CC`.
- Return `len`.

- [ ] **Step 2: Run tests to verify GREEN**

Run: `./gradlew test --tests 'pl.qus.wolin.it.InputTest'`
Expected: PASS, all tests in `InputTest`.

- [ ] **Step 3: Verify the examples still link**

Run: `make examples/hello.prg`
Expected: build succeeds (the stdlib link list includes `input.wtk` and `screen.wtk`).
