# `const val` and property modifiers Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make `const val` a real compile-time constant — no storage, the literal inlined at every use — and reject every other property modifier by name instead of ignoring it.

**Architecture:** The AST builder reads the property modifier list for the first time: `const` sets `isConst` and the builder folds the literal into a `ConstValue`; any other modifier is an `Unsupported construct`. The checker re-validates the same rules and rejects assignment and increment. The emitter inlines a constant's value at every use site, and the module, init and statement emitters skip constants, so a constant costs no RAM.

**Tech Stack:** Kotlin 21, ANTLR 4.13 (Kotlin grammar), hand-rolled LLVM-IR text, LLVM-MOS, JUnit 5, VICE (`x64sc`) for integration tests.

**Spec:** `docs/superpowers/specs/2026-11-28-const-val-and-property-modifiers-design.md`

## Global Constraints

- Syntax: `const val NAME[: type] = <literal>`, at file scope and in a function body. No grammar change: the Kotlin grammar already has `propertyModifier: CONST`.
- The value lives in **no memory and on no stack**: no global slot, no local `alloca`, no init-function store.
- The initialiser must be a **literal**: an integer, a character, a boolean, a real, or a negated integer or real. `const val B = A + 1` is rejected.
- The declared type must be a scalar: `ubyte`, `byte`, `uword`, `word`, `bool`, `float`. Without a declared type the type is inferred from the literal.
- A constant cannot be assigned to, incremented or decremented.
- Every other property modifier is rejected by name, and an annotation on a property is rejected.
- Exact diagnostics: `A const declaration must be a val`, `A const declaration cannot have a fixed address`, `A const declaration must have a scalar type`, `A const declaration must be initialised with a literal`, `A const declaration's type must match its value`, `Cannot increment a constant X`, `Cannot decrement a constant X`, `Unsupported construct: property modifier '<kw>'`, `Unsupported construct: annotation`.
- Full test command: `./gradlew test` (integration tests need `x64sc` and `xvfb-run` on `PATH`).

## Review Focus

1. A constant must have **no storage** in the IR: no global line, no `alloca`, no init store. → Task 4, IR test.
2. A constant used across **two files** must inline, not leave an undefined global. → Task 5, two-module test.
3. A constant in a **global initialiser** must fold to static data. → Task 4, IR test.
4. Every rejected property modifier must be **named** in the message, and the catalogue must be pinned by `UnsupportedTest`. → Task 2.
5. A constant must not be assignable or incrementable. → Task 3, sema test.
6. A constant of the **wrong type** must be `Value out of range`, the same as an ordinary declaration. → Task 3, sema test.

---

### Task 1: The AST carries the constant

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Scope.kt`

**Interfaces:**
- Consumes: nothing.
- Produces: `Ast.GlobalDecl.isConst: Boolean = false`, `Ast.LocalDecl.isConst: Boolean = false`, `Ast.LocalDecl.constValue: ConstValue? = null`; `Symbol.DataSymbol.constValue: ConstValue? = null`.

- [ ] **Step 1: Add the fields**

`GlobalDecl` and `LocalDecl` each gain `isConst`. `LocalDecl` gains `constValue`; `GlobalDecl` already has one.

`Symbol.DataSymbol` gains `constValue: ConstValue? = null` — the compile-time value of a `const` declaration, or null for an ordinary variable. It mirrors the existing `enumValue: Int?` field.

- [ ] **Step 2: Verify the build**

```bash
./gradlew compileKotlin
```

---

### Task 2: The builder reads the modifier list

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/UnsupportedTest.kt` (extend)

**Interfaces:**
- Consumes: `GlobalDecl.isConst`, `LocalDecl.isConst`, `LocalDecl.constValue` from Task 1.
- Produces: `AstBuilder.checkPropertyModifiers(ctx): Boolean`; `unsupported("property modifier '$kw'")`; `unsupported("annotation")`.

- [ ] **Step 1: Write the failing test**

Add to `UnsupportedTest.kt`:

```kotlin
@Test fun `the lateinit property modifier is rejected`() {
    assertRejected("fun f() { lateinit var x: ubyte }")
}

@Test fun `the visibility property modifiers are rejected`() {
    assertRejected("fun f() { public val x: ubyte = 1 }")
    assertRejected("fun f() { private val x: ubyte = 1 }")
}
```

- [ ] **Step 2: Run it and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.UnsupportedTest'
```

The test fails: the modifiers are ignored, so nothing is rejected.

- [ ] **Step 3: Read the modifier list**

`buildGlobal` and `buildLocal` call `checkPropertyModifiers(ctx)`. It walks `ctx.modifierList()`: an annotation is `unsupported("annotation")`; `const` sets the flag; any other modifier is `unsupported("property modifier '$kw'")` with the keyword's own text.

- [ ] **Step 4: Verify**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.UnsupportedTest'
```

Now green. Extend the test with the rest of the catalogue: `final`, `override`, `abstract`, `protected`, `internal`, `sealed`, `data`, `inner`, `in`, `out`, `vararg`, `reified`, `noinline`, `crossinline`, and an annotation on a property.

---

### Task 3: The builder folds the value; the checker validates it

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/ConstTest.kt`

**Interfaces:**
- Consumes: `isConst` from Task 1.
- Produces: `AstBuilder.constInit(...)`, `AstBuilder.literalConst(...)`; `TypeChecker` rejects assignment and increment on a constant.

- [ ] **Step 1: Write the failing test**

Create `ConstTest.kt`:

```kotlin
package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConstTest {
    @Test fun `a const global carries its folded value`() {
        val program = check("const val MAX: ubyte = 5")
        assertEquals(5, program.globals.single().constValue?.let { (it as ConstValue.IntValue).value })
    }

    @Test fun `a const cannot be assigned`() {
        assertFailsWith<SemaException> { check("fun f() { const val X: ubyte = 5\n X = 6 }") }
    }
}
```

- [ ] **Step 2: Run it and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstTest'
```

- [ ] **Step 3: Fold the value in the builder**

`checkConstDeclaration` runs the checks: the declaration must be a `val` (`A const declaration must be a val`), must not have a fixed address (`A const declaration cannot have a fixed address`), must have a scalar type (`A const declaration must have a scalar type`), and must be initialised with a literal (`A const declaration must be initialised with a literal`). The literal's kind must match the type (`A const declaration's type must match its value`) and the value must fit it (`Value out of range`).

The folded value and the inferred type go on the declaration: `global.type`, `global.constValue`, `local.type`, `local.constValue`.

`smallestType` and `fits` move from `TypeChecker` to `Types.kt` as internal functions, so the builder and the checker share one definition.

- [ ] **Step 4: Reject assignment and increment**

`checkAssign` rejects a constant with the existing `Cannot assign to val X`. `checkUnary` rejects `++` and `--` with `Cannot increment a constant X` and `Cannot decrement a constant X`.

- [ ] **Step 5: Verify**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstTest'
```

---

### Task 4: The emitter inlines the value and gives it no storage

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Create: `src/test/kotlin/pl/qus/wolin/ir/ConstIrTest.kt`

**Interfaces:**
- Consumes: `Symbol.DataSymbol.constValue` from Task 1.
- Produces: no new public API.

- [ ] **Step 1: Write the failing test**

Create `ConstIrTest.kt`:

```kotlin
package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.it.emitIr
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConstIrTest {
    @Test fun `a constant is inlined and has no storage`() {
        val ir = emitIr("const val MAX: ubyte = 5\nfun main() { var x: ubyte = MAX\n while (true) {} }")
        assertTrue(ir.contains("store i8 5"), ir)
        assertFalse(ir.contains("MAX"), ir)
    }
}
```

- [ ] **Step 2: Run it and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.ir.ConstIrTest'
```

- [ ] **Step 3: Inline at the use site**

`ExprEmitter.emitVarRef` inlines a symbol's `constValue` through `ConstValue.spelling`, next to the existing enum-entry inline.

- [ ] **Step 4: Give it no storage**

`ModuleEmitter.emitGlobals` and `emitForeignGlobals` skip a constant. `GlobalInitEmitter.emitFile` skips a constant, and `referencesAnotherEntity` treats a reference to a constant as a literal, so a global initialised from a constant is static data. `StmtEmitter.startFunction` allocates no slot for a constant local, and `emitLocalDecl` returns before declaring one.

- [ ] **Step 5: Verify**

```bash
./gradlew test --tests 'pl.qus.wolin.ir.ConstIrTest'
```

---

### Task 5: Two files, and the real machine

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/ConstTest.kt`

**Interfaces:**
- Consumes: `Symbol.DataSymbol.constValue` from Task 1.
- Produces: no new public API.

- [ ] **Step 1: Write the failing test**

Create `it/ConstTest.kt`: compile a two-module program — a library file with a constant, an app file that imports it and uses it — run it under VICE, and read the value back from memory.

- [ ] **Step 2: Run it and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.it.ConstTest'
```

- [ ] **Step 3: Resolve imported constants**

`ImportResolver` carries a constant's value onto the resolved symbol, and the checker's `constSoFar` map picks up a same-package constant of another file from the declaration the builder already filled in.

- [ ] **Step 4: Verify**

```bash
./gradlew test --tests 'pl.qus.wolin.it.ConstTest'
```

---

### Task 6: The docs

**Files:**
- Modify: `../../../reference/REFERENCE.md`
- Modify: `README.md`
- Modify: `TODO.md`

**Interfaces:**
- Consumes: everything above.
- Produces: no code.

- [ ] **Step 1: REFERENCE.md**

Add `const val` to the declarations block, a "Constants" section with the type rules and the visibility rules, and the new diagnostics to the diagnostics table.

- [ ] **Step 2: README.md**

Mention the new example in the examples list.

- [ ] **Step 3: TODO.md**

Tick the property-modifier item and link the design.

- [ ] **Step 4: The example**

Add `examples/constants.wtk`, and build it:

```bash
make examples/constants.prg
```

- [ ] **Step 5: The full suite**

```bash
./gradlew test
```
