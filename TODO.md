# TODO — features not yet implemented

Wolin v2 (this compiler) implements the language surface shipped in
`REFERENCE.md`. Working target is v2. This list tracks v2 items plus known
gaps moved from the code audit (2026-11-15).

Sources: spec §3 (v1 non-goals), §12 (out of scope), the diagnostic
catalogue in `UnsupportedTest`, and a code audit of 2026-11-15.


## This cycle — open

- [x] **Trait hierarchy** — supertraits (`trait S : Base`) and several traits
      per impl (`impl P : A, B`). Implemented with flattened vtable method
      slots, trailing ancestor vtable pointers for O(1) upcasting, and
      per-trait vtable disambiguation across overlapping trait impls.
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
- [x] **Capturing closures (Phase 1 — stack/`noescape`)** — uniform 4-byte
      `(fn_ptr, env_ptr)` closure cell ABI (`(A)->R`), `val` by-value and
      `var`/struct/array by-ref capture, nested capture propagation, and
      compile-time `noescape` enforcement (see
      `docs/superpowers/specs/2026-12-07-capturing-lambdas-design.md`).
- [x] **Capturing closures (Phase 2A — inline 2-byte `env_ptr` escaping closures)** —
      zero-heap inline packing into the 2-byte `env_ptr` slot when all captures
      are immutable scalars totaling `<= 2` bytes, allowing factories and
      globals to escape (`docs/superpowers/specs/2026-12-07-capturing-lambdas-design.md` §5.1).
- [x] **Capturing closures (Phase 2B — C64 heap-boxed escaping closures)** —
      C64 RAM heap allocation for escaping mutable or `> 2`-byte capturing
      closures: refcounted `HeapBox` upvalue cells, heap-allocated environment
      structs, explicit `freeClosure(f)` (safe no-op on inline and named
      functions), and double-free safety
      (`docs/superpowers/specs/2026-12-07-capturing-lambdas-design.md` §5.2,
      `stdlib/wolin/heap.wtk`).
- [x] **Higher-order `inline fun` lambda splicing (Phase 3)** — trailing-lambda
      syntax and direct IR splicing of higher-order `inline fun`s and their
      lambda arguments (zero indirect calls, zero closure cells/envs, non-local
      `return`, and cross-module globals/calls;
      `docs/superpowers/specs/2026-12-07-capturing-lambdas-design.md` §6).
- [x] **C64 RAM dynamic allocator** — free-list allocator in
      `stdlib/wolin/heap.wtk` (`heapInit`/`heapInitRange`, `heapAlloc`,
      `heapFree`, `heapIsAllocated`, `heapBytesFree`/`heapBytesUsed`,
      `heapNew<T>`/`heapRead<T>`/`heapWrite<T>`, `heapAllocFor<T>`), plus the
      Phase 2B closure runtime. REU 24-bit heap remains in
      `stdlib/wolin/reu_heap.wtk`.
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
