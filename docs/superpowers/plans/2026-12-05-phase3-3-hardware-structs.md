# Phase 3.3 — Hardware-Map Struct Ergonomics Implementation Plan

**Goal:** Implement `AUDIT.md` Item 16 (`val` struct fields, `@offset(N)` / `pad(N)` layout controls, and `volatile struct` separation from ordinary RAM `impl` methods), remove Item 16 from `AUDIT.md`, and update `../../../reference/REFERENCE.md`.

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-05-phase3-3-hardware-structs-design.md`

---

### Task 1: Add failing tests for `val` fields, `@offset`/`pad`, and `volatile struct` separation
**Files:**
- Modify: `src/test/kotlin/pl/qus/wolin/parser/StructGrammarTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/HardwareStructTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/ir/HardwareStructIrTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/HardwareStructItTest.kt`

- [ ] **Step 1 (Red):** Write failing parser, sema, IR, and VICE tests covering:
  - Grammar: `volatile struct`, `val` fields, `@offset(0x1e)`, `pad(4)`.
  - Sema: `val` fields readable & initialized, writes/`++`/`--`/`out` rejected (direct, nested, array field, `this`), `const val` field rejected; `@offset(N)` valid gaps & backwards-offset / bad-arg / non-field errors; `pad(N)` gaps, trailing stride, invalid count, `pad` identifier preserved; `volatile struct` modifier.
  - IR: `@offset`/`pad` GEP offsets and blob strides, `val` field default stores, ordinary `struct` `impl` methods emit non-volatile `load`/`store` on `this`, `volatile struct` `impl` methods and field accesses emit `load volatile`/`store volatile`.
  - VICE: real 6502 execution of a `volatile struct` hardware map with `val` read-only field, `@offset`, `pad`, and `impl` method; `val` field default init; ordinary `struct` `impl` methods under `-O2`.

### Task 2: Implement grammar, AST, and AstBuilder support
**Files:**
- Modify: `src/main/antlr/KotlinParser.g4`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`

- [ ] **Step 1:** Extend `structDeclaration` with `modifierList?` and `structBody` with `structMember` (`propertyDeclaration | structPad`) in `KotlinParser.g4`.
- [ ] **Step 2:** Add `StructMember` (`Field`, `Pad`), `StructDecl.isVolatile`, `StructDecl.members`, and `GlobalDecl.offset` in `Ast.kt`.
- [ ] **Step 3:** Parse `@offset(N)`, `volatile struct`, and `pad(N)` in `AstBuilder.kt` with full validation.

### Task 3: Implement semantic layout and `val`-field immutability checks
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`

- [ ] **Step 1:** Update `prepareStruct` to process `decl.members` (`Pad` and `Field` with `@offset`), allow `val` fields, and reject `const` fields.
- [ ] **Step 2:** Add `valFieldOf` and enforce read-only `val` fields in `checkAssign`, `rejectUpdate`, and `checkOutArgument`.

### Task 4: Implement `volatile struct` IR separation
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`

- [ ] **Step 1:** Update `ExprEmitter.isVolatileStorage` so `ThisRef` checks `structOf(expr.type).isVolatile`, `MemberAccess` checks `expr.owner?.isVolatile == true`, and `VarRef` propagates `struct.isVolatile`.
- [ ] **Step 2:** Propagate `decl.isVolatile` through `emitStructDefaults`, `emitArrayStructDefaults`, `GlobalInitEmitter`, and `StmtEmitter`.

### Task 5: Update `AUDIT.md`, `../../../reference/REFERENCE.md`, and run full verification
**Files:**
- Modify: `AUDIT.md`
- Modify: `../../../reference/REFERENCE.md`

- [ ] **Step 1:** Remove completed Item 16 from `AUDIT.md`.
- [ ] **Step 2:** Document `val` struct fields, `@offset(N)`, `pad(N)`, `volatile struct`, non-volatile `this` optimization, and new diagnostics in `../../../reference/REFERENCE.md`.
- [ ] **Step 3:** Run full `./gradlew test` and `make clean && make`.
