## Declarations
```Kotlin
var x: ubyte                  // local: a stack slot (or global: data section)
var x: ubyte^0xd020           // fixed-address variable: direct load/store, no storage
var x: bool^CPU.I             // CPU status flag: interrupt bit
var carry: bool^CPU.C         // CPU status flag: carry bit
var arr: ubyte[ubyte]         // global array, data section, zero-initialised, 256 elements
var arr: ubyte[uword]         // 65536 elements (size = index type's domain)
var arr: ubyte[ubyte, 16]     // 16 elements, ubyte index
var arr: ubyte[16]            // 16 elements, ubyte index
var arr: uword[uword, 16]     // 16 elements, uword index
var arr: ubyte[ubyte]^0x3000  // array at a fixed address
val x: ubyte = 5              // cannot be assigned to
volatile var flag: bool = false // volatile loads and stores (e.g. IRQ-shared)
const val MAX: ubyte = 5      // compile-time constant: no storage, inlined at every use
enum { PENDING = 0, RUNNING = 5 }    // anonymous ubyte constants
enum Status { PENDING, RUNNING = 5 } // named; Status.PENDING, Status is a ubyte alias
enum VicReg : uword { BORDER = 0xd020, BG0 } // typed enum (any integer type)
fun f(a: ubyte, b: ubyte): ubyte { return a + b }
fun f()                       // no return type = unit
inline fun fast(x: ubyte): ubyte = x + 1    // alwaysinline in LLVM IR
noinline fun heavy(x: ubyte) { }            // noinline in LLVM IR
interrupt fun handler() { }   // 6502 interrupt handler: exits with rti, not rts
naked interrupt fun fastIrq() { } // 6502 handler without automatic register save/restore
fun chrout^0xffd2(c: ubyte^CPU.A)   // fixed-address function: a ROM call (no body)
@zeropage var zpCounter: ubyte      // zero-page BSS ($0022-$008F)
@align(256) var pageTable: ubyte[256] // 256-byte page alignment
@section(".rodata") const val tbl: ubyte[] = incbin("table.bin") // raw binary file
```

- **`val`** is immutable: it cannot be assigned to, incremented or
  decremented ("Cannot assign to val x"). A `val` struct's fields are its
  storage, so they cannot be assigned either; a `val` array's *elements*
  stay writable, because the `val` is the reference. A parameter is a
  `val`.
- **Destructuring declarations** bind the components of a call returning a
  tuple: `val (count, flags) = read2()`. The initialiser must be a call to a
  tuple-returning function, the number of names must match the return arity,
  and each name is an ordinary local with the component's scalar type.
  `var (count, flags) = ...` makes the components mutable; components may be
  annotated with their exact scalar type (`val (count: ubyte, flags: ubyte)`).
  Tuple-returning functions are free, non-`inline` functions with 2–4 scalar
  return values; tuple literals are allowed only as the immediate `return`
  value. See *Tuple returns and destructuring* in
  [Functions](Functions.md).
- **`volatile`** marks a `var` (global, local, or struct field) so every
  load, store, compound assignment, and `++`/`--` emits LLVM `volatile`
  accesses. Use it for flags or buffers shared with an `interrupt fun`
  so `-O2` does not hoist reads out of a wait loop. `volatile val` and
  `const volatile` are rejected; `volatile` is a soft keyword.
- **`CPU`** is a reserved namespace: the only valid `CPU.*` names are the
  register locations. `CPU` as a type is an error.
- A global's initialiser may reference **earlier globals** (their constant
  values) and **functions** (their address, computed at startup). Global
  initialisers that are constant expressions are folded at compile time;
  division or remainder by zero in a folded initialiser is a compile error.

```kotlin
var a: ubyte = 7
var b: ubyte = a + 1          // folded to 8 at compile time
var addr: uword = f           // f's address; computed in the init function
```

### Constants

`const val` declares a **compile-time constant**: the value lives in no
memory and on no stack, and every use of the name is the folded constant value.

```kotlin
const val VIC_BASE: uword = 0xd000
const val BORDER = VIC_BASE + 0x20 // folded constant expression: uword 0xd020
const val MAX: ubyte = 5           // file scope
const val LIMIT = 10               // the type is inferred: ubyte
const val MASK: uword = 0xFF00     // any integer type
const val PI: float = 3.14
const val ON: bool = true

fun f() {
    const val LOCAL: ubyte = 7     // a local constant: no stack slot
    const val NEXT = LOCAL + 1     // local constant expression: 8
    var x: ubyte = NEXT            // inlined: 8
}
```

- The initialiser of a scalar `const val` may be any **constant expression**
  foldable at compile time: literals, earlier `const val`s (in the same file,
  same package, or imported across files in any order), anonymous or named
  `enum` entries, constant-index reads from `const val` arrays, unary/binary
  arithmetic, bitwise, shift, comparison, and boolean operators, `.lo`/`.hi`,
  `uword(hi, lo)`/`udword(hi, lo)`, `rol`/`ror`, and numeric conversions.
  Dependencies must be strictly constant (`var`, runtime `val`, parameters,
  functions, and calls are rejected).
- At **file scope**, `const val` also supports **arrays** of scalar element
  types (`ubyte`, `byte`, `uword`, `word`, `udword`, `dword`, `bool`, `float`,
  or a named enum), initialised with `[...]`, `"..."` (for `ubyte` elements),
  or a generator `{ i -> ... }`. It also supports `string` arrays and arrays
  of structs whose fields are scalar, `string`, or nested structs: for
  example `const val LABELS: string[3] = [a"Files", a"Hello"]` and
  `const val APPS: App[2] = [[a"HELLO", 15], [a"WEB", 12]]`. A `const val`
  array is emitted in `.rodata` (`constant`) and its elements cannot be
  assigned to, incremented, or decremented. Indexing a `const val` array (and
  reading a field of a folded struct element) with a constant index folds at
  compile time. Omitted string slots are null pointers; omitted struct fields
  use their constant field default, or zero/null. `string`/pointer-bearing
  tables cannot use `@section(".reu_rodata")` because REU tables are copied as
  raw bytes; scalar-only struct tables are allowed there.
- A scalar `const val`'s declared type must be `ubyte`, `byte`, `uword`,
  `word`, `udword`, `dword`, `bool`, `float`, or a named enum alias. A
  `string`, a struct, a trait, or a local `const val` array is rejected.
- An integer or character literal does not coerce to `float`, and a boolean
  literal does not coerce to an integer type. Values must fit the target type.
- A constant cannot be assigned to, incremented or decremented.
- A constant cannot have a fixed address: a fixed address is storage.
- Visibility follows the rules in [Visibility](#visibility).

### Visibility

`public`, `internal`, and `private` may prefix a file-scope `fun`,
`val`/`var`/`const val`, `struct`, `trait`, or `enum`, a struct field, or an
`impl` method.

```kotlin
private fun helper() { }             // this file only
internal var sharedState: ubyte = 0  // this package
public fun api() { }                 // every file (the default)
```

- `public` (the default) is visible from every file.
- `internal` is visible from the declaring file and every file with the same
  `package`; it is the package boundary, not a separate compiler module.
- `private` is visible only from the declaring file.

A method in a trait impl fills a vtable slot and must be `public`. Trait
methods are always public. Visibility on local declarations, parameters, enum
entries, and `impl` blocks is rejected. `protected` is rejected because the
language has no inheritance.

Every other property modifier — `lateinit`, `open`, `final`, `override`,
`abstract`, `protected`, `sealed`, `data`, `inner`, `in`, `out`, `vararg`,
`reified` — is rejected by name, as is an annotation on a property.

### Enums

A named enum type is also recognized by `when` for exhaustiveness checks: a
subject-form `when` over an enum without `else` must list every entry value.
The enum alias remains assignable to and from its underlying integer type; the
identity is used only for this diagnostic, and arithmetic/conversions clear it.

`enum { … }` (or `enum : IntType { … }`) declares anonymous file-scope
integer constants (`ubyte` by default):

```kotlin
const val VIC_BASE: uword = 0xd000
enum { PENDING = 0, RUNNING = 5, ERROR = 255 }
enum : uword { BORDER = VIC_BASE + 0x20, BG0 }
var state: ubyte = RUNNING
```

`enum Name { … }` (or `enum Name : IntType { … }`) declares a named enum.
Entries are accessed as `Name.ENTRY`, and `Name` is an alias for the
underlying integer type (`ubyte` by default) — not a distinct type:

```kotlin
enum Status { PENDING, RUNNING = 5, ERROR = 255 }
enum SpriteMask {
    SPRITE0 = 0x01,
    SPRITE1 = 0x02,
    BOTH = SPRITE0 | SPRITE1,
}
enum VicReg : uword {
    BORDER = VIC_BASE + 0x20,
    BG0,
}
var state: Status = Status.RUNNING
var raw: ubyte = state        // same type; no conversion
var reg: VicReg = VicReg.BG0  // uword alias
```

- **Underlying type:** optional `: Type` supports `ubyte` (default), `byte`,
  `uword`, `word`, `udword`, and `dword`.
- **Autonumber:** the first entry is `0`; an entry without a value is the
  previous value + 1; an explicit value resets the counter.
- **Constant expressions:** entry values may be any compile-time constant
  expression of the enum's underlying type, including references to earlier
  `const val`s, other enums, and earlier entries of the same enum (both bare
  `SPRITE0` and qualified `SpriteMask.SPRITE0`).
- Values (explicit or autonumbered) must fit the underlying integer type
  (`0..255` for `ubyte`, `0..65535` for `uword`, etc.).
- Entries are `val`-like and occupy no storage: every use inlines the
  constant at the underlying type's LLVM width (`i8`, `i16`, or `i32`). A
  global initialised from an entry is static data.
- Anonymous entries are visible to same-package files and through
  `import pkg.NAME` / `import pkg.*` like globals.
- A named enum is imported by its name (`import lib.Status`) or through a
  package wildcard. Importing an entry directly is not supported.
- Named entries are not bare constants outside the enum: write
  `Status.RUNNING`, not `RUNNING`.
- Named enums work as underlying-type aliases in struct fields (including
  enum-entry and `const val` field initialisers) and trait/impl method
  signatures.
- No local enums and no `enum class`; named enum `when` exhaustiveness is checked as described above.
