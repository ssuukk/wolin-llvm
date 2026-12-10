# Generic trait bounds — design

**Status:** approved by the requesting user with "plan and implement it".

## Intent

Allow a generic function's type parameter to carry a trait bound:

```kotlin
fun <T : Shape> areaOf(s: T): uword { return s.area() }
```

Without the bound, a generic template body is never type-checked and a
type-parameter receiver has no methods, so a generic body cannot call any
trait method. The bound names the method set the body may use and requires
every explicit type argument to satisfy it.

## Goals

- Parse and retain `fun <T : Trait>`; reject a bound that is not a trait.
- Check every instantiation: `f<Rect>` requires `Rect` to implement the
  bound, `f<IoStream>` requires `IoStream` to be assignable to it.
- Let a monomorphised body call the bound's methods on a `T` parameter,
  `T^` view, or `T` local.
- Keep the runtime model unchanged: no bound metadata, no runtime checks.

## Non-goals

- Type-argument inference; explicit `<Rect>` at every call remains.
- Multiple bounds, `where` clauses, generic structs or traits.
- Bounds on methods: member calls reject explicit type arguments today, so a
  method type parameter cannot be instantiated from source and cannot use a
  bound.
- Returning, copying, comparing, or assigning `T` when `T` is a struct
  (structs are not first-class). `own T` works as it does today; a
  `T : Drop` bound only moves the missing-impl error to the call site.

## Constraints

- Generic templates are not body-checked; each monomorphised copy is
  checked after substitution (`TypeChecker.instantiateGenericFun` →
  `substituteFunDecl` → `checkFunction`). The bound therefore needs no
  template-body checking: the concrete check resolves a struct argument's
  call statically and a trait argument's call through the vtable.
- Type parameters are explicit at every call and the mangled symbol already
  includes the type tag, so bounds add no mangling or caching dimension.
- Code size grows only per instantiation, as with any generic today.

## Approaches considered

1. **Bound as instantiation constraint, resolved at declaration (chosen).**
   Store the bound on the template, resolve it once when the declaring file
   is checked (so unknown or non-trait bounds fail early), and validate each
   type argument in `instantiateGenericFun` with the existing assignability
   rule. The body stays unchecked until monomorphisation, where existing
   struct-receiver resolution produces a static call and existing trait
   receiver resolution produces a vtable call.
2. **Bound as an implicit trait parameter.** Coerce `s: T` to a 4-byte
   cell before the call. Rejected: loses the concrete type inside the body,
   adds a temporary and an indirect call, and is exactly the behavior a
   bound is meant to avoid.
3. **Bound as a devirtualisation hint with inference.** Add inference and
   specialize only call sites that happen to pass a struct. Rejected for
   this change: inference is independent and larger, and the constraint
   check is still required for correctness.

## Decisions

- One bound per type parameter, written `T : Trait`; the grammar already
  accepts it.
- The bound must name a trait. A struct bound is rejected: structs have no
  inheritance, no subtyping, and a bound gives no field access, so a struct
  bound would only permit exactly one instantiation.
- A type argument satisfies the bound when it is a struct implementing the
  bound trait, the bound trait itself, or a subtrait of it. This reuses
  `isAssignable`, the same rule as a trait-typed parameter.
- Bounds are resolved when the declaring file is checked
  (`validateGenericTemplate`), so an unknown name or a struct bound is an
  error even if the template is never instantiated.
- The instantiation check runs in `instantiateGenericFun` after type
  arguments are resolved, before the monomorphised cache lookup.
- No code generation changes: the body of a monomorphised copy is checked
  as today, so a struct instantiation calls the impl directly and a trait
  instantiation dispatches through the vtable.

## Error messages

- Non-trait bound, at declaration: `Bound of type parameter T must be a trait, not R`
- Unsatisfied bound, at the call: `Type argument R does not satisfy bound Shape of type parameter T`
- Unknown bound name: the existing `Unknown struct Shape` from `resolveType`.

## What is left to the builder

Exact test names, the shape of the `FunDecl` field holding bounds, and the
docs wording. The behavior above is fixed.
