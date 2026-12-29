# Calculator Fixed-Point Arithmetic Design (Proposal)

**Status:** Proposed; not implemented. `app_calc` remains on the static 24 KiB
image with its existing IEEE-754 `float` behavior.

**Goal:** Replace `app_calc`'s IEEE-754 soft-float arithmetic and formatting
with integer-only decimal fixed-point arithmetic so `CALC` fits the
`--os-gui-proc --wlib` RAM limit and can share `guikit.wlib` + `cliplib.wlib`
without overlays.

## Measured gate failure (`2026-12-29`)

Baseline static build (`--os-gui-proc`, no `--wlib`, no overlays):
`load_end=$B690`, `__noinit_end=$B6BC`, `mem_end=$B700`, `ext_len=0`,
PRG 22,162 bytes.

`--wlib` attempt with `guikit.wlib.exports` + `cliplib.wlib.exports`:
linker fails `GUI process exceeds RAM limit ($BFFF, or $9FFF with --wlib)`;
map reports `load_end=$ADD1`, `__noinit_end=$ADFD`, `mem_end=$AE00`.
Resident `__noinit_end` is `$DFD` (3,581 B) over the `$A000` wlib limit.

Overlay split cannot recover the gap: with any overlay `__ovl_win_base=$9000`,
so resident must end at or below `$9000` (12,272 B available from `$6010`),
while the linked compiler-rt soft-float/32-bit division helpers
(`__addsf3`, `__mulsf3`, `__divsf3`, comparisons/conversions, `__udiv*`/
`__umod*`) occupy 12,349 B, plus 7,066 B of startup/app code and ~490 B
rodata. Moving all app formatting/code into overlays still leaves the resident
runtime above `$9000`; only removing soft-float can pass the gate.

## Proposed representation

Decimal float backed by integers only:

- `mantissa`: `udword` holding up to 7 significant decimal digits (0..9,999,999).
- `exponent`: `byte` (or `word` if exponent range needs widening), base-10
  scale where value = `mantissa * 10^exponent`, sign tracked separately.
- Zero is `mantissa = 0`, `exponent = 0`, sign positive.

Exact rounding guarantees are explicit: add/sub align exponents by multiplying
the smaller-magnitude mantissa by 10^delta, then round to 7 significant digits;
mul/div multiply 64-bit intermediates and divide to 7 digits; results normalize
(trim trailing zeros, clamp exponent range). This preserves display behavior
(6 significant digits, scientific outside `[0.0001, 10000000)`, `Error` on
`/0` and overflow) while making decimal formatting direct digit extraction.

## Required changes (after approval)

1. Add a private `CalcNum` value type and integer arithmetic helpers in
   `examples/gui_os/app_calc.kt` (or a new `app_calc_num.kt` source file) covering
   parse-input, add/sub/mul/div, negation, equality, range check, and display
   formatting. Avoid `float` entirely so compiler-rt soft-float symbols are not
   linked.
2. Keep `udword` divide/mod for mantissa normalization only; if its ~0x600 B
   runtime still pushes the image over `$9000`, replace with repeated-subtract
   or base-10 digit loops.
3. Update `examples/gui_os/build.sh` `app_calc` block to `--os-gui-proc
   --wlib guikit.wlib.exports --wlib cliplib.wlib.exports`, remove source-only
   copies of `batch.kt`/`fmt.kt`/`clipboard.kt` if exports cover all calls,
   and keep no overlays.
4. Update `GuiClientCompileTest` Calc test to assert `flags == 0x08`,
   `ext_len == 0`, `load_end <= $A000`, `mem_end <= $A000`, and PRG length.
5. Verify with `bash examples/gui_os/build.sh`, `sh -n`, `GuiClientCompileTest`,
   and a VICE smoke test of digits, `+`, `-`, `*`, `/`, sign toggle, decimal
   point, Backspace, Clear, `=`, Copy, Paste, Error, and scientific formatting.

## Open decisions

- Exact rounding differences vs binary `float`: decimal mantissa gives exact
  decimal results where IEEE-754 shows binary rounding artifacts. Confirm this
  user-visible difference is acceptable (or pin test expectations to 6-digit
  decimal semantics).
- Mantissa width: 7 digits + exponent fits display precision; 32-bit mantissa
  multiplication requires `udword` intermediates and the small 32-bit mul
  helper (~0x67 B). A packed BCD alternative avoids multiply but increases add
  loops.
- If the fixed-point rewrite is rejected, keep `CALC` static and document the
  24 KiB footprint as the accepted limit.
