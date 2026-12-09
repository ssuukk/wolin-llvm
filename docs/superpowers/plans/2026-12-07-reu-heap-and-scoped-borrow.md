# REU Heap Allocator, `sizeOf`, and Scoped Borrow Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add `sizeOf`, scoped borrow (`reuRead`/`reuWrite`), and `stdlib/wolin/reu_heap.wtk` for 24-bit REU heap allocation with C64 RAM caching.

**Architecture:** `AstBuilder` parses `sizeOf<T>()`, `sizeOf(expr)`, `reuRead<T>(h) { v -> ... }`, and `reuWrite<T>(h) { v -> ... }` using the existing Kotlin grammar. `TypeChecker` resolves type sizes, validates view types and `reuPin*`/`reuUnpin` symbols, and enforces read-only views in `reuRead`. `ConstFolder`/`ConstEvaluator` fold `sizeOf`. `StmtEmitter`/`ExprEmitter` emit constant `i16` for `sizeOf` and guarded inline blocks with LIFO cleanup on all exits for `reuRead`/`reuWrite`. `stdlib/wolin/reu_heap.wtk` implements the REU probe, two-level BAM, and 8-slot C64 cache over `c64.reu`.

**Tech Stack:** Kotlin, ANTLR, LLVM IR, LLVM-MOS, JUnit 5, VICE (`x64sc -reu`).

**Spec:** `docs/superpowers/specs/2026-12-07-reu-heap-and-scoped-borrow-design.md`

---

### Task 1: `sizeOf<T>()` and `sizeOf(expr)` (AST, Sema, ConstFold, IR)

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`SizeOfExpr`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`buildCall`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`checkExpr`, `isConstantExpr`, `varRefs`, `containsLocalDeclInExpr`, `visitLabelExpr`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstEvaluator.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (`collectVarRefs`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (expr traversal helpers)
- Test: `src/test/kotlin/pl/qus/wolin/sema/SizeOfTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/SizeOfIrTest.kt`

- [x] Step 1: Write unit tests in `SizeOfTest` and `SizeOfIrTest` for scalars, structs, arrays, traits, `const val` folding, and error cases (`unit`, `T[]`, `> 65535`).
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Implement `SizeOfExpr` across AST, `AstBuilder`, `TypeChecker`, `ConstFolder`, `ConstEvaluator`, and IR emitters.
- [x] Step 4: Run tests to confirm PASS.

### Task 2: Scoped Borrow (`reuRead<T>` / `reuWrite<T>`) in Compiler

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`ScopedBorrowExpr`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`buildCall`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Scope.kt` (`Symbol.DataSymbol.isReadOnlyElements`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`checkScopedBorrow`, `valRootOf`, `varRefs`, `containsLocalDeclInExpr`, `visitLabelExpr`, `visitLabelStmts`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (`collectVarRefs`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`activeBorrows`, `emitScopedBorrow`, jump/return cleanups, `alloca`/label collectors)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`ScopedBorrowExpr`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/ScopedBorrowTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/ScopedBorrowIrTest.kt`

- [x] Step 1: Write sema and IR tests covering `reuRead`/`reuWrite` bindings, `reuRead` immutability (scalars, structs, arrays), missing `reu_heap.wtk` diagnostic, null-addr guard, LIFO cleanup on normal exit, `return`, `break`, `continue`, labelled jumps, and nested borrows.
- [x] Step 2: Run tests to confirm failure.
- [x] Step 3: Implement `ScopedBorrowExpr` in AST, builder, checker, and emitters.
- [x] Step 4: Run tests to confirm PASS.

### Task 3: REU Heap Allocator & Cache (`stdlib/wolin/reu_heap.wtk`)

**Files:**
- Create: `stdlib/wolin/reu_heap.wtk`

- [x] Step 1: Implement REU detection and bank-wrap size probing (`128 KiB` .. `16 MiB`).
- [x] Step 2: Implement two-level 256-byte-block BAM (`reuAlloc`, `reuFree`, `reuTotalBlocks`, `reuFreeBlocks`, `reuTotalBanks`).
- [x] Step 3: Implement 8-slot (`2048 B`) LRU/pin cache (`reuPinRead`, `reuPinWrite`, `reuUnpin`, `reuFlush`, `reuFlushAll`) supporting single-slot and contiguous multi-slot allocations.
- [x] Step 4: Verify `reu_heap.wtk` compiles cleanly with `wolinc` / tests.

### Task 4: VICE 6502 + REU Hardware Integration Tests, Example, and Docs

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/test/ViceRunner.kt` (optional `extraArgs: List<String> = emptyList()`)
- Modify: `src/test/kotlin/pl/qus/wolin/it/ItSupport.kt` (helper for multi-file stdlib + extra VICE args)
- Create: `src/test/kotlin/pl/qus/wolin/it/ReuHeapItTest.kt`
- Create: `examples/reu_heap.wtk`
- Modify: `../../../reference/REFERENCE.md`

- [x] Step 1: Add `extraArgs` to `ViceRunner` (preserving all existing signatures/defaults).
- [x] Step 2: Write VICE integration tests (`-reu -reusize 512`, `-reu -reusize 128`, and no-REU probe) testing alloc/free, BAM coalescing, cache thrashing (> 8 structs), dirty writeback, read-only non-dirty eviction, nested borrows, early `return`/`break`/`continue`, and multi-block (`> 256 B`) buffers.
- [x] Step 3: Run `ReuHeapItTest` and verify all 6502+REU hardware tests PASS.
- [x] Step 4: Add `examples/reu_heap.wtk`, document `sizeOf`, `reuRead`/`reuWrite`, and `wolin/reu_heap.wtk` in `../../../reference/REFERENCE.md`, and run the full test suite (`./gradlew test`) + `make` to verify nothing regressed.
