# `own T` in Struct Fields and Arrays — Design

**Status:** proposed 2026-12-14.
**Predecessors:**
- `docs/superpowers/specs/2026-12-08-owning-pointers-and-drop-design.md`
- `TODO.md`, section *References and owners*

**Scope:** store `own T` handles in struct fields and local arrays, with
recursive drop of nested owners. This is the first of five items in
*References and owners*; `own T?`, `reuOwn T`, downcasting, and `Rc<T>`
remain later items.

---

## 1. Intent

`own T` is local/parameter/return-only today. A struct cannot own another
object, and an array cannot own objects, so RAII containers require manual
`heapFree` plus `defer`. This change makes structs and local arrays owning
containers while keeping zero runtime metadata: every owner is a 2-byte
handle, and the compiler emits cleanup at statically known offsets.

## 2. Goals

- `own T` as a struct field type and as a local array element type.
- Nested owners: struct in struct, array of owners, array of structs with
  owners.
- Automatic drop recursion at every scope exit, in reverse declaration
  order.
- Safe moves into fields/elements, replacement (drop old, store new), and
  move-out (zero source).
- All owner slots start as null handles, so a moved-from or unassigned slot
  never drops garbage.
- Reference and examples updated.

## 3. Non-goals / anti-goals

- No `own T` globals, fixed/dynamic-address locals, volatile storage,
  slices, `const`, interrupt handlers, or trait values.
- No `own` of an array (`own (T[N])`); only arrays *of* owners.
- No copy of the outer struct; structs stay storage-only and non-first-class.
- No recursive owner graph: a struct cannot own itself, directly or through
  another struct or array (`struct Node { var next: own Node }` is rejected).
- No `val` owner fields (no constructor/initializer path exists).
- No automatic user `Drop` call on a stack struct; `Drop::drop` remains the
  `own T` handle release hook. A heap `own T` whose struct has owner fields
  runs `T.drop()`, then recursively drops its owner fields, then frees.
- No generics, REU owners, nullable owners, downcasting, or `Rc<T>`.
- No runtime layout descriptors or drop tables.

## 4. Approaches considered

1. **Inline recursive cleanup at each cleanup site (chosen).**
   A local owning struct/array registers one aggregate cleanup entry. At
   exit the emitter walks its known layout, null-tests each owner handle,
   calls `T.drop()`, recursively drops nested owners, then `heapFree`.
   Matches existing recursive `emitStructDefaults` and the `defer` stack; no
   new ABI or symbols. Cost: cleanup code is duplicated per declaration
   site.
2. **Synthesized per-type drop helper.**
   Emit a hidden `__wolin.drop.<Struct>(ptr)` per owning struct type and
   call it from declarations. Smaller code for many sites, but adds
   synthesized cross-module declarations and a call layer.
3. **Generic runtime layout descriptor.**
   Runtime walks per-type field tables. Rejected: adds read-only metadata
   and interpreter code, against the zero-metadata ownership design.

Approach 1 was selected. Inline recursion is finite because ownership cycles
are rejected (§6).

## 5. Syntax and type rules

`own` binds to the element type; the array suffix applies to the owning
element:

```kotlin
struct Child { var hp: ubyte }
struct Holder {
    var child: own Child
    var kids: own Child[ubyte, 4]      // 4 owner handles
}
var localKids: own Child[ubyte, 4]     // local array of owner handles
```

Grammar change in `KotlinParser.g4`:

```antlr
typeReference
    : LPAREN typeReference RPAREN
    | OWN userType (arrayDeclaration)?
    | userType (arrayDeclaration)? (NL* CARON locationReference?)?
    | DYNAMIC
    ;
```

- `own T[N]` parses as `ARRAY(element = OWN(T), count = N)`.
- `own` of an array cannot be spelled anymore; `own T[]` becomes a slice of
  owners and is rejected. A slice of an owning struct (`Holder[]`) is
  rejected too because the element type contains an owner.
- `own T?`, `own own T`, and `own T^` stay rejected.
- `WolinType` keeps `TypeKind.OWN` with `elementType`. `sizeOf(OWN) = 2`;
  `own` of a struct and array element `OWN` resolve the element struct and
  require `TYPE_PARAM` support for generic inline templates.

**Owning aggregate.** A type *contains an owner* if it is `OWN`, an array
whose element contains an owner, or a struct with a field containing an
owner (carrying a visited-struct set to stop recursion in the predicate).

Allowed storage:

- struct fields: `own T`, arrays of `own T`, nested structs containing
  owners (`var inner: Holder`), and arrays of owning structs
  (`var list: Holder[ubyte, 4]`);
- local variables: `own T` (existing), `own T[N]`, structs containing
  owners, arrays of structs containing owners;
- parameters/returns: direct `own T` (existing). Owning aggregate arrays
  are not valid as parameter, return, trait-method, or slice view types.

Rejected storage for any owning aggregate:

| Position | Diagnostic |
|---|---|
| globals (`var`/`val`, fixed address) | `own T is not allowed in globals` |
| local with `^0xADDR` / `^CPU.*` (`T^expr` views are borrows) | `own T cannot have an explicit address` |
| `volatile` local, field, or `volatile struct` | `own T is not allowed in volatile storage` |
| interrupt handler declaration/param/return/local | `own T is not allowed in an interrupt handler` |
| slice element containing an owner | `own T is not allowed in array views` |
| owning array as parameter/return/trait method | `own T arrays are only allowed as local variables or struct fields` |
| whole-array assignment of an owning array | `Cannot assign an owning array; assign elements instead` |
| ownership cycle (`own` self or mutual) | `Struct X contains itself through own` |
| non-inlined closure capture/function type | existing `own T is not allowed in non-inlined closures` / `function types` |

## 6. Struct fields

- An `own T` field is a 2-byte handle in the packed layout. `prepareFieldType`
  does not recurse into the element type for layout.
- Nested owning struct fields are allowed in every normal layout form:
  `var inner: Holder`, `var list: Holder[ubyte, 4]`, `var owner: own Child`,
  and `var owners: own Child[ubyte, 4]`. An owning struct field is by-value
  storage; its owner leaves participate in the outer struct's zeroing and
  cleanup recursion.
- Recursive ownership is rejected with `Struct X contains itself through
  own`: an ownership cycle would make inline cleanup recurse forever at
  compile time. The existing by-value `Struct X contains itself` check stays;
  extend the field graph check to include `OWN` and arrays whose element
  contains an owner. Rejecting cycles keeps approach 1's inline emission
  finite without a synthesized helper.
- Owner fields must be `var`: `own T field X must be var`.
- Owner fields cannot have an initialiser:
  `Struct field X of own type cannot have an initialiser`.
- The element type must have a visible `impl T : Drop` (including through an
  ancestor trait) and `wolin.heapFree` must exist, checked after impls are
  prepared. Array-of-owner fields validate the same for their element type.
- The checker stores the resolved `OwnCleanup` on each owner field
  (`GlobalDecl.ownCleanup`); cleanup recursion reads it from the struct
  declaration. For arrays of owners, the same field cleanup applies to each
  element.
- `isStructFieldType` accepts `OWN`; `isScalarFieldType`/array validation
  treat `OWN` as a 2-byte element (explicit count/address-space checks apply).
- A struct containing owners cannot be copied or assigned as a whole — this
  is already rejected by `A struct value is not first class`. Passing it to
  a struct parameter or borrow remains a pointer borrow, not a move.
- Whole-array assignment (`b = a`) of an owning array or an array of owning
  structs is rejected with `Cannot assign an owning array; assign elements
  instead`. Owning arrays are storage-only; they are not copied, passed to
  functions, returned, or viewed through slices.
- `val` struct roots and `val` fields: assigning, replacing, or moving out of
  an owner field mutates storage and is rejected through the existing
  `valRootOf`/`valFieldOf` rules. Borrowing the *object* through a `val`
  binding (e.g. `var h: Holder` is not required for `hpOf(h.child)`) keeps
  the existing owner rule: the handle is immutable, the pointee is not, so
  passing `h.child` to `T^`/`var T^` does not rewrite the handle.

## 7. Local arrays and initialisers

- Local `own T[N]` arrays store `N` 2-byte handles. Their `LocalDecl`
  carries the resolved `OwnCleanup` for the element type.
- Local arrays of structs that contain owners are stack blobs; each element
  is dropped recursively at scope exit.
- Before defaults/initialiser, the declaration zeroes every owner handle slot:
  - struct: every owner field leaf (recursively through nested structs and
    arrays);
  - array of owners: every element;
  - array of structs: every element's owner leaves.
  Non-owner fields keep current behaviour (uninitialised unless defaulted).
- Array list initialisers for `own T[N]` move each listed element expression
  in and leave the remaining prefix-fill slots null:
  `var kids: own Child[ubyte, 4] = [makeChild(), makeChild()]`.
  The checker validates each element as an `own` move source and marks
  named owner sources moved.
- Local struct-array positional list initialisers may initialise `own`
  fields with move expressions (the value is moved into the field slot);
  omitted owner fields remain null. Global struct-array initialisers stay
  constant-only and globals containing owners are rejected.
- Existing array count/size validation applies; domain-sized `own T[uword]`
  is rejected because 2-byte elements exceed 64 KiB.
- Owning arrays (an array whose element contains an owner) are valid only as
  local variables and struct fields. As a parameter, return, trait-method,
  slice view, or global type they are rejected (table in §5).

## 8. Moves, replacement, and access

- **Move into** an owner field or element:
  - Declaration/initialiser: `var h = ...` field assignment
    `h.child = makeChild()`; array `kids[i] = makeChild()`.
  - Existing `own` local initialisation/assignment/argument/return move
    logic stays.
  - For field/element replacement, evaluate the target base/index and then
    the RHS first; then drop the old handle at the target slot (null-tested);
    then store the new handle. This matches existing `var e: own T`
    reassignment.
- **Move out** of an owner field/element: `val c: own Child = h.child`,
  `val c: own Child = kids[i]`, passing to an `own T` parameter, returning.
  - Extend `validateOwnMoveSource` to accept `VarRef`, `Call`,
    `MemberAccess`, and `ArrayAccess` whose type is `OWN`.
  - Moving out of a field/element requires a mutable lvalue root: reject
    `val` struct roots, `val` fields, read-only views
    (`valRootOf`/`valFieldOf`).
  - Lowering loads the handle from the target address and stores a null
    pointer back (`emitMove` extended to `MemberAccess`/`ArrayAccess`).
  - Static use-after-move tracking remains per named owner symbol; moving
    out of a field/element has no per-path checker state — runtime nulling
    makes double moves/drops safe (second drop is a no-op; dereferencing a
    moved-from handle faults as any unsafe pointer). Document as best-effort.
- **Reading/borrowing an owner field/element:**
  - `h.child.hp`, `h.child.method()`, `kids[i].hp` load the handle as the
    struct base. `checkOwnReceiver` accepts an `own` receiver only when it is
    an lvalue (`VarRef`, `MemberAccess`, `ArrayAccess`, `ThisRef` through a
    field); temporaries (`makeChild().hp`) keep
    `own T must be bound to a local variable`.
  - Auto-borrow to `T^`/`var T^` accepts an owner field/element lvalue, not
    only a `VarRef` owner. Borrowing a field does not move it.
  - Emitter: `structBase`, `emitMemberAccess`, `emitArrayAccess`, and
    `emitCallArg` load the handle from the lvalue slot where the expression
    type is `OWN`; `lvaluePtr`/`memberAddress`/`arrayElementPtr` still give
    the handle's storage address for moves/replacement/drops.

## 9. Drop and cleanup

Use the existing `defer` stack; each owning local/parameter registers one
cleanup entry in declaration order.

**Aggregate cleanup** (`CleanupKind.Aggregate(base, type)` or equivalent):

- `STRUCT`: walk fields in reverse declaration order. Only fields whose type
  contains an owner are emitted:
  - `OWN` field: `emitDropHandle(fieldAddress, field.ownCleanup, elementStruct)`;
  - `STRUCT` field: recurse at the field address;
  - `ARRAY` field: recurse on the array at the field address.
- `ARRAY`: walk elements from last to first using a counted IR loop (do not
  unroll large arrays). For element `OWN`, drop the handle at the element
  address; for element `STRUCT` containing owners, recurse; element stride is
  the element type's byte size (`OWN` = 2).
- Every handle drop is null-tested before `T.drop()`/`heapFree`, so
  moved-from and never-assigned slots are no-ops.

**Handle drop with nested owners** (`emitDropHandle`):

1. load handle, null test;
2. call concrete `T.drop()`;
3. recursively drop the `T` struct's owner fields at the handle address
   (user fields are still live during step 2);
4. call `heapFree(handle)`.

For a struct with no owner fields, steps 1, 2, 4 are unchanged. Drop symbols
and `heapFree` symbols used by aggregate fields are recorded in
`dropMethodSymbols`/`dropFreeSymbols` as today so cross-module declarations
are emitted.

**Ordering:** fields reverse declaration order, array elements last-to-first,
and outer cleanup scopes remain LIFO with `defer` and other owner cleanup
entries. A local `var h: Holder` declared after `defer { d1 }` drops all its
owned fields before `d1`.

**Struct-array initialiser lowering:** owner field values in a local
struct-array list initialiser use `emitMove` into the field address after
zeroing; existing nested struct field-list emission continues for `STRUCT`
fields.

**Heap objects with owner fields:** `heapNew<T>` currently allocates an
unzeroed block despite `reference/Stdlib.md` saying zeroed. Add an internal
`heapZero(ptr, bytes)` helper in `stdlib/wolin/heap.kt` and call it from
`heapNew<T>` and `heapAllocFor<T>` after successful allocation (leave plain
`heapAlloc` and closure-runtime allocations unchanged). The `heapNew<T>`
body then sees null owner handles, so an omitted `v.child` stays null and
`v.child = makeChild()` drops the old null handle harmlessly. Raw
`heapWrite<T>` over memory from plain `heapAlloc` does not zero; document
that creating an owning struct through raw `heapAlloc` requires the caller
to zero it (or use `heapNew`/`heapAllocFor`). `heapWrite`/`heapRead`
existing-object views keep the normal replacement rule.

## 10. Checker/metadata changes

- `TypeChecker`: owning-aggregate predicate; extend `resolveType`,
  `prepareStruct`/`prepareFieldType`/`isStructFieldType`, struct field
  validation, global/local/address/volatile/interrupt/slice/param checks,
  `checkAssign` for `MemberAccess`/`ArrayAccess` `OWN` targets and whole
  owning-array assignment rejection, `checkArrayInit`/struct-array field
  lists, `validateOwnMoveSource`, `checkBorrowArg`, `checkOwnReceiver`,
  `moveOwnValue`, `ownCleanupFor` reuse for field/array element types, and
  transitive `ownUsingFuns` recording.
- AST: `GlobalDecl.ownCleanup` for owner struct fields; existing
  `LocalDecl.ownCleanup` also holds the cleanup for `own` array elements;
  no new AST expression node. `CleanupKind` gains an aggregate cleanup kind.
- Emitters:
  - `StmtEmitter`: zero owner slots on local owning struct/array
    declarations; register aggregate cleanup; emit aggregate drop loops;
    extend `emitDropHandle` for nested fields; array/struct-array
    initialisers move owner values.
  - `ExprEmitter`: own lvalue move/load/store support in `emitMove`,
    `structBase`, `emitMemberAccess`, `emitArrayAccess`, `emitAssign`
    (drop old then store new for fields/elements), and existing call/return
    move paths.
  - `GlobalInitEmitter`: no owner globals; confirm rejection prevents owner
    paths.
  - `stdlib/wolin/heap.kt`: zeroed allocation helper used by `heapNew<T>`
    and `heapAllocFor<T>`.

## 11. Diagnostics

New:

- `own T field X must be var`
- `Struct field X of own type cannot have an initialiser`
- `own T is not allowed in volatile storage`
- `own T is not allowed in array views`
- `own T arrays are only allowed as local variables or struct fields`
- `Struct X contains itself through own`
- `Cannot assign an owning array; assign elements instead`

Changed/extended:

- `own T is not allowed in globals` — also any struct/array containing an
  owner.
- `own T cannot have an explicit address` — also owning aggregates.
- `own T is not allowed in an interrupt handler` — also owning aggregate
  locals/params/returns.
- `Borrow argument must be an owned variable, not a temporary owner` —
  owner field/element lvalues are accepted; temporaries still rejected.
- Remove `own T is not allowed in struct fields` and
  `own T is not allowed in arrays` from the rejection catalogue; update the
  `OwnTest` assertions that pinned them.

Existing borrowed diagnostics remain unchanged (`own T has no Drop impl`,
`own T requires wolin.heapFree`, `use of moved value`, `cannot move X while
it is borrowed`, etc.).

## 12. Testing

- **Sema:** owner field accepted with Drop; missing Drop rejected; `val`
  owner field rejected; field initialiser rejected; self-owning and mutual
  owning cycles rejected; nested owning struct fields accepted; owner array
  accepted and whole-array assignment rejected; owner slice/array
  param/return rejected; globals/fixed-address/volatile/interrupt rejection
  (including transitive owning structs); move-in/move-out validation; `val`
  root/field move-out rejected; borrow of owner field/element accepted;
  temporary owner receiver still rejected; array initialiser and struct-array
  initialiser validation.
- **IR:** struct with owner field emits zero-init, null tests, drop calls,
  nested drop order, `heapFree`; array of owners loops over elements in
  reverse; local owning struct cleanup interleaves LIFO with `defer`;
  replacement emits RHS before old-handle drop; move-out stores null at the
  source field/element; loading a handle through a field/element receiver;
  `heapNew`/`heapAllocFor` zero the block.
- **VICE 6502 (`OwnRunTest`):** owner child field drops once and heap is
  clean; nested struct/array of owners drops all handles in order; replacing
  a child drops the old object; moving out zeroes the field and drops once;
  array of owners initialised from list and reassigned; struct array with
  owner fields; borrow mutates a field-owned object; a moved-from slot does
  not double-free; `heapNew<Holder>` with an omitted owner field leaves a
  null handle.
- Update `OwnTest` rejection tests and diagnostic catalogue (`Semantic
  notes.md`). Existing `OwnIrTest`/`OwnRunTest` must stay green.

## 13. Documentation and examples

- `reference/Pointers.md`: owner fields/arrays, recursive drop, zeroing,
  move-in/out, restrictions, best-effort comment for field/element moves.
- `reference/Structs.md`: owner field/array rules, move-only outer struct.
- `reference/Arrays.md`: `own T[N]` local arrays and struct-array
  initialisers.
- `reference/Functions.md`: borrow/struct param behavior for owning structs.
- `reference/Semantic notes.md`: diagnostics table updates.
- `reference/Stdlib.md`: clarify `heapAlloc` is unzeroed; `heapNew` and
  `heapAllocFor` zero the block.
- `examples/own.kt`: demonstrate an owning struct field, a local owner array,
  replacement, and move-out; keep the final heap-clean screen output.
- `TODO.md`: check off the `own T in struct fields and arrays` item after
  verification.

## 14. Builder calls (settled here)

- `own` binds to the element type; array suffix applies to the owner.
- Storage-only local arrays and struct fields; globals/fixed/volatile/slices
  rejected.
- Local aggregate cleanup is inline recursive emission (no helper ABI).
- Owner slots are zeroed at declaration; moved-from slots are zeroed at move.
- Heap `own T` release calls user `drop()`, then recursively drops nested
  owner fields, then `heapFree`.
- Stack structs do not call user `Drop`; only their contained owners drop.
- `val` owner fields rejected.
- Ownership cycles are rejected; cleanup uses inline recursion only on a
  finite acyclic ownership graph.
- `heapNew<T>` and `heapAllocFor<T>` zero their block so owner fields start
  null; raw `heapAlloc` stays unzeroed.
- Owning arrays are storage-only; whole-array assignment, parameters,
  returns, and slices reject.
- Struct loops use counted IR loops, not unrolled per-element code.

## 15. What's left to the builder

- Exact IR loop form for array cleanup/zeroing (entry-block scratch slot via
  `allocateFrameSlots` or SSA phi loop).
- Exact ownership-cycle check placement in `prepareStruct` (must handle
  nested structs declared later and arrays of owners).
- How `heapNew<T>` zeroing is spelled in `heap.kt` (inline loop vs
  internal `heapZero` function); the design fixes the behavior, not the
  implementation shape.
- Placement of the new post-impl validation pass for owner fields and
  owning-aggregate local checks.
- Test file placement and example screen layout.
