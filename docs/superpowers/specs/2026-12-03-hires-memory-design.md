# Hi-res memory layout and library design

**Status:** approved 2026-12-03 for the map and linker. Routine set:
`setKernal`, `clear`, `plot`, `line`.
**Date:** 2026-12-03.

## Intent

Add a hi-res (320×200, 1-bit) library to `stdlib/c64/hires.wtk`. The bitmap
must not collide with compiler-generated code, static data, or the soft
stack. The program gets the largest contiguous CPU-visible RAM the VIC
constraints allow.

The C64 OS article "Rethinking the Memory Map" is the starting point: put
the VIC's assets where they cost the program the least, not where the ROM
map makes them look convenient.

## What exists today

- `Linker` uses the SDK's stock `mos-platform/c64/lib/link.ld`:
  one RAM region `$0801-$CFFF`, soft stack `__stack = $D000`.
- `unmap-basic.o` runs before `main` and sets `$01 = $3E`: BASIC off,
  KERNAL on, I/O on. `$A000-$BFFF` is RAM to the CPU.
- `.text`, `.rodata`, `.data`, `.bss` grow up from `$0801`; the soft
  stack grows down from `$D000`.
- `stdlib/c64/vic.wtk` and `cia.wtk` expose the registers. There is no
  hires library. `wolin/screen.wtk` hardcodes the text screen at `$0400`.

## Hardware facts this design relies on

1. **Writes to ROM ranges reach the RAM underneath.** With BASIC or
   KERNAL mapped in, a CPU store to `$A000-$BFFF` or `$E000-$FFFF`
   changes the underlying RAM; the ROM only wins on reads. The PLA never
   generates a ROM chip-select for a write cycle. Verified in VICE 3.10:
   write `$AA` to `$A000` with `$01=$37`, bank BASIC out, read back `$AA`;
   same for `$E000` with `$01=$37` then `$01=$34`.
2. **Consequence for loading.** A single PRG can span `$A000-$BFFF`.
   The KERNAL `LOAD` writes through the BASIC ROM into RAM. Code above
   `$A000` runs because `unmap-basic.o` banks BASIC out before `main`.
3. **Under-I/O RAM is different.** A write to `$D000-$DFFF` while I/O is
   mapped goes to the VIC/SID/CIA/colour RAM, not to main RAM. Reaching
   RAM under I/O needs the all-RAM configuration (`$01 = $34`, with the
   cassette bits preserved by a read-modify-write).
4. **VIC bank 3 (`$C000-$FFFF`) has no character-ROM shadow.** Bank 2's
   `$9000-$9FFF` is shadowed; bank 3 is clean.
5. **VIC bank 3 layout.** Bitmap `$E000-$FFFF` (VIC offset `$2000`),
   video matrix `$DC00-$DFFF` (VIC offset `$1C00`), colour RAM
   `$D800-$DBFF` (hardware, always visible to the VIC). `$D018 = $78`.
   CIA2 `$DD00` bits 0-1 = `%00`.

## Chosen map

```
+--------------------------------------------+
| $0000-$00FF  zero page, compiler registers  |
| $0100-$01FF  hardware stack                 |
| $0200-$03FF  KERNAL/BASIC vectors, buffers  |
| $0400-$07FF  KERNAL text screen (unused)    |
+--------------------------------------------+
| $0801-$BFFF  program code, rodata, data,    |  46 KiB
|              bss                            |
+--------------------------------------------+
| $C000-$CFFF  soft stack, grows down from    |   4 KiB
|              $D000                          |
+--------------------------------------------+
| $D000-$DFFF  I/O, colour RAM $D800,         |   4 KiB
|              video matrix $DC00 underneath  |
+--------------------------------------------+
| $E000-$FFFF  hires bitmap underneath        |   8 KiB
|              KERNAL; 8000 bytes used,       |
|              tail $FF40-$FFFF 192 B spare   |
+--------------------------------------------+
```

The 46 KiB above is one contiguous block and is the maximum: the soft
stack needs real RAM, the bitmap needs 8 KiB, and the matrix needs 1 KiB.
Putting either VIC asset below `$C000` only shrinks the program.

`$0400-$07FF` is the KERNAL text screen. It is unused while hires mode is
active but is not reclaimed: the PRG loads at `$0801`, so code cannot be
placed there without a loader.

## Approaches considered

**A. Under BASIC, VIC bank 2.** Bitmap `$A000-$BFFF`, matrix
`$8000-$83FF`, code `$0801-$7FFF` (30 KiB), stack `$C000-$CFFF`
(4 KiB). Bitmap is directly readable and writable; no KERNAL banking.
Rejected: 16 KiB less program space.

**B. Under KERNAL, VIC bank 3 — chosen.** Bitmap `$E000-$FFFF`,
matrix `$DC00-$DFFF`, code `$0801-$BFFF` (46 KiB), stack
`$C000-$CFFF` (4 KiB). Writes need no banking; reads need a short
KERNAL-out window.

**C. Under KERNAL with the matrix in plain RAM.** Matrix `$C000-$C3FF`,
stack `$C400-$CFFF` (3 KiB). Avoids I/O banking for the matrix but costs
1 KiB of stack. Rejected: matrix writes happen once at init; the 1 KiB is
better spent on the stack.

**D. Reclaim `$0400-$07FF` and move the stack there.** Would give a
50 KiB code block, but leaves only 1 KiB of soft stack and collides with
KERNAL screen/cursor bookkeeping. Rejected.

## Design

### Linker

New script `stdlib/link/c64-hires.ld`, derived from the SDK's
`mos-platform/c64/lib/link.ld`:

```ld
__basic_zp_start = 0x0002;
__basic_zp_end = 0x0090;

MEMORY {
    ram (rw) : ORIGIN = 0x0801, LENGTH = 0xB7FF   /* ends at $C000 */
}

INCLUDE commodore.ld

INPUT(unmap-basic.o)

__stack = 0xD000;   /* soft stack grows down through $C000-$CFFF */

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
```

The driver materialises the script with the SDK's `commodore.ld` path
resolved, or passes `-Wl,-L,<sdk>/mos-platform/commodore/lib`, so the
include does not depend on the current directory. The region split makes
an oversized program a link error; no section can land in
`$C000-$CFFF`.

CLI: add `--hires`, which links with this script. Default linking is
unchanged. `--linker-script <file>` is not needed for phase 1; the flag
selects the bundled script.

### `stdlib/c64/hires.wtk`

Constants and fixed windows:

```kotlin
package c64.hires

const val HIRES_WIDTH: uword = 320
const val HIRES_HEIGHT: ubyte = 200
const val HIRES_BITMAP_BYTES: uword = 8000

var bitmap: ubyte[uword]^0xe000
var videoMatrix: ubyte[uword]^0xdc00
```

Because the language has no shift operator, pixel addressing uses `/ 8`
and `% 8` (LLVM lowers unsigned division by 8 to a shift) and an 8-byte
mask table.

State saved by `hiresInit` and restored by `hiresDone`: `$01`, `$d011`
(control 1), `$d015` (sprite enable), `$d016` (control 2), `$d018`
(memory pointers), `$d020` (border), `$d021` (background), `$dd00`
(CIA2 port A) and `$cc` (KERNAL cursor-blink switch).

`hiresInit(border, background, foreground)`:

1. `SEI`.
2. Save the state above.
3. Blank the display (`$d011` DEN clear), select VIC bank 3 with a
   read-modify-write of `$dd00` bits 0-1, set `$d018 = $78`.
4. Clear the 8000 bitmap bytes to 0. This is a plain write with KERNAL
   mapped in; the stores land in RAM under the KERNAL. No banking.
5. Fill the video matrix `$dc00-$dfff` with `(foreground << 4) | background`
   with I/O banked out (`$01 = $34` with the cassette bits preserved). In
   standard bitmap mode this matrix holds the per-8×8-cell foreground
   (high nibble) and background (low nibble); colour RAM is not used.
6. Disable sprites (`$d015 = 0`); the matrix's last eight bytes are the
   sprite pointers.
7. Set `$d020 = border`, `$d021 = background`.
8. Set `$d011` to bitmap mode (`BMM | DEN | RSEL | YSCROLL`), `$d016` to
   `CSEL` with no multicolour and no scroll.
9. Disable KERNAL cursor blink (`$cc = 1`), so the KERNAL IRQ cannot
   write colour RAM.
10. `CLI`.

`hiresDone()` restores `$cc`, `$d015`, `$dd00`, `$d018`, `$d016`,
`$d011`, `$d020`, `$d021` and `$01` in the reverse order.

Drawing routines (the approved phase-1 set):

- `setKernal(visible: bool)` — the one banking switch. `false` disables
  interrupts, writes `$01 = bankOut` (KERNAL out, I/O in) and leaves them
  disabled. `true` writes `$01 = bankIn` and restores the caller's
  previous interrupt state: if interrupts were enabled before, they are
  enabled again; if the caller had them disabled, they stay disabled.
- `clear()` — fill the 8000 bitmap bytes with 0. Write-only; it works
  with the KERNAL mapped in or out.
- `plot(x, y)` — set one bit with a direct read-modify-write. It assumes
  the KERNAL is out; it does no banking itself.
- `line(x0, y0, x1, y1)` — Bresenham with the same assumption. The
  caller wraps the whole drawing batch:

```kotlin
setKernal(false)
clear()
plot(0, 0)
line(0, 199, 319, 0)
setKernal(true)
```

No text, sprite, blit, multicolour, unplot or flood-fill routines in
phase 1. The bitmap tail `$ff40-$ffff` is reserved for later sprite use;
the vector bytes `$fffa-$ffff` are outside the bitmap and are not
touched.

### Algorithm notes

The fastest known general 6502 hires plot is the table-driven routine in
Codebase64's "Plotting Pixels in HiRes Bitmap" (TWW/Creators), about
33/34 cycles in hand-written assembly, excluding the call. It uses a
200-entry row-address table, an X table that maps a pixel X to its byte
offset, and a bit-mask table. The implementation follows that structure:
`rowTable[200]` (`uword`), `xTable[256]` (`ubyte`, `floor(x/8)`) and
`bitMask[256]` (`ubyte`, `$80 >> (x & 7)`). `xTable` maps the low byte of X to the byte column 0-7; X coordinates
256-319 add 32 (the second half's column base) to reach columns 32-39.
The three tables cost 912 bytes of `.rodata`.

The line routine uses the standard Bresenham error form from Codebase64's
"Lines" (Bitbreaker/Oxyron) and EgonOlsen71's 6502 Bresenham. The
specialised run-length per-byte algorithms in the "Lines" article are
faster in assembly but much larger; phase 1 uses the simple form. Banking
is the caller's job: one `setKernal(false)` covers any number of
`clear`/`plot`/`line` calls, and `setKernal(true)` restores the KERNAL.
A cycle benchmark decides whether the run-length form is worth adding.

References:
- https://codebase.c64.org/doku.php?id=base:dots_and_plots
- https://codebase.c64.org/doku.php?id=base:lines
- https://github.com/EgonOlsen71/bresenham

### KERNAL interaction

- Bitmap writes work with the KERNAL mapped in; do not bank it out for
  `clear`.
- `plot` and `line` read the bitmap, so they require the KERNAL out.
  `setKernal(false)` is the only function that changes `$01` for a
  drawing batch; `plot`/`line` do no banking themselves.
- `setKernal(false)` disables interrupts and leaves them disabled.
  `setKernal(true)` restores the KERNAL and the caller's previous
  interrupt state. No KERNAL call may occur between the two.
- The video matrix is written only at init, with I/O banked out. Drawing
  never touches it.
- `hiresInit` disables the KERNAL cursor blink; `print`/`chrout` must not
  be used while hires mode is active.

### Tests

1. **Link map.** A program linked with `--hires` has `__stack = $D000`
   and its last loadable section ends at or below `$C000`. A 47 KiB
   `.bss` program links with the default script but fails with `--hires`.
2. **Write-through under ROM.** A program writes `$aa` to `$a000` and
   `$bb` to `$e000` with `$01=$37`, banks the ROMs out, reads the values
   back, and stores the results where VICE can read them. This pins the
   hardware behaviour the layout depends on.
3. **Init.** `hiresInit` selects VIC bank 3, writes `$d018 = $78`,
   sets bitmap mode, sets the border/background, fills the video matrix
   with the per-cell colours, and disables the cursor blink. VICE reads the
   registers and memory.
4. **Clear.** After `hiresInit`, a test writes a nonzero byte into the
   bitmap, calls `clear()`, and VICE reads 0. The byte at `$ff40` is
   untouched.
5. **`setKernal`.** After `setKernal(false)`, `$01` has HIRAM clear and
   the I flag set; after `setKernal(true)`, `$01` has HIRAM set and the
   caller's previous I flag is restored.
6. **Plot.** Inside `setKernal(false)`/`setKernal(true)`, `plot` at
   `(0,0)`, `(7,0)`, `(8,0)`, `(255,0)`, `(256,0)` and `(319,199)`
   lands in the expected bytes and bits. Two plots in the same byte
   preserve both bits.
7. **Line.** Inside the same batch, horizontal, vertical, diagonal,
   reverse and single-point lines land in the expected bytes.
8. **Restore.** `hiresDone` restores `$d011`, `$d016`, `$d018`,
   `$dd00`, `$d020`, `$d021`, `$cc` and `$01` to their pre-init values.

The tests use VICE's binary monitor for memory and I/O register reads.
No unit tests for pure address arithmetic unless a bug appears; the VICE
tests cover the observable behaviour.

## Risks

- **Stack guard.** `$C000-$CFFF` has no guard; overflow silently
  overwrites the top of the program at `$BFFF`. This is the existing
  stack model, now with an explicit region. 4 KiB is the budget.
- **Code above `$A000` needs BASIC off.** `unmap-basic.o` does it before
  `main`. A program that maps BASIC back in will fault.
- **Reads need the KERNAL out.** A missed restore leaves the KERNAL
  unmapped. Only one helper performs the switch; do not duplicate it.
- **NMI during a banked read.** `SEI` blocks IRQ but not NMI. The window
  is a few cycles. If this matters, a RAM NMI vector pointing at an
  `RTI` can be installed; phase 1 accepts the risk.
- **Do not clear `$ff40-$ffff`.** The last 192 bytes are outside the
  bitmap; `$fffa-$ffff` are the RAM IRQ/NMI vectors used when the KERNAL
  is banked out.
- **`--hires` must match the library.** Linking `hires.wtk` without the
  hires script puts code in the bitmap/stack region. Document the flag in
  the README and the example.

## Resolved decisions

- The map and linker are approved as above.
- Phase 1 routines: `setKernal`, `clear`, `plot`, `line` only.
- `--hires` selects the bundled linker script. A general
  `--linker-script <file>` is not part of phase 1.
- Sprites, text, blit, unplot and flood fill are out of scope. The map
  reserves the bitmap tail for sprites later.
