# Wolin C64 / Low-Level Hardware Audit

Audit of Wolin's current language surface, semantic checker, and LLVM-IR emitter for gaps that hinder low-level, close-to-hardware Commodore 64 (6502/6510) programming.

This document complements [TODO.md](TODO.md): `TODO.md` tracks Kotlin-parity features (trait hierarchy, downcasting, generics, exceptions, classes, closures), whereas this audit focuses on **correctness hazards, hardware register access, CPU/ROM interop, memory layout, and bit-level ergonomics**.

---

## Implementation Roadmap (Prioritized)

### Phase 3 — Finish CPU/ROM Interop, Bit Ops & Hardware Ergonomics
1. **`CPU.XY` / `CPU.AX` and `CPU.C` parameters, multi-register ROM returns, and `CPU.N`/`CPU.Z`/`CPU.V` access** (Item 11).
2. **Bitwise NOT (`~`), bit rotation (`rol`/`ror`), `lo`/`hi` byte splitting/joining, and 32-bit integers (`udword`/`dword`)** (Items 13, 14, 15).
3. **Hardware-map struct ergonomics (`val` read-only fields, explicit offsets/padding, non-volatile `this` separation), `const val` expressions, `enum` bitmask/word support, and `for` loops** (Items 16, 17, 18).

---

## Detailed Findings

### 3. CPU Registers, Flags, and ROM Interop

#### 11. Incomplete `CPU.*` register & flag support for KERNAL/ROM calls
- **Current state:**
  - `checkFixedAddressFunction` (`TypeChecker.kt:1200-1210`) rejects register pairs (`CPU.XY`, `CPU.AX`) on parameters. As a result, `stdlib/c64/kernal.wtk:24-26` declares `setnam^0xffbd()` with **zero parameters** instead of `(len: ubyte^CPU.A, name: uword^CPU.XY)` (even the original corpus in `src/test/resources/corpus/misc.ktk:30` had `name: word^CPU.XY`).
  - Dual-mode KERNAL routines (`MEMBOT`, `MEMTOP`, `PLOT` in `kernal.wtk:12-13`) select read vs. set using Carry (`CPU.C`) on entry, which cannot be passed as a parameter (and setting `bool^CPU.C` beforehand has no data-flow dependency with the `jsr`).
  - `rejectCpuRegisterVariable` (`TypeChecker.kt:1263-1281`) forbids `CPU.A`/`X`/`Y`/`AX`/`XY` variables, and functions return at most one register/pair or `CPU.C`. Multi-result KERNAL routines lose results (`RDTIM` drops `Y` in `kernal.wtk:136-139`; `CHKIN`/`CHKOUT` drop Carry error status in `kernal.wtk:43-50`).
  - `CpuAccessors.flagMask` (`CpuAccessors.kt:124-130`) already defines `CPU.N` and `CPU.Z`, and 6502 also has `V` (`0x40`, set by `BIT` / arithmetic overflow), yet `rejectCpuRegisterVariable` (`TypeChecker.kt:1270`) rejects everything except `CPU.C` and `CPU.I`.
- **Implementation notes:**
  - Allow `CPU.XY` and `CPU.AX` on fixed-address function parameters (emitting low/high byte constraints `x,y` / `a,x` in `ExternalCalls`).
  - Allow `bool^CPU.C` as a fixed-address function parameter (emitting `sec`/`clc` immediately before `jsr` inside the wrapper, or `clc` when `false`).
  - Support multi-return or out-register bindings for ROM calls (or safe post-call capture inside the wrapper before LLVM touches registers).

---

### 4. Bit Manipulation, Integer Widths, and Register-Map Ergonomics

#### 13. No bitwise NOT (`~` / `inv()`) or bit rotation (`rol` / `ror`)
- **Current state:** `AstBuilder.buildPrefix` (`AstBuilder.kt:583-590`) supports `+`, `-`, `!` (`bool`-only), `++`, `--`. There is no bitwise complement operator (`~`) or rotate (`rol`/`ror`).
- **C64 impact:** Inverting active-low CIA joystick/keyboard bits or computing inverted masks in expressions (`reg & ~MASK`) forces `x xor 0xff`; scrolling bitmaps, CRC/LFSR PRNGs, and multi-byte shifts lack `rol`/`ror`.
- **Implementation notes:** Add unary `~` (or `.inv()`) lowering to `xor <ty> %v, -1`, and `rol`/`ror` intrinsics or infix operators (lowering to LLVM `llvm.fshl` / `llvm.fshr` or 1-bit carry-rotate).

#### 14. No `lo` / `hi` byte extraction or 16-bit `(hi, lo)` construction
- **Current state:** Splitting a `uword` into two bytes for SID/CIA/VIC registers requires `(x & 0xff).toUbyte()` and `(x ushr 8).toUbyte()`; joining requires `(hi.toUword() shl 8) | lo.toUword()`, and `1 shl 8` fails because shifts do not widen (`REFERENCE.md:1173`).
- **Implementation notes:** Provide `.lo` / `.hi` (or `lo(w)` / `hi(w)` and `uword(hi, lo)` / `makeUword(hi, lo)`) lowering cleanly to `trunc` / `lshr 8` + `zext`/`or` (and constant-folded in `ConstFolder`).

#### 15. No 32-bit integer type (`udword` / `dword`) or carry-chained math
- **Current state:** Largest integer is 16-bit (`uword`/`word`); the only 32-bit numeric type is IEEE-754 `float` (~3.5 KB soft-float runtime).
- **C64 impact:** 24/32-bit scores, `RDTIM` 24-bit jiffy timestamps, SID frequency phase accumulators, and fast 16.16/24.8 fixed-point math cannot use integer arithmetic without manual multi-word carry logic (and `CPU.C` isn't preserved across expressions).
- **Implementation notes:** Add `udword` / `dword` (`i32` in LLVM-MOS, which already supports `i32` natively via soft-32-bit instructions) or carry-aware add/sub intrinsics.

#### 16. Hardware-map `struct` limitations
- **Current state:**
  - `TypeChecker.prepareStruct` (`TypeChecker.kt:278-283`) rejects `val` fields and per-field fixed addresses/offsets.
  - `ExprEmitter.isFixedStorage` (`ExprEmitter.kt:867`) marks **every** field access through `this` in `impl` methods as `volatile`, even for ordinary software structs.
- **C64 impact:**
  - Modeling VIC-II (`$D000`), SID (`$D400`), or CIA (`$DC00`/`$DD00`) as typed structs (`var sidVoices: SidVoice[3]^0xd400`, `var cia1: Cia^0xdc00`, `var cia2: Cia^0xdd00`) cannot mark read-only registers (`$D01E`, `$D01F`, `$D419`–`$D41C`) as `val`, nor skip reserved/gap bytes without dummy fields.
  - Ordinary software structs suffer unnecessary `volatile` loads/stores inside all `impl` methods.
- **Implementation notes:** Allow `val` fields on structs (read-only through normal code; zero-init/defaults still apply at construction), allow explicit field offset/padding syntax (`@offset(0x1e)` or `pad(N)`), and consider separating hardware/volatile structs from ordinary RAM structs so non-hardware `impl` methods retain normal optimization.

#### 17. `const val` constant expressions and `enum` limitations
- **Current state:**
  - Scalar `const val` only accepts a single literal (`AstBuilder.kt:103-107`, `constInit`), rejecting expressions like `const val BORDER = VIC_BASE + 0x20` even though `ConstFolder` already folds expressions for `var` globals.
  - `enum` entries only accept `0..255` integer literals (`AstBuilder.kt:229-234`), preventing `uword` register/address enums or combined bitmask entries (`BOTH = SPRITE0 | SPRITE1`).
- **Implementation notes:** Route scalar `const val` initialisers through `ConstFolder.fold` (after checking constant-only dependencies), and allow constant expressions (and optionally `uword`-typed enums) in `enum`.

#### 18. No `for` loop for tight hardware/screen loops
- **Current state:** `for` loops are rejected (`AstBuilder.kt:796`).
- **C64 impact:** Every hardware fill/copy loop (40 columns, 25 rows, 8 sprites, 256-byte pages—where `while (i <= 255)` on `ubyte` is an easy infinite-loop bug) must be written manually with `while`.
- **Implementation notes:** Implement counted `for (i in a..b)` / `for (i in a until b)` / `downTo` / `step` with safe inclusive end-bound handling on `ubyte` (`255`) and `uword` (`65535`).
