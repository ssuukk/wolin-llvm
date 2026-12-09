# Phase 3.1 — CPU Registers, Flags, and ROM Interop (Item 11)

Date: 2026-12-05. Status: approved for implementation.

## Intent

Close the remaining gaps in [AUDIT.md](../../../AUDIT.md) Item 11 so all C64 KERNAL / ROM routines can be declared and called directly from pure Wolin with full optimizer safety under `-O2` / `-flto`:

1. **`CPU.XY` / `CPU.AX` register-pair parameters** on fixed-address functions (so `setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)` works cleanly).
2. **`bool^CPU.C` Carry-flag parameter** on fixed-address functions (so dual-mode KERNAL routines `MEMBOT`, `MEMTOP`, `PLOT` select read vs. set atomically right before `jsr`).
3. **`out` parameters on fixed-address functions** (so multi-result KERNAL routines like `RDTIM` `(A, X, Y)` and `CHKIN`/`CHKOUT` `(A, Carry)` capture every output atomically inside the `jsr` wrapper before LLVM touches registers/flags).
4. **Local read-only `val` CPU register & flag bindings** (`val y: ubyte^CPU.Y`, `val w: uword^CPU.XY`, `val c: bool^CPU.C`, `val n: bool^CPU.N`, `val z: bool^CPU.Z`, `val v: bool^CPU.V`, `val i: bool^CPU.I`), captured immediately at the declaration point into a local `val` slot, plus `CPU.V` (`0x40`) flag support.

---

## Design

### 1. AST & Builder (`Ast.kt`, `AstBuilder.kt`)

* **`Ast.Param`:** Add `val isOut: Boolean = false`.
* **`AstBuilder.buildParam`:** Inspect `ctx.modifierList()` on `functionValueParameter`:
  * If empty: `isOut = false`.
  * Allow `OUT` (`varianceModifier` -> `OUT`), setting `isOut = true`.
  * Reject any other parameter modifier (e.g. `in`, `vararg`, `noinline`, `crossinline`) with `unsupported("parameter modifier ...")`.
* **`Ast.CpuRegister`:** Now supports single registers (`CPU.A`, `CPU.X`, `CPU.Y`), pairs (`CPU.AX`, `CPU.XY`), and flags (`CPU.C`, `CPU.I`, `CPU.N`, `CPU.Z`, `CPU.V`).

### 2. Semantic Analysis (`TypeChecker.kt`)

#### 2.1 Fixed-address function parameters & returns (`checkFixedAddressFunction`)
* **Input parameter (`!param.isOut`):**
  * Must carry a `CpuRegister` location.
  * Allowed `(type, location)` combinations:
    * `ubyte` + `CPU.A`, `CPU.X`, `CPU.Y` (claims that single register)
    * `uword` + `CPU.AX`, `CPU.XY` (claims both registers of the pair)
    * `bool` + `CPU.C` (claims the Carry flag)
  * Reject mismatched register/type (e.g. `word^CPU.XY`, `ubyte^CPU.XY`, `bool^CPU.A`) and reject duplicate register/flag claims across input parameters (`"Fixed address function ${fn.name} uses $reg for more than one parameter"`).
* **`out` parameter (`param.isOut`):**
  * Allowed **only** on fixed-address functions (`fn.fixedAddress != null`); reject on normal/external/method/trait functions with `"out parameters are only supported on fixed-address functions"`.
  * Allowed `(type, location)` combinations:
    * `ubyte` + `CPU.A`, `CPU.X`, `CPU.Y`
    * `uword` + `CPU.AX`, `CPU.XY`
    * `bool` + `CPU.C`, `CPU.N`, `CPU.Z`, `CPU.V`, or `null` (defaults to `CPU.C`, matching `bool` return)
  * Reject duplicate output claims across `out` parameters and the function's return location (`"Fixed address function ${fn.name} outputs $reg more than once"`). (An `out` parameter *may* reuse an input register, since inputs are read before `jsr` and outputs are captured after `jsr`.)
* **Call-site validation (`checkCallArgs` / `resolveOverload`):**
  * For every `param` with `param.isOut`:
    * The argument expression must be an assignable lvalue (`VarRef` to mutable `var`, `ArrayAccess`, or `MemberAccess`), validated via `rejectUpdate(argument, "pass to out parameter")` plus rejecting `CpuRegister` flag variables (`"Cannot pass CPU flag variable ... to out parameter"`).
    * Argument type must match `param.type` (`sameType(argType, param.type)`).
  * `Mangler.signatureTag` prefixes `out_` for `param.isOut` so `out` functions have distinct mangled names.

#### 2.2 Local read-only `val` CPU bindings (`rejectCpuRegisterVariable`)
* **Local `val` with `CpuRegister` (`isLocal == true && isVal == true`):**
  * Must **not** have an `=` initialiser (`"Read-only CPU register binding $name cannot have an initialiser"`).
  * Allowed `(type, location)`:
    * `ubyte` + `CPU.A`, `CPU.X`, `CPU.Y`
    * `uword` + `CPU.AX`, `CPU.XY`
    * `bool` + `CPU.C`, `CPU.I`, `CPU.N`, `CPU.Z`, `CPU.V`
  * Any other type/register combination throws a clear `SemaException`.
* **`var` or global declarations with `CpuRegister`:**
  * Keep existing rule: only `var` (and global `val`? reject global `val` on `CPU.*` since there is no capture point) `bool^CPU.C` and `bool^CPU.I` are permitted (`sei`/`cli`, `sec`/`clc`); `var` on `CPU.N`, `CPU.Z`, `CPU.V`, `CPU.A/X/Y/AX/XY` remains rejected.

### 3. IR Codegen (`CpuAccessors.kt`, `ExternalCalls.kt`, `ModuleEmitter.kt`, `StmtEmitter.kt`, `ExprEmitter.kt`)

#### 3.1 `CPU.V` support in `CpuAccessors.kt`
* Add `"CPU.V" -> 0x40` to `CpuAccessors.flagMask`.

#### 3.2 `val` local CPU bindings in `StmtEmitter.kt`
* Allocate a local stack slot (`localSlots`) for `LocalDecl` when `loc is CpuRegister && d.isVal`.
* In `emitLocalDecl`, when `loc is CpuRegister && d.isVal`:
  * Immediately read the register (`CpuAccessors.readRegister`), register pair (`CpuAccessors.readRegisterPair`), or flag (`CpuAccessors.flagRead`), store it into `localSlots[d]`, and bind `VarStorage.Local(slot, isVolatile = false)`.
  * Thus the value is captured right at the `val` statement and survives subsequent instructions.

#### 3.3 Unified `ExternalCalls.emitCall` & `ModuleEmitter.emitFixedFunction`
* **In-parameter splitting:**
  * `ubyte^CPU.A/X/Y` → single `(val, "CPU.A"|"CPU.X"|"CPU.Y")`.
  * `uword^CPU.AX/XY` → split `i16` into `lo = trunc i16 %p to i8` and `hi = trunc i16 (lshr i16 %p, 8) to i8`, feeding `(lo, lowReg)` and `(hi, highReg)` into `ExternalCalls`.
  * `bool^CPU.C` → handled in `emitFixedFunction` by branching on `%carry` (`condBranch(%carry, secBlock, clcBlock)`); `secBlock` emits `preInsn = "sec"` and `clcBlock` emits `preInsn = "clc"` immediately inside the `asm sideeffect` template right before `jsr $$<hex>`. (Note: any scratch `alloca` needed for Case 3 flag capture is placed in `entry` before the branch.)
* **Atomic multi-output capture (return value + `out` parameters):**
  * `ExternalCalls` accepts a structured list of requested outputs (`OutputSpec`: `Register(reg)` / `Pair(low, high)` / `Flag(reg)` for both return value and `out` params).
  * **No flag outputs:** `outputRegs` = all requested output registers + any tied input registers not already present.
  * **With flag outputs (`C`, `N`, `Z`, `V`):**
    * **Case 1 (`wantedRegs` empty):** `php\0Apla` captures `P` in `"a"`.
    * **Case 2 (free hardware register `freeReg` exists in `a, x, y` outside `wantedRegs`):**
      * `freeReg == "a"` → `php\0Apla` (`P` in `A`)
      * `freeReg == "x"` → `pha\0Aphp\0Apla\0Atax\0Apla` (`P` in `X`)
      * `freeReg == "y"` → `pha\0Aphp\0Apla\0Atay\0Apla` (`P` in `Y`)
    * **Case 3 (all 3 registers `a`, `x`, `y` are wanted outputs AND a flag is wanted):**
      * Pass pre-allocated `i8` scratch `alloca` via `"r"` at operand index `outputRegs.size + regArgs.size`:
        `php\0Apha\0Atya\0Apha\0Atxa\0Apha\0Atsx\0Alda $$0104,x\0Aldy #0\0Asta ($opIdx),y\0Apla\0Atax\0Apla\0Atay\0Apla\0Apla`
      * Load `P` from the scratch slot afterward.
    * In LLVM IR, each requested flag (`C=0x01`, `Z=0x02`, `V=0x40`, `N=0x80`) is extracted from the captured `P` byte via `and i8 %p, <mask>` + `icmp ne i8 ..., 0`.
  * In `emitFixedFunction`, each `out` parameter has LLVM type `ptr` and is written via `store volatile <ty> %captured, ptr %outPtr` before `ret`.
* **Call sites (`ExprEmitter.kt`):**
  * Extract `lvaluePtr(target: Expr): IrValue` shared by `emitAddrOf` and `emitCall` (for `out` arguments of `Symbol.FunSymbol`).

### 4. Standard Library (`stdlib/c64/kernal.wtk`) & Docs (`../../../reference/REFERENCE.md`)
* Update `stdlib/c64/kernal.wtk`:
  * `fun setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)`
  * `fun chkin^0xffc6(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A` (and 1-arg overload `fun chkin^0xffc6(lfn: ubyte^CPU.X): ubyte^CPU.A`)
  * `fun chkout^0xffc9(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A` (and 1-arg overload)
  * `fun membot^0xff9c(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY` (and 0-arg read overload? Wait: keep 0-arg or replace? Keeping `membot(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY` AND `membot(read: bool^CPU.C): uword^CPU.XY`? Actually `membot(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY` + `membot(): uword^CPU.XY` or `membot(read: bool^CPU.C, addr: uword^CPU.XY)` — let's check if anything in tests imports `c64.kernal.membot`: nothing does, and keeping 0-arg `membot`/`memtop`/`plot` with `read=true` via `sec` or as documented read-mode overloads won't break callers!)
  * `fun rdtim^0xffde(out lo: ubyte^CPU.Y): uword^CPU.AX` (plus 0-arg `rdtim^0xffde(): uword^CPU.AX` overload).
* Update `../../../reference/REFERENCE.md` sections `### CPU registers`, `### ROM calls`, and `## Diagnostics`.

## Review Focus

1. `uword^CPU.XY` and `uword^CPU.AX` parameters split low/high bytes into `(x, y)` / `(a, x)` and work with `setnam` / custom ROM routines in VICE.
2. `bool^CPU.C` parameters emit `sec`/`clc` immediately before `jsr` inside the same `asm sideeffect` block (dual-mode `PLOT`/`MEMBOT` read vs. set tested in VICE!).
3. `out` parameters on ROM calls capture `A`/`X`/`Y`/`AX`/`XY`/`C`/`N`/`Z`/`V` atomically inside the `jsr` wrapper (all 3 flag-capture cases verified in `mos-c64-clang` and VICE!).
4. Local `val x: T^CPU.*` bindings (including `CPU.N`, `CPU.Z`, `CPU.V`, `CPU.C`, `CPU.I`, `CPU.A/X/Y/AX/XY`) capture immediately into a stack slot, while `var` stays restricted to `CPU.C` and `CPU.I`.
