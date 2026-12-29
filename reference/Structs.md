## Structs

A `struct` is a named packed layout. It is storage, not a first-class value:
fields are readable and writable, and a struct may be passed by reference as a
function or method parameter, but the struct itself cannot be copied, returned,
compared, or allocated by value. `own T` (`heapNew<T>`) is the owning route to
heap storage; `heapAllocFor<T>()` (or `heapAlloc(sizeOf<T>())`) with
`heapRead`/`heapWrite` is the non-owning, collection-backed route.

```kotlin
struct Point {
    var x: ubyte
    var y: uword
}

var p: Point                    // global, zero-initialised, 3 bytes
var points: Point[ubyte, 4]     // 4 elements, contiguous, 12 bytes
var screen: Point[ubyte]^0x3000 // fixed address, no storage emitted

fun main() {
    p.x = 10
    p.y = 300
    points[2].x = 7
    var out: ubyte^0x400 = 0
    out = points[2].x
    while (true) {}
}
```

- Fields are in declaration order with **no implicit padding**. The 6502 has no
  alignment requirement; an unaligned `uword` field is a valid unaligned
  load/store.
- Explicit layout control for hardware register maps:
  - `@offset(N)` on a field jumps the layout cursor to byte offset `N` (`0..65535`);
    `N` must be `>=` the current offset (no overlapping or backwards fields).
  - `pad(N)` inside a struct body advances the layout cursor by `N` bytes
    (`1..65535`), including at the end of a struct to pad its array stride.
    `pad` is only special inside a `struct` body and remains usable as a
    normal identifier elsewhere.
- `volatile struct Name { ... }` marks a struct as hardware/volatile storage:
  every field access (including `val` read-only fields, nested structs, and
  accesses through `this` inside `impl` methods) emits LLVM `volatile`
  loads and stores. Ordinary `struct`s remain non-volatile unless placed at a
  fixed/dynamic address (`^0x...` / `^expr`) or marked `volatile` on the
  variable or individual field.
- `value struct Name { ... }` marks a small (`size <= 8` bytes), non-volatile,
  scalar-only struct (no `own`, `Rc`, arrays, strings, traits, or volatile
  fields) as copyable by value: whole-struct assignment (`dst = src`,
  `arr[i] = src`, `outer.f = src`, `var x: Name = src`), constructor
  expressions (`dst = Name(1, 2)`), `if`/`when` selection, and by-value
  function/method returns (`fun make(): Name`) are allowed. Assignments lower
  to an alias-safe fixed-size `llvm.memcpy` (so `a = a` is safe), and returns
  lower via a hidden `sret` `ptr` parameter (compatible with `--wlib` and
  `@overlay(N)`). Ordinary `struct`s keep their zero-copy, non-first-class
  rules.
- Fields may be `var` or `val` and must declare their type; a field cannot
  have a fixed address (`^0x...`) or `const`. A `val` field is read-only
  through normal code (writes, compound assignments, `++`/`--`, and `out`
  arguments are rejected, including through nested fields and `val` array
  fields), while zero-init and field initialisers still apply at construction.
  A field may have an **initialiser**: a literal, a compile-time constant
  expression (including named/anonymous enum entries and `const val`
  references), or, for an array field, a list of those or a string for
  `ubyte` elements. A runtime variable, call or other non-constant
  expression is rejected; a struct-typed or trait-typed field has no
  initialiser, and a struct-typed field's own field initialisers apply instead.
- **Owner fields.** A field may be `own T` or `own T[N]` (arrays of owner
  handles), and a field type may be another struct or struct array containing
  owners. Owner fields must be `var` and cannot have an initialiser; their
  element type must have a visible `impl T : Drop` and `heapFree`. A struct
  containing owners is move-only: it is never copied, and whole-struct
  assignment stays rejected. Passing it to a struct parameter or borrow is a
  pointer borrow. A self/mutual ownership cycle is rejected (`Struct X
  contains itself through own`). Owner fields are zeroed to null at local
  declaration and dropped in reverse field order at scope exit. Owning structs
  are not allowed in globals, fixed/CPU-address or volatile storage (a
  `T^expr` borrow view registers no cleanup), or interrupt handlers.
- **Shared `Rc` fields.** A field may be `Rc<T>` or `Rc<T>[N]` (and nested
  structs/arrays containing them). They must be `var`, have no initializer,
  start null, and are released (refcount decrement, and drop/free when last)
  in reverse field order at scope exit. Replacement retains the new handle
  before releasing the old one. Nullable `Rc<T>?` fields are rejected.
  `Rc<T>` element structs need a visible `impl T : Drop`; self/mutual cycles
  through `Rc` fields are rejected (`Struct X contains itself through Rc`),
  and structs containing `Rc` are not allowed in globals, fixed/CPU-address or
  volatile storage, or interrupt handlers.
- Field types are a scalar (`ubyte`, `byte`, `uword`, `word`, `udword`,
  `dword`, `bool`, `float`, `string`, or a named enum alias), a trait,
  another struct, `own T`, `Rc<T>`, an array of a scalar, struct, or owner/Rc
  handles, `own T[N]`, or `Rc<T>[N]`. Arrays of arrays are not types the grammar
  can spell.
- A struct cannot contain itself by value, directly or through another
  struct, and cannot own itself through `own` directly or mutually: both have
  no finite layout/drop.
- A struct is stored as a byte blob. An array of structs is a contiguous
  `N × sizeof(struct)` blob; element *i* starts at `i × sizeof(struct)`.
- A global struct/array is zero-initialised; its field initialisers are
  stored by the file's init function. A local struct is stack storage: its
  field initialisers are stored at the declaration. Fields without an
  initialiser are uninitialised in a local struct. A fixed-address root makes
  every default store volatile.
- Local arrays are stack storage, with or without an explicit count. A
  struct array is a stack blob, like a global one; a local array of structs
  does not need a fixed address. For a local owning struct, every owner
  handle slot is zeroed before field initialisers, and scope exit recursively
  drops the owners in reverse field/array order (stack structs do not call a
  user `Drop` themselves).
- A struct can be bound to a trait it implements: `var s: Shape = p` stores
  `p`'s address and the vtable for `(Point, Shape)` in a 4-byte trait cell.
  This is a non-owning reference, not a copy; see *Trait values* below.
- Operations: read `p.field`, write `p.field = v`, compound assignment
  `p.field += v`, increment `p.field++` / `++p.field`; nested access
  `a.inner.field`, array fields `p.arr[i]`, array element fields
  `points[i].field`, and combinations such as `a.pts[i].field`. A field of
  array type is its first-element address; assigning the whole field is
  rejected — assign an element instead. There are no bounds checks.
- A field of a `val` struct cannot be assigned, incremented or decremented,
  including through nested access and array fields. A `val` array's elements
  stay writable, because the `val` is the reference.
- **Struct parameters (pass by reference).** Functions, methods, and function
  literals accept struct parameters (`fun read(p: Point)`). Parameters are
  read-only (`val`) by default: fields can be read, methods called, traits
  bound, and `addrOf(p)` taken, while writes to `p`'s fields are rejected.
  Mark a struct parameter `var` or `out` (`fun move(var p: Point)`,
  `fun move(out p: Point)`) to allow mutating its fields; call sites must pass
  mutable struct storage. All struct parameters pass a 2-byte pointer to the
  caller's storage with no copy. Struct parameters are rejected on fixed-address
  (`^0xADDR`) functions, and `volatile struct` parameters emit LLVM `volatile`
  loads and stores.
- **Struct array list initialisers.** An array of structs may be initialised
  from a positional nested list: `var ps: P[ubyte, 2] = [[1, 2], [3, 4]]`.
  Each inner list maps values to fields in declaration order; a nested struct
  field takes another inner list. Fewer values than fields is allowed, and
  omitted fields keep their declared initialiser; a local field without one
  stays uninitialised (except `own` fields, which stay null), while a
  module-storage global field without one is zero. Array, trait, and function
  fields cannot be named. Local list initialisers may initialise `own` fields
  with move expressions. Global initialisers must be compile-time constants;
  local initialisers, including local fixed-address ones, may use runtime
  expressions. Defaults run before the explicit values.
- Not supported: constructors, struct literals, copying, assignment of one
  struct to another, struct return values, and per-field `^0x...` fixed
  addresses (use `@offset(N)` and `pad(N)` with a fixed-address struct
  variable instead).
