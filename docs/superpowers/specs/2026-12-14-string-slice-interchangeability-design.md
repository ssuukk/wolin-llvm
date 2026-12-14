# `string` / `ubyte[]` Interchangeability & Read-Only/Volatile Slices — Design

**Status:** approved by user.
**Date:** 2026-12-14.
**Scope:** Make `string` implicitly assignable to read-only `ubyte[]` views, split `T[]` into read-only (`T[]`) vs mutable (`var T[]`) and non-volatile (`T[]`) vs `volatile T[]`, extend `slice` and string interpolation, and collapse duplicate `string`/`ubyte[]` overloads across `stdlib/`.

---

## 1. Intent

`string` and `ubyte[]` already share the exact same 2-byte `ptr` representation in LLVM IR, index to `ubyte`, and produce identical addresses via `addrOf(...)`. Keeping them incompatible forced **51 duplicate functions/methods** across `stdlib/` (`string.kt`: 34, `meatloaf.kt`: 9, `file.kt`: 4, `stream.kt`: 2, `screen.kt`: 1, `json.kt`: 1) and duplicated 6502 machine code in real binaries (e.g., `openai_client.prg` links both `sendPairCmd` [746 B] and `sendPairBufCmd` [592 B]).

An earlier attempt to forward `string` overloads through `strBytes(s)` regressed binary size because `isSlice` unconditionally forced `volatile` on every byte load/store, blocking LLVM CSE and loop optimization.

## 2. Semantics

### 2.1 Read-Only vs Mutable Unsized Views (`T[]` vs `var T[]`)
Mirrors Wolin's borrowed-view convention (`T^` read-only, `var T^` mutable):
- **Parameters:**
  - `buf: T[]` — **read-only** unsized view (`isReadOnlyElements = true`). Element writes (`buf[i] = ...`, `buf[i]++`, `buf[i].field = ...`) and passing to `var T[]`, `out`, or `var T^` are compile errors.
  - `var buf: T[]` — **mutable** unsized view. Accepts mutable `T[N]`, `var T[]`, and `slice(mutableArr, ...)`. Rejects `string`, `const val` arrays, `val` struct array fields, read-only `T[]` parameters, `val` local slice views, `strBytes(...)`, and `slice(...)` of any read-only source.
- **Local slice views:**
  - `val v: T[] = expr` — read-only view over `expr` (`isReadOnlyElements = true`).
  - `var v: T[] = expr` — mutable view over `expr` (rejects read-only sources such as `string`, `const val` arrays, read-only slices).

### 2.2 Implicit `string` → Read-Only `ubyte[]`
- `Types.string` is implicitly assignable to a read-only `ubyte[]` view (`assignableTo(Types.string, Types.slice(Types.ubyte)) == true`), with zero emitted instructions.
- Overload resolution prefers exact `string` matches (`matchesExact`) over contextual `ubyte[]` matches (`matchesContextual`), just as fixed-size arrays prefer exact sized overloads over `T[]`.
- `string` is rejected where a mutable `var ubyte[]` is required, protecting `.rodata` (`private unnamed_addr constant`) from writes.
- `strBytes(s)` remains valid as a zero-cost read-only `ubyte[]` view for backward compatibility.

### 2.3 Explicit `volatile` on Unsized Views (`volatile T[]` / `volatile var T[]`)
- Unsized views `T[]` / `var T[]` are **non-volatile by default**, so text/RAM loops compile to normal `load`/`store` instructions that LLVM-MOS optimizes identically to `string`.
- Parameters may carry `volatile` (`volatile buf: T[]`, `volatile var buf: T[]`), and local mutable slices may be `volatile var v: T[] = ...`.
- Passing a fixed-address array (`^0xADDR`), a `volatile` array, a `volatile struct` array, or a `volatile` slice (or `slice(...)` thereof) to a **non-volatile** `T[]` parameter or assigning it to a non-volatile `var T[]` local is rejected at compile time.
- A `volatile T[]` parameter accepts both volatile/hardware arrays and ordinary RAM arrays (and `string` when read-only `volatile ubyte[]`).
- A `val` local slice (`val v: T[] = expr`) inherits `isVolatile` from `expr` because it cannot be rebound.

### 2.4 `slice` and String Interpolation
- `slice(s, offset)` accepts `string` in addition to arrays, yielding a read-only, non-volatile `ubyte[]` view.
- String templates (`"hello ${buf}"`) accept non-volatile `ubyte[]` and `ubyte[...]` (reusing `__wolin_interp_append_string`, bounded by the 256-byte static interpolation buffer). Volatile/hardware byte arrays are rejected in templates.

## 3. Stdlib Consolidation

- Add `var` to mutating `ubyte[]` parameters (`strCopy`, `strTrim`, `readBytes`, `inputLine`, etc.).
- Collapse all 51 duplicate `string`/`ubyte[]` declarations across `stdlib/wolin/string.kt`, `stdlib/c64/io/stream.kt`, `stdlib/c64/io/file.kt`, `stdlib/c64/io/meatloaf.kt`, `stdlib/wolin/screen.kt`, and `stdlib/util/json.kt` using `maxLen: uword = 0xffff`.
- In `HttpClient` (`meatloaf.kt`), keep NUL-terminated text (`body(text: ubyte[], maxLen: uword = 0xffff, append: bool = false)`) distinct from raw binary (`bodyBytes(buf: ubyte[], len: uword, append: bool = false)`).

## 4. Measured Results (2026-12-14)

| Example | Baseline `.text` | After `.text` | Δ `.text` | Baseline `.prg` | After `.prg` | Δ `.prg` |
|---|---|---|---|---|---|---|
| `examples/openai_client.prg` | `0x3a1d` (14,877 B) | `0x3463` (13,411 B) | **−1,466 B (−9.9%)** | 15,777 B | 14,544 B | **−1,233 B (−7.8%)** |
| `examples/io_streams.prg` | `0x291e` (10,526 B) | `0x27ff` (10,239 B) | **−287 B (−2.7%)** | 10,701 B | 10,500 B | **−201 B (−1.9%)** |
| `examples/slices_and_mem.prg` | `0x0822` (2,082 B) | `0x0818` (2,072 B) | **−10 B** | 2,143 B | 2,133 B | **−10 B** |
| `examples/hires.prg` | `0x0a6a` (2,666 B) | `0x0a6a` (2,666 B) | 0 B | 3,104 B | 3,104 B | 0 B |
| `examples/pinball.prg` | `0x551c` (21,788 B) | `0x551c` (21,788 B) | 0 B | 26,094 B | 26,094 B | 0 B |

*(Note: marking `isSpace`, `strToWord`, `strToUword`, and `print` `noinline` also prevented LLVM-MOS LTO from unrolling constant-`maxLen` `isSpace` loops into 1,184 B of `.rodata` jump tables in `openai_client.prg`.)*
