# StrBuf and Rc-backed Immutable String Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Keep `StrBuf` shared through `GUIKIT`, add a tested `Rc<RcStr>` immutable string to `wolin`, and document both.

**Architecture:** `StrBuf` remains caller-owned bounded storage in `stdlib/wolin/strbuf.kt`, exported by `guikit.wlib` slot 0. `RcStr` is a `Drop` payload holding `len` and a separate heap byte block; `Rc<RcStr>` provides copyable shared ownership and frees the byte block when the last handle releases.

**Tech Stack:** Kotlin 2.2.10/Gradle test harness, Wolin stdlib `.kt`, LLVM-MOS SDK for real link/VICE tests.

**Spec:** `docs/superpowers/specs/2026-12-27-strbuf-rcstr-design.md`

## Global Constraints

- No GC; `RcStr` uses existing `Rc<T>` refcount and `Drop`.
- `RcStr` bytes are opaque and NUL-terminated in backing storage; `len` excludes NUL.
- `RcStr` creation must return `null` from `rcStrTryNew*` on OOM and free inner data if the Rc header allocation fails.
- `StrBuf` `cap` includes NUL; existing API stays stable.
- `StrBuf` is exported from `guikit.wlib` slot 0; apps using it include `stdlib/wolin/strbuf.kt`.
- No new compiler syntax.

## Review Focus

- OOM during two-step `RcStr` allocation must not leak the byte block: test/fix release path.
- `rcStrCopyTo` with `dstSize = 0` writes no bytes; exact/truncated copies NUL-terminate.
- Shared `Rc<RcStr>` copies release inner data only after the final handle dies.
- Explicit-count creation copies exactly `count` bytes even without a NUL in source.
- Count guard at/above `RC_STR_MAX_BYTES` must fail safely, not overflow `count + 1`.

---

### Task 1: Share StrBuf via GUIKIT and migrate app_wifiprefs

**Files:**
- Modify: `examples/gui_os/build.sh`
- Modify: `examples/gui_os/app_wifiprefs.kt`
- Modify: `src/test/kotlin/pl/qus/wolin/sema/GuiClientCompileTest.kt`
- Modify: `examples/gui_os/README.md`

**Interfaces:**
- Consumes: `StrBuf` API from `stdlib/wolin/strbuf.kt`
- Produces: `guikit.wlib` slot 0 exports `wolin.strbuf.StrBuf.*`; `app_wifiprefs` uses `cmdSb: StrBuf`

- [x] **Step 1: Add StrBuf to guikit.wlib export/build inputs**

Add `--wlib-export "$STD/wolin/strbuf.kt"` and `"$STD/wolin/strbuf.kt"` in `examples/gui_os/build.sh`; add `"$STD/wolin/strbuf.kt"` to `app_wifiprefs` build inputs; mirror in `GuiClientCompileTest` guikit build and `app_wifiprefs` source list.

- [x] **Step 2: Migrate `app_wifiprefs` command buffer**

Add `import wolin.*`, `cmdSb: StrBuf`, attach `cmdSb.attach(cmdBuf, 239)` in `main`, replace `guiBufAppendStr`/`guiBufAppendDec` command assembly with `cmdSb.set`/`append`/`appendDec`, and make `appendWifiArg(var sb: StrBuf, src, len)` append encoded bytes through `sb.appendByte`.

- [x] **Step 3: Verify StrBuf sharing/build inputs**

Run: `sh -n examples/gui_os/build.sh` and `./gradlew -q compileTestKotlin`
Expected: both succeed. IR emit `--os-gui-proc` for `app_wifiprefs` with `strbuf.kt` and wlib inputs succeeds; generated `guikit.wlib.exports` includes 14 `wolin.strbuf.StrBuf.*` exports.

---

### Task 2: Implement RcStr with IR test

**Files:**
- Create: `stdlib/wolin/rcstr.kt`
- Create: `src/test/kotlin/pl/qus/wolin/ir/RcStrIrTest.kt`
- Create: `src/test/kotlin/pl/qus/wolin/it/RcStrTest.kt`
- Modify: `tools/wolin-build/src/resolve.rs` (`STDLIB_ORDER` add `wolin/rcstr.kt` after `wolin/heap.kt`)
- Modify: `reference/Stdlib.md`

**Interfaces:**
- Consumes: `heap.kt` `Rc`, `rcTryNew`, `heapAlloc`, `heapFree`, internal `rdByte`/`wrByte`
- Produces: `struct RcStr { var len: uword; var data: uword }`, `impl RcStr : Drop`, `RC_STR_MAX_BYTES`, and functions `rcStrTryNew`, `rcStrTryNewBytes`, `rcStrNew`, `rcStrNewBytes`, `rcStrLen`, `rcStrByteAt`, `rcStrCopyTo`, `rcStrEq`

- [x] **Step 1: Write failing IR compile test**

Create `RcStrIrTest` using `ProgramBuilder` with actual `stdlib/wolin/heap.kt` and `stdlib/wolin/rcstr.kt` plus an app calling all API functions; assert compilation produces IR containing `rcStrNew`, `rcStrLen`, `rcStrByteAt`, `rcStrCopyTo`, `rcStrEq`, and `RcStr.drop` calls `heapFree`.

- [x] **Step 2: Run IR test to verify RED**

Run: `./gradlew test --tests '*RcStrIrTest*'`
Expected: FAIL because `stdlib/wolin/rcstr.kt` does not exist / symbols unresolved.

- [x] **Step 3: Implement `rcstr.kt`**

Implement payload `RcStr` with `Drop` calling `heapFree(this.data)` when non-zero; allocate `count + 1` bytes, copy `count` source bytes, write NUL; use `rcTryNew<RcStr>` and free data if header allocation fails; guard count above `RC_STR_MAX_BYTES = 65529`; implement length/byte/copy/equality API with `dstSize` total capacity semantics.

- [x] **Step 4: Add VICE integration test (written before final green)**

Create `RcStrTest` with `SdkLocator`/`ViceRunner` covering string and explicit-count creation, empty string, byteAt bounds, copyTo truncation and `dstSize = 0`, equality, shared handles, and heap clean after final release.

- [x] **Step 5: Update stdlib order and docs**

Add `wolin/rcstr.kt` after `wolin/heap.kt` in `resolve.rs`; document the API and `heap.kt` dependency in `reference/Stdlib.md`.

- [x] **Step 6: Run IR test for GREEN**

Run: `./gradlew test --tests '*RcStrIrTest*'`
Expected: PASS.

- [x] **Step 7: Verify compile and available checks**

Run: `./gradlew -q compileTestKotlin` and emit IR for a sample app using `heap.kt` + `rcstr.kt` with `--sdk /tmp/no-sdk -e`.
Expected: both succeed. If SDK/VICE are installed, also run `./gradlew test --tests '*RcStrTest*'`; otherwise record environment limitation.
