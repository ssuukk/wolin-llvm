# REU-Backed Owners (`reuOwn T`) Design

**Status:** proposed 2026-12-15.
**Predecessors:**
- `docs/superpowers/specs/2026-12-08-owning-pointers-and-drop-design.md`
- `docs/superpowers/specs/2026-12-14-own-fields-and-arrays-design.md`
- `docs/superpowers/specs/2026-12-14-own-nullable-design.md`
- `TODO.md`, section *References and owners*

**Scope:** owning handles for `stdlib/wolin/reu_heap.kt` objects —
`reuOwn T` and nullable `reuOwn T?` — with compiler-generated pin/unpin
around every borrow/access and automatic drop/free. This is the third of five
items in *References and owners*; downcasting and `Rc<T>` remain later items.

---

## 1. Intent

`stdlib/wolin/reu_heap.kt` stores objects in 24-bit REU memory behind raw
`udword` handles. Access to an object requires pinning it into the 8-slot C64
RAM cache, and releasing it requires unpinning, running `Drop`, and calling
`reuFree`. `reuOwn T` applies the `own T` ownership model to REU objects:
move-only handles, automatic drop at scope exit, nullable recoverable
allocation, and implicit pin/unpin for field access, method calls, borrows,
and destruction.

## 2. Goals

- `reuOwn T` as a 4-byte handle (`udword`, `REU_NULL = 0`): low word is the
  REU start block, high word is the exact byte size.
- `reuOwn T` allowed as a local variable, parameter, and return type.
- `reuOwn T?` nullable form using `REU_NULL` as `null`, with the same null
  checks, widening/narrowing, gates, and move rules as `own T?`.
- `reuNew<T>` returns non-null `reuOwn T` from a zeroed REU block; failed
  allocation returns a zero handle and is unrecoverable on use (same policy
  as `heapNew`).
- `reuTryNew<T>` returns `reuOwn T?`; failed allocation returns `null` and
  skips the body.
- Implicit pin/unpin on borrow/access (approach A):
  - field reads, nested reads, and `T^` auto-borrows pin read (`reuPinRead`);
  - field writes, compound assignments, method calls, struct pass-by-reference,
    `var T^` auto-borrows, and `Drop` pin write (`reuPinWrite`);
  - every pin is paired with `reuUnpin(handle)` after the operation/call;
  - drop runs `T.drop`, recursively releases any contained C64 `own` fields,
    then unpins and calls `reuFree(handle)`.
- Reuse the existing `Drop` trait and ownership/move/null-flow machinery.
- Keep `reuAlloc`, `reuAllocFor`, `reuAllocInit`, and `reuFree` as the raw
  `udword` API; `reuOwn` is additive.

## 3. Non-goals / anti-goals

- No `reuOwn T` struct fields, array elements, globals, fixed/CPU-address
  storage, volatile storage, slices, `const`, trait values, interrupt
  handlers, non-inlined closures, non-inlined function types, or extension
  receivers in v1.
- No `reuOwn` inside another REU object. A `reuOwn T` element type may contain
  ordinary C64 `own` fields/arrays, which cleanup releases while the outer
  object is pinned, but may not contain `reuOwn` fields/arrays.
- No trait coercion from `reuOwn T` in v1. A trait value stores a raw C64
  data pointer; a pinned REU cache address must not escape its borrow scope.
  Concrete method calls on `reuOwn T` and direct `Drop` calls are supported.
- No general nullable types beyond `own T?` and `reuOwn T?`.
- No cross-conversion between `own T`, `reuOwn T`, and raw `udword`; only
  package-private allocation bridges construct owners.
- No automatic fallback on pin failure for implicit access; explicit
  `reuRead`/`reuWrite` remain the recoverable pin APIs.
- No change to `reuAlloc`/`reuAllocInit` return values or raw behavior.

## 4. Approaches considered

| Approach | Verdict |
|---|---|
| **A — implicit pin/unpin around access and borrows; locals/params/returns** | **Chosen.** Matches `own T` field/method/auto-borrow ergonomics. Pin failure is a runtime fault like invalid `own T`; object size is bounded by the cache window. |
| B — explicit scoped borrow only (`reuRead`/`reuWrite` style), moves/drop only | Rejected: recoverable pin failures, but no direct field/method/auto-borrow support and poor parity with `own T`. |
| C — A plus `reuOwn T` fields and arrays | Rejected for v1: nested REU owners inside a pinned REU object add recursive pin/cache pressure and a larger storage model. |

## 5. Type model and syntax

- Add lexer keyword `reuOwn` and grammar alternative
  `REUOWN ownedType (arrayDeclaration)?` alongside `OWN`.
- Add `TypeKind.REU_OWN` (distinct from `TypeKind.OWN`) with
  `elementType: T` and the existing `nullable` flag. Helpers `isOwnerType`
  cover `OWN` and `REU_OWN` where ownership semantics are shared.
- `Type.toString`: `reuOwn T` / `reuOwn T?`.
- `sizeOf(reuOwn T) = 4`; `TypeMapper.ir(reuOwn T) = I32`; return/parameter IR
  is `i32`. `Mangler.typeTag(REU_OWN)` uses a new injective prefix (`R_...`)
  so it cannot collide with `own T` or `udword`.
- `sameType` distinguishes `OWN` from `REU_OWN`; `assignableTo` adds only
  within the same handle kind:
  - `reuOwn T` → `reuOwn T?` (widening);
  - `reuOwn T?` → `reuOwn T?`;
  - `null` → `reuOwn T?`;
  - never `own T` ↔ `reuOwn T`.
- Allowed positions: local declarations, parameters, returns (including
  inlined generic functions/lambdas). Fields, arrays, globals, fixed/CPU
  addresses, volatile storage, slices, const, trait values, interrupt
  handlers, non-inlined closures, and non-inlined function types reject
  `reuOwn`.
- Element `T` rules:
  - must be a struct with a visible `impl T : Drop`;
  - must not be a scalar, trait, array, slice, or unresolved type parameter;
  - `sizeOf<T>()` must be `1..REU_CACHE_BYTES` (1..2048 bytes), because every
    access requires a contiguous cache pin;
  - may contain ordinary C64 `own` fields/arrays (existing recursive drop
    applies while `T` is pinned);
  - must not contain trait or function fields, directly or through nested
    structs/arrays (`reuOwn T cannot contain trait or function fields`):
    trait cells carry raw C64 pointers, and closure calls cannot cross a pin
    boundary safely.
- Generic inline templates resolve `reuOwn T` after substitution, with the
  same element/size checks at monomorphisation.
- `reuOwn` programs require the REU runtime symbols from
  `stdlib/wolin/reu_heap.kt`: `reuPinRead`, `reuPinWrite`, `reuUnpin`,
  `reuFree`; and the `Drop` trait from `stdlib/wolin/heap.kt`. Missing symbols
  produce a diagnostic (`reuOwn T requires wolin.reu_heap`).

## 6. Allocation API and bridges

`stdlib/wolin/reu_heap.kt` adds:

```kotlin
internal external fun <T> __reuOwnFromUword(handle: udword): reuOwn T

inline fun <T> reuTryNew(body: (var view: T^) -> unit): reuOwn T?
inline fun <T> reuNew(body: (var view: T^) -> unit): reuOwn T
```

- `reuTryNew<T>`:
  - allocates `sizeOf<T>()` with `reuAlloc`;
  - returns `null` without running `body` when allocation or pinning fails;
  - pins write, zeroes the block, runs `body(view)` on the pinned C64 view,
    unpins via `defer`, and returns `__reuOwnFromUword<T>(h)`;
  - zeroing is required because `reuAlloc` does not clear reused payload
    bytes (so contained C64 `own` fields start null/zero).
- `reuNew<T>` delegates to `reuTryNew<T>` and converts `null` to the zero
  non-null handle via `__reuOwnFromUword<T>(REU_NULL)`.
- `__reuOwnFromUword` is callable only from package `wolin`, like
  `__ownFromUword`.
- Existing `reuAllocInit<T>` remains the raw `udword` API and does not gain
  ownership.

## 7. Ownership, moves, drop, and nullability

- `Ownership` tracks `reuOwn` locals/parameters with the same
  `OWNED`/`MOVED`/`MAYBE_MOVED` states, borrow scopes, branch merges, loop
  checks, inlined-lambda sharing, and `defer` tracking as `own T`.
- Moving loads the 4-byte handle (`i32`) and stores `0` to the source slot.
  Initialization, assignment, return, and `own`-style parameter passing use
  the same move rules; assignment evaluates the RHS before dropping the old
  handle, then stores the new handle.
- `val e: reuOwn T` makes the handle binding immutable; the pointed-to REU
  object remains writable, like `own T`.
- Drop cleanup for a non-null handle:
  1. null-test the 4-byte handle against `0`;
  2. pin write (`reuPinWrite(handle)`);
  3. call concrete `T.drop(ptr)`;
  4. recursively release contained C64 `own` fields/arrays through the
     pinned view (existing aggregate cleanup);
  5. `reuUnpin(handle)`;
  6. `reuFree(handle)`.
  A zero/null handle skips every step.
- Drop order remains LIFO with `defer` and other locals; return expressions
  are evaluated before cleanup.
- Nullable owners reuse the nullable flow engine:
  - `NullLit` typed against expected `reuOwn T?` emits `i32 0`;
  - `== null` / `!= null` in either operand order compare the 4-byte handle
    to zero with `icmp eq/ne i32 ..., 0`;
  - comparing two `reuOwn` values, or comparing non-null `reuOwn T` with
    `null`, keeps the existing owner operator diagnostics;
  - `reuOwn T` widens to `reuOwn T?`; narrowing null checks/gates follow the
    same local/parameter flow facts as `own T?`;
  - mutating nullable `reuOwn` inside loops, `defer`, and inlined lambdas uses
    the same conservative touched-symbol clearing.

## 8. Pin/unpin lowering (approach A)

### Operations and pin mode

| Operation | Pin mode | Unpin point |
|---|---|---|
| `e.field` read, nested field read, array element read inside a struct field | `reuPinRead` | after the enclosing read expression/lvalue evaluation |
| `e.field = ...`, compound field write, moving out a C64 `own` field | `reuPinWrite` | after the store/move completes |
| `e.method(...)` on a concrete receiver | `reuPinWrite` | after the call returns |
| auto-borrow to `T^` (`val` view) | `reuPinRead` | after the call returns |
| auto-borrow to `var T^` / writable struct pass-by-reference | `reuPinWrite` | after the call returns |
| `Drop` | `reuPinWrite` | before `reuFree`, after recursive contained-owner cleanup |

- Receiver evaluation loads the 4-byte handle first, matching `own T`
  evaluation order. Pins are acquired after argument evaluation as required
  to preserve existing call evaluation order, then held through the call and
  balanced with `reuUnpin` after it.
- Field access/lvalue chains through the same pinned struct use one pin and
  reuse the returned C64 view pointer. Nested `reuOwn` fields are rejected;
  C64 `own` field handles inside a pinned `T` are read/zeroed through the
  pinned view with write pins when moved.
- Nested pins of the same handle increment `slotPinCount`; nested pins of
  different objects consume cache slots, bounded by the 8-slot/2 KiB cache.
- `this` inside methods is an ordinary C64 pointer supplied by the caller's
  pin; no new `reuOwn` pin is created inside the callee.
- A pin failure (`reuPinRead`/`reuPinWrite` returns `0`) during implicit
  access is unrecoverable, matching dereferencing a zero `own T` handle.
  Generated code does not expose a fallback path; explicit `reuRead`/
  `reuWrite` remain available when pin failure must be handled.
- Struct values/trait coercions from `reuOwn T` are rejected in v1 so a pinned
  C64 address cannot escape an unpin boundary.

## 9. Diagnostics

- `Only own T or reuOwn T can be nullable` — `?` on any other type.
- `reuOwn T is only allowed as a local variable, parameter, or return type` —
  fields, arrays, globals, and other unsupported storage.
- `Nested own type is not allowed` — `own reuOwn T`, `reuOwn own T`,
  `reuOwn reuOwn T`, etc.
- `reuOwn T has no Drop impl` — element struct lacks visible `impl T : Drop`.
- `reuOwn T requires wolin.reu_heap` — required REU pin/unpin/free symbols
  are not visible.
- `reuOwn T size must fit the REU cache (1..2048 bytes)` — element too large
  or empty.
- `reuOwn T cannot contain trait or function fields` — element contains a
  trait or closure field directly, or through a nested struct/array.
- `reuOwnFromUword is only available in package wolin` — user bridge call.
- `reuOwn T cannot be used as a trait value` — trait coercion of a REU owner.
- All unsupported storage/position uses of `reuOwn T` (fields, arrays,
  globals, fixed/CPU addresses, volatile, slices, const, interrupt handlers,
  non-inlined closures/function types, and extension receivers) report
  `reuOwn T is only allowed as a local variable, parameter, or return type`.
- Existing nullable owner diagnostics are reused for `reuOwn T?`:
  `nullable owner must be bound to a local variable before checking`,
  `nullable own T must be checked for null before use`,
  `use of moved value`, `own T must be bound to a local variable`, etc.

## 10. Testing

- **Sema:** type resolution and `sizeOf=4`; locals/params/returns accepted;
  fields/arrays/globals/fixed/volatile/interrupt/closures/function types
  rejected; `T` Drop and size checks; moves/reassignment/return; nullable
  widening/narrowing/null checks; overload `null` contextual matching;
  no cross-assignment with `own T`/`udword`; trait coercion rejection; bridge
  visibility.
- **IR:** handle storage/load/store as `i32`; zero move stores; null checks use
  `icmp eq/ne i32 ..., 0`; pin calls surround field read/write, method call,
  `T^`/`var T^` auto-borrow, and struct pass-by-reference; drop emits pin ->
  `T.drop` -> contained C64-owner cleanup -> unpin -> `reuFree`; `reuTryNew`
  and `reuNew` lower through `reuAlloc`/pin/zero/body; mangled signature uses
  a distinct `reuOwn` tag.
- **VICE REU integration (`-reu -reusize 512`):** allocate, initialize, read
  and mutate fields, call methods, pass to `T^`/`var T^`, return/move
  parameters, verify cache writes persist through eviction/flush, verify
  `Drop` runs once and `reuFree` returns the block count to baseline; test
  `reuTryNew` OOM in a tiny REU arena (or exhausted free blocks) returns
  `null` without running the body; test nullable locals, parameters, returns,
  null assignment, and `reuOwn` containing C64 `own` fields.
- **Docs/examples:** update `reference/Pointers.md`, `Functions.md`,
  `Stdlib.md`, `Semantic notes.md`, add a `reuOwn` example (or extend
  `examples/reu_heap.kt`), and check off the TODO item.

## 11. Builder calls / risks

- Reuse `Drop` from `heap.kt`; document that `reuOwn` programs link
  `c64/reu.kt`, `wolin/reu_heap.kt`, and `wolin/heap.kt` (for `Drop`).
- Keep `reuOwn T?` and `reuTryNew<T>` in this feature: the nullable contract
  was designed handle-kind independent, and deferring would split REU owners
  into two features.
- Bound element size at compile time to the 2048-byte cache window; runtime
  cache exhaustion remains an unrecoverable implicit-pin fault.
- No `reuOwn` fields/arrays in v1; revisit only if a later feature needs
  nested REU ownership.
