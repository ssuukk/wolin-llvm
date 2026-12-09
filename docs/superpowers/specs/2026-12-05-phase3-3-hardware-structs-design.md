# Phase 3.3 — Hardware-Map Struct Ergonomics (Item 16)

Date: 2026-12-05. Status: approved for implementation.

## Intent

Implement [AUDIT.md](../../../AUDIT.md) Item 16 so hardware register maps (VIC-II `$D000`, SID `$D400`, CIA `$DC00`/`$DD00`) can be modeled cleanly as typed structs with read-only registers, explicit offsets/padding, and explicit volatility — while ordinary software `struct` `impl` methods stop paying unnecessary `volatile` penalties on every `this` field access:

1. **`val` fields on structs:** Read-only through normal code (no assignment, compound assignment, `++`/`--`, or `out` argument, including through nested struct/array fields and `this`), while zero-init and literal field initialisers still apply at construction.
2. **Explicit field offsets and padding:** `@offset(N)` on struct fields (jumping to byte offset `N` in `0..65535`, rejecting backwards/overlapping offsets) and `pad(N)` inside struct bodies (advancing layout offset by `N` bytes in `1..65535`, including trailing stride padding).
3. **`volatile struct` vs ordinary `struct`:** Allow `volatile struct Name { ... }` for memory-mapped hardware structs; only `volatile struct` (or individual `volatile var` fields) makes `this` field accesses `volatile` inside `impl` methods, so ordinary RAM structs retain normal `-O2` optimization.

---

## Design

### 1. Grammar (`KotlinParser.g4`)

* **`volatile struct`:** Extend `structDeclaration` with optional `modifierList?`:
  ```antlr
  structDeclaration
      : modifierList? STRUCT NL* simpleIdentifier NL* structBody
      ;
  ```
* **`pad(N)` struct member:** Allow `pad(...)` alongside `propertyDeclaration` in `structBody`:
  ```antlr
  structBody
      : LCURL NL* (structMember anysemi*)* NL* RCURL
      ;

  structMember
      : propertyDeclaration
      | structPad
      ;

  structPad
      : Identifier NL* valueArguments
      ;
  ```
  Using `Identifier` (not a new lexer keyword) keeps `pad` usable as a variable, field, or function name everywhere.
* **`@offset(N)`:** Uses existing `annotations` in `modifierList` (`@offset(0x1e) val collision: ubyte`) — no grammar change required.

### 2. AST & Builder (`Ast.kt`, `AstBuilder.kt`)

* Add `sealed interface StructMember : Ast` with `Field(decl: GlobalDecl)` and `Pad(bytes: Int, line: Int? = null)`.
* Add `val isVolatile: Boolean = false` and `val members: List<StructMember> = fields.map { StructMember.Field(it) }` to `Ast.StructDecl`.
* Add `val offset: Int? = null` to `Ast.GlobalDecl`.
* In `AstBuilder.checkPropertyModifiers`:
  * Parse `@offset(N)` (`1` integer literal argument in `0..65535`, no type arguments). Reject invalid forms with `"@offset requires 1 integer argument in 0..65535"`.
  * Reject `offset != null` on file-scope globals and locals (`"@offset can only be used on struct fields"`).
* In `AstBuilder.buildStruct`:
  * Inspect `ctx.modifierList()`: accept `VOLATILE` (`isVolatile = true`), reject annotations (`unsupported("struct annotation")`) and any other modifier (`unsupported("struct modifier '<kw>'")`).
  * Build `structBody().structMember()` in source order into `members`:
    * `propertyDeclaration`: build `GlobalDecl`, reject placement annotations (`@align`, `@section`, `@zeropage`), reject `isConst` (`"Struct field ${field.name} cannot be const"`).
    * `structPad`: verify identifier is `"pad"` (else `unsupported("struct member '<name>'")`), require 1 integer literal argument in `1..65535` (else `SemaException("pad requires 1 positive integer byte count in 1..65535")`).
  * Derive `fields` from `members.filterIsInstance<StructMember.Field>().map { it.decl }`.

### 3. Semantic Checks & Layout (`TypeChecker.kt`)

* **`prepareStruct`:**
  * Iterate `decl.members` in source order:
    * `Pad(bytes)`: `offset += bytes`.
    * `Field(field)`:
      * Remove the `if (field.isVal)` rejection so `val` struct fields are permitted.
      * Reject `field.isConst` if present.
      * If `field.offset != null`: if `field.offset < offset`, throw `SemaException("Struct field ${field.name} @offset(${field.offset}) precedes current offset $offset", field.line)`; otherwise `offset = field.offset`.
      * Record `decl.fieldOffsets[field.name] = offset` and advance `offset += typeSize(type)`.
  * Keep `decl.fields.isEmpty()` check (`"Struct ${decl.name} must have at least one field"`) so padding-only structs are rejected, and keep the 64 KiB size check (`offset <= 65536`).
* **Read-only enforcement for `val` struct fields:**
  * Add `valFieldOf(expr: Expr): GlobalDecl?` walking `MemberAccess` (via `.owner`) and nested `ArrayAccess` (without blocking top-level `val` arrays like `val a: ubyte[4]; a[0] = 1`).
  * In `checkAssign`:
    * For `ArrayAccess`: after `checkExpr(target.array, null)`, reject if `valFieldOf(target.array)` is non-null (`"Cannot assign to val field ${field.name}"`).
    * For `MemberAccess`: after `checkExpr(target.receiver, null, allowStruct = true)` and resolving `field`, reject if `valFieldOf(target.receiver)` is non-null or `field.isVal` (`"Cannot assign to val field ${f.name}"`).
  * In `rejectUpdate` (`++`/`--`): check `valFieldOf(target)` and throw `"Cannot $what a val field ${field.name}"`.
  * In `checkOutArgument`: for `ArrayAccess` and `MemberAccess`, check `valFieldOf(argument)` and throw `"Cannot pass val field to out parameter"`.

### 4. IR Emission (`ExprEmitter.kt`, `GlobalInitEmitter.kt`, `StmtEmitter.kt`)

* **`ExprEmitter.isVolatileStorage(expr)`:**
  * `VarRef`: true for `Fixed`, `Dynamic`, `Global(isVolatile)`, `Local(isVolatile)`, `Param(ARRAY)`, **or** when `expr.type` is a `volatile struct` (or array of `volatile struct`).
  * `ArrayAccess`: `isVolatileStorage(expr.array)`.
  * `MemberAccess`: `memberField(expr).isVolatile || (expr.owner?.isVolatile == true) || isVolatileStorage(expr.receiver)`.
  * `ThisRef`: `structOf(expr.type).isVolatile` (instead of unconditionally `true`).
* **Default initialisers:**
  * Pass `decl.isVolatile` into `emitStructDefaults` / `emitArrayStructDefaults` from `GlobalInitEmitter`, `StmtEmitter`, and nested struct fields in `ExprEmitter.emitStructDefaults`, so `volatile struct` defaults always emit `store volatile`.

## Documentation & Audit Cleanup

* Remove Item 16 from [AUDIT.md](../../../AUDIT.md).
* Document `val` struct fields, `@offset(N)`, `pad(N)`, `volatile struct`, non-volatile `this` in ordinary `struct` `impl` methods, and new diagnostics in [REFERENCE.md](../../../reference/REFERENCE.md).

## Review Focus

1. `val` fields on structs (scalar, array, nested struct): readable, initialized at construction, rejected on assign / compound assign / `++` / `--` / `out` (including `this.valField` and `o.valNested.x` / `o.valArr[i]`).
2. `@offset(N)` and `pad(N)`: layout offsets, gaps, trailing struct array strides, backwards-offset rejection, and `pad` soft identifier safety.
3. `volatile struct` vs ordinary `struct`: ordinary `impl` methods emit non-volatile `load`/`store` on `this`, while `volatile struct` and `volatile var` fields emit `load volatile`/`store volatile` everywhere (including `val` hardware registers).
