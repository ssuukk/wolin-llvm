# TODO — features not yet implemented

Wolin v2 (this compiler) implements the language surface shipped in
`REFERENCE.md`. Working target is v2. This list tracks v2 items plus known
gaps moved from the code audit (2026-11-15).

Sources: spec §3 (v1 non-goals), §12 (out of scope), the diagnostic
catalogue in `UnsupportedTest`, and a code audit of 2026-11-15.


## Implemented this cycle

- [x] **Owning pointers (`own T`), borrows (`T^`, `var T^`), and `Drop`** —
      heap-allocated struct owners with move semantics, best-effort move
      checking, automatic `Drop` at every scope exit, auto-borrowed view
      parameters, and OOM/interrupt guards. `heapNew<T>` returns `own T`.
      Implemented 2026-12-08; see `REFERENCE.md` and `examples/own.wtk`.

## This cycle — open

- [ ] **Reference counting (`Rc<T>`)** — shared ownership as a separate
      library/type for the cases a single owner cannot express. Cycles and
      the refcount header cost are out of scope for `own T`.
- [ ] **`own T` in struct fields and arrays** — move-only outer structs,
      including drop recursion for nested owners. `own` is local/parameter/
      return-only in v1.
- [ ] **REU-backed owners (`reuOwn T`)** — ownership for `stdlib/wolin/reu_heap.wtk`
      objects, with pin/unpin on borrow. `reuAlloc` still returns `udword`.
- [ ] **Nullable owners (`own T?`)** — recoverable OOM. v1 treats a zero
      owner from `heapNew` as unrecoverable, with a fault on dereference.

- [ ] **Downcasting** — `as` / `is` on trait values. The grammar already
      parses both; the analyser rejects them. Needs a runtime type identity;
      the vtable address is the cheapest one available. Depends on the
      vtable shape the hierarchy item settles.
- [ ] **Associated types and constants** — `trait S { type Item }` and
      `trait S { const val K: ubyte }`. Independent of the items above.
- [ ] **Generic trait bounds** — `fun <T : Shape> f(x: T)`. The grammar
      already accepts a bounded type parameter; the analyser has no type
      parameters at all, so this needs type-parameter scope and
      monomorphisation. The largest item of the six.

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
