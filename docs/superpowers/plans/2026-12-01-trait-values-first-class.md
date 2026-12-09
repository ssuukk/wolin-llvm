# Trait values first-class — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A trait value may be returned from a function and stored in a struct field.

**Architecture:** A trait value is the *address* of a 4-byte cell (data pointer + vtable pointer). Returning one cannot return the address — the callee's frame dies — so a trait **return** carries the cell's *contents* packed into an LLVM `i32` (low 16 bits: data pointer, high 16 bits: vtable pointer). The call site unpacks the `i32` into a fresh 4-byte cell and yields the cell's address, so a returned trait value behaves exactly like any other trait value. A trait-typed struct field is a 4-byte cell in the struct's packed layout.

**Tech Stack:** Kotlin 2.2.10, ANTLR 4.13.1, JUnit 5, LLVM IR text emitted for the llvm-mos 6502 backend (`mos-c64-clang -target mos`, SDK v23.2.0).

**Spec:** `docs/superpowers/specs/2026-12-01-trait-values-first-class-design.md` — read it before starting; this plan argues from it.

## Global Constraints

- A trait value is the address of a 4-byte cell. This is unchanged by this work: a trait value in a local, a global, a fixed address, an array element, a struct field, or a parameter is a `ptr` to a cell.
- Only the **return convention** differs: a trait return is an `i32` holding the cell's two 16-bit pointers. `TypeMapper.ir` keeps mapping `TRAIT -> Ptr`; a new `TypeMapper.irReturn` maps `TRAIT -> I32`.
- **Every `alloca` sits in the entry block.** This is the compiler's convention (`StmtEmitter.localSlots`), not a hard backend requirement: measured on the llvm-mos backend, LLVM promotes a mid-block `alloca` out of a loop, so there is no per-iteration stack growth. Follow the convention because it keeps the emitter's model simple — one place decides where storage lives.
- A trait-typed **parameter** keeps passing a cell address. `fun f(s: Shape)` is unchanged.
- A trait-typed struct field has **no initialiser**. Same rule as a struct-typed field.
- A fixed-address function cannot return a trait: no CPU register holds a 4-byte cell.
- A trait method may not return **its own** trait (infinite regress). Returning a *different* trait is allowed.
- The 6502 software stack is 1 KiB. Each trait-returning call site costs 4 bytes of entry-block stack.
- Kotlin style in this repo: 4-space indent, no wildcard imports, expression bodies where they fit, KDoc on non-obvious functions.
- Tests: sema tests in `src/test/kotlin/pl/qus/wolin/sema/`, IR tests in `src/test/kotlin/pl/qus/wolin/ir/`, 6502 integration tests in `src/test/kotlin/pl/qus/wolin/it/`.

## Review Focus

The spec implies these behaviours that no task's tests exercise directly. Each has a test in the task that owns the code.

1. **A trait-returning call inside a loop.** The cell must be entry-block allocated. A program that calls a trait-returning function 500 times in a loop must still produce the right answer. → Task 4.
2. **A trait-typed parameter still passes a cell address.** If `irReturn` leaks into the parameter sites, `fun f(s: Shape)` breaks — silently, as a wrong vtable pointer. → Task 1.
3. **A trait field read yields the field's address, not a load of its contents.** A plain load reads 8 bytes from a 4-byte field and returns the cell bytes as if they were a pointer. → Task 2.
4. **Two live trait values in one function must not alias.** Two trait-returning calls in the same function, both still in use, must hold different vtables. → Task 4.
5. **An `if`-expression with branches of different struct types, in a trait-typed position,** must unify to the trait type rather than degrade to `unit`. → Task 6.
6. **A trait-returning call whose value is thrown away** must still happen — the callee's side effects must not be skipped — and must not break the module. → Task 4.

---

## File Structure

| File | Change |
|---|---|
| `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt` | Add `irReturn`. `ir` unchanged. |
| `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` | Stop rejecting trait returns; add the struct→trait coercion at return/branch positions; allow `TRAIT` struct fields; reject a trait method returning its own trait. |
| `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` | Pack a cell into an `i32`; unpack an `i32` into a cell; trait branch in `emitMemberAccess`; trait branch in `emitAssign`'s `MemberAccess` case. |
| `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` | Entry-block cells for trait-returning call sites; pass the current function's return type to the emitter. |
| `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` | Use `irReturn` for `define`/`declare` return types only. |
| `src/main/kotlin/pl/qus/wolin/ir/LambdaEmitter.kt` | Use `irReturn` for the literal's return type only. |
| `src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt` | Checker-level tests. |
| `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt` | IR-level tests. |
| `src/test/kotlin/pl/qus/wolin/it/TraitTest.kt` | 6502 integration tests. |

---

### Task 1: `TypeMapper.irReturn` and the return-type mapping

The whole item rests on one distinction: a trait *value* is a cell address, a trait *return* is a packed `i32`. This task introduces the mapping and puts it in the right places.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt:116,134,321,332,427,459` (return types)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/LambdaEmitter.kt:57` (literal return type)
- Test: `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`

**Interfaces:**
- Consumes: nothing from earlier tasks.
- Produces: `TypeMapper.irReturn(t: WolinType): IrType` — `TRAIT -> IrType.I32`, every other kind identical to `TypeMapper.ir(t)`. Later tasks call this at every *return-type* site and must not call it at any parameter or value site.

- [ ] **Step 1: Write the failing test**

Add to `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`:

```kotlin
    @Test fun `a trait value is a pointer but a trait return is an i32`() {
        assertEquals(IrType.Ptr, TypeMapper.ir(WolinType(TypeKind.TRAIT, traitName = "Shape")))
        assertEquals(IrType.I32, TypeMapper.irReturn(WolinType(TypeKind.TRAIT, traitName = "Shape")))
    }

    @Test fun `other types map the same in both`() {
        for (t in listOf(Types.ubyte, Types.uword, Types.string, Types.unit)) {
            assertEquals(TypeMapper.ir(t), TypeMapper.irReturn(t))
        }
    }
```

The file needs `import pl.qus.wolin.ir.IrType` (same package, no import needed), `import pl.qus.wolin.sema.TypeKind`, `import pl.qus.wolin.sema.Types`, `import pl.qus.wolin.sema.WolinType`, and `import kotlin.test.assertEquals`.

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: FAIL — `Unresolved reference: irReturn`.

- [ ] **Step 3: Implement `irReturn` in `TypeMapper.kt`**

Add next to the existing `ir`:

```kotlin
    /**
     * The IR type of a value *returned* by a function.
     *
     * A trait value is the address of a 4-byte cell, so a trait return
     * cannot be that address: the callee's frame dies with the call. The
     * return therefore carries the cell's contents — the data pointer and
     * the vtable pointer, 16 bits each — packed into an `i32`. The call
     * site unpacks it into a fresh cell and yields that cell's address.
     *
     * Every other type maps as [ir] does.
     */
    fun irReturn(t: WolinType): IrType =
        if (t.kind == TypeKind.TRAIT) IrType.I32 else ir(t)
```

- [ ] **Step 4: Use `irReturn` at the return-type sites**

In `ModuleEmitter.kt`, replace `TypeMapper.ir(fn.retType ?: Types.unit)` with
`TypeMapper.irReturn(fn.retType ?: Types.unit)` at lines **116, 134, 321, 332, 427, 459** only.

**Do not touch** the parameter sites: `ModuleEmitter.kt:90` and `:130`
(`fn.params.map { IrValue("%${it.name}", TypeMapper.ir(it.type)) }`),
`:323` and `:334` (`TypeMapper.ir(p.type)`), and `LambdaEmitter.kt:54`.

A trait-typed parameter must keep passing a cell **address**. Changing it
would silently break every `fun f(s: Shape)`.

In `LambdaEmitter.kt:57`, replace `TypeMapper.ir(retType)` with
`TypeMapper.irReturn(retType)`.

- [ ] **Step 5: Run the tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest' --tests 'pl.qus.wolin.sema.TraitTest'`
Expected: PASS. Nothing uses a trait return type yet, so no existing test changes behaviour.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt src/main/kotlin/pl/qus/wolin/ir/LambdaEmitter.kt src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt
git commit -m "feat(ir): add a return-type mapping for trait returns"
```

---

### Task 2: A trait-typed struct field

A trait field is a 4-byte cell inside the struct's packed layout. The layout code already sizes it (`typeSize(TRAIT) = 4`); what is missing is the checker rule and two emitter branches.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt:339` (`isStructFieldType`), `:360` (`checkFieldInitialiser`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt:785-798` (`emitMemberAccess`), `:585-599` (`emitAssign`, `MemberAccess` case)
- Test: `src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`

**Interfaces:**
- Consumes: `TypeMapper.irReturn` from Task 1 (not yet needed here, but the parameter sites it must not change are the same ones this task touches).
- Produces: `TypeChecker.isStructFieldType` admits `TypeKind.TRAIT`. `ExprEmitter.emitMemberAccess` returns a trait field's **address** (an `IrType.Ptr` value naming the field), and `ExprEmitter.emitAssign`'s `MemberAccess` case writes a trait field through `storeTraitRef`.

- [ ] **Step 1: Write the failing sema tests**

Add to `src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt`:

```kotlin
    @Test fun `a struct may have a trait field`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape }\n" +
                "fun main() {}"
        )
    }

    @Test fun `a trait field may not have an initialiser`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape = r }\n" +
                "var r: R\n" +
                "fun main() {}",
            "cannot have an initialiser",
        )
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.TraitTest'`
Expected: FAIL — "Struct field shape is not a scalar, struct or array type: Shape".

- [ ] **Step 3: Allow `TRAIT` as a struct field type**

In `TypeChecker.kt`, `isStructFieldType` (line 339) — add `TypeKind.TRAIT` to the scalar branch:

```kotlin
    private fun isStructFieldType(type: WolinType): Boolean = when (type.kind) {
        TypeKind.UBYTE, TypeKind.BYTE, TypeKind.UWORD, TypeKind.WORD,
        TypeKind.BOOL, TypeKind.FLOAT, TypeKind.STRING, TypeKind.STRUCT, TypeKind.TRAIT -> true
        ...
```

`typeSize` already returns 4 for `TRAIT` (line 2177), so the layout is correct
without a change.

- [ ] **Step 4: Reject a trait field initialiser**

In `TypeChecker.kt`, `checkFieldInitialiser` (line 360) — the `TypeKind.STRUCT`
case rejects a struct-typed field's initialiser. Add a `TypeKind.TRAIT` case
with the same message shape:

```kotlin
            TypeKind.TRAIT -> throw SemaException(
                "Struct field ${field.name} of trait type cannot have an initialiser",
                field.line,
            )
```

- [ ] **Step 5: Run the sema tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.TraitTest'`
Expected: PASS.

- [ ] **Step 6: Write the failing IR tests**

Add to `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`:

```kotlin
    @Test fun `a trait field read yields the field address`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape }\n" +
                "var b: Box\n" +
                "fun main() { var s: Shape = b.shape; while (true) {} }"
        )
        // The read is the field's address, not a load of the cell's bytes.
        assertTrue(out.contains("getelementptr i8, ptr @t.b, i16 0"), out)
    }

    @Test fun `a trait field assignment writes two pointers`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "struct Box { var shape: Shape }\n" +
                "var b: Box\n" +
                "var r: R\n" +
                "fun main() { b.shape = r; while (true) {} }"
        )
        assertTrue(out.contains("store ptr @t.r, ptr"), out)
        assertTrue(out.contains("store ptr @\"vt.t.R.Shape\", ptr"), out)
    }
```

- [ ] **Step 7: Run the IR tests to verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: FAIL — the read emits a `load` of the cell bytes instead of the
field address.

- [ ] **Step 8: Make a trait field read yield the field's address**

In `ExprEmitter.kt`, `emitMemberAccess` (line 785) — add a trait branch next
to the existing `ARRAY` and `STRUCT` branches. A trait field's value is the
address of its cell, exactly as a trait *array element* is
(`emitArrayAccess` returns `traitElementPtr(a)`, line 918-919):

```kotlin
        if (field.type.kind == TypeKind.TRAIT) {
            return memberAddress(e)
        }
```

- [ ] **Step 9: Make a trait field assignment write the cell**

In `ExprEmitter.kt`, `emitAssign`'s `MemberAccess` case (line 585) — a trait
field must be written the way a trait local and a trait array element are:
through `storeTraitRef`, which writes the data pointer and the vtable
pointer into the cell.

```kotlin
            is MemberAccess -> {
                val field = memberField(target)
                if (a.type.kind == TypeKind.TRAIT) {
                    check(a.op == "=") { "compound assignment is not defined for a trait value" }
                    storeTraitRef(memberAddress(target), a.type, a.value)
                    return memberAddress(target)
                }
                ...
```

- [ ] **Step 10: Run the IR tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: PASS.

- [ ] **Step 11: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt
git commit -m "feat(lang): allow a trait-typed struct field"
```

---

### Task 3: Returning a trait value

The return path: the checker stops rejecting a trait return type, and the
emitter packs the cell into an `i32` on the way out and unpacks it into a
fresh cell on the way in.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt:591` (`checkMethodSignature`), `:979` (`checkFunction`), `:1031` (`checkMethod`), `:1227-1242` (`ReturnStmt`), `:1409-1428` (`checkBranch`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (pack/unpack helpers), `emitCall`
- Test: `src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`

**Interfaces:**
- Consumes: `TypeMapper.irReturn` (Task 1).
- Produces:
  - `ExprEmitter.packTraitCell(cell: IrValue): IrValue` — packs the cell's two pointers into an `i32`.
  - `ExprEmitter.unpackTraitCell(value: IrValue, cell: IrValue): Unit` — writes the `i32`'s two pointers into `cell`.
  - The checker accepts a struct that implements the trait in a trait-typed return position.

- [ ] **Step 1: Write the failing sema tests**

Add to `src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt`:

```kotlin
    @Test fun `a function may return a trait value`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun pick(): Shape { return r }\n" +
                "fun main() {}"
        )
    }

    @Test fun `a function may not return a struct that does not implement the trait`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "struct Other { var x: ubyte }\n" +
                "var o: Other\n" +
                "fun pick(): Shape { return o }\n" +
                "fun main() {}",
            "does not implement trait Shape",
        )
    }

    @Test fun `a trait method may not return its own trait`() {
        assertRejected(
            "trait Shape { fun area(): uword\n fun self(): Shape }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 }\n fun self(): Shape { return this } }\n" +
                "fun main() {}",
            "cannot return its own trait",
        )
    }

    @Test fun `a function called through a uword may not return a trait`() {
        assertRejected(
            "trait Shape { fun area(): uword }\n" +
                "fun main() { var addr: uword = 0; var s: Shape = addr(); while (true) {} }",
            "cannot return a trait value",
        )
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.TraitTest'`
Expected: FAIL — "A trait value cannot be returned".

- [ ] **Step 3: Stop rejecting a trait return type**

In `TypeChecker.kt`, remove the three rejections:
- line **591** in `checkMethodSignature`
- line **979** in `checkFunction`
- line **1031** in `checkMethod`

Each is the block:

```kotlin
            if (ret.kind == TypeKind.TRAIT) {
                throw SemaException("A trait value cannot be returned")
            }
```

- [ ] **Step 4: Reject a trait method returning its own trait**

In `TypeChecker.kt`, `checkTraitDecl` (line 556) — a trait method's return
type may be a trait, but not the trait being declared.

The check must come **after** `checkMethodSignature`, which calls
`resolveType` on the return type. `resolveType` is what turns the written
name into `TypeKind.TRAIT` with a `traitName`, so before it runs the
comparison would be against an unresolved type.

```kotlin
    private fun checkTraitDecl(decl: TraitDecl) {
        if (decl.name in BUILTIN_TYPE_NAMES || decl.name == "CPU") {
            throw SemaException("Trait name ${decl.name} is reserved", decl.line)
        }
        val seen = mutableSetOf<String>()
        for (method in decl.methods) {
            if (!seen.add(method.name)) {
                throw SemaException("Duplicate method ${method.name} in trait ${decl.name}", decl.line)
            }
            checkMethodSignature(method, null)
            // The return type is resolved by now: `resolveType` inside
            // `checkMethodSignature` gave it its trait name.
            val ret = method.retType
            if (ret?.kind == TypeKind.TRAIT && ret.traitName == decl.name) {
                throw SemaException(
                    "Trait ${decl.name} method ${method.name} cannot return its own trait",
                    decl.line,
                )
            }
        }
    }
```

`checkTraitDecl` runs before the impls are processed
(`TypeChecker.kt:479` runs it; the impls are handled from `:502`), so a
trait that declares such a method is rejected before any implementor is
checked.

- [ ] **Step 5: Add the struct→trait coercion at the return position**

In `TypeChecker.kt`, the `ReturnStmt` branch of `checkStmt` (line 1227) — a
struct that implements the trait is assignable to a trait-typed position.
`checkExpr` rejects a struct-typed expression outright unless
`allowStruct` is set (`TypeChecker.kt:1497`), so the return path needs
`allowStruct = true` plus an explicit coercion check.

Replace:

```kotlin
                    val valueType = checkExpr(value, expected)
                    if (expected == null) {
                        throw SemaException("Unit function $currentFunctionName has no return type")
                    }
                    if (!sameType(valueType, expected)) {
                        throw SemaException("Attempt reassign $expected $valueType")
                    }
```

with:

```kotlin
                    val valueType = checkExpr(value, expected, allowStruct = true)
                    if (expected == null) {
                        throw SemaException("Unit function $currentFunctionName has no return type")
                    }
                    if (expected.kind == TypeKind.TRAIT && valueType.kind == TypeKind.STRUCT) {
                        checkTraitAssignable(valueType, expected)
                    } else if (!sameType(valueType, expected)) {
                        throw SemaException("Attempt reassign $expected $valueType")
                    }
```

`checkTraitAssignable` is a **new helper** — the *implements* rule
extracted from `checkTraitValue`, which checks the expression itself and
would therefore check it twice. Add it to `TypeChecker.kt` in this step:

```kotlin
    /**
     * Whether a value of type [valueType] may be stored in a trait-typed
     * position of type [target]: another value of the same trait, or a
     * struct that implements the trait.
     */
    private fun checkTraitAssignable(valueType: WolinType, target: WolinType) {
        val traitName = target.traitName
            ?: throw SemaException("Trait type has no name")
        when (valueType.kind) {
            TypeKind.TRAIT -> {
                if (valueType.traitName != traitName) {
                    throw SemaException("Attempt reassign $target $valueType")
                }
            }
            TypeKind.STRUCT -> {
                val owner = structDeclOf(valueType)
                    ?: throw SemaException("Unknown struct $valueType")
                if (!implementsTrait(owner, traitName)) {
                    throw SemaException("Struct ${owner.name} does not implement trait $traitName")
                }
            }
            else -> throw SemaException("Attempt reassign $target $valueType")
        }
    }
```

The helper rejects a struct that does not implement the trait with the
message "Struct X does not implement trait Y" — the message the test in
Step 1 expects.

**Careful:** `checkExpr` with `allowStruct = true` returns the struct's
type. The `allowStruct` flag only suppresses the "not first class" error; it
does not change the type.

- [ ] **Step 6: Run the sema tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.TraitTest'`
Expected: PASS for the first two tests. The own-trait test may still fail
until the return type's `traitName` is resolved — see Step 4's note.

- [ ] **Step 7: Write the failing IR test**

Add to `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`:

```kotlin
    @Test fun `a trait return is a packed i32`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun pick(): Shape { return r }\n" +
                "fun main() { while (true) {} }"
        )
        assertTrue(out.contains("define i32 @\"t.pick\"()"), out)
        assertTrue(out.contains("ret i32"), out)
    }
```

- [ ] **Step 8: Run the IR test to verify it fails**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: FAIL — the function is declared `define ptr @"t.pick"()`.

- [ ] **Step 9: Implement the pack and unpack helpers**

In `ExprEmitter.kt`, next to `storeTraitRef` (which writes a cell), add the
mirror image — packing a cell into an `i32`, and unpacking one:

```kotlin
    /**
     * Packs a trait cell's two pointers into an `i32`: the data pointer in
     * the low 16 bits, the vtable pointer in the high 16.
     *
     * A trait return cannot be the cell's address — the callee's frame dies
     * with the call — so the return carries the cell's contents.
     */
    internal fun packTraitCell(cell: IrValue): IrValue {
        val data = b.instr(IrType.Ptr, "load ptr, ptr ${cell.name}")
        val vtSlot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
        val vt = b.instr(IrType.Ptr, "load ptr, ptr ${vtSlot.name}")
        val d16 = b.instr(IrType.I16, "ptrtoint ptr ${data.name} to i16")
        val v16 = b.instr(IrType.I16, "ptrtoint ptr ${vt.name} to i16")
        val lo = b.instr(IrType.I32, "zext i16 ${d16.name} to i32")
        val hi = b.instr(IrType.I32, "zext i16 ${v16.name} to i32")
        val sh = b.instr(IrType.I32, "shl i32 ${hi.name}, 16")
        return b.instr(IrType.I32, "or i32 ${lo.name}, ${sh.name}")
    }

    /**
     * Unpacks a packed trait cell into [cell]: the data pointer and the
     * vtable pointer, 16 bits each.
     */
    internal fun unpackTraitCell(value: IrValue, cell: IrValue) {
        val d16 = b.instr(IrType.I16, "trunc i32 ${value.name} to i16")
        val hi = b.instr(IrType.I32, "lshr i32 ${value.name}, 16")
        val v16 = b.instr(IrType.I16, "trunc i32 ${hi.name} to i16")
        val data = b.instr(IrType.Ptr, "inttoptr i16 ${d16.name} to ptr")
        val vt = b.instr(IrType.Ptr, "inttoptr i16 ${v16.name} to ptr")
        b.instr(IrType.Void, "store ptr ${data.name}, ptr ${cell.name}")
        val slot = b.instr(IrType.Ptr, "getelementptr i8, ptr ${cell.name}, i16 2")
        b.instr(IrType.Void, "store ptr ${vt.name}, ptr ${slot.name}")
    }
```

- [ ] **Step 10: Pack at the return site**

The return statement is emitted in `StmtEmitter.kt:209`
(`is ReturnStmt -> b.ret(s.value?.let { expr.emit(it) })`).

**There are two cases, and they are not the same.**

*Case 1 — the returned value is already a trait value.* `expr.emit(it)`
yields the cell's address (`TypeMapper.ir(TRAIT) = Ptr`), and the return
packs that cell's two pointers.

*Case 2 — the returned value is a struct that implements the trait.*
`emitVarRef` **throws** for a struct-typed value (`ExprEmitter.kt:333-335`:
"A struct value is not first class"), so `expr.emit(it)` cannot be used. A
struct is not a value; it has an *address*. The return needs that address
plus the vtable of `(struct, trait)`.

The existing `storeTraitRef` already knows how to write exactly those two
pointers into a cell (`ExprEmitter.kt:722`): for a struct value it stores
the struct's address and the static vtable of `(struct, trait)`.

So the return site for a struct must: take the struct's **address**, build
the two pointers, and pack them — without going through a cell.

Add a helper to `ExprEmitter`:

```kotlin
    /**
     * The address of a struct-typed expression.
     *
     * A struct is not a value, but a trait return needs its address: the
     * returned cell holds the struct's address and its vtable.
     */
    internal fun structAddress(e: Expr): IrValue = structBase(e)
```

`structBase` (`ExprEmitter.kt:664`) already handles every struct storage: a
global, a local, a fixed address, an array element, a member access, and
`this`.

Then the pack for a struct:

```kotlin
    /**
     * Packs a struct's address and the vtable of `(struct, trait)` into an
     * `i32`, for a trait return of a struct value.
     */
    internal fun packStructAsTrait(e: Expr, traitName: String): IrValue {
        val structName = e.type.structName
            ?: error("A struct value has no name")
        val address = structAddress(e)
        val symbol = vtableFor(structName, traitName)
        val d16 = b.instr(IrType.I16, "ptrtoint ptr ${address.name} to i16")
        val v16 = b.instr(IrType.I16, "ptrtoint ptr @$symbol to i16")
        val lo = b.instr(IrType.I32, "zext i16 ${d16.name} to i32")
        val hi = b.instr(IrType.I32, "zext i16 ${v16.name} to i32")
        val sh = b.instr(IrType.I32, "shl i32 ${hi.name}, 16")
        return b.instr(IrType.I32, "or i32 ${lo.name}, ${sh.name}")
    }
```

`vtableFor` (`ExprEmitter.kt:710`) resolves the static vtable of
`(struct, trait)`.

The return site in `StmtEmitter.kt` becomes:

```kotlin
            is ReturnStmt -> {
                val value = s.value
                val ret = when {
                    value == null -> null
                    // A struct returned as a trait: its address plus the
                    // vtable of (struct, trait).
                    value.type.kind == TypeKind.STRUCT && currentReturnTrait != null ->
                        expr.packStructAsTrait(value, currentReturnTrait!!)
                    // A trait value returned: pack the cell's two pointers.
                    value.type.kind == TypeKind.TRAIT -> expr.packTraitCell(expr.emit(value))
                    else -> expr.emit(value)
                }
                b.ret(ret)
                terminated = true
            }
```

`StmtEmitter` has **no** `currentReturnType` field — it does not keep the
function's return type. Add one, set in `startFunction` from `fn.retType`:

```kotlin
    /** The trait this function returns, when it returns one. */
    private var currentReturnTrait: String? = null
```

and in `startFunction`, next to the other resets:

```kotlin
        currentReturnTrait = (fn.retType?.takeIf { it.kind == TypeKind.TRAIT })?.traitName
```

Clear it in the same place the other per-function state is reset.

`this` is also a struct, and `emitThis` throws as well ("this is not a
value"). A trait method returning `this` — `fun held(): Shape { return this }`
— takes the same path: `structAddress` handles `ThisRef`
(`ExprEmitter.kt:676`).

A **function literal** returns its last expression rather than a `return`
statement. `StmtEmitter.emitValue` (line 526) yields `expr.emit(last.expr)`.
For a trait-returning literal the same pack applies. The literal's return
type comes from the expected type at its site (`FunctionLiteralInfer`), so a
literal only has a trait return type when the expected type says so.

- [ ] **Step 11: Unpack at the call site**

In `ExprEmitter.kt`, `emitCall` — a call whose result type is a trait yields
the *address of a cell*, not the packed `i32`. The cell must already exist;
Task 4 provides it. For this task, allocate it with an `alloca` so the
shape is complete, and Task 4 moves the allocation to the entry block.

`emitCall` has **three** separate `b.call` sites (a named function at
`:1009`, a method at `:1003`, a function pointer at `:1019`/`:1022`/
`:1031`), each with its own target and arguments. Rather than duplicating
the trait branch three times, add one helper and route all three through
it:

```kotlin
    /**
     * Emits a call and returns its result.
     *
     * A call whose result is a trait value returns a *packed* cell; the
     * caller unpacks it into a cell and yields that cell's address, so the
     * result behaves like any other trait value.
     */
    private fun callWithResult(e: Call, target: String, args: List<IrValue>): IrValue {
        if (e.type.kind == TypeKind.TRAIT) {
            val cell = b.alloca(IrType.Array(IrType.I8, 4))
            val packed = b.call(IrType.I32, target, args)
            unpackTraitCell(packed, cell)
            return cell
        }
        return b.call(TypeMapper.irReturn(e.type), target, args)
    }
```

Then replace each of the three `b.call` sites with `callWithResult(e, ...)`:

- the method call: `callWithResult(e, methodSymbol(e.methodPrefix, method), args)`
- the named function: `callWithResult(e, "${symbol.prefix}.${symbol.decl.name}", args)`
- the function pointer: `callWithResult(e, pointer.name, args)`

The trait-call branch (`e.traitSlot >= 0`) is handled separately in Task 5.

**A `uword` holding a function address is not a trait-returning call.** The
The checker gives such a call its type from the *expected* type at the call
site (`TypeChecker.kt:2012`: `expr.type = expected ?: Types.ubyte`), because
the signature is not known. If the expected type happens to be a trait, the
call would be unpacked as if it returned a packed cell — but the callee
returns whatever its real signature says, which the compiler cannot know.

So a call through a `uword` **cannot** have a trait result. Reject it in the
checker, where the signature is already known to be unknown:

```kotlin
            is Symbol.DataSymbol -> {
                ...
                if (symbol.type.kind != TypeKind.FUNCTION) {
                    // The signature is unknown, so the result type is a
                    // guess: a packed trait cell cannot be assumed.
                    if (expected?.kind == TypeKind.TRAIT) {
                        throw SemaException(
                            "A function called through a uword cannot return a trait value",
                        )
                    }
                    ...
```

A **function-pointer-typed** variable (`Symbol.DataSymbol` whose type is
`FUNCTION`) *does* know its signature, so a trait return through it is
fine — the function type carries the return type.

`Ast.Expr` has no `line` property, so the error message must not name a
line number; use the callee's text or no detail at all.

**Task 4 replaces the `alloca` with an entry-block cell.** Do not
optimise this away now; the integration test in Task 4 is what proves the
entry-block rule.

- [ ] **Step 12: Run the IR tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: PASS.

- [ ] **Step 13: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt
git commit -m "feat(lang): return a trait value as a packed cell"
```

---

### Task 4: The call-site cell lives in the entry block

The cell a trait-returning call unpacks into is allocated in the function's
**entry** block, alongside the local slots, rather than at the call site.

This is the compiler's convention rather than a backend requirement: I
measured the llvm-mos backend, and LLVM promotes a mid-block `alloca` out of
a loop, so the 6502 stack does not grow per iteration. Following the
convention keeps the emitter's model simple — one place decides where
storage lives — and costs nothing.

This task also settles the **discarded-call** question: a cell is reserved
for every trait-returning call site, including the ones whose value is
thrown away. The backend removes a never-read cell, so the cost is zero,
while the cost of *missing* a cell that is needed is a lost value.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (`startFunction`, `localSlots`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (`emitCall`)
- Test: `src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`

**Interfaces:**
- Consumes: `ExprEmitter.unpackTraitCell(value, cell)` from Task 3.
- Produces: `StmtEmitter` allocates one 4-byte entry-block cell per
  trait-returning call site, and hands the cell to `ExprEmitter.emitCall`.

- [ ] **Step 1: Write the failing integration test**

Add to `src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`:

```kotlin
    @Test fun `a trait-returning call in a loop keeps working`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            var r: R
            fun pick(): Shape { return r }
            fun main() {
                r.w = 7
                var total: uword = 0
                var i: uword = 0
                while (i < 500) {
                    var s: Shape = pick()
                    total = total + s.area()
                    i = i + 1
                }
                var out: ubyte^0x400 = 0
                out = total.toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals((7 * 500) % 256, bytes[0].toInt() and 0xFF)
    }
```

**What this test proves, and what it does not.** I measured the llvm-mos
backend directly on this question: a mid-block `alloca` is **promoted out of
the loop by LLVM**, so the 6502 stack does *not* grow per iteration — even
when every iteration's cell address is stored to a global array so that no
cell can be merged away. A program with 50 000 iterations and a canary byte
beside it survived under VICE.

So this test does **not** fail because of a stack leak. It fails because
Task 3 has not yet wired the call site to a pre-allocated cell, so the
emitter's `b.alloca` sits at the call site rather than in the entry block.
Its value is that it exercises the cell across many iterations and proves
the result stays correct — a cell that is reused wrongly, or aliased, would
show up here.

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'pl.qus.wolin.it.TraitTest'`
Expected: FAIL — the call site's cell is allocated at the call site, so the
emitter's `alloca` is not in the entry block.

- [ ] **Step 3: Write the failing IR test**

Add to `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`:

```kotlin
    @Test fun `a trait-returning call allocates its cell in the entry block`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "var r: R\n" +
                "fun pick(): Shape { return r }\n" +
                "fun main() { var s: Shape = pick(); while (true) {} }"
        )
        // The cell is allocated in the entry block, before the body's first
        // branch -- not at the call site.
        val entry = out.substringBefore("br ")
        assertTrue(entry.contains("alloca [4 x i8]"), out)
    }
```

- [ ] **Step 4: Run the IR test to verify it fails**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: FAIL — the `alloca` sits where the call is, in the loop body.

- [ ] **Step 5: Allocate the cell in the entry block**

In `StmtEmitter.kt`, the local slots are allocated in `startFunction` before
the body is emitted (`localSlots`, line 79; filled at lines 132-143). The
trait-return cells follow the same pattern.

Add a map from a trait-returning call site to its cell:

```kotlin
    /** The entry-block cell each trait-returning call site unpacks into. */
    private val traitCells = IdentityHashMap<Expr, IrValue>()
```

`Expr` is the AST node of the call, so the identity map keys on the call
expression itself.

In `startFunction`, after the local slots are filled, walk the function body
for calls whose type is a trait and allocate a cell for each:

```kotlin
        traitCells.clear()
        collectTraitReturnCalls(fn.body).forEach { call ->
            traitCells[call] = b.alloca(IrType.Array(IrType.I8, 4))
        }
```

`collectTraitReturnCalls` walks the body the way `collectLocalDecls` does
(`StmtEmitter.kt:597`), visiting every expression position. The traversal
must reach calls nested in: statement expressions, `if`/`when` conditions and
branch bodies, `return` values, binary operands, assignment values, array
indices, and `if`/`when` expression branches.

The reusable traversal already exists for locals — `collectLocalDecls` and
`collectLocalDeclsInExpr` (`StmtEmitter.kt:597,629`) — and visits exactly
those positions. Reuse its shape for the call walk.

**Allocate a cell for every trait-returning call site — including the ones
whose value is discarded.** This is the **discarded-call rule**, and it is
deliberately the blunt version.

I measured what a discarded cell costs on the llvm-mos backend: a cell that
is written but never read is **removed entirely by LLVM**. The final 6502
code has the same instruction count as a version that never allocated a
cell, and the `alloca` does not appear in the assembly at all — even when
the cell sits in the entry block and the write is inside a loop.

So the cost of over-allocating is **zero at runtime**. The cost of
under-allocating is a **wrong answer**: a call whose value *is* used but
which was judged "discarded" would lose its result, and the program would
misbehave in a way that depends on where the call sits.

That asymmetry decides it. The failure mode of the blunt rule is a wasted
map entry that the backend cleans up; the failure mode of the clever rule
is a lost value. **When a rule's two failure modes cost wildly different
amounts, take the one whose worst case is cheap.**

This also avoids a genuine edge case. "Is this call's value used?" is not
simply "is this call an `ExprStmt`?" — the last expression of a **function
literal** is an `ExprStmt` whose value *is* used, because the literal's
value is its last expression (`StmtEmitter.kt:154-158`). A used/discarded
analysis has to know about that; the blunt rule does not.

**Allocation order.** The cells are allocated in the entry block, after the
local slots, in source order. That is the convention.

- [ ] **Step 6: Use the pre-allocated cell at the call site**

In `ExprEmitter.kt`, `emitCall` — replace the `b.alloca` from Task 3 with
the call's pre-allocated cell:

```kotlin
        if (e.type.kind == TypeKind.TRAIT) {
            val cell = stmt.traitCellFor(e)
                ?: error("No trait cell for a trait-returning call")
            val packed = b.call(IrType.I32, target, args)
            unpackTraitCell(packed, cell)
            return cell
        }
```

`StmtEmitter` exposes the map:

```kotlin
    /** The entry-block cell for a trait-returning call site. */
    fun traitCellFor(call: Expr): IrValue? = traitCells[call]
```

Every trait-returning call site has a cell — including the discarded ones
(the discarded-call rule in Step 5), so `traitCellFor` never returns null
here. The error is a safety net for a call site the walk missed.

- [ ] **Step 7: Run the IR test to verify it passes**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: PASS.

- [ ] **Step 8: Run the integration test to verify it passes**

Run: `./gradlew test --tests 'pl.qus.wolin.it.TraitTest'`
Expected: PASS.

- [ ] **Step 9: Write the aliasing test**

Two trait-returning calls in one function, both live at once, must hold
different cells. Add to `src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`:

```kotlin
    @Test fun `two live trait values do not alias`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            struct Q { var v: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            impl Q : Shape { fun area(): uword { return this.v.toUword() } }
            var r: R
            var q: Q
            fun pickR(): Shape { return r }
            fun pickQ(): Shape { return q }
            fun main() {
                r.w = 3
                q.v = 5
                var a: Shape = pickR()
                var b: Shape = pickQ()
                var out: ubyte^0x400 = 0
                out = (a.area() * 10 + b.area()).toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(35, bytes[0].toInt() and 0xFF)
    }
```

- [ ] **Step 10: Run the aliasing test to verify it passes**

Run: `./gradlew test --tests 'pl.qus.wolin.it.TraitTest'`
Expected: PASS.

- [ ] **Step 11: Write the discarded-call test**

A trait-returning call whose value is thrown away must still happen — the
callee's side effects must not be skipped. Add to
`src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`:

```kotlin
    @Test fun `a discarded trait-returning call still runs`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            var r: R
            var sideEffect: ubyte = 0
            fun pick(): Shape {
                sideEffect = sideEffect + 1
                return r
            }
            fun main() {
                r.w = 4
                pick()
                var out: ubyte^0x400 = 0
                out = sideEffect
                while (true) {}
            }
            """
        )
        assertEquals(1, bytes[0].toInt() and 0xFF)
    }
```

- [ ] **Step 12: Run the discarded-call test to verify it passes**

Run: `./gradlew test --tests 'pl.qus.wolin.it.TraitTest'`
Expected: PASS.

- [ ] **Step 13: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt src/test/kotlin/pl/qus/wolin/it/TraitTest.kt src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt
git commit -m "fix(ir): allocate a trait-return cell in the entry block"
```

---

### Task 5: A trait method that returns a trait

A trait impl method may return a trait value. Its call goes through the
vtable, and the vtable entry's type must match what the callee returns.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt:980-996` (the trait-call branch of `emitCall`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt:174-189` (`emitVtables`)
- Test: `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`

**Interfaces:**
- Consumes: `TypeMapper.irReturn` (Task 1), `ExprEmitter.packTraitCell` / `unpackTraitCell` (Task 3).
- Produces: a trait call whose method returns a trait unpacks into a cell like any other trait-returning call.

- [ ] **Step 1: Write the failing IR test**

Add to `src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt`:

```kotlin
    @Test fun `a trait method that returns a trait is called as an i32`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "trait Holder { fun held(): Shape }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "impl R : Holder { fun held(): Shape { return this } }\n" +
                "var r: R\n" +
                "fun main() { var h: Holder = r; var s: Shape = h.held(); while (true) {} }"
        )
        assertTrue(out.contains("define i32 @\"t.R.held\""), out)
        assertTrue(out.contains("call i32 %"), out)
    }
```

- [ ] **Step 2: Run the IR test to verify it fails**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: FAIL — the trait call declares its result as `ptr`, not `i32`.

- [ ] **Step 3: Make the trait call use the return type mapping**

In `ExprEmitter.kt`, the trait-call branch of `emitCall` (line 980) — the
checker has already put the *method's* return type on the call expression
(`TypeChecker.kt:1946-1947` sets `expr.traitSlot` and `expr.type`), so
`e.type` is what the callee returns. A trait-returning method's call yields
an `i32`, and the call site unpacks it into a cell like any other
trait-returning call:

```kotlin
        if (e.traitSlot >= 0) {
            val member = e.callee as? MemberAccess
                ?: throw error("Trait call without a receiver")
            val cell = traitCell(member.receiver)
            val data = b.instr(IrType.Ptr, "load ptr, ptr ${cell.name}")
            val vtSlot = b.instr(
                IrType.Ptr,
                "getelementptr i8, ptr ${cell.name}, i16 2",
            )
            val vtable = b.instr(IrType.Ptr, "load ptr, ptr ${vtSlot.name}")
            val entry = b.instr(
                IrType.Ptr,
                "getelementptr i8, ptr ${vtable.name}, i16 ${e.traitSlot * 2}",
            )
            val fn = b.instr(IrType.Ptr, "load ptr, ptr ${entry.name}")
            val args = listOf(data) + e.args.map { emit(it) }
            // A trait-returning method hands back a packed cell.
            if (e.type.kind == TypeKind.TRAIT) {
                val out = stmt.traitCellFor(e) ?: error("No trait cell for a trait-returning call")
                val packed = b.call(IrType.I32, fn.name, args)
                unpackTraitCell(packed, out)
                return out
            }
            return b.call(TypeMapper.irReturn(e.type), fn.name, args)
        }
```

Note the cell names: the receiver's cell is `cell`, the result's cell is
`out`. They are different things — the receiver is the `this` the method
runs against; the result is what the method hands back.

The `TraitDecl`'s method list is **not** available in `ExprEmitter` — the
emitter never sees the trait declarations. `e.type` is the only source of
the method's return type, and the checker has already put it there.

- [ ] **Step 4: Run the IR test to verify it passes**

Run: `./gradlew test --tests 'pl.qus.wolin.ir.TraitIrTest'`
Expected: PASS.

- [ ] **Step 5: Write the failing integration test**

Add to `src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`:

```kotlin
    @Test fun `a trait method can return a trait value`() {
        val bytes = runProgram(
            """
            trait Shape { fun area(): uword }
            trait Holder { fun held(): Shape }
            struct R { var w: ubyte }
            impl R : Shape { fun area(): uword { return this.w.toUword() } }
            impl R : Holder { fun held(): Shape { return this } }
            var r: R
            fun main() {
                r.w = 9
                var h: Holder = r
                var s: Shape = h.held()
                var out: ubyte^0x400 = 0
                out = s.area().toUbyte()
                while (true) {}
            }
            """
        )
        assertEquals(9, bytes[0].toInt() and 0xFF)
    }
```

- [ ] **Step 6: Run the integration test to verify it passes**

Run: `./gradlew test --tests 'pl.qus.wolin.it.TraitTest'`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt src/test/kotlin/pl/qus/wolin/ir/TraitIrTest.kt src/test/kotlin/pl/qus/wolin/it/TraitTest.kt
git commit -m "feat(lang): a trait method may return a trait value"
```

---

### Task 6: Trait-typed expression positions

An `if`-expression or a `when`-expression whose branches are structs, in a
trait-typed position, must unify to the trait type.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt:1409-1428` (`checkBranch`), `:2079-2085` (`checkIfExpr`), `:1344-1357` (`checkWhenExpr`)
- Test: `src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt`

**Interfaces:**
- Consumes: `TypeChecker.checkTraitValue` (existing), the return coercion from Task 3.
- Produces: `checkBranch` coerces a struct branch to the expected trait type.

- [ ] **Step 1: Write the failing sema test**

Add to `src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt`:

```kotlin
    @Test fun `an if-expression of structs unifies to the trait type`() {
        typeChecker(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "struct Q { var v: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return 1 } }\n" +
                "impl Q : Shape { fun area(): uword { return 2 } }\n" +
                "var r: R\n" +
                "var q: Q\n" +
                "fun pick(c: bool): Shape { return if (c) r else q }\n" +
                "fun main() {}"
        )
    }
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.TraitTest'`
Expected: FAIL — "A struct value is not first class".

- [ ] **Step 3: Coerce struct branches to the expected trait type**

In `TypeChecker.kt`, `checkBranch` (line 1409) — the branch's last
expression is checked with `expected`, but a struct-typed expression is
rejected unless `allowStruct` is set, and the branch's type must be
*coerced* to the expected trait type rather than merely compared.

`checkTraitValue` calls `checkExpr` **itself** (`TypeChecker.kt:1853`), so
calling it on an already-checked expression would check it twice. Task 3
Step 5 already added `checkTraitAssignable` for exactly this reason —
reuse it.

`checkBranch`:

```kotlin
    private fun checkBranch(stmts: List<Stmt>, expected: WolinType?): WolinType {
        if (stmts.isEmpty()) return Types.unit
        stmts.dropLast(1).forEach { checkStmt(it) }
        return when (val last = stmts.last()) {
            is ExprStmt -> {
                val traitExpected = expected?.takeIf { it.kind == TypeKind.TRAIT }
                val type = checkExpr(last.expr, expected, allowStruct = traitExpected != null)
                if (traitExpected != null && type.kind == TypeKind.STRUCT) {
                    checkTraitAssignable(type, traitExpected)
                    traitExpected
                } else {
                    type
                }
            }
            ...
```

`checkTraitAssignable` rejects a struct that does not implement the trait
with the message "Struct X does not implement trait Y".

- [ ] **Step 4: Run the sema tests to verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.TraitTest'`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt
git commit -m "feat(lang): unify struct branches to the expected trait type"
```

---

### Task 7: Documentation

**Files:**
- Modify: `../../../reference/REFERENCE.md` (the *Traits and impls* and *Trait values* sections)
- Modify: `TODO.md` (tick the item)
- Modify: `README.md` if it shows trait usage that changed

**Interfaces:**
- Consumes: the behaviour implemented by Tasks 1-6.
- Produces: the reference states the two representations and the rules.

- [ ] **Step 1: Update `../../../reference/REFERENCE.md`**

In the *Traits and impls* section, the line

```
- Not supported: trait bounds or generics, trait returns, trait fields,
  downcasting, method overloading, methods on arrays or scalars, and methods
  that pass or return a struct.
```

becomes:

```
- Not supported: trait bounds or generics, downcasting, method overloading,
  methods on arrays or scalars, and methods that pass or return a struct.
```

In the *Trait values* section, the line

```
- A trait value may not be returned, stored in a struct field, compared, or
  used in arithmetic.
```

becomes:

```
- A trait value may be returned and stored in a struct field. It may not be
  compared or used in arithmetic.
- A trait return carries the cell's contents, not its address: the two
  16-bit pointers packed into one 32-bit value. The caller unpacks them
  into a fresh cell, so a returned trait value is an ordinary trait value
  and the callee's storage may die with the call.
- A trait-typed struct field is a 4-byte cell in the struct's layout. It has
  no initialiser: the field must be assigned before it is read.
- A trait method may not return its own trait. A fixed-address function
  cannot return a trait: no CPU register holds a cell.
```

- [ ] **Step 2: Update the diagnostics table**

In `../../../reference/REFERENCE.md`'s diagnostics table, remove the row

```
| `A trait value cannot be returned` | trait used as function or method return type |
```

and add

```
| `Struct X does not implement trait Y` | returning or assigning a struct that does not implement the trait |
```

(the second already exists — check before adding a duplicate).

- [ ] **Step 3: Tick the TODO item**

In `TODO.md`, the *Trait values first-class* item becomes:

```
- [x] **Trait values first-class** — trait returns (`fun f(): Shape`) and
      trait-typed struct fields. A trait value may be a local, a global, a
      parameter, or an array element; it may not be returned or stored in a
      struct field. Needs a decision on the value model: a trait value is
      the *address* of a 4-byte cell, so a returned cell needs storage that
      outlives the call.
```

with a landed entry added under *This cycle — landed* naming the design
document, following the format of the existing entries.

- [ ] **Step 4: Run the whole test suite**

Run: `./gradlew test`
Expected: PASS — every test, including the ones this item did not touch.

- [ ] **Step 5: Commit**

```bash
git add REFERENCE.md TODO.md README.md
git commit -m "docs: trait values are first-class"
```

---

## Self-Review

**1. Spec coverage.** Every section of the spec maps to a task:

| Spec section | Task |
|---|---|
| §5 Approach A (packed `i32` return) | Task 1 (mapping), Task 3 (pack/unpack) |
| §6.1 the three jobs of `TypeMapper.ir` | Task 1 Steps 1-4 |
| §6.2 checker: trait returns accepted | Task 3 Steps 3, 5 |
| §6.2 checker: struct fields | Task 2 Steps 3-4 |
| §6.2 checker: own-trait rejection | Task 3 Step 4 |
| §6.2 checker: return coercion | Task 3 Step 5 |
| §6.2 checker: if/when unification | Task 6 |
| §6.2 emitter: trait field read is an address | Task 2 Step 8 |
| §6.2 emitter: trait field assignment | Task 2 Step 9 |
| §6.3 pack at the return site | Task 3 Step 10 |
| §6.3 unpack at the call site | Task 3 Step 11, Task 4 Step 6 |
| §6.3 entry-block cell | Task 4 |
| §6.3 vtable entry type | Task 5 |
| §6.4 struct field, volatility, arrays | Task 2, Task 3 |
| §7 rejected constructs | Task 3 Step 4, Task 7 Steps 1-2 |
| §8 testing | Tasks 1-6 each carry their tests |
| §9 risks | — (no code) |

**2. Step scan.** No step says "TBD" or "handle edge cases". Each code step
names the file, the function, the exact edit, and — where the algorithm is
not fully determined by the signature — the code itself. The one place a
builder must make a judgement is Task 4 Step 5's `collectTraitReturnCalls`:
the plan names the positions to visit and points at `collectLocalDecls` for
the traversal shape, which is the same information the implementer needs.

**3. Type consistency.** `TypeMapper.irReturn` (Task 1) is used in Task 3
(`callWithResult`), Task 5 (the trait call), and Task 1 Step 4 (the
signature sites). `ExprEmitter.packTraitCell` / `unpackTraitCell` /
`packStructAsTrait` / `structAddress` (Task 3) are used in Task 3, Task 4
and Task 5. `ExprEmitter.callWithResult` (Task 3) is used in Task 3 Step 11
and Task 4 Step 6. `StmtEmitter.traitCellFor` (Task 4) is used in Task 4
Step 6 and Task 5 Step 3. `TypeChecker.checkTraitAssignable` (Task 3 Step 5)
is used in Task 3 Step 5 and Task 6 Step 3. No name is used before it is
defined.

**4. Review Focus.** Each of the five lines has a test:
1. loop + stack → Task 4 Steps 1-2.
2. parameter stays an address → Task 1 Step 4 (the instruction not to
   touch the parameter sites) and Task 3's integration tests, which pass a
   trait as a parameter through `h.held()`.
3. field read is an address → Task 2 Steps 6-10.
4. no aliasing → Task 4 Steps 9-10.
5. if-expression unification → Task 6 Steps 1-2.

**5. Proportion.** The plan is longer than the 553-line spec. The overhead
is the per-step test code, which the plan format requires, and the
corrected steps that spell out code the spec described only in prose. The
task bodies are short: seven tasks for one feature, each ending in a
testable deliverable and a commit.

**Corrections made during the self-review** — each of these was a real gap
in the first draft of this plan, found by checking the plan against the
source rather than against the spec:

- The return of a **struct** as a trait is a different path from the return
  of a trait value: `emitVarRef` throws for a struct-typed value
  (`ExprEmitter.kt:333-335`), so the return cannot go through `expr.emit`.
  Task 3 Step 10 now has a separate `packStructAsTrait` path that takes the
  struct's *address* plus the vtable of `(struct, trait)`.
- `emitCall` has **three** `b.call` sites, not one. Task 3 Step 11 routes
  all three through one `callWithResult` helper rather than duplicating the
  trait branch.
- A call through a **`uword`** takes its result type from the expected type
  (`TypeChecker.kt:2012`), so it cannot be assumed to return a packed cell.
  Task 3 Step 11 rejects it, with a test.
- `checkTraitValue` calls `checkExpr` itself, so using it on an
  already-checked expression checks twice. Task 3 Step 5 adds
  `checkTraitAssignable` for the *implements* rule alone; Task 6 reuses it.
- `StmtEmitter` has **no** `currentReturnType` field. Task 3 Step 10 adds
  `currentReturnTrait`.
- `ExprEmitter` never sees the trait declarations, so Task 5 uses `e.type`
  (which the checker has already filled) rather than a trait's method list.
- `Ast.Expr` has no `line` property, so no error message names a line.

**Corrections made after measuring the backend** — these changed a claim
the design doc made on the strength of reading generated assembly, which
turned out to be wrong:

- **There is no per-iteration stack growth.** The design doc claimed that a
  mid-block `alloca` in a loop leaks the 6502 stack every iteration. I
  measured it: LLVM promotes the `alloca` out of the loop, the `alloca`
  does not appear in the final assembly, and the frame is adjusted once.
  This held even when every iteration's cell address was stored to a global
  array so that no cell could be merged away. A 50 000-iteration program
  with a canary byte beside it survived under VICE. The design doc and the
  plan now say this, and Task 4's premise is stated as a *convention*
  rather than a backend requirement.
- **A discarded cell costs nothing.** LLVM removes a cell that is written
  but never read: the final 6502 code has the same instruction count as a
  version that never allocated one, and the `alloca` is absent from the
  assembly. The plan therefore reserves a cell for *every* trait-returning
  call site, including the discarded ones — over-allocating is free, and
  under-allocating loses a value.

**One thing the plan does not decide.** The spec leaves the exact wording of
the diagnostics to the builder; the plan fixes the *messages* the tests
assert on ("does not implement trait Shape", "cannot return its own trait",
"cannot have an initialiser", "cannot return a trait value") so the tests
are unambiguous, but a builder may word them differently as long as the
tests are updated to match.
