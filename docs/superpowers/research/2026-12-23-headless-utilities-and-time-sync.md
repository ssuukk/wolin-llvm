 # Headless Wolin OS utilities and Meatloaf clock sync

 Date: 2026-12-23

 > Implementation update: the resident kernel has only 14 bytes free, so the
 > shipped design keeps the shared clock in unused page-2 scratch (`$02E4`)
 > advanced by the display server instead of adding kernel syscalls. See
 > `docs/superpowers/specs/2026-12-23-headless-timesync-startup-design.md`.

Question: how do we build fire-and-forget, no-window utilities for the Wolin
GUI OS — commands that run once, exit, and release their memory — and how
would a `TIMESYNC`-style utility synchronize the OS clock/date from Meatloaf?

## Findings

1. **A headless utility already fits the existing `.wproc` process model.**
   No special profile or flag is needed. A `.wproc` is started by the loader
   and only talks to the display server if it calls GUI window APIs. A utility
   that never creates a `GuiWindow` is headless and exits normally.
2. **Launch path is FILES → IEC EXEC → REU bank → task.** FILES launches any
   PRG entry through `iecExecEntry(..., 2)` (`examples/gui_os/app_files.kt:758`,
   `stdlib/wolin/gui/client/iec_dir.kt:617`). EXEC calls
   `osLoadGuiProcessFromIec` (`stdlib/wolin/gui/iec_io.kt:200`), which allocates
   a process REU bank, streams the PRG into it, and spawns the task.
3. **Exit frees memory automatically.** A process calls `sysExit()` (or returns
   from its entry path); `osTaskExit()` marks the TCB free and calls
   `osProcReleaseTask(bank)` (`stdlib/wolin/os/kernel.kt:729`,
   `stdlib/wolin/os/kernel.kt:741`). When the last thread on the bank exits,
   the bank slot is cleared and becomes available to the next
   `osAllocProcBank()` (`stdlib/wolin/os/kernel.kt:906`). No heap or GUI
   surfaces are allocated if the utility avoids them.
4. **There is no OS wall clock/date yet.** The only time source in the GUI OS
   is the 16-bit 50 Hz `osTicks()` counter (`stdlib/wolin/os/kernel.kt:761`,
   tick latch at `stdlib/wolin/os/kernel.kt:26`). The menu bar keeps its own
   uptime `MM:SS` counters (`stdlib/wolin/gui/menubar.kt:71`,
   `stdlib/wolin/gui/menubar.kt:102`) and `app_clock` keeps its own uptime
   counters (`examples/gui_os/app_clock.kt:17`, `examples/gui_os/app_clock.kt:51`).
   Nothing stores wall-clock date/time.
5. **Meatloaf can supply the date/time, but it is a drive clock, not a Wolin
   OS clock.** `T-RI` returns local ISO-8601 time; the utility must copy those
   bytes into shared OS state, which requires a small resident API.

## Headless utility mechanics

A minimal `.wproc` only needs the OS and GUI syscall declarations. This
skeleton was compiled successfully with:

```sh
java -cp "$CP" pl.qus.wolin.driver.MainKt --os-gui-proc \
  -o /tmp/headless_sync_test.prg \
  stdlib/wolin/os/syscalls.kt \
  stdlib/wolin/gui/syscalls.kt \
  /tmp/headless_sync_test.kt
```

It produced a 163-byte `.wproc` with no GUI toolkit and no `GuiWindow`.

Typical shape:

```kotlin
package demo.timesync

import wolin.os.*
import wolin.gui.*

fun main() {
    // Do one IEC transaction / parse result / write shared clock state.
    sysExit()
    while (true) {}
}
```

Important properties:

- **No window required.** The `.wproc` header's "GUI process" flag means the
  24 KiB `$6000-$BFFF` swapped window (`stdlib/link/c64-gui-proc.ld`), not a UI
  window. The loader and show/hide machinery are separate from display-server
  windows.
- **Explicit exit is the house style.** Every existing app ends with
  `sysExit()` followed by an infinite loop (`examples/gui_os/app_clock.kt:59`,
  `examples/gui_os/app_files.kt:993`). `osSpawn` also seeds the task return
  address with `osTaskExit - 1` (`stdlib/wolin/os/kernel.kt:612`), so a task
  that returns is handled, but `sysExit()` is the explicit, consistent path.
- **Cost while running:** one task slot (max 16, `stdlib/wolin/os/kernel.kt:17`)
  and one process REU bank. FILES reports `No free REU bank/task` when either
  is exhausted (`examples/gui_os/app_files.kt:777`).
- **No arguments.** The loader calls `osSpawn(entryAddr, 0, prio)`
  (`stdlib/wolin/os/loader.kt:132`), and EXEC carries only device, priority,
  and filename (`stdlib/wolin/gui/syscalls.kt:212`,
  `stdlib/wolin/gui/syscalls.kt:235`). A utility is parameterless unless you
  use a compile-time constant, a config file, or extend the loader/EXEC ABI.
- **Where to show it:** any valid `.wproc` PRG on an IEC directory is visible
  and runnable from FILES. The virtual `Apps` list is hardcoded
  (`examples/gui_os/app_files.kt:307`, `examples/gui_os/app_files.kt:704`-`718`); add a row there only if you want
  the utility in that pseudo-folder.
- **Auto-run at boot:** the kernel currently launches only `HELLO` from
  `bootAppsTask` after `guiIecInit()` (`examples/gui_os/kernel.kt:18`-`31`).
  Launch `TIMESYNC` there (or from a desktop startup hook) for one-shot boot
  sync. A one-shot utility cannot correct drift later; periodic sync needs a
  resident timer/task or manual re-run.

## Reading time from Meatloaf

Verified against Meatloaf source at commit
`c40d435aa8eeb1e976b99f06328dca7944b940c4`:

- `T-RI` (ISO) is built by `TimeConverter::toIsoTime` as
  `"%04d-%02d-%02dT%02d:%02d:%02d %s\r"`, e.g.
  `2026-07-18T14:30:00 SAT\r`
  (`lib/utils/time_converter.cpp:79`-`93` in Meatloaf). The day-name suffix is
  optional to parse; fixed offsets `0..18` hold the date/time.
- `T-RA` (ASCII) is `"%s %02d/%02d/%02d %02d:%02d:%02d %s\r"` with a 2-digit
  year and 12-hour AM/PM (`lib/utils/time_converter.cpp:23`-`32`). Prefer
  `T-RI` for machine parsing.
- The command dispatch is `T-R` → `cmdReadTime` (`lib/device/iec/drive/dos/sd2iec_dos.cpp:120`-`124`,
  `lib/device/iec/drive/dos/sd2iec_dos.cpp:333`-`363`). The formatted bytes are
  placed in the drive status buffer via `dosSetStatusData`
  (`lib/device/iec/drive/dos/sd2iec_dos.cpp:363`,
  `lib/device/iec/drive.cpp:2956`). Reading channel 15 returns those raw bytes
  and resets the status code (`lib/device/iec/drive.cpp:2628`-`2649`).
- The time comes from `localtime(&tt)` on the ESP32 (`sd2iec_dos.cpp:336`-`337`),
  so it is in Meatloaf's configured timezone. `T-RZ` returns the POSIX `TZ`
  value from the environment (`sd2iec_dos.cpp:349`-`357`), and `T-WZ:<IANA>`
  sets/persists the timezone (`sd2iec_dos.cpp:367`-`385`).
- Current Meatloaf source also implements `T-WA`/`T-WI`/`T-WD`/`T-WB` using
  `settimeofday` (`sd2iec_dos.cpp:420`-`462`). The bundled `meatloaf-dos` skill
  snapshot says write-time is not implemented; check the installed firmware
  before depending on it. For OS sync we only need reads.
- `T-W*` does not persist across an ESP32 reboot (`sd2iec_dos.cpp:420`-`421`);
  Meatloaf's clock normally comes from NTP on the ESP32.

### IEC access from a no-KERNAL GUI app

Use the `sysGuiIec` wrappers (`stdlib/wolin/gui/syscalls.kt:203`-`245`) and
always bracket access to the shared staging buffer `guiSysBatchBuf` with
`sysGuiBatchLock()` / `sysGuiBatchUnlock()` (`stdlib/wolin/gui/syscalls.kt:199`).
The existing no-KERNAL command pattern is in `app_web.kt:692`-`728` and
`iec_dir.kt:494`-`530`:

1. Write command bytes to `guiSysBatchBuf`, call `guiIecOpWrite(dev, 15, len)`
   under the batch lock.
2. Call `guiIecOpRead(dev, 15, max)` under the batch lock and copy bytes to a
   private buffer before unlocking.
3. `guiIecOpWrite` returns `IecStatus`; `guiIecOpRead` returns
   `lo = bytes read`, `hi = (IecStatus << 4) | eofBit`
   (`stdlib/wolin/gui/syscalls.kt:207`-`213`).

Probe with `X?` first and require a reply starting `09` before treating the
device as Meatloaf/SD2IEC-class (`stdlib/wolin/gui/client/iec_dir.kt:494`-`510`).
Do **not** send `UTF8:1` to a real 1541: it treats `UT...` as `U4` and can
crash the drive (`iec_dir.kt:495`-`497`). `T-RI` output is ASCII, so UTF-8 mode
is not required for this utility. Use the boot device from `guiBootDevice`
 (`$02D8`, `stdlib/wolin/gui/syscalls.kt:108`) with an 8..30 fallback.

Parsing `T-RI` can be fixed-offset, no `INPUT#`/colon issue:

```kotlin
// lineBuf contains "YYYY-MM-DDTHH:MM:SS DDD\r"
private fun parse2(off: ubyte): ubyte {
    return ((lineBuf[off] - a'0') * 10) + (lineBuf[off + 1] - a'0')
}

val year: uword = parse2(0).toUword() * 100 + parse2(2).toUword()
val month: ubyte = parse2(5)
val day: ubyte = parse2(8)
val hour: ubyte = parse2(11)
val minute: ubyte = parse2(14)
val second: ubyte = parse2(17)
```

Validate length ≥ 19, separators at positions 4, 7, 10, 13, 16, and
`month 1..12`, `day 1..31`, `hour < 24`, `minute < 60`, `second < 61`. If the
drive returns a normal DOS error string (`31,...`), these digit checks reject
it. A real Meatloaf read consumes the status buffer; treat a failed parse as
"no sync", not as a status code.

## Updating Wolin OS clock/date

There is currently no OS clock/date object to write to. A useful `TIMESYNC`
utility therefore needs one small OS addition. Recommended shape:

- **Resident storage:** keep wall-clock fields in resident kernel `.bss`
  (shared and never task-swapped), not in a `.wproc` window and not in a
  per-app variable. Process `.bss`/`$6000-$BFFF` are bank-swapped per process.
- **Access through a new GUI syscall:** GUI syscall entries are a contiguous
  3-byte jump table from `$0930`; the last declared entry is `$0963`
  (`stdlib/wolin/gui/syscalls.kt:256`, emitted by
  `src/main/kotlin/pl/qus/wolin/ir/GuiSyscallRuntime.kt`). The next free vector
  is `$0966`. Add `clockGet`/`clockSet` entries there, backed by helpers in
  `stdlib/wolin/gui/syscall_impl.kt`, with declarations in
  `stdlib/wolin/gui/syscalls.kt`. Pass the 8-byte clock payload through
  `guiSysBatchBuf` under `sysGuiBatchLock()` (same convention as
  `GuiInputOp` and IEC), so no process pointer ever enters the kernel.
- **Ticking:** store either calendar fields plus a 50 Hz divider, or a 32-bit
  monotonic second counter plus wall-clock base. Advance seconds from the
  already-running 50 Hz tick path (`OsSwitchRuntime` increments `osTicksLo/Hi`
  in the IRQ) or let readers compute elapsed seconds from a saved tick base.
  Calendar rollover needs month-length/leap-year logic if you store fields; a
  32-bit epoch avoids rollover code at the cost of 32-bit conversion when
  formatting. Pick one; do not have every UI app count its own seconds.
- **Consumers:** replace the menu bar's private `guiClockSecs/guiClockMins`
  uptime counters (`stdlib/wolin/gui/menubar.kt:71`-`115`) with a read of the
  shared clock (show `HH:MM` or `YYYY-MM-DD HH:MM`; refresh dirty cells once per
  second as today). Update `app_clock.kt` similarly if it should show real time
  instead of uptime. If the clock is not yet valid, fall back to current uptime
  behavior.
- **Timezone:** simplest is to display the local time `T-RI` returns. If the OS
  needs a timezone label, read `T-RZ` and store it alongside the clock; use
  `T-WZ:<IANA>` to change Meatloaf's timezone (persisted on Meatloaf, not on
  Wolin OS).
- **Alternative considered:** C64 CIA1 TOD registers `$DC08-$DC0B` expose a
  12-hour BCD time-of-day clock with a PM bit (`stdlib/c64/cia.kt:56`-`67`).
  They have no date, are not currently read by the GUI OS, and the GUI profile
  runs without KERNAL ROM; they are not sufficient by themselves for a
  synchronized date/time.

### Proposed `TIMESYNC` flow

1. `dev := guiBootDevice` if in 8..30, else 8.
2. Probe `X?` on channel 15; require `09,...` (Meatloaf/SD2IEC).
3. Send `T-RI` on channel 15 under batch lock; read up to 31 bytes under
   batch lock; validate and parse `YYYY-MM-DDTHH:MM:SS`.
4. Call the new clock-set syscall with the parsed fields (or epoch seconds).
5. `sysExit(); while (true) {}`.

On any failure, leave the old clock untouched and exit cleanly. A headless
utility has no status surface; if failure must be visible, add a shared result
byte or write a small status file, rather than opening a window.

## Constraints and risks

- **No shell/argv layer.** There is no command shell in the GUI OS; FILES is
  the launcher, and the only way to run a utility today is as a PRG in the
  directory browser (or a hardcoded kernel/FILES launch). Adding a shell means
  a resident dispatcher plus an argument convention; `osSpawn` has an `arg`
  parameter, but the process loader currently hardcodes `0`
  (`stdlib/wolin/os/loader.kt:132`).
- **One-shot only.** `TIMESYNC` updates the clock once. Drift, DST, or ESP32
  NTP correction later requires re-running it or adding a periodic resident
  task.
- **Host IEC access is shared.** Use the batch lock and keep an IEC transaction
  short; the bridge drops U64 turbo to 1 MHz and disables preemption during bus
  transfers (`stdlib/wolin/gui/iec_io.kt:99`-`128`).
- **Firmware compatibility.** Verify `T-RI` on the installed Meatloaf firmware;
  source on `main` is newer than the bundled skill reference for `T-W*`.
- **Memory bound.** Keep the utility's resident image ≤ 24 KiB and soft stack
  ≤ 2 KiB; process-local buffers larger than a few hundred bytes can live in
  the process's own REU bank (`reu_buf.kt`), and are reclaimed with the bank on
  exit.

## Sources

Repository:

- `examples/gui_os/app_files.kt:755`-`781` — FILES PRG launch and error statuses.
- `stdlib/wolin/gui/client/iec_dir.kt:615`-`629` — EXEC entry.
- `stdlib/wolin/gui/iec_io.kt:200`-`235` — no-KERNAL process loader.
- `stdlib/wolin/os/loader.kt:122`-`141`, `stdlib/wolin/os/loader.kt:143`-`181` —
  `.wproc` validation and spawn.
- `stdlib/wolin/os/kernel.kt:590`-`624`, `stdlib/wolin/os/kernel.kt:727`-`759`,
  `stdlib/wolin/os/kernel.kt:906` — spawn exit return, task exit, bank release.
- `stdlib/wolin/gui/syscalls.kt:194`-`256` — GUI/IEC syscall ABI and next free
  vector.
- `stdlib/wolin/gui/iec_io.kt:99`-`128` — IEC mutex and 1 MHz turbo guard.
- `stdlib/wolin/gui/menubar.kt:71`-`115`, `examples/gui_os/app_clock.kt:1`-`60` —
  current uptime-only clocks.
- `examples/gui_os/kernel.kt:18`-`31` — boot-time app launch.
- `stdlib/c64/cia.kt:56`-`67` — CIA1 TOD registers.
- `stdlib/wolin/os/kernel.kt:26`, `stdlib/wolin/os/kernel.kt:761` — 50 Hz
  `osTicks`.

Meatloaf (commit `c40d435aa8eeb1e976b99f06328dca7944b940c4`):

- [sd2iec_dos.cpp:120-128](https://github.com/idolpx/meatloaf/blob/c40d435aa8eeb1e976b99f06328dca7944b940c4/lib/device/iec/drive/dos/sd2iec_dos.cpp#L120-L128)
- [sd2iec_dos.cpp:333-363](https://github.com/idolpx/meatloaf/blob/c40d435aa8eeb1e976b99f06328dca7944b940c4/lib/device/iec/drive/dos/sd2iec_dos.cpp#L333-L363)
- [sd2iec_dos.cpp:420-462](https://github.com/idolpx/meatloaf/blob/c40d435aa8eeb1e976b99f06328dca7944b940c4/lib/device/iec/drive/dos/sd2iec_dos.cpp#L420-L462)
- [time_converter.cpp:15-32](https://github.com/idolpx/meatloaf/blob/c40d435aa8eeb1e976b99f06328dca7944b940c4/lib/utils/time_converter.cpp#L15-L32)
- [time_converter.cpp:79-96](https://github.com/idolpx/meatloaf/blob/c40d435aa8eeb1e976b99f06328dca7944b940c4/lib/utils/time_converter.cpp#L79-L96)
- [drive.cpp:2628-2649](https://github.com/idolpx/meatloaf/blob/c40d435aa8eeb1e976b99f06328dca7944b940c4/lib/device/iec/drive.cpp#L2628-L2649)
- [drive.cpp:2956](https://github.com/idolpx/meatloaf/blob/c40d435aa8eeb1e976b99f06328dca7944b940c4/lib/device/iec/drive.cpp#L2956)
