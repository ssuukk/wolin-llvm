# Owning Pointers (`own T`), Borrows (`T^`), and `Drop` Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a 2-byte owning pointer `own T` for C64 heap structs with automatic `Drop` at every scope exit, move semantics, best-effort move checking, and non-owning `T^`/`var T^` borrows; `heapNew` returns `own T` with no compatibility shim.

**Architecture:** `own T` is a new `TypeKind.OWN` scalar (2 bytes, resolved element type). Ownership state is analyzed in a focused `sema/Ownership.kt` checker; moves copy the handle and zero the source; cleanup is registered in the existing `StmtEmitter` `activeDefers` stack as a drop kind (null test → static `impl Drop` call → `heapFree`). Bare `T^` view types, already parsed and currently rejected for parameters, become borrow parameters with auto-borrow from owners.

**Tech Stack:** Kotlin, ANTLR4, LLVM IR, LLVM-MOS, JUnit 5, VICE (`x64sc`), `stdlib/wolin/heap.wtk`.

**Spec:** `docs/superpowers/specs/2026-12-08-owning-pointers-and-drop-design.md`

## Global Constraints

- `own T` is 2 bytes; no implicit `own T` ↔ `uword` conversion.
- Clean cutover: `heapNew<T>` returns `own T`; no `heapNewOwned`, no aliases, no deprecations.
- No migration concerns: update every call site, example, and test.
- v1 scope: `own` only in locals, parameters, and returns. Rejected in struct fields, arrays, globals, trait values, non-inlined closures, `const`, and interrupt handlers.
- Temp owners are rejected (`own T must be bound to a local variable`); no temporary cleanup stack.
- Moves zero the source; drop always null-tests first.
- Drop order is LIFO, interleaved with `defer` by declaration order; `return` expression evaluates first.
- `__ownFromUword<T>` is callable only from package `wolin`.
- Every check runs on the narrowest tests first; full `./gradlew test` and `make` only in the final task.

## Review Focus

- Drop lost on an early exit (return/break/continue/label/non-local return) → leak; pinned by `OwnRunTest` counters and `heapBytesUsed() == 0`.
- Double drop or drop through a moved/zero handle → must be guarded by the null test; pinned by `OwnIrTest` and `OwnRunTest`.
- Use-after-move through branch joins and loops → compile error; pinned by `OwnTest`.
- Borrow captured by a non-inlined closure escaping the owner → compile error; pinned by `OwnTest` and `OwnIrTest`.
- Heap allocation reachable from an interrupt handler → compile error (direct or transitive); pinned by `OwnTest`.

---

### Task 1: `own T` syntax, type kind, resolution, and size

**Files:**
- Modify: `src/main/antlr/KotlinLexer.g4` (keywords near `VAL`)
- Modify: `src/main/antlr/KotlinParser.g4` (`typeReference`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt` (`TypeKind`, `toString`, `sizeOf`, `sameType`, `assignableTo`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`buildTypeReference`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`resolveType`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/SizeOfIrTest.kt` (add case)

**Interfaces:**
- Consumes: existing `WolinType(kind, elementType)`, `resolveType(type, line)`, `TypeMapper.ir(type)`.
- Produces: `TypeKind.OWN`; `own T` prints as `own T`; `sizeOf(own T) == 2`; IR type `IrType.Ptr`; `sameType(own A, own B)` iff `sameType(A, B)`; `assignableTo` accepts only identical `own` types.

- [ ] **Step 1: Write failing sema tests**

`OwnTest.kt`: helper `check(src)` builds and checks like `StructTest` does.

```kotlin
@Test fun `own struct parameter and return types are accepted`() {
    check("""
        struct E { var hp: ubyte }
        fun f(e: own E) {}
        external fun g(): own E
    """.trimIndent())
}

@Test fun `own rejects non-struct elements and is distinct from the element`() {
    rejects("fun main() { var e: own ubyte; while (true) {} }", "own")
    rejects("struct E { var v: own ubyte }\nfun main() {}", "own")
    rejects("struct E { var hp: ubyte }\nfun main() { var e: own E; var u: uword = e; while (true) {} }", "Attempt reassign")
}
```

Local declarations (and the initializer requirement) are covered by Task 2.

`SizeOfIrTest` add: `const val N: uword = sizeOf<own E>()` emits `i16 2`.

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest" --tests "pl.qus.wolin.ir.SizeOfIrTest"`
Expected: FAIL — `own` not parsed / unknown type.

- [ ] **Step 3: Implement**

- Lexer: `OWN: 'own' ;` beside `VAL`.
- Parser: add `| OWN typeReference` to `typeReference`.
- `Types.kt`: add `OWN`; `toString` → `"own ${elementType ?: "?"}"`; `sizeOf` → `2`; `sameType` and `assignableTo` compare element types only for `OWN`.
- `TypeMapper.ir`: `OWN -> IrType.Ptr`; `irReturn` keeps scalar return.
- `AstBuilder.buildTypeReference`: parse `OWN typeReference`, require the inner element to be a named struct at sema time, return `Types.own(inner)`; add `Types.own(element)`.
- `TypeChecker.resolveType`: resolve element; reject non-struct and nested `own own T`; do not yet require a Drop impl or an initializer (Tasks 2/4).

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest" --tests "pl.qus.wolin.ir.SizeOfIrTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/antlr/KotlinLexer.g4 src/main/antlr/KotlinParser.g4 \
  src/main/kotlin/pl/qus/wolin/sema/Types.kt \
  src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt \
  src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt \
  src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt \
  src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt \
  src/test/kotlin/pl/qus/wolin/ir/SizeOfIrTest.kt
git commit -m "feat: add own T type and sizeOf support"
```

---

### Task 2: Owner storage, field/method access, move lowering, and drop on normal exit and `return`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`VarStorage`, `emitVarRef`/`structBase`, assignment/move)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`DeferScope`, `emitLocalDecl`, `startFunction`, cleanup emission)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (initializer required; Drop impl lookup; method call on owner)
- Modify: `stdlib/wolin/heap.wtk` (`heapNew` returns `own T`; add `trait Drop { fun drop() }`; add `__ownFromUword<T>`)
- Create: `src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`

**Interfaces:**
- Consumes: Task 1 `TypeKind.OWN`, `Types.own`.
- Produces:
  - `VarStorage.Owned(val slot: IrValue, val isVolatile: Boolean = false)` — the slot holds the 2-byte handle.
  - `stdlib/wolin/heap.wtk`: `inline fun <T> heapNew(body: (var view: T^) -> unit): own T`; `fun __ownFromUword<T>(addr: uword): own T` (sema allows only package `wolin`).
  - `DeferScope.kind: CleanupKind` where `CleanupKind.Drop(handleSlot, dropSymbol, freeSymbol)` is one variant; `dropSymbol` is the mangled `T.drop` impl symbol.

- [ ] **Step 1: Write failing IR and 6502 tests**

`OwnIrTest` (use `ProgramBuilder` + `ModuleEmitter`, copy `HeapClosureIrTest` shape, include a minimal heap stub with `heapAlloc`, `heapFree`, `__ownFromUword` back to `0`):

```kotlin
@Test fun `owner local emits move store, drop call, null test, and heapFree`() {
    val out = irForMain("""
        struct E { var hp: ubyte }
        impl E : Drop { fun drop() {} }
        fun scoped(): ubyte {
            val e: own E = heapNew<E> { v -> v.hp = 90 }
            return e.hp
        }
    """.trimIndent())
    assertTrue(out.contains("\"E.drop"), out)
    assertTrue(out.contains("icmp ne i16"), out)
    assertTrue(out.contains("heapFree"), out)
}
```

`OwnRunTest` (copy `HeapClosureRunTest.runProgram`, stdlib `wolin/heap.wtk`):

```kotlin
val mem = runProgram("""
    var out: ubyte[16]^0x0400
    var drops: ubyte = 0
    struct E { var hp: ubyte }
    impl E : Drop { fun drop() { drops++ } }
    impl E { fun hit(n: ubyte): ubyte { this.hp -= n; return this.hp } }
    fun make(): own E { return heapNew<E> { v -> v.hp = 90 } }
    fun scoped(): ubyte {
        val e: own E = make()
        val a: ubyte = e.hp
        e.hit(5)
        return e.hp + a
    }
    fun main() {
        out[0] = scoped()
        out[1] = drops
        out[2] = heapBytesUsed().lo
        out[3] = heapBytesUsed().hi
        out[4] = 0x77
        while (true) {}
    }
""".trimIndent())
```

Assert `177` (90+85), `drops == 1`, `heapBytesUsed() == 0`, marker.

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew test --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest"`
Expected: FAIL — compile errors (heapNew returns uword; own has no storage/drop).

- [ ] **Step 3: Implement**

- `VarStorage.Owned(slot)`: `emitVarRef` loads the handle; `structBase` uses that load as the object address; `resolveVarStorage` returns it for `own` locals and spilled `own` params.
- `startFunction`: spill each `own` parameter into an entry `alloca` and declare it `Owned`; register its drop at function scope.
- `emitLocalDecl`: require an initializer at sema; evaluate it as a move, store the handle, declare the local `Owned`, and push a `DeferScope` drop entry.
- Move lowering helper in `ExprEmitter`: `emitMove(expr): IrValue` — for an `own` lvalue: load handle, store `null` into the slot, return the handle; for a call/rvalue: evaluate.
- Assignment to an `own` local: evaluate RHS first, inline-drop the old object (null test, `drop`, `heapFree`), then store the new handle.
- `DeferScope` gains a cleanup kind; `emitDeferBody` (and the drop variant) emits:
  ```
  %h = load ptr, ptr %slot
  %is0 = icmp eq ptr %h, null
  br i1 %is0, label %after, label %drop
  drop: call void @"<T.drop>"(ptr %h)
        call void @"<heapFree>'(i16 %h16)
        br label %after
  after:
  ```
- Drop impl lookup: `TypeChecker` finds `impl T : Drop` in visible scopes; missing → `own T has no Drop impl`; store the symbol on the local/param cleanup (add to `LocalDecl`/`FunDecl` or a checker side map).
- `stdlib/wolin/heap.wtk`: `heapNew` body allocates and returns `__ownFromUword<T>(addr)`; `__ownFromUword` is a compiler-recognized intrinsic (declared as a generic `external fun` in the library and special-cased in sema/emission like `freeClosure`), not a linked symbol. Sema allows calls only from package `wolin`.
- Update existing `heapNew` call sites: `C64HeapItTest` raw-handle case → `heapAlloc` + `heapWrite<Node>`; `examples/heap.wtk` collection handles → `heapAlloc` + `heapWrite/heapRead`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew test --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest" --tests "pl.qus.wolin.it.C64HeapItTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt \
  src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt \
  src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt \
  stdlib/wolin/heap.wtk \
  src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt \
  src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt \
  src/test/kotlin/pl/qus/wolin/it/C64HeapItTest.kt \
  examples/heap.wtk
git commit -m "feat: own storage, access, move lowering, and Drop on return"
```

---

### Task 3: Drop on every exit path (break, continue, labels, inlined non-local return)

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`emitDefersDownTo`, `emitDefersDownToNonDestructive`, `emitDefersUntilLabel`, `emitDefersToBase`, inlined-lambda frames)
- Test: `src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt`

**Interfaces:**
- Consumes: Task 2 `DeferScope` drop kind and cleanup emitter.
- Produces: every existing defer cleanup path handles drop entries; no new public API.

- [ ] **Step 1: Write failing tests**

`OwnIrTest`: a function with `for` + `break`/`continue` + labelled jumps + an `inline fun` lambda with non-local `return`, each branch allocating an owner and returning; assert the `drop`/`heapFree` call count matches the exits.

`OwnRunTest` add:

```kotlin
fun scan(): ubyte {
    var n: ubyte = 0
    for (i: ubyte in 0 until 4) {
        val e: own E = make()
        if (i == 1) continue
        if (i == 2) break
        n += e.hp
    }
    return n
}
inline fun useIt(body: () -> ubyte): ubyte { return body() }
fun abort(): ubyte {
    val e: own E = make()
    return useIt { return e.hp }   // non-local return moves the result, drops e
}
```

Assert `drops == 2` after `scan`, `drops == 3` after `abort`, `heapBytesUsed() == 0`.

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew test --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest"`
Expected: FAIL — drops missing on `break`/`continue`/non-local return.

- [ ] **Step 3: Implement**

Route all cleanup helpers through one `emitCleanup(scope)` that switches on the `CleanupKind`; ensure the inlined-lambda frame's defer base includes drop entries registered in the spliced body; verify `return` emits drops after evaluating the return expression. No new syntax.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew test --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt \
  src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt \
  src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt
git commit -m "feat: drop owners on every exit path"
```

---

### Task 4: Best-effort ownership checker

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/sema/Ownership.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (delegate local/assign/return/var-ref checks)
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`

**Interfaces:**
- Consumes: Task 1 `TypeKind.OWN`, Task 2 move/rvalue conventions.
- Produces: `enum class OwnState { OWNED, MOVED, MAYBE_MOVED }`; `class Ownership` with `state(symbol)`, `move(symbol)`, `use(symbol, line)`, `merge(a, b)`, `enterLoop()/leaveLoop()`; diagnostics:
  - `own T must be bound to a local variable`
  - `use of moved value e`
  - `e may have been moved`

- [ ] **Step 1: Write failing sema tests**

```kotlin
@Test fun `own values move once and cannot be reused`() {
    rejects("""
        struct E { var hp: ubyte }
        impl E : Drop { fun drop() {} }
        fun f(e: own E) {}
        fun main() {
            val a: own E = heapNew<E> { v -> v.hp = 1 }
            val b: own E = a
            f(a)                      // use of moved value
        }
    """.trimIndent(), "moved value")
}

@Test fun `own move through an inlined lambda is allowed, through a non-inlined one rejected`() { ... }
@Test fun `branch and loop use-after-move are rejected`() { ... }
@Test fun `temporary owners are rejected`() {
    rejects("fun main() { heapNew<E> { v -> v.hp = 1 }.hp }", "bound to a local variable")
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest"`
Expected: FAIL — checker absent.

- [ ] **Step 3: Implement**

Track a per-scope map keyed by `Symbol.DataSymbol`; `if`/`when` merge to `MAYBE_MOVED`; loops conservatively mark a variable moved on the back edge if it moved in the body; inline-lambda bodies share the enclosing map (predicate is splice context, not `lambdaDepth`); non-inlined lambda bodies get a copy and reject `own` captures. Reject `own` in struct fields, arrays, globals, and non-inlined closures here.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/Ownership.kt \
  src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt \
  src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt
git commit -m "feat: best-effort own move checking"
```

---

### Task 5: Borrow parameters (`T^`, `var T^`) with auto-borrow

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`buildParam` only)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (param resolution, call checking, mutability, escape)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`VarStorage.Dynamic` binding for borrow params)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (argument lowering for borrow params)
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt`

**Interfaces:**
- Consumes: Task 2 `Owned` storage and move helper; existing `FunctionParamSpec(isView, isReadOnly)`, `VarStorage.Dynamic`.
- Produces: `fun damage(e: var E^, n: ubyte)`; `fun peek(e: val E^): ubyte`; auto-borrow from `own E`, struct lvalue, field, or array element. `buildParam` accepts `info.isView` for every function kind; `buildLocal`/`buildGlobal` still reject views.

- [ ] **Step 1: Write failing tests**

Sema: passing `own E` to `T^` does not move (later use is legal); `var T^` rejects a `val` root; non-inlined closure capturing a borrow is rejected.

IR: borrow parameter lowers to a `ptr` argument and a dynamic view base, no copy.

VICE:

```kotlin
fun damage(e: var E^, n: ubyte) { e.hp -= n }
fun peek(e: val E^): ubyte { return e.hp }
fun run(): ubyte {
    val e: own E = make()
    damage(e, 10)
    return peek(e)          // 80
}
```

Assert 80, one drop, heap empty; a second test passes `e` to a `T^` param twice and then moves it.

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest" --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest"`
Expected: FAIL — `Borrowed view type T^ is only allowed as a lambda parameter type`.

- [ ] **Step 3: Implement**

- `AstBuilder.buildParam`: keep `info.isView` instead of throwing; globals/locals keep the rejection.
- `TypeChecker`: resolve the view element; add the parameter with `isView` mode; bind `VarStorage` as a pointer parameter; in call checking, auto-borrow `own T`, struct lvalues, fields, and elements; reject `val` roots for `var T^`; propagate `borrowDepth` so escaping captures are rejected.
- IR: pass the object address (`emitMove` must not run for borrow params); inside the callee the param is `VarStorage.Dynamic` over the pointer.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest" --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt \
  src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt \
  src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt \
  src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt \
  src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt \
  src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt \
  src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt
git commit -m "feat: add T^ borrow parameters and auto-borrow"
```

---

### Task 6: OOM zero owner, interrupt heap ban, and `__ownFromUword` restriction

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (drop null test already skips)
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt`

**Interfaces:**
- Consumes: Tasks 2–5.
- Produces: `heap allocation is not allowed in an interrupt handler`; `ownFromUword is only available in package wolin`; OOM zero owner semantics.

- [ ] **Step 1: Write failing tests**

Sema: `interrupt fun irq() { heapAlloc(1) }` rejected; `interrupt fun irq() { helper() }` where `helper` allocates rejected; call to `__ownFromUword` from `package app` rejected.

VICE: force OOM with `heapInitRange(0x4000, 0x4010)` then `val e: own E = heapNew<E>{...}`; leaving scope must not fault and `heapBytesUsed() == 0`; a subsequent real allocation after `heapInit()` works.

IR: drop emission always contains the null test (already), and the OOM path has no `drop` call when the handle is 0.

- [ ] **Step 2: Run tests to verify they fail**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest" --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest"`
Expected: FAIL — no interrupt/package checks; OOM test faults.

- [ ] **Step 3: Implement**

- Interrupt check: for each `interrupt fun`, walk non-external callees transitively (cycle-safe) and reject if the function declares/uses `own`, or calls `heapAlloc`, `heapFree`, `heapNew`, or a Drop method.
- `__ownFromUword`: reject outside `package wolin`.
- OOM: confirm `heapNew` returns the zero handle on failed allocation; drop null-tests skip; document in REFERENCE (Task 7).
- No runtime flags; no special IR.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew test --tests "pl.qus.wolin.sema.OwnTest" --tests "pl.qus.wolin.ir.OwnIrTest" --tests "pl.qus.wolin.it.OwnRunTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt \
  src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt \
  src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt \
  src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt \
  src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt
git commit -m "feat: guard own against interrupt heap use and OOM"
```

---

### Task 7: Docs, example, full regression, and `make`

**Files:**
- Modify: `../../../reference/REFERENCE.md` (owning pointers, borrows, Drop, OOM, heapNew signature)
- Modify: `TODO.md` (ownership item)
- Create: `examples/own.wtk`
- Modify: `Makefile` (exclude `examples/own.prg` from `REGULAR_PROGRAMS`; add `OWN_STDLIB := $(STDLIB) stdlib/wolin/heap.wtk` and an explicit build rule, like `examples/heap.prg`)
- Test: full suite

**Interfaces:**
- Consumes: all previous tasks.
- Produces: user-facing docs and a buildable example.

- [ ] **Step 1: Write the example**

`examples/own.wtk`: struct with `impl Drop` writing a marker, an `own` local in a helper, a borrow parameter that mutates it, early `return`/`break` cleanup, and screen output showing drop count and `heapBytesUsed() == 0`.

- [ ] **Step 2: Build and run the example under VICE**

Run: `make examples/own.prg` then run under VICE and confirm the expected screen lines.

- [ ] **Step 3: Update docs**

`../../../reference/REFERENCE.md`: `own T` syntax/semantics, `T^` borrow params, Drop ordering, move rules, diagnostics, OOM, `heapNew` return type. `TODO.md`: mark ownership implemented; leave `Rc`, own fields/arrays, REU ownership, nullable owners open.

- [ ] **Step 4: Full verification**

Run: `./gradlew test --console=plain`
Expected: all tests pass.

Run: `make`
Expected: exit 0; `make -q` exit 0.

- [ ] **Step 5: Commit**

```bash
git add REFERENCE.md TODO.md examples/own.wtk Makefile
git commit -m "docs: document own pointers, borrows, and Drop"
```

---

## Self-Review

- Spec coverage: types/ABI (Task 1), ownership/moves/drop (Tasks 2–4), borrows (Task 5), OOM/interrupt/package check (Task 6), docs/example (Task 7). Every §5 subsection maps to a task.
- Step scan: each step names the test, command, or exact signature; no TBDs.
- Type consistency: `TypeKind.OWN`, `Types.own`, `VarStorage.Owned`, `CleanupKind.Drop`, `OwnState`, `heapNew(): own T`, `__ownFromUword<T>` are used consistently across tasks.
- Review Focus lines each have a test in their owning task.
- Proportion: plan is task/signature-level; bodies only where the spec pins an algorithm (drop emission shape).
