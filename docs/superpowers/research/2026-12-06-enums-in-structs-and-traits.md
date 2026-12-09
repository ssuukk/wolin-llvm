# Research: Supporting Named Enums in Struct Fields and Trait Signatures in Wolin

**Date:** 2026-12-06  
**Context:** Note in [2026-12-06-wolin-io-and-meatloaf-design.md](file:///home/qus/dev/_c64/wolin-new/docs/superpowers/specs/2026-12-06-wolin-io-and-meatloaf-design.md#L46): *"Named enums cannot currently be used as struct field types or trait method signatures in Wolin, so error codes, READST masks, device numbers, and secondary addresses are const val ubyte constants"*.

---

## 1. Executive Summary

Yes — Wolin can support named enums in both struct fields and trait/impl signatures with zero LLVM/6502 backend changes and zero runtime overhead. More importantly, inspecting the compiler source reveals **two distinct realities**:

1. **Alias-mode enums (`enum Name : IntType` erased to `ubyte`/`uword`/etc.) are *already partially wired* into struct fields and trait/impl signatures, despite stale documentation.**
   - Originally, [2026-11-25-simple-enum-design.md](file:///home/qus/dev/_c64/wolin-new/docs/superpowers/specs/2026-11-25-simple-enum-design.md#L71-L73) banned enum-typed struct fields and trait/impl signatures because `prepareStruct` and `prepareTraitsAndImpls` ran before `enumTypes` was populated; [REFERENCE.md](file:///home/qus/dev/_c64/wolin-new/REFERENCE.md#L223-L224) still carries that restriction text.
   - Subsequent commits (`6f17880b` for struct fields; `1911a46` for trait hierarchy) populated `enumsByScope` ([TypeChecker.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L110)) and passed `enumTypes` into `prepareStruct` ([L123](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L123), [L291](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L291)), `prepareAllTraits` ([L528](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L528)), and `prepareTraitsAndImpls` ([L694](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L694)). Uninitialized enum-typed struct fields (`var phase: Status = 1`) are already tested in [StructTest.kt](file:///home/qus/dev/_c64/wolin-new/src/test/kotlin/pl/qus/wolin/sema/StructTest.kt#L86-L92).
   - **What *actually* still blocks practical use in structs today (even in alias mode):**
     1. **Struct field initialisers with enum entries or `const val`s fail** (`var lastErr: IoError = IoError.OK`) because `checkFieldLiteral` ([TypeChecker.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L478-L511)) only accepts raw literals (`IntLit`, `CharLit`, `RealLit`, `BoolLit`, `StringLit`, unary `+/-`) AND `prepareStruct` ([L118-L128](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L118-L128)) runs **before** `prepareConstantsAndEnums` ([L136](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L136)), so enum entry values are not yet evaluated when structs are prepared.
     2. **Enum/struct/trait name collision checks** run in `prepareAllTraits` ([L532-L540](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L532-L540)) *after* `prepareStruct`, allowing a colliding enum name to silently resolve a field type before the collision is caught.
     3. **Multi-file trait default bodies** referencing an enum or `const val` are copied (`copyBody` at [TypeChecker.kt L966](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L966)) and checked in the *implementing* file's scope ([L1632](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1632)), failing if the implementor imported only the trait (`import wolin.Channel`) and not the enum.
     4. **No test coverage** for enums in trait/impl signatures, and stale documentation in [REFERENCE.md](file:///home/qus/dev/_c64/wolin-new/REFERENCE.md#L223-L224).

2. **Nominal (distinct-type) enums (`TypeKind.ENUM`) do not exist at all.**
   - Because `resolveType` ([TypeChecker.kt L1423-L1428](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1423-L1428)) erases `Status` to `ubyte`/`uword`/etc. in place, named enums provide **zero type safety** (an `IoError` can be passed where a `Device` or `SecondaryAddr` is expected; two overloads `fun f(a: E1)` and `fun f(a: E2)` collide as `Duplicate function`).
   - Adding true nominal `TypeKind.ENUM` requires ~10 targeted compiler updates (mostly in `Types.kt`, `TypeChecker.kt`, `Mangler.kt`, `TypeMapper.kt`, `ConstValue.kt`, `ConstOps.kt`, `ModuleEmitter.kt`, `ExprEmitter.kt`), plus explicit conversion ergonomics (`ubyte <-> Enum`) — which is especially relevant to `stdlib/wolin/io.wtk` where `READST` is a bitmask and `kopen()`/`dev`/`sa` interface with raw `ubyte`s.

---

## 2. How Enums Are Represented in the Type System Today

### 2.1 Syntax & AST
- **Grammar** ([KotlinParser.g4 L53-L83](file:///home/qus/dev/_c64/wolin-new/src/main/antlr/KotlinParser.g4#L53-L83)): `enumDeclaration` is a `topLevelObject`:
  ```antlr
  enumDeclaration
      : ENUM NL* simpleIdentifier? (NL* COLON NL* type)? NL* enumValueBody
      ;
  ```
- **AST nodes** ([Ast.kt L86-L99](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ast/Ast.kt#L86-L99)):
  - `EnumDecl(name: String?, entries: List<EnumEntry>, line: Int? = null, type: WolinType = Types.ubyte)`
  - `EnumEntry(name: String, var value: Long = 0, val line: Int? = null, val init: Expr? = null)`
  - Anonymous enums (`name == null`) are expanded by [AstBuilder.kt L47-L61](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt#L47-L61) into `GlobalDecl`s with `isVal = true`, `enumDecl`, and `enumEntry` attached.
  - Named enums are stored in `FileScope.enums` and `Program.enums` ([Ast.kt L24, L65](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ast/Ast.kt#L24-L65)).

### 2.2 Underlying Integer Widths
- In [AstBuilder.buildEnum](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt#L230-L250):
  - An optional `: Type` defaults to `Types.ubyte` (`i8`, 1 byte).
  - Fixed addresses (`^0x...`) are rejected (`"An enum cannot have a fixed address"`).
  - Non-integer or nullable underlying types are rejected (`!info.type.isInteger || info.type.nullable` -> `"Enum underlying type must be an integer type, not ..."`).
  - All 6 Wolin integer types are supported ([2026-12-05-phase3-4-const-exprs-and-enums-design.md L10](file:///home/qus/dev/_c64/wolin-new/docs/superpowers/specs/2026-12-05-phase3-4-const-exprs-and-enums-design.md#L10)): `ubyte` (1B), `byte` (1B), `uword` (2B), `word` (2B), `udword` (4B), `dword` (4B). Note Wolin calls 16-bit integers `uword`/`word` (not `ushort`/`short`).
  - **Note:** Because `AstBuilder.buildEnum` checks `info.type.isInteger` before type resolution, another named enum cannot currently be used as `: BaseEnum`.

### 2.3 Type Representation & Erasure
- **`TypeKind`** ([Types.kt L3-L5](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/Types.kt#L3-L5)) has **no `ENUM` variant**:
  ```kotlin
  enum class TypeKind {
      UBYTE, BYTE, UWORD, WORD, UDWORD, DWORD, BOOL, UNIT, FLOAT, STRING, ARRAY, FUNCTION, STRUCT, TRAIT,
  }
  ```
- **Parsing user types** ([AstBuilder.baseType L1223-L1239](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt#L1223-L1239)): any type name not in the 10 built-in keywords (`ubyte`..`string`) is initially constructed as `Types.struct(name)` (`WolinType(TypeKind.STRUCT, structName = name)`).
- **In-place erasure** ([TypeChecker.resolveType L1419-L1437](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1419-L1437)):
  ```kotlin
  if (name != null && enumTypes.containsKey(name)) {
      val enumType = enumTypes.getValue(name).type
      type.kind = enumType.kind
      type.structName = null
      return
  }
  ```
  Once `resolveType` runs on a `WolinType`, the enum name is completely discarded; `Status` becomes indistinguishable from `ubyte` (or `uword`, etc.) across `sameType`, `assignableTo`, `Mangler`, `TypeMapper`, and LLVM IR.
- **Entries** (`Status.IDLE` -> `MemberAccess`): [checkMemberAccess](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L4026-L4053) evaluates `expr.enumValue = entry.value` and sets `expr.type = decl.type` (the underlying integer type). Every entry is a compile-time constant (`ConstFolder.fold` [L60](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt#L60); `ExprEmitter.emitMemberAccess` [L1205-L1207](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt#L1205-L1207)) with zero runtime storage.

---

## 3. Where Named Enum Types Currently Work vs. Fail

| Context | Status Today | Primary Source Evidence |
|---|---|---|
| Top-level `var`/`val`/`const val` globals | **Works** (alias) | `prepareTraitsAndImpls` resolves globals ([TypeChecker.kt L699](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L699)); `checkGlobal` resolves `declaredType` ([L1685](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1685)); tested in [NamedEnumTest.kt L47-L52](file:///home/qus/dev/_c64/wolin-new/src/test/kotlin/pl/qus/wolin/sema/NamedEnumTest.kt#L47-L52). |
| Local `var`/`val`/`const val` variables | **Works** (alias) | `checkLocalConst` ([L1336](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1336)); `checkStmt(LocalDecl)` ([L2311](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L2311)); tested in [EnumIrTest.kt L26-L71](file:///home/qus/dev/_c64/wolin-new/src/test/kotlin/pl/qus/wolin/ir/EnumIrTest.kt#L26-L71). |
| Top-level function params & return types | **Works** (alias) | `prepareTraitsAndImpls` ([L701-L702](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L701-L702)); `checkFunction` ([L1895, L1902](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1895-L1902)); [examples/enums.wtk L49](file:///home/qus/dev/_c64/wolin-new/examples/enums.wtk#L49). |
| Fixed-address ROM calls & `CPU.*` params/returns | **Works** (alias) | `resolveType` erases to `ubyte`/`uword` before `checkFixedAddressFunction` ([L2038](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L2038)). |
| Arrays (`Status[4]`, `Status[]`, `ubyte[Status]`) | **Works** (alias) | `resolveType` recurses on `elementType` and `indexType` ([L1444-L1447](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1444-L1447)). *Exception:* `incbin` check in [AstBuilder.kt L111](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt#L111) compares `!= Types.ubyte` pre-resolution. |
| Function types (`(Status) -> Status`) | **Works** (alias) | `resolveType` recurses on `params` and `retType` ([L1448-L1456](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1448-L1456)). |
| `when` / `==` / `!=` / arithmetic / bitwise | **Works** (alias) | Entries inline as underlying integer type; [NamedEnumTest.kt L33-L38, L97-L136](file:///home/qus/dev/_c64/wolin-new/src/test/kotlin/pl/qus/wolin/sema/NamedEnumTest.kt#L33-L136). |
| Struct fields (without enum/const initialiser) | **Works** (alias, undocumented) | `prepareStruct` passes `enumsByScope.getValue(scope)` ([L123, L291, L339](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L123-L339)); tested with `= 1` in [StructTest.kt L86-L92](file:///home/qus/dev/_c64/wolin-new/src/test/kotlin/pl/qus/wolin/sema/StructTest.kt#L86-L92). |
| **Struct field initialisers using enum entry / `const val`** | **FAILS** | `checkFieldLiteral` ([L478-L511](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L478-L511)) rejects `MemberAccess`/`VarRef` with `"Struct field ... initialiser must be a literal"`, and `prepareStruct` ([L118](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L118)) runs before `prepareConstantsAndEnums` ([L136](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L136)). |
| Trait & `impl` method signatures | **Works** (alias, undocumented & untested) | `prepareAllTraits` ([L528](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L528)) -> `checkTraitDecl` -> `checkMethodSignature` ([L860, L870](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L860-L870)); `prepareTraitsAndImpls` ([L694, L704-L709](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L694-L709)). |
| Cross-file trait default body using an enum | **Fragile** | `effectiveMethods` copies `tm.body` via `copyBody` ([L966](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L966)); `checkMethod` checks it in the `impl` file's scope ([L1632](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1632)), failing if the enum is not imported there. |
| Distinct enum type checking / overloading | **Not supported** | `resolveType` erases enum to integer; no `TypeKind.ENUM`; `sameType` treats `E1`, `E2`, and `ubyte` as identical. |
| Local (function-scope) enums | **Not supported** | `enumDeclaration` is only in `topLevelObject` ([KotlinParser.g4 L55](file:///home/qus/dev/_c64/wolin-new/src/main/antlr/KotlinParser.g4#L55)). |
| `when` exhaustiveness checking | **Not supported** | Explicitly a non-goal ([REFERENCE.md L224](file:///home/qus/dev/_c64/wolin-new/REFERENCE.md#L224)). |

---

## 4. Phase-by-Phase Compiler Audit

This section documents what exists and what blocks **both** (a) completing alias-mode enums in structs/traits and (b) introducing nominal `TypeKind.ENUM`.

### 4.1 Lexer / Parser / AST
- **Grammar** ([KotlinParser.g4 L73-L116](file:///home/qus/dev/_c64/wolin-new/src/main/antlr/KotlinParser.g4#L73-L116)): `structMember`, `traitBody`, and `implBody` all reuse `propertyDeclaration` and `functionDeclaration`, whose `type` rule already accepts any `simpleIdentifier`. **No grammar blockers** for using enum names in struct fields or trait/impl signatures.
- **AST & Copy** ([Ast.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ast/Ast.kt), [AstCopy.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt)):
  - `Ast.EnumDecl`, `Ast.EnumEntry`, `Ast.Program.enums`, `Ast.FileScope.enums` are already in place.
  - `AstCopy.copyType` ([L21-L32](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt#L21-L32)) duplicates `WolinType` fields when cloning trait default method bodies; any new fields on `WolinType` (such as `enumName` / `underlyingType` for nominal enums) must be copied there.
- **AstBuilder** ([AstBuilder.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt)):
  - `buildEnum` ([L230-L250](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt#L230-L250)) parses `: Type` directly (`info.type.isInteger`), blocking `enum B : A` if `A` is another named enum.
  - `buildExpression` ([L753-L758](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt#L753-L758)) hardcodes `.toByte()`..`.toUdword()` into `Convert` nodes; nominal enums would need either `.value` property lowering or enum conversion syntax.

### 4.2 Symbol Resolution & Imports
- `visibleEnums` ([TypeChecker.kt L237-L268](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L237-L268)) resolves same-file, same-package, wildcard (`import pkg.*`), and explicit (`import pkg.Status`) named enums into `enumsByScope` before any struct or trait checking begins.
- `ImportResolver.resolveEnum` ([ImportResolver.kt L64-L90](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt#L64-L90)) resolves `Symbol.EnumSymbol` ([Scope.kt L61](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/Scope.kt#L61)) for value-position `Status.ENTRY` lookup. Importing an individual entry (`import pkg.Status.ENTRY`) is unsupported.
- **Note on `WolinType` name collisions across packages:** `WolinType` stores simple names (`structName`, `traitName`), and `visibleEnums`/`visibleStructs`/`visibleTraits` enforce uniqueness per file scope. If two files in different packages define different enums with the same name (`a.Status` and `b.Status`), a file importing both would collide in `visibleEnums` (`putIfAbsent` silently keeps the first in `visibleEnums` [L265](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L265), though same-package duplicates throw `"Duplicate enum ..."` at [L243](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L243)).

### 4.3 Type System & Semantic Analysis (`Types.kt`, `TypeChecker.kt`)

#### What blocks alias-mode struct field initialisers right now:
1. **Pass ordering in `TypeChecker.check`** ([L108-L139](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L108-L139)):
   - Current order:
     1. Build `structsByScope`, `enumsByScope`, `traitsByScope` ([L108-L115](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L108-L115))
     2. `prepareStruct` ([L118-L128](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L118-L128)) — resolves field types and validates field initialisers!
     3. `prepareAllTraits` ([L131](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L131)) — checks enum/struct/trait name collisions & reserved names ([L532-L540](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L532-L540)) and trait signatures.
     4. `prepareTraitsAndImpls` ([L132](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L132))
     5. `prepareConstantsAndEnums` ([L136](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L136)) — evaluates enum entries and `const val`s.
   - Because step 5 runs *after* step 2, `EnumEntry.value` is still `0L` during `prepareStruct`.
   - Note: `prepareConstantsAndEnums` only depends on `structsByScope`/`enumsByScope`/`constBaseScope` and `isScalarConstType` (not struct layout offsets/sizes), EXCEPT `validateArrayType` in `resolveConstArrayGlobal` ([L1282](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1282)) calls `typeSize(declared)` which only inspects `elem` (`isScalarConstType` forbids struct/trait elements at [L1263](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1263)). Thus, running enum/const resolution (or name collision checks + `prepareConstantsAndEnums`) *before* `prepareStruct` (or splitting `checkFieldInitialiser` out after `prepareConstantsAndEnums`) has no circular dependency.
2. **`checkFieldLiteral`** ([TypeChecker.kt L478-L511](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L478-L511)):
   - Currently rejects `MemberAccess` (`Status.IDLE`), `VarRef` (`IO_OK`), and constant expressions (`Flags.A | Flags.B`) with `"Struct field ... initialiser must be a literal"`.
   - Even if `prepareConstantsAndEnums` runs earlier, `checkFieldLiteral` must check/fold constant expressions (`isConstantExpr` + `ConstFolder.fold`) and rewrite `field.init` (or populate `MemberAccess.enumValue` / `resolved[ref]`) so `ExprEmitter.emitStructDefaults` ([ExprEmitter.kt L1287](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt#L1287)) emits the constant value cleanly.

#### What additionally blocks nominal enums (`TypeKind.ENUM`):
If `WolinType` preserved enum identity (`TypeKind.ENUM`, `enumName`, `underlyingType`) instead of erasing it in `resolveType`:
- `Types.kt`: `sizeOf` ([L57-L64](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/Types.kt#L57-L64)), `sameType` ([L67-L86](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/Types.kt#L67-L86)), `toString` ([L37-L49](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/Types.kt#L37-L49)), and `fits` ([L118-L126](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/Types.kt#L118-L126)) would all need `TypeKind.ENUM` cases.
- `TypeChecker.kt`:
  - `isStructFieldType` & `isScalarFieldType` ([L398-L414](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L398-L414)): add `TypeKind.ENUM`.
  - `typeSize` ([L4125-L4130](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L4125-L4130)): delegates to `sizeOf(type)`.
  - `checkBinary` ([L3123](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L3123)): currently checks `leftType.kind != rightType.kind` for `==`/`!=`; must check `!sameType(leftType, rightType)` so two *different* nominal enums cannot be compared!
  - `isScalarConstType` ([L3936-L3941](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L3936-L3941)): add `TypeKind.ENUM` for `const val X: Status = Status.IDLE`.
  - `checkStringTemplate` ([L2865-L2878](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L2865-L2878)): currently switches on primitive kinds and throws `"Unsupported construct: ... in string interpolation"`; would need to unwrap to underlying integer width/signedness.
  - `checkAsm` ([L3618](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L3618)): requires `isInteger`; must unwrap or reject.
  - `checkFixedAddressFunction` / `validateInParameter` / `validateOutParameter` / `rejectCpuRegisterVariable` ([L2063-L2255](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L2063-L2255)): switch on `UBYTE`/`UWORD`/`BOOL`; would need to unwrap `ENUM` if ROM routines return/accept enum types.
  - `checkConvert` ([L4080-L4087](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L4080-L4087)): requires `valueType.isInteger`.
  - `evaluateEnumEntry` ([L1205-L1226](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1205-L1226)): must reconcile `decl.type` (integer) with earlier entries of the same enum (e.g., `BOTH = SPRITE0 | SPRITE1`).
- `ConstValue.kt` & `ConstOps.kt`:
  - `ConstValue.IntValue.spelling` ([ConstValue.kt L15-L30](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/ConstValue.kt#L15-L30)) and `ConstOps.width` / `ConstOps.isSigned` ([ConstOps.kt L91-L99](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/ConstOps.kt#L91-L99)) switch directly on `TypeKind.UBYTE..DWORD`; if passed `TypeKind.ENUM`, they would silently mis-treat 8/16-bit or signed values as 32-bit unsigned (in `ConstValue`) or 8-bit unsigned (in `ConstOps`).
  - `llvmName(t)` ([ConstValue.kt L107-L114](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/ConstValue.kt#L107-L114)) throws for `ENUM` when emitting constant arrays of enums.

### 4.4 Traits, Vtables, and Dispatch
Let's examine trait mechanics in `TypeChecker.kt`, `Mangler.kt`, `ModuleEmitter.kt`, `StmtEmitter.kt`, and `ExprEmitter.kt`:

1. **Trait values & ABI** ([2026-12-01-trait-values-first-class-design.md](file:///home/qus/dev/_c64/wolin-new/docs/superpowers/specs/2026-12-01-trait-values-first-class-design.md), [TypeMapper.kt L23-L48](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt#L23-L48)):
   - A trait value is a 4-byte cell `[data_ptr (2B), vtable_ptr (2B)]`, passed as `ptr`, stored in struct fields as 4 inline bytes (`typeSize(TRAIT) == 4`), and returned from functions/methods packed into `i32` (`TypeMapper.irReturn(TRAIT) = IrType.I32`).
   - A struct implementing a trait receives a static vtable `@"vt.<prefix>.<Struct>.<Trait>"` ([ModuleEmitter.kt L203-L219](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt#L203-L219)) containing `[M x ptr]` method pointers followed by `[A x ptr]` ancestor trait vtable pointers.
   - Dynamic dispatch ([ExprEmitter.kt L1465-L1491](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt#L1465-L1491)) loads `data` and `vtable` from the 4-byte cell, GEPs `vtable + traitSlot * 2`, loads the function pointer, and calls it with `(data, args...)` returning `TypeMapper.irReturn(e.type)`.
   - **Key insight:** Vtables and dynamic dispatch are **completely agnostic** to whether method parameter/return types are integers or enums, as long as `TypeMapper.ir` / `irParam` / `irReturn` map the enum to its underlying integer LLVM type (`i8`, `i16`, or `i32`)!
2. **Signature matching between `trait`, supertraits, and `impl`** ([TypeChecker.kt L573-L640, L891-L982, L1004-L1007](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L573-L1007)):
   - `mergeTraitSlots` and `effectiveMethods` match methods by `(name, sameParams(a, b))` and verify `sameType(retA, retB)` and `sameParamModifiers(a, b)`.
   - In **alias mode**, `resolveType` already runs on trait methods ([L860, L870](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L860-L870)) and impl methods ([L706-L707](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L706-L707)), so `IoError` in a trait and `IoError` (or `ubyte`) in an impl both become `UBYTE` and match.
   - In **nominal mode**, `sameType` compares `enumName`, so `trait Channel { fun error(): IoError }` would require `impl File : Channel { fun error(): IoError }` and reject `fun error(): ubyte`.
3. **Generics:** Wolin has **no generic types or generic trait bounds** yet ([TODO.md L23-L26](file:///home/qus/dev/_c64/wolin-new/TODO.md#L23-L26)), so there are no monomorphisation issues today.
4. **`self` / `this` receivers:** Methods receive `ptr %this` ([ModuleEmitter.kt L156](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt#L156)), unaffected by field or parameter enum types.
5. **Cross-file trait default bodies:** `effectiveMethods` clones default bodies with `copyBody(tm.body)` ([TypeChecker.kt L966](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L966)) and checks them in the `impl`-owning file's scope ([L1632](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L1632)). Any enum (or `const val`) referenced inside a trait default method must currently also be visible in the implementing file.

### 4.5 Mangling (`Mangler.kt`)
- `Mangler.typeTag` ([Mangler.kt L26-L60](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/driver/Mangler.kt#L26-L60)) encodes every `TypeKind` into an injective tag (`u8`, `i8`, `u16`, `i16`, `u32`, `i32`, `S<len>_<name>`, `T<len>_<name>`, etc.).
- In alias mode, enum types mangle as `u8`/`u16`/etc.
- In nominal mode, `typeTag` is an exhaustive `when (type.kind)` and would need a new tag such as `"E${name.length}_$name"` so overloads on distinct enums do not collide in LLVM IR.

### 4.6 IR Lowering, Calling Conventions, and 6502 Codegen
- **Struct layout & alignment:** Structs are packed byte blobs (`[size x i8]`, zero padding because 6502 has no alignment requirement — [TypeChecker.kt L271-L274](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L271-L274), [ModuleEmitter.kt L264](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt#L264), [StmtEmitter.kt L215](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt#L215)). Field access computes byte offset (`decl.fieldOffsets[field.name]`) via `getelementptr i8, ptr %base, i16 <offset>` and loads/stores `TypeMapper.ir(field.type)` ([ExprEmitter.kt L1165-L1235](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt#L1165-L1235)). A `ubyte` enum field occupies 1 byte; a `uword` enum field occupies 2 bytes.
- **Function / Method / Trait ABI:**
  - `TypeMapper.ir(t)` ([TypeMapper.kt L13-L27](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt#L13-L27)) maps scalar integer widths to `IrType.I8`, `IrType.I16`, `IrType.I32`.
  - `TypeMapper.irParam` passes scalars by value (or `ptr` if `isOut`) and structs by `ptr`; `TypeMapper.irReturn` returns scalars by value (`i8`/`i16`/`i32`).
  - `mos-c64-clang` (llvm-mos) passes/returns `i8`/`i16`/`i32` in 6502 `A`/`X` and zero-page `__rc` registers.
- **Nominal-mode IR traps to fix if `TypeKind.ENUM` is added:**
  - `ExprEmitter.isUnsigned` ([ExprEmitter.kt L789-L790](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt#L789-L790)) checks only `TypeKind.UBYTE, UWORD, UDWORD` — returning `false` for `TypeKind.ENUM` would silently emit `sext`/`sdiv`/`icmp slt` instead of `zext`/`udiv`/`icmp ult` for unsigned enums!
  - `ExprEmitter.emitStringTemplate` ([L417-L467](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt#L417-L467)) switches on `TypeKind` and calls `error(...)` on unknown kinds.
  - `ModuleEmitter.pointerType` ([L899-L911](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt#L899-L911)) throws `"Cannot form a pointer to $t"` for fixed-address declarations unless `ENUM` delegates to its underlying type.
  - `StmtEmitter.emitFor` ([L658](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt#L658)) checks signedness on `TypeKind`.

### 4.7 Serialization / Module Exports
- Wolin uses **whole-program compilation** ([ProgramBuilder.kt L31-L78](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/driver/ProgramBuilder.kt#L31-L78), [Main.kt L272-L328](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/driver/Main.kt#L272-L328), [Linker.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/driver/Linker.kt)): all `.wtk` inputs are parsed and checked together, emitted to per-file `.ll` modules, and linked with `mos-c64-clang`.
- There is **no binary module metadata/serialization format**; `RustMap` ([RustMap.kt](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/driver/RustMap.kt)) only maps `--defsym` names for `external fun`s (which already forbid overloading and match raw LLVM ABI). Thus there is no serialization blocker.

---

## 5. Edge Cases Relevant to `stdlib/wolin/io.wtk`

Inspecting [stdlib/wolin/io.wtk](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk) reveals why the choice between **alias enums** and **nominal enums** matters directly for I/O and hardware interop:

1. **`READST` masks (`IO_ST_*`, [io.wtk L33-L42](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L33-L42)):**
   - `Channel.status(): ubyte` ([L93](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L93)) returns raw `readst(): ubyte` from KERNAL `$FFB7`.
   - Callers combine and test arbitrary bit combinations: `(st & IO_ST_ERR_MASK) != 0` ([L405](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L405)), `(st & IO_ST_EOI) != 0`.
   - If `ReadStatus` were a strict nominal enum without bitwise ops or implicit `ubyte` conversion, `readst()` and `st & IO_ST_ERR_MASK` would require casts everywhere (`Status.fromUbyte(readst()).value & ...`).
2. **Error codes (`IO_OK`, `IO_ERR_*`, [io.wtk L46-L63](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L46-L63)):**
   - `File.openAddr` ([L386-L389](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L386-L389)) captures `val code: ubyte = kopen(kErr)` (KERNAL `1..9` in `CPU.A`) and assigns `this.lastErr = if (code != 0) code else IO_ERR_DEV_NOT_PRESENT`.
   - Under strict nominal enums, `code` (`ubyte`) could not be assigned to `lastErr: IoError` without an explicit conversion (`IoError(code)` or `code.toIoError()`), and `File.lastErr: IoError = IoError.OK` needs enum entry support in struct field initialisers.
3. **Device numbers & secondary addresses (`DEV_*`, `SA_*`, [io.wtk L67-L77](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L67-L77)):**
   - Valid C64 IEC device numbers include `4..30` (arbitrary drive IDs 8, 9, 10, ...) and `File.openAddr` compares `dev < 4` ([L374](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L374)) and computes `second(0xf0 | (sa & 0x0f))` ([L398](file:///home/qus/dev/_c64/wolin-new/stdlib/wolin/io.wtk#L398)).
   - An open-ended domain with numeric/bitwise operations (`dev`, `sa`) is naturally a `const val` (or alias enum), whereas a closed state/error code (`IoError`, `FileMode`) benefits from nominal typing *if* conversion from `kopen` is explicit.
4. **Bitmask enums in existing stdlib:**
   - [stdlib/c64/vic.wtk L154-L164](file:///home/qus/dev/_c64/wolin-new/stdlib/c64/vic.wtk#L154-L164) (`SpriteMask.ALL = SPRITE0 | SPRITE1 | ...`) and [examples/enums.wtk L31-L37](file:///home/qus/dev/_c64/wolin-new/examples/enums.wtk#L31-L37) (`Flags`) explicitly rely on enums being `ubyte` aliases that support `|`, `&`, and hardware register writes without casts ([vic.wtk L127](file:///home/qus/dev/_c64/wolin-new/stdlib/c64/vic.wtk#L127)).

---

## 6. Design Options, Effort Estimate, and Recommendation

### Option A — Complete & Document Alias-Mode Enums in Structs & Traits (Small, ~0.5–1 day)
Keep Wolin's existing "enum is an alias for its underlying integer type" design ([2026-11-25-simple-enum-design.md](file:///home/qus/dev/_c64/wolin-new/docs/superpowers/specs/2026-11-25-simple-enum-design.md) Approach B), and close the real gaps so `io.wtk` and user code can use named enums in struct fields and trait signatures cleanly:
1. **Fix `TypeChecker.check` pass ordering** ([TypeChecker.kt L108-L139](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L108-L139)):
   - Move enum/struct/trait name-collision & reserved-name checks ([L529-L540](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L529-L540)) before `prepareStruct` and `prepareConstantsAndEnums`.
   - Run `prepareConstantsAndEnums(scopes)` **before** `prepareStruct` (or run field-initialiser checking in a separate pass right after `prepareConstantsAndEnums`).
2. **Extend `checkFieldInitialiser` / `checkFieldLiteral`** ([TypeChecker.kt L421-L515](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt#L421-L515)):
   - Allow constant expressions (`isConstantExpr` + `ConstFolder.fold`, including `Enum.ENTRY`, anonymous enum entries, and `const val`s) for scalar and array struct field initialisers, rewriting or storing the folded `IntLit` / `RealLit` / `BoolLit` (or populating `MemberAccess.enumValue` and `resolved`) so `ExprEmitter.emitStructDefaults` ([ExprEmitter.kt L1287](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt#L1287)) emits them directly.
3. **Update `../../../reference/REFERENCE.md`** ([L223-L224](file:///home/qus/dev/_c64/wolin-new/REFERENCE.md#L223-L224)) to state that named enums work in struct fields (including enum/const field initialisers) and trait/impl signatures as underlying-type aliases.
4. **Add tests:** Sema + IR + 6502 execution tests in `StructTest`, `TraitTest`, `TraitIrTest`, `TypedEnumItTest`, and `MultiFileTest` covering:
   - Struct fields typed as `Status` / `VicReg` (`: uword`) initialized with `Status.IDLE` / `VicReg.BORDER` and `const val`.
   - Trait and `impl` methods taking/returning named enums (including cross-file imports and dynamic trait dispatch).
   - *(Optional follow-up)* Check `AstBuilder.kt` [L111](file:///home/qus/dev/_c64/wolin-new/src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt#L111) (`incbin`) and trait default-method scope capture for multi-file enums/`const val`s.

- **Pros:** Zero breaking changes to existing `vic.wtk`/`sid.wtk`/`cia.wtk`/`ultimate.wtk`/`examples/enums.wtk`; zero cast noise for `READST` masks or `kopen()` error codes; zero IR/ABI changes; unblocks `io.wtk` immediately.
- **Cons:** No compile-time distinction between two enums of the same width (`IoError` vs `ReadStatus` vs `ubyte`); cannot overload functions/methods solely by enum type.

### Option B — Distinct Nominal Enum Types (`TypeKind.ENUM`) (Medium, ~2–4 days)
Promote named enums to distinct nominal types (Approach C in [2026-11-25-simple-enum-design.md L37-L41](file:///home/qus/dev/_c64/wolin-new/docs/superpowers/specs/2026-11-25-simple-enum-design.md#L37-L41)), while keeping the exact same zero-cost runtime representation (`i8`/`i16`/`i32`):
1. **Everything in Option A** (pass ordering, field initialisers, tests).
2. **`Types.kt` + `AstCopy.kt`:** Add `TypeKind.ENUM`, `enumName: String?`, `underlyingType: WolinType?` (or `EnumDecl`); update `sizeOf`, `sameType`, `toString`, `copyType`.
3. **`TypeChecker.kt`:**
   - `resolveType`: set `TypeKind.ENUM` instead of erasing to `enumType.kind`.
   - Update `isStructFieldType`, `isScalarFieldType`, `isScalarConstType`, `checkBinary` (`sameType` on `==`/`!=`), `checkStringTemplate`, `checkAsm`, `checkFixedAddressFunction` / `rejectCpuRegisterVariable` (unwrap `underlyingType`), `evaluateEnumEntry` (internal entry ops).
   - Add explicit conversion rules: e.g. `enumVal.value` (or `.toUbyte()`/`.toUword()` in `checkConvert`) for enum -> integer, and `EnumName(expr)` (or `expr.toEnum<...>()` / `as`) for integer -> enum.
4. **`Mangler.kt`:** Add `TypeKind.ENUM -> "E${name.length}_$name"` in `typeTag`.
5. **IR & Constants (`ConstValue.kt`, `ConstOps.kt`, `TypeMapper.kt`, `ModuleEmitter.kt`, `ExprEmitter.kt`, `StmtEmitter.kt`):**
   - Unwrap `TypeKind.ENUM` to `underlyingType` in `TypeMapper.ir`, `ConstValue.IntValue.spelling`, `ConstValue.llvmName`, `ConstOps.width`/`isSigned`, `ModuleEmitter.pointerType`/`emitFixedFunction`, `ExprEmitter.isUnsigned`/`emitStringTemplate`, and `StmtEmitter.emitFor`.
6. **Stdlib impact:** Existing bitmask enums (`vic.wtk`, `sid.wtk`, `cia.wtk`, `examples/enums.wtk`) use `|` and hardware writes directly; making all named enums strictly nominal would break them unless bitwise ops are allowed on enums or a separate modifier/keyword (e.g. `flags enum` / `enum` vs `const val`) is introduced.

- **Pros:** Strong type safety (`IoError` cannot be confused with `SecondaryAddr` or `ubyte`); enables overloading on distinct enums; enables future `when` exhaustiveness checking.
- **Cons:** Breaks existing stdlib `vic.wtk`/`sid.wtk`/`cia.wtk` bitmask & register-write idioms unless bitwise/interop escapes are designed; adds cast ceremony for `io.wtk` (`readst()`, `kopen()`, `dev`, `sa`); touches ~10 compiler files.

### Recommendation
1. **Immediate path (Option A):** Fix the `TypeChecker.check` pass order (`prepareConstantsAndEnums` + collision checks before `prepareStruct`) and allow enum entries / `const val`s in `checkFieldLiteral`, update [REFERENCE.md](file:///home/qus/dev/_c64/wolin-new/REFERENCE.md#L223-L224), and add struct-field + trait-signature tests. This immediately lets `stdlib/wolin/io.wtk` use named enums (`enum IoError`, `enum ReadStatus`, `enum Device`, `enum SecondaryAddr`) in `File`, `MemStream`, `HttpClient`, `DosChannel`, and `trait Channel` without breaking `vic.wtk`/`sid.wtk`/`cia.wtk` or adding cast overhead on the 6502.
2. **Future option (Option B, if nominal safety is desired later):** Keep `enum { ... }` and `enum Name { ... }` (or a `typealias`-like behavior) for hardware bitmasks, or introduce nominal `TypeKind.ENUM` alongside `.value` / `EnumName(raw)` conversions and revisit `io.wtk` so only closed enumerations (like `IoError`) become nominal enums while open/bitmask domains (`IO_ST_*` masks, `DEV_*` device IDs `4..30`, `SA_*` channels `0..15`) remain `const val`s.
