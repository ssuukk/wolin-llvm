	# Phase 2 — Memory Addressing, Placement & Timing Control

Date: 2026-12-05. Status: design / ready for implementation.

## Intent

Implement Phase 2 of [AUDIT.md](../../../AUDIT.md) (Items 5–10 and 12) so C64 programs can be written in pure Wolin without dropping down to external `--rust-archive` object files for cycle-exact raster code, dynamic memory/VIC bank switching, linker-managed placement, or binary assets:

1. **Inline 6502 assembly (`asm`) & CPU intrinsics** (`nop()`, `brk()`) — Item 10.
2. **Lightweight `naked interrupt fun` & custom linker profiles** (`--linker-script`, `--all-ram`) — Item 12.
3. **`addrOf(x)` & dynamic-address dereference** (`peek`/`poke`/`peekWord`/`pokeWord` and local `^expr` views) — Items 5, 6.
4. **Array slice/view parameters (`T[]`) & `slice(arr, offset)`** — Item 7.
5. **Alignment, section placement & zero-page allocation** (`@align`, `@section`, `@zeropage`, plus compact fixed-array init) — Item 8.
6. **Binary asset embedding (`incbin`)** — Item 9.

---

## Design

### 1. Inline 6502 Assembly (`asm`) and Intrinsics (Item 10)

- **Raw ASCII extraction (`AstBuilder`):** Wolin's normal `StringLit` converts characters via `PetsciiConverter`, which swaps ASCII case and transforms punctuation. An `asm(...)` call must instead extract **raw ASCII** directly from the ANTLR `StringLiteralContext`:
  - Decode standard backslash escapes (`\n`, `\t`, `\r`, `\\`, `\"`, `\'`, `\$`) to ASCII bytes.
  - Treat `LineStrRef` / `MultiLineStrRef` (such as `$d019` or `$ea` inside `asm("inc $d019")`) as literal text rather than variable interpolation, since `$` is the standard 6502 hex prefix.
  - Reject `${...}` (`LineStringExpression` / `MultiLineStringExpression`) with a `SemaException`: `"Inline asm must be a constant ASCII string literal"`.
- **AST & Checker (`Ast.kt`, `TypeChecker.kt`):**
  - Represent `asm` as `Ast.AsmExpr(template: String, constraints: String?, args: List<Expr>, override var type: WolinType)` (usable as a statement via `ExprStmt` or expression when returning a value).
  - **Simple form:** `asm("...")` (1 string argument) — type `unit`.
  - **Parameterized form:** `asm("...", "constraints", arg0, ...)` (2+ arguments; 2nd must be a constant ASCII string literal for LLVM constraints). If `constraints` contains an output (`=`), its type is taken from context (`ubyte` by default, or `uword` / `byte` / `word` when expected); otherwise `unit`.
  - **Intrinsics `nop()` and `brk()`:** Zero-argument built-ins returning `unit`, checked in `TypeChecker.checkCall`.
- **IR Emission (`ExprEmitter`):**
  - Simple `asm("...")`: escape `$` → `$$`, newlines → `\0A`, `"` → `\22`, `\` → `\\`. Emit:
    ```llvm
    call void asm sideeffect "<escaped>", "~{a},~{x},~{y},~{flags},~{memory}"()
    ```
    (Verified against `mos-c64-clang`: `~{a},~{x},~{y},~{flags},~{memory}` causes LLVM-MOS to spill/reload live `A`/`X`/`Y`/flags/memory across the `asm` block.)
  - Parameterized `asm("...", "constraints", args...)`: preserve `$0`, `$1`, … operand placeholders while escaping non-digit `$hex` as `$$hex`, and emit the user's constraints and typed arguments verbatim.
  - `nop()` emits `call void asm sideeffect "nop", ""()` (zero register clobbers for cycle-exact NOP slides).
  - `brk()` emits `call void asm sideeffect "brk", ""()`.

### 2. Naked Interrupt Handlers & Linker Profiles (Item 12)

- **Grammar (`KotlinLexer.g4`, `KotlinParser.g4`):**
  - Add `NAKED: 'naked' ;` and `Inside_NAKED: NAKED -> type(NAKED) ;`.
  - Add `| NAKED` to `functionModifier` and `simpleIdentifier` (soft keyword).
- **AST & Checker (`Ast.kt`, `AstBuilder.kt`, `TypeChecker.kt`):**
  - Add `val isNaked: Boolean = false` to `FunDecl`.
  - `AstBuilder.buildFunction` accepts `NAKED` on functions (all other unsupported modifiers remain rejected).
  - `TypeChecker.checkFunction` / `checkMethodSignature`:
    - Reject `naked` on non-interrupt functions: `"A naked function must be an interrupt handler: ${fn.name}"`.
    - Reject `naked` combined with `inline` or `external`, and reject `naked` on methods.
- **IR Emission (`ModuleEmitter`, `StmtEmitter`):**
  - A `naked interrupt fun` is emitted directly (no `"interrupt"` attribute and no trampoline) with `attributes = listOf("naked")`.
  - Inside a `naked` function (`StmtEmitter.isNaked = true`):
    - Plain `return` and end-of-body fall-through emit `call void asm sideeffect "rti", ""()` followed by `unreachable` (instead of `ret void`).
    - `return@<addr>` emits `ReturnAtEmitter` (`jmp $$<hex>; unreachable`) directly.
- **Linker scripts & CLI (`Main.kt`, `Linker.kt`, `stdlib/link/c64-allram.ld`):**
  - Add `--linker-script <file>` (and `-T <file>`) in `Main.kt`: forwards the given `.ld` file to `Linker.link`. Reject combining `--linker-script` with `--hires` or `--all-ram`.
  - Add `--all-ram` in `Main.kt` backed by `stdlib/link/c64-allram.ld`: maps `ram (rw) : ORIGIN = 0x0801, LENGTH = 0xF7FF`, `__stack = 0xFFF0` (or user-managed `$01` banking), leaving BASIC/KERNAL unmapped for all-RAM programs.

### 3. `addrOf(x)` and Dynamic-Address Access (Items 5 & 6)

- **`addrOf(x)` built-in:**
  - Parses as a normal `Call(VarRef("addrOf"), [arg])` — no grammar change.
  - Lowered/checked in `TypeChecker` to `Ast.AddrOf(target: Expr, override var type: WolinType = Types.uword)`:
    - Valid targets: globals, locals, arrays, strings (`VarRef` or `StringLit`), structs (`allowStruct = true`), `MemberAccess` (field or array/struct field), `ArrayAccess` (scalar or struct element), and function names (`FunSymbol`).
    - Rejected targets (throw `SemaException`):
      - Compile-time scalar `const` (`"Cannot take address of constant <name>"`).
      - Function parameter (`"Cannot take address of parameter <name>"` — SSA value, no memory slot).
      - `CPU.*` flag variable (`"Cannot take address of CPU register <name>"`).
      - Non-addressable expression (`"Cannot take address of expression"`).
  - **IR Emission (`ExprEmitter`):**
    - `VarRef` (scalar/array/string/struct/function): emit the underlying `ptr` (for `VarStorage.Global`: `@name`; `VarStorage.Local`: `slot.ptr`; `VarStorage.Fixed`: `fixedPtr(addr, I8)`; `FunSymbol`: `@"..."`) and emit `ptrtoint ptr <p> to i16`.
    - `StringLit`: `ptrtoint ptr @str_N to i16`.
    - `MemberAccess`: `ptrtoint ptr <memberAddress(e)> to i16`.
    - `ArrayAccess`: `ptrtoint ptr <arrayElementPtr(...)> to i16` (or `structElementPtr` / `traitElementPtr`).
- **Dynamic-address intrinsics (`peek`, `poke`, `peekWord`, `pokeWord`):**
  - Checked in `TypeChecker.checkCall` and represented as `Ast.PeekExpr(addr: Expr, override var type: WolinType)` / `Ast.PokeExpr(addr: Expr, value: Expr, override var type: WolinType = Types.unit)`:
    - `peek(addr: uword): ubyte` → `load volatile i8, ptr (inttoptr i16 %addr to ptr)`.
    - `poke(addr: uword, value: ubyte): unit` → `store volatile i8 %value, ptr (inttoptr i16 %addr to ptr)`.
    - `peekWord(addr: uword): uword` → `load volatile i16, ptr (inttoptr i16 %addr to ptr)`.
    - `pokeWord(addr: uword, value: uword): unit` → `store volatile i16 %value, ptr (inttoptr i16 %addr to ptr)`.
- **Local dynamic-address views (`var view: T^addrExpr`):**
  - Grammar (`KotlinParser.g4`): extend `locationReference` with `| LPAREN expression RPAREN` so both `var row: ubyte[40]^ptr` (existing `userType` rule) and `var sprPtrs: ubyte[8]^(screenBase + 0x03f8)` parse cleanly.
  - `Ast.DynamicAddress(val expr: Expr, val isArray: Boolean) : Location()`:
    - Allowed **only** on `LocalDecl` (rejected on globals and struct fields: `"Dynamic address is only allowed on local declarations"`).
    - `expr` must type-check to `uword`.
    - Cannot have an initialiser on a view? Actually allow optional initialiser just like fixed locals, or warn/allow writes through it.
    - `StmtEmitter` evaluates `expr` once at declaration into `%base = inttoptr i16 %addr to ptr`, binds `VarStorage.Dynamic(ptr = %base)` (no `alloca`), and `isVolatileStorage` returns `true` for `VarStorage.Dynamic` so hardware/banked accesses remain `volatile`.

### 4. Flexible Array View Parameters (`T[]`) and Sub-Slices (Item 7)

- **Type system (`Types.kt`, `AstBuilder.kt`):**
  - Add `val isSlice: Boolean = false` to `WolinType` (and preserve in `AstCopy.copyType`).
  - `AstBuilder.buildTypeReference`: when `arrayDeclaration` is empty (`T[]` — both `userType()` and `arrayLength()` are `null`), build `WolinType(TypeKind.ARRAY, elementType = base, indexType = Types.uword, count = null, isSlice = true)`.
  - `T[]` is permitted as a function/method parameter type (and local `val`/`var` initialised by `slice(...)` or another `T[]`, unless used as a `const` / global / struct field without `incbin`, which is rejected: `"Unsized array type T[] can only be a parameter or local view"`).
  - **Compatibility rule (`assignableTo(source, target)` in `Types.kt` / `TypeChecker.kt`):**
    - When `target.kind == TypeKind.ARRAY && target.isSlice`: matches any `source` with `source.kind == TypeKind.ARRAY` and `sameType(source.elementType, target.elementType)` (regardless of `source.indexType` or `source.count`!).
    - Everywhere else, `sameType` remains unchanged (exact `elementType`, `indexType`, `count`, and `!a.isSlice && !b.isSlice` unless both are slices).
  - Indexing a `T[]` accepts any integer (`ubyte`, `byte`, `uword`, `word`).
  - Reads/writes/inc-dec through a `T[]` parameter (`VarStorage.Param`) use `isVolatileStorage = true` conservatively (like `ThisRef`), so passing either RAM arrays or fixed-address hardware arrays (`screen^0x0400`) is optimizer-safe.
- **`slice(arr, offset)` built-in:**
  - `TypeChecker` checks `arr` has `TypeKind.ARRAY` (element type `E`) and `offset` has an integer type. Produces `Ast.SliceExpr(array: Expr, offset: Expr, override var type: WolinType)` with type `E[]` (`isSlice = true`).
  - `ExprEmitter` emits `base = emitArrayBase(arr)`, `idx = promoteIndex(emit(offset), offset.type)`, and `getelementptr <ety>, ptr %base, i16 %idx` (for struct arrays, element type is `[size x i8]`; for trait arrays, `[4 x i8]`).

### 5. `@align(N)`, `@section("...")`, `@zeropage`, and Compact Fixed-Array Init (Items 8)

- **Grammar:** Uses Kotlin's existing `annotations` rule (`@align(64)`, `@section(".bss.sprites")`, `@zeropage`) — no grammar change needed.
- **AST (`Ast.kt`) & Builder (`AstBuilder.kt`):**
  - Add `align: Int? = null`, `section: String? = null`, `isZeroPage: Boolean = false` to `GlobalDecl`.
  - In `AstBuilder.buildGlobal` (and `buildLocal` / `buildStruct`, rejecting placement annotations on locals and struct fields):
    - Recognise `align(N)`: `N` must be a positive integer literal power of 2 in `1..32768`.
    - Recognise `section("name")`: single raw ASCII string literal (non-empty, no control chars or `"`).
    - Recognise `zeropage` (no arguments): sets `isZeroPage = true`.
    - Reject any other annotation with `unsupported("annotation")`.
  - Reject placement annotations combined with:
    - Fixed address (`^0x...`): `"Placement annotation cannot be combined with a fixed address"`
    - Scalar `const`: `"Placement annotation cannot be used on a scalar const"` (valid on `const val` arrays!)
    - `@zeropage` + `@section`: `"@zeropage cannot be combined with @section"`
    - Placement annotation on a `LocalDecl` or struct field: `"Placement annotation is only allowed on globals"`.
- **IR Emission (`ModuleEmitter.kt`):**
  - For `@zeropage`, pick the LLVM-MOS section based on global kind:
    - `const` array (`constant`) → `".zp.rodata"`
    - `zeroinitializer` (or struct/array zeroinitializer) → `".zp.bss"`
    - non-zero static init → `".zp.data"`
    (Verified against `mos-c64-clang`: LLVM-MOS places these in `$0022..$008F`, initializes `.zp.data`/zeroes `.zp.bss` in crt0, and emits 2-byte zero-page instructions while keeping `ptr` uniform!)
  - Append `, section "<sec>"` and/or `, align <N>` to the global definition in `ModuleEmitter.emitGlobals`.
- **Compact fixed-address array init (`GlobalInitEmitter.kt`, `StmtEmitter.kt`):**
  - When a fixed-address array (global or local) has a constant/folded `ArrayValue` initialiser with `elements.size > 4` (and all elements are compile-time constants), emit a `private unnamed_addr constant [M x ty] [...]` in `.rodata` and a compact indexed loop in IR (`store volatile` per element) instead of `M` unrolled scalar `store volatile` instructions.

### 6. Binary Asset Embedding (`incbin`) (Item 9)

- **Source base directory (`ProgramBuilder.kt`, `Main.kt`):**
  - Add `val baseDir: Path? = null` to `SourceFile` (set to `input.toAbsolutePath().parent` in `Main.kt`, defaulting to current working directory when `null`).
  - Pass `baseDir` into `AstBuilder` (or `TypeChecker`).
- **`incbin(path[, offset[, length]])`:**
  - `path`: raw ASCII string literal (not PETSCII-converted!). Reject path traversal? Resolve relative to `baseDir` (or directly if absolute). Missing/unreadable file throws `SemaException("incbin file not found: $path", line)`.
  - Optional `offset: Int` (default `0`, must be `>= 0` and `<= fileSize`) and `length: Int` (default `fileSize - offset`, must be `>= 0` and `offset + length <= fileSize`).
  - Permitted as initialiser for:
    - `const val arr: ubyte[N] = incbin(...)` or `const val arr: ubyte[] = incbin(...)` (when `ubyte[]` is used with `incbin`, infer `count = bytes.size` and `indexType = if (bytes.size <= 256) Types.ubyte else Types.uword`).
    - `var arr: ubyte[...] = incbin(...)` (RAM array or fixed-address array `^0x...`).
  - Validates element type is `ubyte` and `bytes.size <= arrayLength(type)`.
  - Converts bytes directly to `ConstValue.ArrayValue` (so `ModuleEmitter` emits static `.rodata`/`.data` `[N x i8] c"..."` or `[i8 ..., ...]` and fixed-address arrays use the compact loop copy!).

---

## Documentation (`../../../reference/REFERENCE.md`)

Every Phase 2 feature must be thoroughly explained—with syntax, semantics, C64 rationale, restrictions, and runnable examples—in the corresponding sections of `../../../reference/REFERENCE.md`:

- **`## Declarations` & `## Fixed addresses and hardware`:**
  - `addrOf(x)` (`uword` address of arrays, strings, structs, globals, locals, functions; why constants, parameters, and `CPU.*` flags are rejected).
  - Local dynamic memory-attached declarations (`var p: T^expr` / `var row: ubyte[40]^(base + off)`): single evaluation at declaration, `uword` requirement, local-only restriction, and guaranteed `volatile` accesses.
  - Placement annotations (`@align(N)`, `@section("...")`, `@zeropage`): C64 VIC-II / 256-byte page alignment / ZP (`$0022..$008F`) usage, `.zp.data`/`.zp.bss`/`.zp.rodata` mapping, and invalid combinations.
- **`## Arrays` & `### Array initialisers`:**
  - Flexible array view parameters (`T[]`) and `slice(arr, offset)` sub-slices: compatibility rules, restriction to parameters/local views, and `volatile` safety for hardware views.
  - Binary asset embedding (`incbin(path[, offset[, length]])`): raw byte loading (bypassing PETSCII conversion), source-relative paths, and inferred `ubyte[]` sizing.
- **`### Interrupts` & `## Inline assembly and CPU intrinsics` (new subsection):**
  - `naked interrupt fun`: zero-overhead handler rules, `rti` on plain `return`/fall-through, `return@<addr>` direct exit, and trade-offs vs standard `interrupt fun`.
  - `asm("...")`, `asm("...", "constraints", args...)`, `nop()`, `brk()`: raw ASCII template rules (no PETSCII conversion), `$hex` syntax vs `$0` operand placeholders, and default `A`/`X`/`Y`/flags/memory clobber protection.
- **`## Standard library`:**
  - Document `stdlib/wolin/mem.wtk` (`peek`, `poke`, `peekWord`, `pokeWord`) and the `--linker-script` / `--all-ram` (`c64-allram.ld`) CLI memory profiles.
- **`## Diagnostics`:**
  - Add every new diagnostic message and cause to the diagnostics table.

---

## Diagnostics (new)

| Message | Cause |
|---|---|
| `Inline asm must be a constant ASCII string literal` | interpolated/non-literal template or constraint in `asm(...)` |
| `A naked function must be an interrupt handler: X` | `naked` on a non-`interrupt` function |
| `A naked function cannot be inline: X` | `naked inline fun` |
| `An external function cannot be naked: X` | `naked external fun` |
| `Method X cannot be naked` | `naked` on a struct/trait method |
| `Cannot take address of constant X` / `parameter X` / `CPU register X` / `expression` | invalid `addrOf(...)` operand |
| `Dynamic address is only allowed on local declarations` | `^expr` on a global or struct field |
| `Dynamic address must be uword, not X` | non-`uword` expression in local `^expr` |
| `Unsized array type T[] can only be a parameter or local view` | `T[]` in global/field/return position (without `incbin`) |
| `Placement annotation is only allowed on globals` | `@align`/`@section`/`@zeropage` on local or struct field |
| `Placement annotation cannot be combined with a fixed address` | `@align`/`@section`/`@zeropage` on `^0x...` |
| `Placement annotation cannot be used on a scalar const` | `@align`/`@section`/`@zeropage` on scalar `const val` |
| `@zeropage cannot be combined with @section` | `@zeropage` and `@section(...)` together |
| `@align requires a power-of-two integer in 1..32768` | invalid `@align` argument |
| `incbin file not found: <path>` / `incbin offset/length out of bounds` | missing file or bad slice bounds in `incbin(...)` |

---

## Review Focus

1. `asm("nop")` / `asm("inc $d019")` emits raw ASCII (no PETSCII mangling!) and preserves live registers/memory via `~{a},~{x},~{y},~{flags},~{memory}`; `nop()` emits bare `nop`.
2. `naked interrupt fun` emits `naked` with `rti` on plain `return`/fall-through and zero save/restore overhead; `--linker-script` and `--all-ram` link cleanly.
3. `addrOf(x)` works for arrays, strings, structs, globals, locals, and functions, and rejects constants/parameters/CPU flags; `peek`/`poke`/`peekWord`/`pokeWord` and local `var v: T^expr` read/write dynamic addresses on 6502.
4. `T[]` parameters accept any `T[...]` array (fixed or RAM) and `slice(arr, off)` offsets cleanly.
5. `@align(64)` / `@align(256)`, `@section(...)`, and `@zeropage` place globals in the expected ELF addresses/sections (verified via `llvm-nm` / `mos-c64-clang` and VICE); large fixed-address array init emits a loop instead of unrolled stores.
6. `incbin(...)` embeds binary bytes into `const val`, RAM `var`, and fixed-address arrays (`^0x...`) without touching PETSCII conversion.
