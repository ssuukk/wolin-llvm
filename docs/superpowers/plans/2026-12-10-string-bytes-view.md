# `strBytes` View Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add the zero-cost `strBytes(s: string): ubyte[]` builtin, document it, and collapse the measured duplicate string/buffer overloads.

**Architecture:** A new `StrBytesExpr` AST node, built in `AstBuilder`, typed in `TypeChecker` (`string` operand → `ubyte[]`), emitted as the operand pointer (both are `ptr`), copied in `AstCopy`. Then stdlib bodies forward string overloads to buffer overloads with `maxLen = 0xffff`, and both examples are rebuilt and measured.

**Tech Stack:** Kotlin 2.2.10 (JVM 21), ANTLR grammar unchanged, JUnit 5, `readelf -SW`.

**Spec:** `docs/superpowers/specs/2026-12-10-string-bytes-view-design.md`

## Global Constraints

- `./gradlew --no-daemon` only.
- Builtin is explicit, one direction, zero instructions.
- `to*` naming is for value conversions; the new name is `strBytes`.
- Do not run `MeatloafLibTest` or `openai_client.prg`; compile only.
- Measure `examples/io_streams` and `examples/openai_client` `.text` after stdlib edits.
- Commit only files this plan touches.

## Review Focus

- A non-string operand (`strBytes(1)`, `strBytes(b)` with `b: ubyte[]`) must be a clear sema error, not a crash.
- The node must survive generic monomorphisation (`AstCopy`).
- Emitted IR must contain no call and no copy for `strBytes`; indexing the result loads from the string pointer.
- The overload merges must be value-identical: `maxLen = 0xffff` reproduces the string loops' `i < 0xffff` bound, and NUL termination is unchanged.
- `writeLine`/`writeCrLf` semantics must not change when they keep their own bodies.

---

### Task 1: Builtin with sema and IR tests

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Test: `src/test/kotlin/pl/qus/wolin/sema/StrBytesTest.kt` (create)
- Test: `src/test/kotlin/pl/qus/wolin/ir/StrBytesIrTest.kt` (create)

**Interfaces:**
- Produces: `Ast.StrBytesExpr(value: Expr, type: WolinType)` and `typealias StrBytesExpr`.
- Produces: `strBytes(s: string): ubyte[]` usable anywhere an `ubyte[]` is expected.

- [ ] **Step 1: Write the failing sema tests**

```kotlin
package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StrBytesTest {
    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.wtk")!!))

    @Test fun `strBytes views a string as ubyte array`() {
        check(
            "fun first(s: string): ubyte { return strBytes(s)[0] }\n" +
                "fun main() { val b: ubyte = first(\"x\"); while (true) {} }"
        )
    }

    @Test fun `strBytes result is an unsized ubyte view`() {
        val p = check("fun f(s: string) { val b: ubyte[] = strBytes(s) }")
        val decl = p.functions[0].body.filterIsInstance<Ast.LocalDecl>().single()
        assertEquals(TypeKind.ARRAY, decl.type.kind)
        assertTrue(decl.type.isSlice)
        assertEquals(TypeKind.UBYTE, decl.type.elementType!!.kind)
    }

    @Test fun `strBytes rejects a non-string operand`() {
        val e = assertThrows<SemaException> { check("fun f() { val b = strBytes(1) }") }
        assertTrue(e.message!!.contains("string"), e.message!!)
    }

    @Test fun `strBytes rejects wrong arity and type arguments`() {
        assertThrows<SemaException> { check("fun f(s: string) { strBytes() }") }
        assertThrows<SemaException> { check("fun f(s: string) { strBytes(s, 1) }") }
        assertThrows<SemaException> { check("fun f(s: string) { strBytes<ubyte>(s) }") }
    }
}
```

- [ ] **Step 2: Run them and verify they fail**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.StrBytesTest"`
Expected: FAIL, `strBytes(1)`/arity cases fail with an unknown-function style error; positive tests fail.

- [ ] **Step 3: Implement the node and sema**

In `Ast.kt`, after `SliceExpr`:

```kotlin
/** `strBytes(s)` — zero-cost `ubyte[]` view over a NUL-terminated `string`. */
data class StrBytesExpr(val value: Expr, override var type: WolinType) : Expr
```

Add `typealias StrBytesExpr = Ast.StrBytesExpr`.

`AstBuilder.buildCall`, next to `slice`:

```kotlin
if (callee is VarRef && callee.name == "strBytes") {
    if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
        throw SemaException("strBytes does not accept lambdas or type arguments", ctx.start.line)
    }
    val args = ctx.valueArguments()?.valueArgument().orEmpty().map { buildExpression(it.expression()) }
    if (args.size != 1) {
        throw SemaException("strBytes expects 1 argument, got ${args.size}", ctx.start.line)
    }
    return StrBytesExpr(args[0], Types.unit)
}
```

`TypeChecker.checkExpr`: `is StrBytesExpr -> checkStrBytes(expr)`; add

```kotlin
private fun checkStrBytes(expr: StrBytesExpr): WolinType {
    val t = checkExpr(expr.value, Types.string)
    if (t.kind != TypeKind.STRING) {
        throw SemaException("strBytes expects a string, not $t")
    }
    expr.type = Types.slice(Types.ubyte)
    return expr.type
}
```

Add the node to the `varRefs`, `containsLocalDeclInExpr`, and `visitLabelExpr`
walks as `expr.value`. `ExprEmitter`: `is StrBytesExpr -> emit(e.value)`;
`AstCopy`: `is StrBytesExpr -> StrBytesExpr(copyExpr(e.value, typeMap), substituteType(e.type, typeMap))`.

- [ ] **Step 4: Write the failing IR test**

```kotlin
package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StrBytesIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `strBytes emits no call and no copy`() {
        val out = ir(
            "fun first(s: string): ubyte { return strBytes(s)[0] }\n" +
                "fun main() { while (true) {} }"
        )
        val fn = out.substringAfter("define i8 @", "").substringBefore("\n}", "")
        assertTrue(fn.isNotEmpty(), out)
        assertFalse(fn.contains("strBytes"), fn)
        assertTrue(fn.contains("load i8"), fn)
    }
}
```

- [ ] **Step 5: Run both test classes**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.StrBytesTest" --tests "pl.qus.wolin.ir.StrBytesIrTest"`
Expected: PASS.

- [ ] **Step 6: Commit**

Commit the compiler files, tests, spec, plan.
Message: `feat(sema): add strBytes string-to-ubyte-view builtin`

### Task 2: Documentation

**Files:**
- Modify: `reference/Arrays.md` (unsized views section)
- Modify: `reference/Types.md` (string row)

- [ ] **Step 1: Document the builtin**

In `reference/Arrays.md`, next to `slice`:

```markdown
- **`strBytes(s)`.** Returns a `ubyte[]` view over a NUL-terminated
  `string`, with no copy and no instruction: both values are a 2-byte
  pointer. Indexing the view reads the same PETSCII bytes. The view has no
  length; a caller that needs a bound passes one, as with `slice`.
```

In `reference/Types.md`, extend the `string` row or the notes below the table:
`strBytes(s)` converts the view to `ubyte[]`; there is no reverse conversion.

- [ ] **Step 2: Commit**

Commit only the two reference files.
Message: `docs: document strBytes`

### Task 3: Collapse the string/buffer overloads and measure

**Files:**
- Modify: `stdlib/wolin/io.wtk`
- Modify: `stdlib/util/meatloaf.wtk`
- Modify: `stdlib/wolin/string.wtk` (only pairs with identical semantics)
- Rebuild: `examples/io_streams.prg`, `examples/openai_client.prg` (git-ignored)

**Interfaces:**
- Consumes: `strBytes` from Task 1.

- [ ] **Step 1: Start from the current sizes**

Run the Task 1 measurement command from the previous plan (`readelf -SW`,
`.text`): expected `io_streams 00336c`, `openai_client 004694`.

- [ ] **Step 2: Forward `Writer.writeString(s: string)`**

Replace its body with:

```kotlin
return this.writeString(strBytes(s), 0xffff)
```

Keep `writeLine(s)` / `writeCrLf(s)` bodies unchanged: they call the now-tiny
forwarder, so their own logic (and `s[count] == 0`) is untouched.

- [ ] **Step 3: Forward `jsonWriteEscaped(dst, text: string)`**

Replace its loop with:

```kotlin
return jsonWriteEscaped(dst, strBytes(text), 0xffff)
```

- [ ] **Step 4: Inspect `string.wtk` overload pairs**

For each `string`/`ubyte[]` overload pair, a merge is allowed only when the
buffer variant with `maxLen = 0xffff` is exactly the string variant's loop.
Forward those; leave `strTo*`/`uwordToStr` pairs that differ in formatting.

- [ ] **Step 5: Rebuild and measure both examples**

Expected: both `.text` values strictly below the Step 1 baseline; record the
per-file numbers.

- [ ] **Step 6: Regression**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.*" --tests "pl.qus.wolin.ir.*"`
Expected: PASS.

- [ ] **Step 7: Commit**

Commit only the stdlib files.
Message: `perf(stdlib): merge string overloads via strBytes`

### Task 4: Final verification and review

- [ ] **Step 1: Rebuild and record final sizes; compare with baseline**
- [ ] **Step 2: Run the non-IT suite again**
- [ ] **Step 3: Fresh review** of the whole range, spec + plan + review focus; fix Critical/Important in one pass with tests, then rerun the suite.
- [ ] **Step 4: Commit fixes**

## Self-review

- Spec goals: builtin (Task 1), docs (Task 2), merges and measurement (Task 3).
- Review Focus: non-string/arity (Task 1 tests), AstCopy (Task 1), IR no-copy
  (Task 1), value-identical merges (Task 3 note), writeLine/writeCrLf
  untouched (Task 3).
- No implicit conversion; no reverse conversion; no ownership change.
