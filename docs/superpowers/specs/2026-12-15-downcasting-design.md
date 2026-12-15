# Trait Downcasting (`is`, `!is`, `as`) Design

**Status:** proposed 2026-12-15.
**Predecessors:**
- `docs/superpowers/specs/2026-12-01-trait-values-first-class-design.md`
- `docs/superpowers/specs/2026-12-06-struct-params-trait-hierarchy-design.md`
- `TODO.md`, section *References and owners*

**Scope:** checked runtime downcasting from trait values to concrete
structs, plus statically safe trait identity/upcast operations. This is the
fourth of five items in *References and owners*; `Rc<T>` remains the last
item.

---

## 1. Intent

A trait value is a 4-byte cell `(data pointer, vtable pointer)`. The static
type loses the concrete struct behind it. Kotlin-style `is` / `!is` and `as`
let code test or recover that concrete struct using the vtable already stored
in the value, without adding a runtime type header or changing the vtable
layout.

## 2. Goals

- `value is S` and `value !is S` where `value` has trait type `T` and `S` is a
  concrete struct implementing `T`. Result is `bool`.
- `value as S` performs the same runtime check and yields a struct view
  (`S`) on success; it faults on mismatch.
- Statically safe trait targets:
  - same trait `T is T` / `T as T` — always true / identity;
  - supertrait `T is U` / `T as U` where `U` is a supertrait of `T` — always
    true / existing trait upcast.
- Use the existing vtable symbol address (`@vt.<prefix>.<S>.<T>`) as the
  runtime type identity. No vtable format, dispatch, or RTA layout change.
- Update `reference/Traits.md`, `reference/Semantic notes.md`, and examples.
- Keep source evaluation order: `value` is evaluated once before the check.

## 3. Non-goals / anti-goals

- No downcast to a subtrait (`T` → `U` where `U : T`) or to an unrelated
  trait; deriving a subtrait vtable from a supertrait vtable needs extra
  type descriptors and a layout change.
- No `as?` safe cast: general nullable trait/struct types do not exist.
- No smart casts after `is` in conditions; use explicit `is` / `as`.
- No `when (x) { is S -> }` type-test entries in this item.
- No runtime downcast from scalar, struct, owner, array, closure, or enum
  expressions; source must be a trait value.
- No null/nonexistent struct checks: a trait value is non-null by
  construction.
- No changes to trait value ABI, trait method dispatch, upcast layout, or RTA
  pruning.

## 4. Approaches considered

| Approach | Verdict |
|---|---|
| **A — vtable-address identity; concrete struct targets only; faulting `as`** | **Chosen.** Existing static vtable symbols are unique per `(struct, trait)`; a pointer compare is enough for a struct target, including values upcast through supertraits. No layout or RTA changes. Trait identity/supertrait is static. |
| B — append a per-struct type-id/descriptor to vtables and add a type-id → subtrait-vtable lookup | Rejected for now: supports subtrait downcasts and `when` type tests, but changes vtable layout/offsets, pruning, and 6502 table size. |
| C — `is` only, no checked `as` | Rejected: cannot recover a struct view after a check; branches would still need field/method access on a trait value. |

## 5. Syntax and AST

- `buildNamedInfix` stops rejecting `isOperator`; builds
  `IsCheck(value, targetType, negated, type = unit)`.
  `negated` is true for `!is`.
- `typeRHS` handles `as`: parse the target as a type and build
  `AsCast(value, targetType, type = unit)`; chains are left-associative
  (`x as A as B`).
- Adjust the `typeRHS` grammar to parse a type after `as` (currently it
  accepts a prefix expression), while leaving the `COLON` type operation
  rejected as before.
- `as?` is rejected with
  `Safe cast 'as?' is not supported (use 'is' and 'as')`.
- Add sealed `Expr` nodes:
  ```kotlin
  data class IsCheck(val value: Expr, val targetType: WolinType,
                     val negated: Boolean, override var type: WolinType) : Expr
  data class AsCast(val value: Expr, val targetType: WolinType,
                    override var type: WolinType) : Expr
  ```
- Every AST walker that handles expressions must traverse both new nodes:
  capture/closure analysis, generic substitution/instantiation, constant
  expression collection, default-argument collection, `containsLocalDecl`,
  `varRefs`, free-variable/ownership scans, and the StmtEmitter slot
  preallocator.

## 6. Type rules

### Source and target validation

1. Resolve `targetType` with `resolveType` using the expression line.
2. Check `value` with `checkExpr(value, null)`. Its type must be
   `TypeKind.TRAIT`; otherwise:
   - `Type test requires a trait value, not X`
   - `Type cast requires a trait value, not X`
3. The resolved target must be `STRUCT` or `TRAIT`; otherwise:
   - `Type test target must be a trait or struct, not X`
   - `Type cast target must be a trait or struct, not X`
   (nullable/array/owner targets are rejected here or earlier by
   `resolveType`).
4. Source trait is `T = value.type.traitName`.

### Target checks

- **Target struct `S`**:
  - `S` must implement `T` (`implementsTrait(structDeclOf(S), T)`),
    including through a subtrait implementation; otherwise
    `Struct S does not implement trait T`.
  - `IsCheck` type is `bool`.
  - `AsCast` type is `S` (struct view). It is only usable in contexts
    that already allow a struct expression (field access, method receiver,
    read-only struct parameter, trait coercion); otherwise the existing
    `A struct value is not first class` rule applies.
- **Target trait `U`**:
  - `U == T`: static identity. `is`/`!is` are constant true/false after
    evaluating `value` once; `as` yields the same trait cell.
  - `isSubTrait(T, U)` (U is a supertrait of T): static success/upcast.
    `is`/`!is` constant after evaluating `value` once; `as U` performs the
    existing vtable upcast into a fresh trait cell.
  - `isSubTrait(U, T)` with `U != T` (subtrait downcast): reject with
    `Downcast from trait T to trait U is not supported`.
  - Otherwise (unrelated trait): reject with
    `Trait U is not a supertrait of T`.

`is` and `as` may be chained; each step imposes the same rules on the
previous expression's type.

### Struct view lifetime

`value as S` returns the `S` data pointer stored in the trait cell. It does
not copy the struct, move ownership, or introduce a drop. The view borrows
the same storage as the trait value; it must not outlive the underlying
struct. Because structs are not first class, it cannot be stored in a
variable, returned, or assigned as a struct value; field access, method
calls, and struct-parameter passing are allowed.

## 7. Lowering

### `IsCheck`

- Target struct `S`:
  1. Evaluate `value` once to a trait-cell address.
  2. Load the vtable pointer at cell offset `+2`.
  3. Compare with the static vtable symbol for `(S, T)`
     (`@"vt.<prefix>.<S>.<T>"`):
     `icmp eq ptr %vt, @vt...` for `is`, `icmp ne ptr` for `!is`.
  4. Result is `i1`.
- Target trait identity/supertrait:
  1. Evaluate `value` once for side effects.
  2. Return constant `true` for `is`, `false` for `!is` (supertrait case is
     always true for every valid trait value).

### `AsCast`

- Target struct `S`:
  1. Evaluate `value` once to a trait-cell address.
  2. Load vtable pointer at `+2`, compare with `@vt.<prefix>.<S>.<T>`.
  3. Branch to `ok` or `fail`.
  4. `fail`: emit the existing `brk` inline asm (`call void asm sideeffect
     "brk", ""()`) then `unreachable`; no exception and no fallback value.
  5. `ok`: load the data pointer from cell offset `+0`; result is that
     pointer, typed `S` for field/method/struct-parameter lowering.
- Target trait `U == T`: return the source trait cell address.
- Target trait supertrait `U`: allocate a 4-byte cell for the cast
  expression in the entry block (same preallocation mechanism as trait
  return/if cells) and use `storeTraitRef(cell, U, value)` so the existing
  supertrait vtable upcast runs.
- Struct-view lowering:
  - `ExprEmitter.structBase(AsCast)` returns the checked data pointer.
  - `ExprEmitter.lvaluePtr(AsCast)` returns the same pointer when a field
    assignment target or struct parameter needs the address.
  - Method calls and field reads/writes on `(value as S)` use that pointer;
    no copy is made.

### Vtables and RTA

- The check references the existing static vtable symbol directly. This is a
  constant address comparison.
- `ModuleEmitter.emitVtables` already emits every `program.vtables` entry
  (with pruned method slots as `ptr null`) and external declarations for
  other files, so cast references keep the symbol available without changing
  RTA. Vtable layout and trait dispatch are unchanged.

## 8. Diagnostics

- `Type test requires a trait value, not X` / `Type cast requires a trait
  value, not X`
- `Type test target must be a trait or struct, not X` / `Type cast target
  must be a trait or struct, not X`
- `Struct S does not implement trait T` (reuse existing wording)
- `Trait U is not a supertrait of T`
- `Downcast from trait T to trait U is not supported`
- `Safe cast 'as?' is not supported (use 'is' and 'as')`

## 9. Verification and docs

- Parser tests: `is`, `!is`, `as`, chained `as`, `as?` rejection.
- Sema tests: source must be trait; struct must implement source trait;
  trait identity/supertrait accepted; subtrait/unrelated rejected; non-target
  types rejected; `as S` allowed as receiver/field/param but not as a
  first-class struct value.
- IR tests: `is`/`!is` compare against the expected `vt` symbol and return
  `i1`; `as S` emits the compare, `brk`/`unreachable` failure path, and data
  load on success; `(x as S).field` and method calls use the data pointer;
  `as Super` emits a trait upcast into a preallocated cell; vtable symbol
  exists when no dynamic method slot is live.
- Update `reference/Traits.md` with `is`/`!is`/`as` semantics and limits;
  add diagnostics to `reference/Semantic notes.md`; extend an example (or
  add `examples/downcasting.kt`) with a trait value tested and cast to a
  concrete struct, and keep any expected output/run script current.
