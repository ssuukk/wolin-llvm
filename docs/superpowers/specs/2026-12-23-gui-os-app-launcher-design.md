# GUI OS Application Launcher Design

Date: 2026-12-23

## Goal

Add a graphical application launcher window with a 3x3 icon grid. Icons use
the existing 24x16 line-art desktop icon artwork in REU Bank 0; double-click
or Enter launches the selected app, reusing the same REU/disk launch path as
Files.

## Constraints

- Existing desktop icon bitmaps live in REU Bank 0 at `$9800`, 48 bytes per
  24x16 (3x2 cell) icon. Icons 0..6 exist (Volumes, Hello, Notes, Calc, Clock,
  Tasks, Web); add Write (7) and Prefs (8).
- Server already supports `GuiDrawOp.BLIT_CELLS` with raw 3x2 cell icon bytes;
  add the missing `DrawBatch.blitCellsAt(...)` client method.
- Launcher is a normal `--os-gui-proc` app; no kernel changes.
- Launcher is accessible from Files `/Apps` list; pack in REU bank 9 for instant
  launch, with IEC disk fallback.
- Shared `StatusBar` widget used for footer/hints.

## Alternatives

1. **Draw hand-coded line icons with DrawBatch lines** — no bitmap op needed,
   but can't reuse the existing cool icons and bloats draw batches. Rejected.
2. **Add pixel-blit opcode** — server already has `BLIT_CELLS`; only need
   client batch helper. Selected.
3. **Desktop icon only** — desktop system-app slot API supports only 3 core
   apps; a launcher window reachable from Files `/Apps` is cleaner.

## Design

- `DrawBatch.blitCellsAt(col, row, wCols, hRows, bufAddr, startOff)` emits
  `GuiDrawOp.BLIT_CELLS` and copies raw cell bytes from an app memory address.
- `tools/gen_sysfont.py` adds two 24x16 icons: Write (index 7, paper+pencil)
  and Prefs (index 8, gear). Total 9 icons = 432 B ending at `$99B0`, before
  keymap at `$9A00`.
- `examples/gui_os/app_launcher.kt`:
  - Window `Launcher`, col 6, row 4, 26x16 cols/rows (client 208x112 px).
  - 3x3 tile grid: 64x32 px tiles at client x=8+col*64, y=8+row*32; icons
    blitted at cell col `3+col*8`, row `1+row*4`; labels centered beneath.
  - App table: Files(REU 10), Hello(15), Clock(0), Notes(0), Calc(0),
    Web(12), Write(13), Prefs(14), Tasks(11). Targets are 5-char names
    packed as one byte table.
  - Icons fetched once from REU Bank 0 into local `.bss` cache via `swapIn`;
    labels measured once via `sysGuiMeasureText`.
  - Mouse: select on click, launch on double-click within
    `GUI_DBLCLICK_TICKS`; keyboard: arrows move selection, Enter launches.
  - Launch: try `sysExecReu(bank,2)` when bank != 0, else
    `guiIecOpExec(bootDevice, 2, bootPath + target5)` under batch lock.
  - Footer `StatusBar` (maxChars 32) shows hint/selection/launch status.
- Files `/Apps` gains row 10 `Launcher` -> `launchBootApp(a"LAUNCHER", 9)`.
- Build/deploy names: `app_launcher.prg` -> `LAUNCHER`; packed in REU Bank 9;
  written to D64/D81/deploy.

## Non-goals

- No desktop icon for Launcher.
- No custom icon metadata/theme system.
- No focus-existing-window behavior; launching spawns as Files currently does.
