# Stdlib Code-Size Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Cut `.text` in stdlib-linked programs by stopping LTO from duplicating the heavy trait defaults and meatloaf methods, with measured before/after sizes.

**Architecture:** `noinline` modifiers only. Trait defaults and meatloaf methods keep their bodies and semantics; LTO stops cloning them into each caller/implementor chain. Rank 1 (dropping File overrides) and the shared-helper approaches are out of scope per the spec.

**Tech Stack:** Wolin stdlib `.wtk`, compiler CLI, `readelf -SW`, JUnit non-IT suite.

**Spec:** `docs/superpowers/specs/2026-12-10-stdlib-code-size-design.md`

## Global Constraints

- `./gradlew --no-daemon` only; the daemon hangs.
- Do not run `MeatloafLibTest` or `openai_client.prg`; compile only.
- Modifiers only: no logic edits, no API changes.
- Measure both `examples/io_streams` and `examples/openai_client` `.text`.
- Commit only files this plan touches; the worktree may carry user changes.
- If a modifier grows a real example, revert that modifier and record a ruling.

## Review Focus

- `noinline` on a trait default must still be emitted once per implementor
  with identical behaviour; verify the method is still reachable via vtable.
- Concrete-only builds can grow when devirtualised inlining is lost (+361 B
  in the audit synthetic). Both real examples must be measured, not assumed.
- `noinline` on a meatloaf method must not change SA=2 framing; no test run
  is available, so only compile and size are checked.
- Rebuilt examples must still link (no unresolved symbols, no `.bss` growth).

---

### Task 1: Baseline harness

**Files:** none (measurements in `/tmp`).

- [ ] **Step 1: Record current sizes**

```
SL="stdlib/c64/kernal.wtk stdlib/c64/petscii.wtk stdlib/c64/vic.wtk stdlib/c64/cia.wtk stdlib/wolin/screen.wtk stdlib/wolin/mem.wtk stdlib/wolin/input.wtk stdlib/wolin/string.wtk stdlib/wolin/io.wtk stdlib/util/meatloaf.wtk"
CP="$(./gradlew --no-daemon -q printClasspath)"
for p in io_streams openai_client; do
  java -cp "$CP" pl.qus.wolin.driver.MainKt $SL examples/$p.wtk -o examples/$p.prg
  printf "%s %s\n" $p "$(readelf -SW examples/$p.prg.elf | awk '$3==".text"{print $7}')"
done
```

Expected: `io_streams 003bde`, `openai_client 004eda`.

- [ ] **Step 2: Commit**

No commit (measurement only).

### Task 2: `noinline` the six heavy io defaults

**Files:**
- Modify: `stdlib/wolin/io.wtk` (Reader/Writer default bodies)
- Modify: `examples/io_streams.prg`, `examples/openai_client.prg` (rebuild, git-ignored)

**Interfaces:**
- Produces: `noinline fun readBytes`, `readDelimited`, `writeBytes`,
  `writeString` (both overloads), `finishNewline` in their traits.

- [ ] **Step 1: Apply the modifiers**

Add `noinline` to exactly these declarations in `io.wtk`:

```
fun readBytes(buf: ubyte[], maxLen: uword): uword
fun readDelimited(buf: ubyte[], maxLen: uword, stopCrLf: bool, hasDelim: bool, delim: ubyte): uword
fun writeBytes(buf: ubyte[], len: uword): uword
fun writeString(s: string): uword
fun writeString(buf: ubyte[], maxLen: uword): uword
fun finishNewline(count: uword, complete: bool, sendLf: bool): uword
```

Leave the small forwarders (`readString`, `readLine`, `readUntil`,
`writeLine`, `writeCrLf`, `hasError`, `flush`) inline.

- [ ] **Step 2: Rebuild and measure**

Run the Task 1 command.
Expected: both sizes drop; `io_streams` near `0x3354` (15,326→~13,164 by the
audit's scale) and `openai_client` not larger.

- [ ] **Step 3: Revert per-modifier growth**

If a real example grows, remove its `noinline` modifiers one at a time until
both are ≤ baseline; record each revert in the ledger.

- [ ] **Step 4: Compile-only regression**

Run: `./gradlew --no-daemon test --tests "pl.qus.wolin.sema.*" --tests "pl.qus.wolin.ir.*"`
Expected: PASS. Do not run IT tests.

- [ ] **Step 5: Commit**

Commit only `stdlib/wolin/io.wtk` (plus the spec/plan on the first task that
touches them). Message: `perf(io): noinline heavy trait defaults to cut code size`

### Task 3: `noinline` the heavy meatloaf methods

**Files:**
- Modify: `stdlib/util/meatloaf.wtk`
- Modify: `examples/openai_client.prg` (rebuild, git-ignored)

**Interfaces:**
- Produces: `noinline` on the sender/response/read/write methods listed below.

- [ ] **Step 1: Apply the modifiers**

`HttpClient`: `checkOpen`, `ensureOpen`, `finishIo`, `sendCmd`,
`sendArgCmd`, `sendBufLineCmd`, `sendPairCmd`, `sendPairBufCmd`,
`sendBufCmd`, `beginResponse`, `beginArgResponse`, `beginBufResponse`,
`readStringChunk`, `readStatus`, `send`, `readByte`, `beginHeaders`,
`readHeaderLine`, `beginBody`, `readBody`, `readBodyString`, `beginJson`
(both overloads), `readJsonString`, `json` (both overloads).
`DosChannel`: `ensureOpen`, `send`, `readStatus`, `command`, `query`.

Do not add `noinline` to one-line accessors (`httpStatus`, `code`,
`isOpen`, `isEof`, `error`, `hasError`, `stream`, `clear`, `method`,
`header*`, `addHeader*`, `body*`, `appendBody*`).

- [ ] **Step 2: Rebuild and measure `openai_client`**

Expected: `.text` ≤ the Task 2 value (audit estimated −1,403 B from the 20,186
baseline). `io_streams` must be unchanged by this task.

- [ ] **Step 3: Compile-only regression**

Run the Task 2 Step 4 command. Expected: PASS.

- [ ] **Step 4: Commit**

Commit only `stdlib/util/meatloaf.wtk`.
Message: `perf(meatloaf): noinline heavy methods to cut code size`

### Task 4: Rank 4 and rank 5 rulings

**Files:** none.

- [ ] **Step 1: Confirm the blockers**

- `jsonWriteEscaped` overload merge: no `string`→`ubyte[]` view/cast exists
  (`string` maps to `ptr i8`; `slice` applies to arrays only), so a shared
  loop needs a callback and costs code.
- `HttpClient`/`DosChannel` plumbing dedup: no example links `DosChannel`
  (`readelf` on `openai_client.prg.elf` lists no `DosChannel` symbols), so
  the real-program saving is zero.

- [ ] **Step 2: Record the rulings in the ledger**

Ruling: rank 4 skipped — not expressible without a language/string change.
Ruling: rank 5 skipped — measured zero in the only linked example.

### Task 5: Final measurement, regression, review

- [ ] **Step 1: Rebuild both examples and record final sizes**

Run the Task 1 command; compare with baseline in the final message.

- [ ] **Step 2: Non-IT suite**

Run the Task 2 Step 4 command. Expected: PASS.

- [ ] **Step 3: Fresh review**

Dispatch a reviewer on `git diff <base>..HEAD` for the two stdlib files, with
the spec and this plan. Fix Critical/Important findings in one pass, each
verified by a rebuild and the non-IT suite.

- [ ] **Step 4: Commit any review fixes**

Commit only the touched stdlib files.

## Self-review

- Spec goals map to Task 2 (io) and Task 3 (meatloaf); non-goals map to Task 4
  rulings.
- No logic or API edits; every change is a modifier.
- Measurements are the acceptance gate; both real examples are measured.
- Rank 1 stays deferred per the spec.
