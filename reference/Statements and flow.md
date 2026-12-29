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

- **Exhaustive enum `when`.** A subject-form `when` whose subject has a named
  enum type must cover every enum entry value, or provide `else`. Conditions
  must be compile-time constants for coverage (`Mode.OFF`, numeric literals, or
  constant expressions). Missing coverage is a compile error naming the missing
  entries (`when over enum Mode is missing branches: ON`); non-constant
  conditions without `else` are rejected. `when` expressions still require
  `else`. Named enums remain integer aliases for assignment and arithmetic;
  arithmetic/conversion results lose the enum identity.
- `if` and `when` also work as **expressions**: the value is the last
  expression of the taken branch, or `unit` when the branch does not end in
  an expression. A `when` expression must have an `else` branch; without one
  it may not match and is rejected. When all value-producing branches of an
  `if`/`when` expression are integer literals (or nested literal-backed
  `if`/`when` expressions), it absorbs the expected integer type from its
  binary peer or enclosing target (e.g., `(if (neg) 1 else 0) + wordVal`
  evaluates as `word`); concrete non-literal branch types still never widen
  implicitly.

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
