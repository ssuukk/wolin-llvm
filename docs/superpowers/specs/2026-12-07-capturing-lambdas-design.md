# Capturing Lambdas (Closures) — Design

**Status:** implemented — Phase 1 (stack/`noescape`), Phase 2A (inline 2-byte escaping closures), Phase 2B (C64 heap-boxed escaping closures), and Phase 3 (higher-order `inline fun` splicing). Non-inline capturing lambdas reject `this`; `this` works inside inlined lambdas (see §2).
**Date:** 2026-12-07.
**Scope:**
1. Capture analysis and variable-capture semantics (`val` by value / `var`, `struct`, `array` by reference) for `FunctionLit` (`{ ... }`), including nested lambdas and `this` capture inside `impl` methods.
2. Uniform 4-byte closure cell ABI `(fn_ptr, env_ptr)` for function types `(A, ...) -> R` (mirroring Wolin's 4-byte `Trait` cell), while preserving 2-byte raw addresses for `uword` function pointers (`var p: uword = add`).
3. **Phase 1 (Zero-Heap):** Stack-allocated closure environments (`alloca`) with compile-time `noescape` enforcement (no heap allocator required).
4. **Phase 2 (Optional Escaping Closures):** Inline 2-byte value packing inside `env_ptr` for small immutable captures + optional C64 heap-boxed environments for larger/mutable escaping closures.
5. **Phase 3 (Optional Zero-Cost Higher-Order `inline fun`):** AST-level lambda inlining for higher-order `inline fun`s (zero indirect call, zero env allocation, supports non-local control flow).

---

## 1. Intent

Today in Wolin (`TODO.md` "Capturing closures"), `FunctionLit` is non-capturing: `LambdaEmitter` emits a standalone module-level LLVM function with only the literal's explicit parameters (`%a`, `%b`) and file-scope globals. `TypeChecker.checkFunctionLiteral` currently creates `scope.child()` without rejecting references to enclosing locals, so referencing a local variable inside `{ ... }` passes type checking and fails during IR emission.

Wolin already solved the hard ABI mechanics of 4-byte fat references on LLVM-MOS (`Trait` values: `[4 x i8]` cells passed by `ptr` and returned packed as `i32`). Reusing that exact pattern for `(A, ...) -> R` function types lets Wolin support capturing lambdas cleanly on the 6502 without breaking `uword` function addresses or C/Rust/ROM interop.

---

## 2. Capture Semantics

Inside a `FunctionLit` `{ p0, p1 -> ... }`:
- **Globals, `const val`s, and enums:** Referenced directly as usual (`LambdaEmitter` must also receive `foreignGlobals` so imported globals work inside lambdas).
- **Lambda parameters:** Bound in `literalScope` (`isVal = true`, `isParam = true`).
- **Enclosing locals and parameters (`CaptureInfo`):**
  - Any `VarRef` (or `Assign` target, `++`/`--` target, `AddrOf` target) that resolves to a `Symbol.DataSymbol` declared in an enclosing function/block/lambda scope is recorded on `FunctionLit.captures` in deterministic order (deduplicated by symbol).
  - **Capture mode:**
    - **Immutable scalar `val` / enclosing parameter (`isVal = true`, scalar non-`Dynamic`):** Captured **by value** (snapshot copied into the environment struct at lambda creation time). Avoids spilling SSA `VarStorage.Param` values to `alloca`s and allows safe escape when small.
    - **Mutable `var` scalar, `struct`, `array`, `trait`, or `Dynamic` (`T^(expr)`) view:** Captured **by reference** (2-byte `ptr` to the enclosing variable's storage slot stored in the environment struct). Reads and mutations inside the lambda observe and update the enclosing variable live, and vice-versa.
    - **`this` inside an `impl` method:** available in **inlined** lambdas because the body is spliced into the method, so it reads/writes `this.field` and calls `this.method()` directly. A **non-inline** capturing lambda rejects `this` (`ThisRef` does not cross a non-inlined lambda boundary), matching the Phase 2B escape rule that `this` cannot be heap-boxed; pinned by `CapturingLambdaTest`.
  - **Nested captures:** If lambda `inner` captures variable `x` from outer function `f` through middle lambda `outer`, `outer` automatically includes `x` in its own capture list so `inner` can load `x`'s pointer/value from `outer`'s environment.
  - **Disallowed captures:** `CPU.*` flag variables (`VarStorage.CpuFlag`) cannot be captured by reference; `const` scalars continue to inline without capture.

---

## 3. Closure Cell Representation & Calling Convention (ABI)

### 3.1 `(A, ...) -> R` vs. `uword` Function Addresses
- **`uword` function pointers stay 2 bytes:** `var p: uword = add; p(2, 3)` keeps its existing raw 16-bit address representation and direct `inttoptr` call (preserving `FunctionPointerTest`, IRQ vector assignment `hwIrqVector = handler`, and zero overhead).
- **Typed function values `(A, ...) -> R` become 4-byte closure cells:**
  - Layout: `[fn_ptr: 2 bytes, env_ptr: 2 bytes]` (`IrType.Array(IrType.I8, 4)`), identical to `Trait` cells (`[data_ptr, vtable_ptr]`).
  - `sizeOf<(A) -> R>()` becomes `4`.
  - Value / parameter representation in IR: `IrType.Ptr` pointing to the 4-byte cell (just like `TypeKind.TRAIT`).
  - Return representation in IR: `IrType.I32` packing `(fn_ptr, env_ptr)` into 32 bits; callers unpack into an entry-block 4-byte `alloca` cell (reusing the `traitCells` / `traitBranchCells` / `traitArgCells` pattern).
  - Global / struct-field / array-element function values: 4-byte inline storage (zero-initialized when uninitialized; calling a null `fn_ptr` is invalid).

### 3.2 Uniform Calling Convention
Every indirect call through a `(A, ...) -> R` variable passes `ptr %__env` as a **hidden first argument**, followed by the user parameters:
```llvm
; Calling f(a, b) where f: (ubyte, ubyte) -> ubyte
%fn  = load ptr, ptr %cell
%env_slot = getelementptr i8, ptr %cell, i16 2
%env = load ptr, ptr %env_slot
%res = call i8 %fn(ptr %env, i8 %a, i8 %b)
```
To keep top-level named functions (`fun add(a: ubyte, b: ubyte)`) zero-overhead for direct calls and `uword` pointers:
- Assigning/passing a named function `add` to a `(A, ...) -> R` target generates a tiny module-level adapter thunk:
  ```llvm
  define i8 @"__fnwrap.<symbol>"(ptr %__env, i8 %a, i8 %b) {
      %r = tail call i8 @"<symbol>"(i8 %a, i8 %b)
      ret i8 %r
  }
  ```
  and stores `(@__fnwrap.<symbol>, null)` into the 4-byte cell.
- Non-capturing `FunctionLit`s emit `define R @"<prefix>.lambda_function_<n>"(ptr %__env, ...)` and store `(@lambda_function_<n>, null)` — **0 bytes** of environment allocation.
- Capturing `FunctionLit`s emit the same signature and store `(@lambda_function_<n>, %env_ptr)`.

---

## 4. Phase 1: Stack-Allocated Environments & Escape Checking (`noescape`)

Phase 1 delivers full capturing lambdas with **zero heap allocation**:

### 4.1 Environment Allocation
- For each capturing `FunctionLit` in a function body, `StmtEmitter` allocates an entry-block `alloca` (`envSlot`) sized to the packed sum of captured slots (`1`, `2`, or `4` bytes per by-value scalar, `2` bytes per by-reference `ptr`).
- At the `FunctionLit` evaluation site:
  - By-value captures `store` the current SSA value into `envSlot + offset`.
  - By-reference captures `store` variable's `ptr` (`alloca` pointer, global pointer, or `Dynamic` pointer) into `envSlot + offset`.
  - Stores `(@lambda_function_<n>, envSlot)` into the target closure cell.
- Inside `LambdaEmitter`, each capture is bound in `vars` as:
  - `VarStorage.Local` / `VarStorage.CapturedValue` (loaded from `%__env + offset` on read) for by-value captures.
  - `VarStorage.CapturedRef` (load `ptr` from `%__env + offset`, then load/store target type—non-volatile unless the captured symbol itself is `volatile` or `Dynamic`) for by-reference captures.

### 4.2 Escape Analysis (Compile-Time Lifetime Safety)
Phase 1 rejects escaping closures because `envSlot` lives on the enclosing function's software stack (and by-ref captures point at enclosing locals or scoped `reuRead`/`reuWrite` views), so a capturing closure **must not outlive** the enclosing frame or any enclosing borrow block:
- **Rejected at compile time in Phase 1:**
  - Returning a capturing `FunctionLit` (or a variable tainted by a capturing closure) from a function.
  - Assigning a capturing `FunctionLit` (or tainted variable) to a global variable, a struct field, or an array whose lifetime exceeds the scope.
  - Storing a closure that captures a `reuRead`/`reuWrite` view variable into a variable that escapes that borrow block.
- **Allowed in Phase 1:**
  - Passing capturing lambdas to any function/method/trait parameter (function parameters default to non-escaping; functions cannot store a function-typed parameter into a global, struct field, or return it unless Phase 2/escaping is enabled).
  - Assigning capturing lambdas to local `(A) -> R` variables and calling them locally, inside loops, `if`/`when`, or nested lambdas.

---

## 5. Phase 2 (Implemented): Escaping Closures

Escaping closures are supported for factory returns and globals/struct fields:

### 5.1 Inline 2-byte env optimization (implemented, zero heap)
When `captures` are all immutable `val`s whose total packed size is `<= 2` bytes, the values are packed directly into the 2-byte `env_ptr` slot via `inttoptr` / `ptrtoint` inside the lambda. These closures are pure values and escape freely with **zero heap** and **zero deallocation**.

### 5.2 Heap-boxed escaping env (implemented, C64 RAM heap)
- The escaping env struct (and any shared `var` cell) is allocated in the **C64 RAM heap** (`stdlib/wolin/heap.wtk`, not REU, to avoid DMA stalls and cache exhaustion on every closure call).
- Mutable `var` upvalues become refcounted `HeapBox` cells (`__closureBoxAlloc` / `__closureBoxRetain` / `__closureBoxRelease`); environment structs come from `__closureAllocEnv` and are released by `__closureFreeEnv`.
- Deallocation is explicit: `freeClosure(f)` releases the environment and every box exactly once. It is a safe no-op on Phase 2A inline closures and named functions, and a repeated `freeClosure` is safe.
- Captures that cannot be boxed stay rejected: `reuRead`/`reuWrite` views (`borrowDepth > 0`), local stack `struct`/`array`, and `this`.

---

## 6. Phase 3 (Optional Follow-Up): AST-Inlined Higher-Order `inline fun`

Independent of runtime 4-byte closures, marking a higher-order function `inline fun` with a function-typed parameter (e.g. `inline fun repeat(n: ubyte, body: (ubyte) -> unit)`) can splice the passed `FunctionLit` AST directly at the call site during sema/lowering:
- Zero 4-byte cell, zero indirect `jsr`, zero env struct.
- Enables non-local `return`, `break`, and `continue` in user-defined higher-order helpers, generalizing the pattern introduced by `ScopedBorrowExpr`.

---

## 7. Testing Strategy (Seams)

1. **Sema seam (`FunctionLiteralTest` / `CapturingLambdaTest`):**
   - Capture list discovery (`val` by value, `var`/`struct`/`array` by ref, nested captures, globals not captured, `CPU.*` rejected, non-inline `this` rejected).
   - Escape rejection (`return` capturing lambda, assigning to global or struct field, escaping a `reuRead`/`reuWrite` view).
   - Overload resolution & named-function-to-`(A)->R` assignment.
2. **IR seam (`CapturingLambdaIrTest`):**
   - 4-byte closure cell layout (`[4 x i8]`), thunk generation `@__fnwrap.*` for named functions, `%__env` parameter on lambdas, packed `i32` return & unpack, `CapturedRef` load/store without unnecessary `volatile`.
3. **VICE 6502 execution seam (`CapturingLambdaRunTest`):**
   - Read-only `val` capture, mutable `var` counter capture updated across multiple calls, capturing `struct` / array, nested lambdas, passing capturing lambdas as callbacks, and mixing named functions + non-capturing + capturing lambdas in one `(ubyte)->ubyte` variable/array. `this` inside an inlined lambda in an `impl` method is covered by `InlineHigherOrderRunTest`.
