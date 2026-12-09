# REU Heap Allocator, `sizeOf`, and Scoped Borrow — Design

**Status:** implemented.
**Date:** 2026-12-07.
**Scope:**
1. Compiler builtin `sizeOf<T>()` / `sizeOf(expr)` yielding compile-time `uword` byte size.
2. Compiler-lowered scoped borrow constructs `reuRead<T>(handle) { v -> ... }` and `reuWrite<T>(handle) { v -> ... }` with automatic LIFO `reuUnpin` across normal exit and non-local control flow (`return`, `break`, `continue`, `return@`).
3. Standard library REU heap allocator and C64 cache manager in `stdlib/wolin/reu_heap.wtk` (two-level BAM over 256-byte REU blocks up to 16 MiB + 8-slot 2 KiB C64 RAM LRU/pin cache).

---

## 1. Intent

The C64 CPU only addresses 64 KiB directly, while a Commodore RAM Expansion Unit (`c64/reu.wtk`) provides 128 KiB–16 MiB via 24-bit addresses and 1-byte/cycle DMA (`STASH`, `FETCH`, `SWAP`, `COMPARE`). Wolin already supports `udword` (32-bit unsigned integers) and local dynamic memory-attached variables (`var x: T^(expr)`, `var s: Struct^(expr)`, `val slice: T[]^(expr)`).

Combining two lightweight compiler primitives (`sizeOf` and scoped borrow lowering) with a REU heap manager in `stdlib/wolin/reu_heap.wtk` lets Wolin programs allocate, read, mutate, cache, and free objects and buffers in REU RAM safely—without transparent per-dereference DMA overhead, pin leaks, or dangling `^addr` views.

---

## 2. Compiler Feature 1: `sizeOf`

### 2.1 Surface Syntax and Semantics
- `sizeOf<Type>()` — compile-time `uword` byte size of `Type` (scalars, `struct`s, fixed-size arrays `T[N]` / `T[idx, N]`, traits = 4, function pointers = 2, `string` = 2).
- `sizeOf(expr)` — compile-time `uword` byte size of `expr`'s type (type-checked with `allowStruct = true`; `expr` is not evaluated at runtime).
- Always has type `uword` so constant values are uniform across type sizes (matching `addrOf(): uword` and `reu.transfer(..., length: uword)`).
- Rejects:
  - `unit` and unsized array slice types `T[]` (`"Cannot take sizeOf unsized type ..."`).
  - Types with location specifiers inside `<...>` (`"sizeOf type cannot have a location"`).
  - Sizes `> 65535` (`"sizeOf(...) = <N> exceeds uword range"`).
  - Trailing lambdas or invalid argument combinations (`sizeOf<T>()` takes 0 value args; `sizeOf(expr)` takes 0 type args and 1 value arg).
- Constant-folds in `ConstFolder`, `ConstEvaluator`, `const val`, `enum` entries, and global initialisers; emits an immediate `i16` constant in IR.

---

## 3. Compiler Feature 2: Scoped Borrow (`reuRead` / `reuWrite`)

### 3.1 Surface Syntax and Semantics
- `reuRead<T>(handleExpr) { v -> body }` — read-only scoped borrow.
  - `v` is bound as `val v: T^(addr)` (`isVal = true`, and `isReadOnlyElements = true` so `v[i] = ...` / `v[i]++` on array/slice views are also rejected).
- `reuWrite<T>(handleExpr) { v -> body }` — mutable scoped borrow.
  - `v` is bound as `var v: T^(addr)` (`isVal = false`), marking the backing cache slot dirty.
- Both constructs are **expressions of type `bool`** (usable either as standalone statements via `ExprStmt` or in conditions such as `if (!reuWrite<Enemy>(h) { ... })`):
  - Evaluates `handleExpr` (must be `udword`) **once** into a hidden local slot.
  - Calls `wolin.reuPinRead(handle)` or `wolin.reuPinWrite(handle)` to swap the object into a C64 cache slot (if not already cached) and increment its pin count, returning a `uword` C64 address (`0` on null handle or exhausted cache).
  - If `addr != 0`: binds `v` at `inttoptr i16 addr to ptr`, executes `body` **inline in the enclosing function's frame** (so enclosing locals, `return`, `break`, `continue`, and labels work normally), automatically calls `wolin.reuUnpin(handle)` on **every** exit path, and evaluates to `true`.
  - If `addr == 0`: skips `body` and `reuUnpin`, preventing writes to `$0000` (6510 DDR), and evaluates to `false`.

### 3.2 Restrictions
- Requires a single type argument `<T>`, one `udword` value argument (`handle`), and one single-parameter trailing block `{ name -> ... }`.
- `T` cannot be `unit`, `string`, or a `trait` (`rejectTraitFieldAtFixedAddress` applies, matching local `T^(expr)`).
- Requires `stdlib/wolin/reu_heap.wtk` (`reuPinRead`, `reuPinWrite`, `reuUnpin`) in the linked program; missing functions report a clear semantic error naming `stdlib/wolin/reu_heap.wtk`.

### 3.3 Exit-Path Cleanup Semantics (IR)
- `StmtEmitter` maintains `activeBorrows: ArrayDeque<BorrowScope>`.
- Normal fallthrough of `body`: pops the borrow scope and calls `reuUnpin(savedHandle)`.
- `return` / `return expr` / `return@addr`: evaluates `expr` (if any) **before** unpinning (while `v` is still pinned), emits `reuUnpin` for all `activeBorrows` in LIFO order (innermost first), then emits `ret` / `return@`.
- Unlabelled `break` / `continue`: emits `reuUnpin` in LIFO order for every `BorrowScope` opened *inside* the target loop (`scope.loopDepth >= loops.size`).
- Labelled `break@lbl` / `continue@lbl` / `return@lbl`: compares `activeBorrows` against the target label's enclosing borrow set (`labelBorrowDepths[lbl]`) and unpins all active borrows exited by the jump in LIFO order.
- `LocalDecl`, `ForStmt`, `TraitCell`, and `LabelStmt` inside `ScopedBorrowExpr.body` are collected into the entry-block `alloca` and label-reservation passes just like `IfExpr`/`WhenExpr`.

---

## 4. Standard Library: `stdlib/wolin/reu_heap.wtk`

### 4.1 Handle Encoding (`udword`, `REU_NULL = 0`)
- Block size is **256 bytes** (`REU_BLOCK_SIZE = 256`).
- A valid handle packs two `uword`s into an `udword`:
  - `handle.lo` (`uword`, bits `0..15`): `startBlock` (`1..65535`, covering up to 16 MiB with `reuAddr = udword(0, startBlock) shl 8` — zero multiplication on 6502). Block `0` (`0x000000..0x0000FF`) stays reserved for `c64.reu.reuScratch`.
  - `handle.hi` (`uword`, bits `16..31`): exact `byteSize` (`1..65535`).
- `REU_NULL: udword = 0` is unambiguously invalid (`startBlock == 0`).
- Block count is `((byteSize - 1).hi.toUword()) + 1`, so `reuFree(handle)` needs no REU read to recover allocation length, and `swapIn`/`swapOut` transfer only `byteSize` bytes (e.g. 16 bytes for a 16-byte struct).

### 4.2 Probing and Two-Level BAM
- `reuHeapInit(): bool`:
  1. Probes REU presence in Bank 0 (`0x000000`, saving/testing `0x5AA5`).
  2. Probes installed REU size in 64 KiB banks (`1, 2, 4, 8, 16, 32, 64, 128`, else `256` banks = 16 MiB) by checking wraparound into Bank 0.
  3. Initializes a **two-level BAM**:
     - The full BAM lives in REU Bank 0 starting at Block 1 (`0x000100`), 1 bit per 256-byte block (at most 32 pages × 256 B = 8 KiB for a full 16 MiB REU; only 1 page for 128–512 KiB REUs).
     - C64 RAM keeps a single 256-byte cached BAM page (`bamBuf: ubyte[256]`) plus a 32-bit `bamFullMask: udword` (1 bit per 512 KiB BAM page) and `bamPageFreeCount` tracking.
     - Block 0 (`reuScratch`) and Blocks `1..bamPageCount` (the BAM itself) are marked allocated (`1`) at init.
- `reuAlloc(bytes: uword): udword`:
  - Returns `REU_NULL` (`0`) if heap unavailable or `bytes == 0`.
  - Computes `neededBlocks = (bytes - 1).hi.toUword() + 1`.
  - Finds a contiguous run of `neededBlocks` zero bits in the BAM (cross-BAM-page runs supported), marks them `1`, flushes dirty BAM page(s), and returns `udword(bytes, startBlock)`.
- `reuFree(handle: udword): bool`:
  - Returns `false` if `handle == 0`, out of range, or currently pinned in C64 cache (`pinCount > 0`).
  - If unpinned in cache, discards its cache slot without writing dead bytes back to REU.
  - Clears `neededBlocks` bits starting at `startBlock` in the BAM.

### 4.3 C64 Cache Pool (`8 × 256 B = 2048 B`)
- `REU_CACHE_SLOTS = 8`, `reuCache: ubyte[uword, 2048]`.
- Supports both single-slot (`<= 256 B`) and contiguous multi-slot (`257..2048 B`) allocations!
- Slot metadata per slot `0..7`:
  - `slotBlock: uword[8]` (`0` = free, else `startBlock` of entry head)
  - `slotSpan: ubyte[8]` (`0` = free or continuation, `1..8` = slot count of head)
  - `slotPinCount: ubyte[8]` (supports nested pins of the same handle)
  - `slotDirty: bool[8]`
  - `slotByteSize: uword[8]`
  - `slotStamp: uword[8]` (LRU stamp)
- `reuPinRead(handle: udword): uword` / `reuPinWrite(handle: udword): uword`:
  - On cache hit: increments `slotPinCount`, sets `slotDirty = true` if write, updates `slotStamp`, returns C64 slot address (0 DMA cycles).
  - On cache miss: finds an `n`-slot contiguous window `[i .. i+n-1]` with no pinned entries (minimizing victim LRU stamp), `swapOut`s any dirty evicted entries, `swapIn`s `byteSize` bytes from `udword(0, startBlock) shl 8` into `reuCache[i * 256]`, sets `pinCount = 1`, `dirty = isWrite`, and returns C64 address. Returns `0` if `handle == 0`, `byteSize > 2048`, or all candidate windows contain pinned slots.
- `reuUnpin(handle: udword)`: decrements `slotPinCount` (keeps data cached in RAM for subsequent hits until evicted).
- `reuFlush(handle: udword)` / `reuFlushAll()`: writes dirty cached data back to REU immediately without evicting.
- Introspection helpers: `reuHeapAvailable(): bool`, `reuTotalBlocks(): udword`, `reuFreeBlocks(): udword`, `reuTotalBanks(): uword`.

---

## 5. Testing & Documentation Seams

1. **Sema tests (`SizeOfTest`, `ScopedBorrowTest`):**
   - `sizeOf` for scalars, structs (with `@offset`/`pad`), arrays, traits, folding in `const val`, and invalid targets (`unit`, `T[]`, `> 65535`).
   - `reuRead` / `reuWrite` type checking, `val`/read-only element enforcement in `reuRead`, `var` mutability in `reuWrite`, missing `<T>`, non-`udword` handle, missing `reu_heap.wtk` diagnostic.
2. **IR tests (`SizeOfIrTest`, `ScopedBorrowIrTest`):**
   - `sizeOf` lowers to constant `i16`.
   - `reuRead`/`reuWrite` emits null-guard (`icmp ne i16 ..., 0`), `reuPinRead`/`reuPinWrite`, `reuUnpin` on normal exit, before `ret`, on `break`/`continue`, and LIFO order for nested borrows.
3. **VICE 6502 + REU hardware integration tests (`ReuHeapItTest`):**
   - Extends `ViceRunner` with optional `extraArgs: List<String>` to boot `x64sc` with `-reu -reusize 512` (and `-reusize 128` / no-REU probe fallback).
   - Verifies: probe/size detection, `alloc`/`free` + coalescing, `reuWrite<Struct>` + `reuRead<Struct>` persistence across cache eviction (> 8 objects thrashing the 8-slot cache!), nested borrows, early `return` / `break` / `continue` auto-unpinning, and multi-slot array (`> 256 B`) round-trip.
4. **Docs & Example:**
   - Update `../../../reference/REFERENCE.md`, `Makefile` (`STDLIB` or pinball/new example `examples/reu_heap.wtk`).
