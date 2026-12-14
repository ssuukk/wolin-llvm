# Default Parameter Values and Named Arguments — Design

**Status:** approved by user.
**Date:** 2026-12-14.
**Scope:** Kotlin-style default parameter values and named arguments across free functions, methods, traits, generics, inline functions, ROM functions, and external functions; plus stdlib consolidation and debloating.

---

## 1. Intent

Today Wolin's ANTLR Kotlin grammar already parses `param: T = expr` on `functionValueParameter` and `name = expr` on `valueArgument`, but `AstBuilder` silently ignores both:

- Every optional parameter variation forces a separate forwarding overload (e.g., `File.open` has 4 overloads; `HttpClient` has 7 redundant `addHeader`/`appendBody`/`appendBodyString` methods; `c64.kernal` duplicates `membot`/`memtop`/`plot`; `c64.io` duplicates `writeCrLf` alongside `writeLine`).
- Callers of `wolin.string` functions must repeatedly pass boilerplate `0xffff` for `maxLen` on `string` arguments, and callers of `hiresInit`, `setTurbo`, `println`, and `printAt` must always supply every trailing parameter.

This feature adds **default parameter values** and **named arguments** with zero runtime ABI or vtable overhead on 6502 (LLVM-MOS) by expanding omitted defaults and reordering named arguments at the call site.

---

## 2. Goals

- Support default parameter values (`param: Type = expr`) on:
  - free functions (ordinary, `inline`, `noinline`, generic `fun <T>`, fixed-address ROM functions, `external fun`);
  - inherent `impl Struct` methods;
  - `trait` methods (inherited by all `impl Struct : Trait` overrides and default bodies, for both concrete and dynamic trait calls).
- Support general expressions as default values: literals, `const val`s, enum entries, globals (including `private`/`internal` declarations in the declaring file), function/method calls, struct/trait coercions, lambdas, `if`/`when` expressions, and references to **earlier parameters** (`fun f(a: ubyte, b: ubyte = a + 1)`), plus `this` in inherent `impl Struct` methods.
- Support Kotlin-style **named arguments** at call sites (`f(1, c = true, b = 2)`), including skipping non-trailing defaults and combining named arguments with trailing lambdas (`f(count = 3) { ... }`).
- Preserve Wolin's mangling scheme, vtable layout, ROM call ABI, and zero-overhead calling convention (no `$default` bitmask wrapper functions).
- Debloat `stdlib/` by consolidating redundant overloads/wrappers and adding ergonomic defaults, updating examples, tests, and `reference/` docs, and measuring before/after `.prg` sizes.

---

## 3. Non-goals

- **No defaults or named arguments on function-typed values / `uword` indirect calls.** Function types `(T, U) -> R` carry no parameter names or defaults; calling one with named arguments is rejected.
- **No spread operator (`*arr`).** Parsed by the Kotlin grammar; now explicitly rejected as `Unsupported construct: spread operator`.
- **No defaults on `out`, `var` (mutable struct), or `T^` (borrowed view) parameters.** Rejected with clear diagnostics.
- **No defaults on overriding `impl Struct : Trait` methods.** Overriding methods inherit their trait's defaults; specifying a default in a trait `impl` is rejected (Kotlin rule).
- **No `this` inside `trait` method parameter defaults.** Traits have no concrete struct layout at signature-checking time.
- **No named arguments on compiler intrinsics** (`addrOf`, `slice`, `strBytes`, `incbin`, `rol`, `ror`, `uword`, `udword`, `defer`, `freeClosure`, `sizeOf`, `asm`, `nop`, `brk`).
- **No positional argument after a named argument** inside parentheses (trailing lambda outside parentheses is allowed and binds to the last parameter).

---

## 4. Semantics

### 4.1 Parameter default declarations

1. Any parameter (not necessarily trailing) may specify `= expr`.
2. Forbidden parameter kinds:
   - `out` parameter: `out parameter <name> cannot have a default value`
   - `var` struct parameter: `var parameter <name> cannot have a default value`
   - borrowed view `T^` parameter: `Borrowed view parameter <name> cannot have a default value`
   - overriding method in `impl Struct : Trait`: `An overriding trait impl method cannot specify default parameter values`
3. **Scope & typing of default expressions:**
   - Checked **once at declaration time** in the **declaring file's scope** (so `private`/`internal` constants, globals, and helpers of the declaring file are accessible regardless of the caller's package, and even uncalled functions are validated).
   - For a function/method with parameters `p_0, ..., p_{n-1}`, the default expression of `p_j` is checked with `p_0, ..., p_{j-1}` in scope (`lambdaDepth = 1`, `isParam = true`), and NOT `p_j` or later parameters (preventing self-reference and forward parameter reference).
   - In an inherent `impl Struct` method, `this` is in scope (typed as `Struct`). In a `trait` method, `this` is not in scope.
   - Contextual typing applies: `checkExpr(defaultExpr, param.type, allowStruct = ...)`. Struct-to-trait and subtrait-to-supertrait coercions are supported and recorded on `Param.defaultTraitTarget`.
   - `return`, `return@`, `break`, `continue` are forbidden inside default expressions (no enclosing function return/loop target at default-evaluation time).
   - For generic functions `fun <T> f(x: T, n: ubyte = sizeOf<T>())`, default expressions are preserved across `substituteFunDecl` and checked when the template is monomorphised.
4. **Traits and trait hierarchies:**
   - A trait method may declare defaults.
   - When an `impl Struct : Trait` inherits a default body or provides an override, the resulting `FunDecl` records `defaultSourceDecl = traitMethod` (and `defaultSourceOwnerFile`) so both dynamic `traitVal.m(...)` and static `structVal.m(...)` calls inherit the trait's default expressions and parameter names for evaluating earlier-parameter references.
   - In `mergeTraitSlots`, if two ancestor traits provide different defaults for the same merged slot without conflict resolution, reject with a clear diagnostic.

### 4.2 Call-site argument binding & named arguments

Given a `Call` with `args` (length `N`), `argNames` (length `N`, `null` for positional/trailing lambda), and `trailingLambdaCount`:

1. **Syntax checks:**
   - Spread operator `*` in any `valueArgument` is rejected in `AstBuilder`.
   - Inside `(...)` (indices `0 until (N - trailingLambdaCount)`), once a named argument appears (`argNames[i] != null`), any subsequent in-parens positional argument (`argNames[j] == null`) is rejected: `Positional argument is not allowed after a named argument`.
   - Named arguments on compiler intrinsics, `uword` indirect calls, or `(T) -> R` function-value calls are rejected.
2. **Binding against a candidate `params` list:**
   - In-parens positional arguments `0 until firstNamed` bind to parameter indices `0 until firstNamed` (fails if `firstNamed > params.size`).
   - Each named argument `(argName, expr)` finds `p = params.indexOfFirst { it.name == argName }`:
     - If not found: `No parameter named '<argName>' in function <name>`.
     - If `p` is already bound: `Argument for parameter '<argName>' is already passed`.
   - Trailing lambdas (`trailingLambdaCount`):
     - If `trailingLambdaCount == 1`: binds to `params.lastIndex` (fails if `params.isEmpty()` or `params.lastIndex` is already bound).
     - If `trailingLambdaCount > 1`: binds positionally from `params.size - trailingLambdaCount` to `params.lastIndex`.
   - Every unbound parameter index `k` must have `effectiveDefault(k) != null`; otherwise fails (`No value passed for parameter '<params[k].name>'`).
3. **Evaluation order (Kotlin semantics):**
   - Receiver (for method calls) is evaluated first.
   - Explicitly provided arguments are evaluated once in **call-site left-to-right order**, storing their values into per-parameter slots.
   - Omitted defaulted parameters are evaluated in **parameter declaration order** (`0 until params.size`), with earlier parameters (whether explicitly passed or defaulted) bound in scope so `b = a + 1` reads the already-evaluated value of `a` without re-evaluating the caller's argument expression.

### 4.3 Overload resolution

1. Filter candidates to those where `bindCallArguments` succeeds (`viable`).
   - If `viable.isEmpty()`:
     - If `candidates.size == 1`, report the specific binding error (or existing `Function <name> expects <k> arguments but got <n>` when no named args and no defaults exist on the candidate, preserving all existing test error messages!).
     - Otherwise throw `No matching overload for call to <name>` (or `No overload of <name> takes <n> arguments` when no named args were used).
2. If `viable.size == 1`:
   - Check the bound arguments directly with full contextual typing (`checkCallArgs`), populate `expr.argMapping`, `expr.defaultArgs`, `expr.defaultOwnerPrefix`, `expr.defaultParamNames`, `expr.argTraitTargets`, and propagate interrupt/heap call edges from used defaults.
3. If `viable.size > 1`:
   - Pre-check each non-lambda call argument once with `expected = null` (`allowStruct` if any viable candidate binds that arg to a struct/trait param).
   - **Pass 1 (Exact match):** keep viable candidates where every explicit argument exact-matches its bound parameter.
     - If >1 match, narrow to candidates that use **0 default arguments** (`missingDefaults.isEmpty()`).
     - If 1 remains -> select it; if >1 -> `Ambiguous overload for call to <name>`.
   - **Pass 2 (Contextual match, when Pass 1 found 0):** keep viable candidates where every explicit argument contextually matches its bound parameter (int literal fit, struct-to-trait coercion, fixed-array-to-slice, lambda arity).
     - If >1 match, narrow to candidates using **0 default arguments**.
     - If 1 remains -> select it; if >1 -> `Ambiguous overload for call to <name>`.
     - If 0 -> `No matching overload for call to <name>(<types>)`.
4. **Mangling (`Mangler.kt`):** unchanged. Every function/method still has one mangled symbol carrying its full parameter signature.

---

## 5. Lowering & IR Emission

### 5.1 AST additions

- `Ast.Param`:
  - `val defaultValue: Expr? = null`
  - `var defaultTraitTarget: WolinType? = null`
- `Ast.FunDecl`:
  - `var defaultSourceDecl: FunDecl? = null` (for trait impl methods inheriting defaults from their trait declaration)
- `Ast.Call`:
  - `val argNames: List<String?> = emptyList()`
  - `val trailingLambdaCount: Int = 0`
  - `var argMapping: List<Int>? = null` (syntactic arg index -> parameter index)
  - `var defaultArgs: List<Pair<Int, Expr>> = emptyList()` (omitted param index -> checked default expr, in ascending param order)
  - `var defaultOwnerPrefix: String = ""` (mangled prefix of the file owning the default expressions)
  - `var defaultParamNames: List<String> = emptyList()` (parameter names used inside the default expressions)

### 5.2 IR Emission

- **`StmtEmitter.SlotFrame`:** add `defaultChildren: MutableMap<Call, SlotFrame>` so every call site gets its own allocas for trait cells / closures / string templates created inside its default expressions (even for nested calls like `f(f())`). Guard `allocateFrameSlots` against cyclic defaults with `activeDefaultFuns`.
- **`ExprEmitter.emitCall` (and `emitInlinedHigherOrderCall`):**
  1. Emit receiver (if method/trait call).
  2. Emit each explicit `e.args[i]` in source order into `slotValues[paramIdx]`, passing `paramIdx` to `emitCallArg` so `argTraitTargets[paramIdx]` is used.
  3. If `e.defaultArgs.isNotEmpty()`:
     - Snapshot `stmt` state (`vars`, `thisValue`, `currentModulePrefix`, `activeSlotFrame`).
     - Reset `vars` to globals and push parameter bindings for all `slotValues` already computed, using `e.defaultParamNames[k]`.
     - Bind `stmt.thisValue = receiverPtr` (for inherent struct method calls; `null` otherwise).
     - Set `stmt.currentModulePrefix = e.defaultOwnerPrefix.ifEmpty { callerPrefix }`.
     - Set `stmt.activeSlotFrame = callerSlotFrame.defaultChildren[e] ?: callerSlotFrame`.
     - For each `(paramIdx, defExpr)` in `e.defaultArgs` (ascending `paramIdx`):
       - Emit `val v = emitCallArg(e, paramIdx, defExpr, isOut = false, isBorrow = false)` (and handle inlined lambda defaults in `emitInlinedHigherOrderCall`).
       - Store `slotValues[paramIdx] = v` and declare `e.defaultParamNames[paramIdx]` in `stmt.vars` so subsequent defaults can read it.
     - Restore `stmt` state.
  4. Assemble arguments in parameter order `0 until totalParams` and emit the call as before.
- **`ModuleEmitter`:**
  - `collectVarRefs`: on `is Call`, also walk `expr.defaultArgs` with `expr.defaultOwnerPrefix.ifEmpty { ownerPrefix }` (with a visited set so cyclic defaults don't loop) so `emitForeignGlobals` and `emitForeignDeclarations` automatically declare cross-file globals/functions used inside default expressions.
  - `usesStackExpr` / `containsReturnInExpr`: also walk `e.defaultArgs` (guarded against cycles).
- **`TypeChecker.checkInterruptHeapSafety`:**
  - At every call site using defaults, walk the used `defaultArgs` to record `callEdges` and propagate `closureHeapUsers`/`freeClosureUsers`/`ownUsingFuns` into `currentCheckingFun` so an interrupt handler omitting a heap-allocating default is rejected while one passing an explicit non-allocating argument is accepted.

---

## 6. Stdlib Consolidation & Debloating Plan

With default and named arguments in place, apply targeted consolidations and ergonomic defaults across `stdlib/`:

1. **`stdlib/c64/io/meatloaf.kt` (`HttpClient`):**
   - Merge `addHeader` (4 overloads) into `header(..., append: bool = false)` (4 overloads removed).
   - Merge `appendBody` (2 overloads) into `body(..., append: bool = false)` (2 overloads removed).
   - Merge `appendBodyString` into `bodyString(buf, maxLen, append: bool = false)` (1 overload removed).
   - Total: **7 redundant methods removed**.
2. **`stdlib/c64/io/file.kt` (`File`):**
   - Add `const val LFN_AUTO: ubyte = 0xff` (valid KERNAL LFNs are `1..127`; `0` remains rejected as invalid LFN).
   - Merge the 4 `open` overloads into 2:
     - `fun open(dev: IoDevice, sa: SecondaryAddr, name: string, lfn: ubyte = LFN_AUTO): bool`
     - `fun open(dev: IoDevice, sa: SecondaryAddr, name: ubyte[], maxLen: uword, lfn: ubyte = LFN_AUTO): bool`
     (**2 redundant overloads removed**; existing 3-arg/4-arg calls keep working unchanged, explicit-LFN calls pass `lfn = ...` or trailing 4th/5th arg).
   - Merge `writeCrLf(text: string)` into `writeLine(text: string, crLf: bool = false)` (**1 method removed**).
   - Give `readFileDelimited` defaults `(..., stopCrLf: bool = false, hasDelim: bool = false, delim: ubyte = 0)` and `finishKernalLine(..., appendLf: bool = false)`.
3. **`stdlib/c64/io/stream.kt`:**
   - Merge `writeCrLf(s: Stream, text: string)` into `writeLine(s: Stream, text: string, crLf: bool = false)` (**1 function removed**).
   - Add defaults to `readDelimited(..., stopCrLf: bool = false, hasDelim: bool = false, delim: ubyte = 0)` and `finishNewline(..., sendLf: bool = false)`.
4. **`stdlib/c64/kernal.kt`:**
   - Merge the duplicate `membot`, `memtop`, and `plot` overload pairs into single ROM declarations with defaults:
     - `fun membot^0xff9c(read: bool^CPU.C = true, addr: uword^CPU.XY = 0): uword^CPU.XY`
     - `fun memtop^0xff99(read: bool^CPU.C = true, addr: uword^CPU.XY = 0): uword^CPU.XY`
     - `fun plot^0xfff0(get: bool^CPU.C = true, row: ubyte^CPU.X = 0, col: ubyte^CPU.Y = 0): uword^CPU.XY`
     (**3 redundant ROM overloads removed**, and 0-arg `membot()`/`memtop()`/`plot()` now reliably set Carry=1!).
5. **`stdlib/wolin/string.kt`:**
   - Add `maxLen: uword = 0xffff` default to all `string`-only overloads (`strLen`, `strCmp`, `strEq`, `strCaseCmp`, `strCaseEq`, `strChr`, `strRChr`, `strStr`, `strContains`, `strStartsWith`, `strEndsWith`, `strToUword`, `strToWord`).
   - Update `stdlib/c64/io/file.kt` (`strLen(name)` instead of `strLen(name, 0xffff)`).
6. **`stdlib/wolin/screen.kt`:**
   - `fun println(x: string = "")`
   - `fun printAt(row: ubyte, col: ubyte, s: string, color: ubyte = 0xff)` (where `0xff` keeps the current text color without emitting color-change PETSCII codes).
7. **`stdlib/c64/hires.kt`:**
   - `fun hiresInit(border: ubyte = 0, background: ubyte = 0, foreground: ubyte = 1)`
8. **`stdlib/c64/ultimate.kt`:**
   - `fun setTurbo(speed: ubyte, badline: TurboBadline = TurboBadline.DISABLED)`

Update all affected tests (`IoLibTest`, etc.), `examples/`, and `reference/` (`Functions.md`, `Traits.md`, `Stdlib.md`), and record before/after `.prg` sizes for `io_streams.prg`, `openai_client.prg`, `hires.prg`, and `pinball.prg`.

---

## 7. Error Catalogue

| Condition | Message |
|---|---|
| Spread operator `*x` in call | `Unsupported construct: spread operator` |
| Default on `out` parameter | `out parameter <name> cannot have a default value` |
| Default on `var` struct parameter | `var parameter <name> cannot have a default value` |
| Default on `T^` borrow parameter | `Borrowed view parameter <name> cannot have a default value` |
| Default on overriding trait impl method | `An overriding trait impl method cannot specify default parameter values` |
| `return`/`break`/`continue` in default expr | `Control-flow jump is not allowed in a default parameter value` |
| Positional arg after named arg | `Positional argument is not allowed after a named argument` |
| Unknown named argument | `No parameter named '<argName>' in function <name>` |
| Duplicate parameter binding | `Argument for parameter '<argName>' is already passed` |
| Missing required parameter | `No value passed for parameter '<paramName>'` |
| Named arg on function value / `uword` call | `Named arguments are not allowed on indirect or function-value calls` |
| Named arg on intrinsic (`addrOf`, `slice`, …) | `Named arguments are not allowed on <intrinsic>` |
| Ambiguous overload with defaults | `Ambiguous overload for call to <name>` |
