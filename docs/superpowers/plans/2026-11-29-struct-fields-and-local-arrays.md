# Struct fields, field initialisers, local arrays, nested access Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Struct fields may be structs or arrays and may carry literal initialisers; local arrays live on the stack; nested member access works.

**Architecture:** The checker computes recursive packed layouts, rejects recursive containment, types field initialisers, and drops the fixed-address requirement for locals. The IR emitter treats a struct field as an address, allocates local arrays as stack blobs, and writes field defaults at the declaration (globals: the file init function).

**Tech Stack:** Kotlin 21, ANTLR 4.13, hand-written LLVM-IR, LLVM-MOS, JUnit 5, VICE.

**Spec:** `docs/superpowers/specs/2026-11-29-struct-fields-and-local-arrays-design.md`

## Global Constraints

- Packed layout, declaration order, no padding.
- Field initialisers are literals only: integer, character, real, boolean,
  string, negated literal, or a list of those for an array field.
- Recursive struct containment is a compile error.
- A field array has one dimension; arrays of arrays are rejected.
- Array fields cannot be assigned as a whole.
- A local array without a fixed address is stack storage.
- Existing exact diagnostics and fixed-address IR forms stay valid.

## Review Focus

1. A recursive struct must fail in the checker, not recurse forever. → Task 1.
2. A nested field store through a fixed-address root must stay volatile. → Task 3.
3. A local array initialiser must not use the fixed-address store path. → Task 3.
4. A field initialiser of the wrong type must fail before IR emission. → Task 1.
5. A field array must be addressed, never loaded as a pointer slot. → Task 3.

---

### Task 1: Layout, field types, initialisers

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/StructTest.kt`

**Interfaces:**
- Consumes: `StructDecl.fieldOffsets`, `GlobalDecl.init`.
- Produces: `prepareStruct` with recursive layout and initialiser checks; field size via `typeSize`.

- [ ] **Step 1: Write failing sema tests**

Add tests for a struct field, an array field, a literal initialiser, a
recursive struct rejection, an array-of-array rejection, and a wrong
initialiser type.

- [ ] **Step 2: Run them and watch them fail**

`./gradlew test --tests 'pl.qus.wolin.sema.StructTest'`

- [ ] **Step 3: Implement layout and checks**

Replace the scalar-only field test with scalar/struct/array. Prepare nested
structs recursively with a visiting set. Use `typeSize` for offsets. Validate
field array counts with `validateArrayType`. Type literal field initialisers
against the field type and set each literal's type.

- [ ] **Step 4: Run the test class**

`./gradlew test --tests 'pl.qus.wolin.sema.StructTest'`

### Task 2: Local arrays and lvalue rules

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/sema/TypeChecker.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/StructTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/ArrayInitTest.kt`

**Interfaces:**
- Consumes: `arrayLength`, `validateArrayType`.
- Produces: local arrays accepted without `FixedArray`; array-field assignment rejected; nested `val` root rejection.

- [ ] **Step 1: Write failing tests**

A local `ubyte[4]` and a local `Point[ubyte, 4]` are accepted. A local array
with a list is accepted. `s.arr = other` is rejected. `val p: P;
p.inner.x = 1` and `p.arr[0] = 1` are rejected.

- [ ] **Step 2: Run and watch them fail**

`./gradlew test --tests 'pl.qus.wolin.sema.StructTest' --tests 'pl.qus.wolin.sema.ArrayInitTest'`

- [ ] **Step 3: Implement**

Delete the three `local arrays need a fixed address` checks. Reject an
assignment whose target is a member of array type. Walk an lvalue's member
chain to its root variable for the `val` rule.

- [ ] **Step 4: Run the test classes**

Same command as Step 2.

### Task 3: IR for nested access, arrays, defaults

**Files:**
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ExprEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/StmtEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/GlobalInitEmitter.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/ir/ModuleEmitter.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/ir/StructIrTest.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/it/StructTest.kt`

**Interfaces:**
- Consumes: `StructDecl.size`, `.fieldOffsets`, `.fields`, `arrayLength`.
- Produces: `ExprEmitter.structNeedsInitialisation(StructDecl): Boolean`, `ExprEmitter.emitStructDefaults(IrValue, StructDecl, Boolean)`, `ExprEmitter.emitArrayStructDefaults(IrValue, WolinType, Boolean)`.

- [ ] **Step 1: Write failing IR tests**

Nested access emits two GEPs; an array field member is a base pointer; a local
array is an `alloca`; a struct field initialiser is a store in the init
function and at a local declaration.

- [ ] **Step 2: Run and watch them fail**

`./gradlew test --tests 'pl.qus.wolin.ir.StructIrTest'`

- [ ] **Step 3: Implement**

Make a member access a struct base (recursive). A field of array type emits
its address. Allocate local arrays from their element type and count. Emit
defaults recursively; globals do it in the init function, locals at the
declaration, fixed-address roots volatile.

- [ ] **Step 4: Run IR and VICE struct tests**

`./gradlew test --tests 'pl.qus.wolin.ir.StructIrTest' --tests 'pl.qus.wolin.it.StructTest'`

### Task 4: Docs and full verification

**Files:**
- Modify: `../../../reference/REFERENCE.md`
- Modify: `TODO.md`

- [ ] **Step 1: Update the reference**

Document struct/array fields, literal field initialisers and when they run,
nested member access, local arrays on the stack, and the array-field
assignment rule. Remove the corresponding TODO item.

- [ ] **Step 2: Run the focused suites**

`./gradlew test --tests 'pl.qus.wolin.sema.*' --tests 'pl.qus.wolin.ir.*' --tests 'pl.qus.wolin.it.StructTest'`
