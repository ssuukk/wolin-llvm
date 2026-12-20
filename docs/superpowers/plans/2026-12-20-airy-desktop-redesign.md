# Wolin Graphical OS — Airy Desktop & Classic Mac/GEOS Redesign Plan

> **For agentic workers:** Implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. Keep `kernel.prg < $6000`, `gui_server.prg < $C000`, and `./gradlew test` passing at every commit.

**Goal:** Redesign Wolin OS's 320×200 VIC-II hires UI into a calm, airy, Cult64 / Classic Mac / GEOS desktop featuring a 16px white menu bar with live uptime clock, 16px monochrome pinstriped window title bars with centered titles and close boxes, automatic 1px window borders, 2px black drop shadows, a flat cyan desktop with clickable app icons, a refreshed open proportional font, new structural client widgets (`PathBar`, `ScrollBar`, `StatusBar`, 12px `ListView`), restyled demo apps, and a new `"Volumes"` showcase browser app (`app_files.kt`).

**Architecture:** All visual improvements stay 100% inside the existing `320×200` VIC Bank 3 hires framebuffer, `8×8` cell-aligned zero-copy REU compositor (`gui_server.wproc`, REU Bank 5), and fixed `$0930` GUI syscall ABI—requiring **zero** new kernel syscalls and keeping `kernel.prg` within its 217-byte headroom. Removing the old `Launcher` popup and compacting `tmPutDec` frees ~1.1 KiB inside `gui_server.wproc` to comfortably house the 2-row menu bar, 2-row Mac chrome, drop shadow, and desktop icons.

**Tech Stack:** Wolin Kotlin (`wolinc`), LLVM-MOS SDK (`mos-c64-clang`), VICE (`x64sc -reu`), JUnit 5, `c1541`.

**Spec:** `docs/superpowers/specs/2026-12-20-airy-desktop-redesign-design.md`

---

## Locked Design Decisions

- **Menu bar & title bar height:** Both `16px` (`2` cell rows): menu bar owns `rows 0..1`, desktop starts at `row 2`, window chrome owns `localRow 0..1` (`clientRow0 = row + 2`).
- **Chrome style:** Classic Mac / GEOS monochrome — active title bar (`BLACK on WHITE` `0x01`) with horizontal pinstripes, white-haloed `9×9` left close box, and centered title; inactive title bar (`GRAY on WHITE` `0xC1` or plain `BLACK on LIGHT_GRAY` `0x0F`) without pinstripes; automatic 1px left/right/bottom client frame; `2px` black drop shadow on desktop cells.
- **Desktop & boot:** Solid `BLACK on CYAN` (`0x03`, zero dither) desktop + `Color.CYAN` border, 6 clickable `24×16` desktop icons (`Volumes`, `Hello`, `Notes`, `Calc`, `Clock`, `Tasks`), booting with only `"Volumes"` (`FILES`, Bank 10) open.
- **Client scope:** New `PathBar`, `ScrollBar`, `StatusBar`, and 12px-pitch `ListView` in `controls.kt`; new `app_files.kt` (`FILES`); unified airy `BLACK on WHITE` restyling of `app_hello.kt`, `app_clock.kt`, `app_notes.kt`, and `app_calc.kt`.
- **Memory guard:** `kernel.prg` must stay `< $6000` and `gui_server.prg` must stay `< $C000` (if `gui_server.prg` headroom drops `< 300 B`, extract `Task Manager` into a standalone `.wproc` app in Bank 11).

---

## Phase 1 — Memory Headroom, Airy Font & Flat Cyan Desktop

### Task 1.1: Reclaim `gui_server.wproc` Headroom (Compact `tmPutDec` & Remove `Launcher` Popup)
**Files:**
- Modify: `stdlib/wolin/gui/window_manager.kt`
- Modify: `stdlib/wolin/gui/menubar.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiPhase3RunTest.kt`

**Interfaces:**
- Replace the chained `if/else if` divisor cascade in `tmPutDec` (`508 B`) with a 5-entry `const val POW10: uword[5] = [10000, 1000, 100, 10, 1]` loop (~90 B).
- Remove `guiLauncherWin`, `guiLauncherRender`, `guiLauncherHandleClick`, `guiLauncherOpen`, `guiLauncherClose`, and System Menu item 4 (`"Launcher"`) from `menubar.kt` / `window_manager.kt`, while keeping `guiLauncherActivate(bank)` / `guiLauncherAppTask` / `guiLauncherAppWindow` reusable by Desktop Icons (Task 3.1).
- Update `guiTaskManagerRender` to use unified `BLACK on WHITE` (`0x01`) client surface and `11px` row pitch.

- [x] **Step 1:** Compact `tmPutDec` using `POW10` table and remove the obsolete `Launcher` popup window & menu entry while keeping `guiActivateAppBank(bank: ubyte)`.
- [x] **Step 2:** Rebuild `examples/gui_os/gui_server.prg` via `sh examples/gui_os/build.sh` and check `gui_server.prg.map` confirms ~1 KiB reclaimed (`__bss_end` well below `$B700`).
- [x] **Step 3:** Run `./gradlew test --tests "pl.qus.wolin.it.GuiPhase*"` and commit `refactor(gui): reclaim gui_server space by compacting decimal formatter and removing Launcher popup`.

### Task 1.2: REU-Backed UTF-8 Font System (`WFN1` at Bank 0 `$8000`), Airy Glyphs & Flat Cyan Desktop
**Files:**
- Create: `tools/gen_sysfont.py` (generates `WFN1` binary with airy ASCII + UTF-8 Polish/Latin-Extended-A + UI symbols)
- Create: `stdlib/wolin/gui/font_reu.kt` (REU `WFN1` header/range loader + 32-glyph RAM cache + UTF-8 decoder)
- Modify: `stdlib/wolin/gui/font_data.kt` (refresh airy ASCII glyphs for standalone non-REU tests)
- Modify: `stdlib/wolin/gui/font_render.kt` (UTF-8 loop + REU glyph cache lookup)
- Modify: `stdlib/wolin/gui/compositor.kt`, `stdlib/wolin/gui/vic_bank3.kt` (flat cyan desktop & border)
- Modify: `examples/gui_os/build.sh`, `examples/gui_os/boot.kt` (pack & load `SYSFONT` to REU Bank 0 `$8000`)
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiPhase2RunTest.kt`, `src/test/kotlin/pl/qus/wolin/it/GuiPhase3RunTest.kt`

**Interfaces:**
- `WFN1` binary at REU Bank 0 `$8000`: 8-byte header (`'W','F', 1, rangeCount, asciiOff, rangesOff`), 9-byte glyph records `[adv, row0..row7]`, 8-byte `RangeEntry` descriptors supporting arbitrary multi-bank BMP ranges.
- `guiFontInit()` loads `WFN1` header + range table from Bank 0 `$8000` and resets the 32-slot direct-mapped glyph cache (`352 B` `.bss`).
- `guiFontFetchSlot(cp: uword): ubyte` fetches glyph on cache miss via 1× 9-byte REU `swapIn` and returns slot index (`0..31`).
- `guiMeasureText` / `guiMeasureTextAddr` / `guiDrawTextToCellRow` / `guiSurfDrawTextAddr` decode UTF-8 (1/2/3-byte BMP sequences) seamlessly!
- `guiCompositorInit` default desktop: `Color.BLACK` on `Color.CYAN` (`0x03`, dither `0x00`); `guiInitVideo` border `Color.CYAN`, bg `Color.WHITE`.

- [x] **Step 1:** Create `tools/gen_sysfont.py` and refresh `font_data.kt` with the airy ASCII font; generate `examples/gui_os/sysfont.bin` (`WFN1` with ASCII + UTF-8 Polish/Latin-Extended + symbols).
- [x] **Step 2:** Implement `stdlib/wolin/gui/font_reu.kt` and update `font_render.kt`, `draw2d.kt`, `menubar.kt`, `compositor.kt` to use the UTF-8 REU glyph cache (calling `guiFontInit()` in `guiCompositorInit()`).
- [x] **Step 3:** Switch desktop defaults to flat `BLACK on CYAN` (`0x03`, dither `0x00`), pack `sysfont.bin` into Bank 0 `$8000` in `build.sh`, `boot.kt`, and VICE tests (`GuiPhase2RunTest` / `GuiPhase3RunTest`), and verify UTF-8 rendering + ASCII metrics in VICE; commit `feat(gui): add REU-backed UTF-8 WFN1 font engine, airy glyphs, and flat cyan desktop`.

---

## Phase 2 — 16px Menu Bar & 16px Classic Mac/GEOS Window Chrome

### Task 2.1: 16px (2-Cell-Row) Top Menu Bar with Right-Aligned Live Uptime Clock
**Files:**
- Modify: `stdlib/wolin/gui/surface.kt`
- Modify: `stdlib/wolin/gui/menubar.kt`
- Modify: `stdlib/wolin/gui/compositor.kt`
- Modify: `stdlib/wolin/gui/window_manager.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiPhase2RunTest.kt`, `src/test/kotlin/pl/qus/wolin/it/GuiPhase3RunTest.kt`

**Interfaces:**
- Add `const val GUI_MENUBAR_ROWS: ubyte = 2` (rows `0..1`, `y = 0..15`).
- `guiCellOwnerAt`: returns `GUI_OWNER_MENUBAR` for `guiMenuBarEnabled && row < GUI_MENUBAR_ROWS`.
- `guiCompositeMenuBarSpan(row: ubyte, cStart: ubyte, count: ubyte)`:
  - Renders row `0` (glyph scanlines `0..3` at `dstY0 = 4`) and row `1` (glyph scanlines `4..7` at `dstY0 = 0`), pure white background (`0x01`), NO hard bottom black line.
  - Menu 0 renders bold `"Wolin"` (`x = 6..38`); active app menus start at `x = 46` with generous `+6px` padding and `+6px` gap; open menu highlights `y = 2..13` inverted.
  - Right-aligned live uptime clock `MM:SS` rendered at `x = 282` (`cols 35..39`) from `guiClockMins` / `guiClockSecs`; `guiServerRun` refreshes only cols `35..39`, rows `0..1` once per 50 ticks when the second advances.
- Dropdowns start at `row = GUI_MENUBAR_ROWS` (`row = 2`), hover/click checks `y < 16` for bar and `row >= 2` for dropdown items, and `guiMoveWindow` clamps `minRow = GUI_MENUBAR_ROWS`.

- [x] **Step 1:** Update `menubar.kt` layout, 2-row rendering, right-aligned clock formatting/dirtying, and `row >= 2` dropdown hit-testing.
- [x] **Step 2:** Wire `row < 2` ownership in `compositor.kt`, `ev.y < 16` bar hit-test in `window_manager.kt`, and periodic clock tick in `guiServerRun`.
- [x] **Step 3:** Update `GuiPhase2RunTest` & `GuiPhase3RunTest` menu coordinates (`y = 6` bar click, `row 2..3` dropdown) and assert both rows `0` and `1` render `0x01` white-on-black menu bar + non-zero clock pixels; run `./gradlew test --tests "pl.qus.wolin.it.GuiPhase*"` and commit `feat(gui): upgrade top menu bar to 16px with live uptime clock`.

### Task 2.2: 16px Classic Mac/GEOS Monochrome Chrome, Automatic 1px Frame & 2px Drop Shadow
**Files:**
- Modify: `stdlib/wolin/gui/surface.kt`
- Modify: `stdlib/wolin/gui/compositor.kt`
- Modify: `stdlib/wolin/gui/window_manager.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiPhase2RunTest.kt`, `src/test/kotlin/pl/qus/wolin/it/GuiPhase3RunTest.kt`

**Interfaces:**
- Add `const val GUI_CHROME_ROWS: ubyte = 2`:
  - `guiWinClientRow0(wid)` returns `guiWinRow[wid] + 2` when `GuiWinFlag.CHROME` is set; `guiWinClientHRows(wid)` returns `h > 2 ? h - 2 : 0`.
- `compositeTitleBarSpan(wid, row, localRow, cStart, count)`:
  - `localRow == 0`: `y=0` full `0xFF` top border, `x=0` / `x=w-1` vertical side borders, active pinstripes (`y=3,5,7`), white-haloed `9×9` close box (`x=5..13, y=3..7`), white-haloed centered title (`glyph rows 0..3` at `dstY0=4`).
  - `localRow == 1`: `x=0` / `x=w-1` vertical side borders, `y=7` full `0xFF` bottom divider, active pinstripes (`y=1,3,5`), close box bottom (`y=0..3`), centered title (`glyph rows 4..7` at `dstY0=0`).
  - Inactive windows omit pinstripes & close box and render in muted `GRAY on WHITE` (`0xC1`) (or `guiWinChromeColor` muted) for clear focus distinction.
- `compositeWindowClientSpan`: after zero-copy REU `swapIn`, overlays 1px left (`0x80` on `localCol == 0`), 1px right (`0x01` on `localCol == winW - 1`), and 1px bottom (`0xFF` on scanline 7 when `clientRow + 1 == clientHRows`) onto live VIC `$E000`.
- `compositeDesktopSpan`: computes window adjacency `(col-1, row)`, `(col, row-1)`, `(col-1, row-1)` and overlays the crisp `+2px/+2px` solid black drop shadow onto desktop cells (zero attribute clash on `0x03`).
- `guiMarkWindowShadowDirty(col, row, wCols, hRows)`: marks `(col, row, wCols + 1, hRows + 1)` dirty on create, move (old & new), raise, and destroy.
- `window_manager.kt`: 2-row title bar hit-test (`localRow < 2`), generous close-box hit rect (`x in [leftX+3..leftX+15], y in [topY+2..topY+13]`), and `guiDragOffRow` tracking so dragging row 1 of a title bar stays smooth.

- [x] **Step 1:** Update `guiWinClientRow0` / `guiWinClientHRows` in `surface.kt` and add `guiMarkWindowShadowDirty`.
- [x] **Step 2:** Implement 2-row Classic Mac title bar, automatic 1px client frame, and 2px desktop drop shadow in `compositor.kt`.
- [x] **Step 3:** Update title-bar hit-testing, close-box rect, and `guiDragOffRow` in `window_manager.kt`.
- [x] **Step 4:** Update `GuiPhase2RunTest` & `GuiPhase3RunTest` for `clientRow0 = row + 2` and add assertions for active pinstripes, 1px client border, 2px drop shadow right/below window, and clean shadow erasure after move/close; run `./gradlew test --tests "pl.qus.wolin.it.GuiPhase*"` and commit `feat(gui): add 16px Classic Mac chrome, 1px client frame, and 2px drop shadow`.

---

## Phase 3 — Desktop Icons

### Task 3.1: Clickable Desktop Icon Grid in `gui_server.wproc`
**Files:**
- Create: `stdlib/wolin/gui/desktop.kt`
- Modify: `stdlib/wolin/gui/compositor.kt`
- Modify: `stdlib/wolin/gui/window_manager.kt`
- Modify: `examples/gui_os/build.sh`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiPhase2RunTest.kt`, `src/test/kotlin/pl/qus/wolin/it/GuiPhase3RunTest.kt`

**Interfaces:**
- 6 desktop icons in `4×3` cell tiles (`32×24` px each) on the left and right desktop margins:
  - Left column (`col = 1`): `Volumes` (`row = 3`, Bank 10), `Hello` (`row = 7`, Bank 6), `Notes` (`row = 11`, Bank 8), `Calc` (`row = 15`, Bank 9).
  - Right column (`col = 35`): `Clock` (`row = 3`, Bank 7), `Tasks` (`row = 7`, opens `guiTaskManagerOpen()`).
- Compact `24×16` (`48 B` each = `288 B` total) crisp 1px black line-art icon bitmaps in `.rodata`, centered horizontally across the 4-cell tile (`+4px` nibble shift), with centered label on row `+2` (`BLACK on CYAN`, inverted highlight pill when selected).
- `guiDesktopCompositeCell(col, row, dstBmpOff)`: renders icon bitmap/label into `guiBitmap` before `compositeDesktopSpan` applies any overlapping window drop shadow.
- `guiDesktopHandleClick(x, y)`: single-click selects icon (marks tile dirty); second click on same icon within 30 ticks launches/focuses target app (`guiActivateAppBank` or `guiTaskManagerOpen`); clicking empty desktop clears selection.

- [x] **Step 1:** Author `stdlib/wolin/gui/desktop.kt` with the 6 `24×16` icon bitmaps, tile layout, renderer, selection state, and double-click launcher.
- [x] **Step 2:** Wire `guiDesktopCompositeCell` into `compositeDesktopSpan` (`compositor.kt`) and `guiDesktopHandleClick` into desktop clicks in `guiServerProcessEvent` (`window_manager.kt`).
- [x] **Step 3:** Add `stdlib/wolin/gui/desktop.kt` to `examples/gui_os/build.sh` and `GuiPhase2RunTest`/`GuiPhase3RunTest` server builds; check `gui_server.prg.map` stays safely under `$C000`.
- [x] **Step 4:** Add a VICE integration test in `GuiPhase3RunTest` verifying desktop icon pixels render on cyan, single-click inverts the icon label, and double-click opens `Task Info` (or launches an app); run `./gradlew test --tests "pl.qus.wolin.it.GuiPhase*"` and commit `feat(gui): add clickable desktop icons with double-click app launching`.

---

## Phase 4 — New Structural Widgets, `"Volumes"` Showcase App & Restyled Desktop Suite

### Task 4.1: Add `PathBar`, `ScrollBar`, `StatusBar` & 12px-Pitch `ListView` to Client Toolkit
**Files:**
- Modify: `stdlib/wolin/gui/client/controls.kt`
- Modify: `stdlib/wolin/gui/client/batch.kt` (if `blitCells` helper is needed for 8×8 mini-icons)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`

**Interfaces:**
- `PathBar(x, y, w, path: string)`: `14px` strip with text at `(x+6, y+3)` and full-width bottom 1px divider.
- `ScrollBar(x, y, h, totalItems, visibleItems, scrollPos)`: `8px`-wide vertical bar with top/bottom `8×8` arrow boxes (crisp triangle glyphs drawn with lines/rects), track outline, and proportional filled thumb; `onEvent(ev): bool` adjusts `scrollPos` on arrow or track click.
- `StatusBar(x, y, w, text: string)`: `12px` bottom strip with top 1px divider, left status label `(x+6, y+3)`, and classic 3-dot diagonal resize grip in the bottom-right corner.
- `ListView`: update default row pitch from `9px` → `12px`, add optional `iconKind: ubyte[8]` (crisp 8×8 drive/folder/app box glyph drawn via `DrawBatch` primitives) and `subItems: string[8]` right-aligned type column (`-- Volume`, `-- App`), plus `lastClickTick` / `activated(ev)` helper for double-click or `Return` activation.
- Update `GuiWindow.open` default colors to `fgBg = 0x01` (`BLACK on WHITE`), `chrome = 0x01` (`BLACK on WHITE`).

- [x] **Step 1:** Implement `PathBar`, `ScrollBar`, `StatusBar`, and refreshed `ListView` in `stdlib/wolin/gui/client/controls.kt`; update default window palette in `batch.kt`.
- [x] **Step 2:** Extend `GuiClientCompileTest` to compile a multi-widget app using `PathBar`, `ScrollBar`, `StatusBar`, and `ListView`, asserting clean compilation and `.wproc` size `< 7 KiB`.
- [x] **Step 3:** Run `./gradlew test --tests "pl.qus.wolin.sema.GuiClientCompileTest"` and commit `feat(gui): add PathBar, ScrollBar, StatusBar, and 12px ListView client widgets`.

### Task 4.2: Create `"Volumes"` Showcase App (`app_files.kt`) & Restyle Demo Apps
**Files:**
- Create: `examples/gui_os/app_files.kt`
- Modify: `examples/gui_os/app_hello.kt`
- Modify: `examples/gui_os/app_clock.kt`
- Modify: `examples/gui_os/app_notes.kt`
- Modify: `examples/gui_os/app_calc.kt`

**Interfaces:**
- `app_files.kt` (`FILES`, REU Bank 10):
  - Opens centered on the desktop (`col = 6, row = 3, wCols = 27, hRows = 18`) so both left & right desktop icon columns stay visible.
  - Title `"Volumes"`, menus `File` (`Open`, `Parent`, `Close`) and `View` (`Root /`, `Apps`, `REU Info`).
  - Uses `PathBar`, `ListView` (12px pitch, drive/folder/app mini-icons, `-- Volume` / `-- App` right column), `ScrollBar`, and `StatusBar` (`"3 items"` / `"5 items"`).
  - Double-clicking or pressing `Return` on `Apps` enters `/Apps`; activating `Hello`/`Clock`/`Notes`/`Calc` launches them via `sysExecReu(bank, 2)`; entering `REU RAM` displays live total/used/free REU stats via `sysGuiMemInfo`.
- Restyle `app_hello.kt`, `app_clock.kt`, `app_notes.kt`, `app_calc.kt`:
  - Unified `BLACK on WHITE` (`0x01`) client surface & `BLACK on WHITE` (`0x01`) Classic Mac chrome.
  - Add `+1` row to `hRows` for the 2-row title bar, shift coordinates inward (`x >= 8, y >= 6`) away from the automatic 1px window frame, and increase vertical text spacing to `11–12px`.

- [x] **Step 1:** Author `examples/gui_os/app_files.kt`.
- [x] **Step 2:** Restyle `app_hello.kt`, `app_clock.kt`, `app_notes.kt`, and `app_calc.kt` with the airy monochrome palette and spacing.
- [x] **Step 3:** Commit `feat(examples): add Volumes browser app and restyle GUI apps to airy Mac theme`.

### Task 4.3: Boot Integration, Packaging, Memory Audit & Visual VICE Verification
**Files:**
- Modify: `examples/gui_os/kernel.kt`
- Modify: `examples/gui_os/boot.kt`
- Modify: `examples/gui_os/build.sh`
- Modify: `examples/gui_os/README.md`

**Interfaces:**
- `boot.kt` & `build.sh`: pack `app_files.prg` (`FILES`) into REU Bank 10 alongside Banks `5..9` (`GUI_SERVER`, `HELLO`, `CLOCK`, `NOTES`, `CALC`), plus include `FILES` in `disk.d64`, `meatloaf.d64`, and `examples/gui_os/meatloaf/FILES`.
- `kernel.kt`: call `guiInitVideo(Color.CYAN, Color.BLACK, Color.WHITE)` and boot only **one** initial window (`FILES`, Bank 10, with IEC fallback to `FILES` on device 8) so the OS boots into a clean, uncrowded desktop with clickable icons and the centered `"Volumes"` window.

- [x] **Step 1:** Update `kernel.kt`, `boot.kt`, `build.sh`, and `README.md`.
- [x] **Step 2:** Run `sh examples/gui_os/build.sh` and inspect `kernel.prg.map` (`< $6000`) and `gui_server.prg.map` (`< $C000`) to confirm clean memory budgets.
- [x] **Step 3:** Run full test suite (`./gradlew test`) to ensure zero regressions across the entire compiler, stdlib, OS, and GUI suites.
- [x] **Step 4:** Boot `examples/gui_os/kernel.prg` + `gui_os.reu` in VICE (`x64sc`), capture a screenshot, and visually inspect menu bar, clock, Mac chrome, drop shadow, cyan desktop, desktop icons, and `"Volumes"` window layout.
- [x] **Step 5:** Commit `feat(examples): boot airy Wolin GUI OS desktop with Volumes browser and icons`.
