# Findings — GUI OS bottom status bars diverge across apps

Wolin C64 compiler (`/home/qus/dev/_c64/wolin-new`). Area: `examples/gui_os/`
client apps and `stdlib/wolin/gui/client/controls.kt`.

**Status: investigated and verified on real hardware (VICE 3.10). No code
changed — this document hands off a unification plan.**

## Goal

Make every `gui_os` app that shows a bottom status bar draw the *same* bar:
same divider position, same text origin, same resize grip. Today four apps
implement four different designs by hand, and the shared `StatusBar` widget in
the stdlib is used by nobody.

## Findings

### 1. Four apps, four different bottom bars

Measured from real VICE captures (hires bitmap `$E000`, byte for pixel
`(x,y)` at `bm[(y/8)*320 + (x/8)*8 + (y%8)]`, MSB = leftmost). All values are
**client-relative**.

| App | Source | Divider row | Text origin | Resize grip |
|---|---|---|---|---|
| `app_files` | `examples/gui_os/app_files.kt:396` | `y=113` | `x=8, y=117` | 6 dots, 3 diagonal pairs |
| `app_web` | `examples/gui_os/app_web.kt:595` | `y=147` | `x=6, y=150` | 2 diagonal lines |
| `app_write` | `examples/gui_os/app_write.kt:587` | `y=147` | `x=6, y=150` | 2 diagonal lines |
| `app_prefs` | `examples/gui_os/app_prefs.kt:232` | **none** | `x=10, y=120` | **none** |

The remaining five apps (`app_hello`, `app_clock`, `app_notes`, `app_calc`,
`app_tasks`) have **no bottom bar** — verified by scanning every client row
for a full-width divider and checking the bottom 16 px of the client area:

```
HELLO  client_h=152  dividers at client y=19, 37   (mid-window rules)  bottom 16px: NONE
CLOCK  client_h= 48  no dividers                                     bottom 16px: NONE
NOTES  client_h= 48  no dividers                                     bottom 16px: NONE
CALC   client_h=120  no dividers                                     bottom 16px: NONE
TASKS  client_h=128  divider at client y=39         (mid-window rule)  bottom 16px: NONE
```

`app_hello` and `app_tasks` do draw full-width rules, but they sit mid-window
(separating content sections), not at the bottom edge — they are not status
bars and are out of scope for this unification.

Pixel-level confirmation of the divider spans:

```
FILES  screen y=153  groups=[(40, 232)]   -> client x=0..231
WEB    screen y=179  groups=[(8, 272)]    -> client x=0..271
WRITE  screen y=179  groups=[(16, 256)]   -> client x=0..255
PREFS  (no full-width run on any row)
```

### 2. Root cause — the shared `StatusBar` widget is unusable as written

`stdlib/wolin/gui/client/controls.kt:246` already defines a `StatusBar`
widget. **No app instantiates it.** Each app hand-rolls its own.

The widget cannot be adopted without changes, because `text` is an immutable
`string`:

```
struct StatusBar {            // controls.kt:246
    var x: uword = 1
    var y: ubyte = 113
    var w: uword = 214
    var text: string          // <- immutable .rodata pointer
}
```

Status text in these apps is **runtime-mutated** `ubyte[]` buffers
(`app_files.kt:60`, `app_web.kt:182`, `app_write.kt:116`,
`app_prefs.kt:33`). `reference/Types.md:28` states:

> A `string` is a NUL-terminated view and an `ubyte[]` is an unsized byte
> view; both are one 2-byte pointer. A `string` implicitly converts to a
> read-only `ubyte[]` view with zero cost ... Mutable `var ubyte[]` rejects
> `string` to protect `.rodata`. There is no implicit `ubyte[]`→`string`
> conversion.

So neither direction works:

- `sb.text = statusBuf` → `error: Attempt reassign string ubyte[ubyte, 64]`
- `sb.text[i] = statusBuf[i]` → `error: Cannot assign to a value that is not an array`

`PathBar` (`controls.kt:193`) and `ListView` (`controls.kt:298`) have the same
`string`-typed fields and are likewise unused in real apps — `app_files.kt:266`
hand-rolls its own path bar for the same reason.

`ScrollBar`, `Label`, `Button`, `TextBox`, `Canvas` **are** used by real apps,
so this is specific to the `string`-typed widgets.

### 3. Two grips are drawn at hardcoded screen coordinates

`app_web.kt:599-600` and `app_write.kt:608-609`:

```kotlin
val gx: uword = WIN_W_PX - 4
b.line(gx - 4, 156, gx, 152, GuiDrawMode.SET)
b.line(gx - 2, 156, gx, 154, GuiDrawMode.SET)
```

`156` and `152` are literals, not derived from `STATUS_Y` (147). Consequences:

- The grip is not anchored to the divider it belongs to. Changing `STATUS_Y`
  silently detaches it.
- `y=156` is the last client row for `app_write` (client height 160), so the
  grip touches the bottom window border that the compositor overlays at
  `compositor.kt:444-450`.

`app_files.kt:402-403` has the mirror-image bug — `gx` derives from
`WIN_W_PX`, but `gy` is the literal `124` while the divider is at `113`.

The stdlib widget's own grip (`controls.kt:258-259`) derives `gx`/`gy` from
`this.x`/`this.y`/`this.w`, which is correct.

### 4. Canonical geometry (proposed)

One design for all four apps, matching the existing design spec
(`docs/superpowers/specs/2026-12-20-airy-desktop-redesign-design.md:176`:
*12px bottom strip with 1px top rule, left status text at `y + 3`,
bottom-right 3×3 dotted resize grip*):

| Element | Value | Note |
|---|---|---|
| Strip height | 13 px | divider row .. divider row + 12 |
| Divider | 1 px, `SET` | at `y` |
| Text origin | `x + 7`, `y + 4` | matches current stdlib widget default |
| Grip | 6 dots, 3 diagonal pairs | matches `app_files` and the stdlib widget |

`app_files` is already closest to this (divider + 1 px, text `y + 4`, 6-dot
grip). `app_web`/`app_write` use text at `y + 3` and a 2-line grip;
`app_prefs` has no divider and no grip at all.

Anchor the bar to the **bottom of the client area**, not to a literal row.
Client height in pixels is `((hRows - GUI_CHROME_ROWS) shl 3)` where
`GUI_CHROME_ROWS = 2` (`stdlib/wolin/gui/surface.kt:13`, consumed at
`surface.kt:78-84`). So:

```
status_y = client_h_px - 13
```

Per app (client px = `(hRows - 2) * 8`):

| App | `hRows` | client px | `status_y` | current |
|---|---|---|---|---|
| `app_files` | 18 | 128 | 115 | 113 |
| `app_web` | 22 | 160 | 147 | 147 |
| `app_write` | 22 | 160 | 147 | 147 |
| `app_prefs` | 19 | 136 | 123 | (no bar; text at 120) |

`app_web` and `app_write` already land on 147 with a 13 px strip, which
confirms 13 px is the right strip height. `app_files` shifts 113 → 115 and
`app_prefs` gains a divider at 123.

## Unification plan

### Step 1 — make `StatusBar` buffer-backed

In `stdlib/wolin/gui/client/controls.kt`, replace the `string` field with an
owned buffer, mirroring `TextBox` (`controls.kt:108-118`):

```kotlin
struct StatusBar {
    var x: uword = 1
    var y: ubyte = 113
    var w: uword = 214
    var maxChars: ubyte = 40
    var len: ubyte = 0
    var buf: ubyte[64]
}
```

Language constraints verified by compile probe (see "Verified constraints"
below):

- An **unsized** `ubyte[]` cannot be a struct field:
  `error: Unsized array type ubyte[] can only be a parameter or local view`.
  The widget must therefore **own** the buffer; the app writes into
  `sb.buf` / sets `sb.len`.
- A **sized** `ubyte[64]` struct field works, and can be passed to a
  `var dst: ubyte[]` parameter and mutated in place.
- A struct field of array type **can** be initialised through a struct
  constructor (`SbVfy(buf = [1, 2, 3])` compiles). A first probe appeared to
  fail with `error: Struct field maxChars has no offset`, but that was a
  name-collision artefact: the probe file declared its own struct named
  `StatusBar`, shadowing the stdlib one. Re-probed with a unique name and it
  compiles.

`draw()` then becomes:

```kotlin
impl StatusBar : Widget {
    fun draw(var b: DrawBatch^) {
        b.line(this.x, this.y, this.x + this.w - 1, this.y, GuiDrawMode.SET)
        var visLen: ubyte = this.len
        if (visLen > this.maxChars) visLen = this.maxChars
        if (visLen > 0) {
            b.textBytes(this.x + 7, this.y + 4, this.buf, 0, visLen, FontStyle.NORMAL)
        }
        // 6-dot diagonal resize grip, derived from x/y/w
        val gx: uword = this.x + this.w - 3
        val gy: ubyte = this.y + 11
        b.fillRect(gx, gy, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx - 2, gy, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx - 4, gy, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx, gy - 2, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx - 2, gy - 2, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx, gy - 4, 1, 1, GuiDrawMode.SET)
    }

    fun onEvent(ev: GuiEvent^): bool { return false }
}
```

### Step 2 — migrate the four apps

Each app replaces its hand-rolled `drawStatusBar` with a `StatusBar`
instance and deletes the duplicated buffer globals. Buffer sizes today:
`app_files` 64, `app_web` 48, `app_write` 48, `app_prefs` 40 — a 64-byte
widget buffer covers all of them.

- `app_files.kt:396-409` — delete `drawBottomStatusBar`; drop `statusBuf`
  (`:60`) / `statusLen` (`:61`); use `sb.buf` / `sb.len`. Note
  `customStatus` (`:62`) is an app-level flag and stays.
- `app_web.kt:595-601` — delete `drawStatusBar`; drop `statusBuf` (`:182`) /
  `statusLen` (`:183`). The draw call site is inside `.ovl2` code
  (`:619`); overlays are **code-only** (RAM window `$B000-$BFFF`, see
  `stdlib/wolin/gui/client/overlay.kt`), so a global `StatusBar` instance in
  the resident image is reachable from overlay code.
- `app_write.kt:587-611` — delete `drawStatusBar`; drop `statusMsgBuf`
  (`:116`) / `statusMsgLen` (`:117`). Note `app_write` renders its Ln/Col/W/Ch
  readout into `runBuf` (`:606`) — the widget buffer must be written there
  instead, or the readout must move into the widget buffer.
- `app_prefs.kt:232-235` — delete the footer block; drop `statusBuf` (`:33`) /
  `statusLen` (`:34`); the bar gains a divider and grip.

### Step 3 — derive `y` from window height

`status_y` must come from the client height, not a literal. Language
constraints verified by compile probe:

- A `const val` **must** be initialised with a constant expression:
  `error: A const declaration must be initialised with a constant expression`.
  An `inline fun` call is not constant.
- Pure const arithmetic **does** work:
  `private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()`
  compiles.
- A global `var` initialiser must also be a constant expression, so the
  widget instance cannot compute `y` from `hRows` at init time — the app
  must pass an explicit `y`.

So each app declares:

```kotlin
private const val WIN_H_ROWS: ubyte = 22
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()
private var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 44)
```

This keeps the bar correct as long as `hRows` and `WIN_W_PX` stay in sync —
they already are in each app.

### Step 4 — verification

- Build all four apps via `examples/gui_os/build.sh` (no size regressions; the
  apps are currently 18658 / 24045 / 23526 / 8255 bytes for
  files / web / write / prefs).
- `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt` already covers
  all four apps' compile + size budgets (`app_files` at `:119`, `app_prefs` at
  `:205`, `app_write`, `app_web`) — no new test needed for the migration
  itself.
- Re-capture in VICE (see "Reproduction" below) and assert the four bars are
  pixel-identical modulo window position and text content.

## Reproduction

Boot the OS in VICE and read the hires bitmap at `$E000`:

```sh
x64sc -speed 400 -reu -reusize 1024 -reuimage examples/gui_os/gui_os.reu \
  -drive8type 1541 -drive8truedrive -8 examples/gui_os/disk.d64 \
  -controlport1device 3 -autostartprgmode 1 -autostart examples/gui_os/kernel.prg
```

Then read `$E000-$E000+7999` over the VICE binary monitor and decode with:

```python
# byte for pixel (x,y) = bm[(y//8)*320 + (x//8)*8 + (y%8)], MSB = leftmost
b = bm[(y // 8) * 320 + (x >> 3) * 8 + (y % 8)]
on = (b >> (7 - (x & 7))) & 1
```

Each app occupies one REU bank and can be booted directly by loading it from
the REU image into a process bank (banks 10/12/13/14 hold
files/web/write/prefs — see `examples/gui_os/build.sh:170-175`).

## Verified constraints (compile probes run against this tree)

| Probe | Result |
|---|---|
| unsized `ubyte[]` struct field | rejected: *can only be a parameter or local view* |
| sized `ubyte[64]` struct field, mutated in place via `var dst: ubyte[]` param | compiles |
| struct field array passed to `b.textBytes(...)` | compiles |
| `const val` from `inline fun` call | rejected: *must be initialised with a constant expression* |
| `const val` from pure arithmetic `((H - 2) * 8 - 13).toUbyte()` | compiles |
| global `var` initialiser from `inline fun` call | rejected: *must be a constant expression* |

## Related dead code

`StatusBar`, `PathBar` and `ListView` are instantiated only by
`src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`, never by a real
app. Fixing `StatusBar` (step 1) makes it live again; `PathBar` and
`ListView` need the same `string`→`ubyte[]` treatment if they are to be
adopted (`app_files.kt:266` hand-rolls a path bar, and its list rendering is
hand-rolled too).
