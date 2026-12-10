# Visibility Modifiers Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add Kotlin-style `public` / `internal` / `private` visibility to Wolin declarations and hide the standard library's internal support code.

**Architecture:** Store visibility on AST declarations, then enforce it in the semantic checker at every name-resolution boundary. `private` is file-scoped, `internal` is package-scoped, `public` is the default. Visibility is semantic only: LLVM symbol names, linkage, and emitted declarations do not change.

**Tech Stack:** Kotlin 2.2, ANTLR 4.13 grammar, JUnit 5, LLVM-MOS backend.

**Spec:** `docs/superpowers/specs/2026-12-10-visibility-modifiers-design.md`

## Global Constraints

- `public` is the default. No modifier means `public`.
- `private` is visible only in the declaring file.
- `internal` is visible in the declaring file and every file with the same `packageName`.
- Do not filter `ProgramBuilder.visibleGlobals`, `Main.visibleGlobalsFor`, or `ModuleEmitter`. Compiler-generated references must still emit declarations.
- Trait methods are always public. A method in a trait impl fills a vtable slot and must be public.
- Visibility on locals, parameters, enum entries, and `impl` blocks is rejected.
- `protected` stays rejected.
- Standard library public surface is exactly what `reference/Stdlib.md` documents. If an example or in-repo test uses an undocumented name, keep that name public and add it to the doc.
- Every task runs a targeted test command in seconds; the full suite runs once at the end.

## Review Focus

- A wildcard `import pkg.*` must not leak `internal` names. Test: Task 2.
- Another file in the same package must not see a `private` top-level name. Test: Task 2.
- Two files in one package may each define the same `private` helper signature. Test: Task 2.
- `this.privateField` in the declaring file works; the same field from another file does not. Test: Task 3.
- A `private` or `internal` method in a trait impl must be rejected. Test: Task 3.
- An explicit import of an inaccessible name must fail rather than silently resolve. Test: Task 2.
- A public inline/generic function may resolve its own file's private helper during monomorphisation. Test: Task 2.

---

### Task 1: Visibility model, grammar, AST, and builder

**Files:**
- Modify: `src/main/antlr/KotlinParser.g4`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/Ast.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt`
- Create: `src/test/kotlin/pl/qus/wolin/sema/VisibilityTest.kt`

**Interfaces:**
- Produces: `enum class Visibility { PUBLIC, INTERNAL, PRIVATE }` in `pl.qus.wolin.ast`.
- Produces: `visibility: Visibility = Visibility.PUBLIC` on `GlobalDecl`, `FunDecl`, `StructDecl`, `TraitDecl`, `EnumDecl`.
- Produces: `AstBuilder` accepts `public`/`private`/`internal` on file-scope declarations, struct fields, and impl methods; rejects them on locals, parameters, and trait methods (except `public`).
- Produces: `enumDeclaration` and `traitDeclaration` accept `modifierList?`.

- [ ] **Step 1: Write failing builder tests**

Add to `VisibilityTest.kt` helpers modeled on `UnsupportedTest`:

```kotlin
private fun build(src: String): Ast.Program =
    AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!)

private fun rejects(src: String, fragment: String) {
    val e = assertFailsWith<SemaException>("should reject: $src") { build(src) }
    assertTrue(e.message!!.contains(fragment), "got: ${e.message}")
}
```

Tests:

```kotlin
@Test fun `file-scope declarations record visibility`() {
    val p = build("""
        private fun a() { }
        internal var b: ubyte = 0
        public const val C: ubyte = 1
    """)
    assertEquals(Visibility.PRIVATE, p.functions.single { it.name == "a" }.visibility)
    assertEquals(Visibility.INTERNAL, p.globals.single { it.name == "b" }.visibility)
    assertEquals(Visibility.PUBLIC, p.globals.single { it.name == "C" }.visibility)
}

@Test fun `struct fields and impl methods record visibility`() {
    val p = build("""
        struct S { private var x: ubyte = 0 }
        impl S { internal fun f() { } }
    """)
    assertEquals(Visibility.PRIVATE, p.structs.single().fields.single().visibility)
    assertEquals(Visibility.INTERNAL, p.impls.single().methods.single().visibility)
}

@Test fun `enum and trait declarations record visibility`() {
    val p = build("""
        private enum E { A }
        internal trait T { fun f() }
    """)
    assertEquals(Visibility.PRIVATE, p.enums.single().visibility)
    assertEquals(Visibility.INTERNAL, p.traits.single().visibility)
}

@Test fun `anonymous enum entries inherit visibility`() {
    val p = build("private enum { A, B }")
    assertTrue(p.globals.all { it.visibility == Visibility.PRIVATE })
}

@Test fun `visibility on a local is rejected`() {
    rejects("fun f() { private val x: ubyte = 1 }", "file-scope declarations")
}

@Test fun `visibility on a parameter is rejected`() {
    rejects("fun f(private x: ubyte) { }", "parameter")
}

@Test fun `private and internal trait methods are rejected`() {
    rejects("trait T { private fun f() }", "always public")
    rejects("trait T { internal fun f() }", "always public")
}

@Test fun `public trait method is accepted`() {
    build("trait T { public fun f() }")
}

@Test fun `protected is still rejected`() {
    rejects("protected fun f() { }", "Unsupported construct")
}
```

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.VisibilityTest'`
Expected: compile failure (`Visibility` unknown) or assertion failures for the new fields.

- [ ] **Step 3: Add `Visibility` and AST fields**

In `Ast.kt`, above `sealed interface Ast`:

```kotlin
enum class Visibility { PUBLIC, INTERNAL, PRIVATE }
```

Add `val visibility: Visibility = Visibility.PUBLIC` as the last constructor parameter of `GlobalDecl`, `FunDecl`, `StructDecl`, `TraitDecl`, and `EnumDecl`.

In `AstCopy.substituteFunDecl`, add `visibility = decl.visibility`.

- [ ] **Step 4: Extend the grammar**

In `KotlinParser.g4`:

```antlr
enumDeclaration
    : modifierList? ENUM NL* simpleIdentifier? (NL* COLON NL* type)? NL* enumValueBody
    ;

traitDeclaration
    : modifierList? TRAIT NL* simpleIdentifier (NL* COLON NL* simpleIdentifier (NL* COMMA NL* simpleIdentifier)*)? (NL* traitBody)?
    ;
```

Regenerate through the normal Gradle build; do not hand-edit generated sources.

- [ ] **Step 5: Parse visibility in `AstBuilder`**

Add a helper that maps a `visibilityModifier()` context:

```kotlin
private fun visibilityOf(modifier: KotlinParser.ModifierContext, line: Int): Visibility = when {
    modifier.visibilityModifier().PUBLIC() != null -> Visibility.PUBLIC
    modifier.visibilityModifier().PRIVATE() != null -> Visibility.PRIVATE
    modifier.visibilityModifier().INTERNAL() != null -> Visibility.INTERNAL
    else -> throw SemaException(
        "Unsupported construct: visibility modifier '${modifier.text.trim()}'",
        line,
    )
}
```

Wire it in:

- `checkPropertyModifiers(ctx, allowVisibility: Boolean = true)` adds `visibility` to `PropertyModifiers`; `buildLocal` passes `false` and throws `Visibility is only allowed on file-scope declarations and struct members` when one is present.
- `buildFunction(ctx, allowNonPublicVisibility: Boolean = true)` records visibility and rejects `PROTECTED`. `buildTrait` calls it with `allowNonPublicVisibility = false`; a non-public visibility throws `Trait methods are always public`.
- `buildParam` rejects any visibility with `Visibility is only allowed on file-scope declarations and struct members`.
- `buildStruct`, `buildEnum`, and `buildTrait` parse their modifier lists. Keep `volatile` accepted on structs; reject annotations and any other modifier with the existing `unsupported(...)` helper.
- Anonymous enum globals get the enum's `visibility`.

- [ ] **Step 6: Run the tests and verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.VisibilityTest'`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
git add src/main/antlr/KotlinParser.g4 src/main/kotlin/pl/qus/wolin/ast/Ast.kt src/main/kotlin/pl/qus/wolin/ast/AstCopy.kt src/main/kotlin/pl/qus/wolin/sema/AstBuilder.kt src/test/kotlin/pl/qus/wolin/sema/VisibilityTest.kt
git commit -m "feat(sema): parse visibility modifiers"
```

---

### Task 2: Top-level name resolution

**Files:**
- Create: `src/main/kotlin/pl/qus/wolin/sema/Visibility.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/VisibilityTest.kt`

**Interfaces:**
- Produces: `fun isVisibleFrom(visibility: Visibility, owner: FileScope?, viewer: FileScope?): Boolean`
- Produces: `ImportResolver.resolve*` overloads take a trailing `viewer: FileScope?`.
- Consumes: `Visibility` from Task 1.

- [ ] **Step 1: Write failing resolution tests**

Add multi-file helpers modeled on `ImportTest`:

```kotlin
private fun compileFiles(vararg files: Pair<String, String>): Ast.Program =
    ProgramBuilder().build(files.map { (name, src) -> SourceFile(name, src) })

private fun rejectsFiles(vararg files: Pair<String, String>, fragment: String = "") {
    val e = assertFailsWith<SemaException> { compileFiles(*files) }
    if (fragment.isNotEmpty()) assertTrue(e.message!!.contains(fragment), "got: ${e.message}")
}
```

Tests:

```kotlin
@Test fun `private function is visible in its own file`() {
    compileFiles(
        "lib.wtk" to "package lib\nprivate fun helper(): ubyte { return 7 }\nfun use(): ubyte { return helper() }",
    )
}

@Test fun `private function is hidden from another file in the same package`() {
    rejectsFiles(
        "lib.wtk" to "package lib\nprivate fun helper(): ubyte { return 7 }",
        "main.wtk" to "package lib\nfun main() { val x = helper() }",
    )
}

@Test fun `internal function is visible across files in one package`() {
    compileFiles(
        "lib.wtk" to "package lib\ninternal fun helper(): ubyte { return 7 }",
        "main.wtk" to "package lib\nfun main() { val x = helper() }",
    )
}

@Test fun `internal function is hidden through a wildcard import`() {
    rejectsFiles(
        "lib.wtk" to "package lib\ninternal fun helper(): ubyte { return 7 }",
        "main.wtk" to "package app\nimport lib.*\nfun main() { val x = helper() }",
    )
}

@Test fun `internal function is hidden through an explicit import`() {
    rejectsFiles(
        "lib.wtk" to "package lib\ninternal fun helper(): ubyte { return 7 }",
        "main.wtk" to "package app\nimport lib.helper\nfun main() { val x = helper() }",
    )
}

@Test fun `public function is visible from another package`() {
    compileFiles(
        "lib.wtk" to "package lib\nfun helper(): ubyte { return 7 }",
        "main.wtk" to "package app\nimport lib.helper\nfun main() { val x = helper() }",
    )
}

@Test fun `private globals and constants are hidden from another file`() {
    rejectsFiles(
        "lib.wtk" to "package lib\nprivate var g: ubyte = 1\nprivate const val K: ubyte = 2",
        "main.wtk" to "package lib\nfun main() { val x = g; val y = K }",
    )
}

@Test fun `internal globals and constants are visible in the package`() {
    compileFiles(
        "lib.wtk" to "package lib\ninternal var g: ubyte = 1\ninternal const val K: ubyte = 2",
        "main.wtk" to "package lib\nfun main() { val x = g; val y = K }",
    )
}

@Test fun `private and internal types obey the same boundary`() {
    rejectsFiles(
        "lib.wtk" to "package lib\nprivate struct Hidden { var x: ubyte }",
        "main.wtk" to "package lib\nvar h: Hidden",
    )
    compileFiles(
        "lib.wtk" to "package lib\ninternal struct Shared { var x: ubyte }",
        "main.wtk" to "package lib\nvar s: Shared",
    )
    rejectsFiles(
        "lib.wtk" to "package lib\ninternal struct Shared { var x: ubyte }",
        "main.wtk" to "package app\nimport lib.*\nvar s: Shared",
    )
}

@Test fun `two private same-signature helpers in one package are allowed`() {
    compileFiles(
        "a.wtk" to "package lib\nprivate fun helper(): ubyte { return 1 }\nfun a(): ubyte { return helper() }",
        "b.wtk" to "package lib\nprivate fun helper(): ubyte { return 2 }\nfun b(): ubyte { return helper() }",
    )
}

@Test fun `a private helper is visible to its own monomorphised inline function`() {
    compileFiles(
        "lib.wtk" to """
            package lib
            private fun helper(): ubyte { return 1 }
            inline fun <T> marker(x: T): T { helper(); return x }
        """.trimIndent(),
        "main.wtk" to "package app\nimport lib.marker\nfun main() { val x: ubyte = marker(1) }",
    )
}
```

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.VisibilityTest'`
Expected: failures on hidden names and possibly the helper is still visible.

- [ ] **Step 3: Add the central predicate**

Create `Visibility.kt`:

```kotlin
package pl.qus.wolin.sema

import pl.qus.wolin.ast.FileScope
import pl.qus.wolin.ast.Visibility

fun isVisibleFrom(visibility: Visibility, owner: FileScope?, viewer: FileScope?): Boolean = when {
    visibility == Visibility.PUBLIC -> true
    owner == null || viewer == null -> true
    visibility == Visibility.INTERNAL -> owner.packageName == viewer.packageName
    else -> owner === viewer
}
```

- [ ] **Step 4: Make `ImportResolver` viewer-aware**

Add a trailing `viewer: FileScope?` to every public resolve method and its internal calls. In each loop, skip a declaration when `!isVisibleFrom(decl.visibility, ownerScope, viewer)`. The owner scope is the `FileScope` in `program.files` currently being scanned. `resolve` forwards `viewer`.

Pass `currentFile` at every `TypeChecker` call site. In `constBaseScope(fileScope)`, pass `fileScope` explicitly because its default block scope is built before `withConstantScope` enters.

- [ ] **Step 5: Filter the checker's visibility maps and same-package registration**

Add `private var currentFile: FileScope? = null` to `TypeChecker` and set it:

- in `checkFile`;
- in `withConstantScope`, restoring the previous value;
- in `instantiateGenericFun`, setting the template owner scope for the checked copy and restoring it.

Filter:

- `visibleStructs`, `visibleTraits`, `visibleEnums`;
- same-package function and global registration in `checkFile`;
- `constSoFar`, imported constants, and `functionNames` in `checkFile`;
- `constBaseScope` same-package functions;
- `findVisibleGlobal`;
- wildcard function lookup in `lookup`.

Own-file declarations always stay visible.

- [ ] **Step 6: Run the tests and verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.VisibilityTest' --tests 'pl.qus.wolin.sema.ImportTest' --tests 'pl.qus.wolin.it.MultiFileImportTest'`
Expected: PASS.

- [ ] **Step 7: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/Visibility.kt src/main/kotlin/pl/qus/wolin/sema/ImportResolver.kt src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt src/test/kotlin/pl/qus/wolin/sema/VisibilityTest.kt
git commit -m "feat(sema): enforce file and package visibility"
```

---

### Task 3: Field and method visibility

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/VisibilityTest.kt`

**Interfaces:**
- Consumes: `isVisibleFrom`, `currentFile`, `structScopes`.
- Produces: `Cannot access private field 'x' of S`, `Cannot access internal field 'x' of S`, `Cannot access private method 'f' of S`, `Method 'f' implements trait 'T' and must be public`.

- [ ] **Step 1: Write failing member tests**

```kotlin
@Test fun `private field is visible through this in its own file`() {
    compileFiles(
        "s.wtk" to """
            package lib
            struct S { private var x: ubyte = 0 }
            impl S { fun set(v: ubyte) { this.x = v } }
        """.trimIndent(),
    )
}

@Test fun `private field is hidden from another file in the same package`() {
    rejectsFiles(
        "s.wtk" to "package lib\nstruct S { private var x: ubyte = 0 }",
        "main.wtk" to "package lib\nfun main() { var s: S; s.x = 1 }",
        fragment = "private field",
    )
}

@Test fun `internal field is visible in the package but not outside it`() {
    compileFiles(
        "s.wtk" to "package lib\nstruct S { internal var x: ubyte = 0 }",
        "main.wtk" to "package lib\nfun main() { var s: S; s.x = 1 }",
    )
    rejectsFiles(
        "s.wtk" to "package lib\nstruct S { internal var x: ubyte = 0 }",
        "main.wtk" to "package app\nimport lib.S\nfun main() { var s: S; s.x = 1 }",
        fragment = "internal field",
    )
}

@Test fun `private inherent method is hidden from another file in the same package`() {
    rejectsFiles(
        "s.wtk" to "package lib\nstruct S { var x: ubyte }\nimpl S { private fun f() { } }",
        "main.wtk" to "package lib\nfun main() { var s: S; s.f() }",
        fragment = "private method",
    )
}

@Test fun `internal inherent method is visible in the package`() {
    compileFiles(
        "s.wtk" to "package lib\nstruct S { var x: ubyte }\nimpl S { internal fun f() { } }",
        "main.wtk" to "package lib\nfun main() { var s: S; s.f() }",
    )
}

@Test fun `private and internal trait-impl methods are rejected`() {
    rejectsFiles(
        "s.wtk" to """
            package lib
            trait T { fun f() }
            struct S { var x: ubyte }
            impl S : T { private fun f() { } }
        """.trimIndent(),
        fragment = "must be public",
    )
    rejectsFiles(
        "s.wtk" to """
            package lib
            trait T { fun f() }
            struct S { var x: ubyte }
            impl S : T { internal fun f() { } }
        """.trimIndent(),
        fragment = "must be public",
    )
}

@Test fun `public trait-impl method is accepted`() {
    compileFiles(
        "s.wtk" to """
            package lib
            trait T { fun f() }
            struct S { var x: ubyte }
            impl S : T { public fun f() { } }
        """.trimIndent(),
    )
}
```

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.VisibilityTest'`
Expected: failures showing hidden members are still accessible and non-public trait-impl methods are accepted.

- [ ] **Step 3: Enforce field visibility**

Add a private helper in `TypeChecker`:

```kotlin
private fun requireFieldVisible(field: GlobalDecl, owner: StructDecl) {
    val ownerFile = structScopes[owner]
    if (!isVisibleFrom(field.visibility, ownerFile, currentFile)) {
        throw SemaException(
            "Cannot access ${field.visibility.name.lowercase()} field '${field.name}' of ${owner.name}",
        )
    }
}
```

Call it after the field lookup in `checkMemberAccess` and in the `MemberAccess` assignment path.

- [ ] **Step 4: Enforce method visibility and trait contracts**

In the struct-method branch of call checking, filter `candidates` by `isVisibleFrom(binding.decl.visibility, structScopes[owner], currentFile)` before grouping. If candidates exist but all are hidden, throw the private/internal method diagnostic.

In `prepareTraitsAndImpls`, for a trait impl (`directTraits.isNotEmpty()`), reject any method whose `visibility != Visibility.PUBLIC` with `Method '${method.name}' implements trait '${directTraits.first().name}' and must be public`.

In `checkTraitDecl`, reject `visibility != Visibility.PUBLIC` with `Trait methods are always public` as a safety net for programmatically built ASTs.

- [ ] **Step 5: Run the tests and verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.VisibilityTest' --tests 'pl.qus.wolin.sema.UnsupportedTest'`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt src/test/kotlin/pl/qus/wolin/sema/VisibilityTest.kt
git commit -m "feat(sema): enforce member and trait visibility"
```

---

### Task 4: Standard library migration and docs

**Files:**
- Modify: `stdlib/wolin/heap.wtk`
- Modify: `stdlib/wolin/reu_heap.wtk`
- Modify: `stdlib/wolin/io.wtk`
- Modify: `stdlib/util/meatloaf.wtk`
- Modify: `stdlib/c64/hires.wtk`
- Modify: `reference/Declarations.md`
- Modify: `reference/Packages and imports.md`
- Modify: `reference/Stdlib.md`
- Create: `src/test/kotlin/pl/qus/wolin/sema/StdlibVisibilityTest.kt`

**Interfaces:**
- Consumes: the full visibility feature from Tasks 1–3.
- Produces: documented stdlib API stays public; support code becomes `internal` or `private`.
- Produces: `StdlibVisibilityTest` proving one public and one internal name from each migrated file.

- [ ] **Step 1: Write the failing stdlib test**

Create `StdlibVisibilityTest.kt`. Load the real stdlib files with `Files.readString(Path.of(path))` and `Stock` helper:

```kotlin
private fun stdlib(vararg paths: String): List<SourceFile> =
    paths.map { path ->
        SourceFile(path.substringAfterLast('/'), Files.readString(Path.of(path)), Path.of(path).parent)
    }

private fun compileWithStdlib(vararg stdlibPaths: String, user: String): Ast.Program =
    ProgramBuilder().build(
        stdlib(*stdlibPaths) + SourceFile("user.wtk", "package app\n$user"),
    )
```

Tests:

```kotlin
@Test fun `documented heap API is public from another package`() {
    compileWithStdlib("stdlib/wolin/heap.wtk", user = "import wolin.heapAlloc\nfun f() { val p: uword = heapAlloc(4) }")
}

@Test fun `heap internals are hidden from another package`() {
    assertFailsWith<SemaException> {
        compileWithStdlib("stdlib/wolin/heap.wtk", user = "import wolin.rdByte\nfun f() { val b: ubyte = rdByte(0) }")
    }
}

@Test fun `documented io API is public`() {
    compileWithStdlib(
        "stdlib/c64/kernal.wtk", "stdlib/wolin/mem.wtk", "stdlib/wolin/string.wtk", "stdlib/wolin/io.wtk",
        user = "import wolin.*\nfun f() { var s: File; s.open(IoDevice.DISK, SecondaryAddr.DATA, \"x\") }",
    )
}

@Test fun `io internals are hidden`() {
    assertFailsWith<SemaException> {
        compileWithStdlib(
            "stdlib/c64/kernal.wtk", "stdlib/wolin/mem.wtk", "stdlib/wolin/string.wtk", "stdlib/wolin/io.wtk",
            user = "import wolin.ioAllocLfn\nfun f() { val l: ubyte = ioAllocLfn() }",
        )
    }
}

@Test fun `documented meatloaf API is public`() {
    compileWithStdlib(
        "stdlib/c64/kernal.wtk", "stdlib/wolin/mem.wtk", "stdlib/wolin/string.wtk",
        "stdlib/wolin/io.wtk", "stdlib/util/meatloaf.wtk",
        user = "import wolin.*\nfun f() { var h: HttpClient; h.open(IoDevice.DISK, \"https://example.com\") }",
    )
}

@Test fun `meatloaf internals are hidden`() {
    assertFailsWith<SemaException> {
        compileWithStdlib(
            "stdlib/c64/kernal.wtk", "stdlib/wolin/mem.wtk", "stdlib/wolin/string.wtk",
            "stdlib/wolin/io.wtk", "stdlib/util/meatloaf.wtk",
            user = "import wolin.*\nfun f() { var h: HttpClient; h.sendCmd(\"m\") }",
        )
    }
}
```

- [ ] **Step 2: Run the test and verify it fails**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.StdlibVisibilityTest'`
Expected: the hidden-name tests fail because the names are still public.

- [ ] **Step 3: Annotate the standard library**

Apply this classification; use `reference/Stdlib.md` for the exact public list.

- `heap.wtk`: `internal` for `HEAP_STACK_RESERVE`, `heapInitialized`, `heapAvail`, `heapStartAddr`, `heapEndAddr`, `freeHead`, `bytesUsedCount`, `bytesFreeCount`, `rdByte`, `wrByte`, `rdWord`, `wrWord`, and every `__closure*` ABI function. Keep `Drop` and documented heap API public.
- `reu_heap.wtk`: `internal` for BAM/cache state and helpers: `heapAvailable`, `totalBanksCount`, `totalBlocksCount`, `freeBlocksCount`, `bamPagesCount`, `bamBuf`, `loadedBamPage`, `bamDirty`, `bamFullMask`, `reuCache`, `slotBlock`, `slotHead`, `slotSpan`, `slotPinCount`, `slotDirty`, `slotByteSize`, `slotStamp`, `lruClock`, `BAM_BIT_MASKS`, `blockToReuAddr`, `blocksForBytes`, `cacheSlotAddr`, `flushBamPage`, `loadBamPage`, `updateBamPageFullBit`, `isBamPageFull`, `setBamBlocks`, `findCacheSlot`, `evictSlotHead`, `pinInternal`. Keep documented allocator/pin/status API and documented constants public.
- `io.wtk`: `private` for `ioAllocLfn`, `ioClearKernalStatus`, `File.failOpen`, `allocLfnForOpen`, `readKernalByte`, `writeKernalByte`, `emptyWriteResult`, `finishKernalLine`, `readFileDelimited`, `writeKernalLineStr`, `openAddr`. `internal` for every field of `File` and `MemStream`. Keep documented enums, traits, `File.open` overloads, `beginInput`, `beginOutput`, stream methods, `MemStream.attach*`, `reset`, `rewind`, `length`, `remaining`, and `copyStream` public.
- `meatloaf.wtk`: `private` for `HttpClient.prepareOpen`, `finishOpen`, `checkOpen`, `ensureOpen`, `finishIo`, `sendCmd`, `sendArgCmd`, `sendBufLineCmd`, `sendPairCmd`, `sendPairBufCmd`, `sendBufCmd`, `beginResponse`, `beginArgResponse`, `readStatus`; `DosChannel.ensureOpen`, `failStatus`, `beginResponse`, `readStatus`, `sendCmd`, `sendArgCmd`. `internal` for every field of `HttpClient` and `DosChannel`. Keep documented methods, `jsonWriteEscaped*`, and `ML_*` constants public.
- `hires.wtk`: `internal` for `CPU_PORT_KEEP_MASK`, `CPU_PORT_IO_RAM`, `CPU_PORT_ALL_RAM`, `savedPort`, `savedControl1`, `savedControl2`, `savedMemoryPointers`, `savedCia2PortA`, `savedBorder`, `savedBackground`, `savedCursorBlink`, `savedSpriteEnable`, `bankIn`, `bankOut`, `allRam`, `kernalOut`, `irqWasEnabled`, `plotRaw`. Keep documented constants, maps, and drawing functions public.
- Any other stdlib file: if an example or test uses a name, keep it public and add it to `reference/Stdlib.md`; otherwise leave documented API public.

If a `private` helper is reached from a public inline function or a trait default body, make it `internal` instead. The check context is the owner file for monomorphised inline functions, but the implementor file for trait defaults.

- [ ] **Step 4: Update reference docs**

In `reference/Declarations.md`:

- Move `private`, `internal`, and `public` out of the rejected-modifier sentence.
- Add a short subsection documenting the three modifiers, their boundaries, and that trait methods must stay public.
- Document that `protected` remains rejected.

In `reference/Packages and imports.md`:

- State that same-package access covers `public` and `internal`, and `private` stays in the declaring file.
- State that imports bring only accessible declarations.

In `reference/Stdlib.md`:

- Replace “package-private” wording for `__ownFromUword` with `internal`.
- Document any newly public name discovered by the conflict policy.

- [ ] **Step 5: Run the stdlib test and compile the examples**

Run: `./gradlew test --tests 'pl.qus.wolin.sema.StdlibVisibilityTest'`
Expected: PASS.

Run: `make`
Expected: every `examples/*.wtk` compiles and links with the updated stdlib.

- [ ] **Step 6: Commit**

```bash
git add stdlib reference src/test/kotlin/pl/qus/wolin/sema/StdlibVisibilityTest.kt
git commit -m "feat(stdlib): hide internal support code"
```

---

### Task 5: Full verification

**Files:**
- No source edits expected.

- [ ] **Step 1: Run the full test suite**

Run: `./gradlew test`
Expected: PASS.

- [ ] **Step 2: Rebuild every example**

Run: `make clean && make`
Expected: all `.prg` files rebuild without visibility errors.

- [ ] **Step 3: Review the diff for accidental exposure**

Run: `git diff --stat main` and `git diff main -- stdlib reference`
Expected: only intended `internal`/`private` annotations and doc updates; no example source edits.

- [ ] **Step 4: Commit any verification fixes**

```bash
git add -A
git commit -m "test: verify visibility across compiler and stdlib"
```

Only create this commit if Step 1 or 2 required a fix.
