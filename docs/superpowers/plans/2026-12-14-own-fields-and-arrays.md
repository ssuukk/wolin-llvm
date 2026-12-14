# `own T` in Struct Fields and Arrays Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Store `own T` handles in struct fields and local arrays with zeroing, moves, replacement, borrows, and recursive drop emission on the 6502.

**Architecture:** `own` binds to the element type (`own T[N]` is an array of owners). TypeChecker resolves per-field and per-array-element `OwnCleanup` metadata and rejects unsupported storage, ownership cycles, and mutating moves through `val`. Emitters zero owner slots at declaration, register one inline recursive aggregate cleanup on the existing `defer` stack, load/null handles through owner lvalues, and drop nested owner fields after `T.drop()` inside `emitDropHandle`.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), ANTLR Kotlin grammar, LLVM-MOS SDK, VICE (`x64sc`), JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-14-own-fields-and-arrays-design.md`

## Global Constraints

- No runtime layout descriptors; inline recursive cleanup only (approach 1).
- No ownership cycles (`Struct X contains itself through own`).
- `own T` fields and local arrays only; reject globals, fixed/dynamic addresses, volatile storage, slices, interrupt handlers, `val` owner fields, and owning arrays as params/returns/whole-array assignments.
- Owner handle slots are 2-byte `ptr` values; every drop is null-tested before `drop()`/`heapFree`.
- Preserve existing `own T` local/parameter/return behavior and all existing tests.
- Update `reference/`, `examples/own.kt`, and `TODO.md` when the feature lands.
- Run focused Gradle tests after each task; VICE tests require the SDK and `xvfb-run` per README.

## Review Focus

- `heapNew<Holder>` body omits an owner field: block must be zeroed before the body runs so drop sees null, not garbage (Task 3 stdlib change; Task 5 VICE test).
- Moved-from field/element used again or dropped at scope exit: runtime nulling must prevent double-free; dereference fault remains unsafe-pointer fault (Task 2 sema, Task 4 IR, Task 5 VICE).
- Replacement order (`h.child = make(h.child)`): RHS evaluated before old handle is dropped, and moving `h.child` as RHS zeroes the slot before the drop step (Task 3 IR, Task 5 VICE).
- Large/small array cleanup and zeroing loops: length 1 and multi-element loops run reverse order and handle all-null arrays without touching bytes past the array (Task 4 IR, Task 5 VICE).
- `val` struct roots and `val` fields: moving/replacing an owner field is rejected, while borrowing the pointee through `h.child` / `kids[i]` stays allowed (Task 2 sema).
- Transitive owning structs in globals/fixed addresses/interrupts: rejection follows struct fields and arrays, not just direct `OWN` types (Task 1 sema).

---

### Task 1: Grammar, Type Model, and Storage Validation

**Files:**
- Modify: `src/main/antlr/KotlinParser.g4` (`typeReference`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (`buildTypeReference`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt` (add `typeContainsOwn`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`GlobalDecl.ownCleanup`, `StructDecl.hasOwners`, `OwnCleanup.elementType`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`

**Interfaces:**
- Grammar: `OWN userType (arrayDeclaration)?` so `own T[N]` builds `Types.array(Types.own(T), index, count)`.
- `Ast.OwnCleanup(dropSymbol: String, freeSymbol: String, elementType: WolinType? = null)`.
- `Ast.GlobalDecl.ownCleanup: OwnCleanup?` (mutable body property), `Ast.StructDecl.hasOwners: Boolean`.
- `fun typeContainsOwn(type: WolinType, lookupStruct: (String) -> StructDecl?): Boolean` in `Types.kt`.
- TypeChecker helpers: `checkStructOwnership(scopes)` (cycle + `hasOwners` + field cleanup validation) run after `prepareTraitsAndImpls` and before `checkAllStructFieldInitialisers`; `rejectOwningStorage(...)` reused by globals/locals/params/returns.

- [ ] **Step 1: Write failing sema tests in `OwnTest.kt`**

Add/replace tests asserting:
- `struct Holder { var child: own E }` and `var kids: own E[ubyte, 4]` and nested `struct Outer { var inner: Holder; var list: Holder[ubyte, 2] }` pass when `E` has `impl E : Drop` and `heapFree` exists.
- `own E` field without `impl E : Drop` → `own E has no Drop impl`; program without `heapFree` → `own T requires wolin.heapFree`.
- `val child: own E`, `var child: own E = mk()` → `own T field child must be var` / `Struct field child of own type cannot have an initialiser`.
- Self-owning and mutual owning cycles → `Struct X contains itself through own`.
- `own E[]` and `Holder[]` (slice of owning struct) → `own T is not allowed in array views`.
- `fun f(xs: own E[2])` / return `own E[2]` → `own T arrays are only allowed as local variables or struct fields`.
- Global `var h: Holder`, fixed-address local `var h: Holder^0x2000`, `volatile var h: Holder`, `volatile struct V { var c: own E }`, interrupt local `var h: Holder` → respective `own T is not allowed in globals` / `own T cannot have an explicit address` / `own T is not allowed in volatile storage` / `own T is not allowed in an interrupt handler`.
- `var b: own E[2] = ...; var a: own E[2]; a = b` → `Cannot assign an owning array; assign elements instead`.
- Remove/replace the old assertions `own T is not allowed in struct fields` and `own T is not allowed in arrays` (own-of-array is now ungrammatical; old test becomes array-of-owner rejection for slices).

- [ ] **Step 2: Run `OwnTest` and verify the new tests fail**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest`
Expected: failures on parse/acceptance/validation, existing unrelated tests still pass.

- [ ] **Step 3: Implement grammar and AST/type support**

- Rewrite `typeReference` as in the spec; update `AstBuilder.buildTypeReference` OWN branch to build `Types.own(baseType(userType))`, then wrap `arrayDeclaration` if present.
- Add `OwnCleanup.elementType`; set it in `ownCleanupFor(type, line)` (`type.elementType`).
- Add `GlobalDecl.ownCleanup` and `StructDecl.hasOwners`.
- Add `typeContainsOwn(type, lookupStruct)` traversing `OWN`, `ARRAY`, and `STRUCT` fields with a visited set.

- [ ] **Step 4: Implement TypeChecker storage/cycle/field validation**

- `resolveType`: allow `OWN` as array element; keep nested/nullable/own-of-array rejections; resolve the element struct.
- `prepareStruct`: allow `OWN` fields and arrays of `OWN`/owning structs; do not recurse layout into `OWN`; reject `val` owner fields and owner field initialisers; set `field.type`/`fieldOffsets`/size using `sizeOf(OWN)=2`.
- Add `checkStructOwnership(scopes)`: build struct field edges through `STRUCT`, `ARRAY`, and `OWN`; DFS cycles and throw `Struct X contains itself through own`; compute `hasOwners`; for each field whose type is `OWN` or an array of `OWN`, call `ownCleanupFor` and store `field.ownCleanup` (also validates Drop + heapFree).
- Extend global/local/param/return/volatile/interrupt validation to `typeContainsOwn` where the spec table says so; reject owning arrays in params/returns/trait methods; reject owning-array whole assignment in `checkAssign` VarRef.
- In `checkStmt` LocalDecl, for owning aggregates: reject explicit location/volatile/interrupt, set `stmt.ownCleanup` for direct `OWN` or array-of-`OWN`, and `recordOwnUse()`.

- [ ] **Step 5: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest --tests pl.qus.wolin.sema.StructTest --tests pl.qus.wolin.sema.ArrayInitTest --tests pl.qus.wolin.sema.UnsupportedTest`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit message: `feat(sema): allow own T fields and owner arrays with storage validation`

---

### Task 2: Sema Moves, Replacement, Borrows, and Access Through Owner Lvalues

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt`

**Interfaces:**
- `validateOwnMoveSource(expr)` accepts `VarRef`, `Call`, `MemberAccess`, and `ArrayAccess`.
- `checkOwnReceiver(receiver, receiverType)` accepts lvalue owner receivers (`VarRef`, `MemberAccess`, `ArrayAccess`, `ThisRef` through a field) and rejects temporaries.
- `checkBorrowArg` accepts owner field/element lvalues for `T^` / `var T^`.
- `checkAssign` validates `OWN` targets on `MemberAccess`/`ArrayAccess` (move RHS, reject `val` root/field, op `=`).
- `checkArrayInit` validates list elements for `own T[N]` as move sources and records moves; `checkStructFieldList` accepts `OWN` fields in local struct-array initialisers as move sources.

- [ ] **Step 1: Write failing sema tests**

Add tests in `OwnTest.kt`:
- `var h: Holder; h.child = mk()` and `var kids: own E[2]; kids[0] = mk()` pass; `h.child = h.child` passes sema as a move+replace.
- `val c: own E = h.child`, `val c: own E = kids[0]`, `f(h.child)`, `return h.child` pass for mutable storage.
- `val h: Holder; val c: own E = h.child` and `val h: Holder; h.child = mk()` reject `Cannot assign to val h` / move-out rejection.
- `h.child.hp`, `h.child.hit()`, `hpOf(h.child)`, `damage(h.child, 1)` pass; `mk().hp` and `mk().hit()` keep `own T must be bound to a local variable`.
- `var kids: own E[2] = [mk(), mk()]` passes; too many elements rejected; `var hs: Holder[2] = [[mk()]]` passes (local struct-array list with own field).
- Borrowing `h.child` through `val h` passes (`hpOf(h.child)` / `damage(h.child, 1)`), while moving `val h`'s field fails.

- [ ] **Step 2: Run `OwnTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest`
Expected: new tests fail; Task 1 tests still pass.

- [ ] **Step 3: Implement checker changes**

- Extend `validateOwnMoveSource` and add `moveOwnValue` handling for non-`VarRef` sources (named sources still use existing ownership state).
- In `checkAssign` `MemberAccess`/`ArrayAccess`: for `field.type`/element `OWN`, require op `=`, reject `valRootOf`/`valFieldOf`, `validateOwnMoveSource(expr.value)`, `moveOwnValue(expr.value)`.
- Update `checkOwnReceiver`, `checkBorrowArg` (allow `MemberAccess`/`ArrayAccess` owner lvalues; keep temporary rejection and `var T^` val-root rules for non-OWN storage), and `checkMemberAccess`/`checkArrayAccess` receiver paths.
- Update `checkArrayInit` for element `OWN`: require list initializer (no strings), validate each element as own move source, record moves; update `checkStructFieldList` for `OWN` fields to accept runtime move expressions (skip constant-only fold for those) and mark moves.
- Ensure `ExprStmt`/`ReturnStmt`/call argument paths accept owner field/element move sources.

- [ ] **Step 4: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest --tests pl.qus.wolin.sema.StructTest`
Expected: PASS.

- [ ] **Step 5: Commit**

Commit message: `feat(sema): support moving, replacing, and borrowing own fields and elements`

---

### Task 3: IR and Stdlib for Owning Structs and Heap Objects

**Files:**
- Modify: `stdlib/wolin/heap.kt` (`heapAllocZeroed`, `heapNew`, `heapAllocFor`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`CleanupKind.Aggregate`, `emitLocalDecl`, `emitDropHandle`, `emitAggregateDrop`, `dropKind`, `emitDeferBody`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`emitMove`, `emitAssign`, `structBase`, `emitMemberAccess`, `emitArrayAccess`, owner lvalue helpers)
- Test: `src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt`

**Interfaces:**
- `stdlib/wolin/heap.kt`: `internal noinline fun heapAllocZeroed(bytes: uword): uword` calls `heapAlloc` and zeroes payload bytes; `heapAllocFor` and `heapNew` call it.
- `CleanupKind.Aggregate(val base: IrValue, val type: WolinType)`.
- `StmtEmitter.emitDropHandle(handleSlot: IrValue, cleanup: OwnCleanup)` loads the handle, null-tests, calls `dropSymbol`, drops `cleanup.elementType`'s owner fields via `emitAggregateDrop(handle, elementType)` when `elementType` is a struct with `hasOwners`, then calls `freeSymbol`.
- `StmtEmitter.emitAggregateDrop(base: IrValue, type: WolinType)` recursively drops fields reverse-order (struct) and uses a counted reverse loop (array).
- `ExprEmitter.emitMove(expr)` supports `MemberAccess`/`ArrayAccess` owner lvalues by loading the handle and storing null at the lvalue slot.
- `ExprEmitter.emitAssign` for owner `MemberAccess` computes target address, emits RHS move, calls `stmt.emitDropHandle(targetAddress, cleanup)`, stores new handle. `cleanup` comes from `field.ownCleanup`.
- `ExprEmitter.structBase` / `emitMemberAccess` load the handle pointer from an owner member address when the expression type is `OWN`.

- [ ] **Step 1: Write failing IR tests in `OwnIrTest.kt`**

Add tests (update `heapStub` to mirror `heapAllocZeroed`/`heapNew` usage):
- Local `Holder { var child: own E }`: IR contains a null store to the field offset before field defaults, and scope exit null-tests, calls `E.drop`, calls `heapFree`.
- Nested owner structs `Outer { var inner: Holder }`: cleanup recurses into `Holder.child` in reverse field order.
- Heap `own Holder`: IR order is `Holder.drop` call, then `E.drop` call for nested field, then `heapFree`; no `heapFree` before nested drop.
- Replacement `h.child = mk()`: RHS `mk` call appears before old-handle drop; drop appears before store of new handle.
- Move-out `val c: own E = h.child`: emits `store ptr null` to the field address and returns/uses the loaded handle.
- `heapNew`/`heapAllocFor` calls `heapAllocZeroed` in the generated IR.
- `val h: Holder; h.child.hp` loads the handle from the member address before the field GEP.

- [ ] **Step 2: Run `OwnIrTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.ir.OwnIrTest`
Expected: new tests fail on missing zeroing/cleanup/owner load paths.

- [ ] **Step 3: Implement stdlib zeroed allocation**

Add `heapAllocZeroed` using `wrByte(ptr + i, 0)` loop (uword counter bounded by `bytes`), switch `heapAllocFor<T>` and `heapNew<T>` to it, leave `heapAlloc` and closure helpers unchanged.

- [ ] **Step 4: Implement struct cleanup and owner lvalue lowering**

- Add `CleanupKind.Aggregate`; in `emitDeferBody` dispatch to `emitAggregateDrop`.
- In `emitLocalDecl` default branch for `STRUCT` containing owners (and later arrays): zero owner slots before `emitStructDefaults`, then register `Aggregate(base, type)` cleanup after declaration. Skip for types without owners.
- Implement `emitAggregateDrop`: struct fields reverse; `OWN` field uses `emitDropHandle(fieldAddress, field.ownCleanup)`; nested `STRUCT`/`ARRAY` recurse. `ARRAY` uses a reverse counted loop with SSA phi index (no new alloca); element `OWN` drops handle at element address, element `STRUCT` recurses.
- Update `emitDropHandle` to recursively drop `cleanup.elementType` owner fields after `T.drop()` and before `heapFree`; keep existing direct-owner behavior when `elementType` has no owner fields.
- Extend `ExprEmitter` owner lvalue paths: `emitMove` for `MemberAccess`/`ArrayAccess`, `emitAssign` MemberAccess `OWN` branch (drop old via `stmt.emitDropHandle`), `structBase`/`emitMemberAccess` owner handle load. Ensure field access through `h.child.hp` and method calls `h.child.hit()` load the handle.
- Register drop symbols via existing `dropMethodSymbols`/`dropFreeSymbols` side effects.

- [ ] **Step 5: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.ir.OwnIrTest --tests pl.qus.wolin.ir.StructIrTest --tests pl.qus.wolin.ir.VolatileIrTest --tests pl.qus.wolin.sema.OwnTest`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit message: `feat(ir): lower own struct fields, recursive drops, and zeroed heapNew`

---

### Task 4: IR for Local Owner Arrays and Owning Struct Arrays

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`arraySlotType`, `emitLocalArrayInit`, `emitLocalDecl`, `emitAggregateDrop`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`emitArrayAccess`, `structBase`, `emitMove`, `emitAssign`, `emitStructFieldValues`, `emitStructArrayInit`, owner array element cleanup lookup)
- Test: `src/test/kotlin/pl/qus/wolin/ir/OwnIrTest.kt`

**Interfaces:**
- `arraySlotType` maps `OWN` elements to `TypeMapper.ir(OWN)` (`ptr`), preserving stack array `[N x ptr]`.
- Owner array element cleanup lookup: from resolved `DataSymbol.ownCleanup` for a local array `VarRef`, or `field.ownCleanup` for a struct array field `MemberAccess`.
- Local owner array initialiser moves each listed element into its slot after all slots are zeroed; struct-array positional initialisers move `OWN` field values with `emitMove` (omitted fields stay null).
- Array element `OWN` operations: `emitArrayAccess` loads pointer from element address; `emitMove` loads and stores null at element address; `emitAssign` computes element address, emits RHS move, drops old handle with element cleanup, stores new handle; `structBase`/member access on `kids[i].field` loads handle from element.

- [ ] **Step 1: Write failing IR tests in `OwnIrTest.kt`**

Add tests:
- `var kids: own E[ubyte, 3] = [mk(), mk()]`: zeroes all 3 slots, moves the two listed handles, remaining slot null, scope exit emits reverse loop with 3 null tests/drops/frees.
- `var hs: Holder[ubyte, 2] = [[mk()], []]`: zeros owner leaves in both elements, moves listed owner field, drops both elements at exit.
- `kids[0] = mk()` drops old handle before storing new; `val c: own E = kids[1]` stores null at element address.
- `kids[0].hp` and `hpOf(kids[0])` load/borrow the handle from the element slot.
- Length-1 owner array cleanup emits a single unrolled/loop-safe drop with no out-of-range GEP.

- [ ] **Step 2: Run `OwnIrTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.ir.OwnIrTest`
Expected: new array tests fail on missing zeroing/initialiser/cleanup/element handling.

- [ ] **Step 3: Implement array storage and initialiser lowering**

- `arraySlotType`: add `TypeKind.OWN -> TypeMapper.ir(element)` (ptr) before scalar fallback; arrays of owning structs remain byte-blob struct arrays.
- `emitLocalDecl`: when local type contains owners, zero all owner slots via recursive zero helper before defaults/initialiser, and register `Aggregate(base, type)` cleanup after init for arrays of owners/owning structs.
- `emitLocalArrayInit` for `OWN` elements: for each list element `val v = expr.emitMove(element)` then store ptr into element address (do not use `emit`); string initializer impossible by sema.
- `emitStructArrayInit`/`emitStructFieldValues`: for field type `OWN`, use `stmt`/`expr.emitMove(value)` and store ptr into field address; nested struct fields recurse; omitted owner fields remain null from zeroing.
- `emitAggregateDrop` array branch uses the same reverse loop helper for `OWN` and owning `STRUCT` elements; GEP stride uses element type size (`ptr` for own, struct size for struct arrays).

- [ ] **Step 4: Implement owner array element access/replacement/move**

- `ExprEmitter.emitArrayAccess`: `OWN` element uses `arrayElementPtr` with `ptr` element type and loads `ptr`.
- `ExprEmitter.structBase` for `ArrayAccess` with result type `OWN`: load handle from element address before field GEP/borrow; `emitMove` for `ArrayAccess` loads and stores null at element address.
- `ExprEmitter.emitAssign` `ArrayAccess` `OWN` branch: compute element address, emit RHS move, resolve element cleanup (local `DataSymbol.ownCleanup` or owning array field `GlobalDecl.ownCleanup`), `stmt.emitDropHandle(address, cleanup)`, store new handle.
- Borrows of `kids[i]` pass the loaded handle (not the element slot address).

- [ ] **Step 5: Run focused tests**

Run: `./gradlew test --tests pl.qus.wolin.ir.OwnIrTest --tests pl.qus.wolin.ir.ArrayInitIrTest --tests pl.qus.wolin.ir.StructIrTest`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit message: `feat(ir): support local own arrays and owning struct arrays`

---

### Task 5: 6502 Integration Tests in VICE

**Files:**
- Modify: `src/test/kotlin/pl/qus/wolin/it/OwnRunTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/C64HeapItTest.kt` (if heap zero behavior is tested there)

**Interfaces:**
- Uses existing `runProgram`/VICE memory dump harness; screen/memory bytes at `$0400` report drop counts and `heapBytesUsed() == 0`.

- [ ] **Step 1: Write failing VICE tests**

Add `OwnRunTest` cases:
- Struct field lifecycle: `Holder { var child: own E }`, create holder local, assign `h.child = make()`, borrow/mutate child, replace child (old drops, new stays), move child out to local, verify field is cleared and each object drops once, final heap bytes used 0 and expected drop count.
- Nested owning struct fields: `Outer { var inner: Holder; var child: own E }` drops both in reverse order, heap clean.
- Owner arrays: local `own E[ubyte, 3] = [make(1), make(2)]`, replace index 0, move out index 1, leave index 2, verify drop count 3 and heap clean; struct array `Holder[2]` with owner fields drops both elements.
- Heap-allocated owning struct: `heapNew<Holder> { }` with omitted child field plus a second object assigned into child; leaving scope drops null harmlessly and child once; heap clean.
- `heapAllocFor<Holder>()` zeroes owner slots before `heapWrite<Holder>` assigns a child (if tested here).
- Inputs/tests set `drops` counters and output expected bytes in `out[...]` slots.

- [ ] **Step 2: Run `OwnRunTest` and verify the new tests fail**

Run: `./gradlew test --tests pl.qus.wolin.it.OwnRunTest`
Expected: compile/runtime failures on the new cases (existing owner tests still pass). Requires LLVM-MOS SDK and `xvfb-run`/`x64sc`.

- [ ] **Step 3: Fix any end-to-end issues found**

Adjust emitter/checker only where the failing 6502 cases expose a real defect; rerun each new test.

- [ ] **Step 4: Run focused integration tests**

Run: `./gradlew test --tests pl.qus.wolin.it.OwnRunTest --tests pl.qus.wolin.it.C64HeapItTest`
Expected: PASS.

- [ ] **Step 5: Commit**

Commit message: `test(it): verify own fields and arrays on 6502`

---

### Task 6: Reference, Examples, and TODO

**Files:**
- Modify: `reference/Pointers.md`
- Modify: `reference/Structs.md`
- Modify: `reference/Arrays.md`
- Modify: `reference/Functions.md`
- Modify: `reference/Semantic notes.md`
- Modify: `reference/Stdlib.md`
- Modify: `examples/own.kt`
- Modify: `TODO.md`

- [ ] **Step 1: Update reference docs**

- `Pointers.md`: document owner fields, `own T[N]` arrays, zeroing, move-in/out/replacement, recursive drop order, heap release order (`drop()`, nested owners, `heapFree`), `val`/borrow rules, restrictions, and diagnostics; remove old "own not allowed in struct fields/arrays".
- `Structs.md`: move-only outer structs, nested owner fields, owner field rules (`var` only, no initialiser), self-ownership rejected.
- `Arrays.md`: `own T[N]` local arrays, list initialisers, struct arrays with owner fields, storage-only restrictions.
- `Functions.md`: struct parameters and borrows over owning structs/fields/elements.
- `Semantic notes.md`: add/change the diagnostics table entries from the spec §11.
- `Stdlib.md`: `heapNew` and `heapAllocFor` zero the block; `heapAlloc` stays unzeroed.

- [ ] **Step 2: Update `examples/own.kt`**

Extend the example to allocate an owning struct with an `own` field, a local owner array, replace one owner, move another out, and print final drops/heap used/clean; keep the screen within 25 rows and preserve the existing heap-clean proof.

- [ ] **Step 3: Verify the example compiles**

Run: `tools/wolin-build/target/release/wolin-build examples/own.yml`
Expected: exits 0 and writes `examples/own.prg` (if the helper binary is missing, build it with `cargo build --release --manifest-path tools/wolin-build/Cargo.toml` first).

- [ ] **Step 4: Check off the TODO item**

Mark `[x] **own T in struct fields and arrays**` in `TODO.md` with no other list edits.

- [ ] **Step 5: Run final verification**

Run: `./gradlew test --tests pl.qus.wolin.sema.OwnTest --tests pl.qus.wolin.ir.OwnIrTest --tests pl.qus.wolin.it.OwnRunTest`
Expected: PASS after the last edit.

- [ ] **Step 6: Commit**

Commit message: `docs: document own fields/arrays and update own example`
