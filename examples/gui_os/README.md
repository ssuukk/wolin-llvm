# Wolin Graphical OS (`examples/gui_os`)

Interactive multi-app desktop running on the no-KERNAL (`$01 = $35`) VIC Bank 3
320×200 hires graphical OS (`wolin.gui`), featuring an airy Classic Mac / GEOS
monochrome desktop, REU-backed UTF-8 `WFN1` system font + desktop icons in REU
Bank 0, declarative client widgets (`GuiWindow`, `DrawBatch`, `MenuBarBuilder`,
`Label`, `Button`, `CheckBox`, `TextBox`, `ListView`, `PathBar`, `ScrollBar`,
`StatusBar`, `Canvas`), and `c64-nokernal`-based IEC + JiffyDOS disk / Meatloaf
loading.

| Binary | Location | Role |
|---|---|---|
| `kernel.prg` | Resident `$0801–$5FFF` | Preemptive microkernel, 50 Hz 1351 mouse/joystick/CIA1 keyboard driver, hardware sprite cursor, `GuiEvent` queues, no-KERNAL IEC + JiffyDOS loader |
| `sysfont.bin` / `SYSFONT` | REU Bank 0 (`$8000`) | `WFN1` UTF-8 proportional font (ASCII + Latin-1 + Polish Extended-A + UI symbols) + 6 desktop icons (`24×16`) at `$9000` |
| `gui_server.prg` | REU Bank 5 (`$6000–$BFFF`) | Display Server, 32-glyph REU UTF-8 font cache, 2D draw-batch engine, zero-copy REU span compositor, 16px Classic Mac chrome + drop shadows, 16px Top Menu Bar with uptime clock, clickable desktop icons |
| `app_hello.prg` (`HELLO`) | Disk / REU Bank 6 | Showcase window with `Button`, `CheckBox`, and string interpolation |
| `app_clock.prg` (`CLOCK`) | Disk / REU Bank 7 | Live uptime clock with timeout-driven `Canvas` progress bar |
| `app_notes.prg` (`NOTES`) | Disk / REU Bank 8 | Quick notepad with live `TextBox` keyboard input, cursor keys, and Backspace |
| `app_calc.prg` (`CALC`) | Disk / REU Bank 9 | Classic Mac desk-accessory pocket calculator |
| `app_files.prg` (`FILES`) | Disk / REU Bank 10 | Primary `"Volumes"` IEC/Meatloaf directory browser opened on boot (interactive Path/URL bar, 48-entry scrollable list, quote-delimited long filenames, `NFO` skipping, `CD:`/`CD←`, IEC + REU app launcher) |
| `app_tasks.prg` (`TASKS`) | Disk / REU Bank 11 | Standalone Task Manager & REU memory monitor (launched from `Wolin -> Task Info` or the `Tasks` icon) |
| `app_web.prg` (`WEB`) | Disk / REU Bank 12 | Meatloaf `hq` HTML5 browser in native UTF-8 (clickable underlined links with lazy `hq[N]@href` lookup, relative URL resolution, Back history, instant Reader/Full/Links views, GET search forms) |
| `app_write.prg` (`WRITE`) | Disk / REU Bank 13 | Classic MacWrite-style word processor (proportional word wrap, Bold/Underline/Mono styles, Left/Center/Right paragraph alignment, selection/Cut/Copy/Paste, Find, and IEC/Meatloaf SEQ file Open & Save) |
| `boot.prg` (`BOOT`) | Disk `meatloaf/BOOT` | BASIC V2 / KERNAL `LOAD` bootstrap: loads `SYSFONT`, `GUI_SERVER`, and apps into REU Banks 0 and 5–11, loads `KERNEL`, and jumps to it |

## Character Encoding: UTF-8 Everywhere

Wolin GUI OS operates **strictly in UTF-8 end-to-end** — apps do **not** convert between PETSCII and ASCII/UTF-8:

- **Display & UI:** The `WFN1` system font (`SYSFONT` in REU Bank 0) and all `wolin.gui` text primitives render UTF-8 directly (`a"..."` / `u"..."` literals, never PETSCII).
- **Meatloaf I/O & HTTP:** On boot (`boot.kt`), Wolin OS probes Meatloaf (`X?`) and switches it into native UTF-8 mode (`UTF8:1`). In this mode Meatloaf passes filenames, paths, URLs, and full-mode HTTP query results (`j`, `hq`) directly as UTF-8 — so GUI apps (such as `FILES` and `WEB`) consume Meatloaf output verbatim with zero PETSCII conversion.

## Run standalone from one directory (Meatloaf / 1541 / BASIC V2)

`build.sh` writes `examples/gui_os/meatloaf/` with all files in one place:

```text
examples/gui_os/meatloaf/
  BOOT        BASIC-startable loader (LOAD + RUN)
  KERNEL      resident microkernel ($0801)
  SYSFONT     REU Bank 0 ($8000) UTF-8 WFN1 font + desktop icons
  GUI_SERVER  display server / window manager (REU Bank 5)
  HELLO       desktop app (REU Bank 6)
  CLOCK       desktop app (REU Bank 7)
  NOTES       desktop app (REU Bank 8)
  CALC        desktop app (REU Bank 9)
  FILES       "Volumes" browser (REU Bank 10)
  TASKS       Task Manager & REU monitor (REU Bank 11)
  WEB         Meatloaf `hq` HTML5 browser with clickable links (REU Bank 12)
  WRITE       MacWrite-style word processor with rich formatting & disk I/O (REU Bank 13)
```

Copy the contents of that directory to one directory on device 8 (Meatloaf SD
card or a 1541 disk), boot the C64 to BASIC and type:

```basic
load"BOOT",8
run
```

## Build & Run in VICE

```bash
sh examples/gui_os/build.sh

# Boot & load FILES from disk.d64 without KERNAL ROM:
x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu \
  -drive8type 1541 -drive8truedrive -8 examples/gui_os/disk.d64 \
  -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg

# Or instant REU-only boot (skip 1541 disk load wait):
x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu \
  -drive8type 0 -drive9type 0 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg
```

- **Mouse:** Press `Alt+M` in VICE to grab the 1351 mouse (Port 1), or use Joystick Port 2.
- **Try:**
  - Click rows in **Volumes** (`REU RAM`, `Apps`, `Drive 8`, `Tasks`) and click the selected row again (or press `Return`) to browse live IEC/Meatloaf directories on **Drive 8** (`$`, `CD:`, `CD←`), launch `.wproc` apps straight from disk/Meatloaf, or click the PathBar / press `F1` (`Go -> Enter Path`) to type any path or Meatloaf URL.
  - Single-click any desktop icon (`Hello`, `Notes`, `Calc`, `Clock`, `Files`, `Tasks`) to select it, or double-click to launch/focus it.
  - Drag windows by their 16px pinstriped Classic Mac title bars and watch the `+2px/+2px` black drop shadow and instant REU re-reveal.
  - Open **Wolin -> Task Info** (or double-click **Tasks**) to inspect running tasks and REU bank usage.
