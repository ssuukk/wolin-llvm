# Wolin Compiler Ergonomics & 6502 Size Tooling Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. Nothing in this plan has been implemented yet.

**Goal:** Address seven compiler, linker, and diagnostic friction points discovered while implementing `app_sheet` (`SHEET`) and `stdlib/wolin/fixdec.kt` under `--os-gui-proc --wlib` and 8 KiB `.wlib` limits.

**Architecture:** Seven independent, incremental improvements grouped into three themes: (1) 6502 code-size control & diagnostics (`W-SZ01`, `W-SZ02`, `W-OVL01`), (2) semantic checks & type ergonomics (`W-DIAG01`, `W-TY01`, `W-PARAM01`), and (3) a size-gated language extension for tiny value structs (`W-VAL01`). Note: unary bitwise NOT (`~`) and `@overlay(N)` already exist in the compiler and are not duplicated here.

**Tech Stack:** Kotlin 2.2.10 / JVM 21, ANTLR4 grammar, `pl.qus.wolin.{ast,sema,ir,driver}`, LLVM-MOS (`mos-c64-clang`, `ld.lld`), JUnit 5, VICE (`x64sc`), Gradle (`./gradlew`).

## Global Constraints

- **Zero regressions on existing GUI OS budgets:** `GuiClientCompileTest`, `GuiClientToolkitRunTest`, `FixDec*`, `Sheet*`, `StrBufTest`, `ReuBank0LayoutTest`, and `bash examples/gui_os/build.sh` must stay green after every task.
- **No silent ABI breakage:** Existing `var T^` borrows, `out` fixed-address KERNAL signatures, and `.wlib` export tables remain backwards-compatible.
- **Emit textual LLVM IR only** (no LLVM C++ API).
- **Verify code-size claims against real `mos-c64-clang` `.map` files** — do not guess 6502 byte savings.

## Execution Order

Tasks 1–6 are independent and can be executed in order (`W-SZ01` → `W-SZ02` → `W-OVL01` → `W-DIAG01` → `W-TY01` → `W-PARAM01`). Task 7 (`W-VAL01`) is last and gated on an explicit code-size measurement before committing.

---

### Task 1 (`W-SZ01`): Suppress LLVM loop unrolling under `-Oz` and add `@noUnroll`

**Problem observed:** Under `-Oz`, LLVM-MOS still fully unrolled fixed-trip loops (`decDiv`'s `while (n < 8)` grew to 1,891 B; `StrBuf.appendDec`'s `while (i < 5)` grew to 842 B), forcing awkward `noinline` workarounds.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt` (pass unroll flag on `-Oz` builds)
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Linker.kt` (thread clang/LTO unroll option cleanly)
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`, `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (if `@noUnroll` loop/function metadata is added)
- Create: `src/test/kotlin/pl/qus/wolin/ir/NoUnrollIrTest.kt`
- Verify against: `examples/gui_os/build.sh` (`guikit.wlib`, `declib.wlib`, `app_sheet.prg`)

**Steps:**
- [ ] **Step 1: Benchmark clang `-Oz` unroll flags directly**
  Test which flag LLVM-MOS 23.2.0 honors during `-flto -Oz` (`-fno-unroll-loops`, `-Wl,-mllvm,-unroll-threshold=0`, `-mllvm -unroll-threshold=0`) against `declib.wlib` and `guikit.wlib`. Record exact byte deltas.
- [ ] **Step 2: Wire `-Oz` unroll suppression in `Main.kt` / `Linker.kt`**
  Pass the verified flag in `extraLinkArgs` when `optLevel == "-Oz"` (i.e. `--os-gui-kernel`, `--os-gui-proc`, `--os-gui-drv`, `--os-gui-lib`).
- [ ] **Step 3: Add optional `@noUnroll` annotation on functions/loops**
  Emit `!llvm.loop !N` with `!{!"llvm.loop.unroll.disable"}` on back-edge `br` instructions inside `@noUnroll`-annotated functions (or loops) so `-O2` programs can also opt out selectively.
- [ ] **Step 4: Add IR + size tests**
  Create `NoUnrollIrTest` asserting `!llvm.loop.unroll.disable` metadata is emitted and valid under `Linker.validate`; run `GuiClientCompileTest`, `FixDecRunTest`, and `StrBufTest`. Record before/after sizes of `guikit.wlib`, `declib.wlib`, and `app_sheet.prg`.

---

### Task 2 (`W-SZ02`): Built-in `--size-report` and automatic linker-overflow breakdown

**Problem observed:** Diagnosing `.wlib` / resident / `.ovlN` overflows required ad-hoc Python scripts to parse `<output>.map`.

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/driver/MapSizeReport.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt` (add `--size-report` CLI flag; also emit report to stderr on `ld.lld` failure when `.map` exists)
- Create: `src/test/kotlin/pl/qus/wolin/driver/MapSizeReportTest.kt`

**Interfaces:**
- `MapSizeReport.parse(mapText: String): SizeSummary` extracting `.text`, `.rodata`, `.data`, `.bss`, `.noinit`, `.reu_rodata`, `.ovl0`–`.ovl7`, `ext_len`, `__proc_load_end`, `__noinit_end`, and per-symbol sizes.
- `MapSizeReport.format(summary: SizeSummary, mode: BuildMode): String` showing section sizes, headroom against the active limit (`$9000`/`$A000`/`$C000`/`0x3F80`/`8192`), and top 10 resident/overlay symbols.

**Steps:**
- [ ] **Step 1: Write failing unit tests in `MapSizeReportTest.kt`**
  Cover a normal `--os-gui-proc --wlib` map, an overflowing `.wlib` map, and an overflowing `.ovlN` map.
- [ ] **Step 2: Implement `MapSizeReport.kt`**
  Parse `ld.lld` map columns cleanly with no external dependencies.
- [ ] **Step 3: Wire into `Main.kt`**
  Add `--size-report` to `usage()`, CLI arg parsing, post-link stdout output, and catch-block stderr output when `linker.link` throws and `<output>.map` was written.
- [ ] **Step 4: Run tests**
  `./gradlew test --tests '*MapSizeReportTest*' --tests '*GuiClientCompileTest*'` — expect PASS.

---

### Task 3 (`W-OVL01`): Collapse `@overlay(N)` / `@section(".ovlN")` cleanly in non-`--os-gui-proc` builds

**Problem observed:** Annotating functions with `@overlay(N)` broke plain C64 VICE unit tests (`SheetFormulaRunTest`, `SheetCsvRunTest`) because `Main.kt` required `procOvlEnter`/`procOvlLeave` and `c64.ld` has no `.ovlN` output sections, forcing `sheet_parse.kt` to be split into a separate file.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt` (pass `enableOverlays = osGuiProc` into `compileFilesWithExports` / `emitFiles`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt` (when `!enableOverlays`, ignore `fn.overlayId` and `.ovl0`–`.ovl7` section tags, emitting plain functions in `.text`)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt` (when `!enableOverlays`, emit direct calls without `__ovl_body` redirection)
- Create: `src/test/kotlin/pl/qus/wolin/ir/OverlayCollapseIrTest.kt`
- Modify: `reference/Multitasking OS.md` (document non-OS test collapse behavior)

**Steps:**
- [ ] **Step 1: Write failing IR/compile test in `OverlayCollapseIrTest.kt`**
  Compile a file containing `@overlay(1) fun foo()` and `@section(".ovl2") fun bar()` WITHOUT `--os-gui-proc` and WITHOUT `overlay.kt`; assert `rc == 0`, no `.ovl1`/`.ovl2` section attribute in emitted IR, no `procOvlEnter` calls, and successful VICE execution. Also assert `--os-gui-proc` WITHOUT `overlay.kt` still rejects with the existing diagnostic.
- [ ] **Step 2: Thread `enableOverlays: Boolean` from `Main.kt` through `emitFiles` / `ModuleEmitter` / `ExprEmitter`**
  When `!enableOverlays`, clear/skip `overlayId` and `.ovl[0-7]` section emission and bypass the `procOvlEnter`/`procOvlLeave` requirement check.
- [ ] **Step 3: Run tests**
  `./gradlew test --tests '*OverlayCollapseIrTest*' --tests '*OsGui*'` and `GuiClientCompileTest` — expect PASS.

---

### Task 4 (`W-DIAG01`): Reject non-zero initializers on `@section(".bss")` globals in sema

**Problem observed:** `@section(".bss") var iecDevice: ubyte = 8` passed sema and failed late in LLVM's assembler with `<unknown>:0: error: BSS section '.bss' cannot have non-zero bytes` (no file/line).

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (validate file-scope `GlobalDecl` when `section in setOf(".bss", ".zp.bss", ".noinit")`)
- Create: `src/test/kotlin/pl/qus/wolin/sema/BssSectionDiagnosticTest.kt`

**Steps:**
- [ ] **Step 1: Write failing sema tests in `BssSectionDiagnosticTest.kt`**
  - `@section(".bss") var x: ubyte = 0` → PASS
  - `@section(".bss") var ok: bool = false` → PASS
  - `@section(".bss") var a: ubyte[4]` (no initializer) → PASS
  - `@section(".bss") var x: ubyte = 8` → FAIL with `SemaException` naming `.bss` and carrying the declaration line
  - `@section(".bss") var s: ubyte[4] = [0, 1, 0, 0]` → FAIL with line number
  - `@section(".bss") var y: ubyte = compute()` → FAIL (runtime initializer not allowed in `.bss`, or allow only if explicitly zeroed? Reject non-zero constant initializers; clarify runtime init behavior)
- [ ] **Step 2: Implement check in `TypeChecker.kt`**
  Check resolved global initializer when `decl.section` is `.bss` / `.zp.bss` / `.noinit`: permit absent initializer or compile-time zero (`0`, `false`, `0.0`, `null`, all-zero array/struct); throw `SemaException` with `decl.line` otherwise.
- [ ] **Step 3: Run tests**
  `./gradlew test --tests '*BssSectionDiagnosticTest*' --tests '*GuiClientCompileTest*'` — verify zero false positives across stdlib and examples.

---

### Task 5 (`W-TY01`): Contextual expected-type propagation into `if`/`when` inside binary expressions

**Problem observed:** `var plainLen: word = (if (d.neg != 0) 1 else 0) + n.toUword().toWord()` failed with `Attempt reassign ubyte word` because `checkBinary` checked `left` with `expected = null`, defaulting `1`/`0` to `ubyte`.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`checkBinary(expr, expected)` + `isContextualExpr(e)` helper covering `IntLit`, `UnaryOp("-", IntLit)`, `IfExpr`, `WhenExpr`)
- Create: `src/test/kotlin/pl/qus/wolin/sema/ContextualBranchBinaryTest.kt`
- Modify: `reference/Statements and flow.md` or `reference/Types.md` (brief note)

**Steps:**
- [ ] **Step 1: Write failing sema + IR tests in `ContextualBranchBinaryTest.kt`**
  - `var w: word = (if (flag) 1 else 0) + otherWord` → PASS (`word`)
  - `var w: word = otherWord + (if (flag) 1 else 0)` → PASS (`word`)
  - `var w: word = (when (k) { 0 -> 1; else -> 2 }) + otherWord` → PASS (`word`)
  - `var u: uword = (if (flag) 1 else 0) + (if (flag2) 2 else 3)` → PASS (`uword`, using outer `expected`)
  - Mismatched concrete branch types `(if (flag) byteVar else 0) + wordVar` → still REJECTED (no implicit widening!).
- [ ] **Step 2: Update `checkBinary` in `TypeChecker.kt`**
  Thread `expected: WolinType?` into `checkBinary(expr, expected)`:
  - When one operand is a literal-backed `IfExpr`/`WhenExpr` (no concrete non-literal type yet) and the peer operand is non-contextual, type-check the peer first and pass its type as `expected` into the `IfExpr`/`WhenExpr`.
  - When both operands are contextual, pass `expected` into both.
  - Keep strict no-implicit-promotion rules intact for concrete typed variables.
- [ ] **Step 3: Run tests**
  `./gradlew test --tests '*ContextualBranchBinaryTest*' --tests '*IfExpr*' --tests '*WhenExpr*'` — expect PASS.

---

### Task 6 (`W-PARAM01`): Mutable scalar `var` / `out` parameters on ordinary functions

**Problem observed:** Helpers mutating a scalar cursor/exponent had to pass 1-element stack arrays (`var expA: word[1]`, `var pcRef: uword[1]`) because `var`/`out` parameters rejected scalars on ordinary functions even though `T^` pointer lowering already exists.

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (`validateParamModifiers`, `checkCallArgs`, `checkOutArgument`, overload/signature equality)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/TypeMapper.kt`, `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`, `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt` (pass scalar lvalue address as `ptr`, load/store through `VarStorage.Dynamic`)
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Mangler.kt` (verify mangling distinguishes `var`/`out` scalar vs by-value scalar if needed)
- Create: `src/test/kotlin/pl/qus/wolin/sema/MutableScalarParamTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/MutableScalarParamRunTest.kt`
- Modify: `reference/Functions.md`

**Interfaces:**
- `fun advance(var pos: uword, step: ubyte)` / `fun parseInt(s: ubyte[], out value: word): bool` accepted on ordinary functions and methods (rejected on `^0xADDR` fixed-address functions where CPU register `out` already applies).
- Call site requires a writable scalar lvalue (local `var`, global `var`, struct `var` field, or array element); rejects `val`, literals, and temporaries.
- Lowered to a 2-byte `ptr` parameter with zero copy; works inside `--wlib` exports and `@overlay(N)` thunks.

**Steps:**
- [ ] **Step 1: Write failing sema + VICE tests**
  Test `var` and `out` scalar parameters (`ubyte`, `word`, `uword`, `udword`, `bool`) passed from local `var`, global `var`, struct field, and array element; reject `val` and literals; verify recursion and `--wlib` export compatibility.
- [ ] **Step 2: Extend sema validation and call-site lvalue checking in `TypeChecker.kt`**
  Allow `isVar` and `isOut` on scalar types (keeping default values forbidden); reuse writable-lvalue validation from `var T^`.
- [ ] **Step 3: Lower scalar `var`/`out` params in IR emitters**
  Pass lvalue address (`ptr`) at call site (`prepareCallArg`), bind parameter to `VarStorage.Dynamic(ptr)` in callee body, and update `TypeMapper.irParam` and `Mangler`.
- [ ] **Step 4: Run tests and compare code size**
  Run `MutableScalarParamTest`, `MutableScalarParamRunTest`, and optionally refactor `fixdec.kt`'s `word[1]`/`udword[1]` arrays in a follow-up check to confirm `declib.wlib` shrinks or stays equal.

---

### Task 7 (`W-VAL01`, decision-gated): Opt-in small `value struct` assignment & return

**Problem observed:** Writing numeric code with 6-byte `struct Dec` required `decCopy(dst, src)` and explicit `var out: Dec` parameters everywhere.

**Decision gate:** Before committing to full implementation, measure the 6502 code-size impact on `declib.wlib` and `app_sheet.prg`. Because 6502 has no multi-byte register file and relies on soft-stack copying (`memcpy` or byte loops), naive by-value struct returns can increase code size and stack pressure. Accept only if `declib.wlib <= 8,192 B` and `app_sheet.prg` stays within its RAM/overlay limits.

**Files (if approved after prototype measurement):**
- Modify: `src/main/antlr/KotlinParser.g4` / `AstBuilder.kt` (optional `value struct` modifier, or explicit `structCopy(dst, src)` intrinsic if full by-value returns prove too costly)
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt` (enforce `size <= 8`, scalar-only fields, no `own`/`Rc`/arrays/traits)
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`, `ExprEmitter.kt`, `ModuleEmitter.kt` (emit fixed-size `llvm.memcpy` for assignment; hidden sret `ptr` for returns)
- Create: `src/test/kotlin/pl/qus/wolin/it/ValueStructRunTest.kt`
- Modify: `reference/Structs.md`

**Steps:**
- [ ] **Step 1: Decide scope via prototype measurement**
  Compare (A) `dst = src` assignment-only for scalar-only structs `<= 8 B` vs (B) full `value struct` with by-value returns (hidden sret `ptr`). Measure `declib.wlib` size for both.
- [ ] **Step 2: Implement the winning option with sema + IR + VICE tests**
  Enforce scalar-only, non-volatile, `size <= 8` constraints; test assignment, aliasing (`a = a`), return values (if Option B), and rejection of structs with `own`/`Rc`/arrays.
- [ ] **Step 3: Final regression sweep**
  Run `./gradlew test` and `bash examples/gui_os/build.sh` and record final sizes.
