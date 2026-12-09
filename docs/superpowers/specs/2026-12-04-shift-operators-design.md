# Shift Operators — Design

**Status:** proposed, not approved.
**Date:** 2026-12-04
**Scope:** `TODO.md` "Language gaps found in hi-res work" item — shift operators
`shl`, `shr`, `ushr`.

---

## 1. Intent

The hi-res bitmap code writes powers of two as `* 8` and `/ 8` and keeps
mask tables for bit positions. Both spellings are worse than a shift:

- `* 8` and `/ 8` read as arithmetic, not as bit addressing, so the intent of
  `address shr 3` is lost in `address / 8`.
- The compiler already folds a constant multiplication or division into a
  shift internally, so `* 8` costs the same machine time — the source is
  paying readability for nothing.
- A shift count that is a *variable* (`x shr 3` where the count comes from a
  loop) is the case that has no arithmetic spelling at all: `/ 8` on a signed
  `word` is a signed division, which rounds toward zero and is not a shift.

This item adds the three shift operators Wolin's TODO names: `shl`, `shr` and
`ushr`. It changes no other rule of the language.

## 2. Goals

- `a shl b`, `a shr b` and `a ushr b` compile and run on the 6502.
- `shl` shifts left, filling with zeroes.
- `shr` is **arithmetic** on signed types (`byte`, `word`) and logical on
  unsigned types (`ubyte`, `uword`), matching Kotlin's `shr`.
- `ushr` is always **logical**: zeroes fill from the left.
- A shift by a constant count folds at compile time, so a global initialiser
  `var X: uword = 0x0100 shl 4` is a constant, not an initialiser function.
- The shift operators compose with the existing "no promotion" rule: both
  operands have the same type, and a literal operand takes its type from the
  other operand.

## 3. Non-goals

- **No shift-assignment operators.** `<<=` and `>>=` are not part of this
  item. The language already has `:=`, `.=`, `&=` and `|=` for bit
  manipulation; a shift-assign would need its own width rules, and nothing in
  the hi-res code needs it today.
- **No change to `*` and `/`.** `* 8` keeps working and keeps its meaning.
- **No change to the arithmetic or comparison rules.** A shift is not
  arithmetic: it does not promote, and it is not a numeric operator whose
  result type is the left operand's type.
- **No `ushr` on floats.** A float is not an integer type; the operator is
  rejected on it like every other integer operator.
- **No change to the vtable, traits, structs, or the linking model.**

## 4. The constraint that decides the design

**The grammar already parses `a shl b`.**

The Kotlin grammar's infix-call rule takes any identifier between two
expressions:

```
infixFunctionCall
    : rangeExpression (simpleIdentifier NL* rangeExpression)*
    ;
```

`shl`, `shr` and `ushr` are plain identifiers, so they parse today. The
analyser rejects them at `AstBuilder.buildInfixCall` (`AstBuilder.kt:526`)
with `Unsupported construct: infix function call 'shl'`.

**So this item needs no grammar change.** That is the same route `xor` took
(`docs/superpowers/plans/2026-11-15-xor-signed-byte.md`, Task 1), and it
means the operator set is not extensible by accident: a typo like `a shl1 b`
still parses and is still rejected by the analyser, naming the construct.

### What the backend can do — measured, not assumed

LLVM's `shl`, `ashr` and `lshr` work on `i8` and `i16` under the MOS
backend. The SDK at `~/.local/share/rust-mos/sdk-v23.2.0` was measured
directly, by compiling IR and running it on a 6502 under VICE:

| Source | 6502 code |
|---|---|
| `shl i8 %a, 3` (constant count) | `asl` ×3 — same cost as `mul i8 %a, 8` |
| `shl i8 %a, %b` (variable count) | `jsr __ashlqi3` |
| `ashr i8 %a, %b` | `jsr __ashrqi3` |
| `lshr i8 %a, %b` | `jsr __lshrqi3` |

The runtime helpers `__ashlqi3`, `__ashrqi3` and `__lshrqi3` (and their
16-bit siblings `__ashlhi3`, `__ashrhi3`, `__lshrhi3`) live in
`mos-platform/common/lib/libcrt.a`, so a variable-count shift links.

This settles the performance question that made the TODO hesitate: a shift
is never slower than the arithmetic it replaces, and for a constant count it
is exactly as cheap.

### The two backend facts that decide the design

These were measured on the real 6502, and they are the reason the design
does what it does.

**Fact 1 — the backend does *not* mask the shift count to the value's
width.** The helpers are 64-bit (`__ashlqi3`) or 16-bit (`__ashlhi3`)
routines that shift a wide value and let the caller take the low bits.
Measured: `shl i8 1, 8` with an opaque count of 8 produced **0**, not 1.
The count is *not* reduced modulo 8 by the hardware.

**Fact 2 — an out-of-range count is poison, and the optimiser deletes the
store.** LLVM's `shl` is undefined when the count is at least the value's
width. Measured: `shl i8 1, 8` with a *constant* count of 8 made the
optimiser remove the store entirely — the byte was left at its previous
value. This is not a wrong answer; it is a **missing answer**, and it is
silent.

Fact 2 is the dangerous one. A shift by a count at or beyond the width does
not compute a wrong value that a test would catch — it computes *nothing*,
and the program carries on with stale data. The compiler must therefore
reject such a count rather than let it through.

The two facts together mean the compiler must **mask the count itself**, to
the value's width, and must **reject a constant count that is out of
range** before the optimiser ever sees it.

## 5. Semantics

### 5.1 The three operators

| Operator | Meaning | `byte`/`word` | `ubyte`/`uword` |
|---|---|---|---|
| `shl` | shift left, zero-fill | zero-fill | zero-fill |
| `shr` | shift right, **arithmetic** | sign-fill (`ashr`) | zero-fill (`lshr`) |
| `ushr` | shift right, **logical** | zero-fill (`lshr`) | zero-fill (`lshr`) |

`shr` on an unsigned type is the same as `ushr` on an unsigned type. The
distinction only exists for `byte` and `word`.

This is Kotlin's `shr` plus an explicit `ushr` for the logical form. The
alternative — making `shr` always logical — was considered and rejected: it
would make `shr` and `ushr` identical on every type, so one of the two names
the TODO asks for would carry no meaning, and the arithmetic form (the one
Kotlin programmers expect from `shr`) would have no spelling at all.

### 5.2 The result type is the value's type

`a shl b` has the type of `a`. A shift never widens and never changes type.

### 5.3 The count's type

The count is the **right** operand: the number of bits to shift.

Both operands must have the same type, like every other binary operator in
Wolin. A literal count takes the value's type contextually:

```kotlin
var w: uword = 0x1234
var x: uword = w shl 4      // 0x2340
```

`w shl 4` is a `uword` operation, and `4` is a `uword` literal.

A count of a *different* integer type is an error, consistent with the
language's no-promotion rule:

```kotlin
var w: uword = 1
var n: ubyte = 4
var x: uword = w shl n      // error: Attempt reassign uword ubyte
```

The user writes `n.toUword()`.

**A count is not a bit mask.** The bitwise operators let a literal mask use
the operand's full width even when it does not fit the signed range — `b &
0xFF` on a `byte` is accepted, because a mask is a bit *pattern*. A count is
not a pattern: it is a number of bits, and it must be a number the type can
hold. So the count is typed **normally**, without the mask allowance:

```kotlin
var b: byte = 1
var x: byte = b shl 0xFF    // error: Value out of range
```

This is the one place where the shift arm deliberately differs from the
bitwise arm's literal handling.

### 5.4 Both operands literals

The language's contextual-literal rule fires when *one* side is a literal
and the other is not: the literal takes the other side's type. When **both**
sides are literals, each is typed independently by `Types.smallestType` —
which is why `0x0100 xor 4` is an error today (`Attempt reassign uword
ubyte`): `0x0100` is a `uword` and `4` is a `ubyte`.

A shift needs a rule for that case, because the count and the value are not
interchangeable: the count must fit the value's width.

**The count takes the value's type, whichever side the literals are on.**
So in `0x0100 shl 4`, the value `0x0100` is a `uword` and the count `4`
becomes a `uword` too, and the shift is a `uword` shift with a count of 4.

```kotlin
var x: uword = 0x0100 shl 4     // 0x1000 — the count took the uword
```

This is the existing one-literal rule with the roles fixed: the *count* is
the side that takes the other's type, because the count is the operand
constrained by the value's width.

It also makes the count check unambiguous: the count always has the value's
type, so "the width" is always the value's width.

### 5.5 A count at or beyond the width

An 8-bit value shifted by 8 or more has no meaningful result, and LLVM
treats it as undefined behaviour — measured in §4, the optimiser *deletes*
the store. The compiler must decide.

**A constant count at or beyond the width is a compile error.** `b shl 8` on
a `ubyte` is a bug, and it must not compile:

```kotlin
var b: ubyte = 1
var x: ubyte = b shl 8      // error: Shift count 8 is not less than the width 8
```

This check happens in the checker, before any IR is emitted, so the
optimiser never sees a poison-producing shift.

**A shift does not widen.** The result type of a shift is the **left**
operand's type, exactly as for every other binary operator. A shift that
widened would break the language's central invariant, and it would do so
for the one input the programmer most likely got wrong.

So `1 shl 8` is a `ubyte` shift — the value `1` is a `ubyte` and the count
`8` takes the `ubyte` from it — and a count of 8 is not less than the
width 8. **It is rejected.**

The user writes the width into the value:

```kotlin
var x: uword = 0x0100 shl 4     // 0x1000
```

`0x0100` is a `uword` (256 does not fit a `ubyte`), so the shift is a
`uword` shift, and the count 4 is fine against the width 16.

**A negative count is rejected.** The count is a number of bits; a negative
one is not a count. (The language already rejects a negative literal in the
mask position on an unsigned type: `b & -1` on a `ubyte` is `Value out of
range`. The count follows the same rule, without the mask allowance.)

### 5.6 A count the compiler knows but cannot see as a literal

A `const` is a compile-time constant, and its value is known to the
checker:

```kotlin
const val N: ubyte = 8
var b: ubyte = 1
var x: ubyte = b shl N      // error: Shift count 8 is not less than the width 8
```

The count is range-checked here too. The checker reads the constant's value
the same way it reads any other reference: a global `const` is in
`constSoFar`, and a local `const` is declared in the scope with its
`constValue`, so `lookup(name)` finds it.

If the constant's value is *not* known — an imported constant from another
package whose value the checker has, or any value the checker cannot read —
the count is not checked and is masked at runtime (§5.7). That is the same
fallback as for a variable count.

### 5.7 A variable count

A variable count cannot be checked at compile time, and the language has no
runtime trap. The count is therefore **masked to the width's bits** at
runtime: the count is taken modulo the width (8 or 16), exactly as Java and
Kotlin do.

```kotlin
var b: ubyte = 1
var n: ubyte = 8
var x: ubyte = b shl n      // count 8 → 8 mod 8 = 0 → x is 1
```

**The compiler emits this mask.** It cannot be left to the backend, because
§4 Fact 1 measured that the backend does not do it: an unmasked
`shl i8 1, 8` produced 0, not 1. The mask is an `and` with the width
minus one, and it is applied to the count before the shift instruction.

The mask costs one `and` on the count, and the optimiser folds it away when
the count is a constant: measured, `shl i8 5, (3 & 7)` compiled to a plain
`ldx #40`, with no mask instruction at all.

### 5.8 What a shift does not do

- It does not promote. `ubyte shl ubyte` is a `ubyte`.
- It does not wrap differently from arithmetic: the result is the value's
  low bits, as the shift instruction produces them.
- It is not defined for `float`, `bool`, `string`, arrays, structs or traits.
  A shift on a non-integer is the same error every other integer operator
  gives.

## 6. Approaches considered

### Approach A — infix call, like `xor` (chosen)

`a shl b` is an infix function call: the grammar's `infixFunctionCall` rule
already accepts it, and the analyser special-cases the three names.

- **Pro:** no grammar change; the same shape `xor` already uses, so the
  checker, the emitter and the const folder each get one more case in a
  switch they already have; the operator sits at the infix level in
  precedence, above the comparison level and below `|`.
- **Con:** the three names are ordinary identifiers, so `a shl b` would
  parse as a call to a *function* named `shl` if the analyser did not
  special-case them — but the analyser does, and `xor` already established
  this precedent.

### Approach B — real operator tokens in the grammar

Add `SHL`, `SHR`, `USHR` tokens and new grammar rules at the multiplicative
level.

- **Pro:** the operators become real syntax; a typo like `a shlx b` is a
  parse error rather than a rejected construct.
- **Con:** the grammar is the *full Kotlin grammar*, reused unchanged as a
  project rule ("Do not modify ANTLR grammar files" in the xor plan). A
  Kotlin-shaped dialect change means editing the shared grammar, and the
  grammar's own token list would have to grow three tokens that Kotlin does
  not have. The `xor` precedent shows the infix route works and does not
  need the grammar touched.
- **Con:** a real operator token would bind at a fixed precedence level.
  Infix calls bind at the infix level — below `|` and above the comparison
  level — which is where a shift reads naturally.

**Rejected in favour of A.**

### Approach C — a prefix function, `shl(a, b)`

- **Pro:** no grammar change either, and no operator-precedence question.
- **Con:** it is not the shape the TODO asks for and not the shape Kotlin
  has. `x shl 3` reads better than `shl(x, 3)` in the bitmap code, and the
  TODO names the operators as infix.

**Rejected in favour of A.**

## 7. The parts of the how

### 7.1 The analyser accepts three more infix names

`AstBuilder.buildInfixCall` (`AstBuilder.kt:526`) currently rejects every
infix name except `xor`:

```kotlin
val other = ops.firstOrNull { it != "xor" }
if (other != null) unsupported("infix function call '$other'")
```

It becomes a set of the four accepted names:

```kotlin
private val infixOperators = setOf("xor", "shl", "shr", "ushr")

val other = ops.firstOrNull { it !in infixOperators }
if (other != null) unsupported("infix function call '$other'")
```

Nothing else in the builder changes: the chain helper already folds a
left-associative chain of infix calls into nested `BinaryOp`s.

### 7.2 The checker types the shift

`TypeChecker.checkBinary` (`TypeChecker.kt:1702`) gains a `"shl", "shr",
"ushr"` arm next to the `"&", "|", "xor"` one. It differs from the bitwise
arm in two ways:

1. **The count's literal is typed as a count, not as a mask**, and the count
   takes the value's type when both sides are literals (§5.3, §5.4).
2. **The count's range is checked**, when it is a constant.
3. **The result type is the left operand's type** — which the bitwise arm
   already does, so that part is shared.

**The algorithm**, in order:

1. Check the left operand's type is an integer; the count's type is an
   integer too. A non-integer operand is `Operator <op> is not defined for
   <type>`.
2. Type the two operands. This is the existing literal dispatch in
   `checkBinary` (`TypeChecker.kt:1713-1734`), with **two changes for the
   shift operators**:
   - **The count is not a mask.** The bitwise arm passes `bitwise = true`
     into `checkContextualIntLiteral`, which sets `allowWidth = true` so a
     mask literal may use the operand's full width. The shift arm passes
     `false`, so the count is a plain number that must fit the type
     (§5.3).
   - **When both sides are literals, the count takes the value's type.**
     The `else` arm at `TypeChecker.kt:1730` types each side independently
     by `smallestType`, which is why `0x0100 xor 4` is an error today. The
     shift arm types the *value* first, then types the count against the
     value's type (§5.4). The value keeps `smallestType`, so `1 shl 8` is
     a `ubyte` shift and is rejected by step 5.
3. Check the two operand types are the same. A mismatch is `Attempt reassign
   <left> <right>`, the existing message.
4. The result type is the left operand's type. Nothing widens.
5. Check the count against the result type's width: `count < width`. A count
   that is not less than the width is `Shift count <n> is not less than the
   width <w>`. A negative count is rejected too (§5.5).
6. The operands keep their types; the emitter masks the count (§5.7).

Step 5's check needs the count's value, which the checker can get in three
ways:

- **A literal.** `TypeChecker.maskLiteral` (`TypeChecker.kt:2325`) already
  reads a literal's value through a sign prefix. It is used here for its
  value, not for a width check, so the sign prefix is read as a *negative*
  number — a negative count is rejected.
- **A `const`.** A global `const` is in `constSoFar`, and a local `const`
  is declared in the scope with its `constValue`, so `lookup(name)` finds
  it (§5.6).
- **Neither.** The count is not a compile-time constant, so it is not
  checked and is masked at runtime (§5.7).

### 7.3 The emitter lowers the shift

`ExprEmitter.emitBinary` (`ExprEmitter.kt:452`) gains three arms:

```kotlin
"shl" -> shift("shl", l, r, e.left.type)
"shr" -> shift(if (isUnsigned(e.left.type)) "lshr" else "ashr", l, r, e.left.type)
"ushr" -> shift("lshr", l, r, e.left.type)
```

where `shift` is a small helper next to the existing `bitwise` one. It
masks the count to the value's width before the shift — §4 Fact 1 measured
that the backend does not do this, and §5.7 makes it the language's
semantics:

```kotlin
private fun shift(name: String, l: IrValue, r: IrValue, operandType: WolinType): IrValue {
    val ty = TypeMapper.ir(operandType)
    // The count is masked to the value's width: the 6502 helpers do not do
    // it, and a count at or beyond the width is undefined in LLVM.
    val widthMask = if (ty == IrType.I16) 15 else 7
    val count = b.instr(ty, "and ${ty.llvmName()} ${r.name}, $widthMask")
    return b.instr(ty, "$name ${ty.llvmName()} ${l.name}, ${count.name}")
}
```

The mask is `and` with 7 (8-bit) or 15 (16-bit). When the count is a
constant, the optimiser folds the `and` away — measured, `shl i8 5, (3 & 7)`
compiled to `ldx #40` with no mask instruction — so the constant case costs
nothing extra.

The right operand must be in the *same* IR type as the left. Since the
checker already requires both operands to have the same type, and the type
mapper maps a Wolin integer type to one IR type, the right operand is
already the right width. A literal count takes the value's type in the
checker (`checkContextualIntLiteral`), so it reaches the emitter at the
value's width too, and no extension is needed.

The mask is applied to the count *in the count's own type*, so it is `and
i8 …, 7` for an 8-bit shift and `and i16 …, 15` for a 16-bit one.

### 7.4 The const folder folds a constant shift

`ConstFolder.foldInt` (`ConstFolder.kt:120`) gains three cases. The folded
value is the shifted value in the result type's width:

```kotlin
"shl" -> ls shl rs
"shr" -> ls shr rs          // arithmetic, on the signed view
"ushr" -> (ls and mask) ushr rs
```

The `shr` case needs the *signed* view of the left operand when the type is
signed; `foldInt` already computes `ls` as the signed view for signed types,
so `ls shr rs` is already the arithmetic shift. The `ushr` case needs the
*unsigned* view, which `lw` (the masked value) already is.

The shift count must be masked to the width's bits before the shift, as the
runtime does (§5.7), so `b shl n` with `n = 8` folds to `b shl 0`.

A constant count at or beyond the width is rejected by the checker before
the folder sees it, so the folder does not need to re-check it.

**What the folder does not cover.** A `const` declaration is *not* folded
by `ConstFolder`. `AstBuilder.constInit` (`AstBuilder.kt:89`) folds a
`const` initialiser itself, through `AstBuilder.literalConst`
(`AstBuilder.kt:32`), and that helper accepts **only a plain literal** — an
integer, a character, a real, a boolean. A `const val X: uword = 1 shl 8`
is rejected today with `A const declaration must be initialised with a
literal`, and it stays rejected: extending the `const` mechanism to accept
shift expressions is a separate item, and this design does not touch it.

A **non-const** global is folded by `ConstFolder` (`TypeChecker.kt:911`), so
`var X: uword = 0x0100 shl 4` folds to a constant global, with no init
function. That is the case the design's tests cover.

### 7.5 The diagnostics

Two new messages:

| Message | Cause |
|---|---|
| `Shift count <n> is not less than the width <w>` | a constant count at or beyond the width of the value's type |
| `Operator <op> is not defined for <type>` | a shift on a non-integer type (the existing message) |

Two existing messages do the rest:

| Message | Cause |
|---|---|
| `Attempt reassign <left> <right>` | the value and the count have different types |
| `Value out of range` | a count literal that does not fit the value's type, including a negative one |

The existing `Unsupported construct: infix function call '<name>'` message
still names any other infix name, so the catalogue in `UnsupportedTest` stays
valid.

## 8. Tests

The shift operators get the same five layers the `xor` operator got.

**Type checker** (`sema/TypeCheckerTest.kt`):

- `shl` takes the left operand's type (`ubyte` stays `ubyte`, `uword` stays
  `uword`).
- a literal count takes the value's type: `w shl 4` on a `uword` is a
  `uword`.
- a count of a different integer type is rejected (`Attempt reassign uword
  ubyte`).
- a shift on a `float`, a `bool` and a `string` is rejected.
- `shr` on a `byte` is an arithmetic shift: `(-1).toByte() shr 1` is `-1`.
- `ushr` on a `byte` is a logical shift: `(-1).toByte() ushr 1` is 127.
- a constant count at or beyond the width is rejected — on a `ubyte`, a count
  of 8 is an error.
- a shift does not widen: `1 shl 8` is rejected, because the value `1` is a
  `ubyte` and 8 is not less than the width 8.
- both literals: `0x0100 shl 4` is a `uword` holding 0x1000 — the count
  took the value's type (§5.4).
- a count is not a mask: `b shl 0xFF` on a `byte` is `Value out of range`,
  where `b & 0xFF` on a `byte` is accepted (§5.3).
- a negative count is rejected: `b shl -1` is `Value out of range`.
- a `const` count is range-checked: `const val N: ubyte = 8` with `b shl N`
  is the shift-count error, not a silent shift by 0 (§5.6).

**Unsupported catalogue** (`sema/UnsupportedTest.kt`): an infix name that is
not one of the four stays rejected — `a and b` is still rejected, and so is
a typo like `a shlx b`.

**IR** (`ir/GoldenIrTest.kt`):

- `shl` emits `shl i8`.
- `shr` on a signed type emits `ashr i8`; on an unsigned type it emits
  `lshr i8`.
- `ushr` emits `lshr i8`.
- the count is masked: the IR contains `and i8 …, 7` (or `and i16 …, 15`)
  before the shift.
- a shifted global initialiser folds to a constant, not an initialiser
  function.

**Integration** (`it/ShiftOpsTest.kt`, on the real 6502 under VICE):

- `1 shl 3` is 8.
- `0x80 shl 1` on a `ubyte` is 0 (the value wraps out of the width).
- `0x81 ushr 1` is 0x40.
- `(-1).toByte() shr 1` is `(-1).toByte()` — the sign survives.
- `(-1).toByte() ushr 1` is 127 — the sign does not.
- a 16-bit shift: `0x1234 shl 4` is 0x2340, observed in two bytes.
- a variable count: `b shl n` with `n` running 0..7 shifts by `n`.
- a variable count of 8 on a `ubyte` shifts by 0 (the mask).
- a variable count of 16 on a `uword` shifts by 0 (the mask).
- `shr` on a `uword` is logical: `0x8000 shr 4` is `0x0800`.
- `shr` on a `word` is arithmetic: `(-1).toWord() shr 4` is `(-1).toWord()`.

The last three are the tests that would fail if the compiler left the
masking to the backend — §4 Fact 1 measured that the backend does not mask,
so an unmasked count of 8 on a `ubyte` gives 0, not 1.

**The hi-res code** (`stdlib/c64/hires.wtk`) is then cleaned up to use the
new operators where it currently spells `* 8` and `/ 8`, which is the
motivation for the item and the proof that the operators are usable in the
code that wanted them.

The cleanup is semantics-preserving, but only because the operands are
unsigned. In `hline` (`stdlib/c64/hires.wtk:196-198`) `a` and `b` are
`uword`, and for an unsigned value `a / 8` and `a ushr 3` are equal —
unsigned division by 8 floors, and so does the shift. On a **signed**
`byte` or `word` they differ: `/ 8` truncates toward zero while `shr 3`
floors toward negative infinity. So `x / 8` becomes `x ushr 3` on an
unsigned value and `x shr 3` on a signed one — and the signed case is not a
drop-in replacement.

`first.toUword() * 8` becomes `first.toUword() shl 3`: the multiplication
wraps in the type's width, and so does the shift, so the two agree on the
low 16 bits.

## 9. What's left to the builder

- The four source changes in §7.1–§7.4, in this order: the analyser, the
  checker, the const folder, the emitter.
- The tests in §8.
- The documentation: `../../../reference/REFERENCE.md` (the operators table, the precedence
  list, and the diagnostics table) and `README.md` (the bitwise-expressions
  paragraph).
- `TODO.md`: mark the shift-operator item done.
- The hi-res cleanup in `stdlib/c64/hires.wtk`.

## 10. Risks

| Risk | Mitigation |
|---|---|
| The count's width check is off by one at the boundary. | A count equal to the width is rejected; the boundary is pinned by a type-checker test with a count of 8 on a `ubyte` and a count of 7 accepted. |
| The emitter's right operand is at the wrong width. | The checker requires both operands to have the same type, so the emitter's width is the value's width by construction. Pinned by an IR test for `shl i8` and `shl i16`. |
| The const folder's `shr` uses the wrong signedness. | `shr` on a signed type must sign-fill; pinned by a folding test and by the 6502 integration test on `byte`. |
| The compiler forgets to mask the count, and the backend does not. | Measured (§4 Fact 1): an unmasked count of 8 on a `ubyte` gives 0, not 1. The mask is in the emitter, pinned by an IR test for the `and` and by three integration tests with counts at the width boundary. |
| A constant count at the width boundary reaches the optimiser, and the store is deleted. | Measured (§4 Fact 2): the optimiser removes the store, leaving stale data. The checker rejects the count before any IR is emitted; pinned by a type-checker test and by a negative integration test. |
| The mask changes a constant count's meaning. | A constant count is already in range (the checker rejects it otherwise), so masking it is a no-op. The measured `shl i8 5, (3 & 7)` → `ldx #40` confirms the optimiser folds it away. |
| The count inherits the bitwise arm's mask allowance, so `0xFF` is accepted as a count on a `byte`. | The count is typed as a number, not a mask (§5.3). Pinned by a type-checker test contrasting `b shl 0xFF` (rejected) with `b & 0xFF` (accepted). |
| The count's literal rule diverges from the other operators, so `0x0100 shl 4` works where `0x0100 xor 4` does not. | This is a deliberate, documented difference (§5.4): the count must fit the value's width, so the count takes the value's type. Pinned by a type-checker test for each side of the rule. |
| A `const` count is not range-checked, so `b shl N` with `N = 8` silently shifts by 0. | The checker reads a `const`'s value through `lookup` (§5.6). Pinned by a type-checker test with a `const` count at the width boundary. |
