# REU-Backed Owners (`reuOwn T`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add move-only, automatically dropped `reuOwn T` handles and nullable `reuOwn T?` for `stdlib/wolin/reu_heap.kt` objects, with implicit pin/unpin on every access/borrow.

**Architecture:** `TypeKind.REU_OWN` is a 4-byte `i32` handle (`REU_NULL = 0`) with the existing ownership/null-flow engine. The emitter pins REU objects into the C64 cache (`reuPinRead`/`reuPinWrite`) around field/method/borrow operations, unpins after, and on scope exit pins write, calls `T.drop`, recursively drops contained C64 `own` fields, unpins, then calls `reuFree`.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), ANTLR Kotlin parser, LLVM-MOS SDK, VICE (`x64sc` with `-reu`), JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-15-reu-owners-design.md`

## Global Constraints

- `reuOwn T` / `reuOwn T?` are allowed only as locals, parameters, and returns; fields, arrays, globals, fixed/CPU/volatile storage, slices, const, trait values, interrupts, non-inlined closures/function types, and extension receivers reject them with `reuOwn T is only allowed as a local variable, parameter, or return type`.
- Handle is 4 bytes (`i32`, `REU_NULL = 0`); element struct must implement visible `Drop` and have `sizeOf<T>() in 1..2048` (`REU_CACHE_BYTES`).
- Implicit pin failure is unrecoverable; explicit `reuRead`/`reuWrite` remain recoverable. No trait coercion from `reuOwn T` in v1.
- Reuse the `Drop` trait from `stdlib/wolin/heap.kt`; `reuOwn` programs require `wolin.reuPinRead`, `reuPinWrite`, `reuUnpin`, and `reuFree` from `stdlib/wolin/reu_heap.kt`.
- `reuAlloc`/`reuAllocInit` stay raw `udword` APIs. `reuNew<T>` returns `reuOwn T` (zero handle on OOM); `reuTryNew<T>` returns `reuOwn T?` (null and skipped body on OOM/pin failure). Both zero the block before running the body.
- Update `reference/`, `examples/reu_heap.kt`, and `TODO.md` when the feature lands.
- Run focused Gradle tests after each task; VICE tests require SDK and `xvfb-run`.

## Review Focus

- Pin lifetime across nested accesses/calls: `e.field = f(e2.field)`, `damage(e, 10)`, and nested `e.inner.hp` must pin read/write as appropriate and unpin exactly once per acquired pin after the outermost operation; no pinned C64 pointer may escape a call. (Task 3 IR tests, Task 4 VICE.)
- Cache write persistence: mutate a `reuOwn T` field/method, pin enough other objects to evict it, then read it again; the write must survive unpin/eviction. (Task 4 VICE.)
- Drop cleanup ordering: zero handle skips everything; non-null pins write, calls `T.drop` while fields are live, recursively drops contained C64 `own` fields while still pinned, unpins, then frees. (Task 2 IR, Task 4 VICE.)
- Recoverable OOM and null flow: `reuTryNew` on an exhausted REU arena returns `null`, skips the body, runs no Drop/free, and a later allocation succeeds once blocks are freed; `reuOwn T?` narrows/passes/moves like `own T?`. (Task 4 VICE.)
- Move/type separation: moving a `reuOwn` handle zeroes the 4-byte source; `e = null` drops the old object; `reuOwn T` never assigns to/from `own T` or `udword`; `e == null` lowers to `i32` zero comparison. (Tasks 1–3.)

---

### Task 1: `reuOwn` Syntax, Type Model, Ownership Sema, and Nullable Rules

**Files:**
- Modify: `src/main/antlr/KotlinLexer.g4`
- Modify: `src/main/antlr/KotlinParser.g4`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Mangler.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Ownership.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`OwnCleanup` fields)
- Test: `src/test/kotlin/pl/qus/wolin/sema/ReuOwnTest.kt` (new)
- Test: `src/test/kotlin/pl/qus/wolin/sema/OwnTest.kt` (update nullable diagnostic expectation at line 748)

**Interfaces:**
- Lexer `REUOWN: 'reuOwn'` in default and `Inside_` modes; grammar `typeReference` alternative `REUOWN ownedType (arrayDeclaration)?`.
- `TypeKind.REU_OWN`; `Types.reuOwn(element: WolinType): WolinType`; `WolinType.toString()` prints `reuOwn T`/`reuOwn T?`.
- Helpers in `Types.kt`: `val WolinType.isOwnerType: Boolean` (`OWN` or `REU_OWN`), `val WolinType.isReuOwner: Boolean`, `val WolinType.isHeapOwner: Boolean`; `typeContainsOwn` includes `REU_OWN`.
- `sameType`/`assignableTo` distinguish `OWN` and `REU_OWN`; only same-kind widening (`reuOwn T → reuOwn T?`), `NullLit` → `reuOwn T?`.
- `Mangler.typeTag(REU_OWN)` uses a new prefix `R_<element>`; `sizeOf(REU_OWN)=4`; `TypeMapper.ir(REU_OWN)=IrType.I32`.
- `Ast.OwnCleanup` gains `isReu: Boolean = false`, `pinReadSymbol: String? = null`, `pinWriteSymbol: String? = null`, `unpinSymbol: String? = null` (existing `dropSymbol`/`freeSymbol`/`elementType` retained).
- `TypeChecker.ownCleanupFor(REU_OWN)` resolves `impl T : Drop`, `sizeOf<T>() in 1..2048`, and visible `reuPinRead(udword)->uword`, `reuPinWrite(udword)->uword`, `reuUnpin(udword)->unit`, `reuFree(udword)->bool`; stores mangled symbols in `OwnCleanup`.
- `Ownership` treats `REU_OWN` as an owner for states, borrow scopes, and nullable non-null facts (`isNullableOwner` checks both owner kinds).
- `resolveType` accepts nullable `OWN`/`REU_OWN`, reports `Only own T or reuOwn T can be nullable` for other nullable types, rejects `REU_OWN` in non-local/param/return positions with `reuOwn T is only allowed as a local variable, parameter, or return type`, rejects nested any-owner with `Nested own type is not allowed`.
- Null comparisons accept either `own T?` or `reuOwn T?` named `VarRef`; `NullLit` is typed as expected nullable owner; overload contextual matching accepts `NullLit` for both nullable owner kinds.
- `__reuOwnFromUword` bridge name restricted to package `wolin` with `reuOwnFromUword is only available in package wolin`.
- Trait coercion from `reuOwn T` rejects with `reuOwn T cannot be used as a trait value`.

- [ ] **Step 1: Write failing sema tests in `ReuOwnTest.kt`**

Create `ReuOwnTest` with the same `check`/`rejects` helper as `OwnTest` and a base stub:

```kotlin
trait Drop { fun drop() {} }
struct E { var hp: ubyte }
impl E : Drop { fun drop() {} }
fun reuPinRead(h: udword): uword { return 0 }
fun reuPinWrite(h: udword): uword { return 0 }
fun reuUnpin(h: udword) {}
fun reuFree(h: udword): bool { return false }
external fun mk(): reuOwn E
external fun mkOpt(): reuOwn E?
```

Add tests:
- `reuOwn locals parameters and returns are accepted with Drop and REU runtime`.
- `reuOwn element rules reject non-struct missing Drop and oversized structs`:
  `reuOwn ubyte` rejected; `struct NoDrop {...}` → `has no Drop impl`; `struct Big { var raw: ubyte[2049] }` with Drop → `reuOwn T size must fit the REU cache (1..2048 bytes)`.
- `reuOwn is rejected outside locals parameters and returns`:
  `struct Holder { var child: reuOwn E }`, `var xs: reuOwn E[2]`, `var g: reuOwn E`, fixed/CPU/volatile locals, interrupt local, slice `reuOwn E[]`, non-inlined closure/function type, extension receiver → `reuOwn T is only allowed as a local variable, parameter, or return type`.
- `none owner nullable types and nested owners are rejected`:
  `ubyte?` → `Only own T or reuOwn T can be nullable`; `own reuOwn E`, `reuOwn own E`, `reuOwn reuOwn E` → `Nested own type is not allowed`.
- `reuOwn missing runtime symbols and bridge visibility are rejected`:
  missing `reuPinRead` etc → `reuOwn T requires wolin.reu_heap`; calling `__reuOwnFromUword` from `package app` → `reuOwnFromUword is only available in package wolin`.
- `reuOwn does not assign to or from own T or udword`:
  `val x: reuOwn E = mkOwnE()` and `val u: udword = mk()` and `val o: own E = mk()` → `Attempt reassign`.
- `reuOwn moves and nullable widening work`:
  `val a: reuOwn E = mk(); val b: reuOwn E = a; b.hp = 1` accepted; using `a` after move → `use of moved value a`; `val c: reuOwn E? = mk()`, `var d: reuOwn E? = null`, `fun f(): reuOwn E? { return null }`, `fun g(): reuOwn E? { return mk() }` accepted; `e == null`, `e != null`, `null == e`, `null != e` accepted; `mk() == null` → `nullable owner must be bound to a local variable before checking`; non-null `mk() == null` → `Operator == is not defined for own values`; `e == e` rejected.
- `reuOwn null flow and gates follow own T? rules`:
  `if (e != null) { e.hp = 1; damage(e, 1); val c: reuOwn E = e }` accepted; un-narrowed `e.hp`/`damage(e)`/`val c: reuOwn E = e` rejected with `nullable own T must be checked for null before use`; `f(null)` overload picks `reuOwn E?`; two nullable `reuOwn E?` overloads ambiguous.
- `reuOwn trait coercion is rejected`:
  `trait T { fun f() } struct E ... impl E : T ... fun use(x: T) {} fun main() { val e: reuOwn E = mk(); use(e) }` → `reuOwn T cannot be used as a trait value`.

- [ ] **Step 2: Run `ReuOwnTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.sema.ReuOwnTest`
Expected: failures from missing `reuOwn` keyword/type and new checks.

- [ ] **Step 3: Add syntax and type model**

- Add `REUOWN: 'reuOwn'` lexer token and `Inside_REUOWN` rule; add parser alternative; build `Types.reuOwn(inner)` in `AstBuilder`.
- Add `TypeKind.REU_OWN`, helpers, `toString`, `sizeOf`, `sameType`, `assignableTo`, `typeContainsOwn`, `Types.reuOwn`.
- Add `R_` mangling tag and `TypeMapper.ir` i32 mapping; fix exhaustive switches until `compileKotlin` passes.
- Update `OwnTest` nullable diagnostic expectation to `Only own T or reuOwn T can be nullable`.

- [ ] **Step 4: Extend checker ownership, cleanup, null logic, and restrictions**

- Generalize owner checks in `Ownership` and `TypeChecker` from `kind == OWN` to `isOwnerType` where semantics are shared (moves, null flow, nullable comparisons, overload `NullLit`, cleanup registration).
- Add `resolveType` position validation and size/element checks; add `ownCleanupFor(REU_OWN)` resolving REU symbols and storing them in `OwnCleanup`.
- Add early `reuOwn` position checks at globals, fields, arrays, fixed/CPU/volatile storage, slices, const, interrupts, closures/function types, and extension receivers so they report `reuOwn T is only allowed as a local variable, parameter, or return type`.
- Reject trait coercion from `reuOwn` with `reuOwn T cannot be used as a trait value`.
- Restrict `__reuOwnFromUword` calls to package `wolin`.

- [ ] **Step 5: Run focused sema tests**

Run: `./gradlew test --tests pl.qus.wolin.sema.ReuOwnTest --tests pl.qus.wolin.sema.OwnTest --tests pl.qus.wolin.sema.StructTest --tests pl.qus.wolin.sema.UnsupportedTest`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit message: `feat(sema): model reuOwn handles and nullable REU owners`

---

### Task 2: REU Allocation Helpers and IR Storage, Moves, Null Checks, and Drop Cleanup

**Files:**
- Modify: `stdlib/wolin/reu_heap.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (bridge signature/visibility if not complete in Task 1)
- Test: `src/test/kotlin/pl/qus/wolin/ir/ReuOwnIrTest.kt` (new)

**Interfaces:**
- `stdlib/wolin/reu_heap.kt` adds `internal external fun <T> __reuOwnFromUword(handle: udword): reuOwn T`, `inline fun <T> reuTryNew(body: (var view: T^) -> unit): reuOwn T?`, and `inline fun <T> reuNew(body: (var view: T^) -> unit): reuOwn T`.
- `reuTryNew`: `reuAlloc(sizeOf<T>())`; if `REU_NULL` return `null`; pin write; if pin returns 0 free and return `null`; zero bytes with `fill(addr, sizeOf<T>(), 0)` and `defer { reuUnpin(h) }`; bind `var view: T^addr`; run `body(view)`; return `__reuOwnFromUword<T>(h)`. `reuNew` calls `reuTryNew` and converts null to `__reuOwnFromUword<T>(REU_NULL)`.
- Emitter generalizes owner handle type/null value through helpers (`let handleType = TypeMapper.ir(type)`, empty handle `ptr null` for heap vs `i32 0` for REU).
- `emitDropHandle(REU_OWN)`: load `i32` handle; `icmp ne i32 %h, 0`; drop block calls `pinWriteSymbol(i32 %h)` -> `ptr` (i16 result converted with `inttoptr` if needed by pin call signature `uword` return -> `inttoptr i16 ... to ptr`); calls `dropSymbol(ptr)`; if element contains C64 `own` fields calls `emitAggregateDrop(ptr, element)`; calls `unpinSymbol(i32 %h)`; calls `freeSymbol(i32 %h)`; after block. Null skips all.
- `emitMove(REU_OWN)`: load `i32` from owned slot, store `i32 0`; MemberAccess/ArrayAccess owner slots are unreachable because fields/arrays reject REU_OWN.
- Null `NullLit` emission uses `i32 0` when its typed `e.type.kind == REU_OWN`, else `ptr null`.
- `emitBinary` null comparison: `REU_OWN` emits `icmp eq/ne i32 %h, 0`; `OWN` keeps `ptrtoint` + `i16` compare.
- Function parameters/returns/local slots for REU_OWN use `i32`; spill/move/drop cleanup follows existing owner paths with handle-type helper.

- [ ] **Step 1: Write failing IR tests in `ReuOwnIrTest.kt`**

Create a `reuHeapStub` (`package wolin`) with `trait Drop`, `__reuOwnFromUword`, `reuAlloc`, `reuPinRead`, `reuPinWrite`, `reuUnpin`, `reuFree`, `fill`, and inline `reuTryNew`/`reuNew` mirroring the real implementation. Use `ProgramBuilder` + `ModuleEmitter` like `OwnIrTest`.

Add tests:
- `reuOwn local slots are i32, moves store zero, and drop pins then drops unpins and frees`:
  source `external fun mk(): reuOwn E`; local `val e: reuOwn E = mk()`; assert `alloca i32`, `store i32`, `load i32`, `icmp ne i32`, call order `reuPinWrite` < `E.drop` < `reuUnpin` < `reuFree`, and no `heapFree`.
- `reuOwn return and parameter move use i32 and zero the source`:
  `fun pass(e: reuOwn E): reuOwn E { return e }`; assert mangled symbol has `R_` tag, `load i32`, `store i32 0`, `ret i32`.
- `nullable reuOwn null checks use i32 zero comparisons`:
  `var e: reuOwn E? = null; return (e == null) || (null != e)`; assert `store i32 0`, `icmp eq i32`, `icmp ne i32`, no `ptrtoint ptr`.
- `reuOwn drop recursively drops contained C64 own fields while pinned`:
  `struct Outer { var child: own Child }`, `struct Child`, both Drop, `external fun mkOuter(): reuOwn Outer`; scope exit order `reuPinWrite` < `Outer.drop` < `Child.drop` < `heapFree` < `reuUnpin` < `reuFree`.
- `reuTryNew and reuNew lower through allocation pin zero fill and unpin`:
  `fun run(): ubyte { val e: reuOwn E? = reuTryNew<E> { v -> v.hp = 1 }; if (e == null) return 0; return e.hp }`; assert `reuAlloc`, `fill`, `reuPinWrite`, `reuUnpin`, and `__reuOwnFromUword` presence; `reuNew<E>` version uses same helpers without nullable null return.
- `reuOwn signature tag differs from own and udword`:
  assert `define ... @\"app.main.pass$R_...\"` contains `R_` and not `pass$u32` or `pass$O_`.

- [ ] **Step 2: Run `ReuOwnIrTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.ir.ReuOwnIrTest`
Expected: failures from missing stdlib helpers/emitter lowering.

- [ ] **Step 3: Implement stdlib helpers and owner handle lowering**

- Add `__reuOwnFromUword`, `reuTryNew`, `reuNew` to `stdlib/wolin/reu_heap.kt` per interface; use `fill(addr, sizeOf<T>(), 0)` for zeroing and `defer { reuUnpin(h) }`.
- Generalize emitter owner handle storage/move/drop paths from hardcoded `ptr`/`i16` to handle-type helpers for `OWN` and `REU_OWN`; keep heap behavior unchanged.
- Implement REU null compare and `NullLit` i32 zero emission.
- Implement `emitDropHandle` REU branch with pin/drop/recursive-C64-owner/unpin/free ordering; ensure `dropMethodSymbols`/`dropFreeSymbols` include REU symbols as needed and `emitAggregateDrop` still handles C64 `own` fields inside an element struct.
- Ensure `emitCoercedReturnValue`, parameter spilling, call moves, and assignments move REU handles as i32 without touching heap paths.

- [ ] **Step 4: Run focused IR/sema tests**

Run: `./gradlew test --tests pl.qus.wolin.ir.ReuOwnIrTest --tests pl.qus.wolin.ir.OwnIrTest --tests pl.qus.wolin.sema.ReuOwnTest`
Expected: PASS.

- [ ] **Step 5: Commit**

Commit message: `feat(ir): lower reuOwn storage, null checks, and drop cleanup`

---

### Task 3: Implicit Pin/Unpin for Field Access, Methods, Borrows, and Struct Parameters

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (borrow/trait/struct-param rules if needed)
- Test: `src/test/kotlin/pl/qus/wolin/ir/ReuOwnIrTest.kt`

**Interfaces:**
- `VarStorage.Owned` carries the owner's `OwnCleanup` (or an equivalent lookup from resolved local/param symbols) so `ExprEmitter` can resolve `pinReadSymbol`, `pinWriteSymbol`, `unpinSymbol` for a `reuOwn` receiver.
- New emitter helper `withReuPin(cleanup: OwnCleanup, write: Boolean, handle: IrValue, body: (ptr: IrValue) -> IrValue): IrValue` emits:
  `ptr16 = call i16 @"pinSymbol"(i32 handle)`, `ptr = inttoptr i16 ptr16 to ptr`, `body(ptr)`, `call void @"unpinSymbol"(i32 handle)`, returns body result. In `void` contexts ignore result.
- Field read/member access on a `reuOwn T` receiver uses `withReuPin(cleanup, write = false)` around the enclosing access chain; nested field reads through the same pinned struct reuse the same `ptr` and emit one unpin after the outermost access.
- Field write/compound assignment/moving out a C64 `own` field uses `withReuPin(cleanup, write = true)` and returns/stores through the pinned network; move-out zeroes the field in the pinned view before unpin.
- Method call on a `reuOwn` receiver pins write around the call (receiver `ptr` passed as `this`) and unpins after the call returns.
- Auto-borrow to `T^` parameter pins read for the call; auto-borrow to `var T^` or writable struct parameter pins write for the call; plain struct pass-by-reference pins read or write per parameter mutability. Multiple pinned arguments/receiver are all unpinned after the call in balanced LIFO order.
- Temporary/nullable dereference rules unchanged: un-narrowed `reuOwn T?` fails sema; narrowed flow allows pinned access.
- No trait coercion from `reuOwn` in v1; reject in sema with `reuOwn T cannot be used as a trait value`.

- [ ] **Step 1: Write failing IR and sema tests**

Add to `ReuOwnIrTest.kt`:
- `field read pins read and unpins after loading the field`:
  `fun get(e: reuOwn E): ubyte { return e.hp }`; assert order `load i32` handle < `call i16 @"...reuPinRead"` < `getelementptr`/`load i8` < `call void @"...reuUnpin"`; result returned after unpin.
- `field write and compound assignment pin write around the store`:
  `e.hp = 7`, `e.hp -= 1`; assert `reuPinWrite` before `store i8`, `reuUnpin` after store, and no `reuPinRead`.
- `nested field read through a pinned reuOwn uses one pin`:
  `struct Inner { var hp: ubyte } struct E { var inner: Inner }`; `return e.inner.hp`; assert exactly one `reuPinRead` call and one `reuUnpin` call in the function.
- `method call pins receiver write and unpins after the call`:
  `impl E { fun hit(n: ubyte): ubyte { this.hp -= n; return this.hp } }`; `fun run(e: reuOwn E): ubyte { return e.hit(3) }`; assert pinWrite before `E.hit$u8` call, unpin after call, and no pin on callee body `this`.
- `auto-borrow to T^ and var T^ pins read/write and unpins after call`:
  `fun read(e: E^): ubyte { return e.hp }`, `fun damage(var e: E^, n: ubyte) { e.hp -= n }`, caller `read(e)` uses pinRead; `damage(e, 2)` uses pinWrite; both unpin after callee call; assert call order.
- `multiple borrow arguments and receiver are all pinned for the call and unpinned after`:
  `fun pair(a: E^, b: E^): ubyte`, `fun run(a: reuOwn E, b: reuOwn E): ubyte { return pair(a, b) }`; assert two pins before `pair` call and two unpins after, with matched handles (or at least count/order).
- `struct parameter pass-by-reference pins for the call`:
  `fun inspect(s: E): ubyte { return s.hp }` (and `var` variant if supported); `inspect(e)` pins read/write around the call and unpins after; move-out of `e` is rejected while borrowed if existing borrow rules apply.
- `moving a C64 own field out of reuOwn pins write zeroes the field and unpins`:
  `struct Child { var n: ubyte } impl Child : Drop`, `struct Outer { var child: own Child }`; `val c: own Child = o.child`; assert pinWrite before loading/zeroing `o.child`, unpin before `c`'s drop/return; `c` drop still runs.
- `narrowed nullable reuOwn field access pins after the null check`:
  `fun run(e: reuOwn E?): ubyte { if (e == null) return 0; return e.hp }`; assert `icmp eq i32` before `reuPinRead`, and pin/unpin around field load.
- Sema test in `ReuOwnTest`: `fn use(x: Trait); use(e)` rejects with `reuOwn T cannot be used as a trait value`; un-narrowed nullable `e.hp` / `damage(e)` rejected; temp `mk().hp` rejected with existing owner-binding message.

- [ ] **Step 2: Run `ReuOwnIrTest` and verify failures**

Run: `./gradlew test --tests pl.qus.wolin.ir.ReuOwnIrTest`
Expected: failures from missing pin/unpin calls and receiver lowering.

- [ ] **Step 3: Implement pin scoping and borrow lowering**

- Extend `VarStorage.Owned`/symbol lookup to carry `OwnCleanup` for local/param `reuOwn` handles.
- Add `ExprEmitter.withReuPin` and a per-access pin-scope mechanism so nested field chains reuse one `ptr` and unpin once after outermost evaluation; handle read vs write pins.
- Route field reads/writes/compound assignments/move-out of C64 `own` fields and method receivers through the pin helper; keep heap `own` receiver paths unchanged.
- Extend call emission to collect REU borrow pins for receiver, `T^`/`var T^` args, and struct pass-by-reference args; emit pin calls before the callee call, pass converted `ptr` args, and emit all unpins after the call. Preserve argument evaluation order and avoid moving borrowed owners.
- Add sema rejection for trait coercion from `reuOwn` and ensure existing borrow/move checks see `reuOwn` owners.

- [ ] **Step 4: Run focused IR/sema tests**

Run: `./gradlew test --tests pl.qus.wolin.ir.ReuOwnIrTest --tests pl.qus.wolin.ir.OwnIrTest --tests pl.qus.wolin.sema.ReuOwnTest --tests pl.qus.wolin.sema.OwnTest`
Expected: PASS.

- [ ] **Step 5: Commit**

Commit message: `feat(ir): pin and unpin reuOwn on access and borrow`

---

### Task 4: 6502/VICE Integration Tests for `reuOwn`

**Files:**
- Test: `src/test/kotlin/pl/qus/wolin/it/ReuOwnRunTest.kt` (new)
- Modify emitter/checker only for real defects exposed

- [ ] **Step 1: Write failing VICE tests**

Create `ReuOwnRunTest` with helper `runReuProgram(source, reuArgs = listOf("-reu", "-reusize", "512"), settleMillis = 10_000L)` compiling `stdlib/c64/reu.kt`, `stdlib/wolin/heap.kt`, `stdlib/wolin/reu_heap.kt`, and `main.kt`, then running `ViceRunner().run(output, 0x0400, 0x041F, settleMillis, reuArgs)`.

Tests:
- `reuOwn allocates mutates borrows and drops on REU`:
  `struct E { var hp: ubyte } impl E : Drop { fun drop() { drops++ } }`, `impl E { fun hit(n: ubyte): ubyte { this.hp -= n; return this.hp } }`; `fun make(): reuOwn E { return reuNew<E> { v -> v.hp = 90 } }`; `fun damage(var e: E^, n: ubyte) { e.hp -= n }`; `fun hpOf(e: E^): ubyte { return e.hp }`; main records `make()` value, field mutation, method call, `damage` borrow, `hpOf` borrow, drop count, and `reuFreeBlocks()` before/after; assert values, `drops` count, and free blocks equal baseline.
- `reuOwn writes persist through cache eviction`:
  Write `e.hp = 77`; allocate 12 other `reuOwn E` objects (or raw `reuAllocInit`) to force more than 8 cache slots; read `e.hp`; assert `77`, then drop all and free blocks restored. This pins that unpin/eviction flushes dirty cache writes.
- `reuTryNew returns null on exhausted REU and nullable owners flow on 6502`:
  Init 128 KiB REU (`-reu -reusize 128`); consume all free blocks with `reuAlloc(65535)` then `reuAlloc(65024)` (or loop `reuAlloc(256)` until `REU_NULL`), call `reuTryNew<E>` into `own`/`reuOwn E?` with `bodyRuns++`; assert null branch runs, `bodyRuns == 0`, `drops == 0`, no free change; free held blocks; then `reuTryNew<E>` succeeds, null flow `if (e == null) ...`, narrowing + move + return param/return tests, assign `e = null` drops old exactly once, final free blocks restored.
- `reuOwn nullable parameters returns moves and delegating cleanup run`:
  `fun take(e: reuOwn E?): ubyte { if (e == null) return 0; return e.hp }`, `fun giveNull(): reuOwn E? { return null }`, `fun giveOwn(): reuOwn E? { return reuNew<E> { v -> v.hp = 60 } }`, `val a: reuOwn E? = make(); val b: reuOwn E? = a; take(b)`; assert values and drop counts, heap/reu free restored.
- `reuOwn containing C64 own fields drops nested owner while pinned and frees REU block`:
  `struct Child { var n: ubyte } impl Child : Drop { fun drop() { childDrops++ } }`, `struct Outer { var child: own Child } impl Outer : Drop { fun drop() { outerDrops++ } }`; `fun makeOuter(): reuOwn Outer { return reuNew<Outer> { v -> v.child = heapNew<Child> { c -> c.n = 5 } } }`; local `val o: reuOwn Outer = makeOuter()`; assert `outerDrops == 1`, `childDrops == 1`, `heapBytesUsed() == 0`, and `reuFreeBlocks()` baseline restored.

- [ ] **Step 2: Run `ReuOwnRunTest` and verify failures/behavior**

Run: `./gradlew test --tests pl.qus.wolin.it.ReuOwnRunTest`
Expected: failures from missing behavior or real emitter/checker defects.

- [ ] **Step 3: Fix end-to-end defects**

Adjust emitter/checker/stdlib only for failures demonstrated by VICE tests (e.g., unpin ordering, fill zeroing, eviction persistence, C64 own drop through pinned pointer, OOM cleanup). Do not change spec scope.

- [ ] **Step 4: Run focused integration tests**

Run: `./gradlew test --tests pl.qus.wolin.it.ReuOwnRunTest --tests pl.qus.wolin.it.ReuHeapItTest`
Expected: PASS.

- [ ] **Step 5: Commit**

Commit message: `test(it): verify reuOwn and recoverable REU allocation on 6502`

---

### Task 5: Reference, Example, TODO, and Final Verification

**Files:**
- Modify: `reference/Pointers.md`
- Modify: `reference/Functions.md`
- Modify: `reference/Stdlib.md`
- Modify: `reference/Semantic notes.md`
- Modify: `examples/reu_heap.kt`
- Modify: `TODO.md`

- [ ] **Step 1: Update reference docs**

- `Pointers.md`: add REU owners (`reuOwn T`) section: 4-byte handle, allowed positions, `reuNew`/`reuTryNew`, implicit pin/unpin modes, cache window/size limit, drop ordering, nullable `reuOwn T?`, trait coercion rejection, link requirements (`c64/reu.kt`, `wolin/reu_heap.kt`, `wolin/heap.kt`).
- `Functions.md`: document `reuOwn T`/`reuOwn T?` parameter/return moves, auto-borrow pin/unpin behavior for `T^`/`var T^` and struct parameters, nullable narrowing/defaults/overload matching, and trait coercion rejection.
- `Stdlib.md`: add `__reuOwnFromUword<T>`, `reuNew<T>`, `reuTryNew<T>` (`reuAlloc`/`reuAllocInit` unchanged, zeroed blocks, skipped body and null on failure) and link requirements.
- `Semantic notes.md`: add/update diagnostics: `Only own T or reuOwn T can be nullable`, `reuOwn T is only allowed as a local variable, parameter, or return type`, `reuOwn T has no Drop impl`, `reuOwn T requires wolin.reu_heap`, `reuOwn T size must fit the REU cache (1..2048 bytes)`, `reuOwn T cannot be used as a trait value`, `reuOwnFromUword is only available in package wolin`; remove any stale `Only own T can be nullable` row.

- [ ] **Step 2: Extend `examples/reu_heap.kt`**

Add a small `struct ReuOwned { var hp: ubyte }` with `impl ReuOwned : Drop` (incrementing a drop counter), `fun tryOwned(): ubyte` using `val e: reuOwn ReuOwned? = reuTryNew<ReuOwned> { v -> v.hp = 42 }`, `if (e == null) return 0`, mutate/return `e.hp`, print at an unused screen row (keep within 25 rows), and update its row/drop checks. Keep existing raw `reuAllocInit` demo intact.

- [ ] **Step 3: Verify example compiles**

Run: `tools/wolin-build/target/release/wolin-build examples/reu_heap.yml`
Expected: exit 0, writes `examples/reu_heap.prg`.

- [ ] **Step 4: Check off TODO and final verification**

Mark `- [x] **REU-backed owners (`reuOwn T`)**` in `TODO.md` with wording mentioning `reuNew`/`reuTryNew`, implicit pin/unpin, nullable REU owners, and locals/parameters/returns only.

Run: `./gradlew test --tests pl.qus.wolin.sema.ReuOwnTest --tests pl.qus.wolin.ir.ReuOwnIrTest --tests pl.qus.wolin.it.ReuOwnRunTest`
Expected: PASS after last edit.

- [ ] **Step 5: Commit**

Commit message: `docs: document reuOwn and update REU example`
