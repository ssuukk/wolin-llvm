# Phase 1 — Hardware Correctness & Optimizer Safety

Date: 2026-12-05. Status: approved for implementation.

## Intent

Close the four silent hardware-correctness bugs identified in `AUDIT.md` (Phase 1, Items 1–4) so C64 low-level programs and interrupt handlers compile safely under LLVM `-O2`:

1. **Volatile fixed-address arrays & array fields:** `ArrayAccess` reads, writes, and compound assignments on fixed-address arrays (or array fields of fixed-address structs) must emit `load volatile` / `store volatile` so LLVM `-O2` cannot hoist, merge, or dead-store-eliminate hardware I/O accesses.
2. **Array element `++` / `--` write-back:** `arr[i]++`, `++arr[i]`, `arr[i]--`, `--arr[i]` must store the updated value back to the element (evaluating the index/address once, and using `volatile` when the underlying storage is fixed or volatile).
3. **`volatile` property modifier:** Allow `volatile var` declarations at global, local, and struct-field scope so variables shared with `interrupt fun` handlers emit `load volatile` / `store volatile` without requiring a hardcoded `^0x...` address.
4. **Safe `interrupt fun` with `return@<addr>` and mixed `return`:** An `interrupt fun` containing `return@<addr>` must preserve all LLVM-MOS virtual zero-page registers (`__rc*`) and `__rc0`/`__rc1` across `$0314` KERNAL-chained handlers without corrupting the stack, and any plain `return` or fall-through inside an `interrupt fun` must exit via `rti`, never `rts`.

---

## Design

### 1. Volatile storage propagation (`ExprEmitter`, `StmtEmitter`, `GlobalInitEmitter`)

Replace `ExprEmitter.isFixedStorage(expr)` with `isVolatileStorage(expr)` covering every volatile root:
- `VarRef`: true when `stmt.vars.lookup(name)` is `VarStorage.Fixed`, `VarStorage.Global(isVolatile = true)`, or `VarStorage.Local(isVolatile = true)`.
- `ArrayAccess`: `isVolatileStorage(expr.array)`.
- `MemberAccess`: `memberField(expr).isVolatile || isVolatileStorage(expr.receiver)`.
- `ThisRef`: `true` (preserves existing shared-method conservative behavior).

Apply `isVolatileStorage` uniformly in:
- `ExprEmitter.emitArrayAccess`: `load volatile` when `isVolatileStorage(a.array)`.
- `ExprEmitter.emitAssign` (`ArrayAccess`): `store volatile` (and `load volatile` + `store volatile` for compound assignments) when `isVolatileStorage(target.array)`.
- `ExprEmitter.emitMemberAccess`, `emitAssign` (`MemberAccess`), `emitIncDec` (`MemberAccess`): check `isVolatileStorage(target)` (which includes `field.isVolatile` and `isVolatileStorage(receiver)`).
- `ExprEmitter.emitVarRef`, `loadVar`, `storeVar`, `emitArrayBase`: emit `load volatile` / `store volatile` when `VarStorage.Global` or `VarStorage.Local` has `isVolatile = true`.
- `ExprEmitter.emitStructDefaults` / `emitArrayFieldDefaults`: keep `volatile || field.isVolatile` for field default stores.
- `GlobalInitEmitter` and `StmtEmitter`: pass `volatile = isFixed(g) || g.isVolatile` (and `d.isVolatile` for locals) for default/runtime stores.

### 2. Array element `++` / `--` write-back (`TypeChecker`, `ExprEmitter`)

- In `TypeChecker.rejectUpdate`: if `target is ArrayAccess && target.array.type.kind != TypeKind.ARRAY`, reject with `"Cannot $what a value that is not an array"` so `s[i]++` on a `string` (which is `.rodata`) is rejected consistently with `s[i] = ...`.
- In `ExprEmitter.emitIncDec`: add an `operand is ArrayAccess` branch before the fallback:
  - Compute `base = emitArrayBase(operand.array)` and `idx = promoteIndex(emit(operand.index), operand.index.type)` once.
  - Compute `p = getelementptr ${ety.llvmName()}, ptr ${base.name}, i16 ${idx.name}`.
  - Determine `vol = if (isVolatileStorage(operand.array)) "volatile " else ""`.
  - Emit `t = load $vol${ety.llvmName()}, ptr ${p.name}`, `r = add/sub ${ety.llvmName()} ${t.name}, ${abs(delta)}`, `store $vol${ety.llvmName()} ${r.name}, ptr ${p.name}`.
  - Return `r` if `e.prefix` else `t`.

### 3. `volatile` property modifier

- **Grammar (`KotlinLexer.g4`, `KotlinParser.g4`):**
  - Add `VOLATILE: 'volatile' ;` and `Inside_VOLATILE: VOLATILE -> type(VOLATILE) ;` to `KotlinLexer.g4`.
  - Add `| VOLATILE` to `propertyModifier` and `simpleIdentifier` (soft keyword, so existing identifiers named `volatile` keep parsing).
  - Function declarations continue to reject `volatile` via `Unsupported construct: function modifier 'volatile'`.
- **AST & Scope (`Ast.kt`, `Scope.kt`, `ImportResolver.kt`, `TypeChecker.kt`):**
  - Add `val isVolatile: Boolean = false` to `GlobalDecl`, `LocalDecl`, and `Symbol.DataSymbol`.
  - Propagate `isVolatile` in `ImportResolver.resolveGlobal`, `TypeChecker.checkFile` (same-package + local file globals), `TypeChecker.checkGlobal`, and `TypeChecker.checkStmt` (`LocalDecl`).
- **Builder (`AstBuilder.kt`):**
  - `checkPropertyModifiers` returns `PropertyModifiers(val isConst: Boolean, val isVolatile: Boolean)`.
  - Reject `const` + `volatile` with `"A declaration cannot be both const and volatile"`.
  - Reject `volatile val` with `"A volatile declaration must be a var"`.

### 4. `interrupt fun` with `return@<addr>` and mixed `return`

#### Why omitting `"interrupt"` fails
When `fn.returnAt` is non-empty, `ModuleEmitter` previously dropped `"interrupt"` for the entire function. That caused two bugs:
1. Any plain `return` or fall-through path in the same `interrupt fun` emitted `rts` instead of `rti`.
2. On `$0314` KERNAL-chained handlers ending in `return@0xea31`/`return@0xea81`, LLVM-MOS treated the function as a regular C-ABI function, clobbering caller-saved `__rc2..__rc19` (and pushing callee-saved `__rc20+` / adjusting `__rc0`/`__rc1` without popping before `jmp $ea31`).

#### Trampoline design (`IrBuilder`, `StmtEmitter`, `ModuleEmitter`)
- Add `"naked"` to `IrBuilder.KEYWORD_ATTRIBUTES` so `attributes #N = { naked }` renders without quotes.
- **When `fn.returnAt.isEmpty()`:** Unchanged — emit the function directly with `"interrupt"`.
- **When `fn.returnAt.isNotEmpty()`:**
  1. Emit an `internal` body function `@"<mangled>.__body"` with `attributes = listOf("interrupt")` (preserving `"noinline"` if requested). Because it carries `"interrupt"`, LLVM-MOS emits `cld`, adjusts `__rc0`/`__rc1`, saves `A`, `X`, `Y`, and the exact set of `__rc*` clobbered by the body and its callees, restores them all on `ret void`, and returns via `rti`.
  2. Emit the exported entry point `@"<mangled>"` with `attributes = listOf("naked")`. It pushes a synthetic `RTI` return frame (`.Lafter` high byte, `.Lafter` low byte, `php`) onto the hardware stack and executes `jmp @"<mangled>.__body"`. When `@"<mangled>.__body"` executes `rti`, execution lands at `.Lafter` with all `__rc*` and `__rc0`/`__rc1` restored and the original entry stack (`[Y, X, A, P, PCL, PCH]` on `$0314`, or `[P, PCL, PCH]` on `$FFFE`) untouched.
  3. **Exit dispatch at `.Lafter`:**
     - **Fast path** (single distinct `ReturnAtAddress` and no reachable plain `ReturnStmt` / fall-through): no global dispatch variable is emitted; every `return@<addr>` inside `__body` simply emits `ret void`, and `.Lafter` is a single `jmp $<hex>`.
     - **Dispatch path** (multiple distinct `ReturnAtAddress` targets, or a reachable plain `return` / fall-through): emit `@"<mangled>.__irq_target" = internal global i8 0`. Index `0` is `rti` (when plain `return` or fall-through is reachable); indices `1..N` (or `0..N-1` if no `rti` path) correspond to each distinct `ReturnAtAddress`. Inside `__body`, every exit writes its index via `store volatile i8 <idx>, ptr @"<mangled>.__irq_target"` and emits `ret void`. At `.Lafter`, inline asm preserves `A` with `pha`/`pla`, checks `@"<mangled>.__irq_target"`, and executes `pla; rti` or `pla; jmp $<hex>`.
  4. **Globally unique asm labels:** Derive `.Lafter` and branch labels from the sanitized `Mangler.functionSymbol(mangledPrefix, fn)` so multi-module LTO never collides.

## Diagnostics

| Message | Cause |
|---|---|
| `A declaration cannot be both const and volatile` | `const` and `volatile` combined on one property |
| `A volatile declaration must be a var` | `volatile val x = ...` |
| `Cannot increment a value that is not an array` / `Cannot decrement a value that is not an array` | `s[i]++` or `s[i]--` on a `string` |

## Review Focus

1. Fixed-address array and fixed-struct array-field loads/stores/compound-assigns emit `volatile` (`GoldenIrTest` / `ArrayInitIrTest` / `StructIrTest`).
2. `arr[i]++` / `++arr[i]` / `arr[i]--` / `--arr[i]` writes back once and preserves `volatile` on fixed/volatile arrays (IR + VICE tests).
3. `volatile var` works for globals, locals, struct fields, and across modules; `volatile val` and `const volatile` are rejected; `volatile` stays a soft keyword (`VolatileTest`, `VolatileIrTest`, `VolatileItTest`).
4. `interrupt fun` with `return@0xea31` preserves `__rc*` registers across calls in `main()` under VICE (`InterruptTest`), and mixed `return` / `return@<addr>` emits `rti` on plain `return` / fall-through and `jmp $<addr>` on `return@<addr>` (`GoldenIrTest`, `InterruptTest`).
