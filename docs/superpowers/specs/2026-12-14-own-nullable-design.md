# Nullable Owners (`own T?`) Design

**Status:** proposed 2026-12-14.
**Predecessors:**
- `docs/superpowers/specs/2026-12-08-owning-pointers-and-drop-design.md`
- `docs/superpowers/specs/2026-12-14-own-fields-and-arrays-design.md`
- `TODO.md`, section *References and owners*

**Scope:** nullable 2-byte heap owners for recoverable OOM. This is the second
of five items in *References and owners*; `reuOwn T`, downcasting, and `Rc<T>`
remain later items. The nullable-owner contract is handle-kind independent so
`reuOwn T?` can reuse it next.

---

## 1. Intent

`own T` cannot represent allocation failure: `heapNew<T>` returns a zero
handle on OOM, dereferencing it faults, and the type system says the value is
always non-null. `own T?` represents the same 2-byte handle with zero meaning
`null`, so allocation failure can be detected with `== null` / `!= null`,
handled in normal control flow, and dropped safely (null handles skip drop and
free).

## 2. Goals

- `own T?` as a local, parameter, and return type.
- `null` initialisation/assignment and `== null` / `!= null` checks (either
  operand order) on nullable owners.
- `own T` widens to `own T?`; `own T?` requires a null check before
  dereference, borrow, or move into an `own T`.
- Flow narrowing for named nullable locals/parameters in `if`, `while`,
  early exits, `when` guards, and short-circuit `&&` / `||`.
- `heapTryNew<T> { … }: own T?` returns null on OOM without running the body;
  `heapNew<T>: own T` keeps its unrecoverable OOM behavior.
- Drop cleanup remains null-safe and shared with `own T`.

## 3. Non-goals / anti-goals

- No `own T?` struct fields, array elements, globals, fixed/CPU-address
  storage, volatile storage, slices, const, trait values, interrupt handlers,
  non-inlined closures, or non-inlined function types.
- No general nullable scalar/struct/array types; only `own T?` becomes a
  usable nullable type.
- No `own T?` of an array (`own T?[]` is rejected as an array of nullable
  owners).
- No null dereferencing without narrowing; no implicit unwrap.
- No temporary nullable owner null tests; the checked value must be a named
  local/parameter.
- No change to `heapNew<T>` or existing non-null owner semantics.
- No REU owners in this feature. `reuOwn T?` will reuse the nullable flag,
  zero/null comparison, widening, narrowing, and drop-skip rules with a
  4-byte `REU_NULL`-based handle and `reuTryNew<T>` (next feature).

## 4. Approaches considered

1. **Flow-narrowed nullable owner (chosen).**
   `own T?` is `OWN` with `nullable = true`. Named local/parameter references
   return a non-null copy of the type when the flow state proves non-null;
   dereference/borrow/move-to-non-null require that non-null type.
2. **Lightweight nullable handle without narrowing.**
   Same null test, null assignment, drop skip, and `heapTryNew`, but
   dereference/borrow/move-out from `own T?` claims the handle is non-null
   without a check. Smaller checker change; no compile-time null safety.
3. **Breaking `heapNew` return type.**
   `heapNew<T>` returns `own T?` and every existing own use requires an
   unwrap. Rejected: breaks all existing own code, tests, examples, and docs.

Approach 1 was selected.

## 5. Type model and syntax

- Parser already produces `nullable = true` on the inner type for `own T?`
  (via `nullableType`). No grammar change is required.
- `WolinType` keeps `TypeKind.OWN` plus `nullable`. `toString` prints
  `own T?` when nullable.
- `sameType` compares `nullable` (so `own T` and `own T?` are distinct).
- `assignableTo(source, target)` adds owner rules:
  - target `own T?`, source `own T` with the same element type → true
    (widening);
  - target `own T?`, source `own T?` → true;
  - target `own T?`, source `NullLit` → true;
  - target `own T`, source `own T?` → false.
- `NullLit` is typed as the expected type when that expected type is
  `own T?`; otherwise it keeps the existing nullable-`unit` type.
- `sizeOf(own T?) = sizeOf(own T) = 2`; IR type remains `ptr`; cleanup and
  storage layout are unchanged.
- Allowed positions: locals, parameters, returns (including inlined generic
  functions and inlined lambdas). `own T?` fields, arrays, globals, fixed/CPU
  addresses, volatile storage, slices, const, trait values, interrupt
  handlers, and non-inlined closure/function types are rejected.
  - A field or array element of nullable `own T?` (including a struct field
    or array whose element type contains one) reports
    `own T? is only allowed as a local variable, parameter, or return type`.
  - Storage/position rules already rejecting owning types keep their existing
    diagnostics where applicable.
- Element type `T` must be a struct with visible `impl T : Drop` and
  `wolin.heapFree`, the same as `own T`.
- Generic inline templates (`heapTryNew<T>`) substitute `T` while preserving
  the `nullable` flag on `own T?`.

## 6. Null checks, assignment, and moves

- `==` / `!=` between an `own T?` and `null` (either side) yields `bool`.
  Emitter lowers to `ptrtoint` + `icmp eq/ne i16 …, 0`.
- The non-null side must be a named local/parameter `VarRef` whose declared
  type is `own T?`; temporaries such as `heapTryNew<E> { … } != null` are
  rejected (`nullable owner must be bound to a local variable before
  checking`) because a temporary owner result has no drop path.
- `==` / `!=` between two owners, and non-null `own T` with `null`, keep
  `Operator == is not defined for own values`. A narrowed `VarRef` whose
  declared type is `own T?` may still be compared with `null` using the
  declared nullable type (so a redundant check inside a narrowed branch is
  legal).
- Nullable local declarations require an initializer, which may be `null`,
  an `own T`, or another `own T?`.
- Assigning `null` (or a nullable value) to a nullable owner drops the old
  non-null object first and stores the new handle (possibly zero).
- Widening moves an `own T` into an `own T?` source/slot and zeroes the
  original handle exactly like an owner move.
- Moving an un-narrowed `own T?` is allowed only into another `own T?`
  context (local init, assignment, parameter, return). Moving into `own T`
  requires a non-null narrowed flow state.
- `validateOwnMoveSource` accepts `NullLit` for nullable owner positions.
  `moveOwnValue` marks named nullable owners moved just like non-null owners;
  ownership states `OWNED`/`MOVED`/`MAYBE_MOVED` are shared.
- Drop cleanup is shared: a nullable owner is registered at declaration and
  a zero handle skips `drop` and `heapFree`. `__ownFromUword<T>(0)` remains
  the unrecoverable zero non-null handle used by `heapNew`; nullable
  allocation uses `null`.

## 7. Flow narrowing

Track a non-null fact set for nullable owner symbols in the existing
`Ownership` frames (same function/lambda frame rules: inlined lambdas share
the caller frame, non-inlined lambdas do not capture owners anyway).

- A nullable owner starts not known non-null. A declaration/assignment whose
  RHS type is a non-null `own T` (including a narrowed owner) marks the
  target non-null; `null` or an un-narrowed `own T?` RHS clears the fact.
- Moving a nullable owner clears its non-null fact (ownership marks it moved;
  using a moved value is still rejected).
- **Touched tracking:** every nullable symbol whose fact is cleared, replaced,
  or moved by an assignment, declaration, or move inside a loop, defer, or
  inline lambda is recorded in that scope. Mutation scopes stack: a mutation
  in an inner scope also touches the enclosing loop/lambda scope. Facts for
  symbols not touched by a loop or inline lambda keep their pre-scope value.
- `checkVarRef`: when the symbol's declared type is nullable `OWN` and the
  flow fact says non-null, `expr.type` is `symbol.type.copy(nullable = false)`.
  Downstream dereference, borrow, member/method access, and non-null
  assignment/return/argument checks then accept it automatically. The
  resolved symbol and ownership state stay keyed to the declared symbol.
- Null condition facts (`conditionFacts(cond)`) are calculated from the
  checked condition AST:
  - `e != null` / `null != e`: true → `{e}`, false → empty;
  - `e == null` / `null == e`: true → empty, false → `{e}`;
  - `!cond`: swap true/false;
  - `a && b`: true → `true(a) ∪ true(b)`, false → empty;
  - `a || b`: false → `false(a) ∪ false(b)`, true → empty.
  Only named `VarRef`s whose declared type is nullable `OWN` contribute facts.
- Checking `a && b` applies `true(a)` while checking `b`; `a || b` applies
  `false(a)` while checking `b`. The null-fact snapshot is restored before
  the enclosing condition's branch facts are applied (ownership state is not
  restored).
- `if (cond) { then } [else { otherwise }]`:
  - check `cond` once (with short-circuit narrowing);
  - for the then branch, restore the pre-condition facts and union `true(cond)`;
  - for the else branch (including an empty else), restore pre and union
    `false(cond)`;
  - merge non-null facts across paths that reach the join; a branch ending in
    `return`/`break`/`continue`/`return@` does not contribute a reaching path
    (`branchTerminates`).
  - This makes `if (e != null) { use(e) }`, `if (e == null) { … } else { use(e) }`,
    and `if (e == null) { return/break/continue } use(e)` narrow. A bare
    `if (e != null) { … }` does not narrow after the statement.
- **Loops (`while`/`for`):** pre-loop facts are not trusted inside the body;
  the body starts with only the loop condition's `true(cond)` facts (fresh
  each iteration). Any nullable mutation inside the loop condition or body
  marks the symbol touched in that loop scope. After the loop restore the
  pre-loop facts for untouched symbols and clear the touched symbols; do not
  add facts from the loop condition's false path. This makes `break`,
  `continue`, and labelled exits sound without target-specific fact sets:
  a value assigned inside the loop never stays known non-null after the loop,
  and an assignment on a `continue` path cannot make a later iteration trust
  a stale fact. `while (e != null) { use(e) }` still narrows inside the body
  because the condition is fresh each iteration.
- **Defer:** a `defer` body is checked with all non-null facts cleared, so it
  must contain its own null check. A symbol mutated (assigned or moved) in the
  defer body loses its non-null fact for the rest of the enclosing flow, and
  the mutation is recorded in enclosing loop/lambda scopes. This is
  conservative: the defer runs at its enclosing scope exit, so a nested-block
  defer can clear an outer variable before later statements run. The defer
  body cannot establish a non-null fact for the statements that follow it.
- **Inline lambdas / `return@`:** checking an inlined lambda saves the
  caller's facts, tracks nullable mutations in the lambda's mutation scope,
  and on exit restores the caller's facts minus every touched symbol.
  `return@` paths therefore cannot leave a fact that only holds on the
  returned path; untouched caller facts stay valid.
- **`when`:** `when (e)` with an owner subject (nullable or not) keeps the
  existing `own T must be bound to a local variable` rejection. Subjectless
  `when { cond -> body }` guards apply `true(cond)` to their entry body; an
  entry with multiple conditions narrows only symbols non-null in every
  condition. Branch ends are merged by intersecting non-null facts across
  paths that reach the join (terminated branches excluded when known); a
  statement `when` without `else` also includes the pre-`when` facts as the
  fall-through path. `when` expressions follow the same rules.
- `if`/`when` expressions follow the same narrowing as statement forms.
- Assignments to a nullable variable inside any branch update/clear that
  variable's fact through the shared snapshot state.
- **Overloads:** `NullLit` does not exact-match; during contextual matching
  it matches a parameter whose type is nullable `own T?`. If multiple
  candidates survive, existing ambiguity reporting applies (`Ambiguous
  overload for call to f`).

## 8. Diagnostics and use gates

- `own T?` in a struct field or array element (including struct fields and
  arrays of structs that would contain one):
  `own T? is only allowed as a local variable, parameter, or return type`.
- Null-testing a temporary nullable owner:
  `nullable owner must be bound to a local variable before checking`.
- A nullable non-owner type (for example `ubyte?` or `own E[2]?`):
  `Only own T can be nullable`.
- Dereferencing/member access/method call, auto-borrow to `T^`/`var T^`,
  moving into an `own T` context, or passing to an `own T` parameter from a
  nullable owner that is not known non-null:
  `nullable own T must be checked for null before use`.
- Unresolved nullable owner in a `T^` view parameter follows the same gate
  before `viewArgMatches` auto-borrow handling.
- Null comparison on non-own or non-null-owned values keeps existing operator
  diagnostics; `own T?` vs `own T?` (two owners) keeps
  `Operator == is not defined for own values`.
- Existing diagnostics (`own T has no Drop impl`, `own T requires
  wolin.heapFree`, `use of moved value`, `own T must be bound to a local
  variable`, `own T must come from a call or a variable move`) apply to
  nullable owners too.
- Remove the old `own T cannot be nullable` rejection.

## 9. Allocation API

`stdlib/wolin/heap.kt`:

```kotlin
inline fun <T> heapTryNew(body: (var view: T^) -> unit): own T? {
    val addr: uword = heapAllocZeroed(sizeOf<T>())
    if (addr == 0) {
        return null
    }
    var view: T^addr
    body(view)
    return __ownFromUword<T>(addr)
}
```

- `heapTryNew` skips the body on OOM and returns null; it does not allocate a
  zero non-null owner.
- `heapNew<T>` stays unchanged (`own T`, zero handle on OOM, unrecoverable).
- `heapAllocFor<T>()` already returns `uword` (zero on failure); no change.
- `heapAllocZeroed` remains the zeroing allocator used by both.

## 10. Emitter changes

- Null comparison in `ExprEmitter.emitBinary`: detect `==`/`!=` where exactly
  one operand is `NullLit` and the other has `OWN` type (declared or
  narrowed); emit the owner handle, convert to `i16`, and compare against
  zero. Symmetric for either operand order.
- Null literal already emits `ptr null`; nullable owner locals/params/returns
  use the same 2-byte `ptr` slots and null-tested `emitDropHandle`.
- Nullable local initialization/assignment/move flows through existing own
  paths: `emitMove` on `NullLit` falls through to `emit` (null ptr), old
  handle drop runs before store, moving a nullable owner loads the handle and
  stores null.
- No IR change is required for narrowing (types only guide the checker).
- `heapTryNew` is an inline generic in `heap.kt`, emitted like `heapNew` with
  the null return path.
- `TypeMapper` and cleanup layout are unchanged for `OWN` nullable.

## 11. Testing

- **Sema (`OwnTest`):** `own E?` local/param/return accepted with Drop/heapFree;
  missing Drop rejected; local requires initializer; `null` init/assign/
  return accepted; `own E` widens to `own E?`; non-null `own E` from nullable
  rejected unless narrowed; null comparisons symmetric and inline `e == null` /
  `e != null`; non-null `own E == null` rejected; temporary nullable null test
  rejected; narrowed var redundant comparison accepted; deref/method/borrow/
  move-to-non-null gates; `if (e != null)`, `if (e == null) else`, early
  return/break/continue narrowing, `while (e != null)` body narrowing,
  short-circuit `&&`/`||` narrowing, `when` subjectless guard narrowing;
  assignment `e = null` clears narrowing; assignment from non-null marks
  non-null; loop mutation clears facts after the loop; inline-lambda mutation
  and `return@` clear touched caller facts; `defer` body requires its own
  check and cannot establish caller facts; moved nullable rejected after move;
  `own T?` fields/arrays rejected; closure/function-type/interrupt/global/
  fixed/volatile rejections; nullable `own` in overloads (null matches
  `own E?`, ambiguous across two nullable owner overloads) and defaults.
- **IR (`OwnIrTest`):** `heapTryNew` lowers to `heapAllocZeroed` with null
  return; `e == null` / `null != e` emit i16 zero compare; nullable local
  null init/drop; assignment of null drops old handle then stores null; move
  of nullable handle stores null in source.
- **VICE (`OwnRunTest`):** recoverable OOM using `heapTryNew` (exhaust heap,
  null returned, body skipped, later allocation succeeds after free);
  `if (e != null)` mutation path; `if (e == null) return` recovery path;
  moving nullable owners; nullable parameter/return; null-handle drop skips
  user `Drop`; heap clean.
- Update `reference/Pointers.md`, `reference/Functions.md`,
  `reference/Stdlib.md`, `reference/Semantic notes.md`, `examples/own.kt`,
  and check off the `own T?` TODO item.

## 12. Builder calls (settled here)

- Approach 1 flow narrowing, scope locals/parameters/returns only.
- Keep `heapNew<T>` unchanged; add `heapTryNew<T>: own T?`.
- Nullable flag lives on `OWN`; no new TypeKind; handle width stays 2 bytes.
- Flow facts live with `Ownership` frames and merge across branches.
- Flow facts use the conservative loop/defer/inline-lambda rules above:
  loop bodies trust only fresh condition facts; loop-exit clears touched
  symbols; defer bodies see no inherited facts; inline-lambda exit clears
  touched caller facts.
- Short-circuit `&&`/`||` check right operand under the left's narrowing
  facts; the enclosing branch merge uses whole-condition facts.
- `own T?` fields/arrays rejected in this feature.
- `when (e)` with nullable owner subject stays rejected; subjectless `when`
  guards narrow.
- `NullLit` matches nullable owner parameters contextually in overload
  resolution; multiple matches report the existing ambiguous-overload error.
- REU compatibility is structural only; `reuOwn T?`/`reuTryNew` come with the
  next feature.

## 13. What's left to the builder

- Exact `Ownership` snapshot/merge API shape for non-null facts (extend the
  existing snapshot type or add parallel methods).
- Exact representation of mutation scopes/touched sets and how inline-lambda
  checking is wrapped without disturbing existing ownership frames.
- Exact helper names for condition facts and branch checking with reaching
  paths (`branchTerminates` reuse).
- Where to replace `sameType` with `assignableTo`/`isAssignable` for owner
  assignment, return, call/default/lambda-tail positions.
- Exact VICE OOM setup reused from the existing OOM test.
- Test file placement and example screen layout.
