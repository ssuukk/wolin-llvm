# Fixed-Address (KERNAL / ROM) Call Clobbers — Design

Date: 2026-12-05. Status: approved for implementation.

## Intent

Ensure LLVM-MOS (`mos-c64-clang`) knows that every fixed-address `jsr` call (`fun name^0xADDR(...)`) may trash hardware CPU registers (`A`, `X`, `Y`), tracked processor flags (`C`, `V`), and `memory` — even when the wrapper function is inlined under `-O2` / `-flto` or analyzed interprocedurally (IPRA).

## Background & Verified Backend Behavior

Previously, `ExternalCalls.emitCall` emitted only input register constraints (e.g. `"a,y,x"` or `""`) with no clobber constraints because early project notes assumed `mos-c64-clang` rejected clobber lists (confusing GCC `: "memory"` syntax with LLVM IR `~{...}` syntax).

Empirical verification against `mos-c64-clang` (LLVM-MOS 24.0.0git, `-fno-lto -O2 -S`) shows:

1. **Without clobbers:** When inlined into a caller, `mos-c64-clang` assumes unmentioned registers (`X`, `Y`, `A`), `C`/`V` flags, `memory`, and even **input-only registers** (`"a"`, `"x"`, `"y"`) are preserved across the `jsr` (e.g. reusing `%a` from `A` after `jsr $ffba` without reloading).
2. **`~{flags}` does NOT clobber Carry (`C`) in `llvm-mos`:** A caller holding an `icmp` result in Carry across `~{flags}` kept using `bcc` after `jsr` without saving Carry, whereas **`~{c},~{v}`** forced `mos-c64-clang` to spill/reload Carry across `jsr`.
3. **LLVM IR forbids listing an input register in `~{...}`:** Any register passed as an input (`"a"`, `"x"`, `"y"`) cannot also appear in `~{a}` / `~{x}` / `~{y}`. Instead, tying the input to a register output (`"=r"` + input `"0"`, `"1"`, …) informs LLVM that the register is overwritten, forcing callers to spill/reload live values in that register across the call.
4. **Atomic post-call return capture:** Emitting the `jsr` and capturing return registers (`ubyte^CPU.A/X/Y`, `uword^CPU.AX/XY`) or Carry (`bool` / `bool^CPU.C` via `php\0Apla\0Aand #1` into `"=a"`) in **one** `asm sideeffect` instruction eliminates the gap where LLVM could schedule instructions between `jsr` and a separate `CpuAccessors` read, and avoids extra `pha`/`pla` overhead on single-register returns.

## Design

### 1. Reject duplicate parameter registers (`TypeChecker.checkFixedAddressFunction`)
A fixed-address function cannot pass two different parameters in the same 6502 register. Reject duplicate `CPU.A`/`X`/`Y` parameter annotations with:
`"Fixed address function ${fn.name} uses ${register.name} for more than one parameter"`.

### 2. Support LLVM struct IR types (`IrType.Struct`)
Add `data class Struct(val fields: List<IrType>) : IrType` to `IrType.kt`, rendering `"{ ${fields.joinToString(", ") { it.llvmName() }} }"`, and handle it in `IrBuilder.zeroInit` (error, since aggregates are only unpacked via `extractvalue`).

### 3. Unified clobber-aware `ExternalCalls.emitCall` & `ModuleEmitter.emitFixedFunction`
`ExternalCalls.emitCall(b, target, args, retKind = null, resultRegister = null): IrValue?` builds one `asm sideeffect` call covering inputs, outputs, tied clobbered inputs, and remaining clobbers:

1. **Template:**
   - Default: `"jsr \$\$<hex4>"`.
   - When `retKind == TypeKind.BOOL`: `"jsr \$\$<hex4>\\0Aphp\\0Apla\\0Aand #1"` (immediately snapshots `P` bit 0 into `A`; no `pha`/`plp` preservation needed since `jsr` already clobbers `A` and flags).
2. **Output registers (`outputRegs`, ordered, distinct from `{a, x, y}`):**
   - Result register(s) come first:
     - `BOOL`: `"a"` (slot 0)
     - `UBYTE`: `resultRegister.constraintChar()` (slot 0)
     - `UWORD`: `"CPU.AX"` → `["a", "x"]`; `"CPU.XY"` → `["x", "y"]` (slots 0 = low, 1 = high)
   - Every input register from `args` not already in `outputRegs` is appended as a dummy tied output so LLVM knows it is overwritten by `jsr`.
3. **Input constraints:** Each input `(value, reg)` maps to `outputRegs.indexOf(reg.constraintChar()).toString()`.
4. **Clobbers:** Every register in `["a", "x", "y"]` not in `outputRegs` becomes `"~{r}"`, followed by `"~{c}"`, `"~{v}"`, `"~{memory}"`.
5. **Result unpacking:**
   - `outputRegs.isEmpty()`: `call void asm sideeffect ..., ...()`, returns `null`.
   - `outputRegs.size == 1`: `call i8 asm sideeffect ..., ...(...)`.
   - `outputRegs.size >= 2`: `call { i8, ... } asm sideeffect ..., ...(...)`, unpacking needed fields with `extractvalue`.
   - Return value produced for `emitFixedFunction`:
     - `null` (void): `null` (`b.ret(null)`).
     - `UBYTE`: the single `i8` output (index 0).
     - `UWORD`: `zext` index 0 (low) and index 1 (high) to `i16`, `shl` high by 8, `or`.
     - `BOOL`: `icmp ne i8 <index 0>, 0`.

### 4. Documentation
Update `../../../reference/REFERENCE.md` ("ROM calls") to note that fixed-address calls conservatively declare `A`, `X`, `Y`, `C`, `V`, and `memory` clobbers to LLVM.

## Verification

1. Sema unit test (`FixedAddressFunctionTest`): duplicate register parameter rejected.
2. IR unit & integration tests (`ExternalCallTest`, `RomCallTest`, `CpuRegisterTest`): verify tied outputs, remaining `~{a}/~{x}/~{y}`, `~{c},~{v},~{memory}`, and direct result extraction for void, `ubyte`, `uword`, and `bool` returns.
3. End-to-end VICE tests (`RomCallTest`, `CpuRegisterTest`, `StdlibTest`, plus new live-register / live-carry / inlined ROM call preservation test in `RomCallTest`): verify real 6502 execution preserves caller variables across inlined `inline fun` ROM calls.
4. Full `./gradlew test` and `make` (`examples/*.prg`).
