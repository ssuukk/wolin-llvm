# Wolin Language Reference

The Wolin dialect compiled by `wolinc` to C64 (6502) machine code. The grammar
is the Kotlin grammar (ANTLR); the type checker, const folder and LLVM-IR
emitter are the Wolin-specific parts. Every feature below is implemented.
What is *not* implemented: see `TODO.md`.

Conventions in the examples: `var out: ubyte^0x400` is a fixed-address
variable (see [Fixed addresses](#fixed-addresses-and-hardware)); programs end
in `while (true) {}` because the C64 program loop never returns.

---

## Types

| Type | LLVM | Domain | Notes |
|---|---|---|---|
| `ubyte` | `i8` | 0..255 | the primary 8-bit type |
| `byte` | `i8` | −128..127 | two's complement; comparisons, `/`, `%` are **signed**; arithmetic wraps modulo 256. Literals cover the full −128..127 range. |
| `uword` | `i16` | 0..65535 | |
| `word` | `i16` | −32768..32767 | signed like `byte` |
| `udword` | `i32` | 0..4294967295 | 32-bit unsigned integer; lowers to LLVM-MOS soft `i32` |
| `dword` | `i32` | −2147483648..2147483647 | 32-bit signed two's complement; `/`, `%`, `<`..`>=`, `shr` are signed |
| `bool` | `i1` | `true`, `false` | |
| `unit` | — | | the type of statements and functions with no return type |
| `float` | `float` | IEEE-754 single | **not** the old Wozniak FFP format; first use links ~3.5 KB of soft-float code |
| `string` | `ptr i8` | NUL-terminated byte sequence | |
| `elem[index]` | `ptr` | | array; the index type is part of the type: `ubyte[ubyte]`, `uword[uword]` |
| `elem[index, N]` | `ptr` | | array with explicit length `N`; `elem[N]` uses a `ubyte` index |
| `(a, b)->r` | `ptr` (4-byte cell) | | closure cell `(fn_ptr, env_ptr)`, e.g. `(ubyte,ubyte)->ubyte` |

A declaration without a type takes the type of its initialiser. A declaration
with neither a type nor an initialiser is an error (global arrays excepted —
they are zero-init and sized by the index type).

```kotlin
var x = 5            // ubyte (smallest type holding 5)
var x = 300          // uword
var x = 100000       // udword
var x = -1           // byte
var x = -100000      // dword
var x: uword = 0     // literal takes the declared type
```

**There is no implicit promotion.** Mixed operand types in arithmetic,
comparison, equality, bitwise or shift operations are a compile error
("Attempt reassign X Y"); an integer literal is the only value that takes its
type from context (in a shift, the count literal takes the value's type). Arithmetic never widens: `ubyte + ubyte` is `ubyte`,
`uword + uword` is `uword`, and the result type of any binary numeric
operator is the **left** operand's type.

**Conversions:** `toByte()`, `toUbyte()`, `toWord()`, `toUword()`,
`toDword()`, `toUdword()` — explicit, the only way a value changes integer
type; same width reinterprets, widening sign- or zero-extends, narrowing
truncates. They chain, so `b.toUbyte().toUword()` widens in two steps. A
`byte` still cannot be assigned to a `word` variable or passed to a function
expecting a `ubyte` without a conversion.

`toFloat()` converts any integer or float value to `float`, and the integer
conversions above also accept a `float` source. Integer-to-float rounds to
nearest, ties to even. Float-to-integer truncates toward zero; `NaN` becomes
`0`, and values outside the target range saturate to its minimum or maximum.
`float.toFloat()` emits no code.

**Splitting and joining words (`.lo`, `.hi`, `uword(hi, lo)`, `udword(hi, lo)`):**
`uword` and `word` values expose read-only `.lo` and `.hi` properties of type
`ubyte`; `udword` and `dword` values expose read-only `.lo` and `.hi`
properties of type `uword` (and can be chained, e.g. `d.hi.lo`). Conversely,
`uword(hi, lo)` combines two `ubyte` values (`(hi shl 8) | lo`), and
`udword(hi, lo)` combines two `uword` values (`(hi shl 16) | lo`); integer
literals take `ubyte` or `uword` from context, and constant expressions fold
in global initialisers.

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
  or a generator `{ i -> ... }`. A `const val` array is emitted in `.rodata`
  (`constant`) and its elements cannot be assigned to, incremented, or
  decremented. Indexing a `const val` array with a constant index folds at
  compile time.
- A scalar `const val`'s declared type must be `ubyte`, `byte`, `uword`,
  `word`, `udword`, `dword`, `bool`, `float`, or a named enum alias. A
  `string`, a struct, a trait, or a local `const val` array is rejected.
- An integer or character literal does not coerce to `float`, and a boolean
  literal does not coerce to an integer type. Values must fit the target type.
- A constant cannot be assigned to, incremented or decremented.
- A constant cannot have a fixed address: a fixed address is storage.
- Visibility follows the global rules: the declaring file, the same-package
  files, and the imported ones.

Every other property modifier — `lateinit`, `open`, `final`, `override`,
`abstract`, `private`, `public`, `internal`, `protected`, `sealed`, `data`,
`inner`, `in`, `out`, `vararg`, `reified` — is rejected by name, as is an
annotation on a property.

### Enums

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
- No local enums, no `enum class`, and no `when` exhaustiveness check.

## Statements and control flow

```kotlin
if (c) { ... } else { ... }
when (x) {                    // subject form: x compared against each condition
    1, 2 -> { ... }           // several conditions in one entry are OR-ed
    else -> { ... }           // must be last
}
when {                        // condition form: each condition is a bool
    a > b -> { ... }
    else -> { ... }
}
while (cond) { ... }
do { ... } while (cond)
for (i in 0..255) { ... }        // ascending inclusive (0 through 255)
for (i in 0 until 40) { ... }    // ascending exclusive (0 through 39)
for (i in 10 downTo 0) { ... }   // descending inclusive (10 down to 0)
for (i in 0..255 step 2) { ... } // optional positive step on .., until, or downTo
for (i: uword in 0..1000) { ... } // optional explicit integer type
break
continue
defer { cleanup() } // runs on exit from the enclosing block, LIFO
return value
return@0xea31                 // tail jump to a fixed address: "continue in the ROM"
name@                         // a label: a named jump point
break@name                    // jump to the label
continue@name
return@name                   // the label form of the tail-jump idiom
```

- `if` and `when` also work as **expressions**: the value is the last
  expression of the taken branch, or `unit` when the branch does not end in
  an expression. A `when` expression must have an `else` branch; without one
  it may not match and is rejected.

```kotlin
var sign: byte = if (n < 0) -1 else 1
var code: ubyte = when (key) { 0x4C -> 1; 0x4F -> 2; else -> 0 }
```

- Unlabelled `break`/`continue` target the innermost enclosing loop;
  `break@name`, `continue@name`, `return@name` jump to the label `name`.
- A label is a named point inside a function: references may be forward or
  backward, and labels are local to the function.
- A `for` loop binds a read-only (`val`) integer loop variable scoped to the
  loop body; bounds and `step` are evaluated once in the outer scope before
  the loop starts, and `continue` advances the loop counter before the next
  iteration check.
- When the loop variable's type is omitted, it is inferred from the bounds
  (`0..255` -> `ubyte`, `0..256` -> `uword`, `-5..5` -> `byte`,
  `0 until hi` -> type of `hi`). Mixed non-literal bound types must be
  converted explicitly. `step` has the loop variable's type and must be
  positive (constant `step <= 0` is a compile error; a runtime `step <= 0`
  skips the loop).
- `defer { ... }` registers cleanup for the enclosing lexical block and runs
  it in **LIFO** order on normal fallthrough, `return` (after the return
  expression is evaluated), and `break`/`continue`/labelled jumps out of
  scopes opened inside it. It takes no value or type arguments and is only a
  statement; `return`, `return@`, `break`, `continue`, and nested `defer`
  inside a `defer` body are rejected. Inside an inlined lambda, `defer` runs
  before a caller `break`/`continue` or non-local `return` leaves the scope.
- Inclusive end bounds (`a..b`, `a downTo b`) and `step` test remaining
  distance before advancing, so `for (i in 0..255)` on `ubyte`,
  `for (i in 0..65535)` on `uword`, `for (i in 10 downTo 0)`, and
  `for (i in 250..255 step 10)` all terminate without wraparound.
- Ranges (`..`, `until`, `downTo`, `step`) are `for`-loop syntax only;
  standalone range values (`val r = 0..10`) and `in` checks (`x in 0..10`)
  are rejected.

## Operators

| Class | Operators | Notes |
|---|---|---|
| Arithmetic | `+` `-` `*` `/` `%` | wraps in the result type's width; for `byte`/`word`/`dword`, `/` and `%` are **signed** (truncate toward zero); for `float`, IEEE-754 |
| Equality | `==` `!=` | bitwise equality |
| Comparison | `<` `<=` `>` `>=` | **signed** for `byte`/`word`/`dword`, unsigned for `ubyte`/`uword`/`udword`; ordered `fcmp` for `float` |
| Bitwise | `&` `\|` `xor` `~` `.inv()` | any integer type, same-width operands; a literal mask may use the full width of the other operand (`word & 0xFF00`); unary `~x` and `x.inv()` compute bitwise complement (`xor -1`) |
| Shifts & rotates | `shl` `shr` `ushr` `rol(x[, n])` `ror(x[, n])` | any integer type; result is the value's type; a constant count must be `0 until width`, a variable count is masked to the width; `rol`/`ror` default `n` to `1` |
| Logical | `&&` `||` `!` | bool only; `&&`/`||` **short-circuit** (the old Wolin did not — that is a deliberate bug fix) |
| Increment | `++` `--` | prefix and postfix; postfix yields the old value, prefix the new one |
| Assignment | `=` `+=` `-=` `*=` `/=` `%=` | value must have the target's type (literals excepted) |
| Bit-assignment | `:=` `.=` `&=` `\|=` | `:=` sets bits (or), `.=` clears bits (and-not), `&=` and `\|=` mask; the mask may differ in width: narrower is extended, wider is truncated to the target's low bits |

### Precedence, highest to lowest

1. multiplicative: `*` `/` `%` **`&`**
2. additive: `+` `-` **`|`**
3. infix calls: **`xor` `shl` `shr` `ushr`**
4. comparison: `<` `<=` `>` `>=`
5. equality: `==` `!=`
6. conjunction: `&&`
7. disjunction: `||`

Note the difference from Kotlin: Wolin's grammar binds `&` at the
multiplicative level and `|` at the additive level, so `a | b xor c & d`
groups as `(a | b) xor (c & d)`. The shift operators are infix calls, so
they bind looser than arithmetic: `a + b shl 1` is `(a + b) shl 1`.

```kotlin
var c: ubyte = a & b | c          // (a & b) | c
var d: ubyte = a + b * c          // a + (b * c)
var e: bool = a < b && c == d     // (a < b) && (c == d)
```

### `++` / `--`

```kotlin
var i: ubyte = 0
i++            // i is 1; the expression's value was 0 (the old value)
var old: ubyte = i++
var fresh: ubyte = ++i
```

## Literals

- **Integers:** decimal `42`, hex `0xD020`, binary `0b00000011`,
  underscores allowed. Typed contextually: the expected type when there is
  one, else the smallest type holding the value (`ubyte`, then `uword`, then
  `byte`/`word` for negatives). A value that does not fit its declared type
  is "Value out of range".
- **Negative integers:** `-1` is a byte, `-32768` a word. `var x: ubyte = -1`
  is an error. A sign-prefixed literal takes the other operand's type in a
  binary operation, so `w == -1` on a `word` compares `word`s; without a
  context `-1` is a `byte`.
- **Reals:** `1.5` → `float`.
- **Booleans:** `true`, `false`.
- **Characters:** `'A'`, `'\n'` → `ubyte`. The character is converted to
  PETSCII with the same mapping as a string (see [PETSCII](#petscii)).
  Escapes: `\n` `\t` `\r` `\b` `\\` `\'` `\"` `\uXXXX`.
- **Strings:** `"text"` or triple-quoted `""""text"""`. Escapes: `\n` `\t`
  `\r` `\0` `\\` `\"` `\'` `\$` `\uXXXX`. Stored NUL-terminated in the data
  section. `${expr}` and `$name` interpolate (see below).

```kotlin
var ch: ubyte = 'A'
var s: string = "hi\r\n"
var b: ubyte = s[0]             // indexing a string yields a ubyte
```

### String interpolation

`"${expr}"` and `"$name"` render a value into the string. `\$` is a literal
dollar; a `$` not followed by an identifier or `{` is ordinary text.

| Part type | Rendering |
|---|---|
| `ubyte`, `byte`, `uword`, `word`, `udword`, `dword` | decimal |
| `bool` | `true` / `false` |
| `string` | the pointed-to bytes |
| `float` | 7 significant digits; fixed for exponents −3..6, `E` notation outside; `.0` on integral values |

There is no `char` type: `'A'` is a `ubyte`, so `${'A'}` renders `193`
(PETSCII $C1).
`unit`, arrays and function pointers are compile errors.

```kotlin
var n: ubyte = 42
var f: float = 1.5
print("n=${n} f=${f}")   // n=42 f=1.5
```

**Storage and lifetime.** Each syntactic template site has one static
256-byte buffer. The result is capped at 255 bytes plus NUL; a runtime
`string` part is truncated at the cap. The returned pointer is *borrowed*:
evaluating the **same site** again (a loop, a recursive call, another call
of the enclosing function) overwrites the bytes. Distinct sites have
distinct buffers, so nested templates and several interpolations in one
expression are safe. Copy the bytes if a result must survive a
re-evaluation.

Float interpolation is a self-contained formatter using the compiler-rt
soft-float routines float arithmetic already links; it adds no C library.
The format is 7 significant digits, not Kotlin's shortest round-trip:
`3.1415927f` prints `3.141593`.

## Arrays

```kotlin
var arr: ubyte[ubyte]^0x3000
arr[3] = 42
var v: ubyte = arr[3]
```

- The index may be any integer type; there are **no bounds checks**.
- `uword`-element arrays are scaled by the GEP; `ubyte` arrays are not.
- **Explicit length:** `T[N]` is an array of `N` elements with a `ubyte`
  index; `T[index, N]` names both the index type and the length. Without a
  length, the size is the index type's domain (`ubyte` → 256, `uword` →
  65536).
- An explicit length must fit the index type's domain and the 64 KiB address
  space; `uword[uword, 40000]` is rejected because two bytes per element do
  not fit.
- Global arrays without a fixed address are zero-initialised in the data
  section. Local arrays without a fixed address are stack storage.

### Array initialisers

A declaration may give an array its values with a list literal, a string
(for `ubyte`-element arrays), or — for global arrays — a compile-time
generator `{ index -> ... }`.

```kotlin
const val rowTable: uword[ubyte, 200] = { y -> (y.toUword() / 8) * 320 + (y.toUword() % 8) }
var pattern: ubyte[ubyte] = [12, 12, 12, 13]          // global, data section
var screen: ubyte[ubyte]^0x0400 = [176, 176]          // global, fixed address
var w: uword[uword] = [0, 1024, 0x3000]               // 16-bit elements
var line: ubyte[ubyte] = "HI\r\n"                     // 4 bytes + NUL
var empty: ubyte[ubyte] = []                          // explicit zero-fill

fun main() {
    var local: ubyte[ubyte]^0x2000 = [a + 1, 7]       // local fixed address
    var stack: ubyte[4] = [1, 2, 3, 4]                // local stack storage
    while (true) {}
}
```

- **Prefix fill.** Element *i* of the list goes to index *i*; the rest of
  the array stays zero. The list does not name the array's length.
- **Computed generators (`{ i -> ... }`).** Accepted on global arrays
  (`const val`, `val`, and `var`) with scalar element types. The parameter
  takes the array's index type and runs from `0` to `length - 1` at compile
  time. Generator bodies support arithmetic, bitwise, shift, comparison,
  logical, and conversion operators, local `val`/`var`, `if`/`else`, `when`,
  `while`/`do ... while`, `break`/`continue`, `return`, and earlier
  compile-time constants (including earlier constant arrays). Runtime
  entities and function calls are rejected, and runaway loops hit a step
  limit.
- **Constant rule (globals).** Every element of a global array initialiser
  must fold at compile time; an element that does not (a function address,
  a non-constant expression) is a compile error.
- **Local fixed-address arrays** may use arbitrary runtime expressions;
  the values are stored at function entry.
- **String initialisers** (`ubyte`-element arrays only): the string's bytes
  plus the NUL terminator, prefix fill, remainder zero.
- **Count check.** The list (or string + NUL) may not exceed the explicit
  length or, without one, the index type's domain; longer lists are a compile
  error.
- **Accepted positions:** global array initialiser (constant elements),
  global fixed-address array initialiser (constant elements), and a local
  array initialiser (runtime expressions, in stack or fixed-address
  storage). Anywhere else — `var x = [1, 2]` with no declared type,
  `arr = [1, 2]` in assignment position, a call argument — is a compile
  error.

### Unsized array views (`T[]`) and `slice(arr, offset)`

A function parameter or a local `val`/`var` view can use the unsized array
view syntax `T[]` to accept any array whose element type is `T`, regardless
of the caller's index type (`ubyte` or `uword`), explicit length, or
location (`var` RAM, `const val` ROM, or `^0xADDR` fixed hardware):

```kotlin
fun fill(buf: ubyte[], len: ubyte, v: ubyte) {
    var i: ubyte = 0
    while (i < len) {
        buf[i] = v
        i++
    }
}

var screen: ubyte[uword, 1000]^0x0400
var sprites: ubyte[64]

fun main() {
    fill(screen, 40, 32)
    fill(slice(screen, 40), 40, 160) // pointer view starting at screen[40]
    val row2: ubyte[] = slice(screen, 80)
    fill(row2, 40, 42)
    fill(sprites, 64, 0)
}
```

- **Representation.** A `T[]` value passes a 16-bit base pointer (`ptr`)
  with no runtime length header and no bounds check. Indexing computes
  `getelementptr` scaled by `sizeOf(T)`.
- **Conservative `volatile`.** Because a `T[]` view can alias either
  ordinary RAM or memory-mapped hardware (`^0xD000`, `^0x0400`), loads,
  stores, and `++`/`--` through a `T[]` view emit `volatile` memory
  operations so VIC-II/CIA writes are never optimised away.
- **`slice(arr, offset)`.** Returns a `T[]` view pointing `offset`
  elements into `arr` (where `arr` is any sized array or another `T[]`
  view; `offset` is an integer promoted to `uword`). Does not copy bytes.
- **Overload preference.** When a function has both an exact sized-array
  overload (`fun draw(buf: ubyte[16])`) and a slice overload (`fun
  draw(buf: ubyte[])`), calling it with a `ubyte[16]` selects the exact
  sized overload; other array lengths fall back to `T[]`.
- **Restrictions.** `T[]` is rejected on globals, struct fields, and return
  types (`"Unsized array type T[] can only be a parameter or local view"`),
  except when a `ubyte[]` declaration is initialised with `incbin(...)`
  (see below). Assigning a `ubyte[]` from a `uword[4]` rejects with
  `"Attempt reassign ubyte[] uword[ubyte, 4]"`.

### Binary embedding with `incbin`

`incbin(path[, offset[, length]])` embeds raw bytes from an external file at
compile time as a `ubyte` array initialiser:

```kotlin
const val CHARSET: ubyte[] = incbin("assets/font.bin")       // length & index inferred
var screen: ubyte[uword, 1000]^0x0400 = incbin("map.bin")    // fixed-address copy loop
val frame2: ubyte[] = incbin("sprites.bin", 64, 64)          // 64-byte subrange from offset 64
```

- **Raw binary (no PETSCII conversion).** Bytes are read verbatim from disk.
  The path string itself is also treated as raw ASCII (no PETSCII case swap).
- **Relative path resolution.** Relative paths resolve against the
  directory containing the `.wtk` source file that writes `incbin(...)`.
- **Size inference (`ubyte[]` or omitted type).** Declaring `const val D:
  ubyte[] = incbin(...)`, `val d = incbin(...)`, or `var s: ubyte[]^0x2000
  = incbin(...)` infers `ubyte[ubyte, N]` for `N <= 256` or `ubyte[uword,
  N]` for `N` in `257..65536`.
- **Optional `offset` and `length`.** `offset` defaults to `0`; `length`
  defaults to the remainder of the file from `offset`. Both must be
  compile-time integer literals inside the file's bounds (`length >= 1`).
- **Compact fixed-address copy.** Any fixed-address array initialised with
  more than 4 constant elements (including `incbin` into `^0x2000` or
  `^0x0400`) emits a `private unnamed_addr constant` table and a counted
  `volatile` copy loop rather than hundreds of unrolled `store volatile`
  instructions.
- **Restrictions.** Target element type must be `ubyte`. `incbin` is only
  valid as a declaration initialiser; using it in an expression or call
  argument fails with `"incbin can only initialise a declaration"`.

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
- Field types are a scalar (`ubyte`, `byte`, `uword`, `word`, `udword`,
  `dword`, `bool`, `float`, `string`, or a named enum alias), a trait,
  another struct, or a one-dimensional array of a scalar or a struct. Arrays of
  arrays are not types the grammar can spell.
- A struct cannot contain itself, directly or through another struct: the
  layout would have no fixed size.
- A struct is stored as a byte blob. An array of structs is a contiguous
  `N × sizeof(struct)` blob; element *i* starts at `i × sizeof(struct)`.
- A global struct/array is zero-initialised; its field initialisers are
  stored by the file's init function. A local struct is stack storage: its
  field initialisers are stored at the declaration. Fields without an
  initialiser are uninitialised in a local struct. A fixed-address root makes
  every default store volatile.
- Local arrays are stack storage, with or without an explicit count. A
  struct array is a stack blob, like a global one; a local array of structs
  does not need a fixed address.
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
- Not supported: constructors, struct literals, copying, assignment of one
  struct to another, struct return values, struct array list
  initialisers, and per-field `^0x...` fixed addresses (use `@offset(N)` and
  `pad(N)` with a fixed-address struct variable instead).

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
- **Trait hierarchy (`trait IoStream : Reader, Writer`).** A trait may declare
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
  none of its traits declare.
- A default body is copied into each implementor and checked there, so it
  may use that struct's fields (`this.w`) and its other methods. A method
  name may not collide with a field. Inherent and trait methods may be
  overloaded by parameter count and parameter types (across one or more
  `impl` blocks on the same struct, and inside a `trait`). Two inherent `impl`
  blocks may not duplicate the same `(name, paramTypes)` signature; two
  separate trait `impl` blocks *may* declare the same `(name, paramTypes)`
  signature (each gets a trait-qualified LLVM symbol and populates its own
  vtable; concrete `s.m(...)` calls are rejected as ambiguous unless an
  inherent method resolves the collision).
  The copy trades code size for a shared runtime body; every `(struct, trait)`
  vtable points at its implementor's copy.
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
- Not supported: trait bounds or generics, downcasting,
  methods on arrays or scalars, and methods that return a struct.

### Trait values

A trait name is a type: `var s: Shape`. The value is a 4-byte non-owning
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
- **Trait upcasting.** A subtrait value (`IoStream`) may be assigned, returned,
  unified in `if`/`when`, or passed anywhere a supertrait (`Reader`) is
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
  alignment header.
- Fixed-address structs work: the data pointer is the hardware address, and
  field access through `this` stays volatile.
- Trait values do not own their storage: a trait value is a non-owning
  reference, and `own T` cannot be converted to a trait value in v1.

## Fixed addresses and hardware

`var x: T^0xADDR` (or `^CONST_VAL`, `^(CONST_EXPR)`, `^Enum.ENTRY` of type `uword`)
declares the variable *at* the address: reads and writes
(including array element indexing and `++`/`--` on fixed-address arrays and
fixed-address struct fields) are direct `volatile` loads and stores of the
variable's width, and the variable has no storage of its own.

A `string` variable is a pointer, so its fixed-address slot holds a 2-byte
pointer; reads load that pointer and index the bytes it points at, exactly
like a global or local string.

```kotlin
var border: ubyte^0xd020         // the VIC-II border colour register
var screen: ubyte[ubyte]^0x0400  // screen RAM

fun main() {
    border = 6
    screen[10] = 13
}
```

### Dynamic memory-attached variables (`^expr`) and `addrOf`

Global `^0xADDR` (and constant `uword` expression) declarations fix a variable
at a compile-time constant address (folding to `FixedAddress`/`FixedArray` with
no runtime pointer capture). Inside a function, a local `var` or `val` may
instead attach to any runtime `uword` address expression via `^(expr)` (or
`^ident`), and `addrOf(target)` obtains the `uword` address of an existing
variable, array, struct field, or element:

```kotlin
fun writeWordAt(addr: uword, value: uword) {
    var cell: uword^(addr) = value   // volatile 16-bit write at runtime address
}

fun readOffset(base: uword, off: ubyte): ubyte {
    val byteAt: ubyte^(base + off.toUword())
    return byteAt                    // volatile 8-bit read
}

var spriteData: ubyte[64]

fun main() {
    val ptr: uword = addrOf(spriteData)
    val elemAddr: uword = addrOf(spriteData[3])
    val vicAddr: uword = addrOf(border) // works on fixed-address ^0xD020 too
    writeWordAt(0x0400, ptr)
}
```

- **Pointer capture at declaration.** `var x: T^(expr)` evaluates `expr`
  once at the declaration site, stores the resulting `ptr`, and performs
  `volatile` loads/stores on every subsequent read or write of `x`. Local
  fixed-size arrays `var buf: T[N]^(expr)` and unsized views
  `val v: T[]^(expr)` are also supported.
- **String views.** A fixed-address string (`var s: string^0x500`) is a
  2-byte pointer variable at that address: a read loads the pointer, exactly
  like a global or local string. A string view at a runtime `^(expr)`
  address is rejected (`View ... does not support string type`).
- **No separate `peek`/`poke` compiler primitive.** Dynamic `^expr` locals
  are the underlying language mechanism; `stdlib/wolin/mem.wtk` wraps them
  into `inline fun peek`, `poke`, `peekWord`, and `pokeWord`.
- **`addrOf(target)`.** Accepts a global/local scalar, array, struct,
  fixed-address variable (`^0xD020`), dynamic `^expr` variable, array
  element (`arr[i]`), or struct field (`s.f`) and returns its `uword`
  address. Cannot take a `CPU.*` flag, `const` scalar, or function literal.
- **`sizeOf<T>()` and `sizeOf(expr)`.** Returns the compile-time byte size
  of `T` (or `expr`'s type) as a constant `uword` (`1..65535`). Constant-folds
  in `const val`, `enum` entries, and global initialisers. Rejects `unit`,
  unsized slice views (`T[]`), type locations, and sizes `> 65535`.
- **Scoped REU borrow (`reuRead<T>(handle) { v -> ... }` / `reuWrite<T>(handle) { v -> ... }`).**
  Requires `stdlib/wolin/reu_heap.wtk` (`stdlib/c64/reu.wtk` + `stdlib/wolin/reu_heap.wtk`).
  Evaluates `handle` (`udword`) once, pins it via `reuPinRead`/`reuPinWrite`,
  and if the returned cache address is non-zero binds `v` as a local `T^(addr)`
  view (`val` with read-only elements for `reuRead`, mutable `var` for `reuWrite`),
  executes the block inline in the enclosing function's scope, and automatically
  calls `reuUnpin` in LIFO order on normal exit, `return`, `return@`, `break`,
  and `continue`. Evaluates to `bool` (`true` if pinned and executed, `false`
  for `REU_NULL` or cache exhaustion).
- **Restrictions.** Runtime `^(expr)` is local-only (globals require a
  constant `uword` address), must type-check as `uword`, and cannot declare
  a `const`, `CPU.*`, or `string` variable.

### Placement attributes (`@zeropage`, `@align`, `@section`)

File-scope declarations (`var`, `val`, and `const val` arrays) accept
linker placement annotations to control zero-page usage, alignment, and
custom sections:

```kotlin
@zeropage var irqFlag: bool          // .zp.bss (zero-initialised)
@zeropage var pointer: uword = 0x0400 // .zp.data (initialised before main)
@zeropage const val masks: ubyte[4] = [1, 2, 4, 8] // .zp.rodata

@align(64) var sprite0: ubyte[64]    // 64-byte aligned VIC-II sprite block
@align(256) const val sineTable: ubyte[256] = { i -> i } // page-aligned LUT
@section(".myram") var custom: ubyte[16] // custom ELF/linker section
```

- **`@zeropage`.** Places the variable in LLVM-MOS zero-page (`$0022..$008F`,
  avoiding LLVM-MOS's `__rc0..__rc31` virtual registers): `.zp.rodata` for
  `const` arrays, `.zp.bss` for zero-initialised globals, and `.zp.data`
  for non-zero initialisers. Pointers to `@zeropage` variables remain
  uniform 16-bit pointers (`addrOf` works identically).
- **`@align(n)`.** Emits LLVM `, align n` for a power of two `n` in
  `1..65536`. On the 6502 this prevents hardware misalignments (such as 64-byte
  VIC sprites or 2048-byte charsets) and eliminates `+1` cycle page-cross
  penalties on hot indexed table reads (`@align(256)`).
- **`@section("name")`.** Emits `, section "name"` verbatim in raw ASCII (not
  PETSCII-converted), for custom memory maps via `--linker-script`.
- **Restrictions.** Rejected on locals, struct fields, `^0xADDR`
  fixed-address variables, and scalar `const` declarations. `@zeropage` takes
  no arguments and cannot be combined with `@section`.

### Inline assembly, `nop()`, and `brk()`

Cycle-exact or privileged 6502 instructions can be emitted directly with
`asm(...)`, `nop()`, and `brk()`:

```kotlin
fun waitBadline() {
    nop()
    asm("sta $d020\nlda #$06")   // raw ASCII, $hex preserved literally
}

fun incBorderViaAsm(color: ubyte) {
    asm("sta $d020", "a", color) // pass operand in A
}

fun triggerMonitor() {
    brk()
}
```

- **Side-effect form `asm("template")`.** Emits an assembly block with type
  `unit` and LLVM-MOS's full conservative clobber mask
  (`"~{a},~{x},~{y},~{flags},~{memory}"`), forcing the backend to preserve any
  live registers around the block.
- **Constraint form `asm("template", "constraints", operands...)`.** Passes
  additional arguments directly to LLVM `call ... asm sideeffect` with the
  supplied constraint string.
- **Raw ASCII & literal `$` (no PETSCII).** Unlike normal Wolin strings,
  `asm` templates and constraints are **never** PETSCII-converted (so
  lowercase mnemonics `lda`/`sta` stay lowercase) and `$` followed by hex
  digits (`$d020`, `$0400`) is kept verbatim instead of expanding as string
  interpolation. `${...}` interpolation inside inline `asm` is rejected.
- **`nop()` and `brk()`.** Built-in `unit` intrinsics emitting single-word
  `nop` and `brk` inline assembly with empty clobbers (`""`).

### CPU registers

A mutable `var` cannot live in a general CPU register: `var x: ubyte^CPU.X` is
rejected by the checker. The exception for `var` is a writable status flag:
`var maskInterrupts: bool^CPU.I` (the interrupt flag) and
`var carry: bool^CPU.C` (the carry flag). A write lowers to `sei`/`cli` for
`CPU.I` or `sec`/`clc` for `CPU.C`; a read returns the bit as a `bool`.

Read-only local `val` bindings (`val y: ubyte^CPU.Y`, `val w: uword^CPU.XY`,
`val n: bool^CPU.N`, `val z: bool^CPU.Z`, `val v: bool^CPU.V`,
`val c: bool^CPU.C`, `val i: bool^CPU.I`) are allowed **without** an `=`
initialiser. They capture the register or flag immediately at the declaration
point into a read-only local slot. Because LLVM may still schedule instructions
between a ROM call and the following statement, prefer `out` parameters when
capturing secondary results from ROM routines.

| Register | Type | Notes |
|---|---|---|
| `CPU.A` `CPU.X` `CPU.Y` | `ubyte` | ROM parameters/returns/out, local `val` |
| `CPU.AX` `CPU.XY` | `uword` | 16-bit pairs (low byte first); ROM parameters/returns/out, local `val` |
| `CPU.C` | `bool` | Carry flag; `var`, local `val`, ROM parameters/returns/out |
| `CPU.I` | `bool` | Interrupt flag; `var`, local `val` |
| `CPU.N` `CPU.Z` `CPU.V` | `bool` | Negative, Zero, Overflow flags; local `val`, ROM `out` |

### ROM calls

A function declared with a fixed address and **no body** is a ROM (or any
fixed-address) routine. Every input parameter names the register (`CPU.A/X/Y`),
register pair (`CPU.AX/XY` on `uword`), or Carry flag (`bool^CPU.C`) it
arrives in. A `bool^CPU.C` input emits `sec`/`clc` immediately before `jsr`.

An `out` parameter captures an additional register (`CPU.A/X/Y`), register pair
(`CPU.AX/XY`), or status flag (`CPU.C/N/Z/V`) atomically inside the `jsr`
wrapper and writes it to the caller's mutable variable, array element, or
struct field. A return type names the primary result register, register pair,
or Carry flag (`bool` / `bool^CPU.C`).

```kotlin
fun chrout^0xffd2(c: ubyte^CPU.A)
fun setLfs^0xffba(lfn: ubyte^CPU.A, channel: ubyte^CPU.Y, dev: ubyte^CPU.X)
fun setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)
fun membot^0xff9c(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY
fun rdtim^0xffde(out hi: ubyte^CPU.Y): uword^CPU.AX
fun chkin^0xffc6(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A

fun main() {
    chrout('A')
    setLfs(0, 0, 8)          // LFS to drive 8
    var hi: ubyte = 0
    val loMid = rdtim(hi)
    var err: bool = false
    val status = chkin(0, err)
}
```

A pair lists its registers low byte first: `CPU.AX` uses `A` as the low byte
and `X` as the high byte; `CPU.XY` uses `X` as the low byte and `Y` as the
high byte, the layout the C64 kernal uses for 16-bit addresses and values.

Every fixed-address call conservatively informs LLVM that `A`, `X`, `Y`,
the tracked status flags (`C`, `V`), and `memory` may be overwritten by the
routine, so live values in the caller are spilled and reloaded safely even
when the wrapper is inlined under `-O2`/`-flto`. Duplicate input registers or
duplicate output registers on the same declaration are rejected.

### `return@<address>`

Tail-jumps to a fixed address instead of returning — the "continue with the
ROM routine" idiom. Each function may carry several sites; the address lives
at the site.

```kotlin
fun patch() {
    // ... do the patch ...
    return@0xea31        // jump into the ROM, not back to the caller
}
```

### Labels

A label is a named point inside a function:

```kotlin
fun main() {
    var i: ubyte = 0
    scan@
    while (i < 4) {
        i = i + 1
        if (i == 2) continue@scan
    }
    done@
    // ...
}
```

`name@` marks the point; `break@name`, `continue@name` and `return@name` jump
to it. All three compile to the same `jmp` to the label's block; the names are
intent: `break` leaves a region, `continue` resumes a loop, `return` is the
label form of the `return@<address>` tail-jump idiom. A label may be
referenced from before or after its definition, and is local to the function.
A label name may be any identifier.

Placement idiom: put `scan@` before a loop to retry it with `continue@scan`,
and `done@` after the loop to leave it with `break@done`. One label cannot
serve both: the continue target and the break target are different points.

A `return@<label>` is an in-function jump inside the handler. In an `if`
or `when` expression, a branch that ends in a label is a `unit` branch: the
other branch's value is used, and the jumping branch contributes none.

### Interrupts

`interrupt fun` marks a function as a 6502 interrupt handler. The
modifier's only effect is the function's exit: a normal exit emits `rti`
(return from interrupt) instead of the usual `rts`. A 6502 interrupt
handler was entered by the interrupt mechanism, not by a `jsr`, so it must
return with `rti`.

The backend emits a prologue and epilogue around the body that save and
restore A, X, Y and the software stack pointer, so a handler may freely use
the CPU registers and declare local variables.

An `interrupt fun` may not take arguments and may not return a value:
"Arguments not allowed for interrupt function!", "Return not allowed for
interrupt function!".

**Installing the handler.** The compiler does not install the handler; the
program writes its address to an IRQ vector:

```kotlin
var irqVector: uword^0x0314 = 0
irqVector = raster
```

Two vectors, two exit styles:

- **$FFFE** (the hardware IRQ vector): the handler runs with only the CPU's
  pushed status and return address on the stack, so its `rti` exit is
  correct; the prologue's A/X/Y save/restore keeps the interrupted program
  safe.
- **$0314** (the KERNAL's IRQ vector): the KERNAL's IRQ entry ($FF48) has
  already saved A, X, Y on the stack before `jmp ($0314)`, so a bare `rti`
  would pop those saved registers instead of the return address. A handler
  installed here must end with `return@0xea31`: the KERNAL's default IRQ
  tail ($EA31 → $EA81) re-runs the KERNAL's own IRQ work (cursor blink, key
  scan, jiffy clock), acknowledges the CIA1 interrupt, restores the saved
  A, X, Y, and performs the final `rti`.

**`return@<address>`** turns the exit into a `jmp <address>` instead of the
`rti`. Inside a handler the standard form is `return@0xea31`; outside
handlers it tail-jumps into fixed ROM code. Inside an `interrupt fun` that
contains `return@<address>`, the compiler still preserves `A`, `X`, `Y`,
`__rc0`/`__rc1`, and all clobbered `__rc*` zero-page virtual registers via an
`"interrupt"` body behind a `naked` trampoline, leaving the original entry stack
intact for `$EA31`/`$EA81`. Any plain `return` or fall-through path in the
same `interrupt fun` still exits via `rti` (never `rts`).

```kotlin
interrupt fun raster() {
    // ... do the handler's work ...
    return@0xea31   // jmp $EA31: the KERNAL finishes the IRQ
}
```

**`naked interrupt fun`.** Omits the automatic LLVM register-saving prologue
and epilogue (emitting `naked` on the IR function). Normal fall-through and
`return` still exit via `rti`, and `return@<address>` still emits `jmp
<address>`. Use `naked interrupt fun` for cycle-exact raster handlers where
you explicitly save and restore only the registers you use in inline `asm`,
or perform a minimal state transition with no C/Wolin register clobbers.
A naked handler **cannot declare local variables**: with no prologue there
is no software-stack frame to reserve or release, so a local would be placed
at the interrupted program's stack pointer and overwrite its live frame.
`naked` is rejected on non-interrupt functions (`"naked modifier is only
allowed on interrupt functions"`) and cannot be combined with `inline`.

**Custom linker scripts (`--linker-script`, `-T`, and `--all-ram`).** By
default `wolinc` links against LLVM-MOS's standard C64 map. Two linker modes
open up the rest of the 64 KiB address space:

- `--all-ram`: selects `stdlib/link/c64-allram.ld`, expanding usable program
  RAM across `$0800..$FFFF` (stack anchored in `$0200..$07FF`). Programs
  enabling `--all-ram` are responsible for banking out BASIC, KERNAL, and
  I/O via `$01` before reading or writing above `$9FFF` and for installing
  their own `$FFFE`/`$FFFA` vectors if KERNAL is banked out.
- `--linker-script <path>` / `-T <path>`: supplies a custom `.ld` script to
  `mos-c64-clang`. Mutually exclusive with `--hires` and `--all-ram`.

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
  instantiation is monomorphised, including across files. Type parameters are
  unbounded — bounded parameters (`fun <T : Shape>`) and generic traits are
  rejected.
- Borrowed view parameters use the same type syntax as function-type
  parameters: `(val view: T^) -> R` / `(var view: T^) -> R` inside an
  `inline fun` parameter type, and `fun peek(e: T^)` /
  `fun damage(var e: T^)` on ordinary functions and methods. `T^` is not a
  first-class type: no local, field, global, or return value may have it.
  A call passes an lvalue (local, field, array element, `^expr` view, or
  `own T`), which the body sees as storage of the instantiated type — no copy
  is made. Elements seen through `val T^` are read-only; `var T^` requires
  writable storage, so a `val` struct root, a `val` field, or a read-only view
  is rejected (`Cannot pass val ... to mutable var view parameter`). A `val`
  binding of an `own T` is accepted: the handle is immutable, the object is
  not. See *Owning pointers (`own T`), borrows (`T^`), and `Drop`* for
  auto-borrow rules.
- A capturing closure that captures a `T^` view cannot escape its borrow
  scope, and `this` cannot be captured by a non-inlined escaping closure.
- `sizeOf<T>()` and `sizeOf(expr)` yield a compile-time `uword` byte size
  (see Fixed addresses).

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
    capturing closures cannot use the inline slot. When `stdlib/wolin/heap.wtk`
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
  `stdlib/wolin/heap.wtk`. The compiler resolves the concrete impl statically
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

See `examples/own.wtk` for early-return and loop-break cleanup, a mutable
borrow, moves, reassignment, and the final `heapBytesUsed() == 0` check.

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
name: `<package>.<file>.<name>`. For a file `t.wtk` with no package that is
`t.wol_add`. The symbol map ties that name to the one the linked archive
exports, so the Rust library needs no knowledge of Wolin's naming:

```
# map.txt
t.wol_add = wol_add
```

```
wolinc --rust-archive libwollib.a --rust-map map.txt -o game.prg game.wtk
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

## Packages, imports, multiple files

Each input file is its own LLVM module; the driver module links them and
calls into them. Files declare a package; names from the same package are
visible without an import, names from other packages need an import.

```kotlin
// lib.wtk
package lib
fun helper(): ubyte { return 7 }
var shared: ubyte = 9

// main.wtk
package app
import lib.helper
import lib.shared

fun main() {
    var r: ubyte = helper()
    var s: ubyte = shared
}
```

- `import a.b.*` (wildcard) is supported; `import a.b as c` (alias) is a
  compile error.
- A file's own globals shadow same-package globals of other files; a global
  initialiser may reference another file's function.
- Global initialisation order is command-line order, same-package files
  first.

## Standard library

Nineteen files ship in `stdlib/`; pass the ones you use on the command
line before your own files:

```
wolinc stdlib/c64/kernal.wtk stdlib/c64/petscii.wtk stdlib/c64/vic.wtk stdlib/c64/sid.wtk stdlib/c64/cia.wtk stdlib/c64/ultimate.wtk stdlib/c64/reu.wtk stdlib/wolin/mem.wtk stdlib/wolin/reu_heap.wtk stdlib/wolin/heap.wtk stdlib/wolin/screen.wtk stdlib/wolin/input.wtk stdlib/wolin/string.wtk stdlib/wolin/io.wtk stdlib/wolin/meatloaf.wtk stdlib/wolin/math_int.wtk stdlib/wolin/math_float.wtk myprog.wtk -o myprog.prg
```

- `wolin/mem.wtk` (`package wolin`) — runtime memory access helpers built as
  `inline fun` wrappers over dynamic `^expr` locals:
  - `peek(addr: uword): ubyte` — volatile byte read at `addr`
  - `poke(addr: uword, value: ubyte)` — volatile byte write to `addr`
  - `peekWord(addr: uword): uword` — volatile 16-bit little-endian read at `addr`
  - `pokeWord(addr: uword, value: uword)` — volatile 16-bit little-endian write to `addr`
  Because all four are `inline fun`, they compile to zero call overhead.

- `wolin/math_int.wtk` (`package wolin`) — xorshift32 integer pseudo-random
  generator: 32-bit state, period 2^32 − 1, shifts and xors only. The
  sequence is deterministic; `seedRandomInt(seed: udword)` selects it and
  maps a zero seed to a nonzero default (zero is a fixed point). Draw with
  `randomUdword()`, `randomUword()` (high 16 bits), or `randomUbyte()`
  (high 8 bits). Not cryptographic.
- `wolin/math_float.wtk` (`package wolin`) — the same xorshift32 core with
  its own state. `seedRandomFloat(seed: udword)` seeds it and
  `randomFloat(): float` returns a uniform value in `[0, 1)` with 23
  mantissa bits. The generator uses no integer-to-float conversion or
  division: the top 23 state bits are written as the significand of a float
  in `[1, 2)` and `1.0` is subtracted. Not cryptographic.

- `c64/kernal.wtk` (`package c64.kernal`) — kernal entry points as
  fixed-address declarations: `chrout^0xffd2(c: ubyte^CPU.A)` outputs the
  byte in A.
- `c64/petscii.wtk` (`package c64.petscii`) — the PETSCII control codes
  returned by `GETIN` and accepted by `CHROUT`, as `ubyte` constants in
  `enum Petscii`: `Petscii.RETURN`, `Petscii.DELETE`, the cursor keys,
  `HOME`, `CLEAR`, `INSERT`, `REVERSE_ON`/`REVERSE_OFF`, the character-set
  switches, the colour codes, the function keys, and `STOP`/`RUN`. Every
  use inlines the value; the enum occupies no storage.
- `wolin/screen.wtk` (`package wolin`) — Wolin built on the kernal:
  `print(x: string)` writes every byte up to the NUL terminator through
  `chrout`. Use `\r` (`0x0D`) in the string for a screen newline.
  `printAt(row, col, s, color)` writes a string straight into screen RAM
  at row and column, in the given colour; `screenCode(p)` is the PETSCII
  → screen code conversion it uses (screen RAM holds screen codes, not
  PETSCII — see [PETSCII](#petscii)). Fixed-address windows `screen` ($0400)
  and `colorRam` ($D800) sit on top; `clearScreen^0xe544` clears the
  screen through the kernal.
- `wolin/input.wtk` (`package wolin`) — keyboard input built on the kernal:
  `waitKey(): ubyte` polls `getin` (`GETIN`, `$FFE4`) until a non-zero
  PETSCII byte arrives from the keyboard buffer and returns it.
  `inputLine(buf: ubyte[], maxLen: uword): uword` reads a line into `buf`
  (capacity `maxLen` bytes including the NUL terminator) at the current
  cursor position, so call it after `println` to get a field on the next
  line. The field has a reverse-video block cursor, insert-at-cursor
  typing, cursor left/right, delete/backspace, Return, and a scrolling
  window when the line is wider than the screen from the cursor column.
  Returns the stored length and always NUL-terminates; on Return the
  cursor moves to the start of the next line. `input.wtk` uses the screen
  helpers, so link `wolin/screen.wtk` before it.
- `wolin/string.wtk` (`package wolin`) — safe, length-bounded operations for
  NUL-terminated PETSCII strings (`string` and mutable `ubyte[]` views,
  overloaded where inputs are read-only):
  - `STR_NOT_FOUND` (`0xffff`) — sentinel returned by search functions.
  - Length & emptiness: `strLen(s, maxLen)`, `strIsEmpty(s)`.
  - Safe copy, slice, and concatenation (always NUL-terminated when `dstSize > 0`):
    `strCopy(dst, src, dstSize)`, `strCopyN(dst, src, count, dstSize)`,
    `strCat(dst, src, dstSize)`, `strSub(dst, src, start, count, dstSize)`.
  - Bounded comparison & equality (`-1`/`0`/`1` as `byte`, or `bool`):
    `strCmp(a, b, maxLen)`, `strEq(a, b, maxLen)`,
    `strCaseCmp(a, b, maxLen)`, `strCaseEq(a, b, maxLen)`.
  - Bounded search & prefix/suffix: `strChr(s, ch, maxLen)`,
    `strRChr(s, ch, maxLen)`, `strStr(haystack, needle, maxLen)`,
    `strContains(haystack, needle, maxLen)`,
    `strStartsWith(s, prefix, maxLen)`, `strEndsWith(s, suffix, maxLen)`.
  - In-place `ubyte[]` edits: `strClear(dst, dstSize)`,
    `strFill(dst, ch, count, dstSize)`, `strToUpper(buf, maxLen)`,
    `strToLower(buf, maxLen)`, `strReverse(buf, maxLen)`,
    `strTrimLeft(buf, maxLen)`, `strTrimRight(buf, maxLen)`,
    `strTrim(buf, maxLen)`.
  - PETSCII character helpers: `isDigit`, `isLower`, `isUpper`, `isAlpha`,
    `isAlnum`, `isSpace`, `isHexDigit`, `toUpperChar`, `toLowerChar`.
  - Bounded number formatting & parsing: `uwordToStr`, `wordToStr`,
    `ubyteToHex`, `uwordToHex`, `strToUword(s, maxLen)`,
    `strToWord(s, maxLen)`.
- `wolin/io.wtk` (`package wolin`, requires `c64/kernal.wtk`, `wolin/mem.wtk`, and
  `wolin/string.wtk`) — trait-based structured I/O over KERNAL logical files
  and RAM streams, using `uword` bounds so reads, writes, and IEC
  filenames/URLs work beyond 255 bytes:
  - Trait hierarchy: `Channel` (`close`, `isOpen`, `isEof`, `status`, `error`,
    `hasError`, `clearError`, `resetEof`) → `Reader` (`readByte(): word`,
    `readBytes`, `readString`, `readLine`, `readUntil`, `skip`, `drain`) &
    `Writer` (`writeByte`, `writeBytes`, `writeString`, `writeLine`,
    `writeCrLf`) → `IoStream : Reader, Writer` (`flush`).
  - `File` (`impl File : IoStream`) with inherent `open` overloads (auto-LFN or
    explicit LFN, `string` or `ubyte[]` name; uses `SETNAM` up to 255 bytes and
    direct IEC `LISTEN`/`SECOND`/`CIOUT` for longer names/URLs on `dev >= 4`),
    safe per-op `chkin`/`chkout` + `clrchn`, `$0090` status clearing,
    EOI-on-last-byte tracking, and `IoStatus`, `IoError`, `IoDevice`, and
    `SecondaryAddr` named enums.
  - `MemStream` (`impl MemStream : IoStream`) over a RAM buffer via `peek`/`poke`,
    plus `copyStream(src: Reader, dst: Writer, buf, bufSize)`.
- `wolin/meatloaf.wtk` (`package wolin`, requires `wolin/io.wtk` and
  `wolin/string.wtk`) — Meatloaf ESP32 IEC clients built on `IoStream`:
  - `HttpClient` (secondary address `2` full-mode HTTP/HTTPS + RFC 6901 JSON
    Pointer): `open`, `attach`, `close`, `isOpen`, `isEof`, `error`,
    `hasError`, `clear`, `method`, `header` (`string` and `ubyte[]` overloads),
    `addHeader`, `body`/`bodyString`, `appendBody`/`appendBodyString`
    (supporting `uword`-length strings/buffers), `send`, `readStatus`,
    `readByte`, `beginHeaders`/`readHeaderLine`,
    `beginBody`/`readBody`/`readBodyString`, `beginJson`/`readJsonString`/`json`,
    `stream`.
  - `DosChannel` (secondary address `15` DOS command/status channel): `open`,
    `attach`, `close`, `send`, `readStatus`, `command`, `query`.
  - JSON request helpers: `jsonWriteEscapedByte`, `jsonWriteEscaped` (write
    JSON-escaped `string` or `ubyte[]` text to any `Writer`).
- `c64/vic.wtk` (`package c64.vic`) — the VIC-II register map ($d000-$d02f) as
  fixed-address `ubyte` windows: `sprite0X`…`sprite7Y` (sprite
  coordinates), `rasterCounter`, `screenAddressHigh`/`screenAddressLow`,
  `interruptStatus`/`interruptEnable`, `borderColor`,
  `backgroundColor0`–`backgroundColor3`, `spriteColor0`–`spriteColor7`
  and friends. A read fetches the register, a write stores it; the two
  read-only collision registers are declared `val`.
  The file also declares the enums that name the register values:
  `Color` (the 16 palette values), `SpriteMask` (bit n selects sprite n),
  `InterruptSource` and `InterruptFlag` (the IRQEN and IRQST bits),
  `Control1` and `Control2` (the bits of $d011 and $d016).
- `c64/sid.wtk` (`package c64.sid`) — the SID register map ($d400-$d41f) as
  fixed-address `ubyte` windows: the three voices (frequency, pulse width,
  control, envelope), the filter (cutoff, resonance and routing, mode and
  volume), and the read-only oscillator and envelope outputs. The file also
  declares the enums that name the register values: `Waveform` (the
  waveform bits of a voice control register), `VoiceControl` (its TEST, RING,
  SYNC and GATE bits), `FilterRouting` (which voices the filter takes),
  `FilterMode` (the lowpass, bandpass, highpass and voice-3-off bits) and
  `Volume` (the sixteen master volume steps). 
- `c64/cia.wtk` (`package c64.cia`) — both MOS 6526 interface adapters, CIA 1
  at $dc00 and CIA 2 at $dd00, in one file: the sixteen registers of each
  chip (ports and their directions, the two timers, the time-of-day clock,
  the serial data register, the interrupt control and status register and
  the two control registers). The file also declares the enums that name
  the register values: `CiaControl` (the control register bits), `TimerBClock`
  (the two-bit clock source field of control register B), `CiaInterruptSource`
  (the interrupt sources, whose bit positions are the same for the flags
  and the enables), `InterruptMask` (the fill bit of the mask register),
  `JoystickButton` (the joystick bits, active low) and `VicBank` (the
  inverted bank select of CIA 2's port A). Two registers do not read back
  what was written: the control registers show the timers' running state in
  their start bit, and the interrupt control register is a flag register
  that clears its flags when read.
- `c64/ultimate.wtk` (`package c64.ultimate`) — the Ultimate 64 turbo
  control registers: `turboControl` ($d031, the speed index in bits 3-0 and
  the badline timing in bit 7), `turboEnableBit` ($d030, write bit 0 to
  choose 1 MHz or the menu settings, read it for the turbo state), the
  write-only SuperCPU speed-select registers ($d07a normal, $d07b turbo)
  and the read-only SuperCPU mode detect register ($d0bc). The registers
  are only decoded when the Turbo Mode selector in the Ultimate menu is
  set to `U64 Turbo Registers` or `Turbo Enable Bit`; otherwise they read
  $FF. The enums name the values: `TurboBadline` (bit 7 of $d031),
  `TurboSpeedU64` and `TurboSpeedU64E2` (the two speed-index tables, which
  differ above 4 MHz), `TurboEnableWrite` (the $d030 write values) and
  `TurboEnableRead` (its read values). `setTurbo(speed, badline)` writes
  the speed index and the badline bit in one store to $d031.
- `c64/reu.wtk` (`package c64.reu`) — the RAM Expansion Unit controller
  registers ($df00-$df0a) and DMA helpers for the 1700, 1764, 1750 and
  compatible units. `swapIn(c64Addr, reuAddr, length)` copies REU → C64,
  `swapOut` copies C64 → REU, `fill(c64Addr, length, value)` fills through
  a fixed REU byte, and `copy(dest, src, length)` stages a block in the REU,
  which makes it fast and safe for overlapping ranges. `transfer(...)` runs
  any `ReuCommand` (`STASH`, `FETCH`, `SWAP`, `COMPARE`), and
  `setReuAddress(...)` loads the three REU address registers. `length` is
  the hardware transfer length: 0 means 65536 bytes, and a range may wrap
  at the end of C64 RAM or the REU. `fill` and `copy` use `reuScratch`, a
  writable REU address (bank 0 by default); set it to an unused area before
  the first call, and leave `length` bytes free for `copy`. `ReuAddressControl`
  names the fixed-address modes; the helpers restore the counting mode when
  they finish.
- `wolin/reu_heap.wtk` (`package wolin`, requires `c64/reu.wtk`) — 24-bit REU
  heap allocator and C64 RAM cache manager supporting 128 KiB–16 MiB REUs.
  `reuHeapInit(): bool` probes REU presence and installed bank count, and
  initialises a two-level BAM in REU Bank 0 (reserving block 0 at `0x000000`
  for `reuScratch` and blocks `1..bamPages` for the BAM). `reuAlloc(bytes: uword): udword`
  allocates contiguous 256-byte REU blocks and packs `(bytes, startBlock)` into
  an `udword` handle (`REU_NULL = 0` on failure). `reuFree(handle: udword): bool`
  coalesces freed blocks in the BAM (refusing if currently pinned). An 8-slot
  (`2048`-byte) C64 LRU/pin cache backs `reuPinRead`, `reuPinWrite`, `reuUnpin`,
  `reuFlush`, `reuFlushAll`, and the library `inline fun` scoped-borrow helpers
  `reuRead<T>`/`reuWrite<T>` (plus `reuAllocFor<T>`, `reuAllocInit<T>`,
  `reuForEach<T>`, `reuForEachWrite<T>`, `reuWithTemp<T>`),
  `reuHeapAvailable()`, `reuTotalBanks()`,
  `reuTotalBlocks()`, and `reuFreeBlocks()`. Not IRQ-reentrant.
- `wolin/heap.wtk` (`package wolin`) — C64 RAM free-list allocator and the
  Phase 2B closure runtime. `heapInit()` manages free RAM between the end of
  static BSS and 4 KiB below the software stack; `heapInitRange(start, end)`
  selects an explicit arena. `heapAlloc(bytes)`/`heapFree(ptr)` split and
  coalesce 2-byte-aligned blocks (minimum 4 bytes), with
  `heapIsAllocated(ptr)`, `heapAvailable()`, `heapBytesFree()`,
  `heapBytesUsed()`, and `heapLargestFreeBlock()`. Generic helpers
  `heapAllocFor<T>()`, `heapNew<T> { v -> ... }`, `heapRead<T>(addr) { v -> ... }`,
  and `heapWrite<T>(addr) { v -> ... }` are `inline fun`s with no call
  overhead. `heapNew<T>` returns `own T` and is the owning allocation entry
  point; an allocation failure returns a zero owner whose drop is a no-op.
  `heapAllocFor<T>()` returns a raw `uword` for collection/array-backed
  storage, and `heapRead`/`heapWrite` expose typed `T^` views over a raw
  address. The file also declares the `Drop` trait and the package-private
  `__ownFromUword<T>` bridge used by `heapNew`. It provides the compiler's
  heap-closure ABI (`__closureAllocEnv`, `__closureFreeEnv`,
  `__closureBoxAlloc`, `__closureBoxRetain`, `__closureBoxRelease`) used by
  `freeClosure`.
- `c64/hires.wtk` (`package c64.hires`) and `c64/hires_tables.wtk` — the
  bitmap library and its lookup tables. They require `--hires`: code lives
  in `$0801-$BFFF`, the stack in `$C000-$CFFF`, I/O stays at
  `$D000-$DFFF`, and the bitmap occupies `$E000-$FFFF` (8000 bytes from
  `$E000`, with `$FF40-$FFFF` reserved). In standard bitmap mode the screen
  matrix holds each 8×8 cell's colours: high nibble foreground, low nibble
  background. `hiresInit(border, background, foreground)` selects VIC bank 3,
  bitmap mode and fills that matrix; it saves `$01`, `$D011`, `$D015`, `$D016`,
  `$D018`, `$D020`, `$D021`, `$DD00` and `$CC`; `hiresDone()` restores them.
  `clear()` zeroes the
  8000 bitmap bytes and works with the KERNAL mapped in or out.
  `plot(x, y)` and `line(x0, y0, x1, y1)` read the bitmap, so the KERNAL
  must be out: call `setKernal(false)` before the drawing batch and
  `setKernal(true)` after it. `setKernal(true)` restores the caller's
  interrupt state. Coordinates are not clipped; valid X is 0-319 and Y is
  0-199.

```wtk
package app
import wolin.print
fun main() { print("hi") }
```
`print` indexes with a `ubyte`, so a string longer than 255 bytes wraps
the index and prints forever; that is the v1 limit on all string
indexing. A kernal routine that returns a value declares the register
the result comes back in: `readst^0xffb7(): ubyte^CPU.A` (see
[ROM calls](#rom-calls)). String bytes go out as written: screen codes are
the index and prints forever; that is the v1 limit on all string
indexing. Kernal routines that return a value in A cannot be declared
yet (see `TODO.md`). String bytes go out as written: source strings are
converted to PETSCII at compile time (uppercase letters to $C1–$DA,
lowercase to $41–$5A), and CHROUT maps them onto the screen-code
character set.

## PETSCII

A source string or character literal is mapped to PETSCII at compile time,
through the 64tass Unicode → PETSCII table. The case is inverted on the way:
an uppercase letter becomes the PETSCII high range ($C1–$DA), a lowercase
letter the low range ($41–$5A). The box-drawing, block, suit and symbol
characters have their PETSCII slots too, so a source frame like

```wtk
print("┌───────┐")
```

reaches the screen as PETSCII $B0 $C0 $C0 $C0 $C0 $C0 $C0 $C0 $AE.

The case inversion is undone by the KERNAL: CHROUT maps PETSCII onto the
screen codes, and PETSCII $41 (a lowercase 'a') becomes screen code
$41 (an uppercase 'A'). The two cancel, so the text reads on screen with
the case it was written in.

Screen RAM holds **screen codes**, not PETSCII: the VIC-II indexes the
character ROM by the screen code, and the two differ. `chrout` does the
conversion; a program that writes screen RAM directly has to do it too,
which is what `wolin.printAt` does through `wolin.screenCode`:

| PETSCII | screen code |
|---------|-------------|
| $20–$3F | $20–$3F |
| $40–$5F | $00–$1F |
| $60–$7F | $40–$5F |
| $80–$9F | $C0–$DF |
| $A0–$BF | $60–$7F |
| $C0–$FE | $40–$5F |
| $FF | $5E |

The table was measured on a C64: every PETSCII byte was sent through
CHROUT and the resulting screen RAM read back.

## Diagnostics

Errors are `SemaException`s with a message that names the problem:

| Message | Cause |
|---|---|
| `Unsupported construct: <name>` | a v1-rejected Kotlin construct; the name identifies it (`class C`, `elvis operator`, `range expression`, …). The full catalogue is pinned by `UnsupportedTest`. |
| `Attempt reassign X Y` | mixed operand types in arithmetic/comparison/bitwise/shift, or an assignment whose value has a different type |
| `Shift count N is not less than the width W` | a constant shift count at or beyond the value's width |
| `Shift count N is negative` | a negative shift count |
| `Value out of range` | a literal that does not fit its declared type |
| `Unknown struct X` / `Unknown variable X` / `Unknown function X` | resolution failure |
| `X conversion requires an integer or float, not Y` | a conversion (`to*()`) on a non-numeric value |
| `Operator ~ is not defined for X` | `~` applied to a non-integer type |
| `rol expects 1 or 2 arguments, got N` / `ror expects 1 or 2 arguments, got N` | wrong argument count for `rol` / `ror` |
| `rol requires an integer operand, not X` / `ror requires an integer operand, not X` | non-integer value passed to `rol` / `ror` |
| `rol count must be an integer, not X` / `ror count must be an integer, not X` | non-integer rotate count passed to `rol` / `ror` |
| `uword expects 2 arguments (hi, lo), got N` / `udword expects 2 arguments (hi, lo), got N` | wrong argument count for `uword(...)` / `udword(...)` |
| `X high part must be Y, not Z` / `X low part must be Y, not Z` | wrong high or low argument type in `uword(hi, lo)` or `udword(hi, lo)` |
| `Cannot assign to val X` / `Cannot assign to val field X` | assignment to a `val`, including a parameter, a `val` struct field, or a field of a `val` struct |
| `Cannot increment a val X` / `Cannot increment a val field X` | `X++` or `X--` on a `val`, a parameter, a `val` struct field, or a field of a `val` struct |
| `The else branch of a when must be last` | `else` not in the final position |
| `when condition type X does not match subject type Y` | subject-form `when` with a mismatched condition |
| `this when expression may not match any branch` | a `when` expression with no `else` |
| `Array literal needs an array type` | `var x = [1, 2]` with no declared array type |
| `Array literal can only initialise a declaration` | an array literal in assignment or expression position |
| `Too many array elements` (with the length) | a list longer than the explicit length or index domain |
| `String initialiser needs a ubyte element type` | a string initialiser on a `uword`-element array |
| `String initialiser too long` (with the length) | a string whose bytes + NUL exceed the explicit length or index domain |
| `Array initialiser must be a list or a string` | a local array initialised from some other expression |
| `Array length must be at least 1` | an explicit array length is zero |
| `Array length N exceeds the X index range M` | an explicit length does not fit the index type |
| `Array X does not fit in the 64 KiB address space` | length × element size, or a fixed base, exceeds 64 KiB |
| `A struct value is not first class` | a struct is copied, passed, returned, or used as a value; binding it to a trait reference is allowed |
| `Cannot assign a struct value; assign a field instead` | `points[i] = ...` rather than `points[i].field = ...` |
| `Struct X has no method Y` | a method-style call whose name is not implemented for `X` |
| `Unknown trait X` | an `impl X : Y` naming no visible trait |
| `Trait X has no method Y` | a call on a trait value naming no trait method |
| `Struct X does not implement trait Y` | returning or assigning a struct that does not implement the trait |
| `Impl of trait X for Y is missing method Z` | a required trait method has no implementation |
| `Method X does not match trait Y` | the implementation's parameter or return types differ |
| `Trait X does not declare method Y` | an extra method in a trait impl |
| `Duplicate impl of trait X for Y` | two impls of one trait for one struct |
| `Duplicate method X in struct Y` | two methods with the same name and parameter types in one struct |
| `Duplicate method X in trait Y` | two methods with the same name and parameter types in one trait |
| `Duplicate function <sig>` | two free functions with the same name and parameter types |
| `External function X cannot be overloaded` | an `external fun` sharing a name with another function |
| `Interrupt handler X cannot be overloaded` | an `interrupt fun` sharing a name with another function |
| `No overload of X takes N arguments` | an overloaded call with no matching arity |
| `No matching overload for call to X(...)` | an overloaded call whose argument types match no candidate |
| `Ambiguous overload for call to X` | an overloaded call matching more than one candidate |
| `Ambiguous function reference X` | taking a `uword` address of an overloaded function name |
| `Method X collides with a field of Y` | a method and a field share a name |
| `this is only available in an impl method` | `this` in a free function or function literal |
| `impl for X must be in the same file as the struct` | a cross-file inherent/trait impl |
| `Struct field X is not a scalar, trait, struct or array type: Y` | an unsupported field type |
| `Struct X contains itself` | a direct or indirect recursive struct field |
| `Struct field X initialiser must be a literal or constant expression` | a runtime variable, call or other non-constant expression as a field initialiser |
| `Struct field X initialiser has type Y, not Z` | a field initialiser that does not match the field type |
| `Struct field X of struct type cannot have an initialiser` | a struct-typed field with `= …` |
| `Struct array field X must be initialised with a list or a string` | a non-list, non-string initialiser on an array field |
| `Cannot assign an array field; assign an element instead` | `p.arr = other` rather than `p.arr[i] = value` |
| `Unknown label X` | a labelled jump to a name that is not a label of the current function |
| `Label X already defined` | the same label name declared twice in one function |
| `Duplicate enum entry X` | two entries of one enum share a name |
| `Enum underlying type must be an integer type, not T` / `An enum cannot have a fixed address` | non-integer/nullable `: Type` or `^addr` on an `enum` |
| `Enum value must be a constant expression` / `Enum value must have type T, not U` | non-constant expression or type mismatch in an `enum` entry |
| `Enum value out of range` | an enum value or autonumber outside the underlying integer type's range |
| `Enum entry Y.X is not yet defined` / `Circular constant dependency involving X` | forward entry reference within an enum or cyclic `const val`/`enum` definitions |
| `Duplicate enum X` | two visible named enums share a name |
| `Enum name X is reserved` | the name is a built-in type or `CPU` |
| `Unknown enum entry X in Y` | `Y.X` names no entry of enum `Y` |
| `Enum Y is a type, not a value` | an enum name used where a value is expected |
| `Cannot assign to enum entry Y.X` | assignment to an enum entry |
| `A const declaration must be a val` | `const var x = 1` |
| `A const declaration cannot have a fixed address` | `const val x: ubyte^0xd020 = 5` |
| `A const declaration must have a scalar type` | a `const` of a `string`, an array, a struct or a trait |
| `A const declaration must be initialised with a constant expression` | a `const` with no initialiser, a runtime dependency, or an unfoldable expression |
| `A const declaration's type must match its value` | an integer literal on a `float`, a boolean literal on an integer type |
| `Cannot increment a constant X` / `Cannot decrement a constant X` | `X++` or `X--` on a constant |
| `Unsupported construct: property modifier '<kw>'` | a property modifier other than `const` or `volatile` |
| `A declaration cannot be both const and volatile` | `const` and `volatile` combined on one declaration |
| `A volatile declaration must be a var` | `volatile val x = ...` |
| `Cannot increment a value that is not an array` / `Cannot decrement a value that is not an array` | `s[i]++` or `s[i]--` on a `string` |
| `Unsupported construct: annotation` | an annotation other than `@align`, `@section`, or `@zeropage` |
| `Function X cannot be both inline and noinline` / `Method X cannot be both inline and noinline` | `inline` and `noinline` combined on one declaration |
| `An external function cannot be inline: X` / `An external function cannot be noinline: X` | `inline` or `noinline` on an `external fun` |
| `An interrupt handler cannot be inline: X` | `inline` on an `interrupt fun` |
| `naked modifier is only allowed on interrupt functions` | `naked` on a regular function or method |
| `A naked interrupt function cannot declare local variables: X` | a `val`/`var` inside a `naked interrupt fun` |
| `Abstract method X cannot be inline or noinline` | `inline` or `noinline` on a bodyless trait method |
| `Inline asm must be a constant ASCII string literal` | `asm()` without a constant literal template |
| `nop does not accept arguments` / `brk does not accept arguments` | arguments passed to `nop()` or `brk()` |
| `addrOf expects 1 argument` / `Cannot take addrOf ...` | invalid `addrOf(...)` call or non-addressable target |
| `Dynamic address is only allowed on local declarations` | runtime `^expr` on a file-scope/global variable or struct field |
| `Dynamic address must be uword, not X` / `Fixed address must be uword, not X` | `^expr` whose expression is not a `uword` |
| `Unsized array type T[] can only be a parameter or local view` | `T[]` used on a global, struct field, return type, or uninitialised local |
| `slice target must be an array, got X` / `slice offset must be an integer, got X` | non-array target or non-integer offset passed to `slice(...)` |
| `@align requires 1 positive power-of-two integer argument` / `@align argument must be a positive power of two` | missing, non-constant, or non-power-of-two `@align(...)` argument |
| `@section requires 1 ASCII string literal argument` / `@section name cannot be empty` / `@zeropage takes no arguments` | malformed `@section` or `@zeropage` annotation |
| `Cannot combine @zeropage with @section` / `Placement annotations apply only to file-scope variables` | `@zeropage` + `@section` together, or placement annotation on local/field/fixed/scalar `const` |
| `incbin file not found: <path>` / `incbin offset ... out of bounds` / `incbin range ... exceeds` | missing resource file or out-of-range `offset`/`length` |
| `incbin requires a ubyte array element type` / `incbin can only initialise a declaration` | `incbin` used with non-`ubyte` array type or outside declaration initialiser |
| `Fixed address function X uses R for more than one parameter` / `outputs R more than once` | duplicate register or flag across inputs or outputs of a fixed-address function |
| `out parameters are only supported on fixed-address functions` | `out` parameter on a regular function or method |
| `Argument to out parameter must be a mutable variable, array element, or field` / `Cannot pass val ... to out parameter` | non-lvalue, `val`, `const`, `enum`, or `CPU.*` flag passed to an `out` parameter |
| `Struct field X cannot be const` | `const val` declared inside a `struct` body |
| `Struct field X @offset(N) precedes current offset M` | `@offset(N)` moves backwards or overlaps an earlier field or padding |
| `@offset requires 1 integer argument in 0..65535` / `@offset can only be used on struct fields` | malformed `@offset` or `@offset` used on a global or local variable |
| `pad requires 1 positive integer byte count in 1..65535` | invalid byte count or arity in struct `pad(...)` |
| `Unsupported construct: struct modifier '<kw>'` / `struct member '<name>'` / `struct annotation` | unsupported modifier, annotation, or non-`pad` member in a `struct` |
| `Read-only CPU register binding X cannot have an initialiser` / `Invalid CPU register binding X` | `val x: T^CPU.*` with `= ...` or mismatched type/register |
| `For loop variable must have an integer type, not X` / `For loop variable cannot have a fixed address` | non-integer, nullable, or `^addr` type on a `for` loop variable |
| `For loop step must be positive` | constant `step <= 0` in a `for` loop |
| `An own local declaration requires an initializer` | an `own` local declaration without `= ...` |
| `own T must be bound to a local variable` | an owner used as a temporary: member access on a call, statement position, an `if`/loop body tail, or a `when` subject |
| `own T must come from a call or a variable move` | a composed `if`/`when` owner value, a block tail, or another non-call, non-variable move source |
| `own T has no Drop impl` | `own T` where `T` has no visible `impl T : Drop` |
| `use of moved value X` / `X may have been moved` | an owner used after a move, or after a branch join or loop back edge that may have moved it |
| `cannot move X while it is borrowed` | moving an owner through a later argument or an inlined lambda body while a call borrows it |
| `Operator == is not defined for own values` / `Operator != is not defined for own values` | comparing two owners, directly or as temporaries |
| `own T is not allowed in struct fields` / `own T is not allowed in arrays` / `own T is not allowed in globals` / `own T is not allowed in non-inlined closures` / `own T is not allowed in non-inlined function types` / `own T is not allowed in an interrupt handler` | an `own` in a v1-unsupported position |
| `Nested own type is not allowed` / `own T cannot be nullable` / `own T cannot have an explicit address` | invalid owner type form |
| `own T requires wolin.heapFree` | an `own T` program whose scope does not see the heap module's `heapFree` |
| `ownFromUword is only available in package wolin` | user code calling the owner bridge |
| `heap allocation is not allowed in an interrupt handler` | direct or transitive call to a non-external function that reaches heap allocation, heap free, owner drop, or closure-environment allocation from an `interrupt fun`; indirect calls through function values or `uword` addresses are not analysed |
| `Borrow argument must be an owned variable, not a temporary owner` / `Borrow argument must be a variable, field, or array element` | a temporary owner or non-lvalue passed to a `T^` parameter |
| `Cannot pass val ... to mutable var view parameter` | a `val` struct root, `val` field, or read-only view passed to `var T^`; a `val` owner binding is accepted |

## Semantics notes — where v1 differs from the old Wolin

- **`float` is IEEE-754**, not the Wozniak FFP format. Old float data is not
  byte-compatible.
- **Literals are typed contextually** with no implicit promotion; the old
  language had the same no-promotion rule.
- **`&&` / `||` short-circuit.** The old Wolin compiled them to bitwise
  `and`/`or` with both operands always evaluated.
- **`x .= v` clears bits** (`x = x and not v`). The old template *replaced*
  the byte with the complement of the mask; the documented intent is
  implemented, the discrepancy is recorded in the spec.
- **`when` subject form compares the subject against each branch value.**
  The old compiler compared the subject against the *condition expression*
  (an inverted `simpleWhen` flag); v1 implements the documented intent.
- **Prefix `++`/`--` work.** The old Wolin was postfix-only; both forms are
  accepted, and postfix yields the old value in both compilers.
- **Division and modulo exist on all integer widths** (the old Wolin had
  8-bit division and no modulo); they are runtime library calls, so
  noticeably slower than `+`/`*`.
- **`xor` exists.** The old Wolin had no `xor` at all; it is written as the
  infix call `a xor b`.
- **Shift and rotate operators exist.** `shl`, `shr`, `ushr` are infix calls like
  `xor`, and `rol(x[, n])` / `ror(x[, n])` rotate within the operand's width.
  `shr` is arithmetic on `byte`/`word`/`dword` and logical on
  `ubyte`/`uword`/`udword`; `ushr` is always logical. The result is the value's
  type: a shift does not widen, so write a wide shift as `0x0100 shl 4`, not
  `1 shl 8`.
- **Signed types and explicit conversions.** `byte`, `word`, and `dword` are
  signed, and `toByte()`, `toUbyte()`, `toWord()`, `toUword()`, `toDword()`,
  `toUdword()` are the only way a value changes integer type. `toFloat()`
  converts an integer to `float`; the same integer conversions accept a
  `float` source with truncation and saturation.
