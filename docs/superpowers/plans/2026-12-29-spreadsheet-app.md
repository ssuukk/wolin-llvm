# Spreadsheet App Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. Nothing in this plan has been implemented yet.

**Goal:** Add `app_sheet` (`SHEET`), a REU-backed 26×100 spreadsheet for Wolin GUI OS with fixed-point decimal arithmetic, formulas/ranges, grid editing/scrolling, clipboard, and CSV IEC/Meatloaf Save/Open.

**Architecture:** Follow the `WRITE`/`WEB` memory model: data in the app's private 64 KiB REU bank via `ReuByteBuf`, cold code in 4 KiB `@section(".ovlN")` overlays, shared `batch`/`fmt`/`clipboard`/`iec_client` from `guikit.wlib`/`ieclib.wlib`/`cliplib.wlib`. Never use `float`: numeric values use a 7-significant-digit decimal fixed-point type (`stdlib/wolin/fixdec.kt`) that links only integer helpers. Cells are 8-byte fixed records (`[kind/flags, mantissa 4B, exp+signed, auxOff 2B]`), 2,600 cells = 20,800 B, plus a 14,000 B text/formula payload pool; all sheet data stays in REU (~35 KiB of the ~39.4 KiB private free space).

**Tech Stack:** Wolin `.kt` GUI app, `stdlib/wolin/gui/client/{reu_buf,batch,fmt,clipboard,iec_client,file_pick,controls,widget,overlay}.kt`, LLVM-MOS linker scripts (`--os-gui-proc --wlib`, `.ovl0`–`.ovl7`), Gradle/JUnit (`GuiClientCompileTest`, VICE runtime tests), `examples/gui_os/build.sh`.

**Spec:** Numeric representation follows `docs/superpowers/specs/2026-12-29-calc-fixed-point-design.md`; memory limits are in `examples/gui_os/README.md` and `stdlib/link/c64-gui-proc.ld`.

## Global Constraints

- **No IEEE-754 float in `SHEET`.** If `__addsf3`/`__mulsf3`/`__divsf3` or any `*sf3`/`*sfsi` compiler-rt symbol appears in the link map, the numeric implementation is wrong.
- **Resident/RAM limits:** with `--wlib` + overlays, `load_end <= 0xA000`, `__noinit_end <= 0x9000` (overlay window is `$9000–$9FFF`), each `.ovlN` section `<= 0x1000`, and `ext_len <= 0x3F80`. If resident or an overlay overflows, move cold app-owned functions to another overlay or reduce sheet capacity; never merge a broken build and never silently switch to static 24 KiB without recording the failure.
- **REU budget:** `35,000 B` for sheet data + metadata inside one 64 KiB process bank. Do not add `heap.kt`/`RcStr` or RAM arrays for the cell table; use `ReuByteBuf`/`ReuSlotTable` and small resident row/line buffers only.
- **Shared library constraint:** do not add heap/GC/runtime state to `guikit.wlib`, `ieclib.wlib`, or `cliplib.wlib`. Do not export sheet-specific globals from a `.wlib`.
- **Sheet capacity fixed at 26 columns (`A`–`Z`) × 100 rows (1–100).** Cell record = 8 B; payload pool = 14,000 B. Values are limited to 7 significant decimal digits; text/formula payload stores UTF-8 source.
- **Full-screen UI:** window opens full screen like maximized `app_write` — full desktop below the menu bar (`col=0,row=2,wCols=40,hRows=23`, 320×168 client), with formula bar, grid, scrollbars, and status bar; no resizable window.
- **Existing stale checks are pre-existing:** current tests show `GuiClientCompileTest` GUIKIT overflow (`guikit.wlib` built with `strbuf.kt` is ~9.1 KiB > 8 KiB) and `GuiClientToolkitRunTest` expects catalogue count `11` while `GUI_APP_COUNT` is `12`. Task 1 must restore a green GUIKIT gate before `SHEET` can be built; Task 7 updates the catalogue-count expectation to `13`.

## Review Focus

- `fixdec.kt`: canonical zero, 7-digit rounding, exponent clamp (`-99..99`), divide-by-zero, overflow, negative results, and format/parse round-trip; no `float`/`double`.
- Sheet model: 8-byte record layout matches offsets exactly; payload pool append never wraps/overflows silently (returns `#FULL`/error); clearing a sheet resets metadata and pool pointer; cell refs bounds-check row/col.
- Formula evaluator: operator precedence (`*`/`/` over `+`/`-`, unary minus, parentheses), ranges, `SUM`/`AVG`/`MIN`/`MAX`/`COUNT`, text/empty cells in ranges, `#DIV/0`, `#REF`, `#CYCLE`, recursion depth cap, and dirty-flag cleanup after errors. No cross-overlay recursion into `.ovlN`.
- UI: full-desktop window border/toolbar/status rules at 320×168 client; visible grid is clipped; only visible cells are formatted; editing Escape cancels without mutating the cell; Enter commits and recalculates; arrow/Tab navigation scrolls into view.
- Build/test gates: `GuiClientCompileTest` parses the `.wproc` header at PRG offsets (`load_end` bytes 8..9, `mem_end` 10..11, `ext_len` 16..17) and asserts `flags == 0x18`, `load_end <= 0x9000`, `mem_end <= 0xA000`, `ext_len <= 0x3F80`, and the PRG length equation; `GuiClientToolkitRunTest` catalogue count is `13`; `app_sheet` is in `gui_os.reu`, `disk.d64`, `meatloaf.d81`, and the deploy folder.

---

### Task 1: Restore GUIKIT slot-0 gate and baseline

**Files:**
- Read/build: `examples/gui_os/build.sh` (GUIKIT block)
- Read: `examples/gui_os/README.md` (REU Shared Libraries)
- Modify only after diagnosis: `stdlib/wolin/strbuf.kt` or `stdlib/wolin/gui/client/{batch,fmt}.kt`, or add an explicitly approved slot-3 shared library per instructions below
- Modify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt` only if the chosen remediation changes GUIKIT build flags

**Interfaces:**
- Consumes: `guikit.wlib` inputs `batch.kt` + `fmt.kt` + `strbuf.kt`
- Produces: `guikit.wlib <= 8192 bytes`, exports present for `StrBuf`/`batch`/`fmt`, green GUIKIT link

- [ ] **Step 1: Record the current gate measurement**

Run:

```bash
cd /home/qus/dev/_c64/wolin-new
CP="$(./gradlew -q printClasspath)"
java -cp "$CP" pl.qus.wolin.driver.MainKt --os-gui-lib 0 \
  --wlib-export stdlib/wolin/gui/client/batch.kt \
  --wlib-export stdlib/wolin/gui/client/fmt.kt \
  --wlib-export stdlib/wolin/strbuf.kt \
  -o /tmp/guikit_test.wlib \
  stdlib/c64/reu.kt stdlib/wolin/os/syscalls.kt stdlib/wolin/gui/syscalls.kt \
  stdlib/wolin/gui/client/batch.kt stdlib/wolin/gui/client/fmt.kt stdlib/wolin/strbuf.kt
```

Expected currently: `WLIB exceeds 8 KiB window`; `/tmp/guikit_test.wlib.map` reports `.text` ~`0x23A9` (9,129 B) at `$A09D`, ~1.1 KiB over. Do not proceed to Task 7 until this passes.

- [ ] **Step 2: Recover at least 1,094 bytes from GUIKIT slot 0**

Inspect `/tmp/guikit_test.wlib.map` and choose the smallest safe remediation:
- Prefer trimming cold/duplicated exported helpers in `batch.kt`/`fmt.kt`/`strbuf.kt` (do not remove public APIs used by existing apps/tests: `StrBuf.*`, `DrawBatch.*`, `GuiWindow.*`, `fmt` helpers).
- If shrinking cannot recover enough, move one complete shared source file to an unused WL1 slot (Bank 6 slot 3 at `$6000`) only after verifying the kernel/trampoline accepts slot 3, updating `--os-gui-lib 3`, the build/pack list in `build.sh`, and `README.md`; keep `guikit.wlib` exports intact for apps that do not opt in. Record the chosen split in the plan/commit.

- [ ] **Step 3: Re-run the gate and compile tests**

Run the command from Step 1 and verify file size `<= 8192` bytes, then:

```bash
./gradlew test --tests '*GuiClientCompileTest*'
```

Expected: `guikit.wlib should compile cleanly` passes. Record the remaining unrelated failure(s), notably the stale `GuiClientToolkitRunTest` catalogue count, so Task 7 updates them deliberately.

---

### Task 2: Fixed-point decimal library (`fixdec.kt`)

**Files:**
- Create: `stdlib/wolin/fixdec.kt`
- Create: `src/test/kotlin/pl/qus/wolin/ir/FixDecIrTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/FixDecRunTest.kt`
- Modify: `tools/wolin-build/src/resolve.rs` only if the build tool has an explicit STDLIB_ORDER and needs `wolin/fixdec.kt` listed
- Modify: `reference/Stdlib.md` (API summary)

**Interfaces:**
- Consumes: `udword`, `uword`, `ubyte`, `sbyte`, integer arithmetic; no `heap.kt`, no `float`
- Produces: `struct Dec { var mantissa: udword; var exp: sbyte; var neg: ubyte }` with `mantissa` in `0..9,999,999`, canonical zero `(0,0,0)`; error codes `DEC_OK`, `DEC_ERR_SYNTAX`, `DEC_ERR_OVERFLOW`, `DEC_ERR_DIV0`, `DEC_ERR_RANGE`; `decZero`, `decFromU32`, `decParse`, `decFormat`, `decPlain`, `decAdd`, `decSub`, `decMul`, `decDiv`, `decNeg`, `decAbs`, `decCmp`, `decIsZero`

- [ ] **Step 1: Write failing IR compile test**

Create `FixDecIrTest` compiling a program that calls every exported `Dec` function plus `stdlib/wolin/fixdec.kt`; assert IR contains the expected functions and does not reference `__addsf3`/`__mulsf3`/`__divsf3`/`__floatsisf`/`__fixsfsi`.

- [ ] **Step 2: Run it to verify RED**

Run: `./gradlew test --tests '*FixDecIrTest*'`
Expected: FAIL because `stdlib/wolin/fixdec.kt` is missing.

- [ ] **Step 3: Implement `fixdec.kt`**

Use integer-only decimal arithmetic:
- normalize mantissa to `1..9,999,999` with trailing zeros shifted into `exp`; clamp `exp` to `-99..99` (overflow above `1e37` returns `DEC_ERR_OVERFLOW`, underflow to 0 normalizes zero).
- `decParse`: optional sign, digits, optional `.`, exponent `e/E±digits`; reject empty/malformed; 7 significant digits with round-half-up; values outside exponent range return syntax/overflow error.
- `decFormat`: 7 significant digits max, trim trailing zeros; plain decimal for values in `[1e-4, 1e7)`, scientific `d.dddE±nn` outside; `decPlain` always plain decimal for CSV if in range, else `#OVF`/scientific per chosen test contract.
- `decAdd`/`decSub`: align exponents by decimal digit shifts, round to 7 digits; `decMul`/`decDiv`: digit-schoolbook or `udword` intermediate helpers (check no 64-bit soft-float; `udword` divide/mod runtime is acceptable but measure size).
- Never emit `float`/`double`; do not depend on `heap.kt`.

- [ ] **Step 4: Add VICE integration test**

Create `FixDecRunTest` using the `SdkLocator`/`ViceRunner` harness pattern from `RcStrTest`: compile a small program that packs results into fixed output bytes, run in VICE, assert parse/format, zero/sign, add/sub/mul/div, 7-digit rounding, exponent boundary, `1/0` → `DEC_ERR_DIV0`, malformed input → syntax error, and overflow.

- [ ] **Step 5: Run IR and VICE tests**

Run: `./gradlew test --tests '*FixDecIrTest*' --tests '*FixDecRunTest*'`
Expected: PASS.

---

### Task 3: REU-backed sheet model (`sheet_model.kt`)

**Files:**
- Create: `examples/gui_os/sheet_model.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/SheetModelRunTest.kt`
- Read: `stdlib/wolin/gui/client/reu_buf.kt` (`ReuByteBuf` API)

**Interfaces:**
- Consumes: `ReuByteBuf`, `Dec` from `stdlib/wolin/fixdec.kt`
- Produces: constants `SHEET_COLS = 26`, `SHEET_ROWS = 100`, `SHEET_CELLS = 2600`, `SHEET_CELL_BYTES = 8`, `SHEET_POOL_CAP = 14000`; cell record layout: byte 0 kind/flags (`bits0..2` kind: 0 empty, 1 number, 2 text, 3 formula, 4 error; bit5 dirty, bit6 visiting, bit7 error), bytes 1..4 `Dec.mantissa` LE, byte 5 `Dec.exp` (`sbyte`), byte 6 sign/keep (`neg` in bit7), bytes 6..7 payload offset (uword); functions `sheetInit`, `sheetClear`, `sheetCellKind`, `sheetGetDec`, `sheetSetNumber`, `sheetSetText`, `sheetSetFormulaSource`, `sheetGetPayload`, `sheetPayloadLen`, `sheetPoolUsed`, `sheetRowFetch(row, dst)`, `sheetMarkFormulaDirty`, `sheetClearDirty`

- [ ] **Step 1: Implement model with row caching**

- Store 2,600 cell records in `ReuByteBuf` at offset 0 (20,800 B); payload pool at offset 20,800 (14,000 B); sheet metadata (pool next offset, max row/col) in small `.bss` in this file.
- `sheetRowFetch(row, dst: ubyte[208])` reads one 26-cell row in one REU transfer for rendering/recalc; `sheetGetCell`/`sheetSetCell` work on row buffer or direct record fetch/write.
- Payload pool records: `[len ubyte][bytes]` for text; for formulas `[srcLen ubyte][source UTF-8][bcLen ubyte][RPN bytecode]`. Append-only per edit; when pool low (`offset + len + 1 > SHEET_POOL_CAP`), return `#FULL` and keep the old cell unchanged. `sheetClear` resets pool pointer and clears only the 20,800 B cell area (REU fill via `ReuByteBuf` chunked writes; do not allocate RAM).
- `sheetMarkFormulaDirty` scans rows, sets dirty bit on formula cells; bounds-check row `0..99`, col `0..25`.

- [ ] **Step 2: Add runtime test**

`SheetModelRunTest` compiles a harness with `reu_buf.kt`, `fixdec.kt`, `sheet_model.kt` (plus `reu.kt`, `os/syscalls.kt`, `gui/syscalls.kt` as required by `ReuByteBuf`) and exercises in VICE: init/clear, set/get number/text/formula, row compact 208 B transfer, pool append reaching `#FULL` without corrupting prior cells, metadata after clear, and out-of-bounds refs returning error/empty.

- [ ] **Step 3: Run model test**

Run: `./gradlew test --tests '*SheetModelRunTest*'`
Expected: PASS.

---

### Task 4: Formula parser and evaluator (`sheet_formula.kt`)

**Files:**
- Create: `examples/gui_os/sheet_formula.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/SheetFormulaRunTest.kt`

**Interfaces:**
- Consumes: `sheet_model.kt`, `fixdec.kt`
- Produces: error codes `SHEET_ERR_NONE`, `SHEET_ERR_SYNTAX`, `SHEET_ERR_REF`, `SHEET_ERR_DIV0`, `SHEET_ERR_CYCLE`, `SHEET_ERR_OVERFLOW`, `SHEET_ERR_VALUE`, `SHEET_ERR_FULL`; `sheetCompileFormula(src: ubyte[], len: ubyte, outBc: ubyte[], cap: ubyte): ubyte` → `(bcLen, err)` via out params or result; `sheetEvalCell(row, col, out: Dec^): ubyte`; `sheetRecalcAll()`; `sheetFormatValue(row, col, dst, cap): ubyte`

- [ ] **Step 1: Define token grammar and RPN opcodes**

Grammar (precedence low→high): comparisons optional/stretch; `+ -`, `* /`, unary `+ -`, parentheses, decimal integer literals, cell refs `A1`–`Z100`, ranges `A1:B5`, function call `NAME(args)` with args separated by `,`. MVP functions: `SUM`, `AVG`, `MIN`, `MAX`, `COUNT`; ranges allowed as function arguments; reject nested ranges/unknown names with `SHEET_ERR_SYNTAX`.
RPN bytecode opcodes: `PUSH_NUM` (6-byte `Dec` or 4-byte mantissa+exp/sign), `PUSH_CELL` (row/col 2 B), `PUSH_RANGE` (start/end 4 B), `ADD`, `SUB`, `MUL`, `DIV`, `NEG`, `FUNC_SUM/AVG/MIN/MAX/COUNT`, `END`. Keep bytecode length `<= 127` bytes and stack depth `<= 16` (resident stack 16×8 B).

- [ ] **Step 2: Implement compile + evaluator with cycle guard**

- `sheetCompileFormula` parses source (leading `=` stripped by caller or accepted) and emits RPN; syntax errors leave cell unchanged.
- `sheetEvalCell(row,col)`: empty → 0; number → value; text → `#VALUE` when used numerically; formula → if not dirty return cached value; if visiting flag set return `#CYCLE`; set visiting, evaluate RPN, propagate referenced cells recursively (depth limit 32 + visiting bit), store value + error bit, clear visiting/dirty, return code.
- Ranges iterate cells in row-major order; `COUNT` counts numeric cells (including formula results); `SUM`/`AVG`/`MIN`/`MAX` ignore empty/text/error? Define and test: errors propagate; empty/text ignored; `AVG` with zero numeric cells → `#DIV/0`; `MIN`/`MAX` with zero numeric cells → 0.
- `sheetRecalcAll` scans all rows and evaluates dirty formula cells; errors stored as error kind so display shows `#DIV/0`, `#CYCLE`, `#REF`, `#VALUE`, `#FULL`.
- `sheetFormatValue`: error code → symbolic text; number → `decFormat`; text → raw payload. Never format hidden cells from UI.

- [ ] **Step 3: Add evaluator runtime test**

`SheetFormulaRunTest` compiles a VICE harness with model+formula+fixdec and writes assertions for: `=1+2*3` → `7`; `=(1+2)*3` → `9`; unary `-`; refs and ranges `=SUM(A1:B2)`; `AVG/MIN/MAX/COUNT`; forward reference recalculation; text cell error; divide-by-zero; cycle `A1=A1+1` → `#CYCLE`; dirty clear after error; malformed formula → syntax error; capacity overflow → `#FULL`.

- [ ] **Step 4: Run formula test**

Run: `./gradlew test --tests '*SheetFormulaRunTest*'`
Expected: PASS; check emitted IR/link map for absence of float runtime symbols.

---

### Task 5: Spreadsheet UI (`app_sheet.kt`)

**Files:**
- Create: `examples/gui_os/app_sheet.kt`
- Read/reuse: `examples/gui_os/app_write.kt` (window/menu/file-pick patterns), `stdlib/wolin/gui/client/{batch,controls,widget,clipboard}.kt`

**Interfaces:**
- Consumes: `sheet_model.kt`, `sheet_formula.kt`, `fixdec.kt`, `GuiWindow`, `DrawBatch`, `GuiMenuBar`, `TextBox`/editable-slice helpers, `ScrollBar`, `StatusBar`
- Produces: `app_sheet.prg` (`SHEET`), full-desktop window, grid navigation/edit/format/scroll/recalc

- [ ] **Step 1: Implement full-screen 320×168 client layout**

Window fills the whole available desktop below the menu bar, same as maximized `app_write`: `WIN_COL=0, WIN_ROW=2, WIN_W_COLS=40, WIN_H_ROWS=23` (320×168 px client, screen `x=0..319`, `y=16..199`):
- top formula/input bar (cell reference box + editable formula buffer, 16 px);
- column headers (`A..Z` visible slice) and row headers (row number, 24 px);
- grid viewport showing at least 6 columns × 12 rows at 48×10 px cells, clipped to viewport; draw grid lines and formatted values only for visible cells fetched via `sheetRowFetch`;
- vertical/horizontal scrolling by selection/keyboard and scrollbar drag/click; scroll offsets in resident `.bss`;
- bottom `StatusBar` (`w=318`, icon/status text e.g. cell type/error/pool full).

- [ ] **Step 2: Implement editing and recalculation**

- Key handling: arrows move selection (auto-scroll), Tab/Shift-Tab moves right/left, Enter commits and moves down, Escape cancels edit, Backspace/Delete edits/clears cell, printable UTF-8 characters append to formula buffer (`uword` codepoint via `guiEventKeyChar`), formula buffer supports caret Left/Right/Home/End and clipboard line editing if reusable.
- Typing on selected cell starts edit prefilled with raw source (formula includes `=`; number/text raw); commit: empty input clears cell; leading `=` compiles formula (`SHEET_ERR_SYNTAX` shown in status/formula bar, cell not corrupted); else `decParse` success stores number, failure stores text payload; call `sheetMarkFormulaDirty` + `sheetRecalcAll` once per commit (not per keystroke).
- Formula bar always shows selected cell source (formula source / raw text / formatted number when not editing).
- Menu bar: `File` (New, Open, Save), `Edit` (Cut, Copy, Paste, Clear Cell), `Help`/`About` optional; register via `GuiWindow.menuBarTable` like `app_write`.
- Single-cell clipboard copy/paste via `cliplib` (`guiClipWrite`/`guiClipRead` patterns in `app_write`); paste of `=...` formulas recompiles in target cell.

- [ ] **Step 3: Add compile smoke check before overlays grow**

Add a temporary direct compile command with the source list from Task 7 and verify `rc == 0`; record `bss`/`load_end` from the map. Move cold UI helpers to later overlays only after it links.

---

### Task 6: CSV Save/Open (`sheet_io.kt` overlay)

**Files:**
- Create: `examples/gui_os/sheet_io.kt`
- Modify: `examples/gui_os/app_sheet.kt` (wire File Open/Save + status messages)
- Read/reuse: `examples/gui_os/app_write.kt` Open/Save handlers, `stdlib/wolin/gui/client/file_pick.kt`

**Interfaces:**
- Consumes: `filePickRun`, `iec_client` SEQ read/write via `ieclib.wlib`, sheet model/formula, `Dec`
- Produces: `sheetSaveCsv(dev, nameBuf, nameLen): ubyte` and `sheetLoadCsv(dev, nameBuf, nameLen): ubyte`; overlay-ready functions (no `.bss` state inside overlay section)

- [ ] **Step 1: Implement serializer/parser**

- Save: walk `row 0..99`, find last non-empty row/col; emit CRLF-terminated rows; comma-separated fields; quote fields containing comma/quote/CR/LF with RFC4180 doubled quotes; numbers via `decFormat`/plain decimal (no scientific unless value out of plain range, then quoted scientific accepted on load); formulas save `=` + source; text raw UTF-8. Stream through a 256 B resident line buffer and `iec_client` SEQ write helpers; never allocate heap.
- Load: clear sheet first; stream SEQ input line-by-line (accept CRLF/LF/CR), parse comma fields with quoted `""`, enforce 26 cols × 100 rows; leading `=` compiles formula and stores source+bytecode; valid numeric via `decParse` stores number; otherwise stores text; payload pool overflow stops with `#FULL` error and leaves previous cells intact (or returns error status), then `sheetRecalcAll()` + redraw.
- Wire Open/Save through `filePickRun` with `FILE_REQ_OPEN`/`FILE_REQ_SAVE`, default name `SHEET.CSV`; show status bar message on success/cancel/error.

- [ ] **Step 2: Add CSV round-trip test**

Create `SheetCsvRunTest` (or extend `SheetModelRunTest`) compiling `sheet_model.kt` + `sheet_formula.kt` + `sheet_io.kt` with a temporary in-memory IEC/REU buffer or VICE drive; assert save→load round-trip for numbers, negative/decimal values, text with commas/quotes, formulas with ranges, empty cells, and `#FULL` handling. If direct IEC harness is too heavy, factor CSV encode/decode into pure `sheetCsvEncodeRow`/`sheetCsvDecodeRow` functions and test those in VICE plus one `filePick` protocol smoke.

- [ ] **Step 3: Run CSV test**

Run: `./gradlew test --tests '*SheetCsvRunTest*'` (or the extended model test)
Expected: PASS.

---

### Task 7: Build, package, catalogue, docs

**Files:**
- Modify: `examples/gui_os/build.sh` (app_sheet compile block + REU pack list `(7, "app_sheet.prg")` + disk.d64 + meatloaf.d81 + deploy copy `SHEET`)
- Modify: `stdlib/wolin/gui/client/app_catalog.kt` (`GUI_APP_COUNT = 13`, `GUI_APPS[13]` add `[a"Sheet", a"SHEET", 7, 2, 0]`)
- Modify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt` (add `Sheet spreadsheet app compiles cleanly...` test)
- Modify: `src/test/kotlin/pl/qus/wolin/it/GuiClientToolkitRunTest.kt` (expect catalogue count `13`)
- Modify: `examples/gui_os/README.md` (app table row, REU bank 7 note, overlay/wlib notes)

**Interfaces:**
- Consumes: `app_sheet.kt`, `sheet_model.kt`, `sheet_formula.kt`, `sheet_io.kt`, `stdlib/wolin/fixdec.kt`, `guikit/ieclib/cliplib` `.exports`
- Produces: built `app_sheet.prg`, packed REU bank 7, catalogue entry, disk/deploy artifacts, docs, compile-test header gate

- [ ] **Step 1: Add `app_sheet` build block**

Compile with `--os-gui-proc` + `--wlib` for all three libraries + `--file-section` assignments for cold files, for example:
- `sheet_formula.kt` parser/evaluator: `@section(".ovl1")` or `--file-section ...=.ovl1` (ensure evaluator hot path does not switch overlays per cell; if needed keep evaluator resident and move only parser/compiler);
- `file_pick.kt` + `sheet_io.kt`: `--file-section ...=.ovl2`/`.ovl3`;
- any cold app UI helpers in `.ovl0`/`.ovl4` following `app_web`/`app_write` annotations.

Source list must include `c64/reu.kt`, `wolin/os/syscalls.kt`, `wolin/gui/syscalls.kt`, `wolin/gui/client/reu_buf.kt`, `overlay.kt`, `batch.kt`, `fmt.kt`, `clipboard.kt`, `iec_client.kt`, `widget.kt`, `controls.kt`, `file_pick.kt`, `wolin/fixdec.kt`, and the sheet files. Keep each overlay `<= 0x1000`; if linker rejects, move one cold file/function group to another `.ovlN` (max `.ovl7`).

- [ ] **Step 2: Add `GUI_APPS` catalogue entry and update tests**

Set `GUI_APP_COUNT = 13`, `GUI_APPS: GuiAppEntry[13]`, append Sheet entry (`bank=7`, existing glyph `2`, `system=0`) so launcher/Files pick it up. Update `GuiClientToolkitRunTest` expected count from `11` to `13` (the test was already stale at `12`). Rebuild launcher/files because they include `app_catalog.kt`.

- [ ] **Step 3: Pack/deploy**

Add `(7, "app_sheet.prg")` to the `gui_os.reu` packing loop; add `-write "$OUT_DIR/app_sheet.prg" "sheet,p"` to both `disk.d64` and `meatloaf.d81`; add `cp "$OUT_DIR/app_sheet.prg" "$DEPLOY_DIR/SHEET"`. Update the `build.sh` echo text and README table for the new REU bank 7 occupant and app count.

- [ ] **Step 4: Add compile-test header gate**

Add `GuiClientCompileTest` Sheet test mirroring the `app_write`/`app_web` tests:
- run the same wlib/overlay build inputs as `build.sh`;
- assert `rc == 0`, `flags == 0x18`, `loadEnd <= 0x9000`, `memEnd <= 0xA000`, `extSize in 1..0x3F80`, `2 + (loadEnd - 0x6000) + extSize == bytes.size`;
- assert linker map contains no `*sf3`/`*sfsi`/`__fixsfsi`/`__floatsisf` symbols and no `heap.kt` symbols.

- [ ] **Step 5: Run compile/test gates**

Run:
```bash
sh -n examples/gui_os/build.sh
./gradlew test --tests '*GuiClientCompileTest*' --tests '*GuiClientToolkitRunTest*'
```
Expected: PASS. If `load_end > 0x9000`, move cold code to overlays; if `extSize > 0x3F80`, reduce pool capacity or move more cold code out of `.reu_rodata` rather than silently changing constants.

---

### Task 8: End-to-end verification and cleanup

**Files:**
- Verify: `examples/gui_os/{build.sh,app_sheet.prg,meatloaf/,gui_os.reu,disk.d64}` (build artifacts; do not commit generated binaries unless repo convention says so)
- Verify docs: `examples/gui_os/README.md`, `reference/Multitasking OS.md` if it lists apps/banks

- [ ] **Step 1: Run full focused checks**

Run:
```bash
./gradlew test --tests '*FixDec*' --tests '*SheetModel*' --tests '*SheetFormula*' --tests '*SheetCsv*'
./gradlew test --tests '*GuiClientCompileTest*' --tests '*GuiClientToolkitRunTest*'
sh -n examples/gui_os/build.sh
```
Record exact results; unrelated pre-existing failures must be named, not fixed in this task.

- [ ] **Step 2: VICE manual/GUI smoke**

Build with `bash examples/gui_os/build.sh` and launch `app_sheet.prg` from the launcher or REU-only boot:
- confirm full-desktop window border/title/formula bar/grid/status render at `x=0..319`, `y=16..199` with the menubar visible;
- enter `10` in A1, `20` in A2, `=SUM(A1:A2)` in A3 → `30`; test `=A1*2`, `=A3/0` → `#DIV/0`, `A1=A1+1` → `#CYCLE`;
- edit text, arrow/Tab/Enter navigation, scroll to Z100, Save `TEST.CSV`, New, Open `TEST.CSV` and verify values/formulas return;
- check task responsiveness and no REU corruption when switching to `WRITE`/`WEB` and back.

- [ ] **Step 3: Size/cleanup report**

Record final `load_end`, `__noinit_end`, `ext_len`, each `.ovlN` size, sheet data bytes, and any fallback/limitation. Delete temporary harness files and generated debug outputs; keep only source/tests/docs/build changes required by the tasks.
