## Traits and impls

A `trait` is a named set of method signatures. A `struct` opts into it with
`impl Type : Trait`; methods are defined in `impl` blocks, not in the struct
body. A trait name is also a type: `var s: Shape` is a non-owning
reference to a struct that implements the trait. A call through it
dispatches at runtime through a static vtable.

```kotlin
trait Shape {
    fun area(): uword
    fun name(): string { return "shape" }   // default body
}

struct Rect {
    var w: ubyte
    var h: ubyte
}

impl Rect {                                  // inherent methods
    fun scale(k: ubyte) {
        this.w *= k
        this.h *= k
    }
}

impl Rect : Shape {                          // trait implementation
    fun area(): uword {
        return this.w.toUword() * this.h.toUword()
    }
}

var r: Rect

fun main() {
    r.w = 3
    r.h = 4
    r.scale(2)
    var out: ubyte^0x400 = 0
    out = r.area().toUbyte()
    while (true) {}
}
```

- An `impl Type` block adds inherent methods; an `impl Type : Trait` (or
  `impl Type : TraitA, TraitB`) block adds the listed traits' methods and any
  inherited supertraits' methods. Each trait may be implemented at most once per
  struct (directly or via a subtrait).
- An impl must be in the **same file** as the struct. A trait from another
  package must be imported to write the impl.
- **Trait hierarchy (`trait Shape : Named`).** A trait may declare
  one or more supertraits. A subtrait inherits all effective methods of its
  supertraits (with subtrait defaults overriding supertrait defaults, and
  conflicting defaults from unrelated supertraits requiring an override in the
  subtrait or `impl`).
- A trait declares methods only. No fields, state, constructors, associated
  types or constants, or generics. Method parameters may be scalars, arrays,
  traits, or pass-by-reference structs; return types may be scalars or traits
  (except the trait itself); returning a struct by value is not supported.
- Every trait method overload must be present exactly once in the impl, unless
  the trait supplies an unambiguous default body. An impl may not add methods
  none of its traits declare. Trait methods may specify default parameter
  values (without referencing `this`); overriding methods in `impl Struct : Trait`
  must not re-declare defaults and inherit the trait's defaults for both static
  and dynamic calls.
- A trait default body may call other trait methods (or, for mixin-style
  defaults, fields/methods of the implementing struct). In whole-program builds
  (programs with `main()`), RTA selects the best lowering per default method:
  - **0 live implementors:** dead-stripped (0 B via vtable slot nulling + LTO).
  - **1 live implementor** (or `inline`, trivial/small, or concrete-field mixin
    defaults): compiled directly into the implementor with zero thunk or vtable
    overhead.
  - **Multiple live implementors** inheriting a trait-polymorphic default body
    (≥2 for heavy bodies or `noinline` defaults; ≥3 for medium loops already
    using dynamic dispatch; ≥5 for medium static-only loops): compiled **once**
    as a shared `noinline` function taking `(ptr %__self_data, <args...>, ptr %__self_vt)`,
    with 11-byte sibling tail-call (`jmp`) thunks on each implementor so the
    `(ptr %this, ...)` vtable ABI stays unchanged.
  A method name may not collide with a field. Inherent and trait methods may be
  overloaded by parameter count and parameter types (across one or more
  `impl` blocks on the same struct, and inside a `trait`). Two inherent `impl`
  blocks may not duplicate the same `(name, paramTypes)` signature; two
  separate trait `impl` blocks *may* declare the same `(name, paramTypes)`
  signature (each gets a trait-qualified LLVM symbol and populates its own
  vtable; concrete `s.m(...)` calls are rejected as ambiguous unless an
  inherent method resolves the collision).
- `this` names the receiver storage. Inside an impl method, fields are
  reached through it: `this.w`, `this.w = 1`, `this.bump()`. `this` is not
  available in a free function or a function literal.
- A method is emitted as a function with a hidden receiver pointer and
  parameter-type mangling: `define i8 @"app.Point.get$"(ptr %this)`,
  `define void @"app.Point.set$u8"(ptr %this, i8 %v)`. The call passes the
  struct's address. A trait impl also emits a static vtable per implemented
  trait (including inherited supertraits):
  `@"vt.app.Point.Shape" = constant [N x ptr] [...]`. For traits with
  supertraits, the vtable appends one 2-byte pointer per ancestor trait after the
  method slots to enable O(1) upcasting.
- A method call on a **concrete** struct is static: the receiver's struct
  type and argument types select the method at compile time. It works on a
  global, local, fixed-address, or array-element struct: `p.get()`,
  `points[i].bump()`.
- A method call on a **trait-typed** value is dynamic: the receiver cell
  supplies the data pointer and vtable pointer, and the call goes through
  the vtable slot for that method overload. See *Trait values* below.
- Field access through `this` is non-volatile for ordinary `struct`s (unless
  the accessed field itself is `volatile var`), so RAM struct methods retain
  normal LLVM `-O2` optimization. When modeling memory-mapped hardware,
  declare `volatile struct Name { ... }` so all field accesses — including
  `this` inside `impl` methods and `val` read-only registers — emit LLVM
  `volatile`.
- Not supported: trait bounds or generics, methods on arrays or scalars, and
  methods that return a struct. Concrete-struct downcasting is supported; see
  *Downcasting* below.

### Trait methods on a concrete receiver

A struct's method table is the union of its inherent methods and the
effective methods of every trait it implements — inherited supertraits and
copied default bodies included. A struct value therefore already has every
trait method, and `s.name(...)` is an ordinary static call resolved on
the struct: no vtable, no trait cell, no temporary. `Square`, which implements
`Shape : Named`, has `area` (inherent `impl Square`), `name`/`describe` (its
`Shape` impl), and `label` (a copied `Named` default) in that one method table.

A concrete struct is converted to a trait value implicitly wherever a trait
is expected: a function argument, a `val`/`var` initializer with a declared
trait type, a `return` of trait type, an `if`/`when` unified to a trait, and
an assignment to a trait field or array element. The compiler stores the
struct's address and its static `(struct, trait)` vtable in the 4-byte cell.
No cast operator exists, and none is needed here: `val r: Reader = f`
followed only by `r.readLine(...)` is redundant source — call the method on
`f`.

A trait-typed value is still required when the value itself must be a trait:

- the storage is heterogeneous — a trait array, a trait struct field, or a
  parameter or local that receives different implementors
  (`shapes: Shape[ubyte, 3]`, `var s: Shape = if (c) rect else square`);
- the receiver must dispatch through its vtable, for example a copied trait
  value or a subtrait value used through a supertrait;
- two trait impls on the same struct declare the same `(name, paramTypes)`
  signature; `s.m(...)` on the struct is then rejected as ambiguous, while a
  trait-typed receiver selects that trait's slot.

A bounded type parameter (`fun <T : Shape>`) keeps that static resolution
inside a generic body when the argument is a struct; an unbounded `T` has no
methods at all. See *Generic functions* in `Functions.md`.

### Downcasting

A trait value can be checked and cast back to a concrete struct that
implements the trait:

```kotlin
if (shapes[0] is Rect) {
    var w: ubyte = (shapes[0] as Rect).w
}
if (shapes[1] !is Rect) {
    var side: ubyte = (shapes[1] as Square).side
}
```

- `s is S` and `s !is S` return `bool`. The check compares the trait cell's
  vtable pointer with the static `(S, T)` vtable symbol
  `@"vt.<prefix>.<S>.<T>"` for the source trait `T`. This also works when the
  value was upcast through a supertrait: the cell already holds the `(S, T)`
  vtable for the trait's static type.
- `s as S` performs the same check. On mismatch it faults (`brk`); there is no
  exception mechanism and no fallback value. On success it yields an `S`
  struct view backed by the trait cell's data pointer.
- The struct view is non-owning and does not copy or drop `S`. It can be used
  for field reads and writes, method calls, and read-only struct parameters.
  Structs are not first class, so the view cannot be stored in a variable,
  returned, or assigned as a struct value.
- A trait target is allowed only for the same trait (`s as T` is identity) or
  a supertrait (`s as U` upcasts through the existing supertrait vtable slot
  into a fresh trait cell). Downcasting to a subtrait is rejected
  (`Downcast from trait T to trait U is not supported`), as is an unrelated
  trait target.
- `as?` is rejected (`Safe cast 'as?' is not supported (use 'is' and 'as')`).
  General nullable trait/struct types do not exist, so check with `is` first.
  There are no smart casts and no `when` type-test entries.

### Trait values

A trait name is also a type: `var s: Shape`. The value is a 4-byte non-owning
cell: a 2-byte data pointer followed by a 2-byte vtable pointer. Assigning
a struct stores the struct's address and the static vtable for
`(struct, trait)`; assigning another trait value copies both pointers. The
struct must implement the trait.

```kotlin
var shapes: Shape[ubyte, 2]
shapes[0] = rect
shapes[1] = circle
var a: uword = shapes[0].area()   // indirect call through the vtable

fun pick(which: ubyte): Shape {   // a trait return
    return if (which == 0) shapes[0] else shapes[1]
}
```

- The data pointer may name a global, local, fixed-address, or array-element
  struct. Storage must outlive the reference; there is no borrow checking.
- Trait arrays are supported; every element is a 4-byte cell.
- A trait value may be a function parameter: `fun f(s: Shape)`. The cell
  address is passed, so the callee reads the same data and vtable pointers.
  Call sites may pass a `Shape`, a subtrait of `Shape` (upcast), or a concrete
  struct that implements `Shape` directly.
- **Trait upcasting.** A subtrait value (`Shape`) may be assigned, returned,
  unified in `if`/`when`, or passed anywhere a supertrait (`Named`) is
  expected; the compiler loads the supertrait vtable pointer from the subtrait
  vtable while keeping the same data pointer.
- A trait value may be returned and stored in a struct field. It may not be
  compared or used in arithmetic.
- A trait return carries the cell's contents, not its address: the two
  16-bit pointers packed into one 32-bit value. The caller unpacks them
  into a fresh cell, so a returned trait value is an ordinary trait value
  and the callee's storage may die with the call.
- A trait-typed struct field is a 4-byte cell in the struct's layout. It has
  no initialiser: the field must be assigned before it is read.
- A trait method may not return its own trait. A fixed-address function
  cannot return a trait: no CPU register holds a cell.
- A vtable is one 2-byte pointer per trait method, one table per
  `(struct, trait)`, in trait declaration order. There is no drop, size or
  alignment header. For whole-program builds (programs with `main()`), the
  compiler runs Rapid Type Analysis (RTA) from `main()`, `interrupt fun`
  handlers, and global/field initialisers, emitting `ptr null` for vtable
  method slots and supertrait pointers that are never dynamically dispatched
  or upcast to — allowing LLVM-MOS LTO to dead-strip unused trait methods
  from the linked `.prg`.
- Fixed-address structs work: the data pointer is the hardware address, and
  field access through `this` stays volatile.
- Trait values do not own their storage: a trait value is a non-owning
  reference, and `own T` cannot be converted to a trait value in v1.
