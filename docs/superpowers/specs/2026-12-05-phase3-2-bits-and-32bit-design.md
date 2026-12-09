# Phase 3.2 — Bit Manipulation, Byte Splitting, and 32-Bit Integers (Items 13–15)

Date: 2026-12-05. Status: approved for implementation.

## Intent

Implement [AUDIT.md](../../../AUDIT.md) Items 13, 14, and 15 so low-level C64 code has full bit-level ergonomics and native 32-bit integer arithmetic without manual carry loops:

1. **Bitwise NOT (`~x` and `x.inv()`)** and **bit rotation (`rol(x[, n])` / `ror(x[, n])`)** (Item 13).
2. **`.lo` / `.hi` byte/word extraction** and **`uword(hi, lo)` / `udword(hi, lo)` construction** (Item 14).
3. **32-bit integers (`udword` / `dword`)** across types, literals, arithmetic, bitwise/shifts, comparisons, conversions (`.toUdword()`, `.toDword()`), arrays, structs, `const val` folding, and string interpolation (Item 15).

---

## Design

### 1. 32-Bit Integers: `udword` and `dword` (Item 15)

* **Type system (`Types.kt`):**
  * Add `TypeKind.UDWORD`, `TypeKind.DWORD`, and `Types.udword`, `Types.dword`.
  * Include both in `WolinType.isInteger` (and therefore `isBitwise`) and `sizeOf(t) == 4`.
  * Extend `smallestType(value: Long)`:
    * `0..255` → `ubyte`
    * `256..65535` → `uword`
    * `65536..4294967295L` → `udword`
    * `-128..-1` → `byte`
    * `-32768..-129` → `word`
    * `-2147483648L..-32769L` → `dword`
  * Extend `fits(value, type)` and `TypeChecker.fitsWidth(value, type)`:
    * `UDWORD`: `0L..4294967295L`
    * `DWORD`: `-2147483648L..2147483647L` (and `-2147483648L..4294967295L` for `fitsWidth` bitmasks).
* **Reserved names, types & conversions (`AstBuilder.kt`, `TypeChecker.kt`):**
  * Add `"udword"`, `"dword"` to `TypeChecker.RESERVED_NAMES` and `AstBuilder.baseType`.
  * Add `.toUdword()` and `.toDword()` to `AstBuilder.buildConversion`.
  * Update `TypeChecker.checkShiftCount`: width `32` for `UDWORD`/`DWORD`.
  * Update `ExprEmitter.emitConvert` to `zext`/`sext`/`trunc` uniformly across 8-, 16-, and 32-bit widths; include `UDWORD` in `isUnsigned`; handle width `32` in `emitBinary` shift masking; handle `UDWORD`/`DWORD` in `promoteIndex` (`trunc i32 to i16`) if used to index an array.
* **Constant folding & IR emission (`ConstOps.kt`, `ConstValue.kt`, `Mangler.kt`, `TypeMapper.kt`, `ModuleEmitter.kt`, `GlobalInitEmitter.kt`, `StmtEmitter.kt`, `ExprEmitter.kt`, `InterpRuntime.kt`):**
  * `ConstOps.width`: `32` for `UDWORD`/`DWORD`; `ConstOps.isSigned`: include `DWORD`; `ConstOps.evalConvert`: `mask(src, to)` works for all 8/16/32-bit pairs.
  * `ConstValue.IntValue.spelling` & `llvmName`: support width `32` and `"i32"`.
  * `Mangler.typeTag`: `"u32"` / `"i32"`.
  * `TypeMapper.ir`: `IrType.I32`; `ModuleEmitter.pointerType` / `ExprEmitter.fixedPtr`: `"i32*"` for `I32`/`UDWORD`/`DWORD`; `StmtEmitter` / `GlobalInitEmitter` fixed-address array store stride `4` for `I32`.
  * `InterpRuntime` & `TypeChecker.checkStringTemplate` & `ExprEmitter.emitStringTemplate`: add `__wolin_interp_append_udword` (max 10 chars) and `__wolin_interp_append_dword` (max 11 chars).

### 2. Bitwise NOT (`~` and `.inv()`) and Bit Rotation (`rol` / `ror`) (Item 13)

* **Grammar (`KotlinLexer.g4`, `KotlinParser.g4`):**
  * Add `TILDE: '~' ;` (`Inside_TILDE`, `StrExpr_TILDE`) and `| TILDE` to `prefixUnaryOperation`.
* **AST & Builder (`Ast.kt`, `AstBuilder.kt`):**
  * `buildPrefix`: map `TILDE` to `UnaryOp("~", operand, Types.unit, prefix = true)`.
  * `buildConversion` (dot-postfix chain): also accept `.inv()` (0 args, no type args, no trailing lambda, `.` operator) as `UnaryOp("~", receiver, Types.unit, prefix = true)`. Chained calls like `x.inv().toUword()` work automatically; `x.inv(1)` falls through to `MemberAccess` rejection (`Unsupported construct: member call inv`).
  * Add `Ast.RotateExpr(val left: Boolean, val value: Expr, val count: Expr?, override var type: WolinType) : Expr`.
  * In `AstBuilder.buildCall`: recognize `rol(x)` / `rol(x, n)` and `ror(x)` / `ror(x, n)` (1 or 2 arguments, no lambdas/typeArgs).
* **Sema & Constant Folding (`TypeChecker.kt`, `ConstFolder.kt`, `ConstOps.kt`):**
  * `checkUnary` (`"~"`): contextual literal uses `allowWidth = true` (so `val m: byte = ~0x01` or `var b: ubyte = ~1` works); non-literals must satisfy `type.isBitwise`.
  * `ConstOps.evalUnary` (`"~"`): `mask(it.bits.inv(), resultType)`.
  * `checkRotate`: `value` must satisfy `isBitwise` (contextual int literal allowed via `expected`); `count` (when present) must be an integer, checked with `checkShiftCount` when constant.
  * `ConstFolder`: fold `RotateExpr` using exact width rotation `(w shl c) or (w ushr (width - c))` (left) / `(w ushr c) or (w shl (width - c))` (right) masked to `width`.
* **IR Emission (`ExprEmitter.kt`):**
  * `UnaryOp("~")`: `xor <ty> %v, -1`.
  * `RotateExpr`: emit `@llvm.fshl.<ty>` / `@llvm.fshr.<ty>(%v, %v, %c)` (declaring each used intrinsic once per module; `c` defaults to `1`, or converts/extends/truncates `count` to `<ty>` and masks by `width - 1` when non-constant). Verified on `mos-c64-clang -O2`: `rol(b, 1)` lowers to `cmp #128; rol`, and dynamic/16/32-bit rotates compile and link cleanly.

### 3. `.lo` / `.hi` Extraction and `uword(hi, lo)` / `udword(hi, lo)` Joining (Item 14)

* **AST & Builder (`Ast.kt`, `AstBuilder.kt`):**
  * `.lo` and `.hi` parse as `MemberAccess(receiver, "lo"|"hi")` — no grammar change.
  * Add `Ast.JoinWordsExpr(val hi: Expr, val lo: Expr, val targetType: WolinType, override var type: WolinType) : Expr`.
  * In `AstBuilder.buildCall`: recognize `uword(hi, lo)` (`targetType = Types.uword`) and `udword(hi, lo)` (`targetType = Types.udword`) with 2 arguments, no lambdas/typeArgs.
* **Sema & Constant Folding (`TypeChecker.kt`, `ConstFolder.kt`):**
  * `checkMemberAccess`: if `expr.name == "lo" || expr.name == "hi"` and receiver is `uword`/`word` → result `Types.ubyte`; if receiver is `udword`/`dword` → result `Types.uword` (only after enum/struct checks — primitive integers have no struct fields).
  * `checkJoinWords`: for `uword(hi, lo)`, check both operands with expected `Types.ubyte` and require `UBYTE` → `Types.uword`; for `udword(hi, lo)`, check both operands with expected `Types.uword` and require `UWORD` → `Types.udword`.
  * `ConstFolder`: fold `MemberAccess` `.lo`/`.hi` on `ConstValue.IntValue` (width 16 or 32) and `JoinWordsExpr` on `ConstValue.IntValue`s so `const val` and global initialisers fold cleanly.
* **IR Emission (`ExprEmitter.kt`):**
  * `.lo`: `trunc <srcTy> %v to <dstTy>`.
  * `.hi`: `lshr <srcTy> %v, <halfWidth>` then `trunc <srcTy> ... to <dstTy>`.
  * `JoinWordsExpr`: `zext` both `hi` and `lo` to `i16`/`i32`, `shl` `hi` by `8`/`16`, `or`.

## Documentation & Audit Cleanup

* Remove Item 11 (completed in Phase 3.1) and Items 13–15 from [AUDIT.md](../../../AUDIT.md).
* Document `~` / `.inv()`, `rol` / `ror`, `.lo` / `.hi`, `uword(hi, lo)` / `udword(hi, lo)`, `udword` / `dword` (with `.toUdword()` / `.toDword()` and interpolation), and new diagnostics in [REFERENCE.md](../../../reference/REFERENCE.md).

## Review Focus

1. `udword`/`dword` arithmetic, comparisons, shifts, conversions, arrays, structs, constants, and string interpolation on 6502 (`UdwordTest` in sema/IR/VICE).
2. `~x`, `x.inv()`, `rol(x)`, `rol(x, n)`, `ror(x)`, `ror(x, n)` across 8/16/32-bit integers, constants, and runtime counts in VICE (`BitOpsTest`, `ConstTest`).
3. `.lo`, `.hi`, `uword(hi, lo)`, `udword(hi, lo)` across variables, expressions, and `const val`s in VICE (`ByteSplitJoinTest` / `BitOpsTest`).
