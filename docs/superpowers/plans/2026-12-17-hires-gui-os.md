# Wolin Graphical OS (`wolin.gui`) Implementation Plan

> **For agentic workers:** Implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. Keep all existing `--os`, `--os-kernel`, `--os-proc`, and `--os-proc-hires` tests passing at every commit.

**Goal:** Build a preemptive multitasking, 320×200 hires graphical OS on top of `wolin.os`'s dual-process-type architecture, targeting Ultimate 64 (48 MHz + 8–16 MB REU + Meatloaf IEC) with C64 KERNAL ROM banked out (`$01 = $35`) and selective `c64-nokernal` Rust I/O routines, fully testable in VICE (`x64sc`).

**Architecture:** Permanent OS-owned VIC Bank 3 hires framebuffer (`$C000–$C3FF` screen matrix, `$C400–$C7FF` 16 hardware sprites, `$E000–$FF3F` bitmap, `$FFFA–$FFFF` HW vectors), resident 50 Hz Input Driver + Window Server/Compositor (`$0980–$5FFF`), contiguous 24 KiB swappable `.wproc` window (`$6000–$BFFF`), 8×8 cell-aligned overlapping windows backed by 16 KiB REU surfaces (Banks 2..5), resident 864-byte proportional/monospace font + 2D draw-batch engine, top menu bar, and client-side `wolin.gui` widgets with blocking per-app event loops.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), LLVM-MOS SDK (`mos-c64-clang`), 6502 GAS assembly, Rust (`tools/wolin-build` + selective `c64-nokernal` IEC archive), VICE (`x64sc -reu`), JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-17-hires-gui-os-design.md`

---

## Locked Design Decisions

- **No KERNAL (`$01 = $35`):** Hardware IRQ `$FFFE` → `__osTickIrqHw`; no KERNAL calls in GUI OS.
- **Window geometry:** 8×8 cell-aligned (`40 × 25` grid; row `0` = Top Menu Bar, rows `1..24` = desktop).
- **Widget split (Hybrid):** Resident Window Server owns compositor, chrome, top menu bar/dropdowns, resident font (864 B), and 2D draw-batch engine; `.wproc` apps link client-side `wolin.gui` widgets (`trait Widget`, closures) and block in `sysGuiWaitEvent`.
- **Storage / Network:** Meatloaf over IEC via selective `c64-nokernal` Rust routines with 1 MHz turbo guard on U64; testable on VICE virtual disk (`device 8`).
- **Backwards compatibility:** Legacy `--os-kernel` (`$5000` window, `$0050–$008F` proc ZP) stays intact via linker-exported symbols (`__os_proc_zp_start`, `__os_proc_zp_size`, `__os_proc_window_base`, `__os_proc_window_end`).

---

## Phase 0 — No-KERNAL Foundation & VIC Bank 3 Boot

### Task 0.1: Linker-Parameterized Process Window & ZP in Switcher and Kernel
**Files:**
- Modify: `stdlib/link/c64-os.ld`
- Modify: `stdlib/link/c64-os-kernel.ld`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/OsSwitchRuntime.kt`
- Modify: `stdlib/wolin/os/kernel.kt`
- Modify: `stdlib/wolin/os/loader.kt`
- Test: `src/test/kotlin/pl/qus/wolin/driver/OsProcLinkerTest.kt`, `src/test/kotlin/pl/qus/wolin/it/OsProcRunTest.kt`

**Interfaces:**
- Export `__os_proc_zp_start` (`0x0050` in `c64-os-kernel.ld`, `0x0000` in `c64-os.ld`) alongside `__os_proc_zp_size`.
- Replace hardcoded `lda #$50` in `OsSwitchRuntime.kt` (`.Los_proc_changed` / `.Los_proc_fetch`) with `lda #<(__os_proc_zp_start)`.
- Add configurable `osProcWindowBase` / `osProcWindowEnd` / `osProcMinBank` (defaulting to `$5000` / `$C800` / `2` for legacy `--os-kernel`, overridable to `$6000` / `$C000` / `6` for GUI kernel).

- [x] **Step 1:** Update `c64-os.ld`, `c64-os-kernel.ld`, and `OsSwitchRuntime.kt` to use `__os_proc_zp_start`.
- [x] **Step 2:** Parameterize window base/end/minBank in `kernel.kt` and `loader.kt` with legacy defaults.
- [x] **Step 3:** Run `./gradlew test --tests "pl.qus.wolin.*Os*"` to verify zero regressions; commit `refactor(os): parameterize process ZP base and window bounds`.

### Task 0.2: GUI Linker Scripts & CLI Profiles (`--os-gui-kernel`, `--os-gui-proc`)
**Files:**
- Create: `stdlib/link/c64-gui-kernel.ld`
- Create: `stdlib/link/c64-gui-proc.ld`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Linker.kt`
- Modify: `tools/wolin-build/src/config.rs`, `tools/wolin-build/src/build.rs`, `tools/wolin-build/README.md`
- Test: `src/test/kotlin/pl/qus/wolin/driver/OsGuiLinkerTest.kt` (new)

**Interfaces:**
- `c64-gui-kernel.ld`: ZP `$0022–$007F` (`-zp-avail=94`), `__os_proc_zp_start = 0x0080`, `__os_proc_zp_size = 0x007A` (122 B), RAM `$0801–$5FFF`, `.kernel_syscalls` at `$0900–$092F`, `.gui_syscalls` at `$0930–$097F`; fails at link on overflow past `$5FFF`.
- `c64-gui-proc.ld`: ZP `$0080–$00F9` (`-zp-avail=122`), RAM `$6000–$BFFF` (24 KiB = 96 pages), 16-byte `"WP"` header at `$6000` (`flags` bit 3 = GUI app), code at `$6010`, output starts with `$6000` load address.
- `Main.kt` + `wolin-build`: mutually exclusive `--os-gui-kernel` (`os_gui_kernel: true`) and `--os-gui-proc` (`os_gui_proc: true`), both enabling `--stack-interp`.

- [x] **Step 1:** Write failing `OsGuiLinkerTest` verifying ZP split `$0022–$007F` / `$0080–$00F9`, `$6000` `.wproc` header, `$5FFF` overflow guard, and CLI mutual exclusion.
- [x] **Step 2:** Create linker scripts and wire `Linker.kt`, `Main.kt`, and `wolin-build`.
- [x] **Step 3:** Run `OsGuiLinkerTest` and `cargo test --manifest-path tools/wolin-build/Cargo.toml`; commit `feat(driver): add --os-gui-kernel and --os-gui-proc linker profiles`.

### Task 0.3: VIC Bank 3 Boot & Direct Hires Init (No KERNAL)
**Files:**
- Create: `stdlib/wolin/gui/vic_bank3.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiBootRunTest.kt` (new)

**Interfaces:**
- `guiInitVideo(borderColor: ubyte, desktopColor: ubyte)`: sets `$01 = $35`, clears `$E000–$FF3F` (bitmap) and `$C000–$C3FF` (screen matrix), sets `$DD00` Bank 3 (`%00`), `$D018 = $08`, `$D011 = $3B`, `$D016 = $08`, disables sprites initially.
- `guiBitmap: ubyte[uword]^0xe000`, `guiScreen: ubyte[uword]^0xc000`, `guiSpritePtrs: ubyte[8]^0xc3f8`, `guiSpriteMem: ubyte[uword]^0xc400`.

- [x] **Step 1:** Write VICE integration test booting `--os-gui-kernel` with `osInit(useKernalIrq = false)` + `guiInitVideo()`, verifying `$01 == $35`, VIC Bank 3 registers, bitmap write visibility, and preemption ticks firing through `$FFFE`.
- [x] **Step 2:** Implement `vic_bank3.kt` and pass `GuiBootRunTest`.
- [x] **Step 3:** Commit `feat(gui): add no-KERNAL VIC Bank 3 hires initialization`.

---

## Phase 1 — Input Driver, Hardware Cursor & Event Queues

### Task 1.1: CIA1 Keyboard Matrix + 1351 Mouse / Joystick Driver
**Files:**
- Create: `stdlib/wolin/gui/input_driver.kt`
- Create: `stdlib/wolin/gui/cursor_sprites.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiInputCompileTest.kt`, `src/test/kotlin/pl/qus/wolin/it/GuiInputRunTest.kt`

**Interfaces:**
- `guiInputInit()`: loads 2-color arrow + hourglass + I-beam sprite shapes into `$C400–$C7FF`, enables sprites 0+1 (white fill + black outline), initializes cursor at `(160, 100)`.
- `guiInputTask(arg: uword)` (resident task, priority 6): wakes every tick (50 Hz), reads 1351 mouse (`$D419`/`$D41A` deltas + Port 1 buttons) with Port 2 joystick fallback, clamps `(cursorX: 0..319, cursorY: 0..199)`, updates VIC `$D000–$D003` + `$D010` immediately, scans CIA1 `$DC00/$DC01` matrix with debounce, Shift/Ctrl/C= modifiers, and key-repeat, and pushes raw input events to the Window Server ring buffer.

- [x] **Step 1:** Implement sprite data + `guiSetCursorPos(x, y)` / `guiSetCursorShape(shape)`.
- [x] **Step 2:** Implement CIA1 keyboard scanner (handling joystick/keyboard Port A/B sharing cleanly) and 1351/joystick pointer decoder.
- [x] **Step 3:** Verify cursor sprite coordinates and synthetic key/mouse state under VICE; commit `feat(gui): add 50 Hz CIA1 keyboard, 1351 mouse, and hardware cursor driver`.

### Task 1.2: Structured `GuiEvent` Ring Buffers & Blocking `sysGuiWaitEvent`
**Files:**
- Create: `stdlib/wolin/gui/events.kt`
- Create: `src/main/kotlin/pl/qus/wolin/ir/GuiSyscallRuntime.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt`
- Create: `stdlib/wolin/gui/syscalls.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiEventRunTest.kt` (new)

**Interfaces:**
- 8-byte `GuiEvent` (`type`, `winId`, `x: uword`, `y`, `mods`, `param: uword`) and `GuiEventType` enum.
- Per-process 8-entry event queues stored in `$0500–$06FF` (8 queues × 64 B), with `MOUSE_MOVE` tail coalescing and `WaitQueue` blocking + timeout.
- Fixed `.gui_syscalls` vectors starting at `$0930` (emitted only when `wolin.gui.server.__osGuiSyscallTable` is linked):
  - `$0930` `sysGuiCreateWindow`
  - `$0933` `sysGuiDestroyWindow`
  - `$0936` `sysGuiWaitEvent(timeout: uword^CPU.AX): bool` (writes 8-byte `GuiEvent` to `$02B6–$02BD` / copy helper)
  - `$0939` `sysGuiDraw(winId: ubyte^CPU.Y, bufLen: uword^CPU.AX): bool`
  - `$093C` `sysGuiSetMenu`
  - `$093F` `sysGuiMeasureText`
  - `$0942` `sysGuiExecFile`
  - `$0945` `sysGuiIoCall`

- [x] **Step 1:** Implement `events.kt` ring buffers with coalescing and `osBlockOnQueue` timeout wakeup.
- [x] **Step 2:** Implement `GuiSyscallRuntime.kt` and `stdlib/wolin/gui/syscalls.kt`.
- [x] **Step 3:** Write VICE test where a `.wproc` app blocks in `guiWaitEvent`, wakes on a posted event with zero busy-polling, and verifies timeout wakeup; commit `feat(gui): add structured GuiEvent queues and $0930 GUI syscall ABI`.

---

## Phase 2 — Resident Font, 2D Engine & REU Compositor

### Task 2.1: Resident 864-Byte Font & Pixel-Clipped Character Routines
**Files:**
- Create: `stdlib/wolin/gui/font_data.kt`
- Create: `stdlib/wolin/gui/font_render.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiFontRunTest.kt` (new)

**Interfaces:**
- `GUI_FONT_GLYPHS: ubyte[768]` (96 ASCII chars `0x20..0x7F` × 8 rows, MSB-aligned) and `GUI_FONT_WIDTHS: ubyte[96]`.
- `FontStyle` bitflags: `NORMAL = 0`, `MONO = 1`, `BOLD = 2`, `INVERT = 4`.
- `guiMeasureText(buf: ubyte[], len: ubyte, style: ubyte): uword`.
- `guiDrawGlyph(targetBitmap: uword, strideBytes: uword, x: uword, y: ubyte, ch: ubyte, style: ubyte, clipW: uword, clipH: ubyte): ubyte` (returns pixel advance) and `guiDrawText(...)`.

- [x] **Step 1:** Author crisp 864-byte proportional system font data (`0x20..0x7F`) with advance widths.
- [x] **Step 2:** Implement pixel-aligned, clipped glyph/string blitter supporting proportional, monospace, bold, and invert modes.
- [x] **Step 3:** Write VICE test rendering proportional + bold + inverted text onto VIC Bank 3 bitmap and verifying expected pixels and measured widths; commit `feat(gui): add 864-byte resident font and clipped character renderer`.

### Task 2.2: 2D Draw-Batch Interpreter & REU Backing-Store Compositor
**Files:**
- Create: `stdlib/wolin/gui/surface.kt`
- Create: `stdlib/wolin/gui/draw2d.kt`
- Create: `stdlib/wolin/gui/compositor.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiCompositorRunTest.kt` (new)

**Interfaces:**
- 16 window slots mapped to REU Banks `2..5` (`bank = 2 + (winId >> 2)`, `base = (winId & 3) << 14`): `+$0000` client bitmap (cell-row order), `+$2000` client color cells.
- `cellOwner: ubyte[1000]` + `dirtyCells: ubyte[125]` + `guiMarkDirtyRect(col, row, wCols, hRows)`.
- `guiExecDrawBatch(winId: ubyte, buf: ubyte[], len: uword)`: executes `OP_CLEAR`, `OP_SET_CELL_COLOR`, `OP_FILL_RECT`, `OP_DRAW_BOX`, `OP_DRAW_LINE`, `OP_DRAW_TEXT`, `OP_BLIT_BYTES` into the window's REU backing store (using a 1-cell-row working strip) and marks touched cells dirty.
- `guiCompositeDirty()`: groups contiguous dirty runs per row and issues direct REU `FETCH`es straight into `$E000` and `$C000` (and CPU fills for desktop pattern).

- [x] **Step 1:** Implement REU window surface allocation and cell-row read/write helpers.
- [x] **Step 2:** Implement `draw2d.kt` command-batch interpreter (`OP_CLEAR` through `OP_BLIT_BYTES`).
- [x] **Step 3:** Implement `compositor.kt` (`guiCellOwnerAt`, `guiDirtyCells`, direct REU span `FETCH` to VIC Bank 3).
- [x] **Step 4:** Write VICE test creating two overlapping colored windows, verifying zero attribute clash, z-order occlusion, and instant re-reveal on moving the front window without waking the back window; commit `feat(gui): add 2D draw-batch engine and zero-copy REU span compositor`.

---

## Phase 3 — Window Manager Chrome & Top Menu Bar

### Task 3.1: Window Chrome, Focus & Live 8×8 Dragging
**Files:**
- Create: `stdlib/wolin/gui/window_manager.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiWindowManagerRunTest.kt` (new)

**Interfaces:**
- Window table (`MAX_WINDOWS = 12`): `col`, `row`, `wCols`, `hRows`, `title[24]`, `ownerTask`, `flags`, `fgBg`, z-order array.
- Chrome renderer: row `0` of window = active/inactive title bar + `[×]` close button + centered/left title in resident font; 1 px outer window frame.
- Mouse routing inside Window Server task (priority 5):
  - Click inside unfocused window → raise to front, send `BLUR` to old active / `FOCUS` to new active, rebuild `cellOwner`, composite dirty cells.
  - Click on `[×]` → send `CLOSE` event to window owner.
  - Drag on title bar → snap `(col, row)` to 8×8 grid, rebuild `cellOwner`, re-composite dirty union at 50 Hz with zero app swaps.

- [x] **Step 1:** Implement window lifecycle (`guiCreateWindow`, `guiDestroyWindow`, auto-cleanup on `osTaskExit`).
- [x] **Step 2:** Implement title bar chrome, focus switching, and live cell-snapped dragging.
- [x] **Step 3:** Verify focus, close event delivery, and dragging in VICE; commit `feat(gui): add window manager chrome, focus, and live dragging`.

### Task 3.2: Top Menu Bar & Dropdown Menus
**Files:**
- Create: `stdlib/wolin/gui/menubar.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiMenuBarRunTest.kt` (new)

**Interfaces:**
- Row `0` (`y = 0..7`): always owned by Menu Bar (`OWNER_MENUBAR = 0xFD`).
- Leftmost system menu (e.g., `W` icon: Launch App, About, System Monitor), followed by active window’s registered menus (stored in `winSlot + $2400` in REU), right-aligned uptime/clock.
- Clicking a menu title opens an overlay dropdown (`OWNER_DROPDOWN = 0xFC`) rendered with resident font + hover invert; releasing on an item closes dropdown, marks covered cells dirty to restore underlying windows from REU, and posts `GuiEventType.MENU_ACTION` to the app.

- [x] **Step 1:** Implement menu registration format (`sysGuiSetMenu`) and top-bar layout/rendering.
- [x] **Step 2:** Implement dropdown overlay tracking, hover highlighting, dirty restoration on close, and `MENU_ACTION` delivery.
- [x] **Step 3:** Verify menu open/select/restore in VICE; commit `feat(gui): add top menu bar and server-driven dropdown menus`.

---

## Phase 4 — `c64-nokernal` Meatloaf I/O & No-KERNAL Process Loader

### Task 4.1: Selective `c64-nokernal` Rust IEC Bridge + Turbo Guard
**Files:**
- Create: `tools/c64-iec-bridge/` (minimal Rust staticlib crate pulling only needed IEC primitives from `c64-nokernal`)
- Create: `stdlib/wolin/gui/iec_io.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/GuiIecLoadRunTest.kt` (new)

**Interfaces:**
- Rust exports linked via `--rust-archive` + `--rust-map`: `iec_open`, `iec_read_byte`, `iec_write_byte`, `iec_close`, `iec_load_to_addr` (zero KERNAL ROM usage).
- Turbo guard wrapping every CIA2 `$DD00` bus call: saves `$D031`, drops to `MHZ_1 | ENABLED`, restores `$D031` via `defer`.
- Resident I/O Server task (priority 4) serializing IEC access across processes and exposing:
  - `osLoadGuiProcessFromIec(bank, path, prio, dev)` → validates `$6000` `"WP"` header and spawns `.wproc` without KERNAL.
  - `sysGuiExecFile(path)` and `sysGuiIoCall(...)` (file read/write, directory listing, Meatloaf HTTP streaming directly into an REU allocation handle).

- [x] **Step 1:** Build minimal `c64-iec-bridge` archive against `c64-nokernal` for `mos-c64-none` target and generate `--rust-map`.
- [x] **Step 2:** Implement `iec_io.kt` with turbo guard and no-KERNAL `.wproc` loader.
- [x] **Step 3:** Write VICE test booting a no-KERNAL `--os-gui-kernel` image and loading a `.wproc` binary from a `.d64` disk image on device 8; commit `feat(gui): add no-KERNAL c64-nokernal IEC driver and Meatloaf I/O service`.

---

## Phase 5 — `wolin.gui` Client Toolkit & First Desktop Apps

### Task 5.1: Client-Side Wolin Widget Library (`wolin.gui`)
**Files:**
- Create: `stdlib/wolin/gui/client/batch.kt`
- Create: `stdlib/wolin/gui/client/widget.kt`
- Create: `stdlib/wolin/gui/client/controls.kt` (`Label`, `Button`, `CheckBox`, `TextBox`, `ListView`, `Canvas`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`

**Interfaces:**
- `DrawBatch` fluent command builder writing to a 512 B buffer and flushing via `sysGuiDraw`.
- `trait Widget` (`draw(var b: DrawBatch^)`, `onEvent(ev: GuiEvent^): bool`) + container `WindowApp` helper that runs the blocking event loop and dispatches clicks/keys to child widgets.

- [x] **Step 1:** Implement `DrawBatch`, `Widget`, and core controls (`Label`, `Button`, `TextBox`, `ListView`, `Canvas`).
- [x] **Step 2:** Verify compact `.wproc` code size (< 6 KiB for a multi-widget app) in `GuiClientCompileTest`; commit `feat(gui): add client-side wolin.gui widget toolkit`.

### Task 5.2: Multi-App Graphical Desktop Demo (`examples/gui_os/`)
**Files:**
- Create: `examples/gui_os/desktop_kernel.kt`
- Create: `examples/gui_os/app_clock.kt`
- Create: `examples/gui_os/app_calc.kt`
- Create: `examples/gui_os/app_browser.kt` (Meatloaf directory / HTTP viewer)
- Create: `examples/gui_os/build.sh`
- Create: `examples/gui_os/README.md`

- [x] **Step 1:** Build resident `desktop_kernel.prg` booting into the hires desktop with top menu bar and app launcher.
- [x] **Step 2:** Build three standalone `--os-gui-proc` apps (`CLOCK`, `CALC`, `BROWSER`), pack into `disk.d64`, and verify concurrent windowed operation, menu actions, and dragging under VICE (and ready for Ultimate 64 + Meatloaf).
- [x] **Step 3:** Commit `feat(examples): add hires graphical OS desktop and demo .wproc apps`.
