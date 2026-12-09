# Phase 1 — Hardware Correctness & Optimizer Safety Implementation Plan

**Goal:** Fix all four Phase 1 hardware-correctness hazards from `AUDIT.md`: volatile fixed-address array accesses, array element `++`/`--` write-back, the `volatile` variable modifier, and `interrupt fun` attribute/trampoline handling for `return@<addr>` and mixed `return`.

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-05-phase1-hardware-correctness-design.md`

---

### Task 1: Volatile fixed-address arrays & array-element `++`/`--` write-back

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify/Extend: `src/test/kotlin/pl/qus/wolin/ir/ArrayInitIrTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt`, `src/test/kotlin/pl/qus/wolin/sema/ValTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/ArrayIncDecTest.kt`

- [ ] **Step 1 (Red):** Add failing IR tests in `ArrayInitIrTest` and `StructIrTest` asserting `load volatile` / `store volatile` for fixed-address array read/write/compound-assign, fixed-address struct array field read/write, and `arr[i]++` / `++arr[i]` write-back (with `volatile` for fixed arrays). Add failing sema test in `ValTest` for `s[i]++` on a `string`.
- [ ] **Step 2 (Green):**
  - Rename `isFixedStorage` -> `isVolatileStorage` in `ExprEmitter.kt`, propagate to `emitArrayAccess` and `emitAssign` (`ArrayAccess`).
  - Add `operand is ArrayAccess` branch to `ExprEmitter.emitIncDec` computing GEP once, loading/storing with `volatile` when `isVolatileStorage(operand.array)`, and returning old/new value.
  - Reject `ArrayAccess` on non-array (e.g. `string`) in `TypeChecker.rejectUpdate`.
- [ ] **Step 3 (Verify):** Run targeted tests + VICE integration test (`ArrayIncDecTest`) confirming `arr[i]++`, `++arr[i]`, `arr[i]--`, side-effecting index `arr[i++]++`, and fixed-address array `++` work on 6502.

### Task 2: Add `volatile` modifier for variables

**Files:**
- Modify: `src/main/antlr/KotlinLexer.g4`, `src/main/antlr/KotlinParser.g4`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Scope.kt`, `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`, `src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/VolatileTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/VolatileIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/VolatileItTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/UnsupportedTest.kt`

- [ ] **Step 1 (Red):** Write failing sema tests (`VolatileTest`) for `volatile var`, `volatile val` rejection, `const volatile` rejection, `volatile fun` rejection, and `volatile` as identifier (soft keyword), plus IR tests (`VolatileIrTest`) for `load volatile` / `store volatile` on global, local, array, and struct field `volatile var`.
- [ ] **Step 2 (Green):**
  - Add `VOLATILE` / `Inside_VOLATILE` to `KotlinLexer.g4` and `propertyModifier` + `simpleIdentifier` in `KotlinParser.g4`.
  - Add `isVolatile` to `GlobalDecl`, `LocalDecl`, `Symbol.DataSymbol`, `VarStorage.Global`, `VarStorage.Local`.
  - Update `AstBuilder.checkPropertyModifiers`, `ImportResolver`, `TypeChecker`, `StmtEmitter`, `GlobalInitEmitter`, `ExprEmitter`.
- [ ] **Step 3 (Verify):** Run `VolatileTest`, `VolatileIrTest`, `UnsupportedTest`, and `VolatileItTest` (VICE test with `while (!flag) {}` updated by `interrupt fun`).

### Task 3: Fix `interrupt fun` attribute and trampoline for `return@<addr>` & mixed `return`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/IrBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/GoldenIrTest.kt`
- Modify/Extend: `src/test/kotlin/pl/qus/wolin/it/InterruptTest.kt`, `src/test/kotlin/pl/qus/wolin/it/ReturnAtTest.kt`

- [ ] **Step 1 (Red):** Update `GoldenIrTest` and add IR tests for:
  - `interrupt fun` with `return@0xea31` emits a `naked` wrapper jumping to an `"interrupt"` `__body` and exiting at `jmp $ea31`.
  - `interrupt fun` mixing `return` / fall-through and `return@0xea31` emits `@...__irq_target` dispatch with `rti` (never `rts`) and `jmp $ea31`.
  - `interrupt fun` with multiple `return@<addr>` targets dispatches to each address.
- [ ] **Step 2 (Green):**
  - Add `"naked"` to `IrBuilder.KEYWORD_ATTRIBUTES`.
  - Add IRQ exit-target context in `StmtEmitter` so inside `__body`, `ReturnStmt`, fall-through, and `ReturnAtAddress` write the exit index (when dispatch is active) and emit `ret void`.
  - Emit the `"interrupt"` `__body` + `"naked"` trampoline + optional `internal global i8 0` dispatch target in `ModuleEmitter`.
- [ ] **Step 3 (Verify):** Run `GoldenIrTest`, `InterruptTest` (including a VICE test verifying `$0314` handler with `return@0xea31` + helper call preserves `main()`'s `__rc*` state, and a mixed `return` / `return@` test), `ReturnAtTest`, and build `examples/raster_irq.prg`.

### Task 4: Documentation & full test verification

**Files:**
- Modify: `../../../reference/REFERENCE.md`, `AUDIT.md` (status note if desired — wait: leave `AUDIT.md` untouched unless asked, update `../../../reference/REFERENCE.md`!)

- [ ] **Step 1:** Update `../../../reference/REFERENCE.md` to document `volatile var`, volatile fixed-address array accesses, array `++`/`--`, and the fixed `interrupt fun` `return` / `return@<addr>` behavior + new diagnostics.
- [ ] **Step 2:** Run `make` to rebuild all `examples/*.prg` and `./gradlew test` for the full test suite.
