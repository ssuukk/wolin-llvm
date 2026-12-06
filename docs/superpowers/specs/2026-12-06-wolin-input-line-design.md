# Wolin input line — design

**Scope:** one function in `stdlib/wolin/input.wtk`, plus tests.

## Intent

Give Wolin programs a modern single-line text field: a visible block cursor,
insert-at-cursor editing, cursor left/right, backspace, Return, and a
scrolling window when the buffer is wider than the space from the current
cursor column to column 39. The field opens where the KERNAL cursor sits, so
it lands below the last `println`.

## Goals

- `inputLine(buf: ubyte[], maxLen: uword): uword` stores PETSCII characters
  in `buf`, always NUL-terminates, and returns the stored length.
- The field is drawn at the current KERNAL cursor position (row, column) and
  spans `SCREEN_COLS - column` cells.
- Typing inserts at the cursor; Delete/Backspace removes before it; cursor
  left/right moves; Return finishes.
- A reverse-video block marks the cursor.
- The view scrolls to keep the cursor visible for buffers longer than the
  field width, so buffers beyond 40 characters work.
- On Return the KERNAL cursor moves to the start of the next line, scrolling
  when the field is on the bottom row, so later output does not overwrite it.

## Non-goals

- No multi-line editing, selection, clipboard, history, or word movement.
- No separate prompt string; callers print their own prompt.
- No heap allocation; the caller supplies the buffer.

## Constraints

- `maxLen` is the buffer capacity in bytes including the NUL terminator, so at
  most `maxLen - 1` characters are stored.
- The display is C64 screen RAM and colour RAM at `$0400` / `$D800`, written
  through `wolin.screen` (`screen`, `colorRam`, `screenCode`, `SCREEN_COLS`,
  `SCREEN_ROWS`).
- `input.wtk` now depends on `screen.wtk`; tests and link lists that compile
  `input.wtk` must include it.
- The KERNAL cursor blink is disabled while the field is active (`$CC` = 1,
  `$CF` = 0) and restored afterwards, so only the field cursor is visible.

## Approaches

1. **KERNAL CHROUT with INST/DEL.** Reuse the KERNAL cursor and character
   editing. Rejected: a full-width redraw at column 39 advances the cursor to
   the next row and can scroll the screen; the scrolling window still needs a
   redraw.
2. **Direct screen RAM redraw with a software block cursor.** Write the field
   row directly, keep a `view` offset, render the inverted cursor cell, and
   suppress KERNAL blink. Chosen: exact geometry, deterministic output, no
   wrap side effects.
3. **KERNAL cursor as the field cursor.** Position it with PLOT after each
   move. Rejected: blinking inverts whatever cell it is on; redrawing under an
   active blink leaves stale inversions when the cursor moves.

## Chosen behaviour

- Position comes from `plot(true, 0, 0)`; row is the low byte of the returned
  `CPU.XY` pair, column the high byte.
- `width = SCREEN_COLS - column`.
- `view` is adjusted before each redraw: if `cursor < view`, `view = cursor`;
  otherwise if `cursor - view >= width`, `view = cursor - width + 1`.
- Each redraw writes `width` cells: buffer byte converted with `screenCode`,
  or a space past the end; the cell at `cursor` is OR-ed with `$80` while the
  cursor is visible.
- Colour is the current KERNAL text colour at `$0286`.
- Printable input is PETSCII `$20..$7F` and `$A0..$FF`; Return, Delete,
  cursor left, and cursor right are handled first and never inserted.
- Insert refuses when `len == maxLen - 1`; the field stays unchanged.
- Return redraws the line without the block cursor, parks the KERNAL cursor on
  the next row (or scrolls via `CHROUT $0D` on row 24), and restores the blink
  flag.

## Verification

- IR test: `inputLine` compiles, calls `getin` and `plot`.
- VICE tests: a one-character field shows the character plus an inverted
  cursor on the row below `println`; an insert/left/right/backspace sequence
  returns the expected string; 45 typed characters scroll the window and
  return the full buffer.
