# Fixed-Address (KERNAL / ROM) Call Clobbers Implementation Plan

**Goal:** Teach LLVM-MOS that every fixed-address (`^0xADDR`) ROM/KERNAL call clobbers `A`, `X`, `Y`, `C`, `V`, and `memory`, and capture return values atomically inside the `jsr` inline assembly.

**Tech Stack:** Kotlin 21, hand-rolled LLVM-IR text, LLVM-MOS (`mos-c64-clang`), JUnit 5, VICE (`x64sc`).

**Spec:** `docs/superpowers/specs/2026-12-05-rom-call-clobbers-design.md`

---

### Task 1: Reject duplicate parameter registers in `TypeChecker`
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/FixedAddressFunctionTest.kt`

- [ ] **Step 1 (Red):** Add a failing test in `FixedAddressFunctionTest` for `fun f^0xff00(a: ubyte^CPU.A, b: ubyte^CPU.A)`.
- [ ] **Step 2 (Green):** Track seen parameter register names in `checkFixedAddressFunction` and throw `SemaException` on duplicates.
- [ ] **Step 3 (Verify):** Run `./gradlew test --tests pl.qus.wolin.sema.FixedAddressFunctionTest`.

### Task 2: Support `IrType.Struct` and unified clobber-aware `ExternalCalls` + `ModuleEmitter`
**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/IrType.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/IrBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExternalCalls.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/ExternalCallTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/RomCallTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/CpuRegisterTest.kt`

- [ ] **Step 1 (Red):** Update `ExternalCallTest`, `RomCallTest`, and `CpuRegisterTest` IR tests to expect tied outputs + `~{c},~{v},~{memory}` + direct return capture, and add tests for:
  - 0-arg void call (`~{a},~{x},~{y},~{c},~{v},~{memory}`)
  - 1-arg `A` call (`"=a,0,~{x},~{y},~{c},~{v},~{memory}"`)
  - 3-arg `A,Y,X` call (`"=a,=y,=x,0,1,2,~{c},~{v},~{memory}"`)
  - `ubyte^CPU.A` with `X` input (`"=a,=x,1,~{y},~{c},~{v},~{memory}"` + `extractvalue`)
  - `bool` (Carry) return (`jsr $$...\\0Aphp\\0Apla\\0Aand #1`, `"=a,..."`, `icmp ne i8 ..., 0`)
  - VICE integration test in `RomCallTest` where an `inline fun` ROM call (e.g., `setLfs` / `kopen` / `plot`) preserves caller variables and carry condition across the call.
- [ ] **Step 2 (Green):**
  - Add `IrType.Struct` to `IrType.kt` and handle it in `IrBuilder.zeroInit`.
  - Implement unified output/tied-input/clobber emission and result extraction in `ExternalCalls.kt`.
  - Wire `ModuleEmitter.emitFixedFunction` to pass `fn.retType?.kind` and `resultRegister` to `ExternalCalls.emitCall` and return the result directly.
- [ ] **Step 3 (Verify):** Run `ExternalCallTest`, `RomCallTest`, `CpuRegisterTest`, `InlineFunctionIrTest`, `StdlibTest`, and inspect `mos-c64-clang -O2 -S` on an example using `inline fun` KERNAL calls.

### Task 3: Documentation & full verification
**Files:**
- Modify: `../../../reference/REFERENCE.md`

- [ ] **Step 1:** Update `../../../reference/REFERENCE.md` ("ROM calls") to document register/flag/memory clobber protection.
- [ ] **Step 2:** Run full `./gradlew test` and `make`.
