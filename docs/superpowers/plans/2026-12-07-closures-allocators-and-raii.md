# Closures, Allocators, and RAII Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement `defer` RAII, monomorphised function generics (`fun <T>`) with borrowed view parameters (`val/var T^`), replace `ScopedBorrowExpr` with library `inline fun <T>` `reuRead`/`reuWrite` + ergonomic REU closure helpers in `stdlib/wolin/reu_heap.wtk`, and add a C64 RAM dynamic allocator (`stdlib/wolin/heap.wtk`) enabling Phase 2B heap-boxed escaping closures.

**Architecture:** `AstBuilder` parses `DeferStmt`, `FunDecl.typeParams`, `Call.typeArgs`, and `T^` view parameters. `TypeChecker` checks `defer`, monomorphises generic functions in their defining file scopes, tracks view parameter borrow depths/read-only flags, and routes escaping closures to `isHeapEnv` + `isHeapBoxed` when `stdlib/wolin/heap.wtk` is linked. `StmtEmitter` generalizes borrow cleanup into `DeferScope` + lexical loop targets for inlined lambdas, and emits `HeapBox` allocations/releases. `DriverModule` supplies `__heapStart`/`__stackBase` on demand for `stdlib/wolin/heap.wtk`.

**Tech Stack:** Kotlin, ANTLR4, LLVM IR, LLVM-MOS, JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-07-closures-allocators-and-raii-design.md`

---

### Task 1: General `defer { ... }` RAII & Lexical `break`/`continue` in Inlined Lambdas

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`DeferStmt`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt` (`DeferStmt`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`defer { ... }` lowering in `buildCall`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (check `DeferStmt`, disallow `return`/`break`/`continue`/nested `defer` inside `defer`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (`collectVarRefs` for `DeferStmt`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`activeDefers: ArrayDeque<DeferScope>`, `blockDepth`, `labelDeferScopes`, LIFO cleanups on block fallthrough/`return`/`break`/`continue`/`return@`, `BoundInlinedLambda.lexicalLoops`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/DeferTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/DeferIrTest.kt`

- [x] Step 1: Write unit & IR tests for `defer` (LIFO order, early `return` evaluating return expr first, `break`/`continue`/labelled jumps, conditional `defer`, `inline fun` + `defer` + caller `break`/`continue`, rejection of `return`/`break`/`defer` inside `defer` and expression usage).
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Implement `DeferStmt` across AST, `AstBuilder`, `AstCopy`, `TypeChecker`, `ModuleEmitter`, and `StmtEmitter` (including `BoundInlinedLambda.lexicalLoops`).
- [x] Step 4: Run tests to confirm PASS.

### Task 2: Monomorphised Function Generics (`fun <T>`) and Borrowed View Parameters (`val/var T^`)

**Files:**
- Modify: `src/main/antlr/KotlinParser.g4` (`typeReference` bare `CARON`, `functionTypeParameter` `(VAL | VAR)?`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt` (`TypeKind.TYPE_PARAM`, `FunctionParamSpec`, `paramModes`, `typeParamName`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`FunDecl.typeParams`, `Call.typeArgs`, `FunctionLit.paramModes`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt` (add `substituteBody` / `substituteType` / `substituteFunDecl` for monomorphisation)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`activeTypeParams`, `FunDecl.typeParams`, `Call.typeArgs` with trailing lambdas, `buildFunctionType` view modes)
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Mangler.kt` (qualify monomorphised `FunDecl` symbol names with type args)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (monomorphise generic calls in defining file scope, view parameter rules, `borrowDepth` + `isReadOnlyElements` for `val T^`/`var T^`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (skip uninstantiated generic templates, include monomorphised functions)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` & `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (pass `lvaluePtr` for `isView` lambda args, bind `VarStorage.Dynamic` in `emitInlinedLambdaCall`, forward `VarRef` inline lambda args)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GenericInlineTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/GenericInlineIrTest.kt`

- [x] Step 1: Write sema and IR tests for `fun <T>` / `inline fun <T>`, `sizeOf<T>()`, `(val T^)` read-only enforcement, `(var T^)` mutable writes, escaping-closure rejection for `T^`, and cross-module monomorphisation.
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Update grammar, AST, `AstBuilder`, `AstCopy`, `TypeChecker`, `Mangler`, `ModuleEmitter`, `StmtEmitter`, and `ExprEmitter`.
- [x] Step 4: Run tests to confirm PASS.

### Task 3: Migrate `reuRead`/`reuWrite` to `stdlib/wolin/reu_heap.wtk`, Remove `ScopedBorrowExpr`, and Add Ergonomic REU Helpers

**Files:**
- Modify: `stdlib/wolin/reu_heap.wtk` (implement `reuRead<T>`, `reuWrite<T>`, `reuAllocFor<T>`, `reuAllocInit<T>`, `reuForEach<T>`, `reuForEachWrite<T>`, `reuWithTemp<T>`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`, `AstCopy.kt`, `AstBuilder.kt`, `TypeChecker.kt`, `StmtEmitter.kt`, `ExprEmitter.kt`, `ModuleEmitter.kt` (remove `ScopedBorrowExpr` & `activeBorrows` special cases)
- Update: `src/test/kotlin/pl/qus/wolin/sema/ScopedBorrowTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/ScopedBorrowIrTest.kt`, `src/test/kotlin/pl/qus/wolin/sema/CapturingLambdaTest.kt` (import `wolin.*` / include `reuRead`/`reuWrite` definitions)
- Extend: `src/test/kotlin/pl/qus/wolin/it/ReuHeapItTest.kt` (VICE 6502+REU tests for `reuAllocFor`, `reuAllocInit`, `reuForEach`, `reuForEachWrite`, `reuWithTemp`, capturing closures inside REU loops)

- [x] Step 1: Add `reuRead`, `reuWrite`, and new ergonomic helpers to `stdlib/wolin/reu_heap.wtk` and remove `ScopedBorrowExpr`.
- [x] Step 2: Update `ScopedBorrowTest`, `ScopedBorrowIrTest`, `CapturingLambdaTest`, and add VICE tests in `ReuHeapItTest`.
- [x] Step 3: Run `ScopedBorrowTest`, `ScopedBorrowIrTest`, `CapturingLambdaTest`, and `ReuHeapItTest` to confirm PASS.

### Task 4: C64 RAM Dynamic Allocator (`stdlib/wolin/heap.wtk`)

**Files:**
- Create: `stdlib/wolin/heap.wtk` (free-list allocator, `heapInit`, `heapInitRange`, `heapAlloc`, `heapFree`, `heapIsAllocated`, `heapAvailable`, `heapBytesFree`, `heapBytesUsed`, `heapLargestFreeBlock`, `heapAllocFor<T>`, `heapNew<T>`, `heapRead<T>`, `heapWrite<T>`, `__closureAllocEnv`, `__closureFreeEnv`, `__closureBoxAlloc`, `__closureBoxRelease`)
- Modify: `src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt` (emit `@__heap_start`/`@__stack` accessors when `heap.wtk` externals are present)
- Test: `src/test/kotlin/pl/qus/wolin/it/C64HeapItTest.kt`

- [x] Step 1: Write VICE 6502 integration tests (`C64HeapItTest`) for `heapInit`, `heapInitRange`, alloc/free/split/coalesce, OOM `0` return, `heapBytesFree`/`heapBytesUsed`, `heapIsAllocated`, and `heapNew<T>`/`heapRead<T>`/`heapWrite<T>`.
- [x] Step 2: Implement `DriverModule` linker-symbol helpers and `stdlib/wolin/heap.wtk`.
- [x] Step 3: Run `C64HeapItTest` to confirm PASS.

### Task 5: Phase 2B Heap-Boxed Escaping Closures & `freeClosure`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`FunctionLit.isHeapEnv`, `FreeClosureExpr` or `Call`, `CaptureInfo.isHeapBoxed`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Scope.kt` (`Symbol.DataSymbol.isHeapBoxed`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`freeClosure(expr)`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (allow escaping `>2`-byte `val` / `val` struct / `var` scalar closures when `stdlib/wolin/heap.wtk` is linked; keep `borrowDepth > 0` and local stack `struct`/`array`/`this` rejected; validate `freeClosure`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`, `ExprEmitter.kt`, `LambdaEmitter.kt` (`VarStorage.HeapBox`, automatic `HeapBox` release via `DeferScope`, `isHeapEnv` env allocation/unpacking, `freeClosure` emission)
- Test: `src/test/kotlin/pl/qus/wolin/sema/HeapClosureTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/HeapClosureIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/HeapClosureRunTest.kt`

- [x] Step 1: Write sema, IR, and VICE 6502 execution tests for escaping `>2`-byte `val` captures, escaping `val` structs, escaping shared mutable `var` counters (`makeCounter`), multiple closures sharing one `var`, global closure storage, `freeClosure` + heap reuse, and safe `freeClosure` no-op on non-heap closures.
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Implement Phase 2B heap-boxed escaping closures across AST, sema, and IR emitters.
- [x] Step 4: Run `HeapClosureTest`, `HeapClosureIrTest`, `HeapClosureRunTest`, and `CapturingLambdaTest` to confirm PASS.

### Task 6: Documentation, Examples, Makefile, and Full Regression Verification

**Files:**
- Modify: `Makefile`, `../../../reference/REFERENCE.md`, `TODO.md`, `examples/reu_heap.wtk`
- Create: `examples/heap_closures.wtk` (optional / verify `make` builds)

- [x] Step 1: Update `../../../reference/REFERENCE.md`, `TODO.md`, `Makefile`, and `examples/reu_heap.wtk`.
- [x] Step 2: Run full `gradle test` and `make` (`examples/*.prg`) and verify all checks pass.
