# Phase 3.5 — Counted `for` Loops Implementation Plan

**Goal:** Implement `AUDIT.md` Item 18 (counted `for (i in a..b)` / `until` / `downTo` / `step` with safe inclusive end-bound handling), remove Item 18 from `AUDIT.md`, and update `../../../reference/REFERENCE.md`.

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-06-phase3-5-for-loops-design.md`

---

### Task 1: Add failing tests (Red) for `for` loops
**Files:**
- Create: `src/test/kotlin/pl/qus/wolin/sema/ForLoopTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/ir/ForLoopIrTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/UnsupportedTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/ConstEvaluatorTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/ControlFlowTest.kt`

- [ ] **Step 1 (Red):** Add sema, IR, CTFE, and VICE integration tests covering:
  - Sema (`ForLoopTest`):
    - `for (i in 0..10)`, `0 until 10`, `10 downTo 0`, `step 2`, explicit `: uword` / `: byte`, inferred types (`0..255` -> `ubyte`, `0..256` -> `uword`, `-5..5` -> `byte`, `1000 downTo 0` -> `uword`), single-statement body without braces, empty body, parenthesized range `(0..10) step 2`.
    - Outer-scope evaluation of bounds (`var i: ubyte = 5; for (i in 0..i) { ... }`), `i` out of scope after loop, `i` read-only (`i = 1` / `i++` rejected).
    - Rejection of non-integer loop variable type, fixed-address loop variable, mismatched bound types, constant `step <= 0`, non-range `for` target, annotations/destructuring in `for`, standalone range outside `for`.
    - Labelled/unlabelled `break` & `continue` inside `for`, `for` inside `naked interrupt` rejected (uses stack), `for` inside trait default method (`AstCopy`) and lambda (`walkBodyVarRefs`).
  - IR (`ForLoopIrTest`):
    - `for (i in 0..255)` emits `icmp eq i8` (no wraparound `255 + 1`).
    - `for (i in 0..255 step 2)` emits unsigned remaining-distance check (`sub` + `icmp uge`).
    - `for (i in 10 downTo 0)` emits `icmp eq i8` / `sub i8 ..., 1`.
    - `for (i in 0 until 10)` emits `icmp ult`.
  - CTFE (`ConstEvaluatorTest`):
    - `{ n -> var s: uword = 0; for (k in 0..n) { s = s + k.toUword() }; s }` evaluates at compile time.
  - VICE (`ControlFlowTest`):
    - `for (i in 0..255)` runs all 256 iterations on `ubyte` and terminates (sum/count check).
    - `for (i in 0..65535)` / `for (i: uword in 65530..65535)` terminates cleanly.
    - `for (i in 10 downTo 0)` runs 11 iterations and terminates without `0 - 1` wraparound.
    - `for (i in 0 until 5)`, `for (i in 0..255 step 2)`, `for (i in 250..255 step 10)`, `for (i in 5 downTo 0 step 2)`, empty ranges (`5..3`, `5 until 5`, `3 downTo 5`).
    - Signed `byte` boundaries (`for (i: byte in 120..127 step 10)`, `for (i: byte in -120 downTo -128 step 10)`).
    - `continue` (still advances loop counter!), `break`, nested `for` loops, runtime `step` (including runtime `step == 0` guard).

### Task 2: Update AST, `AstCopy`, and `AstBuilder`
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`

- [ ] **Step 1:** Add `ForKind` and `ForStmt` to `Ast.kt` (with typealias).
- [ ] **Step 2:** Handle `ForStmt` in `AstCopy.kt`.
- [ ] **Step 3:** Implement `AstBuilder.buildFor` and range extraction for `..`, `until`, `downTo`, optional `step`.

### Task 3: Implement `TypeChecker`, `ConstEvaluator`, `StmtEmitter`, and `ModuleEmitter`
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstEvaluator.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`

- [ ] **Step 1:** Implement `TypeChecker.checkFor` and update `walkBodyVarRefs`, `containsLocalDecl`, `visitLabelStmts`.
- [ ] **Step 2:** Implement `ConstEvaluator.evalFor`.
- [ ] **Step 3:** Update `StmtEmitter` (`forVarSlots`, `forEndSlots`, `forStepSlots`, `emitFor`, `collectLocalDecls`, `collectTraitCellsIn`, `collectLabelNamesIn`) and `ModuleEmitter` (`collectStmtVarRefs`, `usesStack`, `containsReturnStmt`, `containsBreak`).

### Task 4: Update `UnsupportedTest.kt`, `AUDIT.md`, `../../../reference/REFERENCE.md`, and run full verification
**Files:**
- Modify: `src/test/kotlin/pl/qus/wolin/sema/UnsupportedTest.kt`
- Modify: `AUDIT.md`
- Modify: `../../../reference/REFERENCE.md`

- [ ] **Step 1:** Update `UnsupportedTest.kt` so supported `for` loops stay supported and unsupported `for` variants stay rejected.
- [ ] **Step 2:** Remove Item 18 from `AUDIT.md`.
- [ ] **Step 3:** Document `for` loops (`..`, `until`, `downTo`, `step`, `: Type`, safe end-bound semantics, diagnostics) in `../../../reference/REFERENCE.md`.
- [ ] **Step 4:** Run full `./gradlew test --offline` and `make clean && make` to verify everything passes.
