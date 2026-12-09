# Integer ↔ Float Conversion — Design

**Status:** implemented.
**Date:** 2026-12-06
**Scope:** `TODO.md` language gap — explicit conversions between the six
integer types and `float`.

---

## 1. Intent

Wolin has IEEE-754 `float` arithmetic and interpolation, but no way to move a
value between an integer type and `float`. Integer conversions exist
(`toByte()` … `toUdword()`); this extends the same mechanism rather than
adding a second one.

## 2. Goals

- `integer.toFloat()` for `ubyte`, `byte`, `uword`, `word`, `udword`, `dword`.
- `float.toByte()`, `.toUbyte()`, `.toWord()`, `.toUword()`, `.toDword()`,
  `.toUdword()`.
- `float.toFloat()` is the identity conversion.
- Conversions are explicit; no implicit promotion, mixed arithmetic, or
  literal coercion rules change.
- Constant expressions fold through the conversion.
- `NaN` and out-of-range float-to-integer inputs have defined results.
- No new runtime or library dependency.

## 3. Non-goals

- No implicit integer/float mixing.
- No boolean or string conversions.
- No change to `math_int.wtk` or `math_float.wtk`; the latter simply no longer
  needs to avoid integer-to-float conversion for other work.
- No change to existing integer-to-integer conversion semantics.

## 4. Semantics

**Integer → float.** Round to nearest, ties to even, per IEEE-754, using
LLVM `sitofp` for signed sources and `uitofp` for unsigned sources. All six
integer types are accepted.

**Float → integer.** Truncate toward zero. Then, using Kotlin
`Float.toInt()`-style saturation, applied directly to the target type:

| Input | Result |
|---|---|
| `NaN` | `0` |
| value below the target minimum | target minimum |
| value above the target maximum | target maximum |
| otherwise | truncated value |

This is a deliberate choice over C/LLVM undefined behavior. It gives a
deterministic result on a fixed 6502 target. Kotlin itself saturates
`Float.toByte()`/`toShort()` at the `Int` range and then truncates; this
design saturates directly at the named target, so `300.5.toUbyte()` is `255`,
not `44`. The cost is a few compares and selects per float-to-integer
conversion.

**Same type.** `x.toFloat()` where `x` is already `float` emits no code, like
the existing same-width integer conversions.

## 5. Implementation

- `AstBuilder.buildConversion` — add `"toFloat" -> Convert(current, Types.float, Types.unit)`.
- `TypeChecker.checkConvert` — allow integer → `float`, `float` → any integer,
  and `float` → `float`; keep rejecting `bool`, `string`, `unit` and compound
  types with a clear message.
- `ExprEmitter.emitConvert`:
  - integer → float: `sitofp` / `uitofp` from the source width.
  - float → integer: clamp `NaN` and range with `fcmp` + `select`, then
    `fptosi`/`fptoui` to `i32`, then `trunc` for 8/16-bit targets.
    The 32-bit targets need an explicit max select; `2147483647.0` is not
    representable in `float`, so clamping to `2147483648.0` would poison the
    `fptosi`. Select the target's exact `MAX` after conversion.
  - `float` → `float`: no instruction.
- `ConstOps.evalConvert` — widen its result from `IntValue?` to `ConstValue?`
  and fold both directions. Round integer → float through
  `value.toFloat()` so compile-time and runtime results match. Fold
  float → integer with the same truncate/clamp rules.
- `ConstFolder` / `ConstEvaluator` — follow the widened return type.
- `../../../reference/REFERENCE.md` — update the conversions section, type table notes, and the
  diagnostic catalogue.
- Tests: sema acceptance/rejection, IR golden tests for the emitted
  instructions, and a VICE integration test covering negative, fractional,
  `NaN`, and both range ends.

## 6. Risks

- **Float32 rounding in constant folding.** `ConstValue.FloatValue` stores a
  `Double`. Conversions must round through `Float` before storing, or a
  constant and the same runtime expression can differ.
- **Out-of-range `fptosi`/`fptoui` is poison.** The clamp/select must run
  before the conversion, including the 32-bit bounds.
- **Code size.** Six saturated float → integer paths are larger than raw
  `fptosi`. Acceptable for correctness; if size becomes a problem, saturation
  can be revisited as a documented opt-out.

## 7. Decisions already made

- Compiler-side builtin, not a `math_float.wtk` function.
- Target-range saturation for float → integer.
- Existing integer-to-integer conversions stay truncating and unchecked.
