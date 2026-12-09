# Owning Pointers (`own T`), Borrows (`T^`), and `Drop` — Design

**Status:** implemented 2026-12-08; plan: `docs/superpowers/plans/2026-12-08-owning-pointers-and-drop.md`.
**Date:** 2026-12-08.
**Predecessors:**
- `docs/superpowers/specs/2026-12-07-capturing-lambdas-design.md`
- `docs/superpowers/specs/2026-12-07-closures-allocators-and-raii-design.md`
  (`defer`, `T^` view parameters, `stdlib/wolin/heap.wtk`)

**Scope:** a compiler-implemented owning pointer for C64 heap structs —
`own T` — with automatic `Drop` at scope exit, move semantics, and
non-owning borrows `T^`. No garbage collector, no reference counting, no
first-class structs.

---

## 1. Intent

Manual `heapNew` + `defer { heapFree(h) }` is easy to get wrong: double
free, missing free on an early `return`, use after free. A trace/compacting
GC is a poor fit for ~34 KiB of RAM on a 1 MHz 6502. Rust-style ownership
gives lifetime safety with zero runtime metadata: the pointer stays 2 bytes
and cleanup is a direct call emitted at compile time.

Structs are **not** made first-class by this design. `own T` is a new
2-byte scalar type; structs remain addressed storage with field access.
Wrapper types (`struct Box<T>`) are impossible today anyway: generic
structs are rejected and struct values cannot be returned.

## 2. Goals

- `own T` for a struct `T` with a `Drop` impl: single owner, non-copyable.
- Move on assignment, argument passing to `own T`, and `return`.
- Automatic drop at every scope exit: fallthrough, `return`, `break`,
  `continue`, labelled jumps, and non-local return through an inlined
  lambda.
- Drop order LIFO, interleaved with `defer` by declaration order.
- Borrows: `T^` (read-only) and `var T^` (mutable) parameters, auto-borrowed
  from an `own T` argument; no explicit borrow operator in v1.
- Best-effort compile-time move checking; runtime correctness does not
  depend on the checker being complete.

## 3. Non-goals / anti-goals

- GC, cycle collection, reference counting (a library `Rc` may follow).
- `own` in struct fields, arrays, globals, closures, trait values.
- REU-backed owners (`reuOwn`), pinning integration.
- First-class structs, generic structs.
- Multi-threaded/IRQ-safe ownership. The heap is not IRQ-reentrant.

## 4. Approaches considered

| Approach | Verdict |
|---|---|
| Library `Rc` with refcount header | Rejected for this design: shared ownership, +2 B/object, cycles. May be added later as a separate type |
| Arena/region allocation | Orthogonal; useful for bulk data, not for per-object lifetime |
| Scoped `uword` + `defer` helpers | Works today, no safety; remains the untyped API |
| First-class structs first | Rejected: does not enable `own`, larger language change, collides with ownership in fields |
| Compiler `own T` + `Drop`, best-effort move checks | **Chosen** |

## 5. Semantics

### 5.1 `own T`

- New `TypeKind.OWN` with `elementType: T`. Size 2; IR `ptr`/`i16`; stored
  in a 2-byte local/parameter/return slot like a `uword`.
- `T` must be a struct with a visible `impl T : Drop`, or another `own`
  case permitted by later extensions. Scalars, arrays, traits, slices and
  type parameters are rejected in v1 (`own T` in a monomorphised
  `inline fun` is resolved after substitution).
- An `own T` declaration requires an initializer; there is no uninitialized
  or nullable form.
- `val e: own T` — the handle binding is immutable; the object's fields are
  still writable through `e`.
- `var e: own T` — reassignment evaluates the right-hand side first, then
  drops the old object, then stores the new pointer (so an RHS that reads the
  old object is well-defined).
- Field access `e.hp`, nested access, and method calls `e.hit()` load the
  owned pointer as the receiver/`this` address. `e` itself is not a value
  that can be stored, printed, compared, or passed to a `uword` parameter.
- No implicit conversion between `own T` and `uword`. Only allocation and
  the library bridge (5.5) produce owners.

### 5.2 Moves and best-effort checking

- Moving copies the 2-byte pointer and stores `null` into the source.
- The following move: initialization from an `own` expression, assignment,
  `return`, and passing to an `own T` parameter.
- Passing to a `T^`/`var T^` parameter borrows; it does not move.
- An `own` value must be consumed by one of those moves or bound to a local
  declaration. Any other use — statement position, receiver of a member
  access, borrow argument — is a compile error
  (`own T must be bound to a local variable`). v1 has no temporary-owner
  cleanup stack.
- A moved-from handle is zeroed. Drop tests the pointer: `if (p != 0) …`,
  so a runtime double drop is a no-op.
- The checker tracks each `own` local's state: `OWNED`, `MOVED`,
  `MAYBE_MOVED`.
  - Use after `MOVED` on the same path: compile error.
  - Use after `MAYBE_MOVED` (branch join): compile error in v1 — no drop
    flags, no runtime ownership state.
  - A move inside a loop makes the variable moved on the back edge; later
    use is rejected.
- Missed cases fail safely for drop (null test) but not for dereference:
  dereferencing a zeroed handle is a runtime fault, as with any unsafe
  pointer. The checker must therefore reject any use-after-move it can see,
  including in `if`/`when`/loops.

### 5.3 Borrows (`T^`, `var T^`)

- Reuse the existing bare view type: `fun damage(var e: Entity^, n: ubyte)`
  and `fun peek(e: Entity^): ubyte`. Today `AstBuilder` rejects these
  with `Borrowed view type T^ is only allowed as a lambda parameter type`
  (three sites); parameter declarations are relaxed, globals/locals stay
  rejected.
- A `T^` parameter is a 2-byte pointer to caller storage. Reads/writes go
  through it with the existing dynamic-view codegen.
- Auto-borrow: when a parameter is `T^`, passing an `own T`, a struct
  lvalue, a field, or an array element borrows it. `var T^` requires a
  writable root (`val` roots and read-only views rejected, as today).
- Borrow lifetime is the call expression. Capturing a borrow in a closure
  that escapes is rejected by the existing `borrowDepth` rules.
- No first-class borrow variables in v1: `var p: Entity^` without an address
  stays rejected, and a borrow cannot be returned, stored in a struct/array,
  or assigned to a global.

### 5.4 `Drop`

- `stdlib/wolin/…` declares `trait Drop { fun drop() }`; users write
  `impl Entity : Drop { fun drop() { ... } }`.
- The compiler resolves the impl statically for the concrete `T` and emits
  a direct call to `Entity.drop`, not a vtable call.
- Registered at the declaration site in the same LIFO stack as `defer`.
  On exit it emits:
  1. a null test on the handle, jumping past the cleanup when zero,
  2. `drop()` on the object (fields still live),
  3. `heapFree(handle)`.
- The `drop` body must not free the block itself and must not allocate; the
  block is freed by the compiler after `drop` returns. Nested `own` fields
  are a later extension, so drop bodies only release external resources
  (REU handles, hardware state) in v1.
- A `drop` body may `return` early (it has no value) but cannot `defer`
  beyond its own body scope; existing defer rules apply.
- Missing `impl T : Drop` for an `own T` is a compile error.

### 5.5 Allocation and construction

- `heapNew<T> { e -> ... }` in `stdlib/wolin/heap.wtk` returns `own T`
  instead of `uword`. This is a clean cutover: no parallel `heapNewOwned`,
  no compatibility shim. Existing call sites are updated:
  - single-object sites become owners (`val e: own Entity = heapNew<Entity> { ... }`),
  - collection/array-backed sites use the untyped allocator plus typed views
    (`heapAlloc` + `heapWrite<T>`/`heapRead<T>`), since `own` is not
    storable in arrays in v1.
  `heapNewArray<T>(count)` is out of scope in v1.
- The library needs one bridge from a raw address to an owner. Add
  `__ownFromUword<T>(addr: uword): own T`, usable only from the `wolin`
  package (checked in sema; same pattern as the closure-runtime lookup).
  User code cannot construct an owner from an arbitrary address.
- `heapFree` takes `uword`; an `own T` does not implicitly convert, so user
  code cannot free an owned block behind the compiler's back.
- Allocation failure reaches the caller as a zero handle. Because `own T`
  cannot be null in the type system, v1 defines allocation failure as an
  unrecoverable runtime state for `own`: `heapNew` returns an owner
  whose pointer may be 0 only on OOM, dereferencing it is a fault, and the
  automatic drop's null test makes leaving the scope harmless. If recoverable
  OOM is required later, add `own T?` (nullable) rather than silent zero.
  Document this in REFERENCE.

### 5.6 Exit ordering

For a block:

```kotlin
val a: own Entity = heapNew<Entity> { ... }   // registers drop(a)
defer { print("d1") }                         // registers d1
val b: own Entity = heapNew<Entity> { ... }   // registers drop(b)
```

exit order is `drop(b)`, `d1`, `drop(a)`. The return expression is
evaluated before any of them, matching existing `defer` semantics. Drops
are non-destructive on the compile-time defer stack only in the sense that
each is emitted exactly once per exit path; existing helpers
(`emitDefersDownTo`, `emitDefersDownToNonDestructive`,
`emitDefersUntilLabel`, `emitDefersToBase`) are extended with a cleanup
kind: statement-defer or drop-handle.

### 5.7 Restrictions

- `own` only on local declarations, parameters, and return types.
- Rejected: `own` in struct fields, arrays, globals, trait values, and
  **non-inlined** closures (capture by move or by reference), `const`, and
  interrupt handlers. Locals and moves inside an **inlined** lambda are
  allowed: the body is spliced into the enclosing function, so ownership
  state and the drop stack are the caller's. The checker predicate is the
  inlining/splice context, not `lambdaDepth`.
- `own` in an `interrupt fun` (declaration, parameter, or return) is a
  compile error. Direct heap allocate/free/drop is rejected there, and so is
  a call to any non-external function that transitively reaches heap
  allocation, heap free, or an owner drop. External functions are assumed
  safe (their bodies are not visible).
- REU is not integrated: `reuAlloc` returns `udword`, not an owner.

## 6. Implementation sketch

| Area | Change |
|---|---|
| Grammar/lexer | `OWN: 'own'`; `typeReference: OWN typeReference \| …`; check for identifier collision (none in repo today) |
| `Types.kt` | `TypeKind.OWN`, `elementType`; `toString` = `own T`; `sizeOf = 2`; `sameType` compares element |
| `Ast.kt`/`AstCopy` | no new AST node needed for the type; ownership state lives in the checker |
| `AstBuilder` | parse `own T`; relax the parameter-only `T^` rejection for parameters |
| `TypeChecker` | resolve own types; ownership state per local and branch merge; move/borrow checks; Drop impl lookup; interrupt/heap bans; `__ownFromUword` package check |
| `Scope.kt` | `VarStorage.Owned(slot)` or an `isOwned` flag so expression emission loads the base pointer |
| `ExprEmitter` | base address for `own` receiver; move lowering (copy + zero) for assignment/return/argument |
| `StmtEmitter` | `DeferScope` gains a drop kind; emit null test, `drop()`, `heapFree`; register at declaration |
| `stdlib/wolin/heap.wtk` | `heapNew<T>` returns `own T`; add `__ownFromUword<T>`; `Drop` trait file chosen during planning; update `examples/heap.wtk`, `C64HeapItTest`, `HeapClosureRunTest` call sites |
| `../../../reference/REFERENCE.md` | new owning-pointer section, diagnostics, OOM note |

## 7. Diagnostics (new)

- `An own local declaration requires an initializer`
- `own T must be bound to a local variable` (temporary/statement use)
- `own T is not allowed in <struct fields|arrays|globals|non-inlined closures>`
- `own T is not allowed in an interrupt handler`
- `heap allocation is not allowed in an interrupt handler` (direct or transitive)
- `own T has no Drop impl`
- `use of moved value e`
- `e may have been moved`
- `cannot move e while it is borrowed` (when a callback-borrow is live)
- `cannot pass val ... to mutable var view parameter` (existing, reused)
- `ownFromUword is only available in package wolin`

## 8. Testing

- Sema: move on init/assign/return/argument; use-after-move; branch join;
  loop back edge; temporaries rejected; method calls on an owner; missing
  Drop; interrupt ban (direct and through a helper); borrow mutability;
  escaping borrow capture rejected; `own` fields/arrays/globals/non-inlined
  closures rejected; inlined-lambda locals and moves allowed.
- IR: null test + drop call + `heapFree` at fallthrough, `return`, `break`,
  `continue`, labelled jumps, and non-local return through `inline fun`;
  LIFO interleaving with `defer`; RHS-before-drop on reassignment; zeroing
  on move; method receiver loaded from the owned handle.
- VICE 6502: allocate two owners, move one, drop on early return; verify
  `heapBytesUsed() == 0` after scope exit and exactly-once drop markers;
  borrow read/write through `T^`; method call on an owner; inlined lambda
  moving an outer owner; double drop impossible (second handle zeroed) via a
  missed checker case driven through raw `__ownFromUword` used inside
  package `wolin` tests.
- `make` builds a new example once the feature lands.

## 9. Builder calls (decided here, not by the user)

- Reuse `T^` rather than adding a `borrow` keyword; auto-borrow on calls.
- Require `impl Drop`; the compiler frees the block after `drop`.
- Change `heapNew` to return `own T`; no parallel API or compatibility shim.
- No migration concerns: update all existing call sites/examples/tests.
- Reject temporary owners in v1 (no temporary cleanup stack).
- Allow field access and method calls on an `own T` receiver (implicit borrow).
- Inlined lambdas share the caller's ownership scope; non-inlined lambdas
  reject `own` captures in v1.
- Interrupt heap ban includes transitive calls to non-external functions.
- Allocation failure is an unrecoverable zero owner; nullable owners are a
  later extension.

## 10. Future extensions

- `own T` fields and arrays (move-only outer structs), including
  drop recursion.
- Moving `own` into closures (`freeClosure` drops captured owners).
- `Rc<T>` shared ownership as a separate library/type.
- `reuOwn T` for REU-backed objects with pin/unpin on borrow.
- `own T?` for recoverable OOM.
