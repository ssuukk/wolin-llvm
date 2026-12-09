# Phase 3.2 — Bit Manipulation, Byte Splitting, and 32-Bit Integers Implementation Plan

**Goal:** Implement `AUDIT.md` Items 13, 14, and 15 (`~`/`inv()`, `rol`/`ror`, `.lo`/`.hi` + `uword(hi, lo)`/`udword(hi, lo)`, and `udword`/`dword`), clean up completed items in `AUDIT.md`, and update `../../../reference/REFERENCE.md`.

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-05-phase3-2-bits-and-32bit-design.md`

---

### Task 1: Add failing tests for `udword`/`dword`, `~`/`.inv()`, `rol`/`ror`, `.lo`/`.hi`, and `uword`/`udword` constructors
**Files:**
- Create: `src/test/kotlin/pl/qus/wolin/sema/UdwordAndBitOpsTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/ir/UdwordAndBitOpsIrTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/UdwordAndBitOpsItTest.kt`

- [ ] **Step 1 (Red):** Write failing tests covering:
  - Sema: `udword`/`dword` literal typing, `toUdword`/`toDword`, `~` / `.inv()` on integers (reject on `bool`/`float`), `rol`/`ror` arity & shift-count checks, `.lo`/`.hi` on 16/32-bit (reject on 8-bit & reject assignment), `uword(hi, lo)` / `udword(hi, lo)` types & `const val` folding.
  - IR: `i32` arithmetic/shifts/conversions/interp, `xor ... -1`, `llvm.fshl`/`llvm.fshr` (deduplicated `declare`), `trunc`/`lshr`, `zext`/`shl`/`or`.
  - VICE: real 6502 execution of 32-bit arithmetic + string interpolation, `~` + `.inv()`, `rol`/`ror` (1-arg, const, runtime count on 8/16/32-bit), `.lo`/`.hi`, `uword(hi, lo)`, `udword(hi, lo)`.

### Task 2: Implement 32-bit integers (`udword` / `dword`)
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstValue.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstOps.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Mangler.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/InterpRuntime.kt`

### Task 3: Implement `~` / `.inv()`, `rol` / `ror`, `.lo` / `.hi`, and `uword(hi, lo)` / `udword(hi, lo)`
**Files:**
- Modify: `src/main/antlr/KotlinLexer.g4`
- Modify: `src/main/antlr/KotlinParser.g4`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstOps.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`

### Task 4: Update `AUDIT.md`, `../../../reference/REFERENCE.md`, and run full verification
**Files:**
- Modify: `AUDIT.md`
- Modify: `../../../reference/REFERENCE.md`

- [ ] **Step 1:** Remove completed Items 11, 13, 14, and 15 from `AUDIT.md`.
- [ ] **Step 2:** Document all Phase 3.2 features and diagnostics in `../../../reference/REFERENCE.md`.
- [ ] **Step 3:** Run full `./gradlew test` and `make clean && make`.
