# Function and Method Overloading — Design

**Status:** proposed, not approved.
**Date:** 2026-12-04.
**Scope:** `TODO.md` "This cycle — open" — **Function and Method overloading**.

---

## 1. Intent

Today Wolin identifies every function and method solely by its plain name:

- `Scope` stores a single `Symbol` per name, so declaring two functions with the same name silently overwrites the first.
- `methodsByStruct`, `effectiveMethods`, and `checkTraitDecl` reject any repeated method name inside a struct, impl block, or trait (`Duplicate method <name>`).
- `ModuleEmitter` and `ExprEmitter` emit functions as `@"<prefix>.<name>"` and methods as `@"<prefix>.<struct>.<name>"` with no parameter signature, so overloads would collide in LLVM IR.
- `ImportResolver` resolves only the first matching function for a name, and `ModuleEmitter.emitForeignDeclarations` keys foreign function declarations by `<prefix>.<name>`.

This feature adds static compile-time **function and method overloading** across free functions, inherent struct methods, and trait methods (including dynamic dispatch through vtables).

## 2. Goals

- Support overloading free functions (`fun`) by parameter count and parameter types within a file, across files in the same package, and across explicit or wildcard package imports.
- Support overloading inherent methods (`impl Struct { ... }`, including across multiple `impl Struct` blocks) and trait methods (`trait T { ... }` / `impl Struct : T { ... }`).
- Mangle all user functions and methods with their parameter-type signature so overloads never collide in LLVM IR, while keeping 0-argument `main()` (`<prefix>.main`) and `external fun` (`<prefix>.<name>`) unmangled so `DriverModule` and `--rust-map` continue to work unchanged.
- Disallow overloading `external fun` and `interrupt fun`.
- Preserve Wolin's contextual integer literal typing (e.g. `f(1)` where only `f(uword)` exists, and `f(1)` vs `f(300)` where `f(ubyte)` and `f(uword)` exist), while rejecting genuine literal ambiguities (e.g. `f(1)` when `f(byte)` and `f(uword)` exist).
- Reject ambiguous bare function references (`var p: uword = overloadedFn`).

## 3. Non-goals

- **No overloading by return type alone.** Two declarations with the same name and identical parameter types (after resolving named enum aliases to `ubyte`) are a compile error even if their return types differ.
- **No default parameter values or named arguments.**
- **No overloading `external fun` or `interrupt fun`.**
- **No assigning overloaded named functions to `(T) -> R` function-pointer variables.** Bare `FunSymbol` references continue to type as `uword`.
- **No operator overloading.** `operator fun` remains rejected (`UnsupportedTest`).

## 4. Mangling Scheme

`Mangler` becomes the single source of truth for function and method IR symbol names, shared by `ModuleEmitter`, `ExprEmitter`, and `GlobalInitEmitter`.

### 4.1 Prefix-free `typeTag` encoding

Every `WolinType` (after `resolveType`, so named enums are `UBYTE` and traits are `TRAIT`) maps injectively to a tag containing only `[A-Za-z0-9_]`:

| `TypeKind` | Tag |
|---|---|
| `UBYTE` | `u8` |
| `BYTE` | `i8` |
| `UWORD` | `u16` |
| `WORD` | `i16` |
| `BOOL` | `bool` |
| `UNIT` | `unit` |
| `FLOAT` | `f32` |
| `STRING` | `str` |
| `STRUCT` | `S<len>_<structName>` |
| `TRAIT` | `T<len>_<traitName>` |
| `ARRAY` | `A<count or d>_<elemTag><indexTag>` |
| `FUNCTION` | `F<paramCount>_<paramTags><retTag>` |

Because every scalar tag is non-prefix of any other tag and composite tags carry explicit lengths or counts, `typeTag` is injective even when struct/trait names contain underscores or arrays are nested.

### 4.2 Symbol format

Let `sigTag = decl.params.joinToString("$") { typeTag(it.type) }`.

- **Entry point `main()` (`decl.name == "main" && decl.params.isEmpty()`):**
  `Mangler.mangle(prefix, "", "main")` → `<prefix>.main` (or `main` when `prefix` is empty). Keeps `DriverModule` unchanged.
- **`external fun`:**
  `Mangler.mangle(prefix, "", decl.name)` → `<prefix>.<name>`. Keeps `--rust-map` (`RustMap`) entries human-readable and unchanged.
- **All other free functions (ordinary, `inline`/`noinline`, fixed-address):**
  `Mangler.mangle(prefix, "", "${decl.name}$${sigTag}")` → e.g. `t.f$` (0 params), `t.add$u8$u8` (2 `ubyte` params).
  (Note: an overload `fun main(x: ubyte)` mangles to `t.main$u8` and does not collide with `t.main`.)
- **Methods (`impl Struct` and `impl Struct : Trait`):**
  `listOfNotNull(prefix.ifEmpty { null }, decl.owner, "${decl.name}$${sigTag}").joinToString(".")` → e.g. `t.Counter.get$`, `t.Counter.bump$u8`.

`ModuleEmitter.emitForeignDeclarations` keys its `foreign` map by `Mangler.functionSymbol(symbol.prefix, symbol.decl)` instead of `"${symbol.prefix}.${symbol.decl.name}"`, ensuring calls to multiple foreign overloads of the same name emit separate `declare` lines.

## 5. Semantics

### 5.1 Overload identity & duplicate checking

Two functions or methods have the **same parameter signature** (`sameParams(a, b)`) iff:
- `a.params.size == b.params.size`, and
- `sameType(a.params[i].type, b.params[i].type)` for every parameter index `i` (evaluated after `resolveType`, so named enum parameters compare as `ubyte`).

Return types are excluded from overload identity.

Rules by declaration kind:
1. **Same-file free functions:** Duplicate `sameParams` for the same name is rejected: `Duplicate function <sigText>`.
2. **`external fun` and `interrupt fun`:** Neither may share a name with any other function (even with different parameter types):
   - Two `external fun`s of the same name, or an `external fun` sharing a name with a regular `fun`, is rejected: `External function <name> cannot be overloaded`.
   - Two `interrupt fun`s of the same name, or an `interrupt fun` sharing a name with a regular `fun`, is rejected: `Interrupt handler <name> cannot be overloaded`.
3. **Same-package files:** Functions from other files in the same package merge into the file's overload set for that name. If two functions in the same package have the same name and `sameParams`, compilation fails with `Duplicate function <sigText>`.
4. **Imports:**
   - Explicit `import pkg.foo` brings **all** functions named `foo` from every file in package `pkg` into scope (merging into the overload set; colliding `sameParams` is rejected as `Duplicate function <sigText>` or `Ambiguous overload ...`).
   - Wildcard `import pkg.*` brings all matching functions from `pkg` at lookup time; if two wildcard-imported packages provide the same `(name, paramTypes)` signature, call resolution rejects it as `Ambiguous overload for <sigText>`.
5. **Local shadowing:** As today, a local variable, parameter, or function-pointer `DataSymbol` in an inner scope shadows any outer function overload set of the same name.
6. **Traits and impls:**
   - `checkTraitDecl`: runs `checkMethodSignature` on each method first (resolving types), then rejects duplicate `(name, paramTypes)` within the trait (`Duplicate method <name> in trait <Trait>`). Distinct parameter lists (e.g. `fun draw(x: ubyte)` and `fun draw(x: uword)`) are allowed, each occupying its declaration index `0..arity-1` in the vtable.
   - `effectiveMethods` (inherent impl): rejects duplicate `(name, paramTypes)` within the `impl` block (`Duplicate method <name> in struct <Struct>`).
   - `effectiveMethods` (trait impl): matches each `impl` method against `trait.methods` by `(name, paramTypes)`.
     - If no trait method has `own.name`: `Trait <Trait> does not declare method <name>`.
     - If `trait` has 1 method with `own.name` and its signature differs: `Method <name> does not match trait <Trait>: expected <sig>, got <sig>` (preserving existing diagnostics).
     - If `trait` has >1 overloads of `own.name` and none matches `own`'s parameter types: `Trait <Trait> does not declare method <sig>`.
     - If `(name, paramTypes)` matches a trait method whose return type differs: `Method <name> does not match trait <Trait>: expected <sig>, got <sig>`.
     - Missing abstract overloads are rejected (`Impl of trait <Trait> for <Struct> is missing method <name>`), and default bodies are copied in `trait.methods` declaration order so vtable slot indices stay `0..arity-1`.
   - `methodsByStruct`: stores `LinkedHashMap<String, MutableList<MethodBinding>>` per `StructDecl`. Across all `impl` blocks for a struct, field-name collisions (`Method <name> collides with a field of <Struct>`) and duplicate `(name, paramTypes)` (`Duplicate method <name> in struct <Struct>`) are rejected; distinct parameter signatures across inherent impls and trait impls are allowed.

### 5.2 Overload resolution at call sites

Given candidate declarations `candidates` for a call `name(arg_0, ..., arg_{n-1})` (used uniformly for free function calls, concrete struct method calls, and dynamic trait method calls):

1. **Arity filter:** Keep candidates with `params.size == args.size`.
   - If empty: if `candidates.size == 1`, throw `Function <name> expects <k> arguments but got <n>`; otherwise throw `No overload of <name> takes <n> arguments`.
2. **Single-arity-match fast path (`arityMatches.size == 1`):**
   - Check arguments directly using `checkCallArgs` (`checkExpr(arg, param.type)`), preserving full contextual typing (including `1` → `uword`, `0xFF`? `fits` check, `FunctionLit` inference, and existing error messages).
3. **Multi-candidate resolution (`arityMatches.size > 1`):**
   - **Pre-check non-lambda arguments once with `expected = null`:**
     - For each `i`: if `args[i]` is a `FunctionLit`, defer full body checking until a single candidate is chosen (only filter by `param.type.kind == TypeKind.FUNCTION && param.type.params.size == args[i].params.size`).
     - Otherwise, compute `argTypes[i] = checkExpr(args[i], null)`. Integer literals (`IntLit` and unary `+`/`-` `IntLit`) receive `smallestType` (`1` → `ubyte`, `-1` → `byte`, `300` → `uword`, `-200` → `word`).
   - **Pass 1 (Exact match):**
     Keep candidates where for every `i`, either `args[i]` is a `FunctionLit` compatible with `param.type` (kind + arity) or `sameType(argTypes[i], param.type)`.
     - If 1 candidate matches: select it; check any `FunctionLit` arguments against its parameter types.
     - If >1 candidates match (possible when overloads differ only by `FunctionLit` parameter/return types at the same arity): throw `Ambiguous overload for call to <name>`.
   - **Pass 2 (Contextual integer-literal-fit fallback, when Pass 1 found 0 matches):**
     Keep candidates where for every `i`:
     - if `isContextualIntLiteral(args[i])`: `param.type.isInteger && fits(literalValue(args[i]), param.type)`
     - else if `args[i]` is a `FunctionLit`: compatible `FUNCTION` kind and arity
     - else: `sameType(argTypes[i], param.type)`
     - If 1 candidate matches: re-check contextual integer literals and `FunctionLit`s with `checkExpr(args[i], chosen.params[i].type)` so AST types reflect the chosen overload.
     - If >1 candidates match (e.g. `f(1)` with `f(byte)` and `f(uword)`): throw `Ambiguous overload for call to <name>`.
     - If 0 candidates match: throw `No matching overload for call to <name>(<argTypes>)`.

### 5.3 Bare function references (`uword` function pointers)

When a bare `VarRef` (not the callee of a `Call`) resolves to a function name (either in `TypeChecker.checkVarRef` or in `ConstFolder.fold`):
- If there is exactly 1 `FunSymbol` for that name: behaves as today (`expr.type = Types.uword`, `resolved[expr] = symbol`, `ConstValue.FunctionValue` holds the symbol's mangled name).
- If there are >1 overloads for that name: throw `SemaException("Ambiguous function reference <name>")`.

## 6. Error Catalogue

| Condition | Message |
|---|---|
| Two free functions with same name & param types | `Duplicate function <sig>` |
| Overloading an `external fun` | `External function <name> cannot be overloaded` |
| Overloading an `interrupt fun` | `Interrupt handler <name> cannot be overloaded` |
| Two trait methods with same name & param types | `Duplicate method <name> in trait <Trait>` |
| Two struct/impl methods with same name & param types | `Duplicate method <name> in struct <Struct>` |
| Extra/mismatched overload in trait impl | `Trait <Trait> does not declare method <sig>` |
| Call with non-matching argument count (when >1 overloads) | `No overload of <name> takes <n> arguments` |
| Call matching no overload's parameter types | `No matching overload for call to <name>(<types>)` |
| Call matching >1 overload (literal fit or lambda) | `Ambiguous overload for call to <name>` |
| Ambiguous overload across wildcard imports | `Ambiguous overload for call to <name>` |
| Bare function reference `var p: uword = f` when `f` is overloaded | `Ambiguous function reference <name>` |
