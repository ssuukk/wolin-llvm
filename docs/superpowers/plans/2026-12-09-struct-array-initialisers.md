# Struct Array Initialisers Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Allow arrays of structs to be initialised at declaration from positional nested lists, without introducing struct values.

**Architecture:** The checker validates each outer list element as a positional field list and, for globals, folds every scalar field expression to a literal. Emission walks the same nested lists, computes each field's `StructDecl.fieldOffsets` address, and stores the value directly. Local declarations apply struct defaults first and explicit fields second; globals do the same in the file init function.

**Tech Stack:** Kotlin 2.2, ANTLR Kotlin grammar, JUnit 5, LLVM IR, VICE 6502 tests.

**Spec:** `docs/superpowers/specs/2026-12-09-struct-array-initialisers-design.md`

## Global Constraints

- Syntax is a positional nested list: `[[v0, v1], [v2, v3]]`. Inner lists are field lists, never array literals or values.
- Fields map in declaration order. Fewer values than fields is allowed; omitted fields keep their declared initialiser. A local field without a default stays uninitialised; a module-storage global field without one is zero.
- Array, trait, and function fields cannot be named in a field list; naming one is a compile error.
- Global field expressions must fold at compile time. Local field expressions, including local fixed-address ones, may be runtime expressions.
- Module-storage globals remain zero-initialised; the init function applies defaults, then explicit field values. Fixed-address global storage is not zero-filled, and fixed-address stores are volatile.
- No struct values, copying, comparison, assignment, returns, parameters-by-value, named-field literals, or ABI changes. `const val` struct arrays remain rejected.
- Do not change scalar array initialiser behaviour.

## Review Focus

- A global struct-array initialiser with a runtime field expression must be rejected, not silently emitted.
- A fixed-address struct-array initialiser must emit `store volatile` for every explicit field.
- An omitted field must keep its declared default, not zero; defaults must run before explicit values.
- A nested struct field must recurse with the nested struct's own field offsets and defaults.
- Naming an array, trait, or function field must fail before any value is type-checked.

---

### Task 1: Sema validation for positional struct-array initialisers

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`checkArrayInit`, `checkGlobal`, plus new private helpers)
- Test: `src/test/kotlin/pl/qus/wolin/sema/StructTest.kt`

**Interfaces:**
- Consumes: `arrayLength(type)`, `structDeclOf(type)`, `checkExpr(expr, expected)`, `sameType(a, b)`, `isConstantExpr(expr)`, `constMapForExpr(expr)`, `ConstFolder.fold(...)`, `ConstOps.signedOrUnsigned(...)`.
- Produces: `checkArrayInit(init: Expr, type: WolinType?): Expr` accepts `TypeKind.STRUCT` element types; `checkGlobal` rewrites global struct-array initialisers to literal field values.

- [ ] **Step 1: Write the failing sema tests**

Add to `src/test/kotlin/pl/qus/wolin/sema/StructTest.kt`:

```kotlin
@Test fun `a struct array list initialiser is accepted globally and locally`() {
    typeChecker(
        "struct P { var x: ubyte; var y: ubyte }\n" +
            "var ps: P[ubyte, 2] = [[1, 2], [3, 4]]\n" +
            "fun main() { var ls: P[ubyte, 2] = [[5, 6]]; while (true) {} }",
    )
}

@Test fun `a struct array list initialiser prefix-fills and keeps omitted defaults`() {
    typeChecker(
        "struct P { var x: ubyte = 7; var y: ubyte }\n" +
            "var ps: P[ubyte, 2] = [[9]]\n" +
            "fun main() {}",
    )
}

@Test fun `a nested struct array list initialiser recurses`() {
    typeChecker(
        "struct I { var x: ubyte }\n" +
            "struct O { var i: I; var y: ubyte }\n" +
            "var os: O[ubyte, 1] = [[[7], 8]]\n" +
            "fun main() {}",
    )
}

@Test fun `a global struct array initialiser accepts const entries`() {
    typeChecker(
        "enum E { A, B }\n" +
            "const val K: ubyte = 9\n" +
            "struct P { var x: ubyte; var y: ubyte }\n" +
            "var ps: P[ubyte, 2] = [[K, E.B], [1, 2]]\n" +
            "fun main() {}",
    )
}

@Test fun `a struct array initialiser element must be a field list`() {
    assertRejected(
        "struct P { var x: ubyte }\nvar ps: P[ubyte, 1] = [1]\nfun main() {}",
        "Struct array initialiser element must be a field list",
    )
}

@Test fun `a struct array initialiser rejects too many fields`() {
    assertRejected(
        "struct P { var x: ubyte }\nvar ps: P[ubyte, 1] = [[1, 2]]\nfun main() {}",
        "Too many fields for struct P",
    )
}

@Test fun `a struct array initialiser rejects an explicit array field`() {
    assertRejected(
        "struct P { var xs: ubyte[4] }\nvar ps: P[ubyte, 1] = [[[1, 2]]]\nfun main() {}",
        "Struct field xs cannot be initialised in a struct array initialiser",
    )
}

@Test fun `a struct array initialiser rejects an explicit trait field`() {
    assertRejected(
        "trait T { fun f() }\nstruct P { var t: T }\nvar ps: P[ubyte, 1] = [[x]]\nfun main() {}",
        "Struct field t cannot be initialised in a struct array initialiser",
    )
}

@Test fun `a global struct array initialiser rejects a runtime field expression`() {
    assertRejected(
        "var g: ubyte = 1\n" +
            "struct P { var x: ubyte }\n" +
            "var ps: P[ubyte, 1] = [[g]]\n" +
            "fun main() {}",
        "global initialiser must be a constant expression",
    )
}

@Test fun `a struct array initialiser rejects a wrong field type`() {
    assertRejected(
        "var w: uword = 1\n" +
            "struct P { var x: ubyte }\n" +
            "var ps: P[ubyte, 1] = [[w]]\n" +
            "fun main() {}",
        "Struct field x initialiser has type uword, not ubyte",
    )
}
```

- [ ] **Step 2: Run the sema tests to verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.StructTest'`
Expected: FAIL. The accepted cases fail with `Struct array initialisers are not supported`; the rejected cases fail because no struct-specific diagnostic exists.

- [ ] **Step 3: Implement struct-array validation in `checkArrayInit`**

Replace the early rejection in `checkArrayInit` with a struct branch. In `TypeChecker.kt`:

```kotlin
private fun checkArrayInit(init: Expr, type: WolinType?): Expr {
    val ety = type?.elementType ?: throw SemaException("Array literal needs an array type")
    val length = arrayLength(type)
    if (ety.kind == TypeKind.STRUCT) {
        val decl = structDeclOf(ety) ?: throw SemaException("Unknown struct $ety")
        val outer = init as? Ast.ArrayLiteral
            ?: throw SemaException("Struct array initialiser must be a list")
        if (outer.elements.size > length) {
            throw SemaException("Too many array elements: ${outer.elements.size} for a $length-element array")
        }
        outer.elements.forEach { checkStructArrayElement(it, decl) }
        return Ast.ArrayLiteral(outer.elements, type!!)
    }
    // existing scalar/string path unchanged
    ...
}
```

Add the recursive helpers:

```kotlin
private fun checkStructArrayElement(element: Expr, decl: StructDecl) {
    val values = (element as? Ast.ArrayLiteral)?.elements
        ?: throw SemaException("Struct array initialiser element must be a field list")
    checkStructFieldList(values, decl)
}

private fun checkStructFieldList(values: List<Expr>, decl: StructDecl) {
    if (values.size > decl.fields.size) {
        throw SemaException("Too many fields for struct ${decl.name} in array initialiser")
    }
    values.forEachIndexed { index, value ->
        val field = decl.fields[index]
        when (field.type.kind) {
            TypeKind.STRUCT -> checkStructArrayElement(value, structDeclOf(field.type)!!)
            TypeKind.ARRAY, TypeKind.TRAIT, TypeKind.FUNCTION ->
                throw SemaException("Struct field ${field.name} cannot be initialised in a struct array initialiser")
            else -> {
                checkExpr(value, field.type)
                if (!sameType(value.type, field.type)) {
                    throw SemaException(
                        "Struct field ${field.name} initialiser has type ${value.type}, not ${field.type}",
                    )
                }
            }
        }
    }
}
```

`checkExpr` sets each value's `type`; do not annotate the inner lists.

- [ ] **Step 4: Fold global struct-array initialisers**

In `checkGlobal`, after `global.type = type` and before the existing `global.constValue` block, add:

```kotlin
if (type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.STRUCT) {
    global.init = global.init?.let { foldStructArrayInit(it, type) }
}
```

Then make the existing whole-array fold skip struct arrays by adding the first branch:

```kotlin
if (type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.STRUCT) {
    // Field values were folded individually; a struct array has no ConstValue.
} else if (global.init is FunctionLit && type.kind == TypeKind.ARRAY) {
    global.constValue = ConstEvaluator.evaluateArray(global.init as FunctionLit, type, constSoFar)
} else if (global.init != null && type.kind != TypeKind.TRAIT) {
    global.constValue = ConstFolder.fold(global.init!!, constSoFar, functionNames)
        ?: throw SemaException("global initialiser must be a constant expression")
}
```

Add the folder helpers:

```kotlin
private fun foldStructArrayInit(init: Expr, arrayType: WolinType): Expr {
    val decl = structDeclOf(arrayType.elementType!!)!!
    val outer = init as Ast.ArrayLiteral
    return Ast.ArrayLiteral(outer.elements.map { element ->
        val values = (element as Ast.ArrayLiteral).elements
        Ast.ArrayLiteral(foldStructFieldList(values, decl), Types.unit)
    }, arrayType)
}

private fun foldStructFieldList(values: List<Expr>, decl: StructDecl): List<Expr> =
    values.mapIndexed { index, value ->
        val field = decl.fields[index]
        when (field.type.kind) {
            TypeKind.STRUCT ->
                Ast.ArrayLiteral(
                    foldStructFieldList((value as Ast.ArrayLiteral).elements, structDeclOf(field.type)!!),
                    Types.unit,
                )
            else -> foldStructFieldValue(value, field)
        }
    }

private fun foldStructFieldValue(value: Expr, field: GlobalDecl): Expr {
    if (value is StringLit) return value
    if (!isConstantExpr(value)) {
        throw SemaException("global initialiser must be a constant expression", field.line)
    }
    val folded = ConstFolder.fold(value, constMapForExpr(value), emptyMap())
        ?: throw SemaException("global initialiser must be a constant expression", field.line)
    return when (folded) {
        is ConstValue.IntValue -> IntLit(ConstOps.signedOrUnsigned(folded), field.type)
        is ConstValue.FloatValue -> RealLit(folded.value, field.type)
        is ConstValue.BoolValue -> BoolLit(folded.value, field.type)
        else -> throw SemaException("global initialiser must be a constant expression", field.line)
    }
}
```

- [ ] **Step 5: Run the sema tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.StructTest'`
Expected: PASS for every new test, and no existing `StructTest` regression.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt src/test/kotlin/pl/qus/wolin/sema/StructTest.kt
git commit -m "feat(sema): validate positional struct array initialisers"
```

---

### Task 2: Local struct-array emission

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (new `emitStructArrayInit`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`emitLocalDecl`, `emitLocalArrayInit`, `emitArrayInit`)
- Test: `src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt`

**Interfaces:**
- Consumes: `StructDecl.fields`, `StructDecl.fieldOffsets`, `StructDecl.size`, `TypeMapper.ir(type)`, `IrBuilder.instr`.
- Produces: `ExprEmitter.emitStructArrayInit(init: Expr, base: IrValue, arrayType: WolinType, volatile: Boolean)`; later tasks call it for globals.

- [ ] **Step 1: Write the failing IR tests**

Add to `src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt`:

```kotlin
@Test fun `a local struct array list initialiser stores each field`() {
    val out = ir(
        "struct P { var x: ubyte; var y: ubyte }\n" +
            "fun main() { var ps: P[ubyte, 2] = [[1, 2], [3, 4]]; while (true) {} }",
    )
    assertTrue(out.contains("getelementptr [2 x i8], ptr %"), out)
    assertTrue(out.contains("store i8 1"), out)
    assertTrue(out.contains("store i8 4"), out)
}

@Test fun `a local struct array initialiser runs defaults before explicit fields`() {
    val out = ir(
        "struct P { var x: ubyte = 5; var y: ubyte }\n" +
            "fun main() { var ps: P[ubyte, 1] = [[9]]; while (true) {} }",
    )
    assertTrue(out.indexOf("store i8 5") < out.indexOf("store i8 9"), out)
}

@Test fun `a nested local struct array initialiser stores nested fields`() {
    val out = ir(
        "struct I { var x: ubyte }\n" +
            "struct O { var i: I; var y: ubyte }\n" +
            "fun main() { var os: O[ubyte, 1] = [[[7], 8]]; while (true) {} }",
    )
    assertTrue(out.contains("store i8 7"), out)
    assertTrue(out.contains("store i8 8"), out)
}

@Test fun `a fixed-address local struct array initialiser is volatile`() {
    val out = ir(
        "struct P { var x: ubyte; var y: ubyte }\n" +
            "fun main() { var ps: P[ubyte, 2]^0x3000 = [[1, 2], [3, 4]]; while (true) {} }",
    )
    assertTrue(out.contains("store volatile i8 1"), out)
    assertTrue(out.contains("store volatile i8 4"), out)
}
```

- [ ] **Step 2: Run the IR tests to verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.StructIrTest'`
Expected: FAIL. Local initialisers emit no field stores; the fixed-address case emits no stores from the initialiser.

- [ ] **Step 3: Add the shared emitter in `ExprEmitter`**

Add beside `emitArrayStructDefaults`:

```kotlin
internal fun emitStructArrayInit(
    init: Expr,
    base: IrValue,
    arrayType: WolinType,
    volatile: Boolean = false,
) {
    val element = arrayType.elementType ?: error("Array $arrayType has no element type")
    val decl = structOf(element)
    val elements = (init as? ArrayLiteral)?.elements
        ?: error("Struct array initialiser must be a list")
    val elemVolatile = volatile || decl.isVolatile
    elements.forEachIndexed { index, elementInit ->
        val elementBase = b.instr(
            IrType.Ptr,
            "getelementptr [${decl.size} x i8], ptr ${base.name}, i16 $index",
        )
        emitStructFieldValues(elementInit, elementBase, decl, elemVolatile)
    }
}

private fun emitStructFieldValues(
    list: Expr,
    base: IrValue,
    decl: StructDecl,
    volatile: Boolean,
) {
    val values = (list as? ArrayLiteral)?.elements
        ?: error("Struct array initialiser element must be a field list")
    values.forEachIndexed { index, value ->
        val field = decl.fields[index]
        val offset = decl.fieldOffsets[field.name] ?: continue
        val fieldBase = b.instr(
            IrType.Ptr,
            "getelementptr i8, ptr ${base.name}, i16 $offset",
        )
        val fieldVolatile = volatile || field.isVolatile
        when (field.type.kind) {
            TypeKind.STRUCT ->
                emitStructFieldValues(value, fieldBase, structOf(field.type), fieldVolatile)
            else -> storeField(fieldBase, field.type, emit(value), fieldVolatile)
        }
    }
}
```

`storeField` already handles `TypeKind.STRING` as a `ptr` store.

- [ ] **Step 4: Wire local declarations**

In `StmtEmitter.emitLocalArrayInit`, add at the top:

```kotlin
val element = type.elementType ?: throw error("Array $type has no element type")
if (element.kind == TypeKind.STRUCT) {
    expr.emitStructArrayInit(init, base, type, volatile)
    return
}
```

In `StmtEmitter.emitArrayInit`, add at the top:

```kotlin
val ety = type.elementType ?: throw error("Array ${type} has no element type")
if (ety.kind == TypeKind.STRUCT) {
    val base = b.instr(IrType.Ptr, "inttoptr i64 $address to i8*")
    expr.emitStructArrayInit(init, base, type, volatile = true)
    return
}
```

Then reorder the three local declaration paths so defaults run before the initialiser:

- Fixed-array `FixedArray` branch: call `emitArrayStructDefaults(...)` before `d.init?.let { emitArrayInit(...) }`.
- `DynamicAddress` array branch: call `emitArrayStructDefaults(...)` before `d.init?.let { emitLocalArrayInit(...) }`.
- Plain local array branch: call `expr.emitArrayStructDefaults(ptr, d.type, volatile = d.isVolatile)` before `d.init?.let { emitLocalArrayInit(...) }`.

Scalar arrays are unaffected because `emitArrayStructDefaults` returns immediately for non-struct elements.

- [ ] **Step 5: Run the IR tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.StructIrTest'`
Expected: PASS for all four new tests, and no existing `StructIrTest` regression. The fixed-address test still passes because `emitArrayStructDefaults` was already volatile.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt
git commit -m "feat(ir): emit local struct array initialisers"
```

---

### Task 3: Global struct-array emission

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt`

**Interfaces:**
- Consumes: `ExprEmitter.emitStructArrayInit(...)` from Task 2, `ExprEmitter.emitArrayStructDefaults(...)`, `ExprEmitter.structNeedsInitialisation(...)`.
- Produces: no new public API.

- [ ] **Step 1: Write the failing global IR tests**

Add to `src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt`:

```kotlin
@Test fun `a global struct array list initialiser stores fields in the init function`() {
    val out = ir(
        "struct P { var x: ubyte; var y: ubyte }\n" +
            "var ps: P[ubyte, 2] = [[1, 2], [3, 4]]\n" +
            "fun main() { while (true) {} }",
    )
    assertTrue(out.contains("@\"t.ps\" = global [2 x [2 x i8]] zeroinitializer"), out)
    assertTrue(out.contains("define void @__wolin_init_file_t"), out)
    assertTrue(out.contains("store i8 1"), out)
    assertTrue(out.contains("store i8 4"), out)
}

@Test fun `a global struct array initialiser runs defaults before explicit fields`() {
    val out = ir(
        "struct P { var x: ubyte = 5; var y: ubyte }\n" +
            "var ps: P[ubyte, 1] = [[9]]\n" +
            "fun main() { while (true) {} }",
    )
    assertTrue(out.indexOf("store i8 5") < out.indexOf("store i8 9"), out)
}

@Test fun `a fixed-address global struct array initialiser is volatile`() {
    val out = ir(
        "struct P { var x: ubyte; var y: ubyte }\n" +
            "var ps: P[ubyte, 2]^0x3000 = [[1, 2], [3, 4]]\n" +
            "fun main() { while (true) {} }",
    )
    assertTrue(out.contains("store volatile i8 1"), out)
    assertTrue(out.contains("store volatile i8 4"), out)
}
```

- [ ] **Step 2: Run the IR tests to verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.StructIrTest'`
Expected: FAIL. Globals stay `zeroinitializer`, and the init function emits only defaults.

- [ ] **Step 3: Emit explicit global fields**

In `GlobalInitEmitter.emitFile`, replace the struct-array branch with:

```kotlin
if (g.type.kind == TypeKind.ARRAY && g.type.elementType?.kind == TypeKind.STRUCT) {
    val decl = structOf(g.type.elementType!!)
    val volatile = isFixed(g) || g.isVolatile
    if (g.init != null || expr.structNeedsInitialisation(decl)) {
        val base = storageBase(g, mangledName)
        if (expr.structNeedsInitialisation(decl)) {
            expr.emitArrayStructDefaults(base, g.type, volatile)
        }
        g.init?.let { expr.emitStructArrayInit(it, base, g.type, volatile) }
    }
    continue
}
```

The `base` must be computed even when no defaults exist, because the explicit initialiser still needs it.

- [ ] **Step 4: Run the IR tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.StructIrTest'`
Expected: PASS for both new tests; existing global struct-array default tests still pass.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt
git commit -m "feat(ir): emit global struct array initialisers"
```

---

### Task 4: 6502 execution tests and reference docs

**Files:**
- Test: `src/test/kotlin/pl/qus/wolin/it/StructTest.kt`
- Modify: `reference/Structs.md`
- Modify: `reference/Arrays.md`

**Interfaces:**
- Consumes: `runProgram(source)` from `src/test/kotlin/pl/qus/wolin/it/ItSupport.kt`.
- Produces: user-facing documentation of the positional syntax and its limits.

- [ ] **Step 1: Write the failing 6502 tests**

Add to `src/test/kotlin/pl/qus/wolin/it/StructTest.kt`:

```kotlin
@Test fun `a global struct array list initialiser runs on 6502`() {
    val bytes = runProgram("""
        struct P {
            var x: ubyte
            var y: ubyte
        }
        var ps: P[ubyte, 2] = [[10, 20], [30, 40]]
        fun main() {
            var out: ubyte^0x400 = 0
            out = ps[1].x + ps[1].y
            while (true) {}
        }
    """)
    assertEquals(70, bytes[0].toInt() and 0xFF)
}

@Test fun `a local struct array list initialiser keeps defaults and explicit fields`() {
    val bytes = runProgram("""
        struct P {
            var x: ubyte = 5
            var y: ubyte
        }
        fun main() {
            var ps: P[ubyte, 2] = [[9]]
            var out: ubyte^0x400 = 0
            out = ps[0].x + ps[0].y + ps[1].x
            while (true) {}
        }
    """)
    assertEquals(14, bytes[0].toInt() and 0xFF)
}

@Test fun `a nested struct array list initialiser runs on 6502`() {
    val bytes = runProgram("""
        struct I {
            var x: ubyte
        }
        struct O {
            var i: I
            var y: ubyte
        }
        var os: O[ubyte, 1] = [[[7], 8]]
        fun main() {
            var out: ubyte^0x400 = 0
            out = os[0].i.x + os[0].y
            while (true) {}
        }
    """)
    assertEquals(15, bytes[0].toInt() and 0xFF)
}
```

- [ ] **Step 2: Run the 6502 tests to verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.it.StructTest'`
Expected: PASS once Tasks 1–3 are complete. These are execution proofs for the feature, not a red step; a failure here is an emission bug.

- [ ] **Step 3: Document the syntax**

In `reference/Structs.md`, add a bullet under operations:

```markdown
- **Struct array list initialisers.** An array of structs may be initialised
  from a positional nested list: `var ps: P[ubyte, 2] = [[1, 2], [3, 4]]`.
  Each inner list maps values to fields in declaration order; a nested struct
  field takes another inner list. Fewer values than fields is allowed, and
  omitted fields keep their declared initialiser or zero. Array, trait, and
  function fields cannot be named. Global and fixed-address initialisers must
  be compile-time constants; local initialisers may use runtime expressions.
  Defaults run before the explicit values.
```

Update the `Not supported:` list: remove `struct array list initialisers` and keep the rest.

In `reference/Arrays.md`, extend `### Array initialisers` with one paragraph:

```markdown
- **Struct elements.** An array whose element type is a struct uses a list of
  positional field lists: `var ps: P[ubyte, 2] = [[1, 2], [3, 4]]`. Each
  inner list is not an array value; it initialises fields in declaration
  order. Prefix fill, defaults, and the global constant rule are the same as
  for scalar arrays.
```

- [ ] **Step 4: Run the 6502 tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.it.StructTest'`
Expected: PASS for the three new tests and all existing `it.StructTest` cases.

- [ ] **Step 5: Commit**

```bash
git add src/test/kotlin/pl/qus/wolin/it/StructTest.kt reference/Structs.md reference/Arrays.md
git commit -m "test(it): struct array initialisers on 6502 and document syntax"
```

---

## Final verification

- `./gradlew compileKotlin`
- `./gradlew test --tests 'pl.qus.wolin.sema.StructTest' --tests 'pl.qus.wolin.ir.StructIrTest' --tests 'pl.qus.wolin.it.StructTest'`
- Confirm the new docs name positional field order as the semantic contract.
