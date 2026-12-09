# Phase 3.1 — CPU Registers, Flags, and ROM Interop Implementation Plan

**Goal:** Implement `AUDIT.md` Item 11: `CPU.XY`/`CPU.AX` and `bool^CPU.C` parameters on fixed-address functions, `out` parameters for multi-result ROM calls, and local read-only `val` bindings for `CPU.A/X/Y/AX/XY/C/I/N/Z/V`.

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-05-phase3-1-cpu-rom-interop-design.md`

---

### Task 1: Add `out` parameter AST & builder support + Sema rules for Item 11
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Mangler.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/FixedAddressFunctionTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/CpuFlagVarTest.kt`

- [ ] **Step 1 (Red):** Add failing sema tests in `FixedAddressFunctionTest` for:
  - `uword^CPU.XY` and `uword^CPU.AX` parameters accepted; `word^CPU.XY` and `ubyte^CPU.XY` rejected; conflicting pair+single (`a: ubyte^CPU.A, b: uword^CPU.AX`) rejected.
  - `bool^CPU.C` parameter accepted; `bool^CPU.A` and duplicate `CPU.C` parameter rejected.
  - `out` parameters on fixed-address functions (`ubyte^CPU.Y`, `uword^CPU.XY`, `bool^CPU.C/N/Z/V`) accepted; `out` on regular functions rejected; passing `val`/`const`/literal/`CPU.C` var to `out` rejected; duplicate output register rejected.
  - Local `val` CPU bindings (`val y: ubyte^CPU.Y`, `val w: uword^CPU.XY`, `val n: bool^CPU.N`, `val z: bool^CPU.Z`, `val v: bool^CPU.V`, `val c: bool^CPU.C`) accepted without `=`; `val` with `=` rejected; global `val` on `CPU.*` rejected.
- [ ] **Step 2 (Green):** Implement `Ast.Param(isOut)`, `AstBuilder.buildParam`, `Mangler.signatureTag` (`out_` prefix), and `TypeChecker` checks (`checkFixedAddressFunction`, `rejectCpuRegisterVariable`, `checkCallArgs`, `resolveOverload`).
- [ ] **Step 3 (Verify):** Run `./gradlew test --tests pl.qus.wolin.sema.FixedAddressFunctionTest --tests pl.qus.wolin.ir.CpuFlagVarTest`.

### Task 2: Codegen for `CPU.V`, local `val` CPU bindings, `CPU.XY`/`CPU.AX`/`CPU.C` params, and `out` params
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/CpuAccessors.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExternalCalls.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/CpuAccessorTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/ExternalCallTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/CpuFlagVarTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/RomCallTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/CpuRegisterTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/CpuFlagVarTest.kt`

- [ ] **Step 1 (Red):** Add failing IR and VICE tests for:
  - `CpuAccessors.flagMask("CPU.V") == 0x40` and local `val n: bool^CPU.N` / `val v: bool^CPU.V` / `val y: ubyte^CPU.Y` IR + VICE execution after `asm(...)`.
  - `ExternalCalls` pair inputs (`CPU.AX`/`CPU.XY`), `preInsn` (`sec`/`clc`), multi-output register + flag capture (free register `php/pla` and 3-register+flag stack capture).
  - VICE tests for:
    - `setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)` verifying `$B7` (length) and `$BB/$BC` (name pointer) in C64 zero page!
    - Dual-mode `membot^0xff9c(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY` and `plot^0xfff0(get: bool^CPU.C, x: ubyte^CPU.X, y: ubyte^CPU.Y): uword^CPU.XY` (testing both `set` and `read` via `bool^CPU.C`!).
    - Multi-result `rdtim^0xffde(out lo: ubyte^CPU.Y): uword^CPU.AX` and `chkin`-style `(A, out err: bool^CPU.C)` in VICE!
- [ ] **Step 2 (Green):** Implement `CpuAccessors.flagMask("CPU.V")`, `StmtEmitter` local `val` capture, `ExternalCalls` multi-output + flag capture, `ModuleEmitter.emitFixedFunction` (`CPU.C` branch, pair split, `out` `store volatile`), and `ExprEmitter.lvaluePtr` for `out` args.
- [ ] **Step 3 (Verify):** Run targeted IR + VICE tests.

### Task 3: Update `stdlib/c64/kernal.wtk`, `../../../reference/REFERENCE.md`, and run full verification
**Files:**
- Modify: `stdlib/c64/kernal.wtk`
- Modify: `../../../reference/REFERENCE.md`

- [ ] **Step 1:** Update `stdlib/c64/kernal.wtk` declarations for `setnam`, `chkin`, `chkout`, `membot`, `memtop`, `plot`, and `rdtim`.
- [ ] **Step 2:** Update `../../../reference/REFERENCE.md` (`### CPU registers`, `### ROM calls`, `## Diagnostics`).
- [ ] **Step 3:** Run full `./gradlew test` and `make clean && make`.
