## Functions and function pointers

```kotlin
fun add(a: ubyte, b: ubyte): ubyte { return a + b }
inline fun inc(x: ubyte): ubyte = x + 1
noinline fun heavy(x: ubyte): ubyte { return x * 3 }
```

**Inlining modifiers (`inline` / `noinline`):**

- `inline fun` attaches LLVM's `alwaysinline` attribute to the function, forcing
  direct calls to be inlined (within a module and across modules during LTO).
- `noinline fun` attaches LLVM's `noinline` attribute, keeping calls out-of-line
  even under LTO.
- Both modifiers work on top-level functions, fixed-address functions, and
  struct/trait methods with bodies.
- A function cannot be both `inline` and `noinline`. `external` functions and
  abstract trait methods cannot be `inline` or `noinline`, and an `interrupt`
  handler cannot be `inline`.

**Generic functions (`fun <T>`) and borrowed view parameters (`T^`):**

- `fun <T>` and `inline fun <T>` declare type parameters. Type arguments are
  **explicit at every call** (`f<ubyte>(x)`); there is no inference. Each
  instantiation is monomorphised, including across files. A type parameter may
  carry one trait bound (`fun <T : Shape>`); every explicit type argument must
  be that trait, a struct implementing it, or a subtrait. Every bound is
  resolved before any function body is checked, so a call may instantiate a
  template declared later in the same file or in another file, in any
  command-line order. The bound gives the body the trait's methods: with a
  struct argument those calls resolve statically, with a trait argument they
  dispatch through the vtable. Generic traits are rejected.
- Borrowed view parameters use the same type syntax as function-type
  parameters: `(val view: T^) -> R` / `(var view: T^) -> R` inside an
  `inline fun` parameter type, and `fun peek(e: T^)` /
  `fun damage(var e: T^)` on ordinary functions and methods. `T^` is not a
  first-class type: no local, field, global, or return value may have it.
  A call passes an lvalue (local, field, array element, `^expr` view, `own T`,
  or an owner field/element lvalue such as `holder.child` or `kids[i]`),
  which the body sees as storage of the instantiated type — no copy is made.
  Elements seen through `val T^` are read-only; `var T^` requires writable
  storage, so a `val` struct root, a `val` field, or a read-only view is
  rejected (`Cannot pass val ... to mutable var view parameter`). A `val`
  binding of an `own T` or owner field/element is accepted: the handle is
  immutable, the object is not. Owning arrays are not valid parameter or
  return types (only local variables and struct fields). See *Owning pointers
  (`own T`), borrows (`T^`), and `Drop`* for auto-borrow rules.
- A struct parameter containing owner fields is its caller's storage passed by
  reference, not a copy or a move: the caller keeps ownership and drops the
  contained owners at its scope exit. A `var` struct parameter may assign or
  replace owner fields (dropping the old handle); moving out of an owner field
  through a read-only struct parameter is rejected.
- `own T?` is accepted as a parameter or return type. Passing or returning an
  owner moves the handle and zeroes the source, including when widening
  `own T` to `own T?`. `null` matches an `own T?` parameter only during
  contextual overload matching; comparing or passing an un-narrowed nullable
  owner where `own T` is required is rejected (`nullable own T must be checked
  for null before use`). Nullable owners may be narrowed inside the callee with
  `if (e != null)` and default parameters (`e: own T? = null`) work like other
  parameter defaults.
- `reuOwn T` and `reuOwn T?` are accepted as parameter and return types with
  the same move, widening, nullable narrowing, default-value, and overload
  rules as `own T`/`own T?`; moving zeroes the 4-byte source handle. Passing
  a `reuOwn T` argument to a `T^` or `var T^` parameter, or to a struct
  parameter by reference, pins the REU object for the call (read or write as
  appropriate) and unpins it after the call returns. Automatic struct-parameter
  sharing borrows the object rather than moving it. Trait coercion from
  `reuOwn T` is rejected (`reuOwn T cannot be used as a trait value`).
  Extension receiver declarations cannot be `reuOwn`.
- `Rc<T>` and `Rc<T>?` are accepted as parameter and return types; `Rc<T>`
  copies retain and the callee releases its parameter at exit, and a return
  retains the expression before local cleanup. `Rc<T>` widens to `Rc<T>?` with
  the same nullable narrowing, default-value, and overload rules as `own T?`.
  Passing an `Rc<T>` argument to `T^`/`var T^` borrows the payload pointer
  (handle + 2) without changing the count. Two `Rc<T>` values do not compare
  with `==`/`!=` (only nullable `== null`/`!= null`); trait coercion is
  rejected (`Rc<T> cannot be used as a trait value`). Non-inlined function
  types, closures, and extension receivers reject `Rc<T>`.
- A capturing closure that captures a `T^` view cannot escape its borrow
  scope, and `this` cannot be captured by a non-inlined escaping closure.
- `sizeOf<T>()` and `sizeOf(expr)` yield a compile-time `uword` byte size
  (see Fixed addresses).

**Default parameter values and named arguments:**

- Parameters on free functions (including `inline`, `noinline`, generic `fun <T>`,
  fixed-address ROM functions, and `external fun`), inherent `impl` methods,
  and `trait` methods may specify default values (`param: Type = expr`).
- Default expressions are checked once in the declaring file's scope and may
  reference constants, enums, globals (including `private`/`internal`
  declarations of the declaring file), function/method calls, and **earlier
  parameters** (`fun f(a: ubyte, b: ubyte = a + 1)`), plus `this` in inherent
  `impl` methods. Control-flow jumps (`return`, `return@`, `break`, `continue`)
  are not allowed in default expressions.
- `out`, `var`, and borrowed view (`T^`) parameters cannot have default
  values. An overriding method in `impl Struct : Trait` cannot specify defaults;
  it inherits the trait method's defaults for both static and dynamic calls.
- Ordinary functions and methods also accept **mutable scalar `var` and `out`
  parameters** (`fun advance(var pos: uword, step: ubyte)`,
  `fun parseInt(s: ubyte[], out value: word): bool`) for scalar types
  (`ubyte`, `byte`, `uword`, `word`, `udword`, `dword`, `bool`, `float`). Call
  sites must pass a writable scalar lvalue (local `var`, global `var`, struct
  `var` field, or mutable array element); `val`s, constants, literals, and
  temporaries are rejected. Both lower to a 2-byte `ptr` parameter with zero
  copy and work across `--wlib` exports and `@overlay(N)` thunks. On
  fixed-address (`^0xADDR`) functions, `out` keeps its CPU-register convention
  and `var` is rejected.
- Call sites may pass **named arguments** (`f(1, c = true, b = 2)`), skipping
  middle or non-trailing defaulted parameters. Inside parentheses, positional
  arguments cannot follow a named argument; a trailing lambda outside
  parentheses binds to the last parameter even when earlier parameters use
  defaults (`repeat { ... }`).
- Evaluation order is Kotlin-style: receiver first, explicit arguments in
  call-site left-to-right order (each evaluated once), then omitted defaults
  in parameter declaration order. Defaults expand at the call site with zero
  wrapper functions, mangling changes, or vtable overhead.
- Named arguments are not allowed on compiler intrinsics (`addrOf`, `slice`,
  `sizeOf`, `asm`, …) or indirect / function-value calls.

**Overloading and mangling:**

- Free functions, inherent struct methods, and trait methods may be overloaded
  by parameter count and parameter types (including across same-package files
  and explicit or wildcard imports). Overloading by return type alone is a
  compile error, and named enum aliases compare as `ubyte`.
- `external fun` and `interrupt fun` cannot be overloaded.
- When multiple overloads share an arity, non-lambda arguments are typed first
  without an expected type (`1` → `ubyte`, `-1` → `byte`, `300` → `uword`); if
  no exact match exists, a single overload whose parameter types fit any
  contextual integer literals is chosen, and multiple matches are rejected as
  ambiguous (e.g. `f(1)` when `f(byte)` and `f(uword)` exist).
- Taking a bare function address (`var p: uword = f`) is rejected when `f` has
  multiple overloads.
- User functions and methods mangle their parameter types into the LLVM symbol
  (e.g. `@"t.add$u8$u8"`, `@"t.Box.set$u8"`), except 0-argument `main()`
  (`@"t.main"`) and `external fun` (`@"t.wol_add"`), which stay unmangled for
  the runtime entry point and `--rust-map`.

**Extension functions (`fun Receiver.name(...)`):**

- File-scope functions may declare a receiver type before the function name:
  `fun Stream.jsonWriteEscapedByte(b: ubyte): uword`, `fun ubyte.double(): ubyte`,
  `fun Point.sum(): uword`, or generic `fun <T : Stream> T.writeTwice(b: ubyte)`.
- Inside the body (and default parameter expressions), `this` names the receiver
  explicitly (`this.writeByte(...)`, `this.x`, `this + this`). The receiver is
  immutable (`val`): writing to struct fields or slice elements through `this`,
  or passing `this` to a `var`/`out` struct or `var T^` parameter, is rejected.
- Extension functions are resolved **statically** at compile time from the
  receiver's static type and visible scope (same file, same package, or
  explicit/wildcard `import`), respecting `public`/`internal`/`private`
  visibility. They add no vtable slots and compile as ordinary functions taking
  the receiver as their first parameter (with automatic struct→trait packing and
  subtrait→supertrait upcasting for trait receivers, and `own T` auto-borrow for
  struct receivers).
- Real members (inherent `impl` methods, trait methods, and built-in conversions)
  take precedence over extensions. Among matching extensions, exact receiver
  matches beat slice coercions and trait matches, and subtraits beat supertraits;
  unrelated competing traits are rejected as ambiguous.
- Extension functions support `inline`/`noinline`, higher-order `inline`
  splicing, generics (`fun <T : Trait> T.f()`), default parameters, named
  arguments, and overloading. They cannot be declared inside `trait`/`impl`
  bodies or combined with `external`, `interrupt`, `naked`, fixed addresses,
  `unit`, `own T`, `own T?`, or `T^` receivers.

Two distinct function-value forms exist:

```kotlin
// A uword holding a raw 16-bit code address: direct call through it.
var addr: uword = add
// (the call through a uword is unchecked: arguments are well-formedness-checked only)

// A typed closure variable (4-byte cell: fn_ptr + env_ptr) with a known signature.
var f: (ubyte, ubyte) -> ubyte = add
var r: ubyte = f(2, 3)
```

**Function literals (`{ a, b -> ... }`)** support **stack-scoped (`noescape`)
closures**:

- Parameter types are inferred from the expected `(A, ...)->R` type at the
  literal's site; a literal with no expected type is an error (`"cannot infer
  the parameter types of this function literal; give it an explicit type"`).
- Immutable scalar `val`s and parameters are captured **by value**; mutable
  `var`s, structs, arrays, and dynamic `^(expr)` views are captured **by
  reference** (`ptr`) into a stack-allocated environment struct (so mutations
  are shared with the enclosing scope). Nested lambdas propagate outer captures.
- `this` is not available inside a non-inlined function literal. Inside an
  inlined lambda in an `impl` method it refers to the method receiver. `CPU.*`
  flag registers cannot be captured.
- **Non-escaping (`noescape`) & small inline escaping closures:**
  - Captures that are all immutable `val`/parameter scalars (non-`^expr`)
    totaling `<= 2` bytes are packed inline directly into the 2-byte `env_ptr`
    slot of the 4-byte closure cell, so they can freely escape via `return`,
    globals, or arrays with zero heap allocation (e.g.
    `fun makeAdder(k: ubyte): (ubyte) -> ubyte = { x -> x + k }`).
  - Mutable (`var`), struct/array/`^expr` by-reference, and larger (`> 2`-byte)
    capturing closures cannot use the inline slot. When `../stdlib/wolin/heap.kt`
    is linked they are **heap-boxed**: mutable `var` upvalues become refcounted
    boxes and the environment is allocated in the C64 RAM heap, so they may
    escape via `return`, globals, struct fields, or arrays.
  - `freeClosure(f)` releases a heap-boxed environment and its boxes. It is a
    safe no-op on inline closures and named functions, and a repeated call is
    safe. `reuRead`/`reuWrite` views, local stack structs/arrays, and `this`
    still cannot escape (compile error).
- **Higher-order `inline fun` splicing & trailing lambdas:**
  - Trailing lambda arguments (`repeat(n) { idx -> ... }`, or `repeat { ... }`
    when the only argument is a lambda) are supported on function calls
    (without type arguments or lambda annotations/labels).
  - Calling a higher-order `inline fun` (an `inline fun` with one or more
    function-typed parameters) splices both the `inline fun` body and its `{ ... }`
    lambda arguments directly at the call site across modules as well as within
    a file — eliminating closure cells, indirect calls, and capture
    environments. Passing a runtime closure variable still invokes it through its
    closure cell inside the spliced body.
  - `return` inside an inlined lambda performs a **non-local return** from the
    enclosing non-inlined function (running any active `reuRead`/`reuWrite`
    cleanups). Recursive higher-order `inline fun` cycles are compile errors.

```kotlin
var suma: (ubyte, ubyte) -> ubyte
fun main() {
    suma = { a, b -> a + b }
    var r: ubyte = suma(2, 3)
}
```
## External functions

An `external fun` declares a function whose body lives outside the program —
in a Rust archive linked into it, for instance. The declaration has no body:

```kotlin
external fun wol_add(a: uword, b: uword): uword
```

The compiler emits a declaration of the symbol, not a definition, so the
link resolves it against whatever is linked in. A declaration with a body is
a compile error ("An external function has no body").

The symbol the declaration is emitted under is the file's usual mangled
name: `<package>.<file>.<name>`. For a file `t.kt` with no package that is
`t.wol_add`. The symbol map ties that name to the one the linked archive
exports, so the Rust library needs no knowledge of Wolin's naming:

```
# map.txt
t.wol_add = wol_add
```

```
wolinc --rust-archive libwollib.a --rust-map map.txt -o game.prg game.kt
```

Each map line is `<wolin symbol> = <rust symbol>`. Blank lines and lines
starting with `#` are ignored. A map entry naming a symbol the program does
not declare as an external function is a compile error.

An external function cannot be an interrupt handler, and its arguments are
type-checked like any other function's.

### Calling convention

The external function is called with the LLVM-MOS C64 convention: arguments
and results are passed in registers, integers by width, and a pointer as a
16-bit address. The scalar widths match the Rust side's — `ubyte` is `i8`,
`uword` is `i16`, `bool` is `i1`, `float` is `float`.

**A struct is not passed by value.** The two backends disagree on how a
small struct is passed, so a struct crosses the boundary as a pointer, or as
its fields. Struct *layout* agrees: `#[repr(C)]` in Rust and a `struct` in
Wolin have the same size and alignment.

### Passing a pointer

Wolin has no pointer type. A pointer is an array at a fixed address, which
is passed as an address:

```kotlin
external fun wol_store(p: ubyte[ubyte]^0x3000, v: ubyte): ubyte

fun main() {
    var buffer: ubyte[ubyte]^0x3000 = [0, 0, 0]
    var stored: ubyte = wol_store(buffer, 99)
}
```

A `ubyte^0x3000` is a *value* at an address, not the address: it loads the
byte. `ubyte[ubyte]^0x3000` is the array at that address, and passing it
passes the address.

### The Rust side

The library is a `no_std` staticlib built for the MOS C64 target:

```rust
#![no_std]

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

#[no_mangle]
pub extern "C" fn wol_add(a: u16, b: u16) -> u16 {
    a.wrapping_add(b)
}
```

```bash
cargo build --target mos-c64-none --release
```

The archive must not export a `main` symbol: the driver's `main` would
collide with it.

## Tuple returns and destructuring

A free, non-`inline` function may return 2–4 scalar values as a tuple:

```kotlin
fun read2(a: ubyte): (ubyte, ubyte) {
    var n: ubyte = a + 1
    var flags: ubyte = 0x80
    return (n, flags)
}

fun main() {
    val (n, flags) = read2(4)          // n: ubyte, flags: ubyte
    var (count, status) = read2(10)    // mutable components
}
```

- Tuple element types are scalar: `byte`, `ubyte`, `word`, `uword`, `udword`,
  `dword`, `bool`, `float`, or `string`. Struct, array, trait, function,
  `own`, `reuOwn`, `Rc`, and nested tuple elements are rejected.
- Tuple types are allowed only as the return type of a free function. They
  are rejected on parameters, locals, fields, globals, arrays, function
  types, lambdas, and trait/extension methods. Tuple-returning functions
  cannot be `inline`, `external`, `interrupt`, fixed-address, or have an
  `out`/register return location.
- A tuple literal `(a, b)` is allowed only as the immediate value of a
  `return` statement in a tuple-returning function. Its arity and element
  types must match the declared return type. A tuple value is not
  first-class: it cannot be stored, passed, printed, or used in another
  expression.
- Destructuring declarations are local-only: `val (a, b) = f()` or
  `var (a, b) = f()`, where `f` returns a tuple of matching arity. Type
  annotations on names, when present, must match the component types. The
  initialiser must be a direct call; tuple assignment and nested
  destructuring are not supported.
- ABI: the function receives a hidden trailing output pointer
  (`ptr %__tuple_out`) and returns `void`; components are stored at packed
  byte offsets. The caller allocates a stack temporary and loads the named
  locals from it. No heap allocation is involved.
- Across files, an importing module declares the same hidden pointer in its
  foreign declaration.

## Calling Rust from Wolin

A Wolin program can call a function whose body is in a Rust archive. The
Wolin side declares the function `external`; the Rust side exports it with
`#[no_mangle]`. A symbol map ties the two names together, so the Rust
library never has to learn Wolin's mangling.

```kotlin
// game.kt
external fun wol_add(a: uword, b: uword): uword

fun main() {
    var sum: uword = wol_add(20, 22)
    var border: ubyte^0xd020 = sum.toUbyte()
    while (true) {}
}
```

```rust
// lib.rs
#![no_std]

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! { loop {} }

#[no_mangle]
pub extern "C" fn wol_add(a: u16, b: u16) -> u16 { a.wrapping_add(b) }
```

```bash
cargo build --target mos-c64-none --release
```

```
# map.txt — the Wolin symbol is <package>.<file>.<name>; here the file
# is game.kt with no package, so the symbol is game.wol_add.
game.wol_add = wol_add
```

```bash
java -cp "$(./gradlew -q printClasspath)" pl.qus.wolin.driver.MainKt \
    --rust-archive target/mos-c64-none/release/libwollib.a \
    --rust-map map.txt \
    -o game.prg game.kt
```

The calling convention matches the Rust side's for scalars and pointers. A
struct is **not** passed by value — the two backends disagree on that — so
pass a pointer or the fields. See
[External functions](#external-functions) for the details.
