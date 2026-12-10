# Visibility modifiers — design

**Status:** proposed

## Intent

Give Wolin `private` and `internal` visibility so a library can keep helper
declarations out of its public surface. The immediate use is the shipped
standard library: `import wolin.*` currently brings allocator state, closure
ABI functions, and `HttpClient` plumbing into every user program.

The language has no module declaration. The chosen boundary is therefore:

| Modifier | Visible from |
|---|---|
| `public` (default) | every file |
| `internal` | the declaring file and every file in the same package |
| `private` | the declaring file only |

This is Kotlin's shape adapted to Wolin's existing import model: package is
the only grouping the language already has. It is not a separate-compilation
module boundary; all input files are still checked and linked together.

## Goals

- Parse and accept `public`, `private`, and `internal` on:
  - file-scope functions;
  - file-scope `val` / `var` / `const val`, including anonymous enum entries;
  - `struct`, `trait`, and `enum` declarations;
  - struct fields;
  - `impl` methods.
- Enforce visibility in every name-resolution path: same-package lookup,
  explicit import, wildcard import, constant folding, type lookup, field
  access, and method dispatch.
- Update the standard library so undocumented helpers are `internal` and
  genuinely file-local helpers are `private`.
- Keep existing programs source-compatible: no modifier still means `public`.

## Non-goals

- `protected`. There is no inheritance; it stays rejected.
- Visibility on local declarations, parameters, enum entries, or `impl`
  blocks. Those are rejected with a clear diagnostic.
- Visibility on trait methods or on methods that fill a trait slot. Trait
  methods are the trait's public contract: `private`/`internal` in a trait is
  rejected, `public` is accepted. An `impl` method that implements a trait
  slot must also be `public`, because dynamic trait dispatch reaches it
  through the vtable regardless of the static call site.
- Separate compilation, binary modules, module metadata, or a `module`
  keyword.
- Changing LLVM symbol names, linkage, or dead-code elimination. Visibility is
  semantic only.
- Enforcing access in emitted IR. The image still contains every declaration;
  only source-level lookup is restricted. `visibleGlobals` and
  `ModuleEmitter` stay unfiltered: compiler-generated references from inlined
  functions and struct field defaults still need their declarations.

## Constraints

- `impl` blocks must live in the same file as their struct (already enforced).
  Consequently a struct field and its methods share one declaration file, and
  a method's visibility is relative to the struct's file/package.
- Each input file is its own LLVM module, but the checker has a whole-program
  view. Access checks must therefore run in the checker, not the emitters.
- The compiler resolves some runtime helpers by name (`heapFree`, the
  `__closure*` ABI, `Drop`). Those lookups are compiler-internal and must keep
  working even when the helper is marked `internal`.
- Trait default bodies are checked as a copy in the implementing file's
  context. A helper called by a default body should therefore be `internal`
  (same package), not `private`, unless the trait and the implementation live
  in the same file.

## Surface details

### Grammar

`struct` properties and functions already parse modifiers. Add
`modifierList?` to `enumDeclaration` and `traitDeclaration` so the two type
declarations accept the same keywords. `impl` stays unmodified.

### Declaration rules

- `public` is the default and an explicit `public` is a no-op.
- `private`/`internal` on a top-level declaration limits lookup of that name.
- `private`/`internal` on a struct field limits field access through any
  receiver, including `this`.
- `private`/`internal` on an inherent `impl` method limits method-call
  resolution. A method in a trait impl fills a vtable slot, so it must be
  `public`; the checker rejects a weaker visibility with
  `Method 'name' implements trait 'T' and must be public`.
- An inaccessible declaration is absent from the viewer's scope:
  - same-package lookup ignores another file's `private` declarations;
  - explicit and wildcard imports ignore declarations the importing file may
    not access;
  - an explicit `import pkg.name` that names only inaccessible declarations
    fails with the existing "Cannot resolve import" diagnostic.
- Duplicate detection is visibility-aware: two files in one package may each
  declare a `private fun helper()` with the same signature, because neither
  sees the other. A `public`/`internal` duplicate remains an error.
- For generic functions, monomorphised copies keep the template's visibility
  and are checked in the template owner's file context.
- For trait default methods copied into an implementor, visibility checks use
  the implementor's file context. This is the constraint noted above.

### Visibility of generated anonymous enum entries

An anonymous `enum { ... }` produces file-scope constants. Its declaration
visibility applies to every generated entry. A named enum's visibility
applies to the type name and its entries.

## Implementation

### AST

Add `enum class Visibility { PUBLIC, INTERNAL, PRIVATE }` and a
`visibility: Visibility = Visibility.PUBLIC` field to:

- `GlobalDecl`
- `FunDecl`
- `StructDecl`
- `TraitDecl`
- `EnumDecl`

`AstCopy.substituteFunDecl` copies it. No emitter reads it.

### Builder

- `checkPropertyModifiers` learns the three visibility keywords and records
  `Visibility` for globals and struct fields.
- `buildLocal` rejects any visibility modifier.
- `buildFunction` accepts visibility; `buildTrait` rejects `private`/`internal`
  on the methods it builds, accepting explicit `public`.
- `buildStruct`, `buildEnum`, and `buildTrait` parse their modifier list and
  accept visibility while preserving their existing supported modifiers.
- Anonymous enum entries inherit the enum's visibility.

### Checker

Use one central predicate:

```kotlin
fun visibleFrom(visibility: Visibility, owner: FileScope?, viewer: FileScope?): Boolean
```

- `PUBLIC` → true.
- `INTERNAL` → owner and viewer have the same `packageName`.
- `PRIVATE` → owner and viewer are the same `FileScope` (identity).
- A missing owner or viewer (single-file ASTs built directly in tests) → true.

Track the current viewer file in `TypeChecker` (`currentFile`), set in
`checkFile`, constant-resolution scopes, monomorphisation, and method checks.
Owner maps already exist for globals, functions, structs, and enums; add a
trait-owner map and register `impl` methods in the function-owner map.

Filter at these points:

- `visibleStructs`, `visibleTraits`, `visibleEnums`;
- same-package function/global registration in `checkFile`;
- `ImportResolver` resolution for explicit and wildcard imports;
- `constBaseScope`, `findVisibleGlobal`, imported-constant collection, and the
  per-file function-name map used by global initialisers;
- `checkMemberAccess` and the member-assignment path for fields;
- struct-method and trait-method call resolution;
- `prepareTraitsAndImpls`, which rejects non-public methods in a trait impl.

Do **not** filter `ProgramBuilder.visibleGlobals`, `Main.visibleGlobalsFor`,
or `ModuleEmitter`. Those lists exist so a module can declare cross-module
references the checker resolved legitimately in another file's context
(inlined functions, struct field defaults). Filtering them can produce an
undeclared external symbol. Visibility is a source-lookup rule, not a linkage
rule.

### Diagnostics

Existing "Unknown variable" / "Cannot resolve import" diagnostics remain the
fallback for an inaccessible name. Add direct messages for the two places
where the distinction is useful:

- `Cannot access private method 'name' of 'Struct'`
- `Cannot access internal field 'name' of 'Struct'`

Rejections:

- `Visibility is only allowed on file-scope declarations and struct members`
  for locals and parameters.
- `Trait methods are always public` for `private`/`internal` trait methods.
- `Unsupported construct: visibility modifier 'protected'` for `protected`.

## Standard library update

Treat `reference/Stdlib.md` as the public-API contract. Anything it documents
stays public; anything else that exists only to support the documented API
becomes `internal`; helpers used from exactly one file with no public inline
caller become `private`.

Per file:

- `wolin/heap.wtk` — internal: allocator state variables, `HEAP_STACK_RESERVE`,
  block helpers, and the `__closure*` ABI. Public: `Drop` and the documented
  `heap*` API.
- `wolin/reu_heap.wtk` — internal: BAM/cache state, lookup tables, and
  block/cache helpers. Public: documented allocator, pin/flush, scoped-borrow,
  status, and constant surface.
- `wolin/io.wtk` — internal: LFN/status helpers and undocumented `File` /
  `MemStream` helpers. Private where a helper is used in one file only.
  Fields of `File` and `MemStream` become `internal`. Public: documented
  enums, traits, constructors, and stream/File/MemStream methods.
- `util/meatloaf.wtk` — internal: `HttpClient`/`DosChannel` fields and the
  command/response plumbing (`prepareOpen`, `finishOpen`, `checkOpen`,
  `ensureOpen`, `finishIo`, `sendCmd`, `send*`, `beginResponse`, …). Public:
  documented client methods, JSON helpers, and error constants.
- `c64/hires.wtk` — internal: saved-state/banking variables, `plotRaw`, and
  undocumented `CPU_PORT_*` constants. Public: documented constants, maps,
  and drawing API.
- Other stdlib files — already documented as public API; mark only obvious
  file-local helpers `private` or package-internal `internal`.

Conflict policy: if an example or an in-repo test already uses a name the
classification would hide, keep the name `public` and add it to
`reference/Stdlib.md`. Do not edit examples or tests to accommodate hiding;
source compatibility wins.

Update `reference/Declarations.md`, `reference/Packages and imports.md`, and
`reference/Stdlib.md` where they describe modifiers or package-private
declarations.

## Approaches considered

- **Boundary:** package (chosen) vs a new `module` declaration vs whole
  compilation vs file-only. Whole compilation would not hide stdlib helpers;
  a module declaration adds new surface the user did not ask for; file-only
  makes `internal` redundant with `private`.
- **Surface:** top-level declarations plus struct fields and impl methods
  (chosen) vs top-level only vs full trait-method coverage. Top-level only
  leaves struct state and helper methods exposed; trait methods add vtable and
  default-body semantics with little benefit for this change.
- **Enforcement:** central visibility metadata checked at declaration
  lookup/member/call resolution (chosen) vs filtering when scopes are built vs
  post-resolution tree validation. Central checks reuse existing owner maps
  and keep one predicate; post-resolution validation would duplicate and miss
  import errors.

## Verification

New tests in `src/test/kotlin/pl/qus/wolin/sema/VisibilityTest.kt`:

- private function/global usable in its file, hidden from another file in the
  same package;
- internal function/global usable across files in one package, hidden from
  another package through both explicit and wildcard imports;
- explicit `public` accepted; `protected` still rejected;
- private/internal struct, trait, and enum hidden at the type level;
- private/internal field access through `this` and another receiver;
- private/internal inherent impl method calls;
- private/internal method in a trait impl rejected, `public` accepted;
- local and parameter visibility rejected;
- trait-method visibility rejected except `public`;
- two files in one package with the same private helper signature accepted;
- inline/generic and trait-default paths still resolve their own helpers.

Existing `ImportTest`, `MultiFileImportTest`, and `UnsupportedTest` must stay
green, with the modifier-catalogue cases updated to the new behaviour.

Standard library verification: compile the examples after annotating the
library (`make`), so every documented public name still resolves. Run the
compiler's targeted semantic tests first, then the full test suite.
