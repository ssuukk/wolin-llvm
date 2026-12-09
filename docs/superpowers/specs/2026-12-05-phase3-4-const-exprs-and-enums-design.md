# Phase 3.4 — `const val` Constant Expressions & Typed/Expression Enums (Item 17)

Date: 2026-12-05. Status: approved for implementation.

## Intent

Implement [AUDIT.md](../../../AUDIT.md) Item 17 so compile-time constants and enums support derived hardware addresses, combined bitmasks, and wider integer types on the 6502:

1. **Scalar `const val` constant expressions:** Allow scalar `const val` declarations (file-scope and local) to be initialised with any compile-time constant expression foldable by `ConstFolder.fold` (after checking constant-only dependencies), including arithmetic, bitwise, shift, rotate, `.lo`/`.hi`, `uword(hi, lo)`/`udword(hi, lo)`, conversions, comparisons, boolean logic, `const val` array indexing, anonymous/named enum entries, and earlier `const val`s (including across files in any order).
2. **Typed enums and constant-expression enum entries:** Allow optional integer underlying types (`enum VicReg : uword { ... }`, `enum : uword { ... }`, supporting `ubyte`, `byte`, `uword`, `word`, `udword`, `dword`; defaulting to `ubyte`) and constant expressions in `enum` entry initialisers (`BORDER = VIC_BASE + 0x20`, `BOTH = SPRITE0 | SPRITE1`, `SpriteMask.SPRITE0 | SpriteMask.SPRITE1`), with autonumbering continuing from the folded entry value.

---

## Design

### 1. Grammar (`KotlinParser.g4`)

Extend `enumDeclaration` with an optional underlying type `: type`:

```antlr
enumDeclaration
    : ENUM NL* simpleIdentifier? (NL* COLON NL* type)? NL* enumValueBody
    ;
```

Both `enum VicReg : uword { ... }` and `enum : uword { ... }` parse cleanly without ambiguity.

### 2. AST & Scope (`Ast.kt`, `Scope.kt`)

* **`Ast.EnumDecl`:**
  * Add `val type: WolinType = Types.ubyte`.
* **`Ast.EnumEntry`:**
  * Add `val init: Expr? = null` (raw initialiser expression, or `null` for autonumbered entries).
  * Change `var value: Long = 0` (from `val value: Int`) so `ubyte`, `byte`, `uword`, `word`, `udword`, and `dword` values all fit without overflow.
* **`Ast.GlobalDecl`:**
  * Change `var enumValue: Long? = null` (from `val enumValue: Int? = null`).
  * Add `val enumDecl: EnumDecl? = null` and `val enumEntry: EnumEntry? = null` for anonymous enum entries so `TypeChecker` can resolve an anonymous enum's entries in order with autonumbering while preserving each entry's `GlobalDecl` position in `Program.globals` / `FileScope.globals`.
* **`Ast.MemberAccess`:**
  * Change `var enumValue: Long? = null` (from `var enumValue: Int? = null`).
* **`Symbol.DataSymbol` (`Scope.kt`):**
  * Change `val enumValue: Long? = null` (from `val enumValue: Int? = null`).

### 3. Builder (`AstBuilder.kt`)

* **`buildEnum`:**
  * Parse optional `ctx.type()` with `buildType(it)`:
    * Reject fixed addresses (`info.location != null`): `"An enum cannot have a fixed address"`.
    * Reject non-integer or nullable types (`!info.type.isInteger || info.type.nullable`): `"Enum underlying type must be an integer type, not ${info.type}"`.
    * Default to `Types.ubyte` when omitted.
  * Store `init = entry.expression()?.let { buildExpression(it) }` on each `EnumEntry(name, init = init, value = 0L, line = entry.start.line)` without folding in the builder.
  * Keep duplicate entry name checks (`"Duplicate enum entry $name"`).
  * For anonymous enums, attach `enumDecl` and `enumEntry` to each generated `GlobalDecl` (`type = built.type`, `declaredType = built.type`, `isVal = true`, `init = entry.init`, `enumValue = null`).
* **Scalar `const val` (`buildGlobal` / `buildLocal`):**
  * Keep early checks that do not depend on type resolution or expression folding:
    * `!isVal` -> `"A const declaration must be a val"`
    * `location != null` -> `"A const declaration cannot have a fixed address"`
    * For `LocalDecl` with `declaredType?.kind == TypeKind.ARRAY` -> `"A const declaration must have a scalar type"`
  * Defer constant expression type-checking, constant-dependency checking, and `ConstFolder.fold` to `TypeChecker` (so references to other `const val`s, enums, `const val` arrays, and imported constants across files work in any file order).

### 4. Semantic Checking & Folding (`TypeChecker.kt`)

#### 4.1 Constant-Only Dependency Checking

Add `isConstantExpr(expr: Expr): Boolean` (run after `checkExpr` has filled `resolved` and `enumValue`):
* Literals (`IntLit`, `RealLit`, `BoolLit`, `CharLit`): `true`.
* `VarRef`: `true` iff `resolved[expr]` is `Symbol.DataSymbol` with `sym.isConst || sym.enumValue != null` (rejects `var`, runtime `val`, parameters, and functions).
* `MemberAccess`: `true` iff `expr.enumValue != null`, or `expr.owner == null && (expr.name == "lo" || expr.name == "hi") && isConstantExpr(expr.receiver)`.
* `UnaryOp`: `true` iff `expr.op in setOf("+", "-", "!", "~") && isConstantExpr(expr.operand)`.
* `BinaryOp`: `true` iff `isConstantExpr(expr.left) && isConstantExpr(expr.right)` (always checks both branches, even for `&&`/`||`, preventing `false && runtimeVar`).
* `Convert`: `true` iff `isConstantExpr(expr.value)`.
* `RotateExpr`: `true` iff `isConstantExpr(expr.value) && (expr.count == null || isConstantExpr(expr.count))`.
* `JoinWordsExpr`: `true` iff `isConstantExpr(expr.hi) && isConstantExpr(expr.lo)`.
* `ArrayAccess`: `true` iff `isConstantExpr(expr.array) && isConstantExpr(expr.index)` (so `constArr[i]` requires both `constArr` and `i` to be constant).
* Anything else (`Call`, `Assign`, `IfExpr`, `WhenExpr`, `StringLit`, `AddrOf`, etc.): `false`.

Add `constMapForExpr(expr: Expr): Map<String, ConstValue>` that builds a constant-only map from `varRefs(expr)` via `resolved` (plus `varRefs` supporting `MemberAccess`). Because it reads `resolved[ref]`, lexical shadowing in local scopes and cross-file imports work automatically and runtime globals can never leak into `ConstFolder.fold`.

#### 4.2 Contextual Literal Typing for Two-Literal Binary Expressions

In `checkBinary`, when `!isShift && isContextualIntLiteral(left) && isContextualIntLiteral(right)`:
* Check `left` and `right` with `null`; if their kinds differ and one literal fits the other's type (`fits`, or `bitwise && fitsWidth`), re-type the narrower literal to match the wider literal's type.
* This allows `0xd000 + 0x20` (`uword`) and `-1 == 0` (`byte`) while preserving strict `"a shift does not widen"` (`var r: uword = 1 shl 8` stays rejected) and `"var r: uword = 1 + 2"` strictness.

#### 4.3 Multi-File Order-Independent Pre-Pass (`prepareConstantsAndEnums`)

Run `prepareConstantsAndEnums(scopes, program)` in `TypeChecker.check` after `prepareTraitsAndImpls` and before `checkFile`:
* Resolves every `EnumDecl` (named and anonymous) and every `const val` `GlobalDecl` (scalar and array) on demand with cycle detection (`visitingGlobals`, `visitingEnums`) and memoization (`resolvedConstGlobals`, `resolvedEnums`):
  * **Named enums (`ensureNamedEnumResolved`):**
    * Evaluates entries in declaration order in a child `enumEntryScope` so earlier entries of the same enum are visible both bare (`BOTH = SPRITE0 | SPRITE1`) and qualified (`SpriteMask.SPRITE0`).
    * Checks forward/self entry references (`"Enum entry Name.ENTRY is not yet defined"`) and cross-enum/const cycles (`"Circular constant dependency involving ..."`).
    * Validates contextual integer literal range (`"Enum value out of range"`), expression type equality against `decl.type` (`"Enum value must have type ${decl.type}, not $initType"`), `isConstantExpr`, `ConstFolder.fold`, and `fits(value, decl.type)`.
    * Updates `entry.value` and advances `next = value + 1` (checking `fits(next, decl.type)` for autonumbered entries).
  * **Anonymous enums (`ensureAnonymousEnumResolved`):**
    * Resolves each entry's `GlobalDecl` in order, checking `laterNames` (`"initialiser references a global that is not yet initialised"`), folding with `ConstFolder`, setting `entry.value`, `global.enumValue = value`, `global.init = IntLit(value, decl.type)`, and `global.constValue = ConstValue.IntValue(value, decl.type)`.
  * **`const val` globals (`ensureConstGlobalResolved`):**
    * Checks `laterNames` against `fileScope.globals.drop(index + 1)`.
    * For `const val` arrays: runs array validation and CTFE (`ConstEvaluator.evaluateArray` or `ConstFolder.fold`) using constant-only dependencies.
    * For scalar `const val`: resolves `declaredType`, enforces `isScalarConstType` (`"A const declaration must have a scalar type"`), rejects `float` with integer/char literal (`"A const declaration's type must match its value"`), checks `init` type, enforces `isConstantExpr` and folds via `ConstFolder.fold` into `global.type` and `global.constValue` (`"A const declaration must be initialised with a constant expression"`).
* On-demand lookup hooks in `lookup` (for same-file, same-package, wildcard and explicit imports) and `checkMemberAccess` (for `Enum.ENTRY`) trigger resolution of any referenced `const val` or `enum` before reading its `type` / `constValue` / `enumValue`.
* In `checkFile`:
  * Globals in `resolvedConstGlobals` skip re-checking and immediately register into `scope` and `constSoFar`.
  * Imports (`pkg.*` and `pkg.NAME`) also populate `constSoFar` for anonymous enum entries (`global.enumValue != null`) so globals initialised from imported anonymous enum entries fold statically.

#### 4.4 Local `const val` (`checkStmt`)

In `TypeChecker.checkStmt(stmt: LocalDecl)` when `stmt.isConst`:
* Validate `isVal`, `location == null`, resolved `isScalarConstType`, non-null `init`, type match, `isConstantExpr(init)`, and `ConstFolder.fold(init, constMapForExpr(init), emptyMap())`.
* Store `stmt.type` and `stmt.constValue`, and declare in `scope` with `constValue` and `isConst = true`.

### 5. IR Emission (`ExprEmitter.kt`)

* In `ExprEmitter.emitVarRef` (anonymous enum entry) and `ExprEmitter.emitMemberAccess` (named enum entry):
  * Emit `IrValue(ConstValue.IntValue(value, e.type).spelling, TypeMapper.ir(e.type))` instead of hardcoding `IrType.I8`, so `ubyte`, `byte`, `uword`, `word`, `udword`, and `dword` enum entries inline with the exact LLVM width and signedness.

---

## Documentation & Audit Cleanup

* Remove Item 17 from [AUDIT.md](../../../AUDIT.md).
* Document scalar `const val` constant expressions, typed enums (`enum Name : uword`, `enum : uword`), constant-expression enum entries (including bare same-enum entry references like `BOTH = SPRITE0 | SPRITE1`), and updated diagnostics in [REFERENCE.md](../../../reference/REFERENCE.md).
