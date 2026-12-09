# Phase 2 — Memory Addressing, Placement & Timing Control Implementation Plan

**Goal:** Implement Phase 2 of `AUDIT.md` (Items 5–10 and 12): inline 6502 `asm` & CPU intrinsics, `naked interrupt fun` & linker profiles, `addrOf` & dynamic memory-attached declarations (`^expr` + stdlib `inline fun` `peek`/`poke`), flexible array view parameters (`T[]`) & `slice`, `@align`/`@section`/`@zeropage` & compact fixed-array init, and `incbin`.

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-05-phase2-memory-placement-timing-design.md`

---

### Task 1: Inline 6502 Assembly (`asm`) and CPU Intrinsics (`nop`, `brk`)

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`, `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt` (raw ASCII string extraction helper; `asm(...)` node building)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`AsmExpr`, `nop()`, `brk()`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/AsmTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/AsmIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/AsmItTest.kt`

**Steps:**
- [ ] **Step 1 (Red):** Write failing sema tests (`AsmTest`: rejects interpolated `${x}` in `asm`, validates argument counts), IR tests (`AsmIrTest`: verifies `"inc $$d019"` is raw ASCII without PETSCII case-swapping, emits `~{a},~{x},~{y},~{flags},~{memory}`, and `nop()` emits `"nop", ""()`), and VICE test (`AsmItTest`: `asm("lda #42\nsta $0400")` + `nop()`).
- [ ] **Step 2 (Green):**
  - Add `Ast.AsmExpr(template, constraints, args, type)` and `Ast.CpuIntrinsic(op, type)` (or represent `nop`/`brk` via `AsmExpr` / dedicated node).
  - Add `rawAsciiString(StringLiteralContext)` in `AstBuilder` preserving `LineStrRef` (`$d019`) as raw text and rejecting `LineStringExpression` (`${...}`).
  - Check `asm`, `nop`, `brk` in `TypeChecker.checkCall` (or built from `AstBuilder.buildCall`).
  - Emit LLVM inline asm in `ExprEmitter` (escaping `$` → `$$` in raw template mode, preserving `$0`/`$1` in constrained mode).
- [ ] **Step 3 (Verify):** Run `AsmTest`, `AsmIrTest`, `AsmItTest`.

---

### Task 2: `naked interrupt fun` and Custom Linker Profiles (`--linker-script`, `--all-ram`)

**Files:**
- Modify: `src/main/antlr/KotlinLexer.g4`, `src/main/antlr/KotlinParser.g4`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Create: `stdlib/link/c64-allram.ld`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/NakedIrqTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/NakedIrqIrTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/InterruptTest.kt`, `src/test/kotlin/pl/qus/wolin/it/CliTest.kt`

**Steps:**
- [ ] **Step 1 (Red):** Write failing sema tests (`naked fun` without `interrupt` rejected, `naked inline fun` rejected, `naked` as soft identifier accepted), IR tests (`naked interrupt fun` emits `attributes #0 = { naked }` with `asm "rti"` on `return`/fall-through and no save/restore prologue), and CLI test (`--linker-script`, `--all-ram`).
- [ ] **Step 2 (Green):**
  - Add `NAKED` / `Inside_NAKED` and soft-keyword `simpleIdentifier` entry in ANTLR grammars.
  - Add `FunDecl.isNaked`; parse in `AstBuilder.buildFunction`; validate in `TypeChecker`.
  - In `ModuleEmitter` / `StmtEmitter`, emit `naked` attribute and `rti` + `unreachable` for `return`/fall-through inside `naked interrupt fun`.
  - Add `stdlib/link/c64-allram.ld` and `--linker-script` / `-T` / `--all-ram` CLI flags in `Main.kt`.
- [ ] **Step 3 (Verify):** Run `NakedIrqTest`, `NakedIrqIrTest`, `InterruptTest`, `CliTest`, `UnsupportedTest`.

---

### Task 3: `addrOf(x)`, Local `^expr` Views, and Stdlib `peek`/`poke`

**Files:**
- Modify: `src/main/antlr/KotlinParser.g4` (`locationReference: literalConstant | userType | LPAREN expression RPAREN`)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`, `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Create: `stdlib/wolin/mem.wtk` (`inline fun` `peek`, `poke`, `peekWord`, `pokeWord`), modify `Makefile` if `STDLIB` needs `mem.wtk`
- Create: `src/test/kotlin/pl/qus/wolin/sema/AddressPointerTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/AddressPointerIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/AddressPointerItTest.kt`

**Steps:**
- [ ] **Step 1 (Red):** Write failing sema tests (rejecting `addrOf` on constants/params/CPU flags/literals, rejecting dynamic `^expr` on globals/fields, rejecting non-`uword` `^expr`), IR tests (`addrOf` emits `ptrtoint ptr ... to i16`, `var p: ubyte^addr` emits `inttoptr` + volatile load/store), and VICE tests (`addrOf` on array/struct/string, `var view: ubyte[8]^(base + 0x03f8)`, and stdlib `peek`/`poke`/`peekWord`/`pokeWord` inline functions).
- [ ] **Step 2 (Green):**
  - Add `AddrOf` and `DynamicAddress` AST nodes (no `PeekExpr`/`PokeExpr` intrinsics).
  - Extend `locationReference` in `KotlinParser.g4` and `AstBuilder.buildLocation`.
  - Type-check `addrOf` and local `DynamicAddress` in `TypeChecker` (plus `varRefs` / `collectLocalDecls` / `collectLabelNames` walkers).
  - Emit `AddrOf` and `VarStorage.Dynamic` in `StmtEmitter` / `ExprEmitter` (included in `isVolatileStorage`).
  - Add `stdlib/wolin/mem.wtk` defining `inline fun peek`, `poke`, `peekWord`, `pokeWord` using `^addr`.
- [ ] **Step 3 (Verify):** Run `AddressPointerTest`, `AddressPointerIrTest`, `AddressPointerItTest`.

---

### Task 4: Flexible Array View Parameters (`T[]`) and `slice(arr, offset)`

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`, `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/Types.kt`, `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/ArraySliceTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/ArraySliceIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/ArraySliceItTest.kt`

**Steps:**
- [ ] **Step 1 (Red):** Write failing sema tests (`ubyte[]` param accepts `ubyte[40]`, `ubyte[1000]^0x0400`, `ubyte[ubyte]`; rejects `var g: ubyte[]` global; `slice(arr, 40)` returns `ubyte[]`), IR tests, and VICE test (clearing a 40-byte screen row via `clearRow(slice(screen, 40), 40)`).
- [ ] **Step 2 (Green):**
  - Add `isSlice: Boolean = false` to `WolinType` and `SliceExpr` to `Ast`.
  - Update `AstBuilder.buildTypeReference` for empty `[]` (`T[]`).
  - Add `assignableTo` in `Types.kt` / `TypeChecker.kt` for `T[]` parameters/local views and overload resolution (`resolveOverload` prefers exact type before `T[]` view match).
  - Check `slice(arr, offset)` in `TypeChecker` and emit GEP in `ExprEmitter`; mark `VarStorage.Param` with `ARRAY` type as volatile in `isVolatileStorage`.
- [ ] **Step 3 (Verify):** Run `ArraySliceTest`, `ArraySliceIrTest`, `ArraySliceItTest`, `OverloadTest`.

---

### Task 5: `@align`, `@section`, `@zeropage`, and Compact Fixed-Array Init

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/PlacementTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/PlacementIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/PlacementItTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/ArrayInitIrTest.kt`

**Steps:**
- [ ] **Step 1 (Red):** Write failing sema tests (`@align(64)`, `@section(".bss.vic")`, `@zeropage` accepted on globals and `const val` arrays; invalid power-of-2, combined `@zeropage`+`@section`, fixed+`@align`, local/field placement, and `@Deprecated` rejected), IR tests (`align 64`, `section ".zp.bss"`, `section ".zp.data"`, `section ".zp.rodata"`, compact loop for `>4` element fixed-array init), and VICE/ELF test verifying ZP symbol address `< $0090` and `align 256` low byte `== 0`.
- [ ] **Step 2 (Green):**
  - Add `align: Int?`, `section: String?`, `isZeroPage: Boolean` to `GlobalDecl`.
  - Parse `@align`, `@section`, `@zeropage` in `AstBuilder` (keeping unknown annotations rejected via `unsupported("annotation")`).
  - Emit `, section "..."` and `, align N` in `ModuleEmitter.emitGlobals`.
  - Replace unrolled scalar stores for `> 4` constant elements in fixed-address array init (`GlobalInitEmitter` & `StmtEmitter`) with a `.rodata` constant + counted volatile copy loop.
- [ ] **Step 3 (Verify):** Run `PlacementTest`, `PlacementIrTest`, `PlacementItTest`, `ArrayInitIrTest`, `UnsupportedTest`.

---

### Task 6: Binary Asset Embedding (`incbin`) & Docs

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/driver/ProgramBuilder.kt`, `src/main/kotlin/pl/qus/wolin/driver/Main.kt` (`SourceFile.baseDir`)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `../../../reference/REFERENCE.md`, `README.md`, `AUDIT.md`
- Create: `src/test/kotlin/pl/qus/wolin/sema/IncbinTest.kt`, `src/test/kotlin/pl/qus/wolin/ir/IncbinIrTest.kt`, `src/test/kotlin/pl/qus/wolin/it/IncbinItTest.kt`

**Steps:**
- [ ] **Step 1 (Red):** Write failing tests for `incbin("test.bin")`, `incbin("test.bin", offset, length)`, `const val data: ubyte[] = incbin("test.bin")` (inferred length), missing file & out-of-bounds errors, IR `.rodata` emission, and VICE execution verifying exact raw bytes (including `0x61..0x7A` unmangled by PETSCII).
- [ ] **Step 2 (Green):**
  - Add `baseDir: Path? = null` to `SourceFile`, populated in `Main.kt` and passed to `AstBuilder`/`TypeChecker`.
  - Support `incbin(path[, offset[, length]])` in `AstBuilder` (raw ASCII path) and `TypeChecker` (loading bytes into `ConstValue.ArrayValue` and inferring `ubyte[]` length when omitted).
- [ ] **Step 3 (Docs & Full Verify):**
  - Update `../../../reference/REFERENCE.md` with thorough explanations, semantics, constraints, C64 rationale, and examples for all Phase 2 features:
    - `## Declarations` & `## Fixed addresses and hardware`: `addrOf(x)`, local `var x: T^expr`, and `@align(N)` / `@section("...")` / `@zeropage`.
    - `## Arrays` & `### Array initialisers`: `T[]` slice/view parameters, `slice(arr, offset)`, and `incbin(path[, offset[, length]])`.
    - `### Interrupts` & new `### Inline assembly and CPU intrinsics` subsection: `naked interrupt fun`, `asm(...)`, `nop()`, `brk()` (raw ASCII, `$hex` handling, clobber safety).
    - `## Standard library`: `wolin/mem.wtk` (`peek`, `poke`, `peekWord`, `pokeWord`) and `--linker-script` / `--all-ram` (`c64-allram.ld`).
    - `## Diagnostics`: full table of all new Phase 2 diagnostics.
  - Update `README.md` (CLI flags `--linker-script`, `--all-ram`, new stdlib file, language summary) and remove completed Phase 2 items from `AUDIT.md`.
  - Run `make` on all examples and run `./gradlew test` across the full suite.
