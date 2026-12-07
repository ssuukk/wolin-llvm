# Closures, Allocators, and RAII (`defer`, Generic `inline fun <T>`, REU Helpers, and C64 Heap) — Design

**Status:** implemented — `defer` RAII, monomorphised `fun <T>`/`inline fun <T>` with `val/var T^` view parameters, library `reuRead`/`reuWrite` (compiler `ScopedBorrowExpr` removed), closure-based REU helpers, the C64 RAM allocator, and Phase 2B heap-boxed escaping closures with `freeClosure`.  
**Date:** 2026-12-07.  
**Predecessors:**
- `docs/superpowers/specs/2026-12-07-reu-heap-and-scoped-borrow-design.md` (`sizeOf`, `ScopedBorrowExpr`, `stdlib/wolin/reu_heap.wtk`)
- `docs/superpowers/specs/2026-12-07-capturing-lambdas-design.md` (Phase 1 `noescape` closures, Phase 2A inline 2-byte env, Phase 3 higher-order `inline fun` splicing)

**Scope:**
1. **General RAII (`defer { ... }`), monomorphised function generics (`fun <T>` / `inline fun <T>`), and borrowed view parameter types (`(val T^) -> R` / `(var T^) -> R`)** — turning compiler-hardcoded `ScopedBorrowExpr` into standard-library `inline fun <T>` functions (`reuRead`, `reuWrite`) in `stdlib/wolin/reu_heap.wtk`.
2. **Closure-powered REU heap helpers** in `stdlib/wolin/reu_heap.wtk` (`reuAllocFor<T>`, `reuAllocInit<T>`, `reuForEach<T>`, `reuForEachWrite<T>`, `reuWithTemp<T>`).
3. **C64 RAM dynamic allocator (`stdlib/wolin/heap.wtk`)** + **Phase 2B heap-boxed escaping closures** (for escaping closures with mutable `var` or `> 2`-byte captures, plus `freeClosure(f)` and refcounted `HeapBox` upvalue cells).

---

## 1. General RAII: `defer { ... }`

### 1.1 Syntax and Semantics
- `defer { <statements> }` parses via the existing trailing-lambda `Call` syntax in `ExprStmt` and lowers in `AstBuilder` to `DeferStmt(body, line)`.
- A `defer` statement registers cleanup statements to run in **LIFO** order when its **enclosing lexical block** exits:
  - Normal fallthrough at the end of that lexical block (unless already terminated).
  - `return` / `return expr` / `return@addr` (evaluates `expr` first while resources are still live, then executes all active `defer`s in the current function in LIFO order before `ret` / `return@`; inside an `inline fun` body, `return` runs only the `defer`s registered inside or below that `inline fun` frame before jumping to `inline.end`).
  - `break` / `continue` / `break@lbl` / `continue@lbl` / `return@lbl` (runs all active `defer`s opened inside the exited target loop/label scope in LIFO order before branching).
- **Restrictions (enforced in `TypeChecker`):**
  - `defer` cannot be used in expression position, cannot take value arguments or type arguments, and its trailing block must take 0 parameters.
  - Inside `defer { ... }`, `return`, `return@`, `break`, `continue`, and nested `defer` are rejected.

### 1.2 Lexical `break` / `continue` Across Inlined Lambdas
- Previously `emitInlinedLambdaCall` set `loopBaseDepth = loops.size`, which prevented `break`/`continue` inside an inlined lambda from targeting a caller's enclosing loop.
- `BoundInlinedLambda` records `lexicalLoops: List<LoopTargets>` (snapshot of `loops` at the lambda's call site). Inside `LAMBDA_BODY`, unlabelled `break`/`continue` targets `lexicalLoops.last()` and runs `emitDefersLoopCleanups(lexicalLoops.size)` (all active `defer`s opened inside that loop, including any `defer`s inside the `inline fun` itself).
- Labelled `break@lbl`/`continue@lbl`/`return@lbl` resolves against `labelDeferScopes` collected by `withScopedLocalLabels`, unifying the old `labelBorrowScopes` mechanism.

---

## 2. Minimal Function Generics (`fun <T>`) and Borrowed View Parameters (`T^`)

### 2.1 Generic Function Declarations & Monomorphisation
- `KotlinParser.g4` already parses `fun <T, ...> name(...)` and `callee<T, ...>(...)`.
- `AstBuilder` records `FunDecl.typeParams: List<String>` (rejecting bounds/variance modifiers so bounded `fun <T : Shape>` remains tracked in `TODO.md`), marks occurrences of those names in signatures/bodies as `TypeKind.TYPE_PARAM`, and records `Call.typeArgs: List<WolinType>`.
- `AstBuilder` removes the restriction against `typeArguments` + trailing lambda (`Call` accepts both).
- **Monomorphisation in `TypeChecker`:**
  - Generic template declarations (`fn.typeParams.isNotEmpty()`) are not body-checked directly at declaration time; at each call site `callee<A, ...>(...)`, `TypeChecker` substitutes `typeParams -> concreteTypes` across a cloned `FunDecl` (`substituteFunDecl`), caches by `(templateDecl, concreteTypes)`, and type-checks the monomorphised `FunDecl` in the **defining file's scope** (`ownerFileScope`).
  - Higher-order / view-taking `inline fun <T>` instantiations are spliced via `emitInlinedCall` (`call.inlinedCallee = monoFn`); non-higher-order `fun <T>` / `inline fun <T>` instantiations are appended to `ownerFileScope.functions` and emitted under a type-arg-qualified symbol (`Mangler.functionSymbol`).
  - `sizeOf<T>()` and `var view: T^addr` inside a generic body substitute cleanly: `DynamicAddress.isArray` is recomputed when `T` resolves to an array or slice type.

### 2.2 Borrowed View Parameters (`(val T^) -> R` / `(var T^) -> R`)
- **Grammar extension (`KotlinParser.g4`):**
  - `typeReference`: allow trailing `CARON` without a `locationReference` (`(NL* CARON locationReference?)?`) for borrowed view parameter types `T^`.
  - `functionTypeParameters`: allow optional `(VAL | VAR)?` before each parameter/type (`(val view: T^) -> unit`, `(var T^) -> unit`).
- **Semantics (`WolinType.paramModes: List<FunctionParamSpec>`):**
  - `isView = true` indicates the argument is passed by 2-byte `ptr` (C64 memory address from `lvaluePtr` / `VarStorage.Dynamic`) rather than by value, and bound inside the inlined lambda as `VarStorage.Dynamic(argPtr)`.
  - `isReadOnly = true` (`val` or omitted modifier) binds the parameter with `isVal = true`, `isVolatile = true`, `isReadOnlyElements = true` (rejecting scalar assignment, struct field writes, and array element writes/inc/dec).
  - `isReadOnly = false` (`var`) binds the parameter with `isVal = false`, `isVolatile = true`, `isReadOnlyElements = false` (allowing writes directly to C64 memory).
  - View parameter function types are restricted to `inline fun` parameters and bump `currentBorrowDepth` during lambda body checking so borrowed views cannot escape into non-inlined heap/stack closures (`"Capturing lambda cannot outlive its borrowed view"`).

### 2.3 Replacing `ScopedBorrowExpr`
- `ScopedBorrowExpr` is removed from AST, `AstBuilder`, `AstCopy`, `TypeChecker`, `StmtEmitter`, `ExprEmitter`, and `ModuleEmitter`.
- `stdlib/wolin/reu_heap.wtk` implements `reuRead` and `reuWrite` directly in Wolin:
  ```kotlin
  inline fun <T> reuRead(handle: udword, body: (val view: T^) -> unit): bool {
      val addr: uword = reuPinRead(handle)
      if (addr == 0) {
          return false
      }
      defer { reuUnpin(handle) }
      var view: T^addr
      body(view)
      return true
  }

  inline fun <T> reuWrite(handle: udword, body: (var view: T^) -> unit): bool {
      val addr: uword = reuPinWrite(handle)
      if (addr == 0) {
          return false
      }
      defer { reuUnpin(handle) }
      var view: T^addr
      body(view)
      return true
  }
  ```

---

## 3. Closure-Based Helpers in `stdlib/wolin/reu_heap.wtk`

With generic `inline fun <T>` + `T^` views + closures, `stdlib/wolin/reu_heap.wtk` adds:
- `inline fun <T> reuAllocFor(): udword` — allocates `sizeOf<T>()` bytes (`return reuAlloc(sizeOf<T>())`).
- `inline fun <T> reuAllocInit(body: (var view: T^) -> unit): udword` — allocates `sizeOf<T>()` bytes, initializes via `reuWrite<T>(h) { v -> body(v) }`, and frees + returns `REU_NULL` if pinning fails.
- `inline fun <T> reuForEach(handles: udword[ubyte], count: ubyte, body: (ubyte, val view: T^) -> unit): ubyte` — iterates `0 until count`, skips `REU_NULL`, borrows read-only via `reuRead<T>`, invokes `body(i, v)`, returns number of pinned entries visited.
- `inline fun <T> reuForEachWrite(handles: udword[ubyte], count: ubyte, body: (ubyte, var view: T^) -> unit): ubyte` — mutable variant via `reuWrite<T>`.
- `inline fun <T> reuWithTemp(body: (var view: T^) -> unit): bool` — allocates `sizeOf<T>()` in REU, registers `defer { reuFree(h) }`, and runs `reuWrite<T>(h) { v -> body(v) }`.

---

## 4. C64 RAM Dynamic Allocator (`stdlib/wolin/heap.wtk`) & Phase 2B Escaping Closures

### 4.1 C64 RAM Allocator (`stdlib/wolin/heap.wtk`)
- **Memory Bounds:**
  - `external fun __heapStart(): uword` and `external fun __stackBase(): uword` (emitted on demand by `DriverModule` from LLVM-MOS linker symbols `@__heap_start` and `@__stack`, adding 0 bytes when `heap.wtk` is not linked).
  - Default `heapInit(): bool` manages `[__heapStart() .. __stackBase() - 4096)` (preserving `$C000-$CFFF` for the C software stack on standard and `--hires` maps; fails safely with `false` if `start >= end`).
  - `heapInitRange(startAddr: uword, endAddr: uword): bool` allows custom memory layouts (e.g. custom linker scripts or fixed buffers) to set an explicit arena.
  - `heapAlloc(bytes: uword): uword` lazily invokes `heapInit()` once on first call if not yet initialized.
- **Block Format (2-byte aligned, 2-byte header per allocated block):**
  - Allocated block: `[sizeAndFlag: uword]` (`bit 0 = 1`, `size = sizeAndFlag & 0xfffe`), payload at `block + 2`.
  - Free block: `[sizeAndFlag: uword]` (`bit 0 = 0`), `[nextFree: uword]` at `block + 2` (minimum block size `4` bytes; payload rounded up to even `>= 2`).
  - Address-ordered explicit singly-linked free list with first-fit splitting and immediate bidirectional coalescing in `heapFree(ptr: uword)`.
  - `heapIsAllocated(ptr: uword): bool` validates `ptr` in O(heap blocks) by checking bounds, alignment, and walking from `heapStart` to verify `ptr - 2` is an actual allocated block head (preventing invalid frees from stack pointers or Phase 2A inline integers).
- **Generic & Closure-Friendly C64 Heap Helpers:**
  - `inline fun <T> heapAllocFor(): uword`
  - `inline fun <T> heapNew(body: (var view: T^) -> unit): uword`
  - `inline fun <T> heapRead(ptr: uword, body: (val view: T^) -> unit): bool`
  - `inline fun <T> heapWrite(ptr: uword, body: (var view: T^) -> unit): bool`
  - Introspection: `heapAvailable(): bool`, `heapBytesFree(): uword`, `heapBytesUsed(): uword`, `heapLargestFreeBlock(): uword`.

### 4.2 Phase 2B Heap-Boxed Escaping Closures
- **Eligibility & Safety:**
  - Non-capturing lambdas and Phase 2A (`<= 2`-byte immutable scalar) lambdas remain zero-heap.
  - Captures referencing `borrowDepth > 0` (`reuRead`/`reuWrite`/`T^` views) or local `this`/stack `struct`/`array` by-ref still cannot escape (prevents dangling stack/cache pointers).
  - When a capturing closure with `> 2`-byte `val` captures (including `val` structs copied by value) or mutable `var` scalar captures escapes (`return`, global, struct field, array):
    - If `stdlib/wolin/heap.wtk` (`wolin.__closureAllocEnv`, `wolin.__closureFreeEnv`, `wolin.__closureBoxAlloc`, `wolin.__closureBoxRelease`) is **not** linked, `TypeChecker` rejects with `"Capturing lambda cannot escape without stdlib/wolin/heap.wtk"` / `"cannot be stored in global ... without stdlib/wolin/heap.wtk"`.
    - When `stdlib/wolin/heap.wtk` **is** linked, `TypeChecker` marks `lit.isHeapEnv = true` and marks each escaping-captured `var` scalar symbol as `isHeapBoxed = true`.
- **Layout & Shared Mutable `var` Boxes:**
  - **Heap-boxed `var` (`VarStorage.HeapBox`):** `[rc: ubyte][value: sizeOf(var)]`.
    - Initialized with `rc = 1` at `LocalDecl` and paired with an automatic scope-exit `defer`-style release (`__closureBoxRelease(boxPtr)`) on every block exit (`normal`, `return`, `break`, `continue`).
    - Reads/writes in both the declaring function and capturing lambdas access `boxPtr + 1`.
  - **Heap-allocated closure env (`isHeapEnv = true`):**
    - Layout: `[boxCount: ubyte][boxPtr_0: uword, ..., boxPtr_{k-1}: uword][byValueCaptures...]`
    - Creating the closure allocates `1 + payloadSize` bytes via `__closureAllocEnv`, writes `boxCount`, increments `rc` on each captured `HeapBox`, stores `boxPtr`s and by-value captures, and stores `(fn_ptr, env_ptr)` in the 4-byte closure cell.
    - Inside `LambdaEmitter`, `HeapBox` captures load `boxPtr` from `%__env + offset` and access `boxPtr + 1`; by-value captures load from `%__env + offset`.
  - **Deallocation (`freeClosure(f)`):**
    - `freeClosure(f)` accepts any `(A, ...) -> R` lvalue or expression, extracts `env_ptr` from the 4-byte cell, calls `wolin.__closureFreeEnv(env_ptr)` (which validates `heapIsAllocated(env_ptr)`, decrements/frees all `boxCount` shared `HeapBox`es, and calls `heapFree(env_ptr)`), and zeroes `env_ptr` in lvalues to prevent double-free. Calling `freeClosure` on a named function (`null`), stack `noescape` closure, or Phase 2A inline closure is a safe no-op.
