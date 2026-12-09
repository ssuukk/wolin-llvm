# Wolin Standard I/O and Meatloaf Client Library — Design

**Status:** draft (ready for review)  
**Date:** 2026-12-06  
**Scope:**
1. Small prerequisite fixes in `stdlib/c64/kernal.wtk` (`kopen` error-code capture overload and Carry-bit documentation).
2. `stdlib/wolin/io.wtk` (`package wolin`): `Channel` / `Reader` / `Writer` / `IoStream` trait hierarchy, `File` struct (KERNAL IEC stream with open/EOF/error/status tracking and `uword`-bounded long-string/buffer/line operations), `MemStream` RAM-backed `IoStream`, and `copyStream`.
3. `stdlib/wolin/meatloaf.wtk` (`package wolin`): `HttpClient` (full-mode Meatloaf HTTP/HTTPS + RFC 6901 JSON Pointer client) and `DosChannel` (IEC secondary address 15 DOS command/status helper), built on top of `IoStream` / `Reader` / `Writer`.

---

## 1. Intent

C64 KERNAL file I/O is stateful, byte-oriented, and fragile in raw user code:
- Global input/output channel selection (`CHKIN`/`CHKOUT`) silently redirects `wolin.print()` (`CHROUT`) to the serial bus unless `CLRCHN` is called carefully.
- `READST` (`$0090`) accumulates sticky bits across devices (`0x40` EOI on the *last valid byte*, `0x01`/`0x02` timeouts, `0x80` device not present) and is not cleared automatically between channels.
- `SETNAM` (`$FFBD`) caps filenames/URLs at 255 bytes (`ubyte`), while C64 BASIC and `wolin.screen.print` cap string loops at 255 bytes — too small for Meatloaf HTTP bodies, headers, and JSON Pointer responses.
- `OPEN`/`CLOSE` return failure in the CPU Carry flag (`bool` = `true` when Carry is set) and KERNAL error codes in `CPU.A`.

With pass-by-reference struct parameters, trait hierarchies, and multi-trait/diamond `impl` support now available in Wolin, `stdlib/wolin/io.wtk` can provide a zero-heap, zero-copy `File` abstraction where **all stream operations are callable through traits** (`Channel`, `Reader`, `Writer`, `IoStream`), and `stdlib/wolin/meatloaf.wtk` can build Meatloaf HTTP/JSON/DOS clients directly on those traits.

---

## 2. Prerequisite Fixes in `stdlib/c64/kernal.wtk`

Two small updates to `stdlib/c64/kernal.wtk` (verified against `CpuAccessors.kt` and `RomCallTest.kt`):

1. **Add `kopen` overload with error-code capture:**
   ```kotlin
   fun kopen^0xffc0(): bool
   fun kopen^0xffc0(out err: bool^CPU.C): ubyte^CPU.A
   ```
   Matches the existing `chkin` and `chkout` 2-parameter overloads so `File.open` captures both the Carry error bit and the KERNAL error code (`1..9` in `CPU.A`).

2. **Correct Carry-flag documentation comments on `kopen`, `close`, and `save`:**
   Wolin's ROM-call ABI returns `CPU.C` directly as `bool`: **`true` when Carry is set (error)**, **`false` when Carry is clear (success)** (as pinned by `RomCallTest.kt`). Update the doc comments on `kopen`, `close`, and `save` in `stdlib/c64/kernal.wtk` so they match the actual behavior.

---

## 3. `stdlib/wolin/io.wtk` (`package wolin`)

**Dependencies:** `c64.kernal.*`, `wolin/mem.wtk`, `wolin/string.wtk` (`strLen`).

### 3.1 Constants (`ubyte`)

Named enums cannot currently be used as struct field types or trait method signatures in Wolin, so error codes, `READST` masks, device numbers, and secondary addresses are `const val` `ubyte` constants:

**`READST` (`$FFB7`) status bit masks:**
- `IO_ST_OK = 0x00`
- `IO_ST_WRITE_TIMEOUT = 0x01`
- `IO_ST_READ_TIMEOUT = 0x02`
- `IO_ST_SHORT_BLOCK = 0x04`
- `IO_ST_LONG_BLOCK = 0x08`
- `IO_ST_READ_ERROR = 0x10`
- `IO_ST_CHECKSUM_ERR = 0x20`
- `IO_ST_EOI = 0x40`
- `IO_ST_DEV_NOT_PRESENT = 0x80`
- `IO_ST_ERR_MASK = 0xbf` (all non-EOI bits)

**Error codes (`IO_OK` and `IO_ERR_*`):**
- `IO_OK = 0`
- `1..9` — KERNAL `OPEN`/`CHKIN`/`CHKOUT` error codes passed through from `CPU.A`:
  - `IO_ERR_TOO_MANY_FILES = 1`
  - `IO_ERR_LFN_IN_USE = 2`
  - `IO_ERR_NOT_OPEN = 3`
  - `IO_ERR_FILE_NOT_FOUND = 4`
  - `IO_ERR_DEV_NOT_PRESENT = 5`
  - `IO_ERR_NOT_INPUT = 6`
  - `IO_ERR_NOT_OUTPUT = 7`
  - `IO_ERR_MISSING_NAME = 8`
  - `IO_ERR_ILLEGAL_DEV = 9`
- `10..17` — Library errors:
  - `IO_ERR_ALREADY_OPEN = 10` (`open` called on an already-open `File`)
  - `IO_ERR_NAME_TOO_LONG = 11` (`SETNAM` filename/URL exceeds 255 bytes)
  - `IO_ERR_NO_FREE_LFN = 12` (all 10 KERNAL Logical File Table slots occupied)
  - `IO_ERR_READ = 13` (non-EOI `READST` error during read; details in `status()`)
  - `IO_ERR_WRITE = 14` (non-EOI `READST` error during write; details in `status()`)
  - `IO_ERR_CLOSE = 15` (`CLOSE` returned Carry set)
  - `IO_ERR_BAD_ARG = 16` (e.g., `lfn == 0` or invalid capacity)
  - `IO_ERR_FULL = 17` (`MemStream` capacity exhausted)

**Common C64 devices and secondary addresses:**
- `DEV_KEYBOARD = 0`, `DEV_TAPE = 1`, `DEV_RS232 = 2`, `DEV_SCREEN = 3`, `DEV_PRINTER = 4`, `DEV_DISK = 8`
- `SA_READ = 0`, `SA_WRITE = 1`, `SA_DATA = 2`, `SA_CMD = 15`

### 3.2 Trait Hierarchy

Diamond inheritance over `Channel` (supported by Wolin's trait hierarchy deduplication):

```
        Channel
        /     \
    Reader   Writer
        \     /
        IoStream
```

#### `trait Channel`
Common lifecycle, open/EOF status, and error tracking for any stream:
```kotlin
trait Channel {
    fun close(): bool
    fun isOpen(): bool
    fun isEof(): bool
    fun status(): ubyte
    fun error(): ubyte
    fun hasError(): bool { return this.error() != IO_OK }
    fun clearError()
    fun resetEof()
}
```
- `close()` is idempotent: calling `close()` on an already-closed channel returns `true`.
- `resetEof()` clears the EOF latch without closing or clearing the channel, which is required for multi-turn IEC channels (such as Meatloaf's `sa = 2` HTTP mode and `sa = 15` command channel, where each response phase terminates with EOI).

#### `trait Reader : Channel`
Byte, raw-buffer, and `uword`-length string/line reading:
```kotlin
trait Reader : Channel {
    fun readByte(): word
    fun readBytes(buf: ubyte[], maxLen: uword): uword { ... }
    fun readString(buf: ubyte[], maxLen: uword): uword { ... }
    fun readLine(buf: ubyte[], maxLen: uword): uword { ... }
    fun readUntil(buf: ubyte[], maxLen: uword, delim: ubyte): uword { ... }
    fun skip(count: uword): uword { ... }
    fun drain(): uword { ... }
}
```
Semantics:
- **`readByte(): word`**: Returns `0..255` on a valid byte, or `-1` when already at EOF, not open, or on error. Using `word` instead of `ubyte` (since Wolin restricts `out` scalars to fixed-address functions) unambiguously distinguishes a valid `0x00` byte from EOF/error.
- **`readBytes(buf, maxLen): uword`**: Reads up to `maxLen` raw bytes into `buf` without NUL-terminating and without stopping at NUL, `\r`, or `\n`. Returns the actual byte count (`0..maxLen`).
- **`readString(buf, maxLen): uword`**: Reads up to `maxLen - 1` bytes (up to 65534 bytes via `uword`) until EOF or error, **always NUL-terminates** when `maxLen > 0`, and returns the byte count written (excluding NUL). Note: if `!r.isEof()` on return, more data remains and callers can read subsequent chunks into `buf`.
- **`readLine(buf, maxLen): uword`**: Reads up to `maxLen - 1` bytes stopping at CR (`0x0D`), LF (`0x0A`), EOF, or error. Consumes the CR/LF terminator without storing it in `buf`, always NUL-terminates when `maxLen > 0`, and returns the line length (excluding NUL).
- **`readUntil(buf, maxLen, delim): uword`**: Same as `readLine`, stopping at an arbitrary delimiter byte `delim` (e.g. `','` or `':'`), consuming `delim` without storing it.
- **`skip(count): uword`** and **`drain(): uword`**: Discard up to `count` bytes or all remaining bytes until EOF/error, returning the number of bytes skipped.

Default implementations on `Reader` delegate to `this.readByte()`. `File` overrides the multi-byte methods so IEC `chkin`/`clrchn` runs once per call rather than once per byte.

#### `trait Writer : Channel`
Byte, raw-buffer, and `uword`-length string/line writing:
```kotlin
trait Writer : Channel {
    fun writeByte(b: ubyte): bool
    fun writeBytes(buf: ubyte[], len: uword): uword { ... }
    fun writeString(s: string): uword { ... }
    fun writeString(buf: ubyte[], maxLen: uword): uword { ... }
    fun writeLine(s: string): uword { ... }
    fun writeLine(buf: ubyte[], maxLen: uword): uword { ... }
    fun writeCrLf(s: string): uword { ... }
}
```
Semantics:
- **`writeByte(b): bool`**: Writes one byte; returns `true` on success, `false` on error.
- **`writeBytes(buf, len): uword`**: Writes `len` raw bytes from `buf` (does not stop on `0x00`), returning actual bytes written.
- **`writeString(s: string): uword`** and **`writeString(buf: ubyte[], maxLen: uword): uword`**: Write NUL-terminated strings of **any length up to 65535 bytes** using a `uword` index, overcoming the 255-byte limit of C64 BASIC and `wolin.screen.print`.
- **`writeLine(...)`**: Writes the string followed by C64/PETSCII newline `'\r'` (`0x0D`). Returns total bytes written (including `'\r'`), or fewer if a write error occurred partway.
- **`writeCrLf(s: string): uword`**: Writes `s` followed by `"\r\n"` (`0x0D, 0x0A`), convenient for HTTP/network protocols.

#### `trait IoStream : Reader, Writer`
Bidirectional stream combining `Reader`, `Writer`, and `Channel`:
```kotlin
trait IoStream : Reader, Writer {
    fun flush() { }
}
```

### 3.3 `struct File` and `impl File : IoStream`

**Layout (7 bytes, zero-initialised to closed/clean state):**
```kotlin
struct File {
    var lfn: ubyte = 0
    var dev: ubyte = 0
    var sa: ubyte = 0
    var opened: bool = false
    var eofReached: bool = false
    var lastStatus: ubyte = 0
    var lastErr: ubyte = 0
}
```
*(Field names avoid colliding with method names `open`, `isOpen`, `isEof`, `status`, `error`, as required by Wolin.)*

#### Inherent `open` methods (`impl File`)
- `fun open(dev: ubyte, sa: ubyte, name: string): bool`
- `fun open(lfn: ubyte, dev: ubyte, sa: ubyte, name: string): bool`
- `fun open(dev: ubyte, sa: ubyte, name: ubyte[], maxLen: uword): bool`
- `fun open(lfn: ubyte, dev: ubyte, sa: ubyte, name: ubyte[], maxLen: uword): bool`

Open behavior:
1. If `this.opened` is already `true`, set `this.lastErr = IO_ERR_ALREADY_OPEN` and return `false` (does not clobber the active handle).
2. Validate `lfn != 0` (`IO_ERR_BAD_ARG` if explicit `0`). When no `lfn` is passed, scan KERNAL `LDTND` (`$0098`) and `LAT` (`$0259..$0262`) to pick the first unused LFN in `1..127` (returning `IO_ERR_NO_FREE_LFN` if `LDTND >= 10` or none free).
3. Measure `name` using `strLen` from `wolin/string.wtk` (`strLen(name, 0xffff)` for `string` or `strLen(name, maxLen)` for `ubyte[]`). Empty `""` (`len == 0`) is valid (needed for `SA_CMD = 15`).
4. If `len <= 255`: clear `$0090`, call `setlfs(chosenLfn, dev, sa)`, `setnam(len.toUbyte(), addrOf(name))`, and `kopen(err)`.
5. If `len > 255`: for non-IEC devices (`dev < 4`), fail with `IO_ERR_NAME_TOO_LONG`; for IEC devices (`dev >= 4`, e.g., Meatloaf long URLs), allocate the LFN via `setnam(0, 0)` + `kopen(err)` and stream the full `len` bytes over the IEC bus using `listen(dev)`, `second(0xf0 | (sa & 0x0f))`, `ciout(peek(nameAddr + i))`, `unlsn()`.
6. If `err` is `true` (Carry set) or `IO_ST_ERR_MASK` is set on the IEC open: record `this.lastStatus = readst()`, set `this.lastErr`, clean up the LFN if needed, keep `this.opened = false`, return `false`.
7. On success: store `lfn`, `dev`, `sa`, `opened = true`, `eofReached = false`, `lastStatus = 0`, `lastErr = IO_OK`, return `true`.

#### Safe KERNAL Channel Switching and `READST` State Machine (`impl File : IoStream`)
- **Per-op `chkin`/`chkout` + `clrchn`**:
  - Every operation clears `$0090` (`kernalSt = 0`), selects `chkin(this.lfn, err)` or `chkout(this.lfn, err)`, runs its byte or batch loop, and **always calls `clrchn()` before returning** (including on error/early exit). Interleaved `wolin.print()` / `wolin.println()` / `wolin.waitKey()` calls or multiple open `File`s never collide on active KERNAL channels.
  - `File` overrides `readBytes`, `readString`, `readLine`, `readUntil`, `skip`, `drain`, `writeBytes`, `writeString`, `writeLine`, and `writeCrLf` so the `chkin`/`chkout` + `clrchn` overhead happens **once per call** instead of per byte.
- **EOI-on-last-valid-byte rule (for all `read*` paths):**
  - Before calling `chrin()`, if `!this.opened` -> set `lastErr = IO_ERR_NOT_OPEN`, stop; if `this.eofReached` -> stop immediately without issuing a doomed IEC read.
  - Call `val b = chrin()`, then `val st = readst()`. Store `this.lastStatus = st`.
  - If `(st & IO_ST_ERR_MASK) != 0` (e.g., `0x02` read timeout on empty/broken stream, `0x80` device not present): set `this.eofReached = true`, `this.lastErr = IO_ERR_READ`, and **do not** store or count `b`.
  - Else if `(st & IO_ST_EOI) != 0`: `b` **is valid**! Store/return `b`, and latch `this.eofReached = true` so subsequent reads return EOF immediately.
  - Else (`st == 0`): `b` is valid; continue.
- **Bidirectional EOF reset on write:**
  - Any successful `writeByte` / `writeBytes` / `writeString` / `writeLine` / `writeCrLf` on `File` clears `this.eofReached = false` (since writing a new command on a Meatloaf `sa = 2` or DOS `sa = 15` channel starts a fresh response phase), and checks `readst()` after each `chrout` to abort immediately on `IO_ST_ERR_MASK` (`lastErr = IO_ERR_WRITE`).
- **`close()`**:
  - If `!this.opened`, return `true`.
  - Call `clrchn()`, then `val err = close(this.lfn)` (note: `close()` in `kernal.wtk` returns `true` on Carry set = error).
  - Always reset `this.opened = false`, `this.lfn = 0` so the handle cannot get wedged.
  - If `err`, set `this.lastStatus = readst()`, `this.lastErr = IO_ERR_CLOSE`, return `false`; otherwise return `true`.

### 3.4 `struct MemStream` and `copyStream`

- **`struct MemStream`** implementing **`IoStream`**:
  - Fields: `baseAddr: uword = 0`, `capacity: uword = 0`, `readPos: uword = 0`, `writePos: uword = 0`, `opened: bool = false`, `eofReached: bool = false`, `lastErr: ubyte = 0`.
  - Inherent methods: `attach(addr: uword, cap: uword)`, `attachRead(addr: uword, len: uword)`, `reset()`, `rewind()`, `length(): uword`, `remaining(): uword`.
  - Uses `peek`/`poke` from `wolin/mem.wtk` so a RAM buffer (e.g. `ubyte[uword, 1024]`) acts as a full `IoStream` (`Reader` + `Writer` + `Channel`), enabling:
    - Building long HTTP/JSON bodies in RAM with `Writer` helpers and streaming them to `File`.
    - Deterministic VICE 6502 unit testing of `Reader`, `Writer`, `IoStream`, `copyStream`, and `HttpClient` without physical IEC hardware.
- **`fun copyStream(src: Reader, dst: Writer, buf: ubyte[], bufSize: uword): uword`**:
  - Streams chunks from any `Reader` to any `Writer` using caller-owned scratch buffer `buf` (`bufSize` bytes) until `src.isEof()`, `src.hasError()`, or a write fails, returning total bytes copied.

---

## 4. `stdlib/wolin/meatloaf.wtk` (`package wolin`)

**Dependencies:** `wolin/io.wtk`, `wolin/string.wtk` (`strToWord`, `strToUword`, `strLen`, `isDigit`).

### 4.1 `struct HttpClient` (Meatloaf Full-Mode HTTP, `SA_DATA = 2`)

Encapsulates Meatloaf's secondary-address-2 line-oriented command protocol (`m`, `h`, `h+`, `b`, `b+`, `s`, `status`, `r-h`, `r-b`, `j`, `c`), driving **all** I/O through the `IoStream` trait:

```kotlin
struct HttpClient {
    var file: File
    var io: IoStream
    var attached: bool = false
    var statusCode: word = 0
    var lastErr: ubyte = 0
}
```
*(Invariants: `this.io` is a 4-byte trait cell with no field initialiser, so every method guards on `this.attached` before dereferencing `this.io`.)*

**Error/status conventions:**
- `ML_HTTP_IO_ERR: word = -100` (local IEC/channel failure when `send()`/`readStatus()` fails before reading a status code).
- Meatloaf protocol status codes (stored in `statusCode` and returned by `send()`/`readStatus()`):
  - `200..599`: HTTP status code
  - `-1`: connection refused
  - `-2`: DNS resolution failure
  - `-99`: JSON parse or JSON Pointer error

**Methods (`impl HttpClient`):**
- **Lifecycle:**
  - `open(dev: ubyte, url: string): bool` and `open(dev: ubyte, url: ubyte[], maxLen: uword): bool` — opens `this.file.open(dev, SA_DATA, url)`, binds `this.io = this.file`, sets `this.attached = true`.
  - `attach(stream: IoStream)` — binds an external `IoStream` (e.g., `MemStream` for tests or custom `File`).
  - `close(): bool` — closes `this.io` if attached and resets `attached = false`.
  - `isOpen(): bool`, `error(): ubyte`, `httpStatus(): word`, `stream(): IoStream` (returns `this.io` so callers can stream directly via `Reader`/`Writer`/`copyStream`).
  - `clear(): bool` — writes `"c\r"` to reset Meatloaf's request state for multi-request keep-alive reuse.
- **Request construction (supports >255-byte headers & bodies via `Writer.writeString` / `writeBytes`):**
  - `method(m: string): bool` — writes `"m "` + `m` + `"\r"`.
  - `header(line: string): bool` — writes `"h "` + `line` + `"\r"`.
  - `header(name: string, value: string): bool` — writes `"h "` + `name` + `": "` + `value` + `"\r"`.
  - `addHeader(line: string): bool` — writes `"h+ "` + `line` + `"\r"`.
  - `body(text: string): bool` / `body(buf: ubyte[], len: uword): bool` — writes `"b "` + payload + `"\r"`.
  - `appendBody(text: string): bool` / `appendBody(buf: ubyte[], len: uword): bool` — writes `"b+ "` + payload + `"\r"`.
- **Execution & status:**
  - `send(): word` — writes `"s\r"`, then calls `readStatus()`.
  - `readStatus(): word` — writes `"status\r"`, calls `this.io.resetEof()`, reads the CR-terminated status line into a 16-byte stack buffer, parses via `strToWord`, stores in `statusCode`, and returns it (or `ML_HTTP_IO_ERR` on local channel failure).
- **Response reading:**
  - `beginHeaders(): bool` — writes `"r-h\r"` and resets EOF.
  - `readHeaderLine(buf: ubyte[], maxLen: uword): uword` — reads one CR-terminated header line via `this.io.readLine(buf, maxLen)`.
  - `beginBody(): bool` — writes `"r-b\r"` and resets EOF.
  - `readBody(buf: ubyte[], maxLen: uword): uword` — reads raw body bytes via `this.io.readBytes(buf, maxLen)`.
  - `readBodyString(buf: ubyte[], maxLen: uword): uword` — reads NUL-terminated body chunk up to `maxLen - 1` via `this.io.readString(buf, maxLen)`.
  - `json(pointer: string, buf: ubyte[], maxLen: uword): uword` (plus `ubyte[]` pointer overload) — writes `"j "` + `pointer` + `"\r"`, resets EOF, and reads the PETSCII-transcoded extracted value up to `maxLen - 1` via `this.io.readString(buf, maxLen)`. If the extracted value exceeds `maxLen - 1`, `!this.io.isEof()` signals that additional chunks can be read from `http.stream()`.

**PETSCII note:** Wolin's `PetsciiConverter` maps `'a'..'z'` to `$41..$5A` and `'A'..'Z'` to `$C1..$DA` (which Meatloaf's write-side `mstr::toUTF8` decodes cleanly to UTF-8), while keeping `{`, `}`, `|`, `\`, `_` at raw ASCII bytes (`$7B`, `$7D`, `$7C`, `$5C`, `$5F`) rather than cc65's graphics substitutions — so JSON templates and URLs in Wolin string literals need no `#pragma charmap` workarounds.

### 4.2 `struct DosChannel` (Meatloaf / CBM DOS Command Channel, `SA_CMD = 15`)

Lightweight helper over `File` / `IoStream` for drive commands (`cd`, `pwd`, `md:`, `rd:`, `s:`, `r:`, `auth:`, `t-ra`, `t-ri`, `vd+`/`vd-`, `b-p`, `p`):

```kotlin
struct DosChannel {
    var file: File
    var io: IoStream
    var attached: bool = false
    var lastCode: ubyte = 0
    var lastErr: ubyte = 0
}
```
Methods:
- `open(dev: ubyte): bool` — opens `(dev, SA_CMD, "")` and binds `this.io = this.file`.
- `attach(stream: IoStream)` — binds an existing `IoStream` (for testing).
- `close(): bool` — closes channel.
- `send(cmd: string): bool` — writes `cmd` + `"\r"`.
- `readStatus(buf: ubyte[], maxLen: uword): ubyte` — resets EOF, reads `CODE,MESSAGE,TRACK,SECTOR` line via `readLine` into `buf`, parses the leading numeric DOS status code (`0..99`) into `lastCode` (returning `255` on I/O error), and returns it. (Uses byte-level `readLine` rather than BASIC's `INPUT#`, avoiding the `:` colon-splitting bug on `t-ra` / `t-ri` timestamps.)
- `command(cmd: string, buf: ubyte[], maxLen: uword): ubyte` — sends `cmd` + `"\r"` and immediately calls `readStatus(buf, maxLen)`.
- `query(cmd: string, buf: ubyte[], maxLen: uword): uword` — sends `cmd` + `"\r"`, resets EOF, and reads raw text response via `readLine` (for commands like `pwd` or `t-ri` that return non-`CODE,MSG,T,S` lines).

---

## 5. Verification & Testing Strategy (Seams)

Following the codebase's existing test seams (`src/test/kotlin/pl/qus/wolin/`):

1. **IR & Semantic Compilation Seams (`IoIrTest` / `TraitIrTest`):**
   - Verify `stdlib/c64/kernal.wtk`, `stdlib/wolin/mem.wtk`, `stdlib/wolin/string.wtk`, `stdlib/wolin/io.wtk`, and `stdlib/wolin/meatloaf.wtk` compile and link cleanly together.
   - Verify vtable generation for `(File, Channel)`, `(File, Reader)`, `(File, Writer)`, `(File, IoStream)`, `(MemStream, IoStream)`, and trait upcasting calls.

2. **Real 6502 Execution Seams (`it.IoLibTest` / `it.MeatloafLibTest` via `ViceRunner`):**
   - **`MemStream` + trait dispatch + long strings (>255 bytes):** Write and read back >300-byte strings (`uword` indexing), `readLine` across `\r` / `\n` / EOF, `readUntil`, `readBytes` with embedded `0x00` bytes, `skip`, `drain`, and `copyStream` between two `MemStream`s through `Reader`/`Writer`/`IoStream` trait parameters.
   - **`File` KERNAL error paths on bare VICE (no drive attached):**
     - `file.open(8, SA_DATA, "test")` -> fails cleanly (`false`), `file.isOpen() == false`, `file.hasError() == true`, `file.error() == IO_ERR_DEV_NOT_PRESENT`.
     - `file.open(8, SA_DATA, long300CharString)` -> fails cleanly with `IO_ERR_NAME_TOO_LONG` (no `ubyte` truncation).
     - `file.readByte()` / `file.writeByte(65)` when closed -> fails cleanly with `IO_ERR_NOT_OPEN`, leaves screen `wolin.print()` working normally.
     - `file.open(0, 8, SA_DATA, "x")` -> fails cleanly with `IO_ERR_BAD_ARG`.
     - `file.close()` when already closed -> returns `true` idempotently.
   - **`HttpClient` & `DosChannel` protocol round-trips via `attach(memStream)`:**
     - Queue pre-canned Meatloaf responses (`"200\r"`, headers, body, JSON Pointer values) in a `MemStream` or verify exact command lines written (`m post`, `h ...`, `b <300-byte JSON>`, `s`, `status`, `j /path`, `c`) and parsed `statusCode` (`200`, `-1`, `-99`, `IO_ERR_*`) and `DosChannel.command` (`0`, `62`, `t-ra` colons preserved).

3. **Documentation & Build:**
   - Update `Makefile` (`STDLIB`) if appropriate and document `wolin/io.wtk` and `wolin/meatloaf.wtk` in `../../../reference/REFERENCE.md` under **Standard library**.
