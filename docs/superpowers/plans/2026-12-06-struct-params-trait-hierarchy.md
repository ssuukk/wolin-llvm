# Struct Parameters, Trait Hierarchy, and Overlapping Trait Methods — Implementation Plan

**Goal:** Implement pass-by-reference struct parameters (`val`/`var`/`out`), trait supertype hierarchies (`trait S : A, B`), multi-trait impls (`impl S : A, B`), trait upcasting, direct struct→trait call arguments, and overlapping `(name, paramTypes)` methods across separate trait impls.

**Spec:** `docs/superpowers/specs/2026-12-06-struct-params-trait-hierarchy-design.md`

**Seams Under Test:**
- **Grammar seam:** `ParserFacade` (`TraitGrammarTest`, `StructGrammarTest`)
- **Semantic seam:** `TypeChecker` / `ProgramBuilder` (`TraitTest`, `StructTest`, `OverloadTest`)
- **IR & 6502 execution seams:** `CompilerPipeline` / `ModuleEmitter` (`TraitIrTest`, `StructIrTest`, `ManglerTest`) and `ViceRunner` (`it.TraitTest`, `it.StructTest`)

---

### Task 1: Grammar & AST Extensions (`KotlinParser.g4`, `Ast.kt`, `AstBuilder.kt`, `AstCopy.kt`, `Mangler.kt`)

1. **Red:** Add parser tests in `TraitGrammarTest` and `StructGrammarTest` for:
   - `trait IoStream : Reader, Writer { ... }` and bodyless `trait IoStream : Reader, Writer`
   - `impl File : Reader, Writer { ... }` and bodyless `impl File : IoStream`
   - `fun f(var p: Point)` and `fun f(val p: Point)`
2. **Green:**
   - Update `KotlinParser.g4`: `traitDeclaration`, `implDeclaration`, `functionValueParameter`.
   - Update `Ast.kt`: `TraitDecl` (`superTraits`, `resolvedSuperTraits`, `ancestorTraits`, `effectiveMethods`), `ImplDecl` (`traitNames`, `traitName` compat helper if helpful or update callers), `Param` (`isVar`), `FunDecl` (`mangledTraitQualifier`), `VTableInfo` (`slots`, `superTraitNames`), `Call` (`argTraitTargets`).
   - Update `AstBuilder.kt` (`buildTrait`, `buildImpl`, `buildParam`) and `AstCopy.kt`.
   - Update `Mangler.kt` (`methodSymbol` using `mangledTraitQualifier` when non-null).

### Task 2: Pass-by-Reference Struct Parameters (Sema + IR + 6502)

1. **Red → Green slices (`StructTest`, `StructIrTest`, `it.StructTest`):**
   - **Slice 2a:** Read-only struct parameter (`fun getX(p: Point): ubyte`) on free functions, inherent/trait methods, and function literals; rejects writing `p.x = 1`, `p.x++`, and scalar `out` on `p.x`; allows `addrOf(p)`, `p.method()`, `var t: Trait = p`.
   - **Slice 2b:** Mutable struct parameter (`fun move(var p: Point)` and `fun move(out p: Point)`): allows mutating fields/arrays, rejects `var` on non-struct params, keeps scalar `out` restricted to fixed-address functions, rejects passing `val` struct or `val` field to `var`/`out` struct param, rejects struct params on fixed-address functions, checks `volatile struct` emits `volatile` loads/stores.
   - **Slice 2c:** IR & 6502 VICE test for passing global/local/array-element/nested-field/parameter structs to both `val` and `var`/`out` struct parameters and mutating them.

### Task 3: Trait Hierarchy, Effective Methods, and Multi-Trait `impl` (`impl S : A, B`)

1. **Red → Green slices (`TraitTest`, `TraitIrTest`, `it.TraitTest`):**
   - **Slice 3a:** Supertrait resolution (`trait B : A`, `trait C : A, B`): rejects unknown supertrait, non-trait supertrait, duplicate supertrait, circular hierarchy, conflicting return types/param mutability across inherited methods.
   - **Slice 3b:** Default methods & overrides across hierarchy: child trait overrides parent default; diamond inheritance from shared ancestor uses single default; conflicting defaults from two unrelated supertraits require override in child trait or `impl`.
   - **Slice 3c:** `impl S : A, B` and `impl S : SubTrait`: satisfies all inherited trait obligations in one block, rejects missing abstract methods / extra methods / duplicate trait impl across separate blocks, emits one `VTableInfo` per trait in closure with ancestor vtable pointer slots.
   - **Slice 3d:** Trait upcasting (`var r: Reader = io`, `r = io`, `return io`, `if (c) io1 else io2`, `fun f(r: Reader)` called with `io` or `file`): type-checking (`isAssignable`, overload priority exact > subtrait > struct) + IR emission (`storeTraitRef`, `packTraitCell`, `GlobalInitEmitter`, `StmtEmitter` `traitArgCells`, `Main.kt` `traits = program.traits`) + 6502 VICE execution (single-file and multi-file).

### Task 4: Overlapping Method Signatures Across Separate Trait `impl` Blocks

1. **Red → Green slices (`TraitTest`, `TraitIrTest`, `it.TraitTest`):**
   - **Slice 4a:** Allow `impl File : Reader { fun close() ... }` and `impl File : Writer { fun close() ... }` on the same struct without `"Duplicate method"`. Keep two inherent `impl File` blocks with the same signature rejected.
   - **Slice 4b:** Disambiguated mangling (`t.File.Reader.close$`, `t.File.Writer.close$`) ONLY on colliding signatures (non-colliding keeps `t.File.read$` unchanged); `VTableInfo` slots point to each trait's respective implementation; concrete `file.close()` reports ambiguity unless inherent `impl File` defines it or inside the trait's own `impl` `this.close()`.
   - **Slice 4c:** End-to-end 6502 VICE test proving `r.close()` and `w.close()` on the same `File` instance invoke their distinct implementations while `file.read()` / `file.write()` work directly.

### Task 5: Documentation, Full Verification & Code Review

- Update `../../../reference/REFERENCE.md` and `TODO.md`.
- Run full test suite (`./gradlew test`), including all unit, IR, and VICE integration tests.
- Run two-axis code review (Standards + Spec) and fix any findings.
