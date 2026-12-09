# `const val` as a compile-time constant, and property modifiers

Date: 2026-11-28. Status: implemented.

## Intent

The TODO item says:

> **Property modifiers are silently accepted too.** `const val`,
> `lateinit var`, `open val` and friends parse and are ignored
> (`buildGlobal`/`buildLocal` read no modifiers).
> Note: let's make `const val` compile time constant - i.e. value doesn't live
> in memory or on stack, but is simply symbolic alias some literal.

Two things, then:

1. `const val` becomes a **real** feature: a compile-time constant whose
   value lives in no memory and on no stack — a symbolic alias for a
   literal.
2. Every **other** property modifier becomes a **rejection**, so nothing is
   silently ignored any more.

## Approaches

- **A — reject `const val` too.** Uniform: every property modifier is
  `Unsupported construct`. Simple, but throws away the one modifier the
  TODO explicitly asks for, and `const` is the modifier a 6502 program most
  wants: a constant must not cost a byte of RAM.
- **B (chosen) — `const val` is a compile-time constant; the rest are
  rejected.** `const val X: ubyte = 5` has no storage; every use is the
  literal `5`. The other property modifiers (`lateinit`, `open`, `final`,
  `override`, `abstract`, `private`, `public`, `internal`, `protected`,
  `sealed`, `data`, `inner`, `in`/`out`, `vararg`, `reified`) and
  annotations on a property are rejected by name, the way the function
  modifiers already are.
- **C — accept and ignore the modifiers that are semantically harmless**
  (`private`, `public`, `final`). Rejected: silently ignoring a modifier is
  exactly the bug the TODO names.

## Goals

- `const val` at file scope and in a function body.
- The value lives in no memory and on no stack: no global slot, no local
  `alloca`, no init-function store. Every use site is the literal itself.
- The declared type is the type of the value; an undeclared type is
  inferred from the literal, exactly like an ordinary declaration.
- The value is usable wherever a name is: as a global initialiser, as a
  local initialiser, in an expression, as a call argument.
- A `const` cannot be assigned to, incremented or decremented.
- Every other property modifier is rejected by name.

## Non-goals

- **No `const` on a `var`.** Kotlin rejects it too: `const var` is an
  error.
- **No `const` with a fixed address** (`const val x: ubyte^0xd020 = 5`): a
  fixed address *is* storage, and a constant has none.
- **No `const` of a non-scalar type**: a `string` is a pointer to a byte
  array, an array and a struct are storage, a trait value is a cell with a
  vtable pointer. None of them has a literal value.
- **No `const` whose initialiser is not a literal.** The TODO says the
  value "is simply symbolic alias some literal", so the initialiser must be
  a literal: an integer, a character, a boolean, a real, or a negated
  integer or real. `const val B = A + 1` is **not** supported — see
  "Constant expressions" below.
- **No `const` in a struct field.** A struct field is storage.
- **No `const` of a function address.** A function's address only exists
  after the link, so it is not a compile-time constant.
- **The function side is untouched.** An annotation on a *function* is
  still silently ignored today; that is the same bug in the same list, but
  the TODO names `buildGlobal`/`buildLocal`, so the fix stays there. It is
  listed as a known gap below.

## Syntax

```kotlin
const val MAX: ubyte = 5        // file scope: a compile-time constant
const val LIMIT = 10            // the type is inferred: ubyte
const val MASK: uword = 0xFF00  // any integer type
const val PI: float = 3.14
const val ON: bool = true

fun f() {
    const val LOCAL: ubyte = 7  // a local constant: no stack slot
    var x: ubyte = LOCAL        // inlined: 7
}
```

The grammar already parses `const val` (`propertyModifier: CONST`), so
**no grammar change is needed**. The modifier list of a property
declaration is read by the AST builder for the first time.

## Semantics

### What a `const` is

A `const` declaration names a value that is fixed at compile time. The
name is an **alias**: the declaration has no storage, and every use of the
name is the literal value.

```kotlin
const val A: ubyte = 5
var x: ubyte = A                // x is 5; A is not a memory read
```

This is the model the anonymous enum entries already use: they are
`GlobalDecl`s with an `enumValue` that the emitter inlines and that the
module and init emitters skip. The `const` mechanism is that mechanism
generalised from "an `i8` enum entry" to "a typed constant of any scalar
type".

### Where the value is computed

The **builder** computes the value, and the checker validates it.

The builder is the right place because a constant's value is fixed by the
source text alone: the declared type and the literal are both syntactic.
Computing it there also removes every ordering question — the builder runs
per file, before any file is checked, so a constant of one file is
available to another file regardless of the order the files are given in.

The checker still does its normal job: it type-checks the initialiser
against the declared type, range-checks it, and folds it. The two agree,
because both apply the same rules — which is why the rules live in one
place, shared by both.

**Shared rules.** `smallestType` (the smallest type that holds an integer)
and `fits` (whether a value fits a type) move from `TypeChecker` to
`Types.kt` as internal functions, so the builder and the checker use the
same definitions. The builder needs them because it computes the value's
type; the checker needs them because it checks the value.

### Constant expressions

`const val B = A + 1` is **not** supported. Supporting it means folding
arbitrary expressions at build time, which needs the checker's contextual
typing rules (a literal takes its type from its operand) and the scope
(the names of the constants in scope). The builder has neither.

The cost of the restriction is real but small: the common uses of a
constant — a limit, a mask, a table size — are literals. The alternative,
folding in the checker, has the file-ordering problem the TODO's other
feature does not need: a constant declared in a file that is checked later
would have no value when an earlier file refers to it.

**Rejected** with `A const declaration must be initialised with a literal`.

### Type rules

- The declared type must be a **const type**: `ubyte`, `byte`, `uword`,
  `word`, `bool` or `float`. Anything else is
  `A const declaration must have a scalar type`.
- Without a declared type the type is inferred from the literal: an
  integer literal takes the smallest type that holds it (`ubyte`, `uword`,
  `byte`, `word`), a character literal is `ubyte`, a real literal is
  `float`, a boolean literal is `bool`.
- The literal's kind must match the type: an integer or character literal
  needs an integer type, a real literal needs `float`, a boolean literal
  needs `bool`. A mismatch is
  `A const declaration's type must match its value`.
- The value must fit the type: `const val X: ubyte = 300` is
  `Value out of range`, the same message an ordinary declaration gives.

The type-kind rule is not redundant. The checker types an integer literal
against a `float` target as a `float` (the literal takes the expected
type), so `var x: float = 5` type-checks — and then emits
`store float 5`, which the LLVM backend rejects. That is a pre-existing
bug in ordinary declarations; the constant's rule rejects the program
before it reaches the backend.

### Assignment and increment

A `const` is a `val` in every way that matters: it cannot be assigned to.
The error is the existing one, `Cannot assign to val X`.

`X++` and `X--` are not assignments in the checker — the `++` operator is
checked as an operator — so a constant needs its own check:
`Cannot increment a constant X` / `Cannot decrement a constant X`. (A
`val` has the same gap today: `val x: ubyte = 1; x++` compiles. That is a
pre-existing bug, out of scope here; a constant must not inherit it,
because a constant that can be incremented is not a constant.)

### Visibility

A `const` is a global declaration, so it follows the global visibility
rules: the declaring file, the same-package files, and the imported ones
(`import pkg.NAME`, `import pkg.*`).

A **local** `const` is visible in the enclosing block, like any local.

### Emission

- **No storage.** A `const` global gets no `@"prefix.name" = global ...`
  line, no entry in the foreign-globals `declare` list, no store in the
  init function, and no entry in the function's variable scope. A `const`
  local gets no `alloca` and no store.
- **Inlining.** A use of a `const` is the literal, spelled in the IR at
  the use site: `store i8 5, ptr %v0`.
- The value is spelled through the existing `ConstValue.spelling`, so the
  width and the signedness follow the declared type: a `byte` constant
  `-1` spells `-1`, a `ubyte` constant `255` spells `255`.

The inlining happens in `ExprEmitter.emitVarRef`, next to the existing
enum-entry inline.

## Implementation shape

- **AST** (`ast/Ast.kt`):
  - `GlobalDecl.isConst: Boolean = false` — the declaration is a constant.
  - `LocalDecl.isConst: Boolean = false`.
  - `LocalDecl.constValue: ConstValue? = null` (`GlobalDecl.constValue`
    already exists).
- **Scope** (`sema/Scope.kt`): `Symbol.DataSymbol` gains
  `constValue: ConstValue? = null` — the compile-time value of a `const`
  declaration, or null for an ordinary variable. This mirrors the
  existing `enumValue: Int?` field, which carries the value of an
  anonymous enum entry the same way.
- **Types** (`sema/Types.kt`): `smallestType` and `fits` move here from
  `TypeChecker`, as internal functions.
- **Builder** (`sema/AstBuilder.kt`):
  - `buildGlobal` / `buildLocal` read the modifier list: `const` sets
    `isConst`; any other modifier is
    `unsupported("property modifier '$kw'")`; an annotation is
    `unsupported("annotation")`.
  - A `const` is checked: it must be a `val`, must not have a fixed
    address, must have a const type, must have a literal initialiser, and
    the literal must match the type and fit it. The value and the type
    are computed and stored on the declaration.
- **Checker** (`sema/TypeChecker.kt`):
  - `checkGlobal` / `checkStmt` treat a constant like any other
    declaration; the type and the value are recomputed and agree with the
    builder's.
  - `checkVarRef`: a constant's symbol types the expression with the
    constant's type.
  - `checkAssign`: a constant is a `val` — `Cannot assign to val X`.
  - `checkUnary` (`++`/`--`): `Cannot increment a constant X`.
- **ImportResolver**: an imported `const` global resolves to a symbol
  carrying its value.
- **Emitter**:
  - `ExprEmitter.emitVarRef`: a symbol with a constant value inlines it.
  - `ExprEmitter.emitIncDec` / `emitAssign`: a constant never reaches
    them — the checker rejects it.
  - `ModuleEmitter.emitGlobals` / `emitForeignGlobals`: skip a `const`
    global.
  - `GlobalInitEmitter.emitFile`: skip a `const` global.
  - `GlobalInitEmitter.referencesAnotherEntity`: a reference to a constant
    is a literal, not another entity — so a global initialised from a
    constant is static data.
  - `StmtEmitter.startFunction` / `emitLocalDecl`: a constant gets no
    slot and no store.
- **Docs**: `../../../reference/REFERENCE.md` (the `const val` rules and the new
  diagnostics), `README.md`, `TODO.md`.

## How the value reaches the emitter

The emitter's `resolved` map binds each `VarRef` to its `Symbol`. A
symbol with a `constValue` carries the folded value, so the emitter needs
nothing else.

Because the builder computes the value, the value is available for **every**
file, in **any** order — the checker's `constSoFar` map (the constants of
the globals checked so far) picks up a same-package constant of a later
file from the declaration the builder already filled in. So a global
initialised from another file's constant is static data, and a constant
used across packages in a statement is inlined.

A global initialiser that names a constant of **another package** still
fails, exactly as it does for an ordinary global today: the checker's
`constSoFar` map holds the same-package constants only. This is the
existing rule for globals, unchanged.

## Diagnostics (new; added to REFERENCE.md)

| Message | Cause |
|---|---|
| `A const declaration must be a val` | `const var x = 1` |
| `A const declaration cannot have a fixed address` | `const val x: ubyte^0xd020 = 5` |
| `A const declaration must have a scalar type` | `const val x: string = "hi"` |
| `A const declaration must be initialised with a literal` | `const val x: ubyte = 1 + 1`, `= someVar` |
| `A const declaration's type must match its value` | `const val x: float = 5`, `const val x: ubyte = true` |
| `Cannot increment a constant X` | `X++` on a constant |
| `Cannot decrement a constant X` | `X--` on a constant |
| `Unsupported construct: property modifier '<kw>'` | `lateinit`, `open`, `final`, `override`, `abstract`, `private`, `public`, `internal`, `protected`, `sealed`, `data`, `inner`, `in`, `out`, `vararg`, `reified` |
| `Unsupported construct: annotation` | an annotation on a property |

`Value out of range` and `Cannot assign to val X` are existing messages.

## Known gaps this change does not close

- An annotation on a **function** is still ignored (`@Deprecated fun f()`
  compiles). The TODO names the property side only.
- ~~`val x: ubyte = 1; x++` still compiles: the `++` operator does not
  consult `isVal`.~~ Closed: the `++`/`--` check now rejects a `val`, a
  parameter (which is a `val`), and a field of a `val` struct. A `const`
  keeps its own, narrower message.
- `var x: float = 5` still type-checks and then fails in the LLVM
  backend. A `const` of that shape is rejected before it gets there.

## Review focus

1. A `const` must have **no storage**: no global slot, no local `alloca`,
   no init store. → IR test asserting the IR holds the literal and not
   the name.
2. A `const` used across **two files** must inline, not leave an
   undefined global. → two-module VICE test.
3. A `const` with a **non-literal** initialiser must be rejected with the
   literal message.
4. A `const` of the **wrong type** (`ubyte = 300`) must be
   `Value out of range`, the same as an ordinary declaration.
5. `const var` must be rejected.
6. Every rejected property modifier must be **named** in the message, and
   the catalogue must be pinned by `UnsupportedTest`.
