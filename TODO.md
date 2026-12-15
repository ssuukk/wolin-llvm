# TODO — features not yet implemented

Wolin v2 (this compiler) implements the language surface documented in
`reference/`. Working target is v2. This list tracks v2 items plus known
gaps moved from the code audit (2026-11-15).

Sources: spec §3 (v1 non-goals), §12 (out of scope), the diagnostic
catalogue in `UnsupportedTest`, and a code audit of 2026-11-15.

## References and owners

- [x] **Reference counting (`Rc<T>`)** — shared ownership as a separate
      copyable handle for the cases a single owner cannot express, via
      `rcNew`/`rcTryNew`, automatic retain/release, nullable `Rc<T>?`, `var`
      struct fields and local arrays. Cycles are not collected and leak.
- [x] **`own T` in struct fields and arrays** — move-only outer structs,
      including drop recursion for nested owners. `own` now also lives in
      `var` struct fields and local arrays; globals and recursive ownership
      are rejected.
- [x] **REU-backed owners (`reuOwn T`)** — ownership for
      `stdlib/wolin/reu_heap.kt` objects via `reuNew`/`reuTryNew`, with implicit
      pin/unpin on access and borrow and nullable `reuOwn T?`. Allowed only as
      locals, parameters, or returns; `reuAlloc` still returns `udword`.
- [x] **Nullable owners (`own T?`)** — recoverable OOM via `heapTryNew<T>`,
      null checks, and flow narrowing. Allowed only as locals, parameters, or
      returns; `heapNew` still returns a zero `own T` and is unrecoverable.
- [x] **Downcasting** — `is` / `!is` / `as` on trait values. Struct checks
      compare the cell's vtable pointer with the static `(struct, trait)`
      vtable symbol; `as S` faults with `brk` on mismatch and yields a
      non-owning struct view. Same-trait and supertrait targets are static;
      subtrait downcasts and `as?` are rejected.

## Others

- [ ] **Associated types and constants** — `trait S { type Item }` and
  `trait S { const val K: ubyte }`.


## Design-level v2 items (spec §3 and §12)

No plan yet. Each was deferred from v1 for the stated reason.

- [ ] **Exceptions** (`try` / `catch` / `throw`) — LLVM exception handling
      does not exist on the MOS backend (no unwinder); needs a hand-written
      runtime.
- [ ] **Classes and objects** — the packed struct layout, field
      addressing, methods, static trait dispatch, and dynamic trait
      dispatch now exist; the object model and constructors remain.
- [ ] **Array bounds checking** — v1 arrays are fixed-address or global with no
      bounds checks.

## Rejected today — diagnostic catalogue, no date

The grammar is the full Kotlin grammar, so almost everything parses; the
analyser rejects each construct with `Unsupported construct: <name>`. The
catalogue is pinned by `UnsupportedTest` so a silent acceptance fails CI.
Nothing below has a plan; several are unlikely to ever be implemented.

- **Types and declarations:** generics, inheritance, constructors, `vararg`,
      annotations, type aliases, nullable types (`T?`), `dynamic`, multiple
      variable declarations (`var x, y`), nested functions, anonymous
      functions, property accessors (`get` / `set`), delegated properties
      (`by`).
- **Expressions and operators:** `as` / `as?`, `is` / type tests, safe calls
      (`?`), elvis (`?:`), ranges and `in`, `!!`, callable references (`::`),
      collection literals, object literals, `this` / `super`, infix calls
      other than `xor`, `shl`, `shr`, `ushr` (`a and b`, `a gcd b`, …).
- **Imports:** `import … as <alias>`.
- **Coroutines:** suspend.
- **Double:** double precision types
