# Capturing Lambdas (Closures) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement Phase 1 capturing lambdas in Wolin using a uniform 4-byte `(fn_ptr, env_ptr)` closure ABI and stack-allocated `noescape` capture environments, preserving 2-byte `uword` function pointers.

**Architecture:** `TypeChecker` performs capture analysis during `checkFunctionLiteral`, classifies captures (`val` by value vs `var`/struct/array/`this` by reference), and enforces `noescape` lifetime rules. `TypeMapper` and `Types` align `TypeKind.FUNCTION` with `TypeKind.TRAIT` (4-byte addressed cell, `ptr` arg/value, `i32` packed return). `ExprEmitter`, `StmtEmitter`, and `LambdaEmitter` allocate stack env structs in the entry block, emit wrapper thunks `@__fnwrap.*` for named functions, populate env fields at lambda creation, and call through `(fn_ptr, env_ptr)`.

**Tech Stack:** Kotlin, ANTLR, LLVM IR, LLVM-MOS, JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-07-capturing-lambdas-design.md`

---

### Task 1: Capture Analysis & Escape Checking in AST + Sema

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`CaptureInfo`, `FunctionLit.captures`, `FunctionLit.capturesThis`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`checkFunctionLiteral`, capture resolution, `this` capture, `noescape` checks, `varRefs` across lambda boundaries)
- Test: `src/test/kotlin/pl/qus/wolin/sema/CapturingLambdaTest.kt`

- [x] Step 1: Write unit tests for capture discovery (scalar `val` by value, `var`/struct/array/`this` by ref, nested lambda forwarding, globals not captured, `CPU.*` rejected) and `noescape` rejection (returning capturing lambda, assigning to global/struct field, escaping a `reuRead`/`reuWrite` view, escaping function-typed parameter).
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Add `CaptureInfo` to `FunctionLit`; record enclosing captures and `capturesThis` in `TypeChecker` (tracking outer scope depth, propagating transitive captures for nested lambdas); implement `noescape` tracking on local variables and function parameters.
- [x] Step 4: Run tests to confirm PASS.

### Task 2: 4-Byte Closure Cell ABI & Named-Function Thunks

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt` (`sizeOf(TypeKind.FUNCTION) = 4`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt` (`irReturn(FUNCTION) = I32`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (4-byte storage for `FUNCTION` globals/struct fields/arrays, `@__fnwrap.*` thunks for named functions assigned/passed as `FUNCTION`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt` (4-byte closure cell init for global `(A)->R` initialized with a function)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (allocate 4-byte `alloca` cells for `FUNCTION` locals, `IfExpr`/`WhenExpr` branches, call returns, and coerced args, generalizing `traitCells` or sharing cell helpers)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (pack/unpack `i32` on `FUNCTION` return, `storeClosureCell`, indirect call loading `fn_ptr` + `env_ptr` and passing `env_ptr` first; keep `uword` function pointers unchanged)
- Test: `src/test/kotlin/pl/qus/wolin/ir/CapturingLambdaIrTest.kt`, `src/test/kotlin/pl/qus/wolin/sema/SizeOfTest.kt` (update/add `sizeOf<(ubyte)->ubyte>() == 4`)

- [x] Step 1: Write IR tests asserting `[4 x i8]` closure cells, `@__fnwrap.*` thunks, `(ptr %env, ...)` indirect calls, `i32` return packing, and unchanged `uword` pointer calls.
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Implement 4-byte closure cell storage, packing/unpacking, thunk generation, and indirect call lowering (sharing helper logic with `Trait` cells where clean).
- [x] Step 4: Run existing `FunctionPointerTest`, `FunctionLiteralRunTest`, and new IR tests to confirm PASS.

### Task 3: Stack Environment Allocation, Capture Emission, and `LambdaEmitter`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (entry-block `alloca` for each capturing `FunctionLit`'s env struct; `collectFunctionLits`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`VarStorage.CapturedValue`, `VarStorage.CapturedRef`, populating env struct at `FunctionLit` site, `emitFunctionLit` storing `(fn_ptr, env_ptr)`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/LambdaEmitter.kt` (emit `ptr %__env` first parameter, pass `foreignGlobals`, unpack captures into `vars` as `CapturedValue`/`CapturedRef`, support `this` capture)
- Test: `src/test/kotlin/pl/qus/wolin/ir/CapturingLambdaIrTest.kt` (env struct allocation, by-value vs by-ref stores, `%__env` GEP/loads)

- [x] Step 1: Write IR tests for by-value capture, mutable `var` by-ref capture, struct/`this` capture, and nested lambda capture.
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Implement env `alloca` collection, capture struct population, `LambdaEmitter` `%__env` binding, and `CapturedValue`/`CapturedRef` load/store/assign/incdec/lvaluePtr support in `ExprEmitter`.
- [x] Step 4: Run IR tests to confirm PASS.

### Task 4: VICE 6502 Integration Tests and Documentation

**Files:**
- Create: `src/test/kotlin/pl/qus/wolin/it/CapturingLambdaRunTest.kt`
- Modify: `../../../reference/REFERENCE.md` (update "Functions and function pointers", `sizeOf`, and `TODO.md`)
- Modify: `TODO.md` (update capturing closures status for Phase 1 / note Phase 2 escaping closures)

- [x] Step 1: Write VICE 6502 execution tests covering: `val` capture, mutable `var` counter mutated by both lambda and outer scope, struct & array capture, `this` capture in `impl` method, nested capturing lambdas, passing capturing lambdas to callbacks, and mixing named functions + non-capturing + capturing lambdas in one `(ubyte)->ubyte` slot/array.
- [x] Step 2: Run `CapturingLambdaRunTest` and the full `./gradlew test` suite to verify all unit, IR, and VICE integration tests pass.
- [x] Step 3: Update `../../../reference/REFERENCE.md` and `TODO.md`.
