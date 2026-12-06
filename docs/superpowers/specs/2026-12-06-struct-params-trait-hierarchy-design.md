# Struct Parameters, Trait Hierarchy, and Overlapping Trait Methods — Design

**Status:** approved for implementation.
**Date:** 2026-12-06.
**Scope:**
1. Pass-by-reference struct parameters (`fun f(p: P)`, `fun f(var p: P)`, `fun f(out p: P)`) on functions, methods, trait methods, and function literals.
2. Trait hierarchy (`TODO.md` "Trait hierarchy"): supertraits (`trait IoStream : Reader, Writer`), multiple traits per impl (`impl File : Reader, Writer`), and trait upcasting (`IoStream` → `Reader`, plus direct struct → trait argument coercion).
3. Overlapping `(name, paramTypes)` signatures across multiple traits implemented by the same struct.

---

## 1. Intent

Real-world Wolin abstractions such as `File`, `Reader`, `Writer`, and `IoStream` hit three limitations in the current compiler:
1. **No struct parameters:** `fun helper(f: File)` is rejected because structs are non-first-class storage. Callers cannot pass a struct by reference without wrapping every operation in a trait.
2. **No trait hierarchy or multi-trait impls:** `trait IoStream : Reader, Writer` and `impl File : Reader, Writer` do not parse or type-check, and an `IoStream` value cannot be passed or assigned where a `Reader` is expected.
3. **Overlapping signatures across traits:** If `File` implements two separate traits (`Reader` and `Writer`) that both declare e.g. `close()` or `error()`, `methodsByStruct` rejects the second declaration as `"Duplicate method close in struct File"`.

This design removes all three limitations while preserving Wolin's zero-heap, zero-copy 6502 ABI and existing mangling/vtable guarantees for single non-inherited traits.

---

## 2. Struct Parameters (Pass by Reference)

### 2.1 Surface Syntax and Semantics
- **Read-only by default (`val`):** `fun inspect(f: File)` (or `fun inspect(val f: File)`) passes a 2-byte `ptr` to the caller's struct storage. Inside `inspect`, `f` is `isVal = true`: fields and nested fields/elements can be read, `f.method(...)` can be called, `var t: Trait = f` can bind a trait reference, `addrOf(f)` yields the struct's `uword` address, and `f` can be forwarded to another `val` struct parameter — while writes (`f.x = 1`, `f.x++`, `f.arr[0] = 1`, passing `f.x` to scalar `out`) and passing `f` to a `var`/`out` struct parameter are rejected.
- **Mutable (`var` / `out`):** `fun mutate(var f: File)` or `fun mutate(out f: File)` passes the same 2-byte `ptr`, with `isVal = false`. Fields and array elements of `f` may be mutated, and `f` may be forwarded to another `var`/`out` struct parameter.
  - At call sites for `var`/`out` struct parameters, arguments must be mutable struct storage (`var` global/local, `var`/`out` struct param, `this`, mutable struct array element, or mutable struct field). Passing a `val` struct variable, `val` parameter, or `val` field is rejected.
  - `var` on a non-struct parameter is rejected (`"var parameter is only supported for struct types"`).
  - `out` on a non-struct parameter remains restricted to fixed-address functions (preserving `FixedAddressFunctionTest`).
  - Struct parameters on fixed-address (`^0xADDR`) functions remain rejected (hardware ABI uses CPU registers only).
  - Struct **return types** remain rejected (`"A struct value is not first class: return type"`).
- **Overload identity and mangling:** `var`/`val`/`out` mutability is not part of overload resolution (`sameParams` compares parameter types only, so `fun f(p: P)` and `fun f(var p: P)` conflict). In trait/impl matching, parameter mutability (`isVar`, `isOut`) must match between trait declaration and impl.
- **Volatility:** Accessing a field of a `volatile struct` parameter or a `volatile var` field emits LLVM `volatile` loads/stores (via `isVolatileStructType`), matching `this` inside `impl` methods; ordinary RAM structs remain non-volatile for `-O2` optimization.

### 2.2 ABI and IR
- `TypeMapper.irParam(type, isOut)` maps `TypeKind.STRUCT` (and `isOut`) to `IrType.Ptr`, while `TypeMapper.ir(STRUCT)` continues to throw so no code path accidentally loads/stores a struct by value.
- `ModuleEmitter` and `LambdaEmitter` use `TypeMapper.irParam` for function, method, foreign declaration, and lambda parameters.
- `ExprEmitter.structBase` handles `VarStorage.Param` by returning the parameter `IrValue` (`%p`).
- `ExprEmitter.emitCall` passes `structBase(arg)` for struct-typed arguments.

---

## 3. Trait Hierarchy and Multiple Traits per `impl`

### 3.1 Grammar (`KotlinParser.g4`) and AST
- `traitDeclaration`:
  `TRAIT NL* simpleIdentifier (NL* COLON NL* simpleIdentifier (NL* COMMA NL* simpleIdentifier)*)? (NL* traitBody)?`
- `implDeclaration`:
  `IMPL NL* simpleIdentifier (NL* COLON NL* simpleIdentifier (NL* COMMA NL* simpleIdentifier)*)? (NL* implBody)?`
- `TraitDecl` gains `superTraits: List<String>` plus checker-populated `resolvedSuperTraits`, `ancestorTraits` (topologically ordered unique ancestors), and `effectiveMethods` (flattened deduplicated methods).
- `ImplDecl` replaces `traitName: String?` with `traitNames: List<String>`.

### 3.2 Supertrait Resolution & Effective Trait Methods
- Before checking `impl` blocks, `TypeChecker` resolves all traits across all files:
  - Validates each trait's own methods (`checkTraitDecl`) in its declaring file's scope.
  - Resolves `superTraits` names against traits visible in the declaring file (rejecting unknown supertraits, non-trait supertraits, and duplicate supertraits in the same header).
  - Detects inheritance cycles (`"Circular trait hierarchy involving <T>"`).
  - Computes `ancestorTraits` in deterministic topological order (ancestors before descendants, left-to-right).
  - Computes `effectiveMethods` for each trait `T` across `ancestorTraits + [T]`, deduplicating by `(name, paramTypes)`:
    - Mismatched return types or mismatched struct-parameter mutability (`isVar`/`isOut`) across inherited/declared methods of the same `(name, paramTypes)` are rejected (`"Conflicting signatures for method <name> in trait <T>"`).
    - A subtrait method with a body overrides supertrait defaults.
    - If two unrelated supertraits provide distinct surviving default bodies (or conflicting abstract/default declarations not unified by a common ancestor) and `T` does not redeclare the method, `T` marks the slot as having a default conflict so either `T` or an `impl` must provide an implementation.
- A trait method still cannot return its own trait (`ret.traitName == decl.name`), though returning a *supertrait* or *other* trait is allowed.

### 3.3 Vtable Layout and Upcasting
- Each `(struct, trait)` pair implemented directly or transitively gets a static vtable `@"vt.<prefix>.<Struct>.<Trait>"`:
  - Slots `0 .. M-1`: pointers to the `M = trait.effectiveMethods.size` method implementations.
  - Slots `M .. M+A-1`: pointers to the `A = trait.ancestorTraits.size` ancestor trait vtables `@"vt.<prefix>.<Struct>.<Sup>"` in `trait.ancestorTraits` order.
  - When a trait has no supertraits (`A == 0`), the vtable is `[M x ptr]` — byte-for-byte identical to today's layout.
- Dynamic trait calls (`s.method(...)`) index `trait.effectiveMethods` (`0 .. M-1`) and load the function pointer at `vtable + slot * 2` (zero extra indirection).
- **Trait upcasting (`SubTrait` → `SuperTrait`):**
  - Allowed at variable initialization, assignment, `return`, `if`/`when` expression branches, and function/method/lambda call arguments.
  - At IR emission (`ExprEmitter.storeTraitRef`, `ExprEmitter.packTraitCell`, `GlobalInitEmitter.emitTraitInit`): when `sourceTrait != targetTrait`, the emitter looks up `slot = sourceTrait.effectiveMethods.size + sourceTrait.ancestorTraits.indexOfFirst { it.name == targetTrait }`, emits one GEP + load from the source vtable pointer to fetch the target supertrait vtable pointer, and stores `(data_ptr, target_vtable_ptr)`.
- **Direct struct → trait call arguments:**
  - Calling `fun f(r: Reader)` with a struct `file` (where `File` implements `Reader`, directly or via `IoStream`) or a subtrait `io: IoStream` is accepted.
  - `TypeChecker` records `Call.argTraitTargets[i] = param.type`; `StmtEmitter` allocates an entry-block 4-byte temporary cell per coerced argument; `ExprEmitter` populates it via `storeTraitRef` and passes the cell pointer.

---

## 4. Multiple Traits and Overlapping Signatures on a Struct

### 4.1 Implementing Traits
- `impl S : A, B` implements all traits in `traitNames` and all their transitive `ancestorTraits` in one block:
  - Duplicate trait names in the same header are rejected.
  - Implementing any trait (directly or transitively) that `S` already implemented in an earlier `impl` block is rejected (`"Duplicate impl of trait <T> for <S>"`).
  - Methods written in `impl S : A, B` are matched against the merged required method set of all implemented traits; one method body satisfies every matching trait slot across `A`, `B`, and their ancestors.
  - Missing abstract methods or unresolved conflicting defaults are rejected.
  - Emits one `VTableInfo` per trait in the closure (`allTraits`), pointing to the shared compiled functions.

### 4.2 Separate `impl` Blocks with Overlapping `(name, paramTypes)`
- Two inherent `impl S` blocks defining the same `(name, paramTypes)` remain rejected (`"Duplicate method <name> in struct <S>"`).
- Two separate trait `impl` blocks on the same struct (e.g. `impl File : Reader { fun close() ... }` and `impl File : Writer { fun close() ... }`) are **allowed**:
  - When a `(owner, name, paramTypes)` signature has only one implementation on `owner`, its LLVM symbol stays `<prefix>.<Struct>.<name>$<sigTag>` (preserving all existing IR output).
  - When two or more distinct `impl` blocks on `owner` provide the same `(name, paramTypes)`, each conflicting trait-impl `FunDecl` receives a unique `mangledTraitQualifier` (its trait name, or `_`-joined trait names for a multi-trait impl), mangling as `<prefix>.<Struct>.<Qualifier>.<name>$<sigTag>`.
  - `Reader`'s vtable slot points to `Reader`'s `close`, and `Writer`'s vtable slot points to `Writer`'s `close`.
  - Calling `r.close()` via `Reader` or `w.close()` via `Writer` dispatches unambiguously through the respective vtable.
  - Calling `file.close()` on concrete `File`:
    - If an inherent `impl File` defines that signature, the inherent method wins.
    - Inside an `impl File : T` method body, `this.close()` prefers a matching signature defined in that `impl` block.
    - Otherwise, if >1 trait impls define the same signature on `File`, concrete `file.close()` is rejected as `"Ambiguous method <name> in struct <Struct>"`.

---

## 5. Testing Strategy (Seams)

Tests target the three public compiler seams already established in the codebase:
1. **Parser seam (`TraitGrammarTest`, `StructGrammarTest`):** supertrait lists, multi-trait impl lists, optional empty trait/impl bodies, `var`/`val`/`out` parameters.
2. **Semantic seam (`TraitTest`, `StructTest`):** struct parameter mutability (`val` vs `var`/`out`), supertrait cycle/conflict/missing-method diagnostics, upcasting and overload resolution priority, shared vs separate overlapping trait impls and ambiguity diagnostics.
3. **IR & 6502 execution seams (`TraitIrTest`, `StructIrTest`, `it.TraitTest`, `it.StructTest`):** LLVM IR shapes (vtable entries, supertrait vtable GEP/load, `ptr` struct parameters, disambiguated mangled names) and real VICE 6502 execution of multi-file and single-file programs.
