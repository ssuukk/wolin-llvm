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

A `string` is a NUL-terminated view and an `ubyte[]` is an unsized byte view;
both are one 2-byte pointer. A `string` implicitly converts to a read-only
`ubyte[]` view with zero cost (`strBytes(s)` produces the same view
explicitly), and non-volatile `ubyte` arrays/slices may also be interpolated
in string templates (`"${buf}"`). Mutable `var ubyte[]` rejects `string` to
protect `.rodata`. There is no implicit `ubyte[]`→`string` conversion.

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
