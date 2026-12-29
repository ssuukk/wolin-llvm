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
| `kernel.prg` | Resident `$0801–$5CFF` | Preemptive microkernel, 50 Hz CIA1 keyboard scanner + REU `WKM1` UTF-8 decoder, `$5D00–$5FFF` resident `WMD1` mouse driver slot, hardware sprite cursor, `GuiEvent` queues, no-KERNAL IEC + JiffyDOS loader |
| `sysfont.bin` / `SYSFONT` | REU Bank 0 (`$8000`) | `WFN1` UTF-8 proportional font (ASCII + Latin-1 + Polish Extended-A + Greek + Cyrillic + UI symbols) + 9 desktop/launcher icons (`24×16`) at `$9800` |
| `keymap_*.prg` (`KEYMAP_US/PL/DE`) | REU Bank 0 (`$9A00`, 528 B) | Pluggable `WKM1` UTF-8 keyboard layouts (4 planes × 64 × UTF-16LE BMP: Normal, Shift, `C=`, `C=+Shift`), hot-swappable via `sysGuiInputCtrl` |
| `drv_*.prg` (`M1351`, `MJOY2`, `MAMIGA`) | Slot `$5D00–$5FFF` (REU Bank 0 `$9D00`, ≤768 B) | Pluggable GEOS-style `WMD1` resident mouse/pointer drivers built with `--os-gui-drv` (1351+Joy2, Port 2 Joy, Amiga/ST quadrature) |
| `guikit.wlib` (`GUIKIT`) | REU Bank 6 Slot 0 (`$0000`, ≤8 KiB) | Demand-paged shared library (`--os-gui-lib 0`): `DrawBatch`, `GuiWindow`, `MenuBarBuilder`, `fmt.kt`, and `StrBuf` |
| `ieclib.wlib` (`IECLIB`) | REU Bank 6 Slot 1 (`$2000`, ≤8 KiB) | Demand-paged shared library (`--os-gui-lib 1`): `iec_client.kt` and `web_url.kt` |
| `cliplib.wlib` (`CLIPLIB`) | REU Bank 6 Slot 2 (`$4000`, ≤8 KiB) | Demand-paged shared library (`--os-gui-lib 2`): OS REU clipboard and UTF-8 line editing (`clipboard.kt`) |
| `declib.wlib` (`DECLIB`) | REU Bank 6 Slot 3 (`$6000`, ≤8 KiB) | Demand-paged shared library (`--os-gui-lib 3`): integer-only 7-significant-digit decimal floating-point math (`stdlib/wolin/fixdec.kt`) |
| `gui_server.prg` | REU Bank 5 (`$6000–$BFFF` + `$C000+` overlays) | Display Server, 32-glyph REU UTF-8 font cache, zero-copy REU span compositor, 16px Classic Mac chrome + drop shadows, plus `.ovl0`–`.ovl3` REU code overlays for 2D draw-batch engine, 16px Top Menu Bar, desktop icons, and cell blit |
| `app_hello.prg` (`HELLO`) | Disk / REU Bank 15 | Welcome & OS info window opened on boot, with multilingual UTF-8 greetings, U64 48 MHz turbo info, and window switcher tips |
| `app_clock.prg` (`CLOCK`) | Disk | Live uptime clock with timeout-driven `Canvas` progress bar |
| `app_notes.prg` (`NOTES`) | Disk | Quick notepad with live `TextBox` keyboard input, cursor keys, and Backspace |
| `app_sheet.prg` (`SHEET`) | Disk / REU Bank 7 | REU-backed 26×100 (`A`–`Z` × `1`–`100`) spreadsheet (`reu_buf.kt` 20,800 B cell table + payload pool, `declib.wlib` integer-only 7-digit decimal math, `.ovl0`–`.ovl5` overlays, formulas/ranges `SUM`/`AVG`/`MIN`/`MAX`/`COUNT`, OS clipboard, RFC4180 CSV Open/Save via `PICKER`) |
| `app_calc.prg` (`CALC`) | Disk | Classic Mac desk-accessory pocket calculator (static 24 KiB image; soft-float runtime exceeds the `--wlib` limit) |
| `app_files.prg` (`FILES`) | Disk / REU Bank 10 | `"Volumes"` IEC/Meatloaf directory browser (interactive Path/URL bar, `reu_buf.kt`-backed 240-entry scrollable list with 55-byte filenames, `NFO` skipping, `CD:`/`CD←`, IEC + REU app launcher) |
| `app_launcher.prg` (`LAUNCHER`) | Disk / REU Bank 9 | Icon-grid application launcher (launched from `Wolin -> Launcher` or `STARTUP`): 3-column 24x16 icon tiles from the shared `GUI_APPS` catalogue fetched from REU Bank 0, keyboard/mouse selection, double-click/Enter launch via IEC EXEC or REU bank, also listed under Files `/Apps` |
| `app_tasks.prg` (`TASKS`) | Disk / REU Bank 11 | Standalone Task Manager & REU memory monitor (launched from the `Tasks` desktop icon or Launcher) |
| `app_web.prg` (`WEB`) | Disk / REU Bank 12 | Meatloaf `hq` HTML5 browser in native UTF-8 (`reu_buf.kt`-backed 16 KiB page buffer + 16-entry Back history + 250-line index, `.reu_rodata` menu blob + `.ovl0`–`.ovl3` overlays, 128 clickable underlined links with lazy `hq[N]@href` lookup, relative URL resolution, instant Reader/Full/Links views, GET search forms) |
| `app_write.prg` (`WRITE`) | Disk / REU Bank 13 | Classic MacWrite-style word processor (`reu_buf.kt`-backed 10 KiB text + 10 KiB attributes + 2 KiB clipboard + 200-line REU index, `.reu_rodata` menu blob + `.ovl0`–`.ovl2` overlays, full UTF-8 typing/editing, proportional word wrap, Bold/Underline/Mono styles, Left/Center/Right paragraph alignment, selection/Cut/Copy/Paste, Find, and IEC/Meatloaf SEQ file Open & Save via the standalone `PICKER` app) |
| `app_picker.prg` (`PICKER`) | Disk (own REU bank) | Standalone modal IEC/Meatloaf file picker: receives Open/Save requests through Bank 0 `$7E00/$7E40`, full 240-entry `iec_dir.kt` list in its own 64 KiB REU bank, device 8..30 selection, Manual Path/URL bar, shared `ScrollBar`, directory navigation/UTF-8 names, publishes the chosen filename and exits; loaded from the boot device like other on-demand apps |
| `app_prefs.prg` (`PREFS`) | Disk / REU Bank 14 | Input Preferences app: shows active `WKM1` keyboard layout and `WMD1` mouse driver, hot-swaps layouts (`US`, `PL`, `DE`) and drivers (`1351`, `JOY2`, `AMIGA`) at runtime, plus a live UTF-8 test `TextBox` |
| `app_timeprefs.prg` (`TIMEPREFS`) | Disk | Time Preferences applet: edit the shared OS wall clock (`YYYY-MM-DD HH:MM:SS`), set Meatloaf's time zone (`T-WZ:<IANA-or-POSIX>`), read the current Meatloaf time zone (`T-RZ`), and sync the OS clock from Meatloaf `T-RI` |
| `app_wifiprefs.prg` (`WIFIPREFS`) | Disk | WiFi Preferences applet: talks to Meatloaf's native `WIFI` command on Device `#30` ch 15 (`WIFI`, `WIFI:SCAN`, `WIFI:LIST`, `WIFI:CONNECT`, `WIFI:DISCONNECT`, `WIFI:ENABLE`/`DISABLE`, `WIFI:FORGET`) with live status/IP/RSSI, scrollable scan/saved list, and 32/63-char SSID/passphrase editing with clipboard support |
| `app_devscan.prg` (`DEVSCAN`) | Disk (headless) | Fire-and-forget IEC bus scanner: probes devices `8..30` via `iecScanDevices()` in `IECLIB` (`TALK` + `SECOND $6F` turnaround + `UNTALK`), caches the 32-bit presence bitmask in resident `$02ED–$02F1`, and exits |
| `app_timesync.prg` (`TIMESYNC`) | Disk (headless) | Fire-and-forget clock sync: probes Meatloaf `X?`, runs `T-RI`, writes the shared OS wall clock/date, exits and frees its REU bank |
| `app_bootrun.prg` (`START`) | Disk (headless) | Boot-time script runner: reads `STARTUP` from the boot path, executes one filename or URL per line via IEC EXEC, then exits; falls back to `HELLO` when the script is missing/empty |
| `STARTUP` | Disk (SEQ) | Startup command script loaded by `START`. Blank lines and `#`/`;` comments are ignored; each remaining line is a boot-path-relative filename or a URL (`scheme://...`) |
| `boot.prg` (`BOOT`) | Disk `meatloaf/BOOT` | BASIC V2 / KERNAL `LOAD` bootstrap: loads `SYSFONT`, `KEYMAP_US`, `M1351`, `GUIKIT`, `IECLIB`, `CLIPLIB`, `DECLIB`, `GUI_SERVER`, and `KERNEL`, then jumps to `$0980` |

## REU Bank 0 layout

Bank 0 is OS-owned and single-use per range. Keep these ranges disjoint; in
particular the boot path scratch must stay below the font at `$8000`:

```text
$0100-$20FF  reu_heap BAM (32 pages)
$7E00-$7E3F  file picker request block (64 B; file_pick.kt)
$7E40-$7E7F  file picker result block (64 B; file_pick.kt)
$7F80-$7FDF  boot path scratch (96 B; BOOT writes PWD URL/dir here,
             guiIecOpBootPath / sysGuiIec BOOT_PATH reads it)
$8000-$99AF  SYSFONT payload: WFN1 font + 9 icons at $9800-$99AF
$9A00-$9C0F  KEYMAP_* WKM1 keyboard map (528 B)
$9D00-$9FFF  M1351/MJOY2/MAMIGA WMD1 mouse driver slot (<=768 B)
$A000-$A00F  OS clipboard header (16 B; clipboard.kt)
$A010-$B00F  OS clipboard UTF-8 payload (4,096 B; clipboard.kt)
```

`ReuBank0LayoutTest` checks the actual asset files, `boot.kt`, `iec_io.kt`, and
`build.sh` against this map. `ReuBank0BootPathRunTest` loads real `SYSFONT`,
`KEYMAP_US`, and `M1351` into Bank 0 and verifies the boot URL is not
overwritten. Update both the map and the tests when changing Bank 0 assets.

## REU Shared Libraries (`.wlib` / `WL1`, Bank 6)

Stateless, reentrant toolkit libraries are compiled once with `--os-gui-lib <slot>`
into 8 KiB `WL1` binaries linked at fixed VMA `$A000–$BFFF` and stored in REU
Bank 6 (8 × 8 KiB slots at `$0000, $2000, …, $E000`):

- **Slot 0 (`GUIKIT`, `$0000`)**: `batch.kt` + `fmt.kt` + `strbuf.kt`
- **Slot 1 (`IECLIB`, `$2000`)**: `iec_client.kt` + `web_url.kt` (~6.1 KiB)
- **Slot 2 (`CLIPLIB`, `$4000`)**: `clipboard.kt` (~5.4 KiB)
- **Slot 3 (`DECLIB`, `$6000`)**: `stdlib/wolin/fixdec.kt` (~7.9 KiB, integer-only 7-digit decimal math)

Apps built with `--os-gui-proc --wlib <file.exports>` keep their resident RAM
within `$6000–$9FFF` (with overlays at `$9000–$9FFF` when used) and replace
imported functions/methods with 6-byte zero-spill trampolines (`jsr $0966; .byte slot; .word vecAddr`).
The kernel's page-2 control block (`$0260–$027D`) caches the active slot, maps
it on demand via REU DMA (~3–6 ms on miss, ~24 cycles on hit), and automatically
restores a task's active `.wlib` slot after preemption—even when preempted by a
full 24 KiB non-`--wlib` app (`CALC`, `WRITE`) or `GUI_SERVER`.

`CALC` remains non-`--wlib`: its resident image measured `__noinit_end=$ADFD`
(`$DFD` over the `$A000` wlib limit) because IEEE-754 soft-float and `udword`
division helpers alone are ~12.3 KiB; an overlay split would require
`<= $9000` and still cannot fit that runtime. A fixed-point replacement is
proposed in [2026-12-29-calc-fixed-point-design.md](../../docs/superpowers/specs/2026-12-29-calc-fixed-point-design.md).

## Large Buffers & Code Overlays in `.wproc` Apps (`reu_buf.kt`, `overlay.kt`)

Every GUI `.wproc` owns a full 64 KiB REU bank (`+$6000–$BFFF` is the swapped
24 KiB window; `+$0200–$5FFF` and `+$C000–$FF7F` provide **~39.4 KiB** of free,
private, auto-reclaimed REU RAM per app):

- **Runtime data (`stdlib/wolin/gui/client/reu_buf.kt`):** Linked into every app
  so large buffers (documents, web pages, histories, wrapped-line tables,
  clipboards) use `ReuByteBuf` / `ReuSlotTable` rather than consuming `.bss`
  inside the 24 KiB C64 window.
- **Static `.reu_rodata` & `.ovl0`–`.ovl7` code overlays (`stdlib/wolin/gui/client/overlay.kt`):**
  Large binaries (`gui_server`, `app_web`, `app_write`) place read-only tables
  in `@section(".reu_rodata")` and cold code modules in `@section(".ovl0")`–`@section(".ovl7")`
  (loaded into `procBank:$C000+` and paged on demand into `$B000–$BFFF` via
  `procOvlEnter`/`procOvlLeave`). `reu_buf.kt` automatically reserves
  `$C000..$C000+reuExtSize` so runtime allocations never overlap static tables
  or overlays. Shared source files can be placed in an overlay per app with
  `--file-section <file>=<section>`. Write no longer links the file requester:
  the standalone `PICKER` app owns the 240-entry `iec_dir.kt` table and the
  `file_req` UI overlays, while Write only uses `.ovl0`–`.ovl2`. See
  [Multitasking OS Reference](../../reference/Multitasking%20OS.md).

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
  KEYMAP_US   REU Bank 0 ($9A00) US WKM1 UTF-8 keyboard layout (plus KEYMAP_PL, KEYMAP_DE)
  M1351       Slot $5D00 (REU $9D00) 1351+Joy2 WMD1 mouse driver (plus MJOY2, MAMIGA)
  GUIKIT      REU Bank 6 Slot 0 ($0000) shared DrawBatch/fmt .wlib
  IECLIB      REU Bank 6 Slot 1 ($2000) shared IEC/URL .wlib
  CLIPLIB     REU Bank 6 Slot 2 ($4000) shared clipboard/line-edit .wlib
  DECLIB      REU Bank 6 Slot 3 ($6000) shared fixed-point decimal math .wlib
  GUI_SERVER  display server / window manager (REU Bank 5)
  START       headless startup script runner (reads STARTUP)
  STARTUP     startup command script (DEVSCAN, TIMESYNC, HELLO, LAUNCHER)
  DEVSCAN     headless IEC device scanner (populates $02ED-$02F1 mask)
  TIMESYNC    headless Meatloaf wall-clock sync utility
  HELLO       desktop app (REU Bank 15)
  LAUNCHER    icon-grid application launcher (REU Bank 9)
  CLOCK       desktop app on-demand from disk
  NOTES       desktop app on-demand from disk
  CALC        desktop app on-demand from disk
  FILES       "Volumes" browser (REU Bank 10)
  LAUNCHER    icon-grid application launcher (REU Bank 9)
  TASKS       Task Manager & REU monitor (REU Bank 11)
  WEB         Meatloaf `hq` HTML5 browser with clickable links (REU Bank 12)
  WRITE       MacWrite-style word processor with UTF-8 editing & disk I/O (REU Bank 13)
  SHEET       REU-backed 26x100 spreadsheet with fixed-point formulas & CSV I/O (REU Bank 7)
  PICKER      Standalone file picker launched by Write/Sheet (own REU bank)
  PREFS       Input Prefs app (hot-swap UTF-8 keymaps & mouse drivers, REU Bank 14)
  TIMEPREFS   Time Prefs app (set OS clock/time zone, sync from Meatloaf)
  WIFIPREFS   WiFi Prefs app (Meatloaf Device #30 WIFI scan/connect/saved/radio)
```

Copy the contents of that directory to one directory on device 8 (Meatloaf SD
card or a 1541 disk), boot the C64 to BASIC and type:

```basic
load"BOOT",8
run
```

 ## Startup script and wall clock

On IEC boot the kernel launches the headless `START` app instead of `HELLO`.
`START` reads the SEQ file `STARTUP` from the boot path over channel 2 and runs
one command per line:

```text
 # Wolin OS startup commands
 DEVSCAN
 TIMESYNC
 HELLO
 LAUNCHER
 ```

Each non-comment line is a filename (loaded relative to the boot path) or a
URL with a scheme (`scheme://...`), spawned using IEC EXEC. Lines starting with
`#` or `;` and blank lines are ignored; a missing or empty `STARTUP` falls back
to launching `HELLO` (then REU Bank 15). `TIMESYNC` is a headless utility: it has no
window and exits immediately after syncing, releasing its task slot and REU
bank. It requires a Meatloaf drive (`X?` replies `09,...`) and uses `T-RI`
local ISO time. The shared wall clock/date lives in resident page-2 RAM
(`$02E4-$02EC`); the display server advances it once per second. The menu
bar always shows wall time `HH:MM` (`00:00` until synced), and the `CLOCK`
app shows `YYYY-MM-DD` and `HH:MM:SS` from the synced clock.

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
  - Open **Wolin -> Launcher** to browse all apps, or double-click **Tasks** to inspect running tasks and REU bank usage.
