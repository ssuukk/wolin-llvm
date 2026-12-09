# Struct array initialisers — Design

**Status:** proposed.
**Date:** 2026-12-09.
**Scope:** positional list initialisers for arrays whose element type is a struct. No struct values, copying, comparison, parameters-by-value, or returns.

---

## 1. Intent

An array of structs can be declared, but not initialised. Today every element starts at its field defaults and the program must assign fields one by one. This adds a declaration initialiser that writes selected fields of each element without introducing a struct value.

```kotlin
struct Point {
    var x: ubyte
    var y: ubyte
}

var points: Point[ubyte, 2] = [[10, 20], [30, 40]]

fun main() {
    var local: Point[ubyte, 2] = [[1, 2], [3, 4]]
    while (true) {}
}
```

## 2. Decisions

- **Syntax.** A nested list is a positional field list. Inner lists are not array literals; they are never values and cannot appear outside a struct-array initialiser.
- **Field order.** Values map to fields in declaration order. Nested struct fields take another nested list. Fewer values than fields is allowed: omitted fields keep their declared initialiser. A local field without an initialiser stays uninitialised, matching existing local struct semantics; a global field without an initialiser is zero because global storage is zero-initialised.
- **Explicitly uninitialisable fields.** Array, trait, and function fields cannot be named in a field list. They are omitted and keep their defaults; a local field without a default stays uninitialised. Naming one is a compile error: those types are storage or references, not scalar values.
- **Local arrays.** Field expressions may be runtime expressions. The element's field defaults are applied first, then the explicit field values, in field and element order. Fields without a default stay uninitialised, as in any local struct.
- **Global arrays.** Field expressions must fold at compile time. Module storage stays zero-initialised; fixed-address global storage is not zero-filled. Field defaults and then the explicit values are stored by the file's init function. **Local fixed-address arrays** share the local path: field expressions may be runtime values, and their stores are volatile.
- **`const val` struct arrays** remain rejected: `const` arrays require scalar elements.
- **No copy.** The initialiser writes fields directly into the element's storage. No struct value is formed, loaded, or stored.

## 3. Non-goals

- Struct literals in expression position, constructors, assignment, copy, comparison.
- Struct parameters by value or struct returns.
- Named-field initialisers such as `Point(x = 1, y = 2)`.
- Initialising inline array fields through an element list.
- Per-field fixed addresses inside a struct.
- Bounds checks or runtime length metadata.

## 4. Approaches considered

| Approach | Verdict |
|---|---|
| Positional nested lists (`[[1, 2], [3, 4]]`) | **Chosen.** Already parses, no grammar change, recursive for nested structs, keeps structs as storage. |
| Named field literals (`[Point(x = 1, y = 2)]`) | Rejected: needs a struct-literal grammar and construction semantics; pulls in the value model this work avoids. |
| Generator only (`{ i -> ... }`) | Rejected: cannot express per-element field values without a struct value or field-level generator syntax. |

Positional lists are order-sensitive: reordering struct fields changes the meaning of existing initialisers. This is the cost of the smallest syntax and is documented in `reference/` .

## 5. Diagnostics

- An array-of-struct initialiser element that is not a list: `Struct array initialiser element must be a field list`.
- More values than the struct has fields: `Too many fields for struct <S> in array initialiser`.
- A named array, trait, or function field: `Struct field <F> cannot be initialised in a struct array initialiser`.
- A nested struct field with a non-list value, or a scalar field with a list: existing type-mismatch error (`Attempt reassign ...` / `... is not a <type>`).
- A global field expression that does not fold: `global initialiser must be a constant expression`.
- Too many elements, as today: `Too many array elements: N for a M-element array`.

## 6. Implementation sketch

- **Sema.** `TypeChecker.checkArrayInit` stops rejecting `TypeKind.STRUCT` elements. For a struct element it validates each inner list recursively against the struct's fields, rejecting explicit array/trait/function fields. Global struct-array initialisers are not folded as a whole; each scalar field expression is checked for constness. The existing `ArrayLiteral` outer node is reused; inner lists keep no value type and are interpreted by the emitter from the expected struct.
- **Local IR.** `StmtEmitter.emitLocalArrayInit` gains a struct branch: for each element, compute the element base, then for each supplied field compute its field address and store its value. `StmtEmitter.emitArrayInit` (fixed-address local) shares the same helper. Defaults are emitted before the explicit fields for struct arrays; scalar array ordering is unchanged.
- **Global IR.** `GlobalInitEmitter` currently applies struct-array defaults and stops. It also emits the explicit field stores after the defaults, using folded constant spellings for globals and volatile stores for fixed addresses. Module data emission stays `zeroinitializer`.
- **No ABI or type-system changes.** `TypeKind.STRUCT`, `TypeMapper`, mangling, and the trait/vtable model are untouched.

## 7. Verification

- **Sema:** accept positional lists for global/local/fixed arrays; prefix fill; nested structs; omitted fields; reject non-list elements, too many fields, explicit array/trait/function fields, wrong field types, non-constant global values.
- **IR:** element field offsets, nested field stores, defaults-before-values ordering, volatile stores at fixed addresses, global init stores, zeroinitializer data.
- **VICE:** global, local, nested-struct, and fixed-address struct arrays execute and read back the expected bytes.
