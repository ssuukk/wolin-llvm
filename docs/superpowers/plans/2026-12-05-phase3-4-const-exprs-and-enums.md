# Phase 3.4 — `const val` Constant Expressions & Typed/Expression Enums Implementation Plan

**Goal:** Implement `AUDIT.md` Item 17 (constant expressions in scalar `const val`, constant expressions and optional integer underlying types like `: uword` in `enum`), remove Item 17 from `AUDIT.md`, and update `../../../reference/REFERENCE.md`.

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-05-phase3-4-const-exprs-and-enums-design.md`

---

### Task 1: Add failing tests (Red) for `const val` expressions and typed/expression `enum`s
**Files:**
- Modify: `src/test/kotlin/pl/qus/wolin/parser/EnumGrammarTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/ConstTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/EnumTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/NamedEnumTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/ConstIrTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/EnumIrTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/ConstTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/TypedEnumItTest.kt`

- [ ] **Step 1 (Red):** Add parser, sema, IR, and VICE integration tests covering:
  - Grammar: `enum VicReg : uword { ... }`, `enum : uword { ... }`.
  - Sema (`ConstTest`, `EnumTest`, `NamedEnumTest`):
    - Scalar `const val` expressions: arithmetic, bitwise, shifts, `.lo`/`.hi`, `uword(hi, lo)`, conversions, booleans, floats, `const val` array indexing, anonymous & named enum references, local `const val` expressions & shadowing, cross-file out-of-order `const val` expressions.
    - Rejection of non-constant dependencies in `const val` (`var`, runtime `val`, function call, function address, `false && runtimeVar`, division by zero, out-of-bounds const array index, circular `const val`).
    - Enum constant expressions: `BOTH = SPRITE0 | SPRITE1`, `SpriteMask.SPRITE0 | SpriteMask.SPRITE1`, referencing earlier `const val` (`BORDER = VIC_BASE + 0x20`), autonumbering after expressions, rejection of non-constant / circular / forward enum entries.
    - Typed enums: `enum VicReg : uword { BORDER = 0xd020, BG0 }`, `enum : uword { ... }`, `enum : byte { NEG = -1, ZERO }`, `VicReg` as `uword` type alias, range checks (`65536` rejected for `uword`, `256` rejected for default `ubyte`), non-integer enum type rejection.
  - IR (`ConstIrTest`, `EnumIrTest`):
    - Folded `const val` expressions inline with no storage.
    - `uword` / `byte` enum entries inline as `i16` / `i8` with no storage.
  - VICE (`ConstTest`, `TypedEnumItTest`):
    - Real 6502 execution of derived `const val` expressions (including cross-file out-of-order `app.wtk` before `lib.wtk`) and `uword` enum bitmask/register values.

### Task 2: Update grammar, AST, Scope, and AstBuilder
**Files:**
- Modify: `src/main/antlr/KotlinParser.g4`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Scope.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`

- [ ] **Step 1:** Extend `enumDeclaration` with `(NL* COLON NL* type)?` in `KotlinParser.g4`.
- [ ] **Step 2:** Update `EnumDecl` (`type`), `EnumEntry` (`init`, `Long` `value`), `GlobalDecl` (`Long?` `enumValue`, `enumDecl`, `enumEntry`), `MemberAccess` (`Long?` `enumValue`), and `Symbol.DataSymbol` (`Long?` `enumValue`).
- [ ] **Step 3:** Update `AstBuilder.buildEnum` to validate optional underlying integer type and preserve `EnumEntry.init` expressions; defer scalar `const val` expression checking and folding to `TypeChecker`.

### Task 3: Implement TypeChecker constant/enum expression resolution & IR emission
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstEvaluator.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`

- [ ] **Step 1:** Update `ConstFolder` and `ConstEvaluator` for `Long` `enumValue`.
- [ ] **Step 2:** Update `TypeChecker.checkBinary` for two-literal contextual typing (`0xd000 + 0x20`) without breaking shift non-widening.
- [ ] **Step 3:** Implement `prepareConstantsAndEnums`, on-demand `ensureNamedEnumResolved` / `ensureAnonymousEnumResolved` / `ensureConstGlobalResolved` with cycle detection, `isConstantExpr`, `constMapForExpr`, `varRefs(MemberAccess)`, `checkMemberAccess` type/value resolution, `resolveType` enum underlying type resolution, `checkStmt` local `const val` folding, and imported anonymous enum `constSoFar` support.
- [ ] **Step 4:** Update `ExprEmitter.emitVarRef` and `ExprEmitter.emitMemberAccess` to emit enum entries using `ConstValue.IntValue(value, e.type).spelling` and `TypeMapper.ir(e.type)`.

### Task 4: Update `AUDIT.md`, `../../../reference/REFERENCE.md`, and run full verification
**Files:**
- Modify: `AUDIT.md`
- Modify: `../../../reference/REFERENCE.md`

- [ ] **Step 1:** Remove completed Item 17 from `AUDIT.md`.
- [ ] **Step 2:** Update `../../../reference/REFERENCE.md` (Constants, Enums, and Diagnostics sections).
- [ ] **Step 3:** Run full `./gradlew test` and `make clean && make` (or verify examples build cleanly).
