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
