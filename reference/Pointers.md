## Owning pointers (`own T`), borrows (`T^`), and `Drop`

`own T` is a 2-byte owning pointer to a heap-allocated struct. It has a single
owner, moves instead of copying, and is released automatically at scope exit.

```kotlin
package app
import wolin.*

struct Entity {
    var id: ubyte
    var hp: ubyte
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
  a visible `impl T : Drop`; scalars, arrays, traits, slices, type parameters,
  nested `own own T`, `own T?`, and an explicit `^addr` are rejected.
- An `own` local requires an initializer; there is no uninitialized form.
  `own` is allowed on local declarations, parameters, and return types only.
- `val e: own T` makes the handle binding immutable, not the object:
  `e.field = ...` is allowed. `var e: own T` may be reassigned: the
  right-hand side is evaluated first, then the old object is dropped, then
  the new handle is stored.
- `e.field`, nested field access, and `e.method()` load the owned pointer as
  the receiver address. The handle itself is not a value: it cannot be
  printed, compared, stored, or passed to a `uword` parameter, and there is
  no implicit conversion between `own T` and `uword`.
- `heapNew<T> { v -> ... }` returns `own T`. `__ownFromUword<T>(addr)` is the
  package-private bridge from a raw address to an owner; it is callable only
  from package `wolin`.

**Moves:**

- Moving copies the 2-byte handle and writes `0` into the source. Moves happen
  on initialization from an `own` expression, assignment, `return`, and
  passing to an `own T` parameter.
- Passing to a `T^` or `var T^` parameter borrows instead of moving.
- An owner must be bound to a local declaration or consumed by one of those
  moves. A temporary (`make().hp`), a statement-position call, a branch or
  loop tail, and a composed `if`/`when` owner selection are rejected
  (`own T must be bound to a local variable`, `own T must come from a call or
  a variable move`).
- The checker tracks each owner's state: `OWNED`, `MOVED`, `MAYBE_MOVED`.
  Using an owner after a move (`use of moved value e`) or after a branch join
  or loop back edge (`e may have been moved`) is a compile error. The check is
  best-effort; runtime correctness never depends on it, because every drop
  tests the null handle. Dereferencing a zeroed handle is a fault, as with any
  unsafe pointer. A move after a `defer` body captured a borrow can leave the
  defer dereferencing a zero or moved handle, because the body runs later than
  the borrow check.

**`Drop` and exit order:**

- `impl T : Drop { fun drop() { ... } }` is required. `Drop` is declared in
  `../stdlib/wolin/heap.wtk`. The compiler resolves the concrete impl statically
  and emits a direct call to `T.drop`, never a vtable call.
- At every scope exit the compiler emits a null test, then `drop()`, then
  `heapFree(handle)`. Exits include fallthrough, `return`, `break`,
  `continue`, labelled jumps, and a non-local `return` through an inlined
  lambda or higher-order `inline fun`.
- Drop uses the same LIFO stack as `defer`, interleaved by declaration order.
  The return expression is evaluated before any cleanup runs. In the sequence
  `own a`, `defer { d1 }`, `own b`, exit runs `drop(b)`, `d1`, `drop(a)`.
- A moved-from handle is zeroed, so its drop is a no-op and a block cannot be
  freed twice. The `drop` body runs while the fields are still live, must not
  free the block itself, and must not allocate; the compiler frees the block
  after `drop` returns.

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

- Auto-borrow works from an `own T`, a struct lvalue, a field, an array
  element, and a dynamic view. `var T^` requires writable storage: a `val`
  struct root, a `val` field, or a read-only view is rejected
  (`Cannot pass val ... to mutable var view parameter`), while a `val`
  binding of an `own T` is accepted because the handle is immutable but the
  object is not. Non-lvalues and temporary owners are rejected.
- A borrow cannot escape the call. `T^` cannot be a local, field, global, or
  return type, and a closure capturing a borrow cannot escape its borrow
  scope. Inlined lambdas may use a borrow parameter.
- The parameter syntax is the prefix form (`var e: Entity^`, not
  `e: var Entity^`).

**Restrictions:**

- `own` is not allowed in struct fields, arrays, globals, trait values,
  `const`, non-inlined closures, non-inlined function types, or interrupt
  handlers. Locals and moves inside an inlined lambda are allowed; the body is
  spliced into the caller and shares its ownership state and drop stack.
- An `interrupt fun` cannot declare, receive, or return `own`, and any direct
  call to a non-external function that reaches heap allocation, heap free, an
  owner drop, or a closure-environment allocation is rejected with
  `heap allocation is not allowed in an interrupt handler`. External
  functions are assumed safe because their bodies are not visible. Indirect
  calls through function values or `uword` addresses are not analysed, so the
  ban does not cover a heap operation reached that way.

**Allocation failure:**

- `own T` cannot be null in the type system. If `heapNew` cannot allocate, it
  returns an owner whose handle is `0`. v1 treats this as unrecoverable:
  dereferencing the handle faults, while leaving scope is harmless because the
  drop's null test skips both the `drop` call and `heapFree`. Recoverable OOM
  would require a future `own T?`.

See `../examples/own.wtk` for early-return and loop-break cleanup, a mutable
borrow, moves, reassignment, and the final `heapBytesUsed() == 0` check.
