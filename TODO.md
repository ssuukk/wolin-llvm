# TODO — features not yet implemented

Wolin v2 (this compiler) implements the language surface documented in
`reference/`. Working target is v2. This list tracks v2 items plus known
gaps moved from the code audit (2026-11-15).

Sources: spec §3 (v1 non-goals), §12 (out of scope), the diagnostic
catalogue in `UnsupportedTest`, and a code audit of 2026-11-15.

## Others

- [ ] **Associated types and constants** — `trait S { type Item }` and
  `trait S { const val K: ubyte }`.

## Multitasking OS (`wolin.os` Phase 2 — REU-Swapped Executable Processes)

Phase 1 (`wolin.os` REU-backed threads, O(1) priority scheduler, CIA1 timer
preemption, `Semaphore`/`Mutex`/`EventFlags`/`Mailbox`, `--os`/`--stack-interp`,
Ultimate 64 48 MHz turbo, and `reuReserveBlocks`) is implemented, and the
Phase 1.5 process-window REU bank-swap hook (`osTcbProcBank`/`BaseHi`/`Pages`
+ `osSetTaskProcess` in `kernel.kt` and `OsSwitchRuntime.kt`) is in place.

Remaining Phase 2 items to run independently compiled user `.wproc` binaries
inside a swappable `$3000-$C7FF` (38 KiB) process window backed by 1 REU bank
per process (spec: `docs/superpowers/specs/2026-12-15-reu-process-swapping-design.md`,
plan: `docs/superpowers/plans/2026-12-15-reu-process-swapping.md`):

- [x] **Split kernel & process linker scripts and CLI profiles** —
       `c64-os-kernel.ld` (RAM `$0801-$4FFF`, kernel ZP `$0022-$004F`, syscalls
       at `$0900`), `c64-os-proc.ld` / `c64-os-proc-hires.ld` (window
       `$5000-$C7FF`, header `$5000`, code `$5010`, process ZP `$0050-$008F`),
      `-mlto-zp` profile limits in `Linker.kt`, CLI + `wolin-build` profiles.
- [x] **Process-private zero-page swap (`$0050-$008F`)** — `OsSwitchRuntime`
      STASH/FETCHes process ZP on `procBank` change; gated by
      `__os_proc_zp_size` so legacy `--os` keeps its shared ZP.
- [x] **Resident syscall jump table (`$0900`) & user bindings** —
      `OsSyscallRuntime.kt`, `syscall_impl.kt`, `syscalls.kt`; includes
      display ownership and hires syscalls.
- [x] **Process loader, lifecycle, and hires UI** — `loader.kt` validation,
      bank allocator/refcounts, ZP/color/bss seeding, `sysExecReu`, VICE
      process/hires tests.
- [x] **File loader** — `osLoadProcessFromFile` loads PRG `.wproc` images from
      IEC/Meatloaf via KERNAL LOAD, preserves active process windows, and
      rejects truncated images.
- [x] **Multiprocess example** — `examples/multiprocess_os/` (resident kernel plus
      two disk-loaded `.wproc` apps using `sysSend`/`sysRecv`, `build.sh`,
      `README.md`).


## Design-level v2 items (spec §3 and §12)

No plan yet. Each was deferred from v1 for the stated reason.

- [ ] **Exceptions** (`try` / `catch` / `throw`) — LLVM exception handling
      does not exist on the MOS backend (no unwinder); needs a hand-written
      runtime.
- [ ] **Classes and objects** — the packed struct layout, field
      addressing, methods, static trait dispatch, and dynamic trait
      dispatch now exist; the object model and constructors remain.
- [ ] **Array bounds checking** — v1 arrays are fixed-address or global with no
      bounds checks.

## Rejected today — diagnostic catalogue, no date

The grammar is the full Kotlin grammar, so almost everything parses; the
analyser rejects each construct with `Unsupported construct: <name>`. The
catalogue is pinned by `UnsupportedTest` so a silent acceptance fails CI.
Nothing below has a plan; several are unlikely to ever be implemented.

- **Types and declarations:** generics, inheritance, constructors, `vararg`,
      annotations, type aliases, nullable types (`T?`), `dynamic`, multiple
      variable declarations (`var x, y`), nested functions, anonymous
      functions, property accessors (`get` / `set`), delegated properties
      (`by`).
- **Expressions and operators:** `as` / `as?`, `is` / type tests, safe calls
      (`?`), elvis (`?:`), ranges and `in`, `!!`, callable references (`::`),
      collection literals, object literals, `this` / `super`, infix calls
      other than `xor`, `shl`, `shr`, `ushr` (`a and b`, `a gcd b`, …).
- **Imports:** `import … as <alias>`.
- **Coroutines:** suspend.
- **Double:** double precision types

## GUI OS clean code & language findings (2026-12-24)

Audit scope: `examples/gui_os/*.kt`, `examples/gui_os/drivers/*.kt`,
`stdlib/wolin/gui/**/*.kt`. Clean baseline apps (logic itself needs no
restructure): `app_hello`, `app_notes`; `app_tasks` is clean apart from the
timeout-loop workaround. Each item below has enough evidence to turn into a
plan and a concrete acceptance check.

### Language features

Implementation plan for `GUI-L01`–`GUI-L05`:
`docs/superpowers/plans/2026-12-24-gui-language-features-l01-l05.md`.

- [x] **GUI-L01 — Const string and const struct tables.**
      Evidence: `app_launcher.kt:31-50` raw label/target byte arrays plus
      offset/length tables; `app_web.kt:104-125` and `app_write.kt:65-90`
      hand-encoded menu blobs; `app_calc.kt` four parallel `BTN_*` arrays and
      `btnLabel()` chain. Current `const val` arrays accept only scalar/enum
      elements; `string` and struct constants are rejected.
      Work: allow `const val` arrays of `string` and const struct/array-of-struct
      initialisers with string fields; emit read-only pointer or packed-byte
      tables in `.rodata`/`.reu_rodata`; fold constant indexing; reject mutable
      targets.
      Acceptance: compiler sema/IR/integration tests for const string arrays,
      const struct tables, `.reu_rodata` placement, constant index folding;
      at least launcher labels migrated.

- [x] **GUI-L01b — Compile-time menu/data blob builder (decide after L01).**
      Evidence: `WEB_MENU_BLOB`, `WRITE_MENU_BLOB`, and `drvMeta` metadata are
      hand-encoded wire bytes with manual lengths.
      Work: either add restricted compile-time function/DSL evaluation
      (`const val MENU = menuBlob { ... }`) or document that const struct/string
      tables plus runtime `menuBar { ... }` are the supported path.
      Acceptance: decision recorded; if implemented, menu blobs generated at
      compile time with byte-for-byte wire compatibility and tests; no manual
      length counting in migrated declarations.
      Decision (2026-12-24): keep const string/struct tables plus runtime
      `menuBar { ... }` as the supported path. Do not add compile-time function
      evaluation or a menu DSL now: wire blobs are protocol-encoded bytes with
      fixed menu IDs, while label/metadata tables already use const tables.

- [x] **GUI-L02 — Overlay-aware calls and scoped section placement.**
      Evidence: 32 `*Ovl` functions and 33 manual `procOvlEnter` sites across
      `app_web.kt`, `app_write.kt`, `file_req.kt`; repeated
      `procOvlEnter(OVL_x); defer { procOvlLeave(prev) }` wrappers.
      Work: add `@overlay(id)` (or equivalent) function annotation so calls
      from resident/other overlays lower to enter/leave trampolines or wrappers,
      imply `noinline` across section boundaries, and reject raw cross-section
      calls; allow section annotation at file/block scope to replace repeated
      per-function `@section(".ovlN")`.
      Acceptance: compiler tests for resident→overlay, overlay→overlay nested
      calls, and rejected misplaced calls; overlay smoke test in VICE; migrate
      one app and verify no manual wrapper remains.

- [x] **GUI-L03 — Exhaustive `when` over named enums.**
      Evidence: docs state no `when` exhaustiveness check; GUI apps use zero
      `when` expressions, long `if/else` chains, and raw numeric menu/action IDs
      (`handleMenu`, `handleKey`, `activateSelected`, `triggerAction`,
      `isMenu(13)`), with IDs duplicated between menu declarations and handlers.
      Work: add exhaustiveness checking for `when` over named enums (missing
      case = compile error; `else` opts out); allow typed menu/action enums to
      be used as IDs; optionally detect duplicate menu IDs in menu builders.
      Acceptance: sema diagnostics tests for exhaustive/incomplete/non-enum
      subjects; migrate one app's menu or action dispatch to a named enum and
      `when`.

- [x] **GUI-L04 — Length-aware byte views / `StrBuf` (stdlib first).**
      Evidence: `T[]`/`slice()` are pointer-only; 147 direct
      `guiSysBatchBuf[...]` sites; every app tracks separate `buf`/`len`/`pos`;
      duplicated `setBufStr`/`appendBufStr`/`appendBufDec` implementations.
      Work: add `StrBuf` (data pointer/capacity/length) with bounded
      `set`/`append`/`appendDec`/`appendHex`/`clear` and UTF-8-safe truncation;
      evaluate optional length-carrying slice syntax only after the library
      proves sufficient. Keep PETSCII `wolin.string` and GUI UTF-8 helpers
      clearly separated.
      Acceptance: stdlib unit/integration tests for bounds, truncation, multi-byte
      UTF-8; migrate duplicated formatter helpers; no unsafe overflow in tests.

- [x] **GUI-L05 — Multi-value return / tuple sugar (low priority).**
      Evidence: `guiIecOpRead` returns packed `uword`; callers unpack `.lo` and
      `(status << 4) | eof` in `app_web`, `app_write`, `app_files`, `iec_dir`,
      `app_timesync`, `app_bootprefs`.
      Work: decide whether to add `(a, b)` return types or destructuring syntax
      for 6502 register pairs, or keep `out` parameters + `.lo`/`.hi`.
      Acceptance: design note with code-size/ABI impact; if implemented,
      compiler and VICE tests for register-pair return packing/unpacking.
      Resolution (2026-12-24): implemented restricted tuple returns and
      destructuring per `docs/superpowers/specs/2026-12-24-tuple-return-design.md`.
      Hidden trailing out pointer + `void` return ABI; VICE size gate measured
      0-byte delta (65 B tuple vs 65 B packed `uword` PRG). `guiIecOpReadPair`
      demonstrates the wrapper in `app_timeprefs`.

### Client toolkit / shared library

- [x] **GUI-C01 — `StatusBar` owns text mutation.**
      Evidence: six copies of `setStatusStr` with inconsistent bounds
      (`app_files.kt:115`, `app_prefs.kt`, `app_timeprefs.kt:38`,
      `app_launcher.kt:52`, `app_write.kt:169`, `app_web.kt:257`).
      Work: add `StatusBar.setText`, `setStatusMsg`, `appendText` (or equivalent)
      with `maxChars`/64-byte capacity enforcement; migrate all apps.
      Acceptance: no per-app `setStatusStr` helpers remain; tests cover
      truncation and NUL termination.

- [x] **GUI-C02 — Shared IEC client abstraction.**
      Evidence: channel 15 write/read, staging lock/copy, UTF-8 probe, chunk
      read, and error mapping duplicated in `app_web.kt:681,708`, `app_write.kt`
      IEC helpers, `app_timeprefs.kt`, `app_timesync.kt`, `app_bootrun.kt`,
      `iec_dir.kt`, plus `app_files.kt` status formatting.
      Work: create `stdlib/wolin/gui/client/iec_client.kt` exposing
      command/status/read-chunk/UTF-8-probe/path-join helpers and consistent
      `IecStatus`/`IoError` user messages; migrate all callers.
      Acceptance: single implementation of channel 15 staging; update
      `build.sh` link lists; VICE IEC/directory tests pass; no app-local duplicate
      staging helpers.

- [x] **GUI-C03 — Shared formatting/date helpers.**
      Evidence: `setBufStr`/`appendBufStr`/`appendBufBytes`/`appendBufDec`
      duplicated in `app_files`, `app_web`, `app_write`; `put2`/date/time
      formatting duplicated in `app_clock`, `app_timeprefs`, `app_files`.
      Work: add shared formatting module backed by `StrBuf`/bounded buffers,
      including zero-padded decimal, date/time fields, and clock formatting.
      Acceptance: one implementation; apps use it; formatting tests cover zero,
      maxima, and truncation.

- [x] **GUI-C04 — Scoped batch-lock helper.**
      Evidence: 44 `sysGuiBatchLock()` sites with manual unlock pairs across
      client code and apps.
      Work: add inline `withBatch { ... }` (or similar) using existing `defer`
      semantics; migrate safe sites while keeping explicit lock sections where
      staging intentionally spans calls.
      Acceptance: balanced lock/unlock in tests; no preemption/race regressions
      in GUI VICE tests; remaining raw lock sites have a comment justifying them.

- [x] **GUI-C05 — `GuiWindow.eventLoop` timeout handler.**
      Evidence: `app_clock.kt` and `app_tasks.kt` hand-roll
      `while (win.running) { guiWaitEvent(ev, timeout) ... }` because
      `GuiWindow.eventLoop(timeout)` (`batch.kt:467`) has no timeout branch;
      `app_timeprefs` uses a custom wait loop too.
      Work: add an `onTimeout` callback or equivalent timeout form to the
      `eventLoop` DSL; migrate all manual wait loops.
      Acceptance: clock/tasks/timeprefs use one loop form; timer-refresh tests
      pass in VICE.
      Resolution (2026-12-24): `eventLoop(timeout)` delivers a synthetic
      `GuiEventType.TIMER` event; callers branch on `GuiEvent.isTimeout()`.
      `app_clock`, `app_tasks`, and `app_timeprefs` use it.

- [x] **GUI-C06 — Shared app catalogue.**
      Evidence: app list duplicated in `app_launcher.kt` (`APP_*` tables) and
      `app_files.kt` (`activateSelected` hardcoded HELLO/CLOCK/... menu and
      branching).
      Work: define one app catalogue (label, target filename, fallback REU bank,
      glyph/icon), consumed by launcher and files; align with GUI-L01 if const
      tables land first.
      Acceptance: adding/removing an app requires one edit; both apps build and
      launch tests pass.

- [x] **GUI-C07 — Central IEC/DOS user-message mapping.**
      Evidence: duplicated `err == 1 -> not present`, `err == 2 -> timeout`,
      generic error formatting in `app_files.kt`, `app_web.kt`, `app_write.kt`,
      `app_timeprefs.kt`.
      Work: provide shared mapping helpers from `IecStatus`/operation error code
      to PETSCII/UTF-8 status strings; include device number formatting.
      Acceptance: error-path tests exercise not-present, timeout, and load
      failure; apps show consistent messages.
      Resolution (2026-12-24): `iec_client.kt` exposes
      `iecFormatStatusMessage`, `iecStatusText`, `iecLoadErrorText`, and
      `iecOperationErrorText`; `GuiClientToolkitRunTest` covers not-present,
      timeout, and load-failure strings on 6502.

### App cleanups

- [x] **GUI-A01 — `app_picker` duplicate `openColors` branch.**
      Evidence: `app_picker.kt` has identical Save/Open `win.openColors` calls
      differing only in title.
      Work: select title/colors once and call `openColors` once.
      Acceptance: build + picker Open/Save smoke test unchanged.

- [x] **GUI-A02 — `app_calc` button table and label lookup.**
      Evidence: four parallel `BTN_X/Y/W/H` arrays and 18-branch `btnLabel()` in
      `app_calc.kt`; calculation/formatting and UI in one file.
      Work: replace with const struct/string table once GUI-L01 lands; split pure
      arithmetic/format helpers where it improves testability without increasing
      code size.
      Acceptance: keypad layout, labels, keyboard input, and float formatting
      regression tests pass; single button table.

- [x] **GUI-A03 — `app_files` decomposition.**
      Evidence: 943-line `app_files.kt`; giant `handleEvent`, duplicated buffer
      and status helpers, hardcoded app list, mixed virtual/REU/IEC view logic.
      Work: migrate to GUI-C01/C02/C03/C06; split `handleEvent` by event source
      and path-edit/list logic; remove local helper copies.
      Acceptance: app logic split into focused functions; no duplicate helpers;
      VICE files/EIC navigation tests pass.

- [x] **GUI-A04 — `app_launcher` readable catalogue and helpers.**
      Evidence: raw `APP_LABELS`/`APP_TARGETS` byte arrays and offset/length
      tables (`app_launcher.kt:31-50`); local `setStatusStr`.
      Work: use shared app catalogue (GUI-C06) and `StatusBar` setters
      (GUI-C01); rely on GUI-L01 const tables where possible; preserve
      double-click/selection behavior.
      Acceptance: no raw label/target byte arrays; launcher keyboard/mouse
      launch test passes.

- [x] **GUI-A05 — `app_prefs` / `app_timeprefs` deduplication.**
      Evidence: local `setStatusStr`/`setStatusMsg`, IEC channel 15 staging,
      clock formatting, focus/event dispatch duplication.
      Work: migrate to C01/C02/C03/C05 and use `when` for focus/event mode
      handling where it preserves code size.
      Acceptance: keymap/mouse swap tests and timeprefs clock/TZ/sync tests pass;
      no local helper copies.

- [x] **GUI-A06 — `app_timesync` / `app_bootrun` IEC/path deduplication.**
      Evidence: both build and stage IEC commands manually; `app_bootrun` has
      local `readBootPath`/`buildPath` and script parsing.
      Work: use shared IEC client (C02) and path helpers; keep headless image
      size within its budget.
      Acceptance: TIMESYNC and STARTUP script VICE tests pass; headless binaries
      stay within size constraints.

- [x] **GUI-A07 — `app_clock` / `app_tasks` timeout loops.**
      Evidence: manual `guiWaitEvent` loops in both apps.
      Work: migrate to GUI-C05 once available; use shared date formatting (C03).
      Acceptance: 50-tick refresh and timeout behavior verified in VICE.
      Resolution (2026-12-24): `app_clock(50)`, `app_timeprefs(50)`, and
      `app_tasks(150)` use `GuiWindow.eventLoop(timeout)`; `GuiPhase1RunTest`
      verifies timeout return and `GuiPhase3RunTest` exercises the task-timeout
      refresh path in VICE.

- [x] **GUI-A08 — `app_web` cleanup.**
      Evidence: 1503 lines; raw `WEB_MENU_BLOB` (`app_web.kt:104`), duplicated
      string/dec/IEC helpers, many globals, 13 `procOvlEnter` wrappers.
      Work: migrate to C01/C02/C03/C04; menu via L01/L01b; overlay wrappers via
      L02; split `handleEvent`/fetch/editor/overlay entry points where overlays
      permit; review global state for safe encapsulation.
      Acceptance: no raw menu blob, no local IEC/formatter copies, overlay tests
      and web `/` / link / view-mode VICE tests pass.
      Resolution (2026-12-24): menu labels moved to `MenuEntry` const tables +
      `menuBarTable`; manual `procOvlEnter` wrappers removed.

- [x] **GUI-A09 — `app_write` cleanup.**
      Evidence: 1073 lines; raw `WRITE_MENU_BLOB` (`app_write.kt:65`), duplicated
      buffer/IEC helpers, 8 `procOvlEnter` wrappers, overlay split across
      `*Ovl` pairs.
      Work: same migration set as A08; keep save/load/find/format overlay code
      boundaries intact.
      Acceptance: no raw menu blob or local helper copies; write Open/Save,
      formatting, find VICE tests pass; overlays remain within budgets.
      Resolution (2026-12-24): `WRITE_MENU` `MenuEntry` table + `menuBarTable`;
      input handlers moved to `.ovl3` so resident stays below `$B000`.

- [x] **GUI-A10 — Shared joystick movement logic in drivers.**
      Evidence: direction/acceleration logic repeated in `drv_1351.kt`,
      `drv_joy2.kt`, `drv_amiga.kt`.
      Work: factor common joystick delta helper if it fits the 768-byte resident
      driver slot; keep per-driver polling/acceleration parameters.
      Acceptance: drivers still fit `$5D00-$5FFF`; input tests cover all three
      drivers.
      Resolution (2026-12-24): shared `wolin.gui.joystickDelta` returns packed
      `(dx,dy)`; driver payloads are 557/141/339 bytes; test builds all three.

- [x] **GUI-A11 — Modernise counted loops and ID chains.**
      Evidence: 173 `while` loops vs 0 `for` loops in GUI apps; 0 `when`
      expressions; many `if/else` dispatch chains.
      Work: convert mechanical index loops to `for` and enum/ID chains to `when`
      (after L03 where applicable); keep `while` for non-counter loops and any
      hot path where code size/perf regresses.
      Acceptance: diff mechanically reviewable; code-size check and VICE tests
      pass; no behavior changes.

- [x] **GUI-A12 — Reduce/encapsulate mutable global state where practical.**
      Evidence: `app_web`/`app_write` hold 30+ mutable globals; client toolkit
      uses ambient module state; global addressing is cheap on 6502.
      Work: audit for safe grouping into file-local state structs/helpers where
      it does not increase code size/ZP pressure; document deliberate globals on
      hot paths.
      Acceptance: measurement before/after (image size, ZP); no size/ZP
      regression without justified tradeoff; tests pass.
      Resolution (2026-12-24): no state grouping applied; deliberate hot-path
      globals documented in `app_web`/`app_write`; latest maps show ZP bss 3 B
      and resident/noinit: web `$A186/$A730`, write `$AB7D/$AEB4`.

### Final verification

- [x] **GUI-V01 — Full GUI OS regression run after cleanup.**
      Work: rebuild all `examples/gui_os` images via `build.sh`; run existing
      GUI/linker/VICE tests; verify image sizes against linker budgets and
      `meatloaf/`/`disk.d64` outputs; run standalone and disk-boot smoke paths.
      Acceptance: green build/test run; artifacts regenerated; no unresolved
      duplication items remain unless explicitly deferred in this list.
      Verified (2026-12-24): `sh examples/gui_os/build.sh` green (D64 663 blocks,
      D81 and `meatloaf/` regenerated); GUI compile/linker tests and all GUI
      VICE suites pass (`GuiPhase1/2/3`, `GuiBoot`, `GuiOverlay`,
      `GuiIecLoad`, `GuiInputPlugin`, `GuiClock`, `GuiClientToolkit`,
      `BootScript`, `StandalonePicker`, `ReuBank0*`).
