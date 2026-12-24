# GUI Language Features (GUI-L01–GUI-L05) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Implement five compiler/stdlib improvements identified by the GUI OS clean-code audit: const string/struct tables (`GUI-L01`), automatic overlay call wrappers (`GUI-L02`), exhaustive enum `when` checking (`GUI-L03`), a bounded `StrBuf` stdlib type (`GUI-L04`), and multi-value returns/destructuring (`GUI-L05`).

**Architecture:** Work is additive and feature-gated. L01 extends the existing global const folder/emitter with aggregate constant values. L02 builds resident trampolines around functions already placed in `.ovl0`–`.ovl7`; bodies remain in their linker sections. L03 keeps named enums as integer aliases but records the enum identity on `WolinType` for exhaustiveness diagnostics only. L04 is a pure stdlib struct over caller-owned buffers plus VICE tests. L05 is a small, restricted tuple return ABI (hidden out pointer, return-only tuples, destructuring declaration only), gated by a design decision on size.

**Tech Stack:** Kotlin 2.2.10 / JVM 21, ANTLR4 grammar, textual LLVM IR emitters (`ModuleEmitter`, `ExprEmitter`, `StmtEmitter`, `GlobalInitEmitter`), LLVM-MOS 6502, JUnit 5, VICE (`x64sc`), Gradle (`./gradlew`).

**Spec:** `TODO.md` section “GUI OS clean code & language findings (2026-12-24)”, items `GUI-L01`–`GUI-L05` (including `GUI-L01b` decision gate). This plan records the design decisions needed to execute those items.

## Global Constraints

- Keep existing syntax and behavior unless a task explicitly changes it. Existing tests and GUI image size budgets (`GuiClientCompileTest`, `GuiBuildRunTest`, `OsGuiLinkerTest`) must keep passing.
- 6502/no-heap limits apply. New runtime helpers must not allocate heap memory and must stay small.
- Emit only LLVM IR text; do not use the LLVM C++ API.
- Pointer-bearing constant tables are resident `.rodata` only. `.reu_rodata` is read via `procReuRead` as raw bytes and cannot contain relocated `.rodata` pointers.
- Do not change `ProcOvlEnter`/`ProcOvlLeave` runtime semantics; the existing `stdlib/wolin/gui/client/overlay.kt` helpers remain the contract.
- Named enums remain assignable to/from their underlying integer type; `enumName` is metadata for exhaustiveness, not a new arithmetic type.
- L05 is restricted: tuple returns only on free, non-inline functions; tuple literals only in `return`; destructuring only in a local declaration initialiser. No tuple variables, parameters, fields, arrays, trait methods, function types, or first-class values.
- Update TODO checkboxes only when each item's acceptance tests and the final regression run pass.
- Commits (if requested) use the `eval` `commit` namespace, never direct `git add`/`git commit`.

## Dependency / Execution Order

Run L01, L02, L03 and L04 independently in that order; L05 is last and gated by its design decision. Within each feature, write the failing test before implementation. After AST/type changes, run `./gradlew compileKotlin` first to find exhaustive `when` sites; then run the targeted tests named in each task. VICE integration tests need `x64sc`; if unavailable, report the skipped tests explicitly.

## Review Focus

1. **`const` table layout:** emitted pointer/struct layout must exactly match `StructDecl.fieldOffsets`/`size`; a one-byte mismatch corrupts every field access. VICE test reads fields/strings through normal Wolin indexing.
2. **`.reu_rodata` rule:** `const val S: string[4]` or a struct table containing `string` fields under `@section(".reu_rodata")` must be rejected at compile time; scalar-only struct tables may be emitted as raw byte arrays.
3. **L02 wrapper correctness:** resident → overlay entry, overlay A → overlay B → return to A, recursive calls within the same overlay, early returns, and return-value preservation across `procOvlLeave` all covered.
4. **L02 cross-file metadata:** `--file-section file=.ovlN` and `@overlay(N)`/`@section(".ovlN")` must both be visible when emitting a caller in another module; unresolved overlay runtime helpers give a clear compile/link error.
5. **L03 identity preservation:** `var s: Status = Status.PENDING; var u: ubyte = s` still compiles; `when` subjects that are plain `ubyte` are unchanged. Enum value exhaustion handles explicit duplicate values and constant expressions; non-constant conditions require `else`.
6. **L04 bounds:** `StrBuf` never writes past `cap`; every mutator NUL-terminates when `cap > 0`; decimal formatting avoids 16-bit division (`POW10` subtraction) to avoid pulling in `__udivhi3`.
7. **L05 size gate:** compare tuple-return VICE binary size/code size against packed `uword`/`out` parameter equivalent before committing to the ABI; reject or adjust if the cost exceeds the stated threshold.
8. **No test-only production code:** tests exercise real compiler/stdlib paths; do not add runtime branches solely for tests.

---

## GUI-L01 — Const string and const struct tables

Design decisions for this feature:

- `string` array elements emit as a 2-byte pointer table in resident `.rodata` (`[N x ptr]`) plus shared private NUL-terminated byte constants (`@str_g_N`), matching existing scalar string-global emission.
- Struct tables are emitted as a packed LLVM literal struct `<{ ... }>` with padding inserted to match `StructDecl.fieldOffsets` byte-for-byte. String fields are `ptr` constants. Only scalar, string, and nested-struct fields are allowed in const struct tables; arrays, traits, functions, owners, and `Rc` fields are rejected.
- Omitted struct fields use their declared constant field default (folded); absent defaults are zero/null. Defaults are resolved lazily when a const struct table references the struct.
- `.reu_rodata` allows scalar-only const tables as raw byte arrays. Pointer-bearing tables in `.reu_rodata` are a compile error.
- Constant index/field access on a const string/struct table folds where the result is a constant (`LABELS[0]`, `APPS[1].bank`); runtime indexing continues to use normal array/struct lowering.

### Task 1: Const string/struct value model and type checking

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstValue.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ConstFolder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt` only if a helper is needed
- Test: `src/test/kotlin/pl/qus/wolin/sema/ConstTableTest.kt` (new)

**Interfaces:**
- Produce:
  - `ConstValue.StringArrayValue(val elements: List<ConstValue.StringValue>, val count: Int?)`
  - `ConstValue.StructValue(val fields: List<ConstValue>, val structName: String)`
  - `ConstValue.StructArrayValue(val elements: List<StructValue>, val elementType: WolinType, val indexType: WolinType, val count: Int?)`
- `ConstFolder.fold` handles nested struct field lists/string literals and constant `ArrayAccess`/`MemberAccess` on these values.
- `TypeChecker.resolveConstArrayGlobal` accepts array element types `STRING` and scalar-only/nested-struct `STRUCT`; rejects array/trait/function/own/Rc fields and pointer-bearing `.reu_rodata`.
- `TypeChecker.ensureStructDefaultsResolved(decl)` resolves and folds struct field defaults lazily under the declaring file's constant scope.

**Steps:**
- [ ] Write failing semantic tests in `ConstTableTest.kt`:
  - `const val LABELS: string[3] = [a"Files", a"Hello", a"Calc"]` is accepted; elements are `StringValue`s; wrong element type/string literal initialiser is rejected.
  - `const val LABELS: string[2] = [a"a"]` prefix-fills with a null pointer; index 1 folds to `NullValue` or a null string entry (choose one and pin it).
  - `const val T: string[2] = [a"x", a"y"]` at `@section(".reu_rodata")` is rejected with a message mentioning pointer/REU.
  - Struct table `struct App { var name: string; var bank: ubyte }; const val APPS: App[2] = [[a"HELLO", 15], [a"WEB", 12]]` is accepted; `APPS[1].bank` folds to `12`.
  - Omitted fields use struct field defaults (`var bank: ubyte = 7`) and zero/null without defaults; defaults referencing a const/enum fold.
  - Struct table with an array/trait/own field is rejected; a scalar-only struct table at `.reu_rodata` is accepted.
  - Duplicate/const-table write attempts are rejected like existing `const val` arrays.
- [ ] Run: `./gradlew test --tests 'pl.qus.wolin.sema.ConstTableTest'` — expect failures for the new cases; existing tests pass.
- [ ] Add `StringArrayValue`, `StructValue`, `StructArrayValue` to `ConstValue.kt`; keep `ArrayValue` unchanged for scalar arrays. Give non-scalar values no direct `spelling` (throw/force emitter handling) or a clear diagnostic.
- [ ] Extend `ConstFolder.foldArray`/`foldArrayAccess` for string and struct arrays; add `foldStructValue` that validates field count/types and folds each field recursively; add `foldFieldAccess` for `MemberAccess` on a folded `StructValue`.
- [ ] In `TypeChecker.resolveConstArrayGlobal`, branch by element type:
  - `STRING`: use a new `checkConstStringArrayInit` requiring a list of `StringLit`/constant string expressions; no string literal array initialiser shorthand unless explicitly added later.
  - `STRUCT`: reuse `checkArrayInit` field-list validation, then require every field foldable and produce `StructArrayValue`. Call `ensureStructDefaultsResolved` for defaults; track checked fields to avoid duplicate field-initialiser checking.
  - Keep scalar arrays on the existing path; preserve existing error text for current tests.
- [ ] Add the `.reu_rodata` pointer-bearing check in const-array validation (before emission) and tests for it.
- [ ] Re-run `ConstTableTest` and existing `ConstArrayTest`; expect all PASS.

### Task 2: Emit const string/struct tables and foreign declarations

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (only constant inlining/string pointer if needed)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt` (only if a const table reaches runtime store paths)
- Test: `src/test/kotlin/pl/qus/wolin/ir/ConstTableIrTest.kt` (new)
- Test: `src/test/kotlin/pl/qus/wolin/ir/ConstArrayIrTest.kt` (foreign const coverage)

**Interfaces:**
- `ModuleEmitter.emitGlobals` factors the existing private-string emission into a callback `stringPointer(bytes: ByteArray): String` shared by string globals, string array tables, and struct table fields.
- `StringArrayValue` → `@"prefix.name" = constant [N x ptr] [ptr @str_g_0, ptr null, …]`, with each distinct byte sequence emitted once as `@str_g_N = private unnamed_addr constant [len+1 x i8] c"..."`.
- `StructArrayValue` → packed literal struct array `[N x <{ ... }>]` whose field offsets and total size equal `StructDecl.fieldOffsets`/`size`; string fields use `ptr @str_g_N`; scalar-only `.reu_rodata` table emits the raw `[N x [size x i8]]` byte array spelling.
- `foreignGlobalType` handles `string` arrays and struct arrays so cross-module `const` references declare the same LLVM type.

**Steps:**
- [ ] Add failing IR tests in `ConstTableIrTest.kt`:
  - string table emits private string constants and `constant [3 x ptr]`; duplicate strings share one `@str_g_N`.
  - empty/omitted string slots emit `ptr null`.
  - struct table with `@offset`/`pad` emits packed struct fields at exact offsets and `constant [N x <{ ... }>]` (assert field types/order and total shape).
  - nested struct table emits nested packed struct constants.
  - scalar-only `.reu_rodata` table emits raw byte array `[N x [size x i8]]`, and pointer-bearing table is rejected before emission.
  - cross-file const table emits `external constant` with the matching type.
- [ ] Run `./gradlew test --tests 'pl.qus.wolin.ir.ConstTableIrTest'` — expect FAIL.
- [ ] Factor `stringPointer` in `ModuleEmitter.emitGlobals` and emit `StringArrayValue` before the generic array branch; ensure string constants are added to the module constants list in deterministic order.
- [ ] Implement packed struct-type/constant builder in `ModuleEmitter`:
  - Compute fields in declaration order, inserting `[gap x i8]` arrays for `@offset`/`pad` and trailing padding to `decl.size`.
  - Use `IrType`/LLVM spelling for scalar fields (`i8`, `i16`, `i32`, `i1`, `float`), `ptr` for `string`, nested packed structs for nested struct fields.
  - Emit zero values for omitted fields (`0`, `0.0`, `false`, `null`).
- [ ] Update `foreignGlobalType` and any external declaration path for the new array/struct table types.
- [ ] Re-run `ConstTableIrTest`, `ConstArrayIrTest`, and `StructIrTest`; expect PASS.

### Task 3: VICE verification and launcher migration

**Files:**
- Create: `src/test/kotlin/pl/qus/wolin/it/ConstTableRunTest.kt`
- Modify: `examples/gui_os/app_launcher.kt` (replace raw `APP_LABELS`/`APP_TARGETS` byte arrays and offset/length tables with a const string/struct table while preserving behavior; full shared app catalogue remains `GUI-C06`)
- Modify: `examples/gui_os/build.sh` only if link inputs change (they should not)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`, `src/test/kotlin/pl/qus/wolin/driver/OsGuiLinkerTest.kt`

**Steps:**
- [ ] Write `ConstTableRunTest.kt` using the `StringLibTest` pattern (`compileToPrgFile` + `ViceRunner`):
  - Define a const string table and a const struct table with strings, scalar fields, `@offset` padding, and a nested struct.
  - In `main`, index both tables at runtime, copy string bytes into a fixed output buffer, and write numeric fields to output bytes.
  - Assert pointers dereference in RAM, field offsets are exact, and omitted defaults read correctly.
  - Add a cross-file const table read case (two source files, same package/import).
- [ ] Run the VICE test; expect PASS on the implementation from Tasks 1–2. If the SDK/VICE is unavailable, note the skipped test and run the IR tests as the fallback.
- [ ] Migrate `app_launcher.kt` labels/targets:
  - Replace `APP_LABELS`/`APP_TARGETS` and the offset/length arrays with a `const val` string/struct array (include label, target, bank, glyph, length if needed).
  - Update `appendLabel`, `measureLabels`, `redraw`, and `launchSelected` to read fields/bytes from the table; keep PETSCII/ASCII bytes unchanged.
  - Keep the existing icon REU load and double-click behavior untouched.
- [ ] Run `./gradlew test --tests 'pl.qus.wolin.sema.GuiClientCompileTest' --tests 'pl.qus.wolin.driver.OsGuiLinkerTest'`; rebuild `examples/gui_os/build.sh` and verify launcher image size stays within its budget.
- [ ] Update `reference/Declarations.md`, `reference/Arrays.md`, and `reference/Structs.md` with const string/struct table rules, `.reu_rodata` restriction, and the launcher-audit note.

### Task 4: `GUI-L01b` menu/data blob decision gate

**Files:**
- Measure: `examples/gui_os/app_web.kt` (`WEB_MENU_BLOB`), `examples/gui_os/app_write.kt` (`WRITE_MENU_BLOB`)
- Optional create: `docs/superpowers/specs/2026-12-24-const-menu-builder-design.md`
- Modify: `TODO.md` (`GUI-L01b` decision record)

**Steps:**
- [ ] Build current app images with `sh examples/gui_os/build.sh`; record resident/REU sizes and compare a test variant of one menu built at runtime with `win.menuBar { ... }` versus the raw `.reu_rodata` blob.
- [ ] Decide either:
  - (A) implement a restricted compile-time const builder in a follow-up plan, or
  - (B) keep raw menu blobs as the budget-driven exception and document that const tables cover labels/struct data but not variable-length wire blobs.
- [ ] Record the measured decision in `TODO.md` under `GUI-L01b` (or create the follow-up spec if A). Do not add compile-time function evaluation to `ConstEvaluator` in this plan unless the measurement clearly requires it.

---

## GUI-L02 — Overlay-aware calls and scoped section placement

Design decisions:

- An overlay function is any free function whose `section` is `.ovl0`–`.ovl7`, whether from `@section(".ovlN")`, new `@overlay(N)`, or `--file-section file=.ovlN`.
- `Ast.FunDecl` carries `overlayId: Int?` (derived in `AstBuilder` for annotations/sections; file-section assignments are applied before emission and stored in the AST field metadata).
- Emission renames the overlay body symbol (`<symbol>$ovl_body`) and emits the original public symbol as a resident wrapper. The wrapper calls `procOvlEnter(id)`, calls the body, saves the result if non-void, calls `procOvlLeave(prev)`, returns the saved result.
- Calls from resident code or a different overlay target the wrapper. Calls from a function in the same overlay target the body directly. Function-address references target the wrapper. Overlay wrapper generation requires the existing `wolin.gui.overlay.procOvlEnter/Leave` runtime; missing runtime symbols produce a compile-time diagnostic.

### Task 5: Overlay annotation, section metadata, and validation

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`FunDecl.overlayId`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt` (copy `overlayId`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (parse `@overlay(N)`; derive from `@section(".ovlN")`)
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt` and `ProgramBuilder.kt` (apply `--file-section` per file into function metadata before TypeChecker/emission)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (validate overlay use and required runtime helpers)
- Test: `src/test/kotlin/pl/qus/wolin/sema/OverlayAnnotationTest.kt` (new)
- Test: `src/test/kotlin/pl/qus/wolin/ir/OverlayCallIrTest.kt` (new)

**Interfaces:**
- `@overlay(0..7)` on a free function sets `fn.section = ".ovl$id"` and `fn.overlayId = id`.
- `@section(".ovl3")` derives `overlayId = 3`; `@overlay(3) @section(".ovl3")` is accepted as matching, any other combination is rejected.
- `--file-section foo.kt=.ovl2` applies `.ovl2`/`overlayId = 2` to free functions in that file (and their declarations visible to other modules).
- Overlay functions reject `inline`, `external`, fixed-address, interrupt/naked, and trait methods unless explicitly supported later; diagnostic names the restriction.
- If any overlay wrapper/body is generated, `wolin.gui.overlay.procOvlEnter` and `procOvlLeave` must be present in the linked function set; otherwise throw a SemaException telling the caller to link `stdlib/wolin/gui/client/overlay.kt`.

**Steps:**
- [ ] Write failing tests for: `@overlay(0)` sets section/id; `@section(".ovl2")` derives id; invalid id/alias/combined section rejected; `--file-section` produces id metadata on functions and cross-file callers see it; inline/external/fixed/interrupt/method restrictions; missing overlay runtime diagnostic.
- [ ] Run the new sema tests — expect FAIL.
- [ ] Add `overlayId` to `FunDecl`/copies; implement annotation parsing and section derivation; ensure `--file-section` mapping is available to ProgramBuilder (pass `fileSections` into build or post-process scopes before emission).
- [ ] Add validation in `TypeChecker` plus a deterministic check for the two runtime symbols when any overlay body/wrapper is emitted.
- [ ] Run the new sema tests and `./gradlew test --tests '*NamedEnumTest*'` for regression; expect PASS.

### Task 6: Wrapper/body code generation and call lowering

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (emit body + resident wrapper, foreign declarations)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (call target selection; function-address selection)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (track active function section/overlay for call lowering if not supplied by emitter)
- Modify: `src/main/kotlin/pl/qus/wolin/driver/DriverModule.kt` only if runtime symbol declarations need injection
- Test: `src/test/kotlin/pl/qus/wolin/ir/OverlayCallIrTest.kt`

**Interfaces:**
- Body symbol: `Mangler.functionSymbol(prefix, fn) + "$ovl_body"` emitted in `fn.section` with `noinline`.
- Public wrapper symbol: original `Mangler.functionSymbol(prefix, fn)` emitted in resident `.text` with matching IR signature, `noinline`; body arguments forwarded unchanged.
- Wrapper IR shape (for non-void return):
  ```llvm
  define <ret> @"<symbol>"(<params>) noinline {
    %prev = call i8 @"wolin.gui.overlay.procOvlEnter"(i8 <id>)
    %res = call <ret> @"<symbol>$ovl_body"(<params>)
    call void @"wolin.gui.overlay.procOvlLeave"(i8 %prev)
    ret <ret> %res
  }
  ```
  For void, call leave then `ret void`. The body symbol is the only definition in the overlay section.
- Call lowering: same overlay id (including body→body recursion) calls `$ovl_body`; all other calls and function addresses use the wrapper. Wrapper→body calls `$ovl_body` directly.

**Steps:**
- [ ] Extend `OverlayCallIrTest` with failing assertions:
  - resident function calls overlay wrapper; wrapper contains `procOvlEnter`/`procOvlLeave` and calls `$ovl_body`.
  - function in `.ovl1` calls `.ovl1` helper directly (no wrapper call).
  - `.ovl1` calls `.ovl2` through the wrapper; return value is passed through unchanged.
  - cross-file overlay call declaration uses the wrapper symbol; body declaration is not emitted as a callable external.
  - function address/reference to an overlay function resolves to the wrapper.
- [ ] Implement body/wrapper emission in `ModuleEmitter` (mirroring the existing interrupt body/trampoline pattern without changing IR types); add wrapper emission for free functions only; reject unsupported method cases in Task 5.
- [ ] Track active overlay/function section in `StmtEmitter`/`ExprEmitter` and select body vs wrapper in `emitCall`, extension/method call paths, and function-reference emission. Ensure `collectProgramVarRefs`/foreign declaration logic declares wrappers, not bodies, when called cross-file.
- [ ] Run `OverlayCallIrTest`, `OsGuiLinkerTest`, and `GuiOverlayRunTest`; expect PASS.

### Task 7: VICE overlay verification and app migration

**Files:**
- Modify: `src/test/kotlin/pl/qus/wolin/it/GuiOverlayRunTest.kt` (or add `OverlayCallRunTest.kt`)
- Modify: `examples/gui_os/app_write.kt` (remove `OVL_*` manual wrapper pairs for `handleMenu`/`handleKey`/`beginPrompt` etc.)
- Modify: `examples/gui_os/build.sh` only if needed (no new source files expected)

**Steps:**
- [ ] Add/extend VICE test: resident `main` calls an `@overlay(0)` function that calls a resident helper, then `@overlay(1)` via an automatic wrapper, sleeps/yields mid-overlay, and returns a non-zero byte; assert result and that no manual `procOvlEnter` is needed.
- [ ] Add nested overlay test returning values and calling `.ovl0`→`.ovl1`→`.ovl0` via wrappers; assert result and that arbitrary `.ovl2` code remains loaded/correct.
- [ ] Run `./gradlew test --tests '*GuiOverlayRunTest*'` (or new VICE test); expect PASS.
- [ ] Migrate `app_write.kt`: remove the out-of-line `*Ovl` bodies plus resident `procOvlEnter`/`defer procOvlLeave` wrappers where calls are now generated automatically; keep only functions whose bodies are genuinely split for size/overlay placement. Verify no behavior change in Write formatting/menu/find tests.
- [ ] Rebuild `examples/gui_os/build.sh`, run `GuiClientCompileTest`/`BootScriptRunTest`, and check app image size budgets.
- [ ] Update `reference/Multitasking OS.md` and `examples/gui_os/README.md` to document `@overlay(N)`/automatic calls; tick `GUI-L02` in `TODO.md`.

---

## GUI-L03 — Exhaustive `when` over named enums

Design decisions:

- Named enum types keep their underlying integer kind and remain aliases for assignment/arithmetic compatibility, but `WolinType.enumName` records the declared enum name. `resolveType` sets `enumName` for named enum aliases; `Enum.ENTRY` expressions and enum-typed variables/fields/parameters carry it. Arithmetic/conversion results clear it.
- Exhaustiveness is checked for subject-form `when` statements whose subject carries `enumName` and has no `else`. `when` expressions keep their existing mandatory-`else` rule (pinned by `WhenTest`); this avoids undefined fallthrough codegen in the first cut.
- Coverage is by integer value: every distinct enum entry value must appear in a constant-foldable branch condition; `else` opts out. Non-constant conditions or non-enum conditions cannot prove coverage and require `else`.
- `when` subjects of plain `ubyte` and anonymous enums are unchanged.

### Task 8: Enum identity and exhaustive-check semantics

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt` (`WolinType.enumName`, `sameType` ignoring identity, base-type clearing helper)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`resolveType`, `checkMemberAccess`, `checkVarRef`, `checkWhenEntries`, arithmetic/convert result types)
- Test: `src/test/kotlin/pl/qus/wolin/sema/NamedEnumTest.kt` (append)
- Test: `src/test/kotlin/pl/qus/wolin/sema/WhenTest.kt` (append non-enum regressions)
- Test: `src/test/kotlin/pl/qus/wolin/sema/EnumWhenExhaustiveTest.kt` (new)

**Interfaces:**
- `WolinType.enumName: String? = null`; `sameType` ignores `enumName`; `enumBaseType(t)` clears it for arithmetic/conversion results.
- `TypeChecker.checkWhen`/`checkWhenEntries` calls `checkEnumWhenExhaustive(subjectType, entries)` for subject-form `when` statements.
- Diagnostic: `when over enum <Name> is missing branches: <EntryA>, <EntryB>`; non-constant case: `when over enum <Name> requires constant branches or else`.
- `when` expression still throws `this when expression may not match any branch` when no `else`.

**Steps:**
- [ ] Write failing tests in `EnumWhenExhaustiveTest.kt`:
  - exhaustive statement with all entries (including explicit equal/duplicate values) passes; missing one entry fails with the missing name; `else` passes.
  - conditions written as numeric literals matching values pass; `Enum.ENTRY` forms pass; expressions `A | B` that equal an entry value pass if foldable; non-constant variable condition fails with the constant-branch diagnostic.
  - `var s: Status = ev.y` (ubyte-to-enum alias) still compiles and `when` sees `Status` identity; `when` on `ubyte`/anonymous enum unchanged.
  - `when` expression without `else` still fails with existing message; with `else` passes.
  - enum identity does not survive `s.toUbyte()` or arithmetic: a `when` on that result is plain integer behavior.
- [ ] Run `./gradlew test --tests 'pl.qus.wolin.sema.EnumWhenExhaustiveTest' --tests 'pl.qus.wolin.sema.NamedEnumTest' --tests 'pl.qus.wolin.sema.WhenTest'` — expect FAIL on new cases.
- [ ] Add `enumName` to `WolinType`; update `resolveType` named-enum branch to preserve it; tag `Enum.ENTRY` member access and `EnumSymbol` lookup paths; clear it in conversion/arithmetic result construction.
- [ ] Implement coverage collection in `checkWhenEntries` after checking conditions: fold each condition with `ConstFolder`/`enumValue`; compare against `EnumDecl.entries` values; report missing entries in declaration order; require `else` when coverage cannot be proven.
- [ ] Ensure `sameType`, `assignableTo`, struct field/enum storage, and existing `NamedEnumTest` expectations (`global.type.kind == UBYTE`) remain unchanged.
- [ ] Re-run the three test classes; expect PASS.

### Task 9: Migrate one GUI app and document

**Files:**
- Modify: `examples/gui_os/app_files.kt` (introduce `FilesMenuId : ubyte`, replace `isMenu(...)` dispatch with `when (id)` where event is a menu action)
- Modify: `reference/Statements and flow.md` and `reference/Declarations.md` (exhaustive enum `when` rules)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt` or a focused compile test for `app_files`

**Steps:**
- [ ] Define `enum FilesMenuId : ubyte { OPEN = 1, PARENT = 2, REFRESH = 4, CLOSE = 3, VOL_APPS = 11, ... }` in `app_files.kt`; use enum values in `win.menuBar { item(FilesMenuId.OPEN, ...) }` and convert the event action to a typed local (`val id: FilesMenuId = ev.y`) only inside the `MENU_ACTION` branch.
- [ ] Replace the menu-handling `if/else` chain with `when (id)` including all entries (or `else` where non-menu event handling remains); keep keyboard/mouse handlers unchanged.
- [ ] Run `./gradlew test --tests '*GuiClientCompileTest*'` and `sh examples/gui_os/build.sh`; verify `app_files.prg` builds and behavior tests pass.
- [ ] Document enum aliasing + exhaustiveness in `reference/Statements and flow.md`/`Declarations.md`; tick `GUI-L03` in `TODO.md`.

---

## GUI-L04 — Length-aware byte buffers (`StrBuf`)

Design decisions:

- Add `stdlib/wolin/strbuf.kt`, `package wolin`, with a 4-byte `struct StrBuf { var addr: uword = 0; var len: ubyte = 0; var cap: ubyte = 0 }`. `addr` is captured with `addrOf(buf)`; fields cannot be unsized slices (`TypeChecker` rejects `ubyte[]` fields), so the buffer is reached through a dynamic local view (`var d: ubyte[]^(this.addr)` or equivalent documented in `reference/Hardware and CPU.md`).
- `cap` is total writable bytes including the NUL terminator; max data length is `cap - 1`. All mutators stop at the bound and write NUL at `len` when `cap > 0`. `len`/`cap` are `ubyte` (0..255), matching GUI status/buffer limits; large REU buffers continue to use `ReuByteBuf`.
- API in `impl StrBuf`: `attach(var buf: ubyte[], capacity: ubyte)`, `clear()`, `set(s: string): ubyte`, `setBytes(src: ubyte[], count: ubyte): ubyte`, `append(s: string): ubyte`, `appendByte(b: ubyte): bool`, `appendBytes(src: ubyte[], count: ubyte): ubyte`, `appendDec(value: uword): ubyte` (POW10 subtraction, no division), `appendHex(value: uword): ubyte`, `truncate(maxBytes: ubyte)`, `truncateUtf8(maxBytes: ubyte): ubyte`, `byteAt(idx: ubyte): ubyte`, `isFull(): bool`.
- Keep `stdlib/wolin/string.kt` PETSCII-focused and unchanged; document `StrBuf` as byte/UTF-8 buffer utility. No new compiler syntax is required for L04.

### Task 10: Implement `StrBuf` and VICE tests

**Files:**
- Create: `stdlib/wolin/strbuf.kt`
- Modify: `reference/Stdlib.md` (new module/API and link order)
- Modify: `tools/wolin-build/src/resolve.rs` (`STDLIB_ORDER` add `wolin/strbuf.kt` after `wolin/string.kt`)
- Create: `src/test/kotlin/pl/qus/wolin/it/StrBufTest.kt` (VICE integration)
- Optional modify: `src/test/kotlin/pl/qus/wolin/sema/StdlibVisibilityTest.kt` if it enumerates stdlib files

**Steps:**
- [ ] Write failing VICE tests in `StrBufTest.kt` using `compileToPrgFile` with `stdlib/wolin/mem.kt` + `stdlib/wolin/strbuf.kt` + test source:
  - `attach`/`set`/`append` on a local/global buffer produces exact bytes + NUL, never writes past `cap`, including `cap` 0/1 and exact-fit cases.
  - `appendDec` formats 0, 9, 10, 255, 65535 without division; `appendHex` formats `0x00`, `0x0f`, `0x1234` with expected case/padding semantics.
  - `setBytes`/`appendBytes` on a slice view (`slice(buf, 3)`) uses the slice base correctly; truncation stops at capacity.
  - `truncateUtf8` does not split a 2/3-byte UTF-8 sequence; `byteAt` reads back written bytes.
- [ ] Run `./gradlew test --tests '*StrBufTest*'` — expect FAIL because `StrBuf` is missing.
- [ ] Implement `StrBuf` with dynamic views (or `peek`/`poke` fallback if the compiler rejects the `ubyte[]^(expr)` form; record the chosen form in the plan/PR). Avoid `uword` division in `appendDec`; use a `const val POW10` table or local subtraction loop.
- [ ] Add `StrBuf` API and link order to `reference/Stdlib.md`; add `wolin/strbuf.kt` to `STDLIB_ORDER`. Ensure `package wolin` imports work in both explicit CLI builds and `wolin-build` closures.
- [ ] Re-run `StrBufTest`; expect PASS. Run an existing stdlib test (`StringLibTest`) to confirm no regression.

### Task 11: Migrate duplicated buffer helpers in one app

**Files:**
- Modify: `examples/gui_os/app_files.kt` (replace local `setBufStr`/`appendBufStr`/`appendBufDec` with `StrBuf` where practical; keep status formatting output byte-identical)
- Modify: `examples/gui_os/build.sh` (link `stdlib/wolin/strbuf.kt` for apps that use it; add to `build_app`/specific app commands as needed)
- Test: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`, `examples/gui_os` VICE tests

**Steps:**
- [ ] Introduce an app-lifetime `StrBuf` or stack-local `StrBuf` attached to the target buffer for status/path formatting in `app_files.kt`; keep existing `sb.buf`/`sb.len` synchronization.
- [ ] Compare emitted formatting for root/IEC views, path editing, and selection status against the previous implementation (existing GUI/boot tests or a focused compile/run assertion).
- [ ] Run `GuiClientCompileTest` and `sh examples/gui_os/build.sh`; check image size and VICE files tests. Tick `GUI-L04` in `TODO.md`.

---

## GUI-L05 — Multi-value (tuple) returns and destructuring

Design gate (Task 12): the existing `uword`/`.lo`/`.hi` packing and `out` parameters are already compact. Implement L05 only if the spike confirms the restricted tuple ABI stays within a justified size budget (target: no more than +64 bytes per call site/function versus equivalent `uword` packing for a 2×ubyte test, measured in the VICE test artifact; if worse, record rejection and stop after Task 12).

Proposed source surface (Kotlin grammar already parses destructuring property declarations via `multiVariableDeclaration`):

```kotlin
fun read2(): (ubyte, ubyte) {
    return (n, flags)
}

fun main() {
    val (n, flags) = read2()
}
```

Restrictions:
- Tuple return types support 2–4 scalar elements (`byte/ubyte/word/uword/udword/dword/bool/float/string`); no struct/array/trait/function/own/Rc elements.
- Only free, non-inline functions; no methods, traits, lambdas, closures, function types, default-parameter tuple returns, or `out` interaction.
- Tuple literals only as the immediate `return` value of a tuple-returning function. Destructuring declarations only as `val/var (names...) = <call to tuple-returning function>`; no tuple assignment, nested destructuring, or tuple storage.
- ABI: hidden trailing `ptr %__tuple_out` parameter; LLVM return type is `void`; caller allocates a packed local temp (`alloca [size x i8]`), callee writes each component at field offsets, caller loads components into the named locals. No heap use; LLVM handles temporary layout.

### Task 12: Design spike and go/no-go record

**Files:**
- Create: `docs/superpowers/specs/2026-12-24-tuple-return-design.md`
- Modify: `TODO.md` (`GUI-L05` decision)

**Steps:**
- [ ] Write a short design note comparing the proposed sret tuple ABI with `out` parameters / packed `uword` for a 2×ubyte `read2()` function; include expected per-call byte cost and risks (function-call ABI, no inline, no function pointers).
- [ ] Prototype the minimal path (Task 13–15 can be started on a branch) or estimate from a hand-written LLVM/VICE microbenchmark; record the measured/estimated delta and go/no-go decision in the spec and `TODO.md`.
- [ ] If no-go: stop L05 implementation, leave the design note as the recorded resolution, and do not change the compiler. If go: continue with Tasks 13–15 keeping the measured budget in the final validation.

### Task 13: Grammar and AST support

**Files:**
- Modify: `src/main/antlr/KotlinParser.g4` (`tupleType`, `tupleLiteral`; keep `parenthesizedType`/`parenthesizedExpression` precedence unambiguous)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt` (`WolinType` tuple data; `TupleLit` expr; `DestructuringDecl` stmt or equivalent; tuple return type representation)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (build tuple types/literals; use existing `multiVariableDeclaration` to build destructuring decls instead of `unsupported("multiple variable declaration")` for local/global declarations only where permitted)
- Test: `src/test/kotlin/pl/qus/wolin/parser/TupleGrammarTest.kt` (new)

**Interfaces:**
- Grammar additions parse `(ubyte, ubyte)` in return type position and `(a, b)` in return expression position; `val (a, b) = f()` parses via existing `multiVariableDeclaration`.
- AST distinguishes `TupleType` from parenthesized single type and function type; tuple literals carry ordered expressions; destructuring decl carries ordered names/types/initializer.

**Steps:**
- [ ] Write parser tests: tuple return type, tuple literal inside `return`, destructuring `val (a, b) = f()`, nested parenthesized type `((ubyte))` unchanged, function type `(ubyte, ubyte) -> ubyte` still parses as function type, invalid tuple arity 0/1 rejected in type position, trailing comma rejected.
- [ ] Run `./gradlew test --tests '*TupleGrammarTest*'` — expect FAIL.
- [ ] Add grammar rules and AST nodes with copy handling; update AstBuilder to build them; use compiler errors to update every exhaustive `when` in the compiler after `./gradlew compileKotlin`.
- [ ] Run parser tests; expect PASS.

### Task 14: Tuple type checking and destructuring semantics

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Ownership.kt` only for new stmt/expr traversal
- Test: `src/test/kotlin/pl/qus/wolin/sema/TupleReturnTest.kt` (new)

**Interfaces:**
- `WolinType` tuple representation (e.g. `TypeKind.TUPLE` with ordered element types); `resolveType` validates 2–4 scalar elements and rejects tuple in parameters/fields/arrays/own/Rc/function types.
- `checkReturn` accepts `TupleLit` only when `currentReturnType` is tuple and arity/types match; `TupleLit` elsewhere is rejected.
- Destructuring declaration checks its initializer is a call/expression of tuple type with matching arity/types; each name gets a `DataSymbol` local with the component type and normal mutability/volatile restrictions (no fixed-address/const tuple locals initially).
- Reject tuple-returning functions marked `inline`, methods/trait methods, lambdas, and function values.

**Steps:**
- [ ] Write failing tests: valid tuple return/destructure; arity mismatch, element type mismatch, tuple literal outside return, destructuring non-tuple, tuple in parameter/field/array/own/Rc, inline/method/lambda rejection, name shadowing/duplicate destructuring names, `var` vs `val` component mutability.
- [ ] Run `./gradlew test --tests '*TupleReturnTest*'` — expect FAIL.
- [ ] Extend `TypeChecker` type validation, return checking, local/destructuring declaration checking, variable traversal helpers, and expression/statement ownership walkers; ensure `currentReturnType` and inline-return handling reject unsupported cases cleanly.
- [ ] Run tuple sema tests and existing `WhenTest`/`TypeCheckerTest`/`NamedEnumTest`; expect PASS.

### Task 15: Tuple ABI emission and VICE verification

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt` (`TUPLE` return → `Void`; hidden out param type)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (function params/emission, foreign declarations)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (tuple-returning call emission + temp allocation; reject non-destructuring uses)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (DestructuringDecl + ReturnStmt writing components to out ptr)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt` / `IrBuilder.kt` only as needed for tuple writes/loads
- Test: `src/test/kotlin/pl/qus/wolin/ir/TupleReturnIrTest.kt` (new)
- Test: `src/test/kotlin/pl/qus/wolin/it/TupleReturnRunTest.kt` (new)

**Interfaces:**
- Tuple-returning function IR: `define void @"..."(params..., ptr %__tuple_out)`; each component stored at its packed offset; `ret void` for all return sites (branch returns still terminate).
- Call emission allocates a local tuple temp (`alloca [N x i8]` or packed literal struct), passes its pointer as the trailing argument, and destructuring loads each component with the same offset/size arithmetic used by struct fields.
- Foreign declarations include the hidden pointer parameter; call sites in other modules match.
- Tuple temps are stack-only, naturally scoped to the declaration; no cleanup/drop needed (scalar/string components only).

**Steps:**
- [ ] Write failing IR tests for a `read2(): (ubyte, ubyte)` function, a tuple call in a destructuring declaration, multiple return sites (`if` branches), and cross-file call declaration; assert hidden `%__tuple_out`, packed offsets, `ret void`, and component loads.
- [ ] Run `./gradlew test --tests '*TupleReturnIrTest*'` — expect FAIL.
- [ ] Implement `TypeMapper`/`ModuleEmitter` hidden parameter + void return; implement `ReturnStmt` writes into out pointer; implement `DestructuringDecl` emission/call temp lowering; update `collectVarRefs`/foreign declaration helpers and any IR inlining/ownership walkers.
- [ ] Write `TupleReturnRunTest.kt` (VICE): returns `(ubyte, ubyte)` and `(uword, ubyte)`, verifies values and branch-return variants, and measures output binary size against the packed `uword` baseline; assert no compile regressions for non-tuple functions.
- [ ] Run `./gradlew test --tests '*TupleReturnIrTest*' --tests '*TupleReturnRunTest*'`; expect PASS and record the measured size delta against the Task 12 budget. If over budget, revisit/reject per Task 12 instead of widening the ABI.

### Task 16: Documentation, optional GUI wrapper, and final validation

**Files:**
- Modify: `reference/Functions.md`, `reference/Declarations.md`, `README.md` (only if tuple return is documented as a language feature)
- Optional modify: `stdlib/wolin/gui/syscalls.kt` or a GUI client file to add a tuple-returning `guiIecOpReadPair` wrapper and use it in one app (only after VICE size gate passes)
- Modify: `TODO.md` (tick completed items; keep L05 no-go note if rejected)

**Steps:**
- [ ] Document tuple return/destructuring restrictions and ABI in `reference/Functions.md`/`Declarations.md` if implemented; otherwise document the rejection rationale in the Task 12 spec and leave language docs unchanged.
- [ ] If implemented and size-qualified, add a tuple-returning wrapper around one existing packed `guiIecOpRead` call site in a GUI app; run `GuiClientCompileTest`, `BootScriptRunTest`, and `sh examples/gui_os/build.sh`; verify no image-budget regression.
- [ ] Run the full targeted regression for L01–L05:
  - `./gradlew test --tests 'pl.qus.wolin.sema.ConstTableTest' --tests 'pl.qus.wolin.ir.ConstTableIrTest' --tests 'pl.qus.wolin.sema.EnumWhenExhaustiveTest' --tests 'pl.qus.wolin.sema.NamedEnumTest' --tests 'pl.qus.wolin.sema.WhenTest' --tests 'pl.qus.wolin.sema.OverlayAnnotationTest' --tests 'pl.qus.wolin.ir.OverlayCallIrTest' --tests 'pl.qus.wolin.sema.TupleReturnTest' --tests 'pl.qus.wolin.ir.TupleReturnIrTest' --tests 'pl.qus.wolin.it.StrBufTest'`
  - VICE-only: `./gradlew test --tests '*ConstTableRunTest*' --tests '*GuiOverlayRunTest*' --tests '*TupleReturnRunTest*'` (report skipped tests if VICE is unavailable).
  - `./gradlew test --tests '*GuiClientCompileTest*' --tests '*OsGuiLinkerTest*' --tests '*BootScriptRunTest*'`
  - `sh examples/gui_os/build.sh` and verify all app images link within budget.
- [ ] Tick `GUI-L01`–`GUI-L05` (and `GUI-L01b` decision) in `TODO.md` only for completed, verified items; leave rejected/deferred items unchecked with the decision note.
