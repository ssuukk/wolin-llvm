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
- **Functions:** A function literal `{ a, b -> ... }` is a closure with an
  environment and may capture variables from the enclosing scope, for details see [Functions](reference/Functions.md).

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
