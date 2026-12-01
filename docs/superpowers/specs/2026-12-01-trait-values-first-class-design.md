# Trait values first-class — Design

**Status:** proposed, not approved.
**Date:** 2026-12-01
**Scope:** `TODO.md` "This cycle" item 1 — trait returns and trait-typed
struct fields.

---

## 1. Intent

A trait value today is a *4-byte cell*: two 16-bit pointers, a data pointer and
a vtable pointer. The cell may live in a local, a global, a fixed address, an
array element, or a function parameter. It may not be **returned** from a
function, and it may not be **stored in a struct field**.

Those two gaps are the same gap. A trait value is a reference to a cell, and
the language currently allows a cell to exist only where the checker can name
its storage. Returning one and putting one in a struct both ask the same
question: *where does the cell live, and who owns it?*

This item makes the cell a first-class value in both positions. It does not
change how a trait value is represented, how a call dispatches, or what a
vtable is. It does not add traits to the type hierarchy.

**Why this item alone.** It is the smallest item of the six that the trait
TODO was split into, and it is a prerequisite in spirit for the rest: the
downcasting item needs a trait value that can be held anywhere and compared
against a known vtable; the hierarchy item needs to know what a trait-typed
field means when a struct implements several traits.

## 2. Goals

- A function may **return** a trait value: `fun make(): Shape { ... }`.
- A struct may have a **trait-typed field**: `struct Box { var shape: Shape }`.
- A trait value may be returned from a **method**, and from a function literal.
- A trait-typed field may be read, written, and assigned a struct that
  implements the trait.
- The whole thing works on the 6502: no dynamic allocator, no runtime
  library, no changes to the vtable.

## 3. Non-goals

- **No `is` / `as` on trait values.** Downcasting is a separate TODO item, and
  it depends on the hierarchy item settling the vtable shape.
- **No trait values in arrays of structs** — that falls out of the struct
  field work and is deliberately left to the same item, but it is not
  separately specified here.
- **No ownership, no lifetime, no borrowing rules.** A trait value stays a
  non-owning reference, exactly as today. The struct field is a *cell that
  holds a reference*, not a reference to a struct.
- **No change to the trait-typed parameter.** `fun f(s: Shape)` already works
  and keeps working with the same ABI.
- **No trait values in fixed-address hardware descriptions.** A fixed-address
  struct may not have a trait field; see §7.

## 4. The constraint that decides the design

**A trait value is the address of a cell, not the cell.**

Every use site says so:

| Site | Code | Meaning |
|---|---|---|
| `TypeMapper.ir(TRAIT)` | `IrType.Ptr` | a trait value is a pointer |
| `ExprEmitter.traitCell` | returns the address | the value *is* the cell address |
| `TypeChecker.typeSize(TRAIT)` | `4` | the cell is 4 bytes |
| `ModuleEmitter` globals | `[4 x i8]` | a trait global is a 4-byte cell |
| `StmtEmitter` locals | `alloca([4 x i8], 4)` | a trait local is a 4-byte cell |

An assignment to a trait value writes a cell *at* that address
(`ExprEmitter.storeTraitRef`): the data pointer and the vtable pointer are
stored into the cell. A call through a trait value reads the cell: the data
pointer and the vtable pointer are loaded *from* it.

So a trait value cannot be "returned" the way a `uword` is returned. Returning
the address would hand the caller a pointer to a cell that dies with the
callee's frame.

### What the backend can do

Measured against `mos-c64-clang` (llvm-mos SDK v23.2.0) on 2026-12-01:

| Construct | Backend result |
|---|---|
| `define [4 x i8] @f()` + `ret [4 x i8]` | accepted, compiles |
| `define i32 @f()` + `ret i32` | accepted, compiles |
| `define void @f(ptr sret([4 x i8]) %out)` | accepted, compiles |
| `ptr sret %out` (opaque, no pointee type) | **rejected** — "expected '('" |
| `alloca` in a mid-function block | accepted, compiles |

The 6502 has no 32-bit register file, so an `i32` value is passed and
returned through the zero-page `__rc` slots. It works, but it is the widest
value the language would ever move, and it costs the caller a scratch slot
per call.

## 5. Approaches

### A. Return the cell by value — `i32`

A trait return type becomes `i32` in LLVM: the low 16 bits are the data
pointer, the high 16 bits the vtable pointer. The cell is *packed* into a
single value, so the caller gets a copy, not a reference to a dying frame.

```
fun make(): Shape    →  define i32 @"app.make"()
```

The caller's `ret` site unpacks it: `val d = trunc i32 %v to i16`,
`val t = lshr i32 %v, 16`, `val vt = trunc i32 %t to i16`.

**Trade-offs.** Simple and self-contained: one scalar type, one ABI, no
out-parameter plumbing. The cost is that `i32` becomes the language's widest
value, on a machine whose native width is 8 or 16 bits, and every trait
return spends two extra zero-page slots. It also changes what a trait value
*is* at the IR level: a trait value is currently a `ptr` to a cell, and a
returned one would be a packed `i32`. Two representations for one concept.

### B. Return the cell by reference — caller-provided out-parameter

The callee receives a pointer to a cell the caller owns and writes the two
pointers into it. The callee's frame holds no part of the result.

```
fun make(): Shape    →  define void @"app.make"(ptr sret([4 x i8]) %out)
```

**Trade-offs.** The trait value stays exactly what it is today — the address
of a 4-byte cell — so there is one representation, and the caller chooses
where the cell lives (a local, a field, a global). The cost is that a trait
return is not an expression any more: it becomes a statement-plus-out-param,
so `if (c) make() else make()` and `val s = make()` both need special
shaping at every call site. The backend accepts `sret([4 x i8])` but not the
opaque `sret` spelling, so the pointee type has to be spelled out.

### C. Keep the current model — return the address, and let the caller own it

Return the *address* of a cell that the callee allocated in a static or
global area, and hand the address back.

**Trade-offs.** No ABI change at all. But it needs a place to put the cell.
There is no allocator, so it would be a fixed global slot per call site —
meaning the returned trait value is only valid until the next call to the
same function. That is a footgun, and it is invisible at the call site.

### Decision

**Approach A — return the cell by value, packed into `i32`.**

Reasons:

1. It keeps a trait return an **expression**. `val s = make()` and
   `if (c) a else b` both keep working as expressions, with no out-parameter
   plumbing at any call site. Approach B's call-site reshaping is the bulk of
   the work in that approach, and it spreads the special case through the
   checker, the emitter and the IR builder.
2. It removes the lifetime problem completely. A returned cell is a **copy**:
   the caller owns it, and the callee's frame may die. Nothing dangles, so
   there is no need for ownership or lifetime rules — which is a non-goal.
3. The backend accepts it, and I measured it: `i32` returns and arguments
   compile on the 6502 target.

The cost — a second representation for a trait value — is the price of the
first two. It is contained: only the *return* path and the *unpack* path
differ from today's model. A trait value in a local, a global, a field, an
array element or a parameter remains a `ptr` to a cell.

**Consequence.** The language has one value model and two spellings of it:
a trait value is a reference to a cell, and a trait *return* carries the
cell's contents rather than its address. The reference says so explicitly, so
that the next person does not mistake the `i32` for a mistake.

### The alternative worth naming

Approach B is the right answer if the language ever grows **trait values that
point at trait values** (a cell holding a cell) or **ownership**. Both are
out of scope now. If either lands later, the return path changes again — but
so does everything else.

## 6. What the implementation looks like

### 6.1 The type system

`WolinType` gains nothing. A trait type is already `TypeKind.TRAIT` with a
`traitName`, and `sizeOf` already says 4.

The change is in the **IR** layer, where a trait return type maps to `i32`
instead of `Ptr`. `TypeMapper.ir` currently maps `TRAIT -> IrType.Ptr`
because *every* trait value is an address. A trait return needs its own
mapping, so the mapper gains a second entry point:

```
fun ir(t: WolinType): IrType          // unchanged: TRAIT -> Ptr
fun irReturn(t: WolinType): IrType    // new: TRAIT -> I32
```

The two differ only for `TRAIT`, so every other type is unaffected, and the
existing call sites keep their behaviour.

**But `TypeMapper.ir` has three jobs, not two.** A builder who adds
`irReturn` and changes the wrong call sites will break trait-typed
*parameters*, which must keep passing a cell address:

| Job | Sites | Trait maps to |
|---|---|---|
| **Value** — the representation of a value in a register or a load | `ExprEmitter` (26 uses), `StmtEmitter` (6), `GlobalInitEmitter` (2) | `Ptr` (the cell address) |
| **Signature** — a `define`/`declare` return type | `ModuleEmitter.kt:116,134,321,332,427,459`, `LambdaEmitter.kt:57` | `I32` (the packed cell) |
| **Signature** — a `define`/`declare` *parameter* type | `ModuleEmitter.kt:90,130,323,334`, `LambdaEmitter.kt:54` | `Ptr` (the cell address) |

Only the *return type* rows change. The parameter rows must keep using `ir`,
because `fun f(s: Shape)` passes the address of the caller's cell and the
callee reads the same two pointers — that ABI is already correct and is not
touched by this item.

**Storage is a fourth case, and it does not change.** A trait global is
emitted as `global [4 x i8]` (`ModuleEmitter.kt:288`) and a trait array as
`[N x [4 x i8]]` (`:294`). Those are *cells*, not packed values, and they
stay `[4 x i8]`. A trait local is `alloca([4 x i8], 4)`
(`StmtEmitter.kt:140`). The packing is a property of the **return
convention**, not of the type.

The practical consequence: `irReturn` is used at exactly the signature
return sites, and nowhere else.

### 6.2 The checker

Three rejection sites currently say "A trait value cannot be returned":

- `TypeChecker.checkTraitDecl` — a trait method's return type.
- `TypeChecker.checkFunction` — a free function's return type.
- `TypeChecker.checkMethod` — an impl method's return type.

All three stop rejecting a trait return type.

**Struct fields.** `isStructFieldType` (`TypeChecker.kt:339`) admits
scalars, structs and arrays; `TRAIT` is added, with a size of 4 from
`typeSize`.

**Field initialisers.** A struct field's initialiser must be a literal
(`checkFieldInitialiser` → `checkFieldLiteral`), and a struct-typed field
cannot have one at all. A trait field follows the struct rule: a trait-typed
field has **no initialiser**. The cell starts empty, and the program must
assign it before reading it. This mirrors how a struct field behaves today
and avoids inventing a default vtable.

**Assigning to a trait field.** `ExprEmitter.emitAssign` has a branch for
`MemberAccess` targets that stores the value with `TypeMapper.ir(field.type)`
— which for a trait field would be `Ptr`, i.e. storing the *address* of the
source cell rather than the cell's contents. That is wrong: assigning
`box.shape = p` must write p's address and p's vtable into `box.shape`, the
same way `storeTraitRef` writes a cell for a local or an array element.

So the member-assignment branch needs a trait case that calls `storeTraitRef`
with the field's address, exactly like the `VarRef` and `ArrayAccess`
branches already do. The field's address is `memberAddress(target)` — the
same helper the other branches use.

**Reading a trait field.** `ExprEmitter.emitMemberAccess` (`ExprEmitter.kt:785`)
emits a **load** of the field: `load $ty, ptr %p`. For a trait field the
field's *contents* are the four cell bytes, so a plain load would read the
cell's bytes as if they were a pointer — an 8-byte read from a 4-byte field,
and the wrong value besides.

A trait field read must yield the field's **address**, not its contents.
That is exactly what the trait *array element* read already does:
`emitArrayAccess` returns `traitElementPtr(a)` for a trait element
(`ExprEmitter.kt:918-919`) — the address of the cell, no load. A trait field
follows the same rule: `emitMemberAccess` needs a trait branch that returns
`memberAddress(e)`.

This is the same shape as a trait local: `StmtEmitter.kt:140` allocas a
4-byte cell and the *value* of the local is that cell's address.

**Return type checking.** A `return` of a struct where the return type is a
trait needs the *coercion* rule: a struct that implements the trait is
assignable to a trait-typed position. That rule already exists for trait
*storage* (`checkTraitValue`) but not for a return.

The change is in `checkStmt`'s `ReturnStmt` branch (`TypeChecker.kt:1227-1242`),
not in `checkExpr`. `checkExpr` rejects a struct-typed expression outright
when `allowStruct` is false (`TypeChecker.kt:1497-1499`), *before* any
coercion could apply. So the return path needs `checkExpr(value, expected,
allowStruct = true)` followed by an explicit coercion check that accepts a
struct implementing the trait.

The same coercion is needed for `val s: Shape = p` in a local — which
already works, because `checkTraitValue` handles it (`TypeChecker.kt:860`).

**Trait-typed expression positions.** An `if`-expression or a
`when`-expression whose branches are structs, in a trait-typed position, has
the same `allowStruct` problem, plus one more.

`checkBranch` calls `checkExpr(last.expr, expected)` with `allowStruct`
defaulting to false (`TypeChecker.kt:1413`), so `if (c) p else q` in a
trait-typed position fails with "A struct value is not first class" —
verified by running the compiler.

The second problem is unification. `checkIfExpr` sets the expression's type
to `sameType(thenType, elseType) ? thenType : Types.unit`
(`TypeChecker.kt:2083`). Two structs of *different* types are not the same
type, so the result would be `unit` even though both implement the trait.
The branch types must be *coerced to the expected trait type* before they
are compared, not merely compared. `checkWhenExpr` has the same shape
(`TypeChecker.kt:1351`).

### 6.3 The emitter

**The return site.** A `return` of a trait value emits a *packed* `i32`:
the data pointer and the vtable pointer, 16 bits each.

```
%cell = <address of the trait cell>          ; e.g. %local or %field
%data = load ptr, ptr %cell
%vt   = load ptr, ptr %cell+2
%d16  = ptrtoint ptr %data to i16
%v16  = ptrtoint ptr %vt to i16
%lo   = zext i16 %d16 to i32
%hi   = zext i16 %v16 to i32
%sh   = shl i32 %hi, 16
%packed = or i32 %lo, %sh
ret i32 %packed
```

The emitter already has the cell address and the two loads
(`storeTraitRef` does the mirror image). A new `packTraitCell(cell)` helper
does this.

**The call site.** A call to a trait-returning function yields an `i32`.
The caller needs an *unpacked* trait value, because the rest of the language
expects the address of a cell. So the call site allocates a 4-byte cell,
unpacks the `i32` into it, and yields the cell's address.

```
%cell = alloca [4 x i8]          ; in the ENTRY block — see below
%r    = call i32 @"app.make"()
%d16  = trunc i32 %r to i16
%v16  = lshr i32 %r, 16
%v16b = trunc i32 %v16 to i16
%dp   = inttoptr i16 %d16 to ptr
%vp   = inttoptr i16 %v16b to ptr
store ptr %dp, ptr %cell
store ptr %vp, ptr %cell+2
; the call yields %cell
```

This is the one place where the two representations meet. The caller pays
one `alloca` and a few instructions per trait-returning call.

#### The cell must be allocated in the entry block

The cell's address escapes the function — it *is* the call's value — so the
`alloca` cannot be a scratch slot that LLVM may sink or reuse. It has to be
a real allocation whose lifetime is the whole frame.

**I measured the actual behaviour on the llvm-mos backend** (SDK v23.2.0,
`mos-c64-clang -target mos -O2 -S`), because this is the constraint most
likely to be wrong:

| Form | Generated 6502 code |
|---|---|
| `alloca` in the **entry** block | one stack-pointer adjustment, in the entry block. |
| `alloca` in a **loop body** | LLVM **promotes the `alloca` out of the loop** — it does not appear in the final assembly at all, and the frame is adjusted once. |

The second row held in every variant I tested, including the one designed to
prevent promotion: storing *every* iteration's cell address into a global
array, so all the cells stay live simultaneously and LLVM cannot merge them.
The `alloca` was still hoisted, the frame was still adjusted once, and the
6502 code was identical to the entry-block form.

**So there is no per-iteration stack growth.** A mid-block `alloca` does not
leak the 6502 stack. I ran the program under VICE with 50 000 iterations
and the canary byte next to it survived intact.

The compiler's own convention is nevertheless the right guide: every
`alloca` sits in the entry block (`StmtEmitter.kt:79`: "The entry-block
`alloca` of every local declaration of the function"; `StmtEmitter.kt:132-143`
fills them before the body is emitted). Following it keeps the emitter's
model simple — one place decides where storage lives — and it costs nothing,
because the backend would hoist the allocation anyway.

**Consequence.** The call site cannot allocate on the fly if the cell is to
follow the convention. A trait-returning call's cell is a slot known before
the body is emitted — the same mechanism `localSlots` provides for `var`
declarations. The natural rule: **one cell per trait-returning call site in
the function**, allocated in `startFunction` next to the local slots.

That rule does cost 4 bytes of 6502 stack per trait-returning call site, and
the C64's stack is 4 KiB. A function with many such call sites eats into it.
A **single** reusable cell per function would be cheaper but unsound — two
live trait values in the same function would alias. The per-call-site rule is
the correct one; the stack cost is real and is recorded in the risk table.

**A discarded trait-returning call.** If the call's value is unused, the
unpack is dead code, and **LLVM removes the whole thing**: I measured a
discarded call's cell as absent from the final assembly, with an instruction
count identical to the version that never allocated a cell at all — even
with the cell in the entry block and the write inside a loop.

So the question is not "does a discarded cell cost stack" — it does not — but
"does the compiler reserve a slot for it anyway".

The rule to adopt: **a cell is reserved for every trait-returning call
site, including the discarded ones.** The asymmetry decides it. Over-allocating
costs nothing at runtime, because the backend removes the cell. Under-allocating
costs a **lost value**: a call whose value *is* used but which was judged
"discarded" would silently lose its result.

There is also an edge case that a used/discarded analysis has to get right:
the last expression of a **function literal** is an `ExprStmt` whose value
*is* used, because the literal's value is its last expression. The blunt
rule has no such edge case.

**A trait value used as a trait value.** Because a returned trait value
unpacks into a fresh cell at the call site, the result behaves exactly like
any other trait value: it can be assigned to another trait-typed location,
passed as a parameter, stored in a field, or called through. The
`storeTraitRef` path already handles a `TRAIT`-typed source by copying the
two pointers out of the source cell, so an unpacked cell is copied correctly.

#### A trait method that returns a trait — the vtable entry type

A trait impl method may itself return a trait value. Its call goes through
the vtable (`ExprEmitter.kt:980-996`), and this is the one place where the
packed representation leaks into a data structure.

The vtable is `[N x ptr]` of plain code pointers, and every entry is
currently emitted as `ptr` (`ModuleEmitter.kt:179`:
`"ptr @\"${methodSymbol(prefix, it)}\""`). With LLVM's opaque pointers the
*table* type stays uniform — good — but the **callee** must return the type
the **call site** expects. The call site declares the call's result type
from the expression's type (`ExprEmitter.kt:996`:
`b.call(TypeMapper.ir(e.type), fn.name, args)`), and the callee returns
`i32` for a trait-returning method. The two must agree.

Two sub-problems:

1. **The vtable entry's type.** The entry for a trait-returning method must
   be a pointer to an `i32`-returning function. With opaque pointers the
   entry spelling does not change, but the *declaration* of the method —
   which is what a call through the vtable binds to — must say `i32`.
2. **The slot's index.** The slot is the method's index in the trait
   (`Ast.kt:245`, `expr.traitSlot`), so a trait-returning method still
   occupies exactly one slot and the slot layout does not change. This is
   why the hierarchy item can still choose the slot layout later.

**The infinite regress.** A trait method that returns *the same trait* would
need a trait value to return, and there is no base case. The rule that
keeps this finite: **a trait method may return a trait, but the returned
trait must not be the trait being declared** — or, more simply, a trait
method's return type may be any trait *except its own*. The design takes the
simpler rule: **a trait method may not return its own trait.** A method
returning a *different* trait is allowed, and that is what makes the vtable
entry type vary.

This is the most intricate interaction in the item, and it is why the vtable
entry type is called out here rather than left to the builder.

**Fixed-address functions.** A fixed-address function returns a value in a
CPU register. There is no register that can hold a 4-byte cell, so a
fixed-address function **cannot** return a trait value. This stays
rejected, with its own message.

### 6.4 The struct field

A trait-typed field is a 4-byte cell inside the struct's packed layout.
`typeSize(TRAIT) = 4` already, so the layout code needs no change.

The field's storage is filled by the assignment path (§6.2). A struct with a
trait field and no initialiser needs no default-writing code:
`structNeedsInitialisation` looks at `field.init != null`, and a trait field
has no initialiser, so nothing is written — the cell stays zero, which is
"no data pointer, no vtable". Reading it before assignment is a runtime
fault; the same is true of an unassigned trait local today.

**Volatility.** Field access through `this` is volatile (a method is shared by
every instance, so it cannot know whether the receiver is fixed-address
hardware). A trait field read inside a method yields the field's *address*,
not a load — so there is no load to make volatile. The volatility applies to
the *cell's contents*, which are read when the trait value is called through:
`emitCall`'s trait path loads the data and vtable pointers from the cell
(`ExprEmitter.kt:983-992`). If the cell lives in a fixed-address struct,
those loads must be volatile. The existing `isFixedStorage` check
(`ExprEmitter.kt:773-783`) already answers "is this receiver fixed-address?"
and follows `MemberAccess` to its receiver, so the trait cell's loads can
use it.

**A trait field in a fixed-address struct.** Rejected (§7), so the
fixed-address case for a trait cell is only reachable through a fixed-address
*variable* of trait type — which is already supported today.

**Struct arrays.** A `Shape[4]` array of trait cells is 16 bytes of cells.
The array-of-structs path already sizes elements by `typeSize`; a trait
element is 4 bytes.

## 7. What is deliberately rejected

| Construct | Why |
|---|---|
| A trait-typed struct field **with an initialiser** | The initialiser would have to be a literal; a trait value is a reference. Same rule as a struct-typed field. |
| A fixed-address function returning a trait | No CPU register holds a 4-byte cell. |
| A trait field in a fixed-address struct | The struct's fields each carry their own address; a trait field has no fixed address of its own. |
| A trait value compared for equality | Out of scope; unchanged from today. |
| `is` / `as` on trait values | The downcasting TODO item. |
| A trait method returning **its own** trait | An infinite regress — the method would need a trait value of the trait it returns. A method returning a *different* trait is allowed (§6.3). |

## 8. Testing

**Sema tests** (`src/test/kotlin/pl/qus/wolin/sema/TraitTest.kt`):

- A function may declare a trait return type.
- A struct may declare a trait field.
- A trait field may not have an initialiser.
- A fixed-address function may not return a trait.
- `return p` where `p` implements the trait is accepted; a struct that does
  not implement it is rejected.
- A trait field may not be assigned a struct that does not implement the trait.
- A trait method may not return its own trait (§7).
- `if (c) p else q` in a trait-typed position unifies to the trait type,
  with branches of *different* struct types (§6.2).
- A trait-typed **parameter** is still a cell address: `fun f(s: Shape)`
  keeps working unchanged (§6.1).

**IR tests**: the emitted module for a trait return contains a packed `i32`
return; a trait field assignment writes two pointers; a trait field *read*
yields the field's address, not a load of its contents (§6.2); the cell for a
trait-returning call is allocated in the **entry** block (§6.3).

**Integration tests** (`src/test/kotlin/pl/qus/wolin/it/TraitTest.kt`) — these
run on a real 6502 under VICE, so they are the ones that prove the ABI:

- A function returns a trait value; the caller calls a method through it and
  gets the right answer.
- A struct holds a trait field; the field is assigned a struct and the method
  is called through the field.
- A trait value returned from a method of a trait impl.
- A trait value in a struct array.
- **A trait-returning call inside a loop.** This proves the cell survives
  repeated use: the call's result is used on every iteration, and the
  program must still produce the right answer after enough iterations to
  exhaust the stack if the cell were leaked.

**The regression catalogue** (`UnsupportedTest.kt`) keeps its current entries
for the constructs that stay unsupported — in particular the two
"type operation" and "infix function call 'is'" entries, which belong to the
downcasting item.

## 9. Risks

| Risk | Likelihood | Mitigation |
|---|---|---|
| The `i32` return is slower or larger than expected on the 6502 | Low | Measured: the backend compiles it. The cost is two zero-page slots per call. If it shows up in a profile, approach B is the fallback, and the checker changes are the same either way. |
| The two representations of a trait value confuse a later change | Medium | The reference states both explicitly, and the unpack path is one function. |
| A trait field read before assignment faults at runtime | Medium | Inherent to a reference type with no default. The same is true of trait locals today. |
| The coercion rule (struct → trait) leaks into positions it should not | Low | The rule is applied only where a trait type is expected, and it already exists for trait-typed storage. |
| **The 6502 stack is exhausted by the entry-block cells** | Medium | 4 bytes of stack per trait-returning call site, on a 4 KiB stack. A function with 1000 such call sites overflows. The rule is per call site, so the cells do not alias. If this bites, the fix is a *scope* rule (one cell per trait type per function) rather than a change to the return convention. |
| **The cell is allocated outside the entry block** | Low | Measured: LLVM promotes a mid-block `alloca` out of the loop, so there is **no** per-iteration stack growth (§6.3). The risk is not a leak but an inconsistency with the compiler's convention, which keeps the emitter's model simple. |
| The vtable entry type for a trait-returning method is wrong | Medium | The call site declares the result type and the callee returns it; a mismatch is a malformed module that the LLVM verifier rejects. The fix is `irReturn` at the vtable's method-declaration sites, covered by §6.1's table. |
| A trait method returning its own trait creates an infinite regress | Low | Rejected explicitly (§7). |

## 10. What the builder still has to decide

- Whether the packed cell is built by a helper in `ExprEmitter` or by the IR
  builder. `ExprEmitter` is the more natural home: it already knows how to
  find a cell address.
- Whether the unpack at the call site goes in `ExprEmitter.emitCall` or in
  `StmtEmitter`, where the caller's local slots are known. The cell
  allocation has to happen in `StmtEmitter.startFunction` (§6.3), so the two
  halves probably do not live in the same place.
- Whether a discarded trait-returning call reserves a cell (§6.3) — **settled: it does**, because the backend removes a never-read cell at no cost, while missing a needed one loses a value.
- The exact wording of the diagnostics for the rejected constructs in §7.
