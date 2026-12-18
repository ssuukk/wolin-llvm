# Wolin Graphical OS (`examples/gui_os`)

Interactive multi-app desktop running on the no-KERNAL (`$01 = $35`) VIC Bank 3
320×200 hires graphical OS (`wolin.gui`), built with the declarative Wolin client
widget toolkit (`GuiWindow`, `DrawBatch`, `MenuBarBuilder`, `Label`, `Button`,
`CheckBox`, `TextBox`, `Canvas`) and `c64-nokernal`-based IEC + JiffyDOS disk /
Meatloaf loader.

| Binary | Location | Role |
|---|---|---|
| `kernel.prg` | Resident `$0801–$5FFF` | Preemptive microkernel, 50 Hz 1351 mouse/joystick/CIA1 keyboard driver, hardware sprite cursor, `GuiEvent` queues, no-KERNAL IEC + JiffyDOS loader |
| `gui_server.prg` | REU Bank 5 (`$6000–$BFFF`) | Display Server, 864-byte proportional font, 2D draw-batch engine, zero-copy REU span compositor, Window Manager, Top Menu Bar |
| `app_hello.prg` (`HELLO`) | Disk / REU Bank 6 | `"Wolin OS"` window with Ultimate 64 REU/48MHz note, Wolin OS capabilities, `"File"` menu, `Button`, `CheckBox`, and `a"Clicks: $clicks"` interpolation |
| `app_clock.prg` (`CLOCK`) | Disk / REU Bank 7 | Live uptime clock with timeout-driven `Canvas` progress bar and `"Clock"` menu |
| `app_notes.prg` (`NOTES`) | Disk / REU Bank 8 | `"Notes"` window with `"Edit"` menu and live `TextBox` keyboard input, cursor keys (CRSR left/right) and Backspace |
| `app_calc.prg` (`CALC`) | Disk / REU Bank 9 | Interactive pocket calculator with multi-button grid and `"Calc"` menu |
| `boot.prg` (`BOOT`) | Disk `meatloaf/BOOT` | BASIC V2 / KERNAL `LOAD` bootstrap: loads `GUI_SERVER`, `HELLO`, `CLOCK`, `NOTES`, `CALC` into REU Banks 5–9, loads `KERNEL`, then jumps to it |

## Run standalone from one directory (Meatloaf / 1541 / Basic V2)

`build.sh` writes `examples/gui_os/meatloaf/` with all files in one place:

```text
examples/gui_os/meatloaf/
  BOOT        BASIC-startable loader (LOAD + RUN)
  KERNEL      resident microkernel ($0801)
  GUI_SERVER  display server / window manager (REU Bank 5)
  HELLO       desktop app (REU Bank 6)
  CLOCK       desktop app (REU Bank 7)
  NOTES       desktop app (REU Bank 8)
  CALC        desktop app (REU Bank 9)
```

Copy the contents of that directory to one directory on device 8 (Meatloaf SD
card or a 1541 disk), boot the C64 to BASIC and type:

```basic
load"BOOT",8
run
```

`BOOT` first checks for a REU of at least 1 MiB and prints
`ERROR: REU NOT DETECTED` / `ERROR: REU NEEDS 1MB` then stops if the check
fails. Otherwise it loads the six PRG files through KERNAL `LOAD` ($FFD5),
stashes the server and apps into the exact REU banks used by `gui_os.reu`,
copies `KERNEL` to `$0801` and jumps to its entry. No VICE `-reuimage`, D64
image, or Meatloaf-specific protocol is needed; standard IEC and JiffyDOS both
work.

## Build & Run in VICE

```bash
sh examples/gui_os/build.sh

# Boot & load all 4 .wproc apps straight from disk.d64 without KERNAL ROM:
x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu \
  -drive8type 1541 -drive8truedrive -8 examples/gui_os/disk.d64 \
  -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg

# Or instant REU-only boot (skip 1541 disk load wait):
x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu \
  -drive8type 0 -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg
```

- **Speed tuning in VICE:** Use `-speed 400` (4×) or `-speed 800` (8×) (or right-click the bottom-right FPS indicator -> *Custom speed* in the GTK UI) for snappy responsiveness without unbounded warp mode. Note that `-speed` scales CIA timers proportionally too, whereas real Ultimate 64 48 MHz turbo keeps CIA timers at real-time 50 Hz.
- **Mouse:** Press `Alt+M` in VICE to grab the 1351 mouse (Port 1), or use Joystick Port 2.
- **Try:**
  - Drag any of the 4 windows (`Wolin OS`, `Clock`, `Notes`, `Calc`) by its title bar — watch zero color clash and instant REU re-reveal.
  - Click between windows — watch the Top Menu Bar switch automatically (`File` / `Clock` / `Edit` / `Calc`).
  - Click `"W"` or any app menu on Row 0 to open dropdown menus. `"W"` -> `"Task Info"` opens the built-in Task Manager / REU memory popup (task states & priorities, window count, REU banks used/free) and refreshes it every 3 seconds; close it via its `[×]` gadget or `"W"` -> `"Close Win"`.
  - `"W"` -> `"Launcher"` opens the demo launcher: selecting `Hello`, `Clock`, `Notes`, or `Calculator` raises the running demo window, or relaunches it from its REU bank (Banks 6–9) if it was closed.
  - Click `"Click Me"` / `"Beep"` in `Wolin OS`, watch `Clock` tick every second, type in `Notes` (use CRSR left/right to move the cursor and edit in the middle), and compute sums in `Calc`.
  - Click `[×]` on any title bar to close a window.
