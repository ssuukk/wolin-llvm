# Function and Method Overloading Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Support static function overloading (free functions, same-package functions, imported functions) and method overloading (inherent `impl` methods and `trait` / `impl : Trait` methods with vtable dispatch), backed by parameter-type name mangling in LLVM IR.

**Architecture:** `Mangler` provides a single prefix-free `typeTag` encoding and canonical `functionSymbol` / `methodSymbol` builders shared across `ModuleEmitter`, `ExprEmitter`, and `GlobalInitEmitter`, preserving `<prefix>.main` for 0-argument `main()` and `<prefix>.<name>` for `external fun`. `Scope` and `ImportResolver` support multiple `FunSymbol` overloads per name while keeping inner-scope variable shadowing intact, and `TypeChecker` resolves free-function, struct-method, and trait-method calls through a single shared two-pass overload resolver (exact `smallestType` match first, contextual integer-literal-fit fallback second).

**Tech Stack:** Kotlin 21, ANTLR 4.13 (Kotlin grammar — no changes), hand-rolled LLVM-IR text, LLVM-MOS, JUnit 5, VICE (`x64sc`) for 6502 integration tests.

**Spec:** `docs/superpowers/specs/2026-12-04-function-method-overloading-design.md`

---

## Global Constraints

- **No grammar changes:** Kotlin's parser already allows multiple `fun` declarations with the same name at file scope, in `trait`, and in `impl`.
- **Single mangling authority:** `ModuleEmitter`, `ExprEmitter`, and `GlobalInitEmitter` must all call `Mangler.functionSymbol` / `Mangler.methodSymbol` — never hand-format function or method symbol strings.
- **Keep `main` and `external fun` ABI names:** 0-arg `main()` stays `<prefix>.main` (`DriverModule`) and `external fun` stays `<prefix>.<name>` (`RustMap`).
- **Disallow overloading `external fun` and `interrupt fun`:** Both must reject any second function of the same name.
- **Do not break local shadowing:** A local `var`/`val`/parameter or function-pointer variable in a child scope still shadows outer functions of the same name (`ScopeTest`).
- **Preserve `Ast.Program.resolved` contract:** `resolved[varRef]` continues to store a `Symbol.FunSymbol` (never an overload set) so `ImportTest` and `ModuleEmitter` keep working cleanly.
- **Full test command:** `./gradlew test` (unit + IR tests: `./gradlew test --tests 'pl.qus.wolin.driver.*' --tests 'pl.qus.wolin.sema.*' --tests 'pl.qus.wolin.ir.*'`).

## Review Focus

1. **Injective mangling across nested/named types:** `Mangler.typeTag` uses non-prefix scalar tags and length-prefixed struct/trait names (`S<len>_<name>`, `T<len>_<name>`) so `Foo_Bar` vs `Foo` + `Bar` or nested arrays cannot collide. → Task 1.
2. **Foreign declaration deduplication key:** `ModuleEmitter.emitForeignDeclarations` keys `foreign` by `Mangler.functionSymbol(symbol.prefix, symbol.decl)` instead of `"${symbol.prefix}.${symbol.decl.name}"` so two foreign overloads are both declared. → Task 1.
3. **Literal contextual typing vs ambiguity:** `f(1)` picks `f(ubyte)` when `f(ubyte)` + `f(uword)` exist, picks `f(uword)` when only `f(uword)` exists, and rejects `f(1)` as ambiguous when `f(byte)` + `f(uword)` exist. → Task 3.
4. **Ast mutation safety on overload resolution:** Multi-candidate calls evaluate non-lambda arguments once with `expected = null`, and only re-type contextual integer literals / check `FunctionLit` bodies after a single winning overload is selected. → Task 3.
5. **Trait vtable slot stability:** Overloaded trait methods preserve `trait.methods` declaration order in `impl.methods` (`effectiveMethods`) and compute `expr.traitSlot` as the index of the resolved `FunDecl` in `trait.methods`. → Task 4.
6. **Ambiguous bare function references:** `var p: uword = f` fails with `Ambiguous function reference f` both in local statements (`TypeChecker.checkVarRef`) and in global initialisers (`ConstFolder`). → Task 2.

---

### Task 1: Canonical `Mangler` signatures and IR emitter adoption

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Mangler.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstValue.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/driver/ManglerTest.kt`
- Update existing IR assertions:
  - `src/test/resources/golden/add_ubyte.ll`
  - `src/test/resources/golden/prefix_postfix.ll`
  - `src/test/resources/golden/when_subject.ll`
  - `src/test/resources/golden/while_counter.ll`
  - `src/test/kotlin/pl/qus/wolin/ir/InlineFunctionIrTest.kt`
  - `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`
  - `src/test/kotlin/pl/qus/wolin/ir/ExternalFunctionIrTest.kt`

**Interfaces:**
- Consumes: `FunDecl`, `WolinType`, `TypeKind`, `arrayLength`.
- Produces:
  - `Mangler.typeTag(type: WolinType): String`
  - `Mangler.functionSymbol(prefix: String, decl: FunDecl): String`
  - `Mangler.methodSymbol(prefix: String, decl: FunDecl): String`
  - `ConstValue.FunctionValue(val mangledSymbol: String)` (or `(val name: String, val prefix: String, val mangledSymbol: String)`).

- [ ] **Step 1: Write failing unit tests in `ManglerTest.kt`**

Extend `src/test/kotlin/pl/qus/wolin/driver/ManglerTest.kt` to test:
```kotlin
package pl.qus.wolin.driver

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.Param
import pl.qus.wolin.sema.TypeKind
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ManglerTest {
    private fun fn(
        name: String,
        params: List<WolinType> = emptyList(),
        isExternal: Boolean = false,
        owner: String? = null,
    ) = FunDecl(
        name = name,
        params = params.mapIndexed { i, t -> Param("p$i", t, null) },
        retType = null,
        body = emptyList(),
        isInterrupt = false,
        fixedAddress = null,
        returnAt = emptyList(),
        isExternal = isExternal,
        owner = owner,
    )

    @Test fun `symbols are mangled by package file and name`() {
        assertEquals("game.demo.main", Mangler.mangle("game", "demo", "main"))
    }

    @Test fun `0-arg main and external functions stay unmangled`() {
        assertEquals("t.main", Mangler.functionSymbol("t", fn("main")))
        assertEquals("t.main\$u8", Mangler.functionSymbol("t", fn("main", listOf(Types.ubyte))))
        assertEquals("t.wol_add", Mangler.functionSymbol("t", fn("wol_add", listOf(Types.uword, Types.uword), isExternal = true)))
    }

    @Test fun `free functions and methods encode parameter types`() {
        assertEquals("t.f\$", Mangler.functionSymbol("t", fn("f")))
        assertEquals("t.add\$u8\$u8", Mangler.functionSymbol("t", fn("add", listOf(Types.ubyte, Types.ubyte))))
        assertEquals("t.Counter.get\$", Mangler.methodSymbol("t", fn("get", owner = "Counter")))
        assertEquals("t.Counter.bump\$u8", Mangler.methodSymbol("t", fn("bump", listOf(Types.ubyte), owner = "Counter")))
    }

    @Test fun `typeTag is injective across structs, arrays, and function types`() {
        assertNotEquals(
            Mangler.typeTag(Types.struct("A_B")),
            Mangler.typeTag(Types.array(Types.struct("A"), Types.ubyte)),
        )
        assertNotEquals(
            Mangler.typeTag(Types.array(Types.ubyte, Types.ubyte, 4)),
            Mangler.typeTag(Types.array(Types.ubyte, Types.ubyte, null)),
        )
        assertNotEquals(
            Mangler.typeTag(Types.function(listOf(Types.ubyte), Types.uword)),
            Mangler.typeTag(Types.function(listOf(Types.ubyte, Types.uword), Types.unit)),
        )
    }
}
```

- [ ] **Step 2: Run `ManglerTest` and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.driver.ManglerTest'
```

Expected: FAIL — `typeTag`, `functionSymbol`, `methodSymbol` do not exist yet.

- [ ] **Step 3: Implement `Mangler.typeTag`, `functionSymbol`, `methodSymbol`**

In `src/main/kotlin/pl/qus/wolin/driver/Mangler.kt`:
```kotlin
object Mangler {
    fun mangle(packageName: String, fileName: String, symbol: String): String =
        listOf(packageName, fileName, symbol).filter { it.isNotEmpty() }.joinToString(".")

    fun typeTag(t: WolinType): String = when (t.kind) {
        TypeKind.UBYTE -> "u8"
        TypeKind.BYTE -> "i8"
        TypeKind.UWORD -> "u16"
        TypeKind.WORD -> "i16"
        TypeKind.BOOL -> "bool"
        TypeKind.UNIT -> "unit"
        TypeKind.FLOAT -> "f32"
        TypeKind.STRING -> "str"
        TypeKind.STRUCT -> {
            val n = t.structName ?: ""
            "S${n.length}_$n"
        }
        TypeKind.TRAIT -> {
            val n = t.traitName ?: ""
            "T${n.length}_$n"
        }
        TypeKind.ARRAY -> {
            val len = t.count?.toString() ?: "d"
            val elem = t.elementType?.let { typeTag(it) } ?: "unit"
            val idx = t.indexType?.let { typeTag(it) } ?: "u8"
            "A${len}_$elem$idx"
        }
        TypeKind.FUNCTION -> {
            val ps = t.params.joinToString("") { typeTag(it) }
            val ret = typeTag(t.retType ?: Types.unit)
            "F${t.params.size}_$ps$ret"
        }
    }

    fun signatureTag(decl: FunDecl): String =
        decl.params.joinToString("$") { typeTag(it.type) }

    fun functionSymbol(prefix: String, decl: FunDecl): String {
        val base = if (decl.isExternal || (decl.name == "main" && decl.params.isEmpty())) {
            decl.name
        } else {
            "${decl.name}\$${signatureTag(decl)}"
        }
        return listOfNotNull(prefix.ifEmpty { null }, base).joinToString(".")
    }

    fun methodSymbol(prefix: String, decl: FunDecl): String =
        listOfNotNull(prefix.ifEmpty { null }, decl.owner, "${decl.name}\$${signatureTag(decl)}")
            .joinToString(".")
}
```

- [ ] **Step 4: Wire `Mangler.functionSymbol` and `Mangler.methodSymbol` into `ModuleEmitter`, `ExprEmitter`, `GlobalInitEmitter`, and `ConstValue`**

1. `ConstValue.kt`: update `FunctionValue` to `data class FunctionValue(val symbol: String) : ConstValue { override val spelling: String = "" }` (or pass `decl: FunDecl, prefix: String` / precomputed `symbol: String`; storing `symbol: String` keeps `ConstValue` decoupled from `FunDecl`).
2. `ModuleEmitter.kt`:
   - Line ~114: `b.startFunction(Mangler.functionSymbol(mangledPrefix, fn), ...)`
   - Line ~132: `b.startFunction(Mangler.methodSymbol(mangledPrefix, fn), ...)`
   - Line ~157 (`externalSymbols`): `Mangler.functionSymbol(mangledPrefix, it)` (remains `"$mangledPrefix.${it.name}"` for `isExternal`).
   - Line ~179 (`emitVtables`): `Mangler.methodSymbol(prefix, it)`
   - Line ~323 (`emitForeignDeclarations`): key `foreign` by `Mangler.functionSymbol(symbol.prefix, symbol.decl)`. Also walk `is MemberAccess -> collectVarRefs(expr.receiver, out)` and `is FunctionLit -> expr.body.forEach { collectStmtVarRefs(it, out) }` in `collectVarRefs`.
   - Line ~341 (`emitForeignDeclarations` methods): `Mangler.methodSymbol(binding.prefix, fn)`
   - Line ~434 (`emitExternalDeclaration`): `Mangler.functionSymbol(prefix, fn)`
   - Line ~469 (`emitFixedFunction`): `Mangler.functionSymbol(prefix, fn)`
3. `ExprEmitter.kt`:
   - Remove local `methodSymbol` helper (lines ~98-99) and import/call `Mangler.methodSymbol`.
   - Line ~338 (`emitVarRef` for `FunSymbol`): `ptrtoint i8* @"${Mangler.functionSymbol(symbol.prefix, symbol.decl)}" to i16`.
   - Line ~1122 (`emitCall` method): `Mangler.methodSymbol(e.methodPrefix, method)`.
   - Line ~1127 (`emitCall` `FunSymbol`): `Mangler.functionSymbol(symbol.prefix, symbol.decl)`.
4. `GlobalInitEmitter.kt`:
   - Line ~185 (`store` for `ConstValue.FunctionValue`): emit `ptrtoint i8* @"${v.symbol}" to i16`.
   - Note: temporarily in `TypeChecker` / `ConstFolder`, construct `ConstValue.FunctionValue(Mangler.functionSymbol(prefix, fn))` (full overload-aware `functionNames` arrives in Task 2).

- [ ] **Step 5: Update existing golden `.ll` files and IR test assertions**

Update expected symbol names in:
- `src/test/resources/golden/add_ubyte.ll`: `@"t.add"` → `@"t.add$u8$u8"`
- `src/test/resources/golden/prefix_postfix.ll`: `@"t.f"` → `@"t.f$"`
- `src/test/resources/golden/when_subject.ll`: `@"t.pick"` → `@"t.pick$u8"`
- `src/test/resources/golden/while_counter.ll`: `@"t.loop"` → `@"t.loop$"`
- `src/test/kotlin/pl/qus/wolin/ir/InlineFunctionIrTest.kt`: `@"t.inc$u8"`, `@"t.heavy$u8"`, `@"t.fast$u8"`, `@"t.fast2$u8"`, `@"t.slow$u8"`, `@"t.irq$"`, `@"t.chrout$u8"`, `@"t.readst$"`, `@"t.Counter.get$"`, `@"t.Counter.bump$u8"`, `@"t.Counter.step$"`
- `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`: `@"t.pick$"`, `@"t.R.held$"`, `@"t.P.get$"`, `@"t.A.twice$"`, `@"t.B.twice$"`, `@"t.P.value$"`, `@"t.Q.value$"`, `@"t.R.area$"`
- `src/test/kotlin/pl/qus/wolin/ir/ExternalFunctionIrTest.kt`: line 35 `@"t.add"` → `@"t.add$u16$u16"` (while `external fun` lines 19, 20, 25, 47 stay `@"t.add"` and `@"t.poke"`!).

- [ ] **Step 6: Run driver + IR tests**

```bash
./gradlew test --tests 'pl.qus.wolin.driver.*' --tests 'pl.qus.wolin.ir.*'
```

Expected: PASS.

---

### Task 2: Overload-aware `Scope`, `ImportResolver`, and `ConstFolder` for free functions

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Scope.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/OverloadTest.kt`

**Interfaces:**
- Consumes: `Ast.Program`, `FileScope`, `FunDecl`, `ImportDecl`, `Mangler.functionSymbol`.
- Produces:
  - `Symbol.FunOverloadSet(val candidates: List<FunSymbol>) : Symbol()` (stored in `Scope` only; never placed in `program.resolved`).
  - `Scope.declareFunction(name: String, symbol: Symbol.FunSymbol)`
  - `ImportResolver.resolveFunctions(name: String, imports: List<ImportDecl>, program: Ast.Program): List<Symbol.FunSymbol>`
  - Duplicate-signature & `external`/`interrupt` overload rejection in `TypeChecker.checkFile`.
  - Ambiguous bare function reference rejection in `TypeChecker.checkVarRef` and `ConstFolder.fold`.

- [ ] **Step 1: Write failing sema tests in `src/test/kotlin/pl/qus/wolin/sema/OverloadTest.kt`**

Test declaration rules and bare references:
```kotlin
package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertTrue

class OverloadTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun checkFiles(vararg files: Pair<String, String>): Ast.Program =
        ProgramBuilder().build(files.map { (n, s) -> SourceFile(n, s) })

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException>("should reject: $src") { check(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `duplicate parameter signature is rejected even with different return type`() {
        assertRejected(
            "fun f(x: ubyte): ubyte { return x }\nfun f(x: ubyte): uword { return x.toUword() }",
            "Duplicate function",
        )
    }

    @Test fun `named enum parameter collides with ubyte overload`() {
        assertRejected(
            "enum Mode { A, B }\nfun f(m: Mode) {}\nfun f(x: ubyte) {}",
            "Duplicate function",
        )
    }

    @Test fun `external function cannot be overloaded`() {
        assertRejected("external fun ext(a: ubyte)\nexternal fun ext(a: uword)", "External function ext cannot be overloaded")
        assertRejected("external fun ext(a: ubyte)\nfun ext(a: uword) {}", "External function ext cannot be overloaded")
        assertRejected("fun ext(a: uword) {}\nexternal fun ext(a: ubyte)", "External function ext cannot be overloaded")
    }

    @Test fun `interrupt function cannot be overloaded`() {
        assertRejected("interrupt fun irq() {}\nfun irq(x: ubyte) {}", "Interrupt handler irq cannot be overloaded")
    }

    @Test fun `ambiguous bare function reference is rejected in local and global init`() {
        assertRejected(
            "fun f(x: ubyte) {}\nfun f(x: uword) {}\nfun main() { var p: uword = f }",
            "Ambiguous function reference f",
        )
        assertRejected(
            "fun f(x: ubyte) {}\nfun f(x: uword) {}\nvar p: uword = f\nfun main() {}",
            "Ambiguous function reference f",
        )
    }

    @Test fun `same-package duplicate signature across files is rejected`() {
        val e = assertThrows<SemaException> {
            checkFiles(
                "a.wtk" to "package p\nfun f(x: ubyte) {}",
                "b.wtk" to "package p\nfun f(x: ubyte) {}\nfun main() {}",
            )
        }
        assertTrue(e.message!!.contains("Duplicate function"), e.message)
    }
}
```

- [ ] **Step 2: Run `OverloadTest` and watch it fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.OverloadTest'
```

Expected: FAIL — duplicates silently overwrite instead of throwing `SemaException`.

- [ ] **Step 3: Update `Scope.kt` and `ImportResolver.kt`**

1. In `Scope.kt`:
   - Add `data class FunOverloadSet(val candidates: List<FunSymbol>) : Symbol()`.
   - Add `fun declareFunction(name: String, symbol: FunSymbol)`:
     - When `names[name]` is null → `names[name] = symbol`
     - When `names[name]` is `FunSymbol` → `names[name] = FunOverloadSet(listOf(existing, symbol))`
     - When `names[name]` is `FunOverloadSet` → `names[name] = FunOverloadSet(existing.candidates + symbol)`
     - Otherwise (existing `DataSymbol` / `StructSymbol` / `EnumSymbol`) → replace or keep? Note: at file scope, functions are declared before globals (`DataSymbol`), so `DataSymbol` continues to overwrite if declared later.
2. In `ImportResolver.kt`:
   - Replace `resolveFunction(...)` with `resolveFunctions(name: String, imports: List<ImportDecl>, program: Ast.Program): List<Symbol.FunSymbol>`:
     - For wildcard `pkg.*`: collect **all** `Symbol.FunSymbol(fn, scope.mangledPrefix)` across all files in `program.files` with `packageName == pkg` and `fn.name == name`.
     - For explicit `pkg.sym`: if `sym == name`, collect **all** `Symbol.FunSymbol(fn, scope.mangledPrefix)` across all files in `program.files` with `packageName == pkg` and `fn.name == sym`.
     - Preserve import order (`for (import in imports)`), deduplicating by `FunDecl` identity (`distinctBy { it.decl }`).
   - Update `resolve(name, imports, program)`:
     ```kotlin
     val fns = resolveFunctions(name, imports, program)
     if (fns.size == 1) return fns.single()
     if (fns.size > 1) return Symbol.FunOverloadSet(fns)
     return resolveGlobal(name, imports, program)
         ?: resolveStruct(name, imports, program)
         ?: resolveEnum(name, imports, program)
     ```
   - Notice: `resolveGlobal` line 127 should also pass `global.isConst` (match line 109) if not already, and `resolve` returns `FunSymbol` for 1 match and `FunOverloadSet` for >1 matches.

- [ ] **Step 4: Register overloads & check duplicates in `TypeChecker.kt` and `ConstFolder.kt`**

1. Add helper `sameParams(a: FunDecl, b: FunDecl): Boolean`:
   ```kotlin
   private fun sameParams(a: FunDecl, b: FunDecl): Boolean =
       a.params.size == b.params.size &&
           a.params.zip(b.params).all { (x, y) -> sameType(x.type, y.type) }
   ```
   (And `sameSignature` reuses `sameParams(a, b) && sameType(a.retType ?: Types.unit, b.retType ?: Types.unit)`.)
2. Add `registerFunction(targetScope: Scope, fn: FunDecl, prefix: String)` used in `TypeChecker.checkFile`:
   - Inspect existing functions in `targetScope.lookupLocal(fn.name)`:
     - Extract existing `FunSymbol` list (`FunSymbol` -> `[s]`, `FunOverloadSet` -> `s.candidates`, else `emptyList()`).
     - If `fn.isExternal` and `existing.isNotEmpty()`, or `existing.any { it.decl.isExternal }` → `throw SemaException("External function ${fn.name} cannot be overloaded")`.
     - If `fn.isInterrupt` and `existing.isNotEmpty()`, or `existing.any { it.decl.isInterrupt }` → `throw SemaException("Interrupt handler ${fn.name} cannot be overloaded")`.
     - If `existing.any { it.decl !== fn && sameParams(it.decl, fn) }` → `throw SemaException("Duplicate function ${signatureText(fn)}")`.
     - If `existing.none { it.decl === fn }`, call `targetScope.declareFunction(fn.name, Symbol.FunSymbol(fn, prefix))`.
   - Call `registerFunction` for:
     - `fileScope.functions` (`fileScope.mangledPrefix`)
     - same-package `other.functions` (`other.mangledPrefix`)
     - explicit `import pkg.fnName`: call `importResolver.resolveFunctions(imported, listOf(import), program)` and `registerFunction` for each returned `FunSymbol` (rejecting `"Cannot resolve import ..."` only if neither functions nor globals/structs/enums resolved).
3. Update `TypeChecker.lookupFunctions(name: String)` / `lookup(name: String)`:
   - Note: when `scope.lookup(name)` finds a `FunSymbol` or `FunOverloadSet` at `globals` AND there are wildcard imports in `fileImports`, also include `importResolver.resolveFunctions(name, fileImports.filter { it.path.endsWith(".*") }, program)` (deduplicated by `decl` identity)!
   - When an inner scope (`fnScope` / `blockScope`) declares a `DataSymbol` (`var f: ...`), `scope.lookup(name)` hits the inner `DataSymbol` BEFORE reaching `globals`, so local shadowing still works identically!
4. Update `TypeChecker.checkVarRef`:
   - `is Symbol.FunSymbol -> expr.type = Types.uword`
   - `is Symbol.FunOverloadSet -> throw SemaException("Ambiguous function reference ${expr.name}")`
5. Update `TypeChecker.checkFile`'s `functionNames` and `ConstFolder.fold`:
   - Change `functionNames` from `Map<String, String>` to `Map<String, List<Symbol.FunSymbol>>` (populated from all visible local + same-package + imported functions).
   - In `ConstFolder.fold` (`is VarRef`):
     - Look up `val fns = functionNames[expr.name]`
     - If `fns != null && fns.size == 1` → `val fn = fns.single(); ConstValue.FunctionValue(Mangler.functionSymbol(fn.prefix, fn.decl))`
     - If `fns != null && fns.size > 1` → `throw SemaException("Ambiguous function reference ${expr.name}")`
     - Else `constSoFar[expr.name]` (and notice if `constSoFar` contains a global shadowing an outer function, or if `checkVarRef` ran on `global.init` first — actually `checkExpr(ini, declared)` already ran on line 918 and checked `checkVarRef` before `ConstFolder.fold` runs on line 941!).

- [ ] **Step 5: Run `OverloadTest` and existing sema tests**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.*'
```

Expected: PASS.

---

### Task 3: Two-pass overload resolution for free function calls

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/OverloadTest.kt`

**Interfaces:**
- Consumes: `Call`, `List<FunDecl>` / `List<Symbol.FunSymbol>`, `isContextualIntLiteral`, `fits`, `sameType`, `checkExpr`.
- Produces: shared `resolveOverload(name: String, candidates: List<FunDecl>, args: List<Expr>): FunDecl` (or `Int` index into `candidates`, so callers can map back to `Symbol.FunSymbol`, `MethodBinding`, or trait slot index cleanly).

- [ ] **Step 1: Add failing call-resolution tests to `OverloadTest.kt`**

Add tests covering:
1. Overload by arity: `fun f(): ubyte` + `fun f(x: ubyte): ubyte` + `fun f(x: ubyte, y: ubyte): ubyte`.
2. Overload by parameter type: `fun f(x: ubyte): ubyte` + `fun f(x: uword): uword` + `fun f(x: string): ubyte` + `fun f(x: bool): ubyte`.
3. Contextual integer literals:
   - `f(1)` with `f(ubyte)` and `f(uword)` resolves to `f(ubyte)` (return type `ubyte`).
   - `f(300)` with `f(ubyte)` and `f(uword)` resolves to `f(uword)` (return type `uword`).
   - `f(-1)` with `f(byte)` and `f(uword)` resolves to `f(byte)`.
   - `f(1)` with `f(byte)` and `f(uword)` is rejected (`Ambiguous overload for call to f`).
   - `f(1.toUword())` with `f(byte)` and `f(uword)` resolves to `f(uword)`.
   - `f(1)` with ONLY `f(uword)` still resolves to `f(uword)` (contextual literal typing preserved).
4. `FunctionLit` arguments:
   - `apply(5, { x -> x + 1 })` where `apply(ubyte, (ubyte)->ubyte)` and `apply(uword, (uword)->uword)` exist (`5` picks `ubyte` in Pass 1, then `{ x -> x + 1 }` is typed as `(ubyte)->ubyte`).
   - `apply({ x -> x + 1 })` with `apply((ubyte)->ubyte)` and `apply((uword)->uword)` is rejected (`Ambiguous overload`).
   - `apply({ x -> x + 1 })` with `apply((ubyte)->ubyte)` and `apply((ubyte, ubyte)->ubyte)` picks 1-param lambda overload.
5. Error cases:
   - Wrong arity when >1 overloads exist: `No overload of f takes 3 arguments`.
   - Wrong argument type: `No matching overload for call to f(...)`.
   - Wildcard import collision (`import a.*` + `import b.*` both defining `f(ubyte)`): `Ambiguous overload for call to f`.
6. Local variable shadowing: local `var f: (ubyte)->ubyte` shadows top-level overloaded `fun f`.
7. `Ast.Program.resolved[callee]` points to the exact selected `Symbol.FunSymbol`.

- [ ] **Step 2: Run `OverloadTest` and watch new tests fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.OverloadTest'
```

Expected: FAIL — `checkCall` rejects `Symbol.FunOverloadSet`.

- [ ] **Step 3: Implement `resolveOverload` and wire into `checkCall` for free functions**

In `TypeChecker.kt`:
1. Add `literalValue(expr: Expr): Long` for `isContextualIntLiteral(expr)`:
   - `IntLit` → `expr.value`
   - `UnaryOp("-", IntLit)` → `-expr.operand.value`
   - `UnaryOp("+", IntLit)` → `expr.operand.value`
2. Implement `resolveOverload(name: String, candidates: List<FunDecl>, expr: Call): Int`:
   - Filter `arityIndices = candidates.indices.filter { candidates[it].params.size == expr.args.size }`.
   - If `arityIndices.isEmpty()`:
     - If `candidates.size == 1`: throw `SemaException("Function $name expects ${candidates[0].params.size} arguments but got ${expr.args.size}")`
     - Else: throw `SemaException("No overload of $name takes ${expr.args.size} arguments")`
   - If `arityIndices.size == 1`:
     - `val idx = arityIndices.single()`
     - `checkCallArgs(expr, name, candidates[idx].params)`
     - `return idx`
   - Multiple arity matches (`arityIndices.size > 1`):
     - Pre-check non-`FunctionLit` args once with `expected = null`:
       `val argTypes = expr.args.map { arg -> if (arg is FunctionLit) null else checkExpr(arg, null) }`
     - Helper `matchesExact(fn: FunDecl): Boolean`: for each `i`, if `expr.args[i] is FunctionLit` check `fn.params[i].type.kind == TypeKind.FUNCTION && fn.params[i].type.params.size == expr.args[i].params.size`, else `sameType(argTypes[i]!!, fn.params[i].type)`.
     - **Pass 1:** `val exact = arityIndices.filter { matchesExact(candidates[it]) }`
       - If `exact.size == 1`: check any `FunctionLit` args against `candidates[exact.single()].params[i].type`, return `exact.single()`.
       - If `exact.size > 1`: throw `SemaException("Ambiguous overload for call to $name")`.
     - **Pass 2:** Helper `matchesContextual(fn: FunDecl): Boolean`: for each `i`, if `isContextualIntLiteral(expr.args[i])` check `fn.params[i].type.isInteger && fits(literalValue(expr.args[i]), fn.params[i].type)`, else if `expr.args[i] is FunctionLit` check `FUNCTION` kind + arity, else `sameType(argTypes[i]!!, fn.params[i].type)`.
       `val contextual = arityIndices.filter { matchesContextual(candidates[it]) }`
       - If `contextual.size == 1`:
         `val chosen = contextual.single()`
         Re-check `isContextualIntLiteral` and `FunctionLit` args with `checkExpr(expr.args[i], candidates[chosen].params[i].type)` so literal AST types match the chosen parameter types.
         Return `chosen`.
       - If `contextual.size > 1`: throw `SemaException("Ambiguous overload for call to $name")`.
       - Else:
         `val argDesc = expr.args.indices.joinToString(", ") { i -> argTypes[i]?.toString() ?: "lambda" }`
         throw `SemaException("No matching overload for call to $name($argDesc)")`.
3. In `checkCall`:
   - Handle `is Symbol.FunSymbol` via `resolveOverload` (single candidate, or combined with wildcard imports if any — note: combine `lookup(callee.name)` with wildcard-imported `resolveFunctions` when `symbol` is `FunSymbol` or `FunOverloadSet`, checking for wildcard ambiguity on duplicate `sameParams`!).
   - Handle `is Symbol.FunOverloadSet`: call `resolveOverload(callee.name, candidates.map { it.decl }, expr)`, get `chosenSymbol = candidates[chosenIdx]`, set `resolved[callee] = chosenSymbol`, `callee.type = functionTypeOf(chosenSymbol.decl)`, `expr.type = chosenSymbol.decl.retType ?: Types.unit`.

- [ ] **Step 4: Run `OverloadTest` and all sema tests**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.*'
```

Expected: PASS.

---

### Task 4: Method and trait overloading (`TypeChecker`)

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/OverloadTest.kt`

**Interfaces:**
- Consumes: `TraitDecl`, `ImplDecl`, `MethodBinding`, `methodsByStruct`, `resolveOverload`.
- Produces:
  - `methodsByStruct: IdentityHashMap<StructDecl, LinkedHashMap<String, MutableList<MethodBinding>>>`
  - Overloaded trait methods (`checkTraitDecl`, `effectiveMethods`, `checkCall` on `TypeKind.TRAIT` setting `expr.traitSlot`)
  - Overloaded inherent and combined impl methods (`checkCall` on `TypeKind.STRUCT` setting `expr.resolvedMethod` and `expr.methodPrefix`).

- [ ] **Step 1: Add failing method & trait overload tests to `OverloadTest.kt`**

Test:
1. Overloaded inherent methods in one `impl Struct { ... }` block (by arity and by parameter type) + calling `this.m(...)` inside a method.
2. Overloaded inherent methods split across two `impl Struct { ... }` blocks.
3. Inherent method + trait method sharing a name with different parameter lists on the same struct.
4. Overloaded methods in a `trait` (`trait Canvas { fun draw(x: ubyte); fun draw(x: uword) }`), implemented in `impl R : Canvas`, with both static calls (`r.draw(1)`, `r.draw(300)`) and dynamic trait calls (`var c: Canvas = r; c.draw(1); c.draw(300)`), verifying `expr.traitSlot` indices `0` and `1` respectively!
5. Default body for one overload of a trait method while overriding the other overload.
6. Rejections:
   - Duplicate `(name, paramTypes)` in a `trait` (`Duplicate method draw in trait Canvas`).
   - Duplicate `(name, paramTypes)` across inherent/trait `impl`s on the same struct (`Duplicate method draw in struct R`).
   - Trait impl with wrong parameter type for an overloaded trait method (`Trait Canvas does not declare method`).
   - Trait impl missing one abstract overload (`Impl of trait Canvas for R is missing method draw`).
   - Method name still collides with struct field name (`collides with a field`).

- [ ] **Step 2: Run `OverloadTest` and watch method/trait tests fail**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.OverloadTest'
```

Expected: FAIL — `Duplicate method` thrown for overloads with distinct signatures.

- [ ] **Step 3: Update `methodsByStruct`, `checkTraitDecl`, `effectiveMethods`, and `checkCall` in `TypeChecker.kt`**

1. Change `methodsByStruct` type to `IdentityHashMap<StructDecl, LinkedHashMap<String, MutableList<MethodBinding>>>()`.
2. In `checkTraitDecl`:
   - Keep `seen = mutableListOf<FunDecl>()`.
   - Call `checkMethodSignature(method, null)` **before** checking `seen` (so `param.type` is resolved!).
   - If `seen.any { it.name == method.name && sameParams(it, method) }` → `throw SemaException("Duplicate method ${method.name} in trait ${decl.name}", decl.line)`.
   - `seen += method`.
3. In `effectiveMethods(impl, struct, trait)`:
   - Replace `ownNames` `Set<String>` check with checking for duplicate `(method.name, paramTypes)` inside `impl.methods`:
     if any prior `m` in `impl.methods` has `m.name == method.name && sameParams(m, method)`, throw `SemaException("Duplicate method ${method.name} in struct ${struct.name}", impl.line)`.
   - If `trait == null`: return `impl.methods.map { it.copy(owner = struct.name, traitName = null) }`.
   - If `trait != null`:
     - Validate every `own` in `impl.methods`:
       - `val sameNameInTrait = trait.methods.filter { it.name == own.name }`
       - If `sameNameInTrait.isEmpty()` → `throw SemaException("Trait ${trait.name} does not declare method ${own.name}", impl.line)`.
       - `val matched = sameNameInTrait.firstOrNull { sameParams(it, own) }`
       - If `matched == null`:
         - If `sameNameInTrait.size == 1` → `throw SemaException("Method ${own.name} does not match trait ${trait.name}: expected ${signatureText(sameNameInTrait.single())}, got ${signatureText(own)}", impl.line)`.
         - Else → `throw SemaException("Trait ${trait.name} does not declare method ${signatureText(own)}", impl.line)`.
       - If `!sameType(matched.retType ?: Types.unit, own.retType ?: Types.unit)` → `throw SemaException("Method ${own.name} does not match trait ${trait.name}: expected ${signatureText(matched)}, got ${signatureText(own)}", impl.line)`.
     - Build `effective` in `trait.methods` declaration order:
       - Find `own = impl.methods.firstOrNull { it.name == traitMethod.name && sameParams(it, traitMethod) }`.
       - If `own == null`: require `!traitMethod.isAbstract` (else `Impl of trait ${trait.name} for ${struct.name} is missing method ${traitMethod.name}`), copy default body with `owner = struct.name, traitName = trait.name`.
       - Else: `own.copy(owner = struct.name, traitName = trait.name)`.
4. In `prepareTraitsAndImpls`:
   - `val list = table.getOrPut(method.name) { mutableListOf() }`
   - If `list.any { sameParams(it.decl, method) }` → `throw SemaException("Duplicate method ${method.name} in struct ${struct.name}", impl.line)`.
   - `list += binding`, `methodBindings += binding`.
5. In `checkCall` (`callee is MemberAccess`):
   - For `TypeKind.TRAIT`:
     - `val matching = trait.methods.withIndex().filter { it.value.name == callee.name }`
     - If `matching.isEmpty()` → `throw SemaException("Trait ${trait.name} has no method ${callee.name}")`.
     - `val chosenIdx = resolveOverload(callee.name, matching.map { it.value }, expr)`
     - `val chosen = matching[chosenIdx]`
     - `expr.traitSlot = chosen.index`
     - `expr.type = chosen.value.retType ?: Types.unit`
   - For `TypeKind.STRUCT`:
     - `val candidates = methodsByStruct[owner]?.get(callee.name)`
     - If `candidates.isNullOrEmpty()` → `throw SemaException("Struct ${owner.name} has no method ${callee.name}")`.
     - `val chosenIdx = resolveOverload(callee.name, candidates.map { it.decl }, expr)`
     - `val binding = candidates[chosenIdx]`
     - `expr.resolvedMethod = binding.decl`
     - `expr.methodPrefix = binding.prefix`
     - `expr.type = binding.decl.retType ?: Types.unit`

- [ ] **Step 4: Run all sema tests including `TraitTest` and `OverloadTest`**

```bash
./gradlew test --tests 'pl.qus.wolin.sema.*'
```

Expected: PASS.

---

### Task 5: IR tests, VICE 6502 integration tests, and documentation (`../../../reference/REFERENCE.md`, `TODO.md`)

**Files:**
- Create: `src/test/kotlin/pl/qus/wolin/ir/OverloadIrTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/OverloadTest.kt`
- Modify: `../../../reference/REFERENCE.md`
- Modify: `TODO.md`

**Interfaces:**
- Consumes: `CompilerPipeline`, `ProgramBuilder`, `ViceRunner`.
- Produces: verified LLVM IR output for overloaded functions/methods/traits/foreign declarations, verified 6502 execution under VICE, and updated `../../../reference/REFERENCE.md` + `TODO.md`.

- [ ] **Step 1: Write IR tests in `src/test/kotlin/pl/qus/wolin/ir/OverloadIrTest.kt`**

Verify emitted LLVM IR for:
1. Overloaded free functions (`add(ubyte, ubyte)` → `@"t.add$u8$u8"`, `add(uword, uword)` → `@"t.add$u16$u16"`) and distinct `call` targets.
2. Overloaded inherent struct methods (`@"t.Box.set$u8"` vs `@"t.Box.set$u8$u8"`).
3. Overloaded trait methods + vtable entries (`@"vt.t.Box.Canvas" = constant [2 x ptr] [ptr @"t.Box.draw$u8", ptr @"t.Box.draw$u16"]`) and dynamic `getelementptr` slot `0` vs `2` (`slot * 2`).
4. Multi-file foreign declarations: `app.wtk` calling both `lib.add(ubyte, ubyte)` and `lib.add(uword, uword)` emits two distinct `declare` lines.

- [ ] **Step 2: Write VICE 6502 integration tests in `src/test/kotlin/pl/qus/wolin/it/OverloadTest.kt`**

Verify real 6502 execution (`ViceRunner`):
1. Overloaded free functions (`add(ubyte, ubyte)` and `add(uword, uword)` and `add(ubyte)`), checking both contextual literal dispatch (`add(1, 2)` vs `add(300, 400)`) and variable dispatch.
2. Overloaded inherent struct methods (including `this.set(x)` calling `this.set(x, 0)`).
3. Overloaded trait methods dispatched dynamically through a trait variable / trait array (`shapes[0].draw(1)` and `shapes[0].draw(300)`).
4. Multi-file imported overloaded functions (`import lib.calc` / `import lib.*`).

- [ ] **Step 3: Run IR and IT tests**

```bash
./gradlew test --tests 'pl.qus.wolin.ir.OverloadIrTest' --tests 'pl.qus.wolin.it.OverloadTest'
```

Expected: PASS.

- [ ] **Step 4: Update `../../../reference/REFERENCE.md` and `TODO.md`**

- In `../../../reference/REFERENCE.md`:
  - Document free-function, inherent-method, and trait-method overloading, overload resolution rules (arity + parameter types, contextual integer literals, ambiguity errors), non-overloadable `external fun` / `interrupt fun`, and parameter-type name mangling (keeping `main` and `external fun` unmangled).
  - Remove `method overloading` from the "Not supported" list on line ~529.
- In `TODO.md`:
  - Mark `- [x] **Function and Method overloading**` (or move to landed section if appropriate) with links to the design spec and implementation plan.

- [ ] **Step 5: Run full test suite**

```bash
./gradlew test
```

Expected: PASS across all parser, driver, sema, IR, and 6502 integration tests.
