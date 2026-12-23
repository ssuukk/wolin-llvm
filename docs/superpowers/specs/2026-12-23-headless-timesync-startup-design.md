# Time sync and startup script design

Date: 2026-12-23

## Goal

Add a headless Meatloaf time-sync utility and a boot-time startup script
runner so Wolin GUI OS can set its wall clock/date and run a chain of
launch targets (`TIMESYNC`, `HELLO`) after boot.

## Constraints

- The resident GUI kernel is at `$0801-$5D00` and currently ends at `$5CF2`
  (14 bytes free). Do not add new resident kernel code or `.bss` arrays.
- `.wproc` processes have a private 24 KiB window and REU bank; headless
  utilities are ordinary `.wproc` binaries that never create a window and
  call `sysExit()`.
- GUI OS is UTF-8 end-to-end; startup file names and script names are ASCII,
  no PETSCII conversion.
- The clock source is Meatloaf's `T-RI` command (ISO local time
  `YYYY-MM-DDTHH:MM:SS DDD\r`).

## Approaches considered

1. **Kernel syscalls + kernel script reader** — matches the research note but
   does not fit; only 14 resident bytes remain.
2. **Shared resident page-2 clock state, display server ticks it, startup
   runner as a `.wproc`** — no kernel growth. Selected.
3. **Clock in display server private `.bss`** — rejected: other apps
   (`TIMESYNC`, `CLOCK`) could not read it without a syscall.

## Design

### Shared wall clock (`stdlib/wolin/gui/syscalls.kt`)

Resident fixed-address state in unused page-2 scratch (`$02E4-$02EC`):

- `$02E4..$02E5` year (uword)
- `$02E6` month
- `$02E7` day
- `$02E8` hour
- `$02E9` minute
- `$02EA` second
- `$02EB` valid (`0` = unsynced, `1` = synced)
- `$02EC` lock byte (volatile)

Inline helpers in `syscalls.kt` provide lock spin, validation,
days-in-month/leap-year, `guiClockRead`, `guiClockWrite` (sets `valid=0`,
writes fields, sets `valid=1`), `guiClockTickSecond`, and
`guiClockParseIso` for `T-RI`-style lines.

The display server (priority 5) advances the clock once per second in
`guiMenuClockTick`; it uses a non-blocking try-lock so a lower-priority
writer preempted mid-update never deadlocks it. Readers spin on the lock;
the scheduler's preemption resolves contention.

### Display consumers

- `menubar.kt` shows `HH:MM` when valid, otherwise the existing uptime
  `MM:SS`; it refreshes only when the 5-byte buffer changes.
- `app_clock.kt` shows `YYYY-MM-DD` and `HH:MM:SS` when valid, otherwise the
  existing uptime display.

### `TIMESYNC` headless utility

`examples/gui_os/app_timesync.kt` built as a headless `--os-gui-proc` app:

1. Device = `guiBootDevice` (8..30) else 8.
2. Probe `X?` on channel 15; require reply `09,...`.
3. Write `T-RI` on channel 15, read up to 31 bytes.
4. Parse ISO local time and call `guiClockWrite`.
5. `sysExit()`; memory freed by the loader.

No window, no client toolkit, no arguments.

### Startup runner + script

`examples/gui_os/app_bootrun.kt` is a `.wproc` deployed as `START` and
loaded by the kernel instead of `HELLO` when IEC is present. It:

1. Reads `STARTUP` from the boot path (`guiIecOpBootPath`, with `,S,R`
   suffix) into a local 800-byte buffer, closes channel 2.
2. Parses lines separated by CR/LF. Blank lines and `#`/`;` comments are
   ignored. Each remaining line is a boot-path-relative filename or a URL
   with a scheme (`scheme://...`); no keyword.
3. Launches each target via `guiIecOpExec`; filenames get the boot path prefix.
4. If the script is missing/empty or nothing launched, launches `HELLO`
   from IEC, then falls back to `sysExecReu(15, 2)`.
5. `sysExit()`.

`examples/gui_os/STARTUP` contains:

```text
# Wolin OS startup commands
TIMESYNC
HELLO
```

The kernel's resident fallback name changes from `HELLO` to `START` (same
5-character size, no kernel growth). `build.sh` builds `TIMESYNC` and
`START`, copies `STARTUP` into the deploy folder, and writes all three into
`disk.d64` / `meatloaf.d81`.

## Non-goals

- No shell/argv layer.
- No periodic clock resync or persistent clock file.
- No timezone UI; display Meatloaf's local `T-RI` time.
