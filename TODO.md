# TODO — features not yet implemented

Wolin v2 (this compiler) implements the language surface shipped in
`REFERENCE.md`. Working target is v2. This list tracks v2 items plus known
gaps moved from the code audit (2026-11-15).

Sources: spec §3 (v1 non-goals), §12 (out of scope), the diagnostic
catalogue in `UnsupportedTest`, and a code audit of 2026-11-15.

## This cycle — landed

### 2026-12-01 — trait values first-class

Design: `docs/superpowers/specs/2026-12-01-trait-values-first-class-design.md`.
Plan: `docs/superpowers/plans/2026-12-01-trait-values-first-class.md`.

- [x] Trait returns (`fun f(): Shape`) and trait-typed struct fields.
- [x] A trait return carries the cell's *contents* — the two 16-bit
      pointers packed into one 32-bit value — and the caller unpacks them
      into a fresh cell. The callee's storage may die with the call.
- [x] A trait-typed struct field is a 4-byte cell in the struct's layout.
      It has no initialiser: the field must be assigned before it is read.
- [x] A trait method may return a trait, but not its own trait. A
      fixed-address function cannot return a trait: no CPU register holds a
      cell.
- [x] An `if`- or `when`-expression whose branches are structs unifies to
      the expected trait type.

## This cycle — open

- [ ] **Trait hierarchy** — supertraits (`trait S : Base`) and several traits
      per impl (`impl P : A, B`). Needs grammar work (the trait and impl
      rules allow no supertype list and one trait only) plus a vtable slot
      layout and the method obligations an implementor inherits.
- [ ] **Downcasting** — `as` / `is` on trait values. The grammar already
      parses both; the analyser rejects them. Needs a runtime type identity;
      the vtable address is the cheapest one available. Depends on the
      vtable shape the hierarchy item settles.
- [ ] **Associated types and constants** — `trait S { type Item }` and
      `trait S { const val K: ubyte }`. Independent of the items above.
- [ ] **Method overloading** — several methods with one name on a struct.
      Needs a mangling change: the symbol is `<file>.<struct>.<method>`, so
      two overloads collide.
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
- [ ] **Capturing closures** — upvalue capture; on the 6502 the most
      expensive feature in the set. Non-capturing function literals are v1.
- [ ] **Array bounds checking and a dynamic allocator** — v1 arrays are
      fixed-address or global, with no bounds checks.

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
      other than `xor` (`a and b`, `a shl b`, …).
- **Imports:** `import … as <alias>`.
- **Coroutines:** suspend.
- **Double:** double precision types
