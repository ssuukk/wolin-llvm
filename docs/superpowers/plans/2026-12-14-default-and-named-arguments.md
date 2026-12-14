# Default Parameter Values & Named Arguments Implementation Plan

> **For agentic workers:** Follow TDD task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement Kotlin-style default parameter values and named arguments across the entire Wolin compiler (AST, AstBuilder, TypeChecker, IR emitters), verify with sema/IR/VICE tests, and debloat `stdlib/`.

**Architecture:** Call-site expansion with declaration-time type-checking. `Ast.Param` retains `defaultValue: Expr?`; `Ast.Call` retains `argNames` and `trailingLambdaCount`, and `TypeChecker` populates `argMapping`, `defaultArgs`, `defaultOwnerPrefix`, and `defaultParamNames`. `ExprEmitter` evaluates explicit arguments in call-site order, then omitted defaults in parameter declaration order inside the declaring file's module/parameter scope, leaving mangling, vtables, and ROM/external ABIs untouched.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), ANTLR Kotlin grammar (already parses parameter defaults and named arguments), LLVM-MOS SDK, VICE (`x64sc`), JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-14-default-and-named-arguments-design.md`

## Global Constraints

- Keep `Mangler` unchanged (zero new wrapper symbols or vtable slots).
- Preserve all existing diagnostics for non-defaulted / positional-only calls so existing tests stay green.
- Every task follows red-green-refactor (failing tests first where applicable, run focused tests after every task).
- Measure `.prg` sizes before and after stdlib debloating.

## Review Focus

- Cross-file defaults referencing `private`/`internal` constants, globals, or functions of the declaring file: `ModuleEmitter` must emit `external global` and `declare` for them.
- Default expression referencing an earlier parameter when the caller passes a side-effecting expression (`f(inc())` where `fun f(a: ubyte, b: ubyte = a + 1)`): `inc()` must run ONCE, not twice.
- Named-argument call-site evaluation order (`f(b = first(), a = second())`): `first()` runs before `second()`, while `a` receives `second()` and `b` receives `first()`.
- Nested calls to the same defaulted function (`f(f())`) when defaults allocate trait cells / closures / string templates: `SlotFrame.defaultChildren` must give each call site independent allocas.
- Trait defaults called both dynamically (`t.draw(5)`) and statically (`rect.draw(5)`), including when the impl renamed parameters.
- Interrupt heap safety: omitting a heap-allocating default inside `interrupt fun` must be rejected; passing an explicit non-allocating argument must be accepted.
- Trailing lambda binding with defaulted earlier parameters (`repeat { ... }` for `fun repeat(n: ubyte = 1, body: () -> unit)`).

---

### Task 1: AST, AstBuilder, and AstCopy Support

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`Param`, `FunDecl`, `Call`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`buildParam`, `buildCallSuffix`, spread operator rejection, intrinsic named-arg rejection)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt` (`substituteFunDecl`, `copyExpr` for `Call`, export `copyExpr` if needed)
- Modify: `src/test/kotlin/pl/qus/wolin/sema/UnsupportedTest.kt` (pin spread operator rejection)

- [ ] Add `defaultValue: Expr? = null` and `var defaultTraitTarget: WolinType? = null` to `Ast.Param`.
- [ ] Add `var defaultSourceDecl: FunDecl? = null` to `Ast.FunDecl`.
- [ ] Add `argNames: List<String?> = emptyList()`, `trailingLambdaCount: Int = 0`, and sema fields (`argMapping`, `defaultArgs`, `defaultOwnerPrefix`, `defaultParamNames`) to `Ast.Call`.
- [ ] Update `AstBuilder.buildParam` to parse `ctx.expression()?.let { buildExpression(it) }`.
- [ ] Update `AstBuilder.buildCallSuffix` to reject `*` spread operator, reject named args on compiler intrinsics, and capture `argNames` + `trailingLambdaCount` on `Call`.
- [ ] Update `AstCopy.kt` to copy `Param.defaultValue`, `Call.argNames`, and `Call.trailingLambdaCount`.
- [ ] Run `./gradlew test --tests pl.qus.wolin.sema.UnsupportedTest`.

---

### Task 2: Semantic Analysis — Default Declaration Checking, Named Binding, Overloads, Traits, Generics, and Interrupt Safety

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/DefaultAndNamedArgsTest.kt`

- [ ] Write comprehensive failing sema tests in `DefaultAndNamedArgsTest.kt` covering:
  - Positional trailing defaults, non-trailing defaults via named args, all-defaulted calls.
  - Named argument reordering, duplicate param error, unknown param error, positional-after-named error, missing required param error.
  - Trailing lambda with named args and with defaulted earlier params (`repeat { ... }`).
  - General default expressions: literals, `const val`, enum entries, globals, function calls, earlier-parameter refs (`b = a + 1`, `c = a + b`), self/forward param ref rejection, `this` in inherent method default, `this` rejected in trait method default.
  - Cross-file defaults referencing `private`/`internal` constants/globals/functions in declaring file.
  - Invalid parameter defaults: `out`, `var` struct, `T^` view, overriding trait impl method, `return`/`break`/`continue` in default.
  - Overload resolution: exact vs defaulted tie-break, ambiguous defaulted overloads, disambiguation by parameter name, contextual int literal fit with defaults.
  - Trait defaults (dynamic + static call, parameter renaming in impl, supertrait inheritance).
  - Generic function defaults (`fun <T> f(x: T, sz: uword = sizeOf<T>())`) and higher-order `inline fun` defaults.
  - ROM fixed-address & `external fun` defaults.
  - Indirect `uword` / function-value calls rejecting named args.
  - Interrupt heap safety (default calling `heapAlloc` rejected when omitted, accepted when overridden).
- [ ] Implement declaration-time default validation & lazy+sweep `ensureParamDefaultsChecked(fn)` in `TypeChecker.kt`.
- [ ] Implement `bindCallArguments` and update `checkCallArguments`, `resolveOverload`, `checkCallArgs`, `effectiveMethods`, `checkTraitDecl`, and `checkInterruptHeapSafety`.
- [ ] Run `./gradlew test --tests pl.qus.wolin.sema.DefaultAndNamedArgsTest --tests pl.qus.wolin.sema.OverloadTest --tests pl.qus.wolin.sema.TraitTest`.

---

### Task 3: IR Emission — Call-Site Defaults, Reordering, Cross-File Decls, and Frame Slots

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`SlotFrame.defaultChildren`, `allocateFrameSlots`, `collectLabelNamesInExpr`, `collectLabelDeferScopesInExpr`, helper `withDefaultEvalScope`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`emitCall`, `emitInlinedHigherOrderCall`, helper `resolveAndEmitCallArgs`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (`collectVarRefs`, `usesStackExpr`, `containsReturnInExpr`)
- Create: `src/test/kotlin/pl/qus/wolin/ir/DefaultAndNamedArgsIrTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/DefaultAndNamedArgsItTest.kt`

- [ ] Write failing IR tests in `DefaultAndNamedArgsIrTest.kt` verifying:
  - Single mangled function emitted (no extra wrappers).
  - Default constant arguments passed directly at call site.
  - Named argument reordering passes arguments in parameter order.
  - Cross-file default referencing private global & private helper emits `external global` and `declare`.
  - Earlier-parameter default (`b = a + 1`) evaluates caller expression once.
  - Trait method default works for both static and dynamic calls.
  - ROM fixed-address function with defaults emits proper register setup.
- [ ] Implement IR changes in `StmtEmitter.kt`, `ExprEmitter.kt`, `ModuleEmitter.kt`.
- [ ] Write VICE 6502 execution integration tests in `DefaultAndNamedArgsItTest.kt` verifying runtime values on real 6502 CPU:
  - Positional defaults, named argument reordering with side-effect evaluation order check.
  - Earlier-parameter default (`b = a + 1`, `c = b * 2`) with side-effecting first arg (verifies evaluated exactly once!).
  - Nested `f(f())` calls, struct/trait coercion defaults, inherent method default using `this`, trait default via dynamic dispatch & concrete struct, cross-file private helper default, generic `sizeOf<T>()` default, higher-order `inline fun` with trailing lambda and defaulted param, ROM `membot()`/`plot()` with defaults.
- [ ] Run `./gradlew test --tests pl.qus.wolin.ir.DefaultAndNamedArgsIrTest --tests pl.qus.wolin.it.DefaultAndNamedArgsItTest`.

---

### Task 4: Stdlib Consolidation, Debloating, Examples, and Reference Docs

**Files:**
- Modify: `stdlib/c64/io/meatloaf.kt`
- Modify: `stdlib/c64/io/file.kt`
- Modify: `stdlib/c64/io/stream.kt`
- Modify: `stdlib/c64/kernal.kt`
- Modify: `stdlib/wolin/string.kt`
- Modify: `stdlib/wolin/screen.kt`
- Modify: `stdlib/c64/hires.kt`
- Modify: `stdlib/c64/ultimate.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/IoLibTest.kt` (and any other affected tests)
- Modify: `examples/io_streams.kt`, `examples/openai_client.kt`, `examples/hires.kt`, `examples/pinball/main.kt` (where applicable)
- Modify: `reference/Functions.md`, `reference/Traits.md`, `reference/Stdlib.md`

- [ ] Apply stdlib consolidations and defaults listed in Spec §6.
- [ ] Update affected tests and examples (plus add stdlib tests exercising the new defaults like `strLen("abc")`, `f.open(..., lfn = 0)`, `http.header(..., append = true)`, `writeLine(ms, "xy", crLf = true)`, `membot()`, `hiresInit()`, `println()`).
- [ ] Rebuild examples with `wolin-build` and compare before/after `.prg` sizes!
- [ ] Update `reference/Functions.md`, `reference/Traits.md`, and `reference/Stdlib.md`.

---

### Task 5: Full Verification & Final Review

- [ ] Run full `./gradlew test` (all sema, IR, driver, and VICE integration tests).
- [ ] Rebuild all examples in `examples/` to ensure every example compiles cleanly.
- [ ] Inspect `git diff --stat` and review all changes against the Review Focus checklist.
