# Trait Downcasting Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add checked `is` / `!is` / `as` downcasting from trait values to concrete structs, plus statically safe trait identity/upcast operations, using existing vtable symbols as runtime type identity.

**Architecture:** `Ast.IsCheck` and `Ast.AsCast` are parsed and typed by `TypeChecker`. Struct-target `is`/`as` compare the trait cell's vtable pointer with `@"vt.<prefix>.<S>.<T>"`; `as S` branches to a `brk` + `unreachable` failure block and yields the cell's data pointer as a struct view. Trait targets use static identity/supertrait logic and existing `storeTraitRef` upcast, with a preallocated trait cell for `AsCast`.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), ANTLR Kotlin parser, LLVM-MOS SDK, VICE, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-15-downcasting-design.md`

## Global Constraints

- No vtable layout, dispatch, upcast layout, or RTA changes; vtable symbols (`@"vt.<prefix>.<S>.<T>"`) remain the identity.
- Source expression of `is` / `!is` / `as` must be a trait value; target must be a struct or trait.
- Struct target `S` must implement source trait `T` (`Struct S does not implement trait T`).
- Trait targets: same trait is identity; supertrait is static true/upcast; subtrait rejects with `Downcast from trait T to trait U is not supported`; unrelated rejects with `Trait U is not a supertrait of T`.
- `as S` faults with `call void asm sideeffect "brk", ""()` followed by `unreachable`; no fallback value or exception.
- `as?`, smart casts after `is`, and `when` type-test entries are rejected/not supported.
- Struct view from `as S` is non-owning and not first class: no copies, storage, returns, or drops; field/method/struct-parameter uses only.
- Update `reference/Traits.md`, `reference/Semantic notes.md`, and `examples/traits.kt`.
- Use focused Gradle tests after each task; VICE tests need SDK and `xvfb-run`.

## Review Focus

- Source expression side effects during static trait identity/supertrait checks and casts: evaluate `value` exactly once, including `get() is Super` and `get() as Super`. (Task 1 IR tests.)
- Cast failure path: `as S` mismatch must terminate through `brk` + `unreachable`, never silently return null/fall through. (Task 1 IR test.)
- Chained casts and precedence: `x as Shape as Rect` is left-associative and the second cast still sees the trait type; `x is S && ...` keeps grammar precedence. (Task 1 parser/sema tests.)
- Supertrait-typed values behind a subtrait implementation: a value upcast to `Shape` still matches its concrete `(S, Shape)` vtable symbol. (Task 1 IR test, Task 2 VICE.)
- Struct view escape/ownership: `s as S` cannot initialize/assign a struct variable or return a struct, but can read/write fields and call methods without dropping or copying `S`. (Task 1 sema tests, Task 2 VICE.)

---

### Task 1: Parser, AST, Type Checking, and IR Lowering for Downcasts

**Files:**
- Modify: `src/main/antlr/KotlinParser.g4` (`typeRHS` accepts type targets after `typeOperation`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstEvaluator.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/VTablePruner.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Test: `src/test/kotlin/pl/qus/wolin/parser/DowncastGrammarTest.kt` (new)
- Test: `src/test/kotlin/pl/qus/wolin/sema/DowncastTest.kt` (new)
- Test: `src/test/kotlin/pl/qus/wolin/ir/DowncastIrTest.kt` (new)

**Interfaces:**
- Grammar `typeRHS : prefixUnaryExpression (NL* typeOperation NL* type)* ;`.
- `Ast`:
  ```kotlin
  data class IsCheck(
      val value: Expr,
      var targetType: WolinType,
      val negated: Boolean,
      override var type: WolinType = Types.unit,
  ) : Expr

  data class AsCast(
      val value: Expr,
      var targetType: WolinType,
      override var type: WolinType = Types.unit,
  ) : Expr
  ```
- `AstBuilder.buildNamedInfix` builds `IsCheck(value, buildType(ctx.type()).type, negated = ctx.isOperator().NOT_IS() != null)` for `isOperator`.
- `AstBuilder.buildTypeRhs` folds `ctx.typeOperation()` / `ctx.type()` pairs left-to-right:
  - `AS` -> `AsCast(result, buildType(rhs).type)`
  - `AS_SAFE` -> throw `SemaException("Safe cast 'as?' is not supported (use 'is' and 'as')")`
  - `COLON` (or any other) -> `unsupported("type operation")`
- `TypeChecker.checkExpr` updates `e.targetType = resolveType(e.targetType, e.line)` for both nodes; `IsCheck.type = Types.bool`; `AsCast.type = e.targetType`.
- `TypeChecker` helper `isSubTrait(subName, supName)` and `implementsTrait(structDeclOf(target), sourceTrait)` are used for target validation.
- `ExprEmitter` helpers:
  - `private fun emitIsCheck(e: IsCheck): IrValue`
  - `private fun emitAsCast(e: AsCast): IrValue`
  - `structBase(expr)` and `lvaluePtr(expr)` accept `is AsCast -> emitAsCast(expr)` when its type is `STRUCT`.
  - `vtableFor(structName, traitName)` and `traitCellFor(call)` / `stmt.traitCellFor(e)` are used unchanged.
- `StmtEmitter.allocateFrameSlots` walks `IsCheck.value` and `AsCast.value`; for a trait-typed `AsCast`, allocates `frame.traitCells[e] = cell()`.

- [ ] **Step 1: Write parser tests in `DowncastGrammarTest.kt`**

Use the same `ParserFacade(Diagnostics()).parse(src, "t.ktk")` helper as `StructGrammarTest`. Tests:
- `is and not-is parse`: `"trait S { fun f() }\nfun main() { var s: S; val a = s is S; val b = s !is S }"`.
- `as and chained as parse`: `"trait S { fun f() }\nstruct R { var x: ubyte }\nfun main() { var s: S; val r = s as R; val q = s as S as R }"`.

- [ ] **Step 2: Run parser tests and verify they fail before parser/AST changes**

Run: `./gradlew test --tests pl.qus.wolin.parser.DowncastGrammarTest`
Expected: parse diagnostics/failures for type operation and `is` grammar.

- [ ] **Step 3: Write sema tests in `DowncastTest.kt`**

Copy the `typeChecker` / `assertRejected` helpers from `TraitTest`. Base program:

```kotlin
trait Shape { fun area(): uword }
trait Named : Shape { fun name(): ubyte }
trait Unrelated { fun other(): ubyte }
struct Rect { var w: ubyte; var h: ubyte }
impl Rect : Shape { fun area(): uword { return 1 } }
struct Plain { var x: ubyte }
struct Labeled { var id: ubyte }
impl Labeled : Named { fun area(): uword { return 2 } fun name(): ubyte { return 3 } }
```

Tests:
- `is and as to an implementing struct are accepted`: `var s: Shape = rect; if (s is Rect && s is Shape) { var v: ubyte = (s as Rect).w; (s as Rect).area() }` plus a struct parameter `fun read(r: Rect): ubyte { return r.w }` called with `s as Rect`.
- `source must be a trait value`: `1 is Rect` -> `Type test requires a trait value`; `1 as Rect` -> `Type cast requires a trait value`.
- `targets must be structs or traits`: `s is ubyte` -> `Type test target must be a trait or struct`; `s as uword` -> `Type cast target must be a trait or struct`.
- `struct target must implement source trait`: `s is Plain` and `s as Plain` -> `Struct Plain does not implement trait Shape`.
- `trait identity and supertrait are accepted`: `s is Shape`, `s as Shape`, `var n: Named = labeled; n is Shape; var t: Shape = n as Shape`.
- `subtrait and unrelated trait downcasts are rejected`: `s is Named` and `s as Named` -> `Downcast from trait Shape to trait Named is not supported`; `s is Unrelated` and `s as Unrelated` -> `Trait Unrelated is not a supertrait of Shape`.
- `safe cast is rejected`: `s as? Rect` -> `Safe cast 'as?' is not supported (use 'is' and 'as')`.
- `cast struct view is not first class`: `val r: Rect = s as Rect` -> `A struct value is not first class`.
- `chained cast parses and types left to right`: `var r: Rect = s as Shape as Rect` not first class (proves chain accepted through second `as`); `val ok: bool = (s as Shape) is Shape` accepted.

- [ ] **Step 4: Run sema tests and verify they fail before AST/type checking**

Run: `./gradlew test --tests pl.qus.wolin.sema.DowncastTest`
Expected: failures from unsupported `is`/type operation and missing diagnostics.

- [ ] **Step 5: Write IR tests in `DowncastIrTest.kt`**

Use `private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")` like `TraitIrTest`. Tests:
- `struct is compares the vtable pointer with the static symbol`:
  source `trait Shape { fun area(): uword } struct Rect { var w: ubyte } impl Rect : Shape { fun area(): uword { return 1 } } fun check(s: Shape): bool { return s is Rect }`.
  Assert `getelementptr i8, ptr`, `load ptr`, `icmp eq ptr`, and `@"vt.t.Rect.Shape"` appear in `check`.
- `!is uses an inequality comparison`: same with `s !is Rect`; assert `icmp ne ptr` and `@"vt.t.Rect.Shape"`.
- `as struct branches to brk and unreachable then loads the data pointer`:
  `fun width(s: Shape): ubyte { return (s as Rect).w }`; assert `icmp eq ptr`, `@"vt.t.Rect.Shape"`, `call void asm sideeffect "brk", ""()`, `unreachable`, and a `load ptr, ptr` for the trait cell data pointer; assert `brk` index < `unreachable` index.
- `static trait identity and supertrait checks keep one evaluation and no vtable compare`:
  `trait Shape { fun area(): uword } trait Named : Shape { fun name(): ubyte } struct Labeled { var id: ubyte } impl Labeled : Named { ... } fun getN(): Named { return labeled } fun test(): bool { return getN() is Shape }`.
  Assert exactly one `call i32 @"t.getN$"` in `test`, no `icmp eq ptr`, and `ret i1 true`.
- `supertrait as emits an upcast into a preallocated cell`:
  `fun up(n: Named): Shape { return n as Shape }`; assert a fresh 4-byte `alloca` exists in the function, `store ptr` writes data and vtable into it, and the function returns the upcast cell via existing trait-return packing (`packTraitCell` `ptrtoint`/`or`/`ret i32`).
- `supertrait-typed value from a subtrait implementation compares the upcast vtable symbol`:
  `trait Shape { fun area(): uword } trait Named : Shape { fun name(): ubyte } struct Labeled { var id: ubyte } impl Labeled : Named { ... } fun check(s: Shape): bool { return s is Labeled }`; assert `check` compares against `@"vt.t.Labeled.Shape"`.
- `vtable symbol exists even when no dynamic method slot is live`:
  `trait Marker { fun mark(): ubyte } struct R { var x: ubyte } impl R : Marker { fun mark(): ubyte { return 1 } } fun check(s: Marker): bool { return s is R }`; assert `@"vt.t.R.Marker" = constant` appears with `ptr null` slot, and `check` compares against `@"vt.t.R.Marker"`.

- [ ] **Step 6: Run IR tests and verify they fail before lowering**

Run: `./gradlew test --tests pl.qus.wolin.ir.DowncastIrTest`
Expected: failures from unlowered AST nodes/unsupported parser.

- [ ] **Step 7: Implement AST, parser, and sema**

- Add the grammar change and AST nodes; update `AstBuilder.buildNamedInfix` / `buildTypeRhs`.
- Add target validation in `TypeChecker.checkExpr` for both nodes, setting `targetType` and `type`; use `Types.bool` for `IsCheck`.
- Update every AST walker/copy/folder for both nodes: `AstCopy`, `ConstEvaluator`, `ConstFolder`, `VTablePruner`, and the expression switches in `TypeChecker`, `StmtEmitter`, `GlobalInitEmitter`, `ModuleEmitter`.
- Keep sema diagnostics exactly as listed in Step 3/Global Constraints.

- [ ] **Step 8: Implement IR lowering**

- Add `IsCheck`/`AsCast` branches to `ExprEmitter.emit`; implement `emitIsCheck` and `emitAsCast` per spec section 7.
- For struct target `AsCast`, compare vtable offset `+2` with `vtableFor(structName, sourceTraitName)`, branch to failure block with `brk` + `unreachable`, and load data pointer from cell offset `+0` in the success block.
- For trait target `IsCheck` identity/supertrait, evaluate `value` once and return constant i1; for trait target `AsCast` same trait, return source cell; for supertrait, use `stmt.traitCellFor(e)` and `storeTraitRef(cell, targetType, value)`.
- Teach `structBase`/`lvaluePtr` about struct-typed `AsCast`.
- Update `StmtEmitter.allocateFrameSlots` and label/defer scope walkers for both nodes; allocate `traitCells` for trait-typed `AsCast`.
- Ensure `IsCheck`/`AsCast` do not change vtable emission or RTA.

- [ ] **Step 9: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.parser.DowncastGrammarTest --tests pl.qus.wolin.sema.DowncastTest --tests pl.qus.wolin.ir.DowncastIrTest --tests pl.qus.wolin.sema.TraitTest --tests pl.qus.wolin.ir.TraitIrTest`
Expected: PASS.

- [ ] **Step 10: Commit**

Commit message: `feat: add trait downcasting is and as`

---

### Task 2: Reference, Example, and VICE Integration Verification

**Files:**
- Modify: `reference/Traits.md`
- Modify: `reference/Semantic notes.md`
- Modify: `examples/traits.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`

**Interfaces:**
- No new code interfaces; uses `is` / `!is` / `as` from Task 1 and existing `runProgram` helper in `it/TraitTest.kt`.

- [ ] **Step 1: Add a VICE runtime test in `it/TraitTest.kt`**

Add `a trait downcast checks concrete types and reads and writes cast fields` with `runProgram`:

```kotlin
trait Shape { fun area(): ubyte }
struct Rect { var w: ubyte; var h: ubyte }
impl Rect : Shape { fun area(): ubyte { return this.w * this.h } }
struct Square { var side: ubyte }
impl Square : Shape { fun area(): ubyte { return this.side * this.side } }
var r: Rect
var sq: Square
fun main() {
    r.w = 3
    r.h = 4
    sq.side = 5
    var a: Shape = r
    var b: Shape = sq
    var out: ubyte^0x400 = 0
    if (a is Rect) {
        (a as Rect).w = 7
    }
    out = (a as Rect).area()
    if (b !is Rect) {
        out = out + (b as Square).side
    }
    while (true) {}
}
```

Assert `bytes[0].toInt() and 0xFF == 33`.

- [ ] **Step 2: Run the VICE test**

Run: `./gradlew test --tests pl.qus.wolin.it.TraitTest`
Expected: PASS (or note if SDK/xvfb is unavailable in the environment).

- [ ] **Step 3: Update reference docs**

- `reference/Traits.md`: remove the "Not supported: ... downcasting" and "There is no downcast syntax..." statements; add a **Downcasting** section documenting:
  - `s is S` / `s !is S` returns `bool` by comparing the trait cell vtable with `(S, T)`'s static vtable;
  - `s as S` faults (`brk`) on mismatch and yields a non-owning struct view usable for fields, methods, and struct parameters, not storage/returns;
  - same trait identity and supertrait upcast are static; subtrait and unrelated trait targets are rejected;
  - `as?` and smart casts are not supported.
- `reference/Semantic notes.md`: add diagnostics `Type test requires a trait value, not X`, `Type cast requires a trait value, not X`, `Type test target must be a trait or struct, not X`, `Type cast target must be a trait or struct, not X`, `Struct S does not implement trait T`, `Downcast from trait T to trait U is not supported`, `Trait U is not a supertrait of T`, and `Safe cast 'as?' is not supported (use 'is' and 'as')`.

- [ ] **Step 4: Update `examples/traits.kt`**

Add downcasting usage to `main()` after the existing trait values are populated, for example:

```kotlin
if (shapes[0] is Rect) {
    println("rect width=${(shapes[0] as Rect).w}")
}
if (shapes[1] !is Rect) {
    println("square side=${(shapes[1] as Square).side}")
}
```

Keep existing example behavior unchanged otherwise.

- [ ] **Step 5: Verify the example builds**

Run: `tools/wolin-build/target/release/wolin-build examples/traits.yml`
Expected: successful build with no compiler errors. (If the SDK wrapper is unavailable, record that limitation and rely on the IR/VICE tests.)

- [ ] **Step 6: Run focused tests after docs/examples**

Run: `./gradlew test --tests pl.qus.wolin.parser.DowncastGrammarTest --tests pl.qus.wolin.sema.DowncastTest --tests pl.qus.wolin.ir.DowncastIrTest --tests pl.qus.wolin.it.TraitTest`
Expected: PASS.

- [ ] **Step 7: Commit**

Commit message: `docs: document trait downcasting and update traits example`
