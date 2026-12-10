# Generic Trait Bounds Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Accept `fun <T : Trait>` bounds, resolve them at declaration, enforce them at every instantiation, and leave monomorphised body checking to the existing pipeline.

**Architecture:** A bound is a property of the generic template, not of the generated code. `AstBuilder` retains the bound type on `FunDecl`; `validateGenericTemplate` resolves it to a trait when the declaring file is checked; `instantiateGenericFun` rejects a type argument that is not assignable to the bound. The body is still checked only inside the existing monomorphisation (`substituteFunDecl` → `checkFunction`), so a struct instantiation resolves the bound's methods to direct calls and a trait instantiation resolves them through the vtable, with no IR changes.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), ANTLR grammar (already accepts bounds), JUnit 5, the repo's `CompilerPipeline.compileToIr` and `TypeChecker` test harnesses.

**Spec:** `docs/superpowers/specs/2026-12-10-generic-trait-bounds-design.md`

## Global Constraints

- Run Gradle with `--no-daemon`; the resident daemon hangs in this environment.
- Do not change code generation: no new runtime metadata, no vtable changes, no emitted bound checks.
- Unbounded generic functions must behave exactly as today, including explicit type arguments at every call.
- Only one bound per type parameter, and only a trait may be a bound.
- The worktree is dirty with the user's unrelated restructuring; commit only the files listed in each task.

## Review Focus

- `f<ubyte>` for `T : Shape`: must be a clear "does not satisfy bound" error, not a crash or a struct lookup failure.
- `f<Shape>` (the bound trait itself) and `f<SubTrait>`: must be accepted; equality and subtyping both satisfy.
- Bound naming an imported trait, and a type argument declared in another file: must resolve; no stale scope from the declaring file's checker state.
- A bounded template that is never instantiated: declaration-time resolution must still reject a struct bound and an unknown bound.
- A nested generic call with a type-parameter argument (`inner<T>` inside a bounded generic): substitution must happen before the inner bound check, so the concrete type is checked.

---

### Task 1: Parse and resolve bounds at declaration

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`FunDecl`, near `typeParams`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`typeParams` loop, ~line 346)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`validateGenericTemplate`, ~line 2078)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GenericBoundTest.kt` (create)

**Interfaces:**
- Produces: `Ast.FunDecl.typeBounds: Map<String, WolinType> = emptyMap()`, keyed by the type-parameter name.
- Produces: `validateGenericTemplate` resolves each bound with `resolveType` and throws unless the result is `TypeKind.TRAIT`.

- [ ] **Step 1: Write the failing tests**

```kotlin
package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

class GenericBoundTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    private fun rejects(src: String, fragment: String) {
        val e = assertThrows<SemaException> { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `accepts a bounded type parameter`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "fun <T : Shape> unused(x: T) { }\n" +
                "fun main() { }"
        )
    }

    @Test fun `rejects a struct bound`() {
        rejects(
            "struct R { var w: ubyte }\n" +
                "fun <T : R> unused(x: T) { }\n" +
                "fun main() { }",
            "must be a trait"
        )
    }

    @Test fun `rejects an unknown bound`() {
        rejects(
            "fun <T : Nope> unused(x: T) { }\n" +
                "fun main() { }",
            "Unknown struct"
        )
    }
}
```

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.GenericBoundTest"`
Expected: FAIL, first test fails with `Generic type parameter bounds are not supported yet`.

- [ ] **Step 3: Implement parsing and declaration resolution**

In `AstBuilder`, keep rejecting type-parameter modifiers, and replace the bound rejection with building the bound:

```kotlin
val typeBounds = LinkedHashMap<String, WolinType>()
...
val tpName = tp.simpleIdentifier().text
tp.type()?.let { typeBounds[tpName] = buildType(it).type }
```

Pass `typeBounds = typeBounds` to the `FunDecl` constructor. In `Ast.FunDecl` add:

```kotlin
/** Bounds on [typeParams] (`fun <T : Shape>`), keyed by parameter name. */
val typeBounds: Map<String, WolinType> = emptyMap(),
```

In `TypeChecker.validateGenericTemplate`, after the existing checks:

```kotlin
fn.typeParams.forEach { name ->
    val bound = fn.typeBounds[name] ?: return@forEach
    resolveType(bound)
    if (bound.kind != TypeKind.TRAIT) {
        throw SemaException("Bound of type parameter $name must be a trait, not $bound")
    }
}
```

- [ ] **Step 4: Run the tests and verify they pass**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.GenericBoundTest"`
Expected: PASS (3 tests).

- [ ] **Step 5: Commit**

Commit only: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`, `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`, `src/test/kotlin/pl/qus/wolin/sema/GenericBoundTest.kt`, `docs/superpowers/specs/2026-12-10-generic-trait-bounds-design.md`, `docs/superpowers/plans/2026-12-10-generic-trait-bounds.md`.

Commit message: `feat(sema): parse and resolve generic trait bounds`

### Task 2: Enforce bounds at instantiation

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`instantiateGenericFun`, ~line 2093)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GenericBoundTest.kt`

**Interfaces:**
- Consumes: `FunDecl.typeBounds` from Task 1.
- Consumes: private `isAssignable(source, target)`, already used for trait parameters.

- [ ] **Step 1: Write the failing tests**

Add to `GenericBoundTest`:

```kotlin
    @Test fun `accepts a struct that implements the bound`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = areaOf<R>(r); while (true) {} }"
        )
    }

    @Test fun `accepts the bound trait itself and a subtrait as type arguments`() {
        check(
            "trait A { fun f(): ubyte }\n" +
                "trait B : A { }\n" +
                "fun <T : A> call(x: T): ubyte { return x.f() }\n" +
                "var b: B\n" +
                "fun main() { val n: ubyte = call<B>(b); while (true) {} }"
        )
    }

    @Test fun `rejects a struct that does not implement the bound`() {
        rejects(
            "trait Shape { fun area(): uword }\n" +
                "struct Other { var w: ubyte }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "var o: Other\n" +
                "fun main() { areaOf<Other>(o); while (true) {} }",
            "does not satisfy bound"
        )
    }

    @Test fun `rejects a scalar type argument for a trait bound`() {
        rejects(
            "trait Shape { fun area(): uword }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "fun main() { val n: ubyte = 1; areaOf<ubyte>(n); while (true) {} }",
            "does not satisfy bound"
        )
    }
```

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.GenericBoundTest"`
Expected: the four new tests fail; the two rejection tests fail on a missing/other message and the two acceptance tests fail inside body checking, not on bounds.

- [ ] **Step 3: Enforce the bound in `instantiateGenericFun`**

After `resolvedArgs` is built and before the cache key lookup:

```kotlin
template.typeParams.forEachIndexed { index, name ->
    val bound = template.typeBounds[name] ?: return@forEachIndexed
    val arg = resolvedArgs[index]
    if (!isAssignable(arg, bound)) {
        throw SemaException(
            "Type argument $arg does not satisfy bound $bound of type parameter $name",
            line,
        )
    }
}
```

- [ ] **Step 4: Run the tests and verify they pass**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.GenericBoundTest"`
Expected: PASS (7 tests).

- [ ] **Step 5: Commit**

Commit only: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`, `src/test/kotlin/pl/qus/wolin/sema/GenericBoundTest.kt`.

Commit message: `feat(sema): enforce generic trait bounds at instantiation`

### Task 3: Bound method calls and static dispatch

**Files:**
- Test: `src/test/kotlin/pl/qus/wolin/sema/GenericBoundTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/GenericBoundIrTest.kt` (create)

**Interfaces:**
- Consumes: monomorphisation from Task 2; no production change expected in this task.

- [ ] **Step 1: Write the failing tests**

Add to `GenericBoundTest`:

```kotlin
    @Test fun `a bounded T calls the bound method after monomorphisation`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "fun <T : Shape> twice(s: T): uword { return s.area() * 2 }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = twice<R>(r); while (true) {} }"
        )
    }

    @Test fun `a bounded T view calls the bound method after monomorphisation`() {
        check(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "fun <T : Shape> twice(var s: T^): uword { return s.area() * 2 }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = twice<R>(r); while (true) {} }"
        )
    }
```

Create the IR test:

```kotlin
package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenericBoundIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `a struct instantiation calls the bound method directly without a vtable`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = areaOf<R>(r); while (true) {} }"
        )
        val mono = out.substringAfter("define i16 @\"t.areaOf\$G_S1_R\$\"", "")
            .substringBefore("\n}", "")
        assertTrue(mono.isNotEmpty(), out)
        assertTrue(mono.contains("R.area"), mono)
        assertFalse(mono.contains("vtable"), mono)
    }
}
```

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.GenericBoundTest" --tests "pl.qus.wolin.ir.GenericBoundIrTest"`
Expected: FAIL on the IR assertion if the mangled symbol differs; the sema tests must pass once Task 2 is in place. If the IR symbol name is merely different, correct the test's substring to the emitted name — do not change production code.

- [ ] **Step 3: No production change unless a test shows a defect**

If a sema test fails, the defect is in bound-aware body resolution: fix Task 2's enforcement or the monomorphised-body path, never the test. Report any production change in the ledger.

- [ ] **Step 4: Run the tests and verify they pass**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.GenericBoundTest" --tests "pl.qus.wolin.ir.GenericBoundIrTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

Commit only: the two test files listed. Commit message: `test: cover bounded generic dispatch and views`

### Task 4: Docs, TODO, and example

**Files:**
- Modify: `reference/Functions.md` (generic functions section, ~line 21)
- Modify: `reference/Traits.md` (`Trait methods on a concrete receiver`, ~line 102)
- Modify: `TODO.md` (generic trait bounds item, ~line 29)
- Modify: `examples/traits.wtk` (add one bounded generic and one call)
- Modify: `examples/traits.prg` (rebuilt output)

- [ ] **Step 1: Update the reference**

In `reference/Functions.md`, replace the sentence saying bounded parameters are rejected with: bounded type parameters are accepted, the bound must be a trait, every explicit type argument must be the trait, a struct implementing it, or a subtrait; the monomorphised body then calls the bound's methods directly for a struct and through the vtable for a trait. Keep the "no inference" and "explicit arguments" rules.

In `reference/Traits.md`, add one bullet to `Trait methods on a concrete receiver`: a bounded type parameter `fun <T : Shape>` keeps the concrete argument type, so the monomorphised body's calls are static, while `x: Shape` takes a cell and dispatches through the vtable.

In `TODO.md`, mark the generic trait bounds item done and replace its stale claim ("the analyser has no type parameters at all") with the shipped behavior.

- [ ] **Step 2: Extend the example**

In `examples/traits.wtk`, add next to the other functions:

```kotlin
// A bounded type parameter: the bound gives `s` the Shape methods, and the
// instantiation with `Rect` keeps the concrete type, so the call is static.
fun <T : Shape> staticArea(s: T): uword { return s.area() }
```

and in `main`, after the existing `param area=` line:

```kotlin
    println("bounded area=${staticArea<Rect>(rect)}")
```

- [ ] **Step 3: Verify the example compiles**

Run: `./gradlew --no-daemon clean test --tests "pl.qus.wolin.sema.GenericBoundTest"` is not needed here; build the example directly:

```
java -cp "$(./gradlew --no-daemon -q printClasspath)" pl.qus.wolin.driver.MainKt \
  stdlib/c64/kernal.wtk stdlib/c64/petscii.wtk stdlib/c64/vic.wtk stdlib/c64/cia.wtk \
  stdlib/wolin/screen.wtk stdlib/wolin/mem.wtk stdlib/wolin/input.wtk \
  stdlib/wolin/string.wtk stdlib/wolin/io.wtk \
  examples/traits.wtk -o examples/traits.prg
```

Expected: exit 0 and a non-empty `examples/traits.prg`.

- [ ] **Step 4: Commit**

Commit only: `reference/Functions.md`, `reference/Traits.md`, `TODO.md`, `examples/traits.wtk`, `examples/traits.prg`.

Commit message: `docs: document generic trait bounds and add example`

### Task 5: Full regression and final review

**Files:** none.

- [ ] **Step 1: Run the full suite**

Run: `./gradlew --no-daemon test`
Expected: PASS, no failures. Report any pre-existing failure by name instead of fixing it.

- [ ] **Step 2: Fresh review**

Dispatch `superpowers:requesting-code-review`'s `code-reviewer.md` on the branch diff with the spec and this plan. Re-grade Critical/Important findings, fix them in one pass with a failing test first, then rerun the full suite.

---

## Self-review

- Spec goals covered: parse (Task 1), reject non-trait and unknown bounds (Task 1), instantiation check (Task 2), body calls and static dispatch (Task 3), docs and example (Task 4).
- Non-goals left untouched: no inference, no multiple bounds, no generic structs/traits, no method type arguments.
- Interfaces consistent: `typeBounds` is consumed only by `validateGenericTemplate` and `instantiateGenericFun`.
- Review Focus items each map to a task test: scalar arg (Task 2), trait and subtrait args (Task 2), unknown/struct bound (Task 1), cross-file resolution (Task 4 example and Task 2 struct test), nested generic (Task 3 note; needs a test only if the simple path fails).
