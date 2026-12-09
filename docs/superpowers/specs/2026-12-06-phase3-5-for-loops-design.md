# Phase 3.5 — Counted `for` Loops (Item 18)

Date: 2026-12-06. Status: approved for implementation.

## Intent

Implement [AUDIT.md](../../../AUDIT.md) Item 18 so C64 hardware, screen, sprite, and memory loops can be written concisely with `for` instead of manual `while` counters, with guaranteed termination on inclusive boundary values (`255` on `ubyte`, `65535` on `uword`, `127`/`-128` on `byte`, etc.) and with `step > 1`:

1. `for (i in a..b)` — ascending inclusive
2. `for (i in a until b)` — ascending exclusive
3. `for (i in a downTo b)` — descending inclusive
4. Optional `step s` on all three forms (`a..b step s`, `a until b step s`, `a downTo b step s`)
5. Optional explicit loop variable type (`for (i: uword in 0..1000)`)

---

## Design

### 1. Grammar (`KotlinParser.g4`)

No grammar changes are required:
- `forExpression` (`FOR NL* LPAREN annotations* (variableDeclaration | multiVariableDeclaration) IN expression RPAREN NL* controlStructureBody?`) already accepts `for (i in ...)` and `for (i: T in ...)`.
- `rangeExpression` (`additiveExpression (RANGE NL* additiveExpression)*`) parses `a..b`.
- `infixFunctionCall` (`rangeExpression (simpleIdentifier NL* rangeExpression)*`) parses `a until b`, `a downTo b`, `a..b step s`, `a until b step s`, `a downTo b step s`, and parenthesized `(a..b) step s`.

Standalone range expressions outside `for` (`val r = 0..10`, `if (x in 0..10)`) remain rejected (`Unsupported construct: range expression` / `Unsupported construct: in check`).

### 2. AST (`Ast.kt`, `AstCopy.kt`)

Add `ForKind` and `ForStmt`:

```kotlin
enum class ForKind { UP_INCLUSIVE, UP_EXCLUSIVE, DOWN_INCLUSIVE }

data class ForStmt(
    val varName: String,
    val declaredType: WolinType?,
    val start: Expr,
    val end: Expr,
    val step: Expr?,
    val kind: ForKind,
    val body: List<Stmt>,
    val line: Int? = null,
    val varLocation: Location? = null,
) : Stmt {
    var type: WolinType = Types.unit
    var stepConst: Long? = null
    var endConst: Long? = null
}
```

`AstCopy.copyStmt` copies `ForStmt` recursively (copying `declaredType`, `start`, `end`, `step`, `body`, while resetting resolved fields `type`, `stepConst`, `endConst`).

### 3. Builder (`AstBuilder.kt`)

Replace `if (ctx.forExpression() != null) unsupported("for loop")` in `buildLoop` with `buildFor(ctx.forExpression())`, throwing `StmtSignal(ForStmt(...))`:
- Reject non-empty `annotations()` (`unsupported("for loop annotation")`) and `multiVariableDeclaration()` (`unsupported("destructuring in for loop")`).
- Parse `variableDeclaration`: `varName` and optional `type` via `buildType(it)` (carrying `declaredType` and `varLocation`).
- Extract the range expression from `ctx.expression()` (unwrapping outer `parenthesizedExpression` layers):
  - Expect no assignment, disjunction, conjunction, equality, comparison, `is`/`in`, or elvis operators; descend to `infixFunctionCall`.
  - Match:
    - `ops == []` and single `RANGE`: `UP_INCLUSIVE`, `step = null`
    - `ops == ["until"]` (with no `RANGE` on operands): `UP_EXCLUSIVE`, `step = null`
    - `ops == ["downTo"]` (with no `RANGE` on operands): `DOWN_INCLUSIVE`, `step = null`
    - `ops == ["step"]` where left operand is a `..` range or parenthesized range (`(a..b)`, `(a until b)`, `(a downTo b)` without nested `step`): preserves inner `kind`, sets `step`
    - `ops == ["until", "step"]` (no `RANGE` on operands): `UP_EXCLUSIVE`, sets `step`
    - `ops == ["downTo", "step"]` (no `RANGE` on operands): `DOWN_INCLUSIVE`, sets `step`
    - Anything else: `unsupported("for loop range")`.
- Build body via `buildControlBody(ctx.controlStructureBody())`.

### 4. Semantic Checking (`TypeChecker.kt`)

In `TypeChecker.checkFor(stmt: ForStmt)`:
1. Reject `stmt.varLocation != null`: `"For loop variable cannot have a fixed address"`.
2. If `stmt.declaredType != null`:
   - `resolveType(stmt.declaredType, stmt.line)`
   - Require `stmt.declaredType.isInteger && !stmt.declaredType.nullable`, else throw `"For loop variable must have an integer type, not ${stmt.declaredType}"`.
   - Check `stmt.start` and `stmt.end` with expected type `stmt.declaredType`, and require `sameType(..., stmt.declaredType)` (else `"Attempt reassign ${stmt.declaredType} $actual"`).
   - `loopType = stmt.declaredType`.
3. If `stmt.declaredType == null`:
   - Infer `loopType` from `stmt.start` and `stmt.end` using the same contextual literal rules as `checkBinary`:
     - If one side is a contextual integer literal and the other is not, check the non-literal side first and check the literal with that type.
     - If both sides are contextual integer literals, check each with `null`, and if their integer kinds differ and one literal fits in the other's type, re-type the narrower literal to the wider type; otherwise require matching types (`"Attempt reassign $startType $endType"`).
     - If neither is a contextual integer literal, check both with `null` and require matching integer types (`"Attempt reassign $startType $endType"`).
   - Require `loopType.isInteger`, else `"For loop variable must have an integer type, not $loopType"`.
4. If `stmt.step != null`:
   - Check `stmt.step` with expected type `loopType`, require `sameType(stepType, loopType)`.
   - If `isConstantExpr(stmt.step)`: fold with `ConstFolder.fold`. Let `stepVal = ConstOps.signedOrUnsigned(folded)`. If `stepVal <= 0`, throw `SemaException("For loop step must be positive", stmt.line)`. Store `stmt.stepConst = stepVal`.
5. If `isConstantExpr(stmt.end)`: fold with `ConstFolder.fold` and store `stmt.endConst = ConstOps.mask(folded.bits, loopType)`.
6. Record `stmt.type = loopType`.
7. Check `stmt.body` inside a child `scope` where `stmt.varName` is declared as a read-only `Symbol.DataSymbol(loopType, location = null, init = null, isVal = true)` so:
   - `start`, `end`, `step` are resolved in the **outer** scope (`for (i in 0..i)` sees outer `i`).
   - Mutating `i` in the body (`i = ...`, `i++`, `i--`, `out` arg) is rejected (`"Cannot assign to val ..."` / `"Cannot increment a val ..."`).
   - `i` does not leak past the loop.
8. Update AST walkers in `TypeChecker.kt`:
   - `walkBodyVarRefs`: check `start`, `end`, `step` in `localShadowed`, then `body` in `localShadowed + stmt.varName`.
   - `containsLocalDecl`: `is ForStmt -> true` (the loop counter uses a stack slot).
   - `visitLabelStmts`: visit `start`, `end`, `step`, and `body`.

### 5. Compile-Time Evaluation (`ConstEvaluator.kt`)

Support `ForStmt` inside `{ index -> ... }` array generators:
- Evaluate `start`, `end`, `step` in outer `EvalScope`.
- Verify `step > 0` (else throw `"For loop step must be positive"`).
- Run iterations in a child `EvalScope` with `stmt.varName` bound to `ConstValue.IntValue(ConstOps.mask(cur, stmt.type), stmt.type)`, honoring `ContinueSignal`, `BreakSignal`, `ReturnSignal`, and the per-element/total step budget.

### 6. LLVM IR Emission (`StmtEmitter.kt`, `ModuleEmitter.kt`)

#### Pre-scans
- `ModuleEmitter.usesStack`: `is ForStmt -> true` (leaf-IRQ frame check).
- `ModuleEmitter.collectStmtVarRefs`, `containsReturnStmt`, `containsBreak`: traverse `ForStmt`.
- `ModuleEmitter.stmtCanFallThrough`: `ForStmt` can fall through (`true`).
- `StmtEmitter.collectLocalDecls`, `collectTraitCellsIn`, `collectLabelNamesIn`: traverse `start`, `end`, `step`, `body`.
- `StmtEmitter.startFunction`: allocate entry-block `alloca` slots (`forVarSlots[forStmt]` for the loop variable, plus `forEndSlots[forStmt]` / `forStepSlots[forStmt]` when `endConst == null` / `stepConst == null`) so SSA dominance holds even in the presence of arbitrary function-local labels.

#### Wraparound-Free Loop Lowering (`StmtEmitter.emitFor`)
Let `ty` be `TypeMapper.ir(s.type).llvmName()` and `signed` be `isSigned(s.type)`:
1. Evaluate `start`, `end`, `step` in the current block (before pushing the loop scope).
2. Store `start` into `forVarSlots[s]` (and `end` / `step` into their slots if non-constant).
3. If `step` is non-constant (`s.step != null && s.stepConst == null`), guard positivity:
   - Signed: `icmp sgt $ty %step, 0`; Unsigned: `icmp ne $ty %step, 0`. If false, branch to `endL`.
4. Entry emptiness check (`start` vs `end`):
   - `UP_INCLUSIVE`: `icmp (sgt|ugt) $ty %start, %end` -> if true, branch to `endL`.
   - `UP_EXCLUSIVE`: `icmp (sge|uge) $ty %start, %end` -> if true, branch to `endL`.
   - `DOWN_INCLUSIVE`: `icmp (slt|ult) $ty %start, %end` -> if true, branch to `endL`.
   - Else branch to `bodyL`.
5. `bodyL`:
   - Push `vars` scope declaring `s.varName -> VarStorage.Local(varSlot)`.
   - Push `loops` entry `(stepL to endL)` so `continue` jumps to `stepL` (never skipping the increment/decrement!) and `break` jumps to `endL`.
   - Emit `s.body`; `ensureTerminatedOr(stepL)`.
6. `stepL`:
   - Load `%cur` from `varSlot` (and `%end` / `%step` if non-constant).
   - **Fast path for constant `step == 1` (`s.step == null || s.stepConst == 1L`):**
     - `UP_INCLUSIVE`: if `%cur == %end`, branch `endL`; else `%next = add $ty %cur, 1`, store `%next`, branch `bodyL`.
     - `DOWN_INCLUSIVE`: if `%cur == %end`, branch `endL`; else `%next = sub $ty %cur, 1`, store `%next`, branch `bodyL`.
     - `UP_EXCLUSIVE`: `%next = add $ty %cur, 1`; if `%next < %end` (`slt|ult`), store `%next` and branch `bodyL`; else branch `endL`. (Since `%cur < %end <= MAX_T`, `%cur + 1 <= MAX_T` never overflows.)
   - **General path (`step > 1` or runtime `step`):**
     Since the entry check and induction guarantee `%cur <= %end` (ascending) or `%cur >= %end` (descending) in `s.type`'s ordering, the exact mathematical distance fits in `[0, 2^W - 1]` as an **unsigned** $W$-bit value in two's complement for both signed and unsigned `s.type`, and `%step > 0` fits in `[1, 2^W - 1]` as unsigned:
     - `UP_INCLUSIVE`: `%rem = sub $ty %end, %cur`; `%more = icmp uge $ty %rem, %step`; if `%more`: `%next = add $ty %cur, %step`, store `%next`, branch `bodyL`; else branch `endL`.
     - `UP_EXCLUSIVE`: `%rem = sub $ty %end, %cur`; `%more = icmp ugt $ty %rem, %step`; if `%more`: `%next = add $ty %cur, %step`, store `%next`, branch `bodyL`; else branch `endL`.
     - `DOWN_INCLUSIVE`: `%rem = sub $ty %cur, %end`; `%more = icmp uge $ty %rem, %step`; if `%more`: `%next = sub $ty %cur, %step`, store `%next`, branch `bodyL`; else branch `endL`.
7. `endL`: open `endL`.

This guarantees zero wraparound bugs at `255` (`ubyte`), `65535` (`uword`), `4294967295` (`udword`), `127`/`-128` (`byte`), `32767`/`-32768` (`word`), and `2147483647`/`-2147483648` (`dword`), for all `step` values.

---

## Documentation & Audit Cleanup

- Remove Item 18 from [AUDIT.md](../../../AUDIT.md).
- Document `for` loops (`..`, `until`, `downTo`, `step`, optional `: Type`, read-only loop variable, safe inclusive bounds) and new diagnostics in [REFERENCE.md](../../../reference/REFERENCE.md).
- Update `UnsupportedTest.kt` (replace `for loops are rejected` with tests pinning that `for` loops work while unsupported `for` forms / standalone ranges remain rejected).
