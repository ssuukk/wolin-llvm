# StrBuf and Rc-backed Immutable String Design

Date: 2026-12-27

## Goal

Provide two deterministic, non-GC string utilities for Wolin:

1. `StrBuf` — existing caller-owned bounded byte/UTF-8 buffer, shared through
   `GUIKIT` for GUI apps.
2. `RcStr` — immutable reference-counted byte string built on existing `Rc<T>`,
   with its own byte allocation freed by `Drop`.

## Non-goals

- No general GC, cycle collection, or managed `String`.
- No mutable `RcStr`; mutation stays in `StrBuf`.
- No concatenation, interning, or substring allocation API yet.
- No UTF-16; `RcStr` stores opaque bytes and preserves them verbatim.

## StrBuf

Existing implementation: `stdlib/wolin/strbuf.kt`.

- State: `addr: uword`, `len: ubyte`, `cap: ubyte` (4 bytes), caller-owned buffer.
- `cap` includes NUL; max data length is `cap - 1`; every mutator NUL-terminates.
- `attach(var buf: ubyte[], capacity)` resets `len`; `capacity == 0` touches no bytes.
- API stays unchanged: `clear`, `set`, `setBytes`, `append`, `appendByte`,
  `appendBytes`, `appendDec`, `appendHex`, `appendByteHex`, `truncate`,
  `truncateUtf8`, `byteAt`, `isFull`.
- GUI sharing: `examples/gui_os/build.sh` exports `strbuf.kt` from
  `guikit.wlib` slot 0. Apps using `StrBuf` include `wolin/strbuf.kt` in their
  source list and link `guikit.wlib.exports`.
- First migrated GUI app: `examples/gui_os/app_wifiprefs.kt` (`cmdSb` attached to
  `cmdBuf` with capacity 239, preserving max 238 command bytes).
- Keep `guiBuf*` helpers for one-shot formatting; use `StrBuf` for multi-step
  buffers or tracked length.

## Rc-backed immutable string

### Representation

`stdlib/wolin/rcstr.kt`, package `wolin`:

```kotlin
struct RcStr {
    var len: uword
    var data: uword
}

impl RcStr : Drop {
    fun drop() {
        if (this.data != 0) heapFree(this.data)
    }
}
```

- Public value type is `Rc<RcStr>`: 2-byte copyable handle; copies retain.
- `data` points to a separate `heapAlloc(len + 1)` block containing bytes plus
  trailing NUL. `len` excludes NUL.
- Payload is immutable after construction; fields are read-only by convention.
- Last release calls `RcStr.drop`, freeing `data`; compiler then frees the Rc
  header block.
- `RC_STR_MAX_BYTES: uword = 65529`; creation returns null/zero handle above it
  to keep `len + 1` within `heapAlloc`'s 65530-byte limit.

### API

- `rcStrTryNew(s: ubyte[]): Rc<RcStr>?` — copy NUL-terminated string; null on OOM.
- `rcStrTryNewBytes(src: ubyte[], count: uword): Rc<RcStr>?` — copy exactly
  `count` source bytes; null on OOM or count above `RC_STR_MAX_BYTES`.
- `rcStrNew(s: ubyte[]): Rc<RcStr>` and
  `rcStrNewBytes(src: ubyte[], count: uword): Rc<RcStr>` — same, returning a
  zero handle on OOM like `rcNew` (unrecoverable on use).
- `rcStrLen(s: Rc<RcStr>): uword` — byte length.
- `rcStrByteAt(s: Rc<RcStr>, idx: uword): ubyte` — byte or `0` if out of range.
- `rcStrCopyTo(s: Rc<RcStr>, var dst: ubyte[], dstSize: uword): uword` — copy up
  to `dstSize - 1` bytes, NUL-terminate when `dstSize > 0`, return copied count;
  `dstSize == 0` writes nothing and returns 0.
- `rcStrEq(a: Rc<RcStr>, b: Rc<RcStr>): bool` — length and byte equality.

`string` literals and `string` values convert implicitly to read-only `ubyte[]`,
so `rcStrNew(a"Hello")` works.

### Dependencies and build

- Requires `stdlib/wolin/heap.kt` (`Rc`, `rcTryNew`, `heapAlloc`, `heapFree`,
  internal `rdByte`/`wrByte`).
- Add `wolin/rcstr.kt` to `tools/wolin-build/src/resolve.rs` `STDLIB_ORDER`
  after `wolin/heap.kt`.
- Document in `reference/Stdlib.md`.

## Constraints

- No GC: immutable strings cannot form cycles; reference counting is enough.
- `RcStr` is for C64 RAM heap; >64 KiB / REU storage remains `ReuByteBuf`.
- OOM cleanup: if the Rc header allocation fails after data allocation, free the
  data block before returning null.
- Do not expose the raw `data` pointer as a `string`; callers use length/byteAt/
  copyTo unless they intentionally read fields.

## Validation

- IR compile test (`RcStrIrTest`): compiles actual `heap.kt` + `rcstr.kt` with an
  app using the full API; catches unresolved symbols/type errors without SDK.
- VICE integration test (`RcStrTest`): creation from string and explicit bytes,
  empty string, byteAt bounds, copyTo truncation/zero capacity, equality,
  shared handles, and heap fully freed after last release.
- Existing StrBuf/`app_wifiprefs` compile checks and wlib export check.
