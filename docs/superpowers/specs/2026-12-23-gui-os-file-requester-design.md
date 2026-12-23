# GUI OS File Selector / Requester Design

Date: 2026-12-23

## Goal

Provide a reusable modal file requester library (`wolin.gui`) that apps such as
Wolin Write use to pick files instead of typing filenames. It must let the user
choose any IEC device 8..30 (Meatloaf can expose many device numbers), browse
directories, select files, and save under an editable name.

## Constraints

- App windows own one `.wproc`; requester is a modal sheet drawn inside the
  caller's window client area, not a separate process/window.
- Library code is split across `.ovl6` (directory core) and `.ovl7` (UI)
  to stay out of tight resident app memory; callers must leave both free.
  State is resident `.bss`.
- Directory entries stored in the app's private REU via `ReuSlotTable` (64 B
  stride, 64 entries max = 4 KiB REU).
- UTF-8/ASCII filenames; 1541-safe `X?` probe before `UTF8:1`; `$,` channel 0
  listing, channel 15 `CD:`/`CD_` commands.
- No KERNAL; use sysGuiIec/sysGuiBatchLock wrappers.

## Alternatives

1. **Reuse `iec_dir.kt`** — full parser is ~3.5 KB resident plus ~400 B BSS;
   app_write has ~2.2 KB resident headroom. Too big unless moved to an overlay,
   which conflicts with `iec_dir.kt`'s resident use in Files.
2. **Separate requester window** — more display-server/multi-window complexity
   and nested event loops; not needed for modal selection.
3. **Compact self-contained requester in `.ovl6`/`.ovl7`** — selected. Keeps
   `iec_dir.kt` unchanged, fits app_write overlay budget, and is reusable by
   apps with 4 KiB free overlay slot.

## API (`stdlib/wolin/gui/client/file_req.kt`)

Constants: `FILE_REQ_OPEN=0`, `FILE_REQ_SAVE=1`,
`FILE_REQ_NONE=0`, `FILE_REQ_CHANGED=1`, `FILE_REQ_ACCEPT=2`,
`FILE_REQ_CANCEL=3`.

Resident wrappers around `.ovl6`/`.ovl7` functions:

```kotlin
fun fileReqBegin(mode: ubyte, device: ubyte, nameBuf: ubyte[], nameLen: ubyte,
                 x: uword, y: ubyte, w: uword, h: ubyte)
fun fileReqActive(): bool
fun fileReqMode(): ubyte
fun fileReqDevice(): ubyte
fun fileReqCopyName(dst: ubyte[], maxLen: ubyte): ubyte
fun fileReqDraw(var b: DrawBatch^)
fun fileReqKey(cp: uword, mods: ubyte): ubyte
fun fileReqMouse(x: uword, y: ubyte): ubyte
fun fileReqEnd()
```

Core parsing/I/O functions use `@section(".ovl6")`; UI draw/key/mouse use
`@section(".ovl7")`. Resident bridges in the library call into core from UI.

## UI

- Panel rect supplied by caller; app_write uses client area inset `(10,8,236,144)`.
- Top row: `Dev:` editable 2-digit box, `-`/`+` buttons, `F2/F3` hints.
  Changing device reloads its directory (clamped/wrapped 8..30).
- List: 9 visible rows, scroll auto-follows selection; row 0 is `..` parent;
  dirs marked with trailing `/`; selected row inverted; 2px scrollbar when
  needed.
- Bottom row: `Name:` box (editable in Save mode; shows selected name in Open
  mode), `Open`/`Save` and `Cancel` buttons.
- Keyboard: Up/Down/Home/End/PageUp/PageDown select; Enter activates
  dir/open/save; Esc cancels; F2/F3 step device; Save mode printable chars edit
  filename (Left/Right/Home/Backspace); click device box then digits + Enter
  for direct device entry.
- Mouse: click selects; double-click within 32 ticks activates; buttons act.

## Directory/device handling

- `freqLoadDir(device)` probes `X?` -> optional `UTF8:1`, opens `$` on channel 0,
  streams chunks through a compact BASIC V2 directory parser, stores records in
  `ReuSlotTable`.
- Record stride 64: name bytes 0..55, len@56, kind@57 (0 file, 1 dir, 2 parent),
  type char@58.
- `..` sends `CD_`; dir sends `CD:<name>` (ASCII→PETSCII when not UTF8);
  status read via channel 15; reload on success.

## Wolverine Write integration

- File→Open..., File→Save As..., Save with no name, and filename-box click open
  the requester instead of the inline name prompt. Find still uses inline prompt.
- On accept: update app `iecDevice` (reset `iecUtf8Probed` if changed), copy
  name into `promptBuf`, call existing `doOpenFile`/`doSaveFile`.
- `redrawOvl` draws requester after base UI; event loop routes keys/mouse to
  requester while active.

## Non-goals

- No multi-select, rename/delete, preview, or progress modal.
- No new window class or server-side dialog API.
