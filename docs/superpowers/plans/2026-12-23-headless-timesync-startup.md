# Headless Time Sync and Startup Script Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a resident shared wall clock, a headless Meatloaf `TIMESYNC` utility, and a `START` startup-script runner that launches a configurable chain from `STARTUP`.

**Architecture:** Clock state lives in unused page-2 resident scratch (`$02E4-$02EC`) and is advanced by the display server; inline helpers in `wolin/gui/syscalls.kt` read/write it. `TIMESYNC` and `START` are ordinary headless `.wproc` apps loaded from IEC. The kernel only swaps its boot-launched filename from `HELLO` to `START` (same byte size).

**Tech Stack:** Wolin language (Kotlin-like), LLVM-MOS 6502, JUnit 5, VICE `x64sc`, `c1541`.

**Spec:** `docs/superpowers/specs/2026-12-23-headless-timesync-startup-design.md`

## Global Constraints

- Kernel resident region is `$0801-$5D00`; do not add resident kernel code/data beyond fitting.
- Headless utilities never create `GuiWindow`; they end with `sysExit(); while (true) {}`.
- GUI OS filenames are UTF-8/ASCII; no PETSCII conversion.
- Meatloaf time command is `T-RI`; response is ISO local time.

## Review Focus

- Clock lock contention between server try-lock and lower-priority writers.
- Date rollover across month/year/leap-year boundaries.
- Missing/empty/malformed `STARTUP` falls back to `HELLO` without leaving a blank desktop.
- Unknown script lines do not prevent later valid lines from running.
- `STARTUP` file read must close channel 2 before launching apps.

---

### Task 1: Shared clock state and helpers

**Files:**
- Modify: `stdlib/wolin/gui/syscalls.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiClockRunTest.kt`

**Interfaces:**
- Produces: `struct GuiClock` with `year: uword, month/day/hour/minute/second/valid: ubyte`; inline `guiClockRead(var out: GuiClock^): bool`, `guiClockWrite(year, month, day, hour, minute, second): bool`, `guiClockTickSecond()`, `guiClockParseIso(src: ubyte[], len: ubyte, var out: GuiClock^): bool`.

- [ ] Write VICE test program exercising set/read, year/month rollovers, leap day, ISO parse accept/reject; compile and run.
- [ ] Verify test fails because helpers are missing.
- [ ] Implement shared scalar state at `$02E4-$02EC` and inline helpers.
- [ ] Re-run test and verify pass.

### Task 2: Server clock advancement and UI display

**Files:**
- Modify: `stdlib/wolin/gui/menubar.kt`
- Modify: `examples/gui_os/app_clock.kt`

- [ ] Update `guiMenuInit` to initialize clock state/lock and display buffer.
- [ ] Update `guiMenuClockTick` to advance wall clock once per 50 ticks under try-lock and display `HH:MM` when valid, uptime `MM:SS` otherwise; redraw only on buffer change.
- [ ] Update `app_clock.kt` to display `YYYY-MM-DD` + `HH:MM:SS` from `guiClockRead`, fallback to uptime.
- [ ] Compile server and clock app via `sh examples/gui_os/build.sh`.

### Task 3: `TIMESYNC` headless utility

**Files:**
- Create: `examples/gui_os/app_timesync.kt`
- Modify: `examples/gui_os/build.sh`

- [ ] Implement device selection, `X?` Meatloaf probe, `T-RI` read, ISO parse, `guiClockWrite`, `sysExit`.
- [ ] Build headless (os+gui syscalls only) and verify compact size; add compile test.
- [ ] Add to deploy and disk images.

### Task 4: `START` startup script runner and `STARTUP`

**Files:**
- Create: `examples/gui_os/app_bootrun.kt`
- Create: `examples/gui_os/STARTUP`
- Modify: `examples/gui_os/kernel.kt`
- Modify: `examples/gui_os/build.sh`

- [ ] Implement boot-path-aware `STARTUP` read on channel 2 (`STARTUP,S,R`), close before exec, line parser (bare filename or URL), comment/blank skip, exec via `guiIecOpExec`, fallback HELLO/`sysExecReu(15,2)`, `sysExit`.
- [ ] Change kernel IEC boot target to `START`.
- [ ] Add `STARTUP` with `TIMESYNC` and `HELLO`.
- [ ] Build full GUI OS and run tests.

### Task 5: Docs

**Files:**
- Modify: `examples/gui_os/README.md`
- Update: research note caveat if needed.

- [ ] Document `START`, `STARTUP` syntax, `TIMESYNC` Meatloaf requirement, clock display behavior.
