# Nullable Owners (`own T?`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add flow-narrowed nullable heap owners (`own T?`) for recoverable OOM, plus `heapTryNew<T>`.

**Architecture:** `own T?` is `TypeKind.OWN` with `nullable = true`. `sameType`/`assignableTo` distinguish nullable owners and allow `own T` → `own T?` and `null` → `own T?`. The checker tracks per-symbol non-null facts beside existing ownership state, narrowing `checkVarRef` types in branches/loops/guards; emitter lowers null comparisons to i16 zero tests and reuses existing owner storage/drop paths.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), ANTLR Kotlin parser, LLVM-MOS SDK, VICE (`x64sc`), JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-14-own-nullable-design.md`

## Global Constraints

- Scope `own T?` to locals, parameters, and returns; reject fields, arrays, globals, fixed/CPU/volatile storage, slices, const, trait values, interrupts, non-inlined closures/function types.
- Keep `heapNew<T>: own T` and its unrecoverable OOM behavior unchanged; add `heapTryNew<T>: own T?` that skips the body on OOM.
- Null test operand must be a named nullable-owner `VarRef`; reject temporary `heapTryNew() != null`.
- Flow facts: loops trust only fresh condition facts; loop exit clears touched symbols; defer bodies see no inherited facts; inline-lambda exit clears touched caller facts; `when(e)` owner subject stays rejected, subjectless guards narrow.
- Cleanup remains null-safe via existing drop null tests; no new TypeKind or handle width.
- Update `reference/`, `examples/own.kt`, and `TODO.md` when the feature lands.
- Run focused Gradle tests after each task; VICE tests require SDK and `xvfb-run`.

## Review Focus

- Defer body using a caller non-null fact: `defer { e.hp = 1 }` after `e = make()` must be rejected inside defer unless `defer` checks null; defer assignment must not establish a caller fact (Task 2 sema).
- Loop `continue`/`break` mutation: assigning `e = null` before `continue`/`break` must clear facts inside later iterations and after the loop (Task 2 sema).
- Inlined lambda `return@` mutation: lambda assigning/null-ing caller nullable owner must clear touched caller facts after the call (Task 2 sema).
- Temporary null check `heapTryNew<E> { … } != null`: must be rejected so non-null temporary has a drop path; named local check accepted (Task 1 sema).
- OOM in `heapTryNew<T>`: returns null, skips body, no `Drop`/`heapFree`, and later allocation succeeds after heap recovery (Task 3 stdlib/IR, Task 4 VICE).

---

### Task 1: Nullable Owner Type Model, Storage, Assignability, Null Checks

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`

**Interfaces:**
- `WolinType.toString()` for `TypeKind.OWN` appends `?` when `nullable`; `sameType` compares `nullable` (for `OWN` at minimum).
- `assignableTo(source, target)`: `own T → own T?` widening; `NullLit` (`UNIT` nullable) → `own T?`; nullable → non-null false.
- `checkExpr(NullLit, expected)` returns `expected` when expected is nullable `OWN`, else existing nullable `UNIT`.
- `validateOwnMoveSource` accepts `NullLit`.
- `resolveType(OWN)` allows nullable; field/array rejection message `own T? is only allowed as a local variable, parameter, or return type`.
- `checkBinary` accepts `e == null` / `e != null` / symmetric when other side is a named `VarRef` whose declared symbol type is nullable `OWN`; rejects temporary/null compared with non-null owner using existing/operator/temporary diagnostics.
- Overload resolution: contextual match accepts `NullLit` for nullable `OWN` param; multiple survivors produce `Ambiguous overload for call to <name>`.
- Assignment/return/call/default/inlined-lambda-tail checks that can carry nullable owners use `assignableTo`/`isAssignable` instead of strict `sameType`.

- [ ] **Step 1: Write failing sema tests in `OwnTest.kt`**

Add:
- `own E?` local/param/return accepted with `impl E : Drop` and `heapFree`; missing Drop → `own E has no Drop impl`.
- `var e: own E?` without init → `An own local declaration requires an initializer`; `= null` and `= mk()` accepted; `val e: own E = opt` rejected (`Attempt reassign`). (Flow narrowing acceptance is Task 2.)
- `own E` widens to `own E?` in local init, assignment, call argument, return (`fun f(): own E? { return mk() }`).
- Null comparisons: `e == null`, `e != null`, `null == e`, `null != e` accepted; `mk() == null` rejected (`nullable owner must be bound to a local variable before checking`); `own E` non-null `e == null` rejected (`Operator == is not defined for own values`); `e == e` rejected.
- Null assignment/move: `e = null` accepted; passing `null` to `own E?` param and returning `null` accepted; `f(null)` for overloads `f(own E?)` / `f(own E)` resolves nullable overload; two nullable-owner overloads with `f(null)` → `Ambiguous overload`.
- Rejections: `struct Holder { var child: own E? }`, `var xs: own E?[2]`, globals, fixed/CPU address, volatile, interrupt local, slice/closure/function-type uses → expected existing or new messages.

- [ ] **Step 2: Run `OwnTest` and verify new tests fail**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest`
Expected: new tests fail on type/position/assignment checks; existing tests pass.

- [ ] **Step 3: Implement type model and assignability**

- `Types.kt`: update `WolinType.toString` for nullable `OWN`; add nullable comparison in `sameType`; implement `assignableTo` owner widening and null-literal → nullable owner rule.
- `TypeChecker.resolveType(TypeKind.OWN)`: remove `own T cannot be nullable` rejection; keep nested/array/type-param rules.
- `resolveType`/field/array/local validation: reject nullable owner fields and array elements with the new message.
- `checkExpr(NullLit, expected)`: return expected nullable `OWN` type when applicable.
- `validateOwnMoveSource`: accept `NullLit`; keep `moveOwnValue` no-op for null.
- Update assignment/return/call/default/inlined-tail `sameType` checks for owners to `assignableTo`/`isAssignable`.
- Update overload contextual matching for `NullLit` against nullable `OWN` params.

- [ ] **Step 4: Implement null comparisons and basic nullable owner storage**

- `checkBinary` `==`/`!=`: special-case one `NullLit` operand and one named nullable-owner `VarRef` (declared symbol type nullable `OWN`); set `expr.type = Types.bool`; return early. Reject temporary other operand with `nullable owner must be bound to a local variable before checking`; preserve owner-owner/non-null owner error.
- Ensure nullable owner locals/params/returns register `ownCleanupFor` and ownership state; declarations require init; null/own initializers accepted.
- Ensure nullable own expressions still pass `validateOwnMoveSource` and assignment/return/call move paths.

- [ ] **Step 5: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest --tests pl.qus.wolin.sema.StructTest --tests pl.qus.wolin.sema.UnsupportedTest`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit message: `feat(sema): model nullable owners and null comparisons`

---

### Task 2: Flow Narrowing and Null-Use Gates

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Ownership.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`

**Interfaces:**
- `Ownership` tracks non-null `DataSymbol` sets per frame with snapshot/restore/merge (intersection across reaching paths) plus mutation scopes/touched sets.
- `checkVarRef` returns `symbol.type.copy(nullable = false)` for nullable `OWN` symbols known non-null.
- `conditionFacts(cond): NullFacts(trueFacts, falseFacts)` handles `VarRef ==/!= null`, `!`, `&&`, `||`.
- `checkBinary` `&&`/`||` narrows right operand under left `true`/`false` facts and restores null facts after right check.
- `checkIfExpr`/`IfStmt`, `checkWhile`/`checkFor`, `DeferStmt`, `checkFunctionLiteral(isInlined = true)`, `checkWhenEntries` subjectless guards, `checkAssign`/local declarations/moves update or merge facts per spec.
- `nullable own T must be checked for null before use` gate on dereference/member/method receiver, auto-borrow, non-null owner move/argument/return, and `viewArgMatches`/borrow auto-borrow when type is still nullable.

- [ ] **Step 1: Write failing flow-narrowing sema tests**

Add in `OwnTest.kt`:
- `if (e != null) { e.hp = 1; hpOf(e); damage(e, 1); val c: own E = e }` accepted; `if (e == null) {} else { use e }` accepted; after bare `if (e != null) {}` deref rejected.
- `if (e == null) { return } use(e)` accepted; same for `break`/`continue` in loop (use after loop per semantics).
- `while (e != null) { e.hp = 1; val c: own E = e }` accepted; after loop deref rejected unless reassigned; loop assigning `e = null` clears fact after loop; loop condition plus continue assignment case rejected in later iteration.
- Short-circuit: `if (e != null && e.hp > 0)`, `if (e == null || e.hp > 0)` accepted; `&&` right side failing type when null not ruled out.
- Assignment facts: `var e: own E? = mk(); e.hp = 1` accepted; `e = null; e.hp = 1` rejected; `e = mk(); e.hp = 1` accepted; moving `val c: own E = e` (narrowed) marks moved and later use rejected.
- Defer: `val e: own E? = mk(); defer { e.hp = 1 }` rejected; `defer { if (e != null) { e.hp = 1 } }` accepted; `defer { e = mk() }` does not make later `e.hp` accepted.
- Inlined lambda: `inline fun runIt(f: () -> unit) { f() }` with `runIt { e = null }` then `e.hp` rejected; `runIt { if (e != null) { e.hp = 1 } }` accepted; `return@runIt` after `e = null` clears caller fact; non-escaping non-inlined lambda still rejects owning capture as before.
- Subjectless `when`: `when { e != null -> e.hp = 1; else -> {} }` accepted; `when (e) { ... }` rejected with existing owner-subject message; multiple conditions narrow only common facts.
- Gates: deref/method/borrow/variable passing of un-narrowed `own E?` → `nullable own T must be checked for null before use`; narrowed works; nullable `T^` borrow rejected before auto-borrow.

- [ ] **Step 2: Run `OwnTest` and verify flow tests fail**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest`
Expected: new flow tests fail with current missing narrowing/gates.

- [ ] **Step 3: Implement non-null fact tracking**

- Extend `Ownership` with non-null set per frame; methods `declareNullable`, `markNonNull`, `clearNonNull`, `isNonNull`, snapshot/restore/merge intersection; push/pop mutation scopes (`enterMutationScope`, `recordTouch`, `leaveMutationScope` returning touched) and helpers to clear touched facts.
- Keep function/lambda frame semantics; inlined lambda saves/restores caller facts minus touched; defer clears facts while checking body, restores pre facts, ignores fact changes/defer touches for caller.
- `checkVarRef`: return non-null copy when symbol declared nullable `OWN` and fact known; still call `ownership.use`.
- Update nullable fact state in local declarations, assignments (`checkAssign` VarRef own), `moveOwnValue`, returns/params if initializers establish non-null.

- [ ] **Step 4: Implement condition facts, branches, loops, guards, gates**

- Add `NullFacts` and `conditionFacts(cond)`; update `checkBinary` `&&`/`||` to narrow right operand and restore after.
- Update `IfStmt`/`checkIfExpr`, `WhileStmt`/`checkFor`, `DeferStmt`, `checkFunctionLiteral` inlined, `checkWhenEntries` subjectless conditions, using `branchTerminates` and spec merge rules. Loops enter with empty facts + condition true facts; after loop restore pre facts minus touched symbols. `break`/`continue` require no extra target collection.
- Add nullable-owner use gates in `checkOwnReceiver`, `checkMemberAccess`/call receiver path, `checkBorrowArg`/`viewArgMatches`, owner move/assignment/return/call paths.
- Ensure assignments to nullable owner in branches/loops mark touched in active scopes.

- [ ] **Step 5: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest --tests pl.qus.wolin.sema.StructTest --tests pl.qus.wolin.sema.ClosureTest --tests pl.qus.wolin.sema.ArrayInitTest`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit message: `feat(sema): flow-narrow nullable owners and gate null use`

---

### Task 3: Emitter Null Comparisons and `heapTryNew`

**Files:**
- Modify: `stdlib/wolin/heap.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Test: `src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt`

**Interfaces:**
- `heap.kt`: add inline generic `heapTryNew(body: (var view: T^) -> unit): own T?` using `heapAllocZeroed`, returning `null` on zero and `__ownFromUword<T>(addr)` otherwise.
- `ExprEmitter.emitBinary`: for `==`/`!=` with one `NullLit` and other `OWN`-typed expression, emit owner handle, `ptrtoint ptr … to i16`, `icmp eq/ne i16 …, 0`; symmetric.
- `OwnIrTest.heapStub` mirrors `heapTryNew` and `heapAllocZeroed`.

- [ ] **Step 1: Write failing IR tests in `OwnIrTest.kt`**

- `heapTryNew<E> { v -> ... }` in a function lowers to `heapAllocZeroed` and has a zero-handle null return branch (`ret ptr null` or equivalent) and returns owner handle on success.
- `e == null`, `e != null`, `null == e`, `null != e` emit i16 `ptrtoint` + `icmp eq/ne` zero compare.
- A nullable local `val e: own E? = null` stores `ptr null` and its scope cleanup null-tests and skips drop; `val e: own E? = make()` stores handle and drops at exit.
- `e = null` after assigning an object emits RHS null, drops old handle, then stores null; move `val c: own E? = e` emits load and store null to source.
- `if (e != null) { e.hp = 1 }` emits the compare and same handle load for narrowed access.

- [ ] **Step 2: Run `OwnIrTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.ir.OwnIrTest`
Expected: new tests fail on missing heapTryNew/null comparison.

- [ ] **Step 3: Add `heapTryNew` and mirror in heapStub**

- Add `heapTryNew` inline generic in `stdlib/wolin/heap.kt` per interface.
- Update `OwnIrTest.heapStub` with the same inline body so IR assertions use `heapAllocZeroed`.

- [ ] **Step 4: Implement null comparison emission**

- In `ExprEmitter.emitBinary`, special-case `==`/`!=` with exactly one `NullLit` operand and other type `OWN`; emit owner side only, convert ptr to i16, compare zero.
- Verify nullable local/assignment/move paths already work through `emitMove`/`emitDropHandle`; adjust only if IR tests expose missing null-safe path.

- [ ] **Step 5: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.ir.OwnIrTest --tests pl.qus.wolin.sema.OwnTest`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit message: `feat(ir): lower nullable owner checks and heapTryNew`

---

### Task 4: 6502 VICE Tests for Recoverable OOM and Nullable Owners

**Files:**
- Modify: `src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt`

- [ ] **Step 1: Write failing VICE tests**

Add tests using existing `heapInitRange` tiny-arena pattern:
- `heapTryNew<Big>` in a 16-byte arena returns null (`if (e == null) out[0]=1`), body not run (`bodyRuns == 0`), no drop/free, heap used 0; normal heap after `heapInit()` allocates successfully via `heapTryNew`.
- Nullable local lifecycle: `val e: own E? = heapTryNew<E> { ... }`; `if (e == null) return` recovery path; `if (e != null) { damage(e, 10); val c: own E = e }`; verify drop count and heap clean.
- Nullable parameter/return: `fun take(e: own E?): ubyte { if (e == null) { return 0 } return e.hp }`; pass `null` and `make()`; return `own E?` null and non-null; drop count/heap clean.
- Delegating move: `val a: own E? = make(); val b: own E? = a;` verify a drop no-op and b drops once; `e = null` after assignment drops old once.

- [ ] **Step 2: Run `OwnRunTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.it.OwnRunTest`
Expected: new tests fail before emitter/stdlib complete (or if code present, confirm expected runtime values).

- [ ] **Step 3: Fix end-to-end issues exposed**

Adjust checker/emitter only for real defects shown by 6502 failures; keep tests deterministic.

- [ ] **Step 4: Run focused integration tests**

Run: `./gradlew test --tests pl.qus.wolin.it.OwnRunTest --tests pl.qus.wolin.it.C64HeapItTest`
Expected: PASS.

- [ ] **Step 5: Commit**

Commit message: `test(it): verify nullable owners and recoverable OOM on 6502`

---

### Task 5: Reference, Example, and TODO

**Files:**
- Modify: `reference/Pointers.md`
- Modify: `reference/Functions.md`
- Modify: `reference/Stdlib.md`
- Modify: `reference/Semantic notes.md`
- Modify: `examples/own.kt`
- Modify: `TODO.md`

- [ ] **Step 1: Update reference docs**

- `Pointers.md`: new nullable owners section (`own T?`, null checks, flow narrowing forms, defer/loop/inline-lambda rules, no fields/arrays, moves/widening, drop skip, `heapTryNew` recoverable OOM; `heapNew` remains unrecoverable).
- `Functions.md`: nullable owner parameter/return/call/default behavior and non-null gates; owning array restrictions unchanged.
- `Stdlib.md`: `heapTryNew<T>`; `heapNew<T>` zero handle OOM remains unrecoverable; `heapAllocFor` unchanged.
- `Semantic notes.md`: remove `own T cannot be nullable`; add `own T? is only allowed as a local variable, parameter, or return type`, `nullable owner must be bound to a local variable before checking`, `nullable own T must be checked for null before use`; note null comparisons and overload behavior.

- [ ] **Step 2: Extend `examples/own.kt`**

Add a function using `heapTryNew<Entity> { ... }` returning `own Entity?`, checking `if (e == null) return 0`, borrowing/mutating inside non-null path, and printing its HP; keep final drops/heap used/clean lines within 25 rows (update row numbers if needed).

- [ ] **Step 3: Verify example compiles**

Run: `tools/wolin-build/target/release/wolin-build examples/own.yml`
Expected: exit 0, writes `examples/own.prg`.

- [ ] **Step 4: Check off `own T?` TODO item**

Mark `- [x] **Nullable owners (\`own T?\`)**` in `TODO.md` and update its wording to mention `heapTryNew`, flow narrowing, and locals/parameters/returns only. Leave other TODO sections/items untouched.

- [ ] **Step 5: Final verification**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest --tests pl.qus.wolin.ir.OwnIrTest --tests pl.qus.wolin.it.OwnRunTest`
Expected: PASS after last edit.

- [ ] **Step 6: Commit**

Commit message: `docs: document nullable owners and update own example`
