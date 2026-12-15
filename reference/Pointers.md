## Owning pointers (`own T`), borrows (`T^`), and `Drop`

`own T` is a 2-byte owning pointer to a heap-allocated struct. It has a single
owner, moves instead of copying, and is released automatically at scope exit.
Owners can also live in struct fields and local arrays, where the compiler
recursively drops them.

```kotlin
package app
import wolin.*

struct Entity {
    var id: ubyte
    var hp: ubyte
}

struct Squad {
    var leader: own Entity          // owning struct field
    var members: own Entity[ubyte, 4] // array of owner handles
}

impl Entity : Drop {
    fun drop() {
        print("drop")
    }
}

fun make(): own Entity {
    return heapNew<Entity> { e ->
        e.id = 1
        e.hp = 90
    }
}

fun main() {
    val e: own Entity = make()
    e.hp = 80              // fields stay writable through a val handle
    // main returns: drop(e) runs, then the block is freed
}
```

**Declaration and use:**

- `own T` is a scalar type stored in a 2-byte slot. `T` must be a struct with
  a visible `impl T : Drop`; scalars, traits, slices, type parameters, nested
  `own own T`, and an explicit fixed/CPU address are rejected. `own T?` is the
  nullable form described below.
- `own` binds to the element type: `own T[N]` is an array of `N` owner
  handles, and `own T[ubyte, 4]` is the same with an explicit index type and
  length. Owning an array (`own` of an array) cannot be spelled.
- An `own` local requires an initializer; there is no uninitialized form.
  Owner fields have no initializer either — they start as a null handle.
- `val e: own T` makes the handle binding immutable, not the object:
  `e.field = ...` is allowed. `var e: own T` may be reassigned: the
  right-hand side is evaluated first, then the old object is dropped, then
  the new handle is stored.
- `e.field`, nested field access, `e.method()`, and access through an owner
  field (`s.leader.hp`, `s.members[i].hp`) load the handle as the receiver
  address. The handle itself is not a value: it cannot be printed, compared,
  stored, or passed to a `uword` parameter, and there is no implicit
  conversion between `own T` and `uword`.
- `heapNew<T> { v -> ... }` returns `own T` from a zeroed block.
  `heapTryNew<T> { v -> ... }` returns `own T?`, returns `null` and skips the
  body on allocation failure, and otherwise runs the body on a zeroed block.
  `heapAllocFor<T>()` also returns a zeroed block; plain `heapAlloc` is
  unzeroed. `__ownFromUword<T>(addr)` is the package-private bridge from a raw
  address to an owner; it is callable only from package `wolin`.

**Owning struct fields and arrays:**

- Struct fields may be `own T` or `own T[N]` (and nested structs/arrays that
  contain owners). They must be `var` and cannot have an initializer.
  `struct Node { var next: own Node }` is rejected (`Struct Node contains
  itself through own`); self/mutual ownership cycles have no finite inline
  drop.
- A local struct contains owners when it directly owns, nests, or holds an
  array of owning structs. At declaration every owner handle slot is zeroed
  (null) before field defaults and initializers run. Arrays of owners and
  struct arrays with owner fields are stack storage.
- Array list initialisers for `own T[N]` move each listed expression in and
  leave the rest null:
  `var kids: own Entity[ubyte, 3] = [make(), make()]`. Local struct-array
  positional lists may move `own` field values in the same way:
  `var squads: Squad[ubyte, 2] = [[make(), []]]`.
- Assigning an owner field or element (`s.leader = make()`,
  `kids[0] = make()`) evaluates the target and then the right-hand side,
  drops the old handle, and stores the new one. Returning or binding an owner
  field/element out (`val c: own Entity = s.leader`, `kids[1]`, passing to an
  `own T` parameter) moves it and zeroes the source slot.
- Moving or assigning out of a `val` struct root or `val` field is rejected.
  Borrowing the pointee through a `val` binding is allowed (`hpOf(s.leader)`),
  because the handle is immutable but the object is not.
- An owning struct cannot be copied or assigned as a whole (structs are not
  first-class); passing it to a struct parameter or borrow remains a pointer
  borrow. Owning arrays are storage-only: whole-array assignment, parameters,
  returns, trait methods, and slices are rejected.
- `own` fields/arrays are not allowed in globals, fixed-address or CPU-address
  storage, volatile storage, `const`, interrupt handlers, trait values,
  non-inlined closures, or non-inlined function types. A `T^expr` dynamic view
  of an owning struct (as used inside `heapNew`/`heapRead`/`heapWrite`) is a
  borrow view and registers no automatic cleanup.

**Nullable owners (`own T?`):**

- `own T?` is the nullable form of an owning handle. Together with `own T`, it
  is allowed only as a local variable, parameter, or return type; nullable
  owners in struct fields, arrays, globals, fixed/CPU/volatile storage,
  slices, `const`, trait values, interrupt handlers, non-inlined closures, or
  non-inlined function types are rejected
  (`own T? is only allowed as a local variable, parameter, or return type`).
  Other types cannot be nullable (`Only own T, reuOwn T, or Rc<T> can be nullable`).
- `own T` widens to `own T?` in initializers, arguments, assignments, and
  returns. `null` is valid only where `own T?` is expected; a nullable local
  still requires an initializer.
- Use `== null` / `!= null` with either operand order to test a nullable
  owner. The tested value must be a named local or parameter, not a temporary
  (`nullable owner must be bound to a local variable before checking`).
  Comparing two owners, or comparing non-null `own T` with `null`, is still
  rejected.
- **Flow narrowing:** after `if (e != null)`, `if (e == null) { ... } else`
  and guards (`while`, `when`, `&&`, `||`), a named nullable owner is treated
  as non-null where the check proves it. Early `return`/`break`/`continue`/
  `return@` also narrow the following statements. Assigning `null` or an
  un-narrowed nullable owner clears the fact; assigning a non-null `own T`
  sets it. Mutations inside loops, `defer`, and inlined lambdas conservatively
  clear facts for touched symbols after those constructs.
- Dereferencing (`e.hp`, `e.method()`), auto-borrowing (`e` to `T^`/`var T^`),
  moving into an `own T` binding/parameter/return, or passing an un-narrowed
  nullable owner where `own T` is required is rejected
  (`nullable own T must be checked for null before use`). Moving an
  un-narrowed `own T?` into another `own T?` context is allowed and zeroes the
  source handle; moving a narrowed owner works like an `own T` move.
- Drop cleanup is the same null-safe path as `own T`: a null handle skips
  `T.drop()` and `heapFree`. Moving out, reassigning, or assigning `null`
  zeroes the moved source and drops the old non-null handle first.

**REU-backed owners (`reuOwn T`):**

- `reuOwn T` owns an object in `stdlib/wolin/reu_heap.kt`. Its handle is a
  4-byte `udword`: the low word is the REU start block and the high word is
  the exact byte size; `REU_NULL` (`0`) is null. It is move-only and dropped
  automatically like `own T`, including nullable `reuOwn T?`.
- `reuOwn T` and `reuOwn T?` are allowed only as local variables, parameters,
  and return types. Fields, arrays, globals, fixed/CPU/volatile storage,
  slices, `const`, trait values, interrupt handlers, non-inlined
  closures/function types, and extension receivers reject them with
  `reuOwn T is only allowed as a local variable, parameter, or return type`.
  Nested ownership of any kind is rejected. Trait coercion is rejected with
  `reuOwn T cannot be used as a trait value`; `reuOwn T` does not convert to
  or from `own T` or raw `udword`.
- The element `T` must be a struct with a visible `impl T : Drop` and
  `sizeOf<T>()` in `1..2048` bytes (`REU_CACHE_BYTES`); larger or empty
  elements are rejected (`reuOwn T size must fit the REU cache (1..2048
  bytes)`). `T` may contain ordinary C64 `own` fields/arrays, which are
  released while the REU object is pinned for its drop. Trait and closure
  fields are rejected (`reuOwn T cannot contain trait or function fields`),
  because a trait cell stores a raw C64 pointer that must not escape the pin.
- `reuNew<T> { v -> ... }` allocates a zeroed REU block and returns `reuOwn T`;
  a failed allocation returns the zero handle and is unrecoverable on use.
  `reuTryNew<T> { v -> ... }` returns `reuOwn T?`, returns `null` and skips
  the body on allocation or pin failure, and otherwise runs the body on a
  zeroed pinned view. `__reuOwnFromUword<T>(handle)` is the package-private
  bridge for package `wolin`. `reuAlloc`/`reuAllocInit` remain raw `udword`
  APIs.
- **Implicit pin/unpin:** field reads, nested reads, and `T^` auto-borrows
  call `reuPinRead` before the access and `reuUnpin` after it. Field writes,
  compound assignments, method calls, writable struct pass-by-reference,
  `var T^` auto-borrows, and `Drop` call `reuPinWrite`/`reuUnpin`. Nested
  field access through one object acquires one pin and unpins once after the
  outermost operation; a method's `this` is the already-pinned C64 pointer.
  Multiple pinned arguments/receiver stay pinned through the call and unpin
  in reverse order after it.
- Pinning uses the 8-slot/2048-byte C64 cache. Implicit pin failure (cache
  exhaustion or invalid handle) is unrecoverable, like dereferencing a zero
  `own T` handle; explicit `reuRead`/`reuWrite` remain the recoverable APIs.
  A nullable `reuOwn T?` must be narrowed with `== null`/`!= null` before
  access, borrow, or move into `reuOwn T`, using the same flow rules as
  `own T?`; null comparisons use a 4-byte `i32` zero test.
- Drop cleanup for a non-null `reuOwn T`: pin write, call `T.drop`, recursively
  release contained C64 `own` fields/arrays while pinned, `reuUnpin`, then
  `reuFree`. A null/zero handle skips every step. Moving out a C64 `own` field
  from a `reuOwn` object pins write and zeroes the field in the pinned view.
- Programs using `reuOwn` link `c64/reu.kt`, `wolin/reu_heap.kt`, and
  `wolin/heap.kt` (the `Drop` trait lives there). Missing pin/unpin/free
  symbols are reported as `reuOwn T requires wolin.reu_heap`.

**Reference-counted shared owners (`Rc<T>`):**

- `Rc<T>` is a 2-byte, copyable handle to a shared heap object. The heap block
  is a 2-byte reference count followed by the `T` payload; the handle points at
  the count and every field/method/borrow access uses `handle + 2`. `T` must be
  a struct with a visible `impl T : Drop`. Copying a handle retains it; the
  last release calls `T.drop`, recursively drops contained `own`/`Rc` fields
  and arrays, then calls `heapFree`. Cycles are not collected and leak.
- `Rc<T>` is allowed as a local, parameter, return, `var` struct field, and
  local array element (`Rc<T>?` only as a local, parameter, or return).
  Fields must be `var`, start null, and have no initializer. Nullable `Rc<T>?`
  reuses the nullable-owner checks, widening, `== null`/`!= null` narrowing,
  gates, overload matching, defaults, and temporary-check rejection.
- `rcNew<T> { v -> ... }` allocates a zeroed block, stores count `1`, runs the
  body on `T^(addr + 2)`, and returns `Rc<T>` (a zero handle on OOM is
  unrecoverable on use). `rcTryNew<T> { ... }` returns `Rc<T>?`, returns
  `null` and skips the body on OOM. `__rcFromUword<T>(addr)` is the
  package-`wolin` bridge; `__rcRetain`/`__rcRelease` are compiler runtime
  helpers. Using `Rc` requires `heapFree` and the Rc helpers from
  `stdlib/wolin/heap.kt` (`Rc<T> requires wolin.heapFree`,
  `Rc<T> requires wolin.rc runtime`).
- Assigning or binding an `Rc` source (`var`, field, or array element) retains
  it; a call returning `Rc<T>` (including `rcNew`/`rcTryNew`) transfers its
  `+1` result without a second retain. Reassignment evaluates the RHS, retains
  it, releases the old handle, then stores the new one (`x = x` is safe).
  Field/element replacement follows the same retain/release/store order.
  Local `Rc` arrays zero their slots and copy listed elements in by retaining;
  scope exit releases them last-to-first through a counted loop.
- `T^`/`var T^` borrows and field/method receivers use the payload pointer
  without changing the count. Assigning to a borrowed `Rc` local while a call
  borrows it is rejected (`cannot reassign X while it is borrowed`).
  Composed `if`/`when` Rc selections, statement-position Rc calls, and
  temporary receivers are rejected (`Rc<T> must come from a call or a
  variable`, `Rc<T> must be bound to a local variable`); locals require an
  initializer (`An Rc local declaration requires an initializer`).
- `Rc` is rejected in globals, fixed/CPU/volatile storage, slices, `const`,
  interrupt handlers, non-inlined closures and function types, trait values,
  and extension receivers; a nullable `Rc<T>?` field/array reports
  `Rc<T>? is only allowed as a local variable, parameter, or return type`.
  Nested managed handles are rejected (`Nested own type is not allowed`), and
  a self/mutual field cycle through `Rc` reports `Struct X contains itself
  through Rc`. Trait coercion reports `Rc<T> cannot be used as a trait value`.
- `Rc` fields/elements live only in C64 RAM; a struct containing `Rc` is not
  allowed in globals or fixed/volatile/interrupt storage. Programs using `Rc`
  link `wolin/heap.kt` (which also declares `Drop`).

**Moves:**

- Moving copies the 2-byte handle and writes `0` into the source. Moves happen
  on initialization from an `own` expression, assignment, `return`, passing
  to an `own T` parameter, and moving out of an owner field/element.
- Passing to a `T^` or `var T^` parameter borrows instead of moving.
- An owner must be bound to a local declaration or consumed by one of those
  moves. A temporary (`make().hp`), a statement-position call, a branch or
  loop tail, and a composed `if`/`when` owner selection are rejected
  (`own T must be bound to a local variable`, `own T must come from a call or
  a variable move`).
- The checker tracks each named owner's state: `OWNED`, `MOVED`,
  `MAYBE_MOVED`. Using an owner after a move (`use of moved value e`) or
  after a branch join or loop back edge (`e may have been moved`) is a
  compile error. The check is best-effort; moving out of a field or array
  element relies on runtime nulling (a second move/drop sees null;
  dereferencing a zeroed handle faults, as with any unsafe pointer). A move
  after a `defer` body captured a borrow can leave the defer dereferencing a
  zero or moved handle, because the body runs later than the borrow check.

**`Drop` and exit order:**

- `impl T : Drop { fun drop() { ... } }` is required for every owned struct
  type, including owner field and array element types. `Drop` is declared in
  `../stdlib/wolin/heap.kt`. The compiler resolves the concrete impl
  statically and emits a direct call to `T.drop`, never a vtable call.
- Releasing one `own T` handle emits: a null test, `T.drop()`, recursive drop
  of `T`'s own fields/array elements in reverse declaration/element order,
  then `heapFree(handle)`. The user `drop` body runs while fields are still
  live and must not free the block or nested owners itself.
- A local struct or array containing owners registers one aggregate cleanup
  at declaration. On scope exit it walks fields in reverse declaration order
  (and array elements last-to-first through a counted loop), null-testing each
  handle, calling `Drop.drop()`, recursing into nested owners, and freeing.
  Stack structs do not call their own user `Drop`; only contained owner
  handles do.
- Drop uses the same LIFO stack as `defer`, interleaved by declaration order.
  The return expression is evaluated before any cleanup runs. In the sequence
  `own a`, `defer { d1 }`, `own b`, exit runs `drop(b)`, `d1`, `drop(a)`.
- Exits include fallthrough, `return`, `break`, `continue`, labelled jumps,
  and a non-local `return` through an inlined lambda or higher-order
  `inline fun`.
- A moved-from handle is zeroed, so its drop is a no-op and a block cannot be
  freed twice. Local declarations zero owner slots before defaults and
  initializers, and `heapNew`/`heapAllocFor` zero their block before the body.

**Borrows (`T^`, `var T^`):**

- A parameter declared `T^` (read-only) or `var T^` (mutable) borrows caller
  storage for the duration of the call:

```kotlin
fun hpOf(e: Entity^): ubyte { return e.hp }
fun damage(var e: Entity^, n: ubyte) { e.hp -= n }

fun main() {
    val e: own Entity = make()
    damage(e, 10)          // auto-borrow: e is not moved
    val hp: ubyte = hpOf(e)
}
```

- Auto-borrow works from an `own T`, a struct lvalue, an owner field or array
  element (`hpOf(s.leader)`, `damage(kids[0], 1)`), a field, an array element,
  and a dynamic view. `var T^` requires writable storage: a `val` struct
  root, a `val` field, or a read-only view is rejected for non-owner storage
  (`Cannot pass val ... to mutable var view parameter`), while `val` bindings
  of an `own T` or owner field/element are accepted because the handle is
  immutable but the object is not. Non-lvalues and temporary owners are
  rejected.
- A borrow cannot escape the call. `T^` cannot be a local, field, global, or
  return type, and a closure capturing a borrow cannot escape its borrow
  scope. Inlined lambdas may use a borrow parameter.
- The parameter syntax is the prefix form (`var e: Entity^`, not
  `e: var Entity^`).

**Restrictions:**

- `own` in globals, fixed/CPU/volatile storage, slices, `const`,
  non-inlined closures, non-inlined function types, trait values, or
  interrupt handlers is rejected. A `T^expr` dynamic view of an owning struct
  is a borrow view (used by `heapNew`/`heapRead`/`heapWrite`) and registers no
  automatic cleanup. Locals and moves inside an inlined lambda are allowed;
  the body is spliced into the caller and shares its ownership state and drop
  stack.
- An `interrupt fun` cannot declare, receive, or return `own` (including a
  struct or array containing owners), and any direct call to a non-external
  function that reaches heap allocation, heap free, an owner drop, or a
  closure-environment allocation is rejected with `heap allocation is not
  allowed in an interrupt handler`. External functions are assumed safe
  because their bodies are not visible. Indirect calls through function
  values or `uword` addresses are not analysed, so the ban does not cover a
  heap operation reached that way.

**Allocation failure:**

- `heapNew<T>` still returns a non-null `own T`. If it cannot allocate, the
  handle is `0`; treating that as a valid owner is unrecoverable: dereferencing
  faults, while leaving scope is harmless because the drop's null test skips
  both the `drop` call and `heapFree`.
- Use `heapTryNew<T> { ... }` to get `own T?` and handle failure explicitly:
  `null` means allocation failed, the body was not run, and no drop/free is
  needed. `heapAllocFor<T>()` still returns a raw `uword` (zero on failure).

- `reuNew<T>`/`reuTryNew<T>` are the REU allocation counterparts: `reuNew`
  returns a zero handle on OOM (unrecoverable), while `reuTryNew` returns
  `null` and skips the body; see *REU-backed owners* above.

 See `../examples/own.kt` for early-return and loop-break cleanup, a mutable
 borrow, moves, reassignment, owner fields and arrays, nullable allocation with
 `heapTryNew`, and the final `heapBytesUsed() == 0` check. See
 `../examples/rc.kt` for shared `Rc<T>` handles, field/array sharing,
 `rcTryNew`, and the final heap-clean check.
