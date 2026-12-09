# `const val` Arrays and Computed Elements Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Support file-scope `const val` arrays (emitted as LLVM `constant` in `.rodata` with element writes rejected) and compile-time computed array initialisers `{ i -> ... }` (usable on `const val` and global `var`/`val` arrays), then replace the hardcoded tables in `stdlib/c64/hires_tables.wtk` with computed `const val` declarations.

**Architecture:** `AstBuilder` accepts file-scope `const val` declarations whose declared type is an array and defers element-type validation and folding to `TypeChecker`. `TypeChecker` type-checks `{ i -> ... }` generator lambdas against `(indexType) -> elementType` and delegates compile-time evaluation to a new `ConstEvaluator` that shares 8/16-bit wrapping, signedness, comparison, and conversion primitives with `ConstFolder`. `ModuleEmitter`, `StmtEmitter`, and `ExprEmitter` give `const val` arrays `.rodata` storage (`constant` / `external constant`) instead of inlining or skipping them, while `TypeChecker` rejects writes and increments on `const val` array elements and `ConstFolder` folds constant-index lookups into `ConstValue.ArrayValue`.

**Tech Stack:** Kotlin 21, ANTLR 4.13 (Kotlin grammar — no changes), hand-rolled LLVM-IR text, LLVM-MOS, JUnit 5, VICE (`x64sc`) for integration tests.

**Spec:** `docs/superpowers/specs/2026-12-04-const-val-computed-arrays-design.md`

---

## Global Constraints

- **No grammar change:** `{ i -> ... }` already parses as `functionLiteral` in `src/main/antlr/KotlinParser.g4`.
- **File scope only for `const val` arrays:** local `const val` inside functions remains scalar-only (`A const declaration must have a scalar type`).
- **Scalar `const val` stays literal-only:** do not relax `literalConst` for scalar `const val` in this plan.
- **No runtime function calls in generators:** `Call` inside a generator body is a compile error.
- **Shared scalar evaluation rules:** `ConstFolder` and `ConstEvaluator` must share the exact same 8/16-bit two's-complement wrapping, signedness, shift-count masking, and conversion logic (`ConstOps.kt`) rather than duplicating them.
- **Immutability boundary:** `val a: ubyte[4]` keeps mutable elements (`ValTest`); `const val a: ubyte[4] = ...` rejects element assignment and `++`/`--` (`Cannot assign to constant a`, `Cannot increment a constant a`, `Cannot decrement a constant a`).
- **Full test command:** `./gradlew test` (integration tests require `x64sc` and `xvfb-run` on `PATH`; unit + IR tests run with `./gradlew test --tests 'pl.qus.wolin.sema.*' --tests 'pl.qus.wolin.ir.*'`).

## Review Focus

1. **No duplicated arithmetic/conversion logic:** `ConstFolder` and `ConstEvaluator` share `ConstOps`. → Task 2.
2. **Contextual literal typing in generator tail:** `{ y -> 0 }` and `{ y -> if (y < 4) 1 else 2 }` on a `uword[...]` array must infer `uword` for literals without failing `Attempt reassign uword ubyte`. → Task 4.
3. **Storage vs inlining split for `const val` arrays:** `ModuleEmitter` emits `constant [N x T]` and `external constant [N x T]`; `StmtEmitter` registers `VarStorage.Global`; `ExprEmitter` returns `@name` ptr (does not try to inline an `ArrayValue`); `GlobalInitEmitter` still skips `g.isConst`. → Task 5.
4. **Immutability preserves `val` array behaviour:** `val` arrays stay writable (`ValTest`), while `const val` arrays reject `arr[i] = x` and `arr[i]++` / `arr[i]--`. → Task 4.
5. **Runaway loop protection:** `while (true) {}` inside `{ i -> ... }` fails fast with `Compile-time evaluation step limit exceeded in array generator`. → Task 3.
6. **Hi-res table equivalence:** `stdlib/c64/hires_tables.wtk` uses `const val` computed tables and `HiresTest` passes on the real 6502 emulator. → Task 6.

---

### Task 1: Allow file-scope `const val` array declarations in `AstBuilder` and track `isConst` on `Symbol.DataSymbol`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Scope.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (pass `isConst` to `DataSymbol`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/ConstArrayTest.kt` (create)

**Interfaces:**
- Consumes: existing `GlobalDecl.isConst`, `LocalDecl.isConst`, `ConstInit`.
- Produces: `Symbol.DataSymbol.isConst: Boolean = false`; `AstBuilder.buildGlobal` accepts `const val` with an array `declaredType`, enforcing `isVal`, `location == null`, and `init != null`, while `buildLocal` keeps `const val` scalar-only.

- [ ] **Step 1: Write the failing sema tests**

Create `src/test/kotlin/pl/qus/wolin/sema/ConstArrayTest.kt` with initial declaration validation tests:

```kotlin
package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConstArrayTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException>("should reject: $src") { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `const val array with literal list is accepted`() {
        val program = check("const val A: ubyte[4] = [1, 2, 3]\nfun main() {}")
        val global = program.globals.single()
        assertTrue(global.isConst)
        assertEquals(3, (global.constValue as ConstValue.ArrayValue).elements.size)
    }

    @Test fun `const val array with string initialiser is accepted`() {
        val program = check("const val S: ubyte[8] = \"HI\"\nfun main() {}")
        assertTrue(program.globals.single().isConst)
    }

    @Test fun `const var array is rejected`() {
        assertRejected("const var A: ubyte[4] = [1]\nfun main() {}", "A const declaration must be a val")
    }

    @Test fun `const val array at fixed address is rejected`() {
        assertRejected("const val A: ubyte[4]^0x3000 = [1]\nfun main() {}", "A const declaration cannot have a fixed address")
    }

    @Test fun `const val array without initialiser is rejected`() {
        assertRejected("const val A: ubyte[4]\nfun main() {}", "A const array must have an initialiser")
    }

    @Test fun `local const val array is rejected`() {
        assertRejected("fun main() { const val A: ubyte[4] = [1] }", "A const declaration must have a scalar type")
    }
}
```

- [ ] **Step 2: Run the tests and watch them fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstArrayTest'
```

Expected: FAIL — `AstBuilder.constInit` rejects `ubyte[4]` with `A const declaration must have a scalar type`.

- [ ] **Step 3: Add `isConst` to `Symbol.DataSymbol` and wire it through**

1. In `src/main/kotlin/pl/qus/wolin/sema/Scope.kt`, add `val isConst: Boolean = false` to `Symbol.DataSymbol`.
2. In `src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt` (`resolveGlobal`, lines ~106 and ~123), pass `isConst = global.isConst` to `Symbol.DataSymbol`.
3. In `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (lines ~760, ~771, ~916, ~1248), pass `isConst = global.isConst` / `isConst = stmt.isConst` to `Symbol.DataSymbol`.

- [ ] **Step 4: Update `AstBuilder.checkConstDeclaration(global, line)`**

In `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`:
- Keep `checkConstDeclaration(local: LocalDecl, line: Int?)` unchanged (scalar-only).
- In `checkConstDeclaration(global: GlobalDecl, line: Int?)`:
  If `global.declaredType?.kind == TypeKind.ARRAY`:
  - Check `global.isVal` -> else throw `SemaException("A const declaration must be a val", line)`
  - Check `global.location == null` -> else throw `SemaException("A const declaration cannot have a fixed address", line)`
  - Check `global.init != null` -> else throw `SemaException("A const array must have an initialiser", line)`
  - Return early (setting `global.type = global.declaredType`), leaving element-type checking and folding to `TypeChecker`.
  Otherwise call `constInit(...)` as today.

- [ ] **Step 5: Verify `ConstArrayTest` and existing `ConstTest`**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstArrayTest' --tests 'pl.qus.wolin.sema.ConstTest'
```

Expected: PASS.

---

### Task 2: Extract shared scalar constant operations (`ConstOps`) and extend `ConstFolder` for comparisons, logical ops, and `ArrayAccess`

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/sema/ConstOps.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/ConstArrayTest.kt` (extend with constant `ArrayAccess` folding tests)

**Interfaces:**
- Consumes: `ConstValue`, `WolinType`, `TypeKind`.
- Produces: internal `ConstOps` object with `evalUnary(op, operand, resultType)`, `evalBinary(op, left, right, resultType)`, `evalConvert(value, to)`, `mask`, `width`, `isSigned`, `signedView`, `isTruthy`; `ConstFolder.fold` supports `ArrayAccess` over `ConstValue.ArrayValue` and logical/comparison ops.

- [ ] **Step 1: Write failing tests for constant array indexing and new folding ops**

Add to `src/test/kotlin/pl/qus/wolin/sema/ConstArrayTest.kt`:

```kotlin
    @Test fun `constant index into const val array folds in global initialiser`() {
        val program = check("""
            const val A: uword[4] = [10, 20, 30]
            var x: uword = A[1] + A[3]
            fun main() {}
        """.trimIndent())
        val x = program.globals.last()
        assertEquals(ConstValue.IntValue(20, Types.uword), x.constValue)
    }

    @Test fun `out-of-bounds constant index into const val array is rejected in global initialiser`() {
        assertRejected(
            "const val A: uword[4] = [10, 20]\nvar x: uword = A[4]\nfun main() {}",
            "global initialiser must be a constant expression",
        )
    }
```

- [ ] **Step 2: Run the test and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstArrayTest'
```

Expected: FAIL — `ConstFolder.fold` returns `null` for `ArrayAccess`.

- [ ] **Step 3: Create `ConstOps.kt` and refactor `ConstFolder.kt` to use it**

In `src/main/kotlin/pl/qus/wolin/sema/ConstOps.kt`:
- Move `mask`, `width`, `isSigned`, `signedView`, `foldInt` -> `evalIntBinary`, `foldFloat` -> `evalFloatBinary`, and `foldConvert` -> `evalConvert` from `ConstFolder.kt`.
- Extend `evalBinary(op, left, right, resultType)` to also handle:
  - Integer comparisons `<`, `<=`, `>`, `>=` (signed for `byte`/`word`, unsigned for `ubyte`/`uword`), `==`, `!=` -> `ConstValue.BoolValue`.
  - Float comparisons `<`, `<=`, `>`, `>=`, `==`, `!=` (ordered IEEE-754) -> `ConstValue.BoolValue`.
  - Bool equality `==`, `!=` -> `ConstValue.BoolValue`.
- Add `evalUnary(op, operand, resultType)`:
  - `+`, `-` on `IntValue` / `FloatValue`
  - `!` on `BoolValue`
- Add `evalArrayRead(array: ConstValue.ArrayValue, index: ConstValue.IntValue): ConstValue?`:
  - Compute `length = array.count ?: if (array.indexType.kind == TypeKind.UWORD || array.indexType.kind == TypeKind.WORD) 65536 else 256`
  - Interpret `index` in `indexType`'s signedness (`signedView` if `isSigned(index.type)`, else `mask(index.bits, index.type)`)
  - If `idx !in 0 until length` return `null`
  - Return `array.elements.getOrElse(idx.toInt()) { zeroFor(array.elementType) }`

In `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`:
- Delegate `UnaryOp`, `BinaryOp` (with short-circuit `&&` / `||` handled before evaluating right operand!), and `Convert` to `ConstOps`.
- Add `is ArrayAccess -> foldArrayAccess(expr, constSoFar, functionNames)`:
  - Only folds when `expr.array is VarRef` (or recursive `fold(expr.array, ...)` produces `ConstValue.ArrayValue`) and `fold(expr.index, ...)` produces `ConstValue.IntValue`, returning `ConstOps.evalArrayRead(arr, idx)`.

- [ ] **Step 4: Verify `ConstArrayTest` and `ShiftOpsTest`**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstArrayTest' --tests 'pl.qus.wolin.it.ShiftOpsTest'
```

Expected: PASS.

---

### Task 3: Implement `ConstEvaluator` for compile-time evaluation of `{ i -> ... }` generator bodies

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/sema/ConstEvaluator.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/ConstEvaluatorTest.kt` (create)

**Interfaces:**
- Consumes: `Ast.FunctionLit`, `ConstOps`, `ConstValue`, `WolinType`, `arrayLength`.
- Produces: `ConstEvaluator.evaluateArray(lit: FunctionLit, arrayType: WolinType, constSoFar: Map<String, ConstValue>, stepLimitPerElement: Int = 10_000, totalStepLimit: Int = 2_000_000): ConstValue.ArrayValue`.

- [ ] **Step 1: Write failing unit tests for `ConstEvaluator`**

Create `src/test/kotlin/pl/qus/wolin/sema/ConstEvaluatorTest.kt` covering:
- Single expression formula (`rowTable`: `(y.toUword() / 8) * 320 + (y.toUword() % 8)` for 200 elements).
- Shifts, bitwise `&` / `|` / `xor`, signed `byte`/`word` wrapping, `float` arithmetic.
- Local `val`/`var`, compound assignments (`+=`, `|=`, `shl`, `++`, `--`), `while` / `do ... while`, `break` / `continue`, `if`/`else`, `when`, `return`.
- Reading an earlier `const val` scalar and indexing an earlier `ConstValue.ArrayValue`.
- Error cases:
  - Reference to runtime variable (`Array generator cannot reference runtime entity`)
  - Function call (`Array generator cannot call functions at compile time`)
  - Division/modulo by zero (`Division by zero in array generator`)
  - Out-of-bounds read on an earlier const array (`Constant array index ... out of bounds`)
  - Infinite `while (true) {}` (`Compile-time evaluation step limit exceeded in array generator`)

- [ ] **Step 2: Run the test and watch compilation fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstEvaluatorTest'
```

Expected: FAIL — `ConstEvaluator` does not exist yet.

- [ ] **Step 3: Implement `ConstEvaluator.kt`**

Structure `ConstEvaluator` cleanly with private control-flow signals (matching `AstBuilder`'s `StmtSignal`):
- `private class ReturnSignal(val value: ConstValue) : RuntimeException(null, null, false, false)`
- `private class BreakSignal : RuntimeException(null, null, false, false)`
- `private class ContinueSignal : RuntimeException(null, null, false, false)`
- `private class EvalScope(private val parent: EvalScope? = null)`:
  - `val vars = mutableMapOf<String, ConstValue>()` (or `Slot(var value: ConstValue)`)
  - `lookupSlot(name)`, `declare(name, value)`
- `step()` helper that increments both per-element and total step counters and throws `SemaException("Compile-time evaluation step limit exceeded in array generator")` when exceeded.
- `evaluateArray(...)`:
  - `val elementType = arrayType.elementType!!`
  - `val indexType = arrayType.indexType ?: Types.ubyte`
  - `val length = arrayLength(arrayType)`
  - `val paramName = lit.params.single()`
  - Loop `k` in `0 until length`:
    - Reset per-element step counter.
    - Create root `EvalScope`, bind `paramName` to `ConstValue.IntValue(ConstOps.mask(k.toLong(), indexType), indexType)`.
    - Execute `lit.body` via `evalBlockValue(lit.body, rootScope)`:
      - Catch `ReturnSignal` -> take `signal.value`
      - Otherwise take the value returned by the last `ExprStmt` / tail `IfStmt` / tail `WhenStmt` / tail `BlockStmt`.
      - Catch `BreakSignal` / `ContinueSignal` outside a loop (should never happen after type-checking; throw `SemaException` if seen).
  - Return `ConstValue.ArrayValue(results, elementType, indexType, arrayType.count)`.
- Supported statements & expressions:
  - `LocalDecl`: evaluate `init` (or `zeroFor(stmt.type)` if uninitialised — or require init if read), declare in current `EvalScope`. Reject `stmt.location != null` (`"Array generator cannot use fixed-address storage"`).
  - `ExprStmt`, `BlockStmt` (child `EvalScope`), `IfStmt`, `WhenStmt` (subject equality or bool conditions, child `EvalScope`), `WhileStmt` (pre-test or post-test `do ... while`, catching `BreakSignal` and `ContinueSignal`), `BreakStmt` (unlabelled; reject labelled with `SemaException("Labelled jump in array generator is not supported")`), `ContinueStmt` (unlabelled), `ReturnStmt`.
  - `IntLit`, `CharLit`, `RealLit`, `BoolLit`, `VarRef` (local slot first, then `constSoFar`), `MemberAccess` (`enumValue`), `UnaryOp` (`+`, `-`, `!`, `++`, `--` on local `VarRef` slot), `BinaryOp` (short-circuit `&&` and `||`, else `ConstOps.evalBinary`, checking division/remainder by zero), `Convert` (`ConstOps.evalConvert`), `ArrayAccess` (via `ConstOps.evalArrayRead`, throwing `SemaException("Constant array index ... out of bounds 0..${len - 1}")` on null), `IfExpr`, `WhenExpr`, `Assign` (updating local `VarRef` slot for `=`, `+=`, `-=`, `*=`, `/=`, `%=`, `:=`, `.=`, `&=`, `|=`).
  - `Call` -> throw `SemaException("Array generator cannot call functions at compile time")`.

- [ ] **Step 4: Run `ConstEvaluatorTest`**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstEvaluatorTest'
```

Expected: PASS (once Task 4 hooks `TypeChecker` up, or test directly via `TypeChecker` after Task 4 — if `ConstEvaluatorTest` invokes `TypeChecker().check(...)`, combine Step 4 verification with Task 4 or test `ConstEvaluator.evaluateArray` directly on a checked `FunctionLit`!).

---

### Task 4: Wire generator typing, CTFE, and `const val` array immutability into `TypeChecker`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/ConstArrayTest.kt`

**Interfaces:**
- Consumes: `ConstEvaluator`, `AstBuilder` updates from Task 1, `Symbol.DataSymbol.isConst` from Task 1.
- Produces:
  - `checkGlobal` handles `FunctionLit` initialisers on `ARRAY` types (for `const val`, `val`, and `var` globals), rejects non-scalar element types on `const val` arrays and generator arrays, enforces 1-parameter generator signature `(indexType) -> elementType`, and evaluates elements via `ConstEvaluator.evaluateArray`.
  - `checkBranch` propagates `expected` into tail `IfStmt` (when `otherwise.isNotEmpty()`) and tail `WhenStmt` (when `entries.any { it.isElse }`) when `expected != null && expected.kind != TypeKind.UNIT`, and `checkFunctionLiteral` uses `checkBranch` (with `ReturnStmt` awareness) so literals like `0` infer `elementType`.
  - `varRefs` walks `FunctionLit` bodies with parameter/local shadowing so forward global references are rejected accurately.
  - `valRootOf` and `checkAssign` reject writes and `++`/`--` on `const val` array elements while keeping `val` array elements mutable.

- [ ] **Step 1: Add failing sema tests to `ConstArrayTest.kt`**

Add tests for:
- `const val` array with `{ y -> ... }` generator (`rowTable` formula, `uword[ubyte, 200]`).
- `var` and `val` global arrays with `{ i -> ... }` generator.
- Contextual typing in generator tail: `const val Z: uword[4] = { i -> 0 }` and `{ i -> if (i < 2) 1 else 2 }`.
- `const val` array with named enum element type (`enum E { A, B }`, `const val T: E[2] = [E.A, E.B]`).
- Rejections:
  - `const val` struct/trait/string array (`"A const array must have a scalar element type"`).
  - Generator with 0 or 2 parameters (`"Array generator must take 1 index parameter"`).
  - Generator on non-array (`val x: ubyte = { i -> i }` -> existing function-literal error).
  - Generator referencing a later global (`"initialiser references a global that is not yet initialised"`), while `{ y -> y }` where a later global is also named `y` succeeds (parameter shadowing!).
  - Generator referencing a runtime variable or calling a function (`Array generator cannot reference runtime entity`, `Array generator cannot call functions at compile time`).
  - `constArr[0] = 1`, `constArr[0] += 1`, `constArr[0]++`, `constArr[0]--` rejected with `"Cannot assign to constant constArr"` / `"Cannot increment a constant constArr"` / `"Cannot decrement a constant constArr"`.
  - `val` array with generator STILL allows element writes (`val a: ubyte[4] = { i -> i }; fun main() { a[0] = 9 }`).

- [ ] **Step 2: Run `ConstArrayTest` and watch the new tests fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.ConstArrayTest'
```

Expected: FAIL.

- [ ] **Step 3: Update `TypeChecker.kt`**

1. **`isScalarConstType(t: WolinType)`** helper: true for `UBYTE`, `BYTE`, `UWORD`, `WORD`, `BOOL`, `FLOAT`.
2. **`checkGlobal`**:
   - After `declared?.let { resolveType(it, global.line) }`:
   - If `global.isConst && declared?.kind == TypeKind.ARRAY`:
     - Check `val elem = declared.elementType!!`; if `!isScalarConstType(elem)`, throw `SemaException("A const array must have a scalar element type", global.line)`.
   - When `ini is FunctionLit && declared?.kind == TypeKind.ARRAY`:
     - Call `checkArrayGenerator(ini, declared, global.line)` -> validates `isScalarConstType(declared.elementType!!)` (`"Array generator requires a scalar element type"`), checks `ini.params.size == 1` (`"Array generator must take 1 index parameter"`), builds expected function type `(indexType) -> elementType`, checks `ini` with `checkFunctionLiteral(ini, fnType)`.
     - Set `initType = declared`.
   - After `validateArrayType(...)`:
     - If `global.init is FunctionLit && type.kind == TypeKind.ARRAY`:
       `global.constValue = ConstEvaluator.evaluateArray(global.init as FunctionLit, type, constSoFar)`
     - Else if `global.init != null && type.kind != TypeKind.TRAIT`:
       existing `ConstFolder.fold(...)`.
3. **`checkFunctionLiteral` & `checkBranch`**:
   - In `checkFunctionLiteral`: when `retType.kind != TypeKind.UNIT`, check `expr.body` using `checkBodyValue(expr.body, retType)` (or update `checkBranch`):
     - If `last` is `ReturnStmt` -> `checkStmt(last)` and treat branch as producing `retType` (since `ReturnStmt` already checks against `currentReturnType`).
     - If `last` is `IfStmt` with `otherwise.isNotEmpty()` and `expected != null && expected.kind != TypeKind.UNIT` -> `requireBool(checkExpr(last.cond, null), "if")`, check both branches with `checkBranch(..., expected)`, unify.
     - If `last` is `WhenStmt` with `entries.any { it.isElse }` and `expected != null && expected.kind != TypeKind.UNIT` -> check entries with `checkBranch(entry.body, expected)`, unify.
     - If `last` is `ExprStmt` -> `checkExpr(last.expr, expected)`.
     - Verify the resulting type satisfies `sameType(bodyType, retType)`.
   - Keep `checkBranch` safe for existing callers (`checkStmt` passes `expected = null`, so `IfStmt`/`WhenStmt` in statement position still work identically!).
4. **`varRefs` shadowing**:
   - Pass `shadowed: Set<String> = emptySet()` into `varRefs` / `walkStmtVarRefs`.
   - On `is VarRef`: only add to `out` if `expr.name !in shadowed`.
   - Add `is FunctionLit -> { val inner = shadowed + expr.params; expr.body.forEach { walkStmtVarRefs(it, out, inner) } }` (and track `LocalDecl` names within a block!).
5. **`const val` array immutability**:
   - In `valRootOf(target)`:
     When `target is ArrayAccess && target.array is VarRef`:
     Look up `target.array.name`; if `(lookup(target.array.name) as? Symbol.DataSymbol)?.isConst == true`, return `target.array.name`.
   - In `checkAssign` (`is ArrayAccess`):
     If `valRoot != null`:
     Check `val sym = lookup(valRoot) as? Symbol.DataSymbol`; if `sym?.isConst == true` throw `SemaException("Cannot assign to constant $valRoot")` else throw `SemaException("Cannot assign to val $valRoot")`.
   - `rejectUpdate` already checks `symbol.constValue != null -> "Cannot $what a constant $name"` — which triggers automatically when `valRootOf` returns the `const val` array name!

- [ ] **Step 4: Run all sema tests**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.*'
```

Expected: PASS across all sema tests (`ConstArrayTest`, `ConstTest`, `ValTest`, `ArrayInitTest`, `ArrayCountTest`, `WhenTest`, `UnsupportedTest`, etc.).

---

### Task 5: Emit `const val` arrays as LLVM `.rodata` (`constant` / `external constant`) and verify IR

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/ConstArrayIrTest.kt` (create)

**Interfaces:**
- Consumes: `GlobalDecl.isConst`, `GlobalDecl.type`, `GlobalDecl.constValue` (`ConstValue.ArrayValue`).
- Produces:
  - `@"prefix.name" = constant [N x T] [...]` (or `zeroinitializer`) for `const val` arrays in `ModuleEmitter.emitGlobals`.
  - `@"prefix.name" = external constant [N x T]` for foreign `const val` arrays (and `external global [N x T]` for foreign mutable arrays) in `ModuleEmitter.emitForeignGlobals`.
  - `StmtEmitter` registers `VarStorage.Global` for `const val` arrays (`!g.isConst || g.type.kind == TypeKind.ARRAY`).
  - `ExprEmitter.emitVarRef` skips `constValue` inlining when `e.type.kind == TypeKind.ARRAY`.

- [ ] **Step 1: Write the failing IR tests**

Create `src/test/kotlin/pl/qus/wolin/ir/ConstArrayIrTest.kt`:

```kotlin
package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.CompilerPipeline
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConstArrayIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `const val computed array emits LLVM constant`() {
        val out = ir("""
            const val T: uword[ubyte, 4] = { i -> (i.toUword() + 1) * 10 }
            fun main() {
                var out: uword^0x400 = T[2]
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("@\"t.T\" = constant [4 x i16] [i16 10, i16 20, i16 30, i16 40]"), out)
        assertFalse(out.contains("lambda_function"), out)
    }

    @Test fun `var global computed array emits mutable global with no runtime init`() {
        val out = ir("""
            var T: ubyte[4] = { i -> i shl 1 }
            fun main() { while (true) {} }
        """.trimIndent())
        assertTrue(out.contains("@\"t.T\" = global [4 x i8] [i8 0, i8 2, i8 4, i8 6]"), out)
    }

    @Test fun `const val scalar still emits no storage`() {
        val out = ir("""
            const val K: ubyte = 3
            const val T: ubyte[4] = { i -> i + K }
            fun main() {
                var out: ubyte^0x400 = T[0]
                while (true) {}
            }
        """.trimIndent())
        assertFalse(out.contains("@\"t.K\""), out)
        assertTrue(out.contains("@\"t.T\" = constant [4 x i8] [i8 3, i8 4, i8 5, i8 6]"), out)
    }

    @Test fun `foreign const val array emits external constant`() {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("lib.wtk", "package lib\nconst val T: ubyte[4] = { i -> i * 2 }"),
                SourceFile("app.wtk", "package app\nimport lib.T\nfun main() { var x: ubyte = T[1]; while (true) {} }"),
            )
        )
        val libScope = program.files.first { it.fileName == "lib.wtk" }
        val appScope = program.files.first { it.fileName == "app.wtk" }
        val appIr = ModuleEmitter().emitFile(
            Ast.Program(
                globals = appScope.globals,
                functions = appScope.functions,
                structs = program.structs,
                enums = appScope.enums,
                traits = appScope.traits,
                impls = appScope.impls,
                imports = appScope.imports,
                resolved = program.resolved,
                packageName = appScope.packageName,
                visibleGlobals = listOf(Ast.ForeignGlobal(libScope.globals.single(), libScope.mangledPrefix)),
                methods = program.methods,
                vtables = program.vtables,
            ),
            appScope.mangledPrefix,
        )
        assertTrue(appIr.contains("@lib.lib.T = external constant [4 x i8]"), appIr)
    }
}
```

- [ ] **Step 2: Run `ConstArrayIrTest` and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.ir.ConstArrayIrTest'
```

Expected: FAIL — `ModuleEmitter` skips `g.isConst`, `ExprEmitter` calls `constValue(ArrayValue)` and crashes or omits the global.

- [ ] **Step 3: Update `ModuleEmitter.kt`, `StmtEmitter.kt`, and `ExprEmitter.kt`**

1. **`ModuleEmitter.kt` (`emitGlobals`)**:
   - Change `if (g.isConst) continue` to `if (g.isConst && g.type.kind != TypeKind.ARRAY) continue`.
   - In the `TypeKind.ARRAY` branch (line ~256):
     `val linkage = if (g.isConst) "constant" else "global"`
     `constants += "@\"$prefix.${g.name}\" = $linkage [$count x $ty] $body"`
2. **`ModuleEmitter.kt` (`emitForeignGlobals`)**:
   - Change `if (foreign.decl.isConst) continue` to `if (foreign.decl.isConst && foreign.decl.type.kind != TypeKind.ARRAY) continue`.
   - Handle `type.kind == TypeKind.ARRAY` for scalar elements too: `"[${arrayCount(type)} x ${TypeMapper.ir(type.elementType!!).llvmName()}]"`.
   - Emit `external constant` when `foreign.decl.isConst`, else `external global`.
3. **`StmtEmitter.kt` (`startFunction`)**:
   - Change `if (foreign.decl.isConst) continue` -> `if (foreign.decl.isConst && foreign.decl.type.kind != TypeKind.ARRAY) continue`.
   - Change `if (g.isConst) continue` -> `if (g.isConst && g.type.kind != TypeKind.ARRAY) continue`.
4. **`ExprEmitter.kt` (`emitVarRef`)**:
   - Guard line 345 with `if (e.type.kind != TypeKind.ARRAY)`:
     ```kotlin
     if (e.type.kind != TypeKind.ARRAY) {
         (resolved[e] as? Symbol.DataSymbol)?.constValue?.let { value ->
             return constValue(value, e.type)
         }
     }
     ```
5. Check `ModuleEmitter.collectVarRefs`: if `expr is FunctionLit`, walk `expr.body` with `collectStmtVarRefs` so no helper skips anything if needed (though `g.isConst` arrays only reference constants).

- [ ] **Step 4: Run IR tests**

```bash
./gradlew test --tests 'pl.qus.wolin.ir.*'
```

Expected: PASS.

---

### Task 6: Convert `stdlib/c64/hires_tables.wtk`, add VICE 6502 integration tests, and update docs

**Files:**
- Modify: `stdlib/c64/hires_tables.wtk`
- Create: `src/test/kotlin/pl/qus/wolin/it/ConstArrayTest.kt`
- Modify: `../../../reference/REFERENCE.md`
- Modify: `TODO.md`

**Interfaces:**
- Consumes: `const val` computed arrays from Tasks 1–5.
- Produces: `stdlib/c64/hires_tables.wtk` defined via formulas (`rowTable`, `bitMask`, `leftMask`, `rightMask`), passing all `HiresTest` and new `ConstArrayTest` 6502 integration tests.

- [ ] **Step 1: Write VICE 6502 integration tests in `src/test/kotlin/pl/qus/wolin/it/ConstArrayTest.kt`**

Test on real 6502 (`ViceRunner`):
1. `const val` computed `uword` array (`{ y -> (y.toUword() / 8) * 320 + (y.toUword() % 8) }`) indexed at runtime at `y = 0, 1, 8, 199` writes expected bytes to `$0400`.
2. `const val` computed array using `while` loop + `if`/`when` + earlier `const val` scalar.
3. Multi-file `const val` array imported from another package (`lib.wtk` -> `app.wtk`).
4. `var` global array with `{ i -> ... }` generator mutated at runtime (`arr[0] = 99`) works as `.data`.

- [ ] **Step 2: Run `ConstArrayTest` (IT)**

```bash
./gradlew test --tests 'pl.qus.wolin.it.ConstArrayTest'
```

Expected: PASS.

- [ ] **Step 3: Replace hardcoded literals in `stdlib/c64/hires_tables.wtk` with computed `const val` arrays**

Rewrite `stdlib/c64/hires_tables.wtk` using `const val` and generators:

```kotlin
package c64.hires

// Byte offset of pixel row y inside the VIC hi-res cell layout:
// (y / 8) * 320 + (y % 8). The remaining offset for a pixel is
// (x & 0xf8), plus 256 for x >= 256.
const val rowTable: uword[ubyte, 200] = { y ->
    (y.toUword() / 8) * 320 + (y.toUword() % 8)
}

// Bit for x % 8: leftmost pixel of a byte is bit 7.
const val bitMask: ubyte[ubyte, 8] = { x -> 0x80 shr x }

// Masks for a horizontal span inside one byte.
// leftMask[k] keeps pixels k..7; rightMask[k] keeps pixels 0..k.
const val leftMask: ubyte[ubyte, 8] = { k -> 0xff shr k }
const val rightMask: ubyte[ubyte, 8] = { k -> 0xff xor (0x7f shr k) }
```

Verify every element of `rowTable`, `bitMask`, `leftMask`, `rightMask` in the emitted LLVM IR matches the exact previous 200 + 8 + 8 + 8 values, and run `HiresTest`:

```bash
./gradlew test --tests 'pl.qus.wolin.it.HiresTest'
```

Expected: PASS.

- [ ] **Step 4: Update `../../../reference/REFERENCE.md` and `TODO.md`**

- In `../../../reference/REFERENCE.md` ("Constants" and "Arrays" sections): document file-scope `const val` arrays (immutable `.rodata`) and computed array initialisers `{ i -> ... }`.
- In `TODO.md`: move `` `const val` arrays with computed elements `` from `Language gaps found in hi-res work` to `This cycle — landed` with links to the design spec and plan.

- [ ] **Step 5: Run full test suite**

```bash
./gradlew test
```

Expected: PASS (all unit, IR, and VICE 6502 integration tests).
