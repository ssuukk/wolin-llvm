# Integer ↔ Float Conversion Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add explicit `int.toFloat()` and `float.toIntType()` conversions, with Kotlin-compatible truncation and saturation.

**Architecture:** Extend the existing compiler-side `Convert` node. `AstBuilder` adds the `toFloat` name; the checker admits integer/float pairs; the emitter lowers to LLVM `sitofp`/`uitofp` and a clamp-then-`fptosi`/`fptoui` sequence; constant folding mirrors the same rules.

**Tech Stack:** Kotlin, ANTLR, LLVM IR, LLVM-MOS compiler-rt, JUnit 5, VICE.

**Spec:** `docs/superpowers/specs/2026-12-06-int-float-conversion-design.md`

## Global Constraints

- No implicit promotion or literal coercion change.
- `float` is IEEE-754 single precision.
- Float → integer truncates toward zero, `NaN` → `0`, out-of-range saturates to the target bound.
- Integer → float rounds to nearest, ties to even.
- No new runtime or library dependency; compiler-rt is already linked.

## Review Focus

- `NaN`, `+Infinity` and `-Infinity` must not reach `fptosi`/`fptoui`.
- 32-bit saturation must return the exact `INT_MAX`/`UINT_MAX`; the float clamp value is not the maximum.
- Compile-time folding must round through `Float`, or constants and runtime disagree.
- Narrowing after float → integer must preserve the saturated bound, not wrap it.
- Existing integer conversions must keep truncating/wrapping with no range check.

---

### Task 1: Parser and checker

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`buildConversion`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`checkConvert`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/TypeCheckerTest.kt`

**Interfaces:**
- Produces: `Convert(value, Types.float, Types.unit)` for `.toFloat()`; `checkConvert` returns the target type for integer ↔ float and float ↔ float.

- [x] Step 1: Add tests for `.toFloat()`, `float.toByte()`, and `float.toFloat()` type results; keep bool/string rejection.
- [x] Step 2: Run the tests; expect failure on the new cases.
- [x] Step 3: Map `"toFloat"` in `buildConversion`; allow integer or float operands when the target is integer or float.
- [x] Step 4: Run the tests; expect PASS.

### Task 2: IR emission

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`emitConvert`, helpers)
- Test: `src/test/kotlin/pl/qus/wolin/ir/GoldenIrTest.kt`

**Interfaces:**
- Consumes: `Convert` target/source types.
- Produces: `sitofp`/`uitofp` for integer → float; clamp + `fptosi`/`fptoui` + optional `trunc` for float → integer; identity for float → float.

- [x] Step 1: Add IR tests asserting `sitofp i8`, `uitofp i8`, `fcmp uno float`, `fptosi`, `fptoui`, and `trunc i32`.
- [x] Step 2: Run them; expect failure.
- [x] Step 3: Implement the emission paths, using exact clamp constants and a post-conversion max select for 32-bit targets.
- [x] Step 4: Run them; expect PASS.

### Task 3: Constant folding

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstOps.kt` (`evalConvert`)
- Test: `src/test/kotlin/pl/qus/wolin/ir/GoldenIrTest.kt`, `src/test/kotlin/pl/qus/wolin/sema/ConstEvaluatorTest.kt`

**Interfaces:**
- Produces: `evalConvert(value: ConstValue, to: WolinType): ConstValue?` folding both directions.

- [x] Step 1: Add tests for a folded `int.toFloat()` global and a folded `float.toByte()` global, including out-of-range values.
- [x] Step 2: Run them; expect failure.
- [x] Step 3: Implement folding with `Float` rounding and the same truncate/saturate rules.
- [x] Step 4: Run them; expect PASS.

### Task 4: Documentation and integration

**Files:**
- Modify: `../../../reference/REFERENCE.md`
- Test: `src/test/kotlin/pl/qus/wolin/it/SignedByteTest.kt` or a new `IntFloatConversionTest.kt`

- [x] Step 1: Add a VICE test for fractional truncation, negative saturation, `NaN`, and a 32-bit bound.
- [x] Step 2: Update `../../../reference/REFERENCE.md` conversions, type notes, and diagnostic catalogue.
- [x] Step 3: Run the focused tests and the project's check task.
