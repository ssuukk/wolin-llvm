## Standard library

Twenty-eight `.kt` modules and seven linker scripts ship in `stdlib/`. Pass the
modules you use on the command line before your own files; link order is the
order they appear:

```
wolinc stdlib/c64/kernal.kt stdlib/c64/petscii.kt stdlib/c64/vic.kt \
  stdlib/c64/sid.kt stdlib/c64/cia.kt stdlib/c64/ultimate.kt \
  stdlib/c64/reu.kt stdlib/wolin/mem.kt stdlib/wolin/string.kt \
  stdlib/c64/io/stream.kt stdlib/c64/io/file.kt stdlib/util/json.kt \
  stdlib/c64/io/meatloaf.kt stdlib/wolin/heap.kt \
  stdlib/wolin/reu_heap.kt stdlib/wolin/screen.kt stdlib/wolin/input.kt \
  stdlib/util/screen_code.kt \
  stdlib/wolin/math_int.kt stdlib/wolin/math_float.kt \
  myprog.kt -o myprog.prg
```

`wolin/os/` (`package wolin.os`: `kernel.kt`, `sync.kt`, `mailbox.kt`,
`loader.kt`, `syscall_impl.kt`, `syscalls.kt`) needs `c64/cia.kt`,
`c64/reu.kt`, and `c64/ultimate.kt`; link with `--os` (single-image multitasking),
`--os-gui-kernel` (resident GUI microkernel + loader/syscalls), or `--os-gui-proc`
for a standalone `.wproc` that includes only `syscalls.kt`
(see [Multitasking OS](Multitasking%20OS.md));
`c64/hires.kt` and `c64/hires_tables.kt` need `--hires` (link the tables
first); `c64/reu.kt` must precede `wolin/reu_heap.kt`; `c64/io/stream.kt` needs
`wolin/mem.kt`; `c64/io/file.kt` needs `c64/io/stream.kt`, `kernal.kt`,
`wolin/mem.kt` and `wolin/string.kt`; `util/json.kt` needs
`c64/io/stream.kt`; `c64/io/meatloaf.kt` needs `c64/io/stream.kt`,
`c64/io/file.kt` and `wolin/string.kt`; `wolin/input.kt` needs `wolin/screen.kt`
and `util/screen_code.kt`.

### Runtime, text, and I/O (`wolin/` and `util/`: `package wolin`; `c64/io/`: `package c64.io`)

- `mem.kt` — runtime memory access helpers built as `inline fun` wrappers
  over dynamic `^expr` locals:
  - `peek(addr: uword): ubyte` — volatile byte read at `addr`
  - `poke(addr: uword, value: ubyte)` — volatile byte write to `addr`
  - `peekWord(addr: uword): uword` — volatile 16-bit little-endian read
  - `pokeWord(addr: uword, value: uword)` — volatile 16-bit write
  All four are `inline fun`, so they compile to zero call overhead.

- `strbuf.kt` (`package wolin`) — `StrBuf` bounded byte/UTF-8 buffer helper:
  `struct StrBuf { var addr: uword; var len: ubyte; var cap: ubyte }` attaches
  to a caller buffer with `attach(volatile var buf: ubyte[], capacity)` (total
  byte capacity including NUL; max data length `cap - 1`). Methods:
  `clear`, `set`, `setBytes`, `append`, `appendByte`, `appendBytes`,
  `appendDec` (POW10 subtraction, no 16-bit division), `appendHex` (4 digits),
  `appendByteHex` (2 digits), `truncate`, `truncateUtf8` (never splits a UTF-8
  sequence), `byteAt`, `isFull`. All mutators enforce the capacity and
  NUL-terminate when `cap > 0`.
- `rcstr.kt` (`package wolin`; requires `heap.kt`) — `Rc<RcStr>` immutable
  reference-counted byte string. `RcStr` payload holds `len: uword` and
  `data: uword` (a separate `heapAlloc(len + 1)` NUL-terminated byte block);
  `RcStr.drop` frees the byte block and the final `Rc` release frees the
  header. API: `rcStrTryNew`/`rcStrNew(s)` (copy NUL-terminated string),
  `rcStrTryNewBytes`/`rcStrNewBytes(src, count)`, `rcStrLen`,
  `rcStrByteAt(s, idx)`, `rcStrCopyTo(s, var dst, dstSize)` (copies up to
  `dstSize - 1` bytes and NUL-terminates), `rcStrEq(a, b)`;
  `RC_STR_MAX_BYTES = 65529`. `Try` variants return `null` on OOM; non-try
  variants return a zero handle like `rcNew`.
- `string.kt` — safe, length-bounded operations for NUL-terminated PETSCII
  strings (`string` and `ubyte[]` views/buffers). Because `string` converts
  implicitly to read-only `ubyte[]`, each operation is a single function
  taking read-only `ubyte[]` inputs (with `maxLen: uword = 0xffff` by
  default) and `var ubyte[]` for mutating destinations:
  - `STR_NOT_FOUND` (`0xffff`) — sentinel returned by the search functions.
  - Length and emptiness: `strLen(s[, maxLen])`, `strIsEmpty(s)`.
  - Copy, slice, concatenation (always NUL-terminated when `dstSize > 0`):
    `strCopy(var dst, src, dstSize)`, `strCopyN(var dst, src, count, dstSize)`,
    `strCat(var dst, src, dstSize)`, `strSub(var dst, src, start, count, dstSize)`.
  - Bounded comparison and equality (`-1`/`0`/`1` as `byte`, or `bool`):
    `strCmp(a, b[, maxLen])`, `strEq(a, b[, maxLen])`,
    `strCaseCmp(a, b[, maxLen])`, `strCaseEq(a, b[, maxLen])`.
  - Search, prefix and suffix: `strChr(s, ch[, maxLen])`,
    `strRChr(s, ch[, maxLen])`, `strStr(haystack, needle[, maxLen])`,
    `strContains(haystack, needle[, maxLen])`,
    `strStartsWith(s, prefix[, maxLen])`, `strEndsWith(s, suffix[, maxLen])`.
  - In-place `var ubyte[]` edits: `strClear(var dst, dstSize)`,
    `strFill(var dst, ch, count, dstSize)`, `strToUpper(var buf, maxLen)`,
    `strToLower(var buf, maxLen)`, `strReverse(var buf, maxLen)`,
    `strTrimLeft(var buf, maxLen)`, `strTrimRight(var buf, maxLen)`,
    `strTrim(var buf, maxLen)`.
  - PETSCII character helpers: `isDigit`, `isLower`, `isUpper`, `isAlpha`,
    `isAlnum`, `isSpace`, `isHexDigit`, `toUpperChar`, `toLowerChar`,
    `hexDigitChar`.
  - Number formatting and parsing: `uwordToStr`, `wordToStr`, `ubyteToHex`,
    `uwordToHex`, `strToUword(s[, maxLen])`, `strToWord(s[, maxLen])`.

- `c64/io/stream.kt` (`package c64.io`; requires `mem.kt`) — one `Stream`
  trait plus RAM streams, using `uword` bounds so reads, writes, and IEC
  filenames/URLs work beyond 255 bytes.
  - Enums: `IoStatus` (the READST byte and its masks), `IoError` (the
    library's error codes, `OK` = 0), `IoDevice` (KEYBOARD, TAPE, RS232,
    SCREEN, PRINTER, DISK), `SecondaryAddr` (READ, WRITE, DATA, CMD),
    `StreamMode` (READ, WRITE, UPDATE).
  - `Stream` core primitives: `close`, `isOpen`, `isEof`, `status`, `error`,
    `clearError`, `resetEof`, `readByte(): word`, `writeByte(b)`,
    `mode(): StreamMode`. Wrong-direction calls return `-1`/`false` and set
    `IoError.NOT_INPUT` or `IoError.NOT_OUTPUT`.
  - `Stream` default methods (inherited by `MemStream` and custom streams;
    overridden by `File` with bulk KERNAL loops; unused slots dead-stripped
    by RTA): `hasError()`, `readBytes`, `readDelimited` (with defaults for
    `stopCrLf`, `hasDelim`, `delim`), `readString`, `readLine`, `readUntil`,
    `skip`, `drain`, `writeBytes`, `writeString(text[, maxLen = 0xffff])`,
    `writeLine(text[, maxLen = 0xffff, crLf = false])`.
  - `MemStream` (`impl MemStream : Stream`) over a caller-supplied RAM
    buffer: `attach` (UPDATE), `attachRead` (READ), `reset()`, `rewind()`,
    `length()`, `remaining()`.
  - `copyStream(src: Stream, dst: Stream, buf, bufSize): uword`.

- `c64/io/file.kt` (`package c64.io`; requires `stream.kt`, `kernal.kt`, `mem.kt`, `string.kt`) —
  C64 KERNAL logical file stream.
  - `File` (`impl File : Stream`) with `open(dev, sa, name[, maxLen = 0xffff, lfn = LFN_AUTO])`
    (accepts `string` or `ubyte[]`; auto-allocates a free LFN by default via
    `LFN_AUTO = 0xff`, or accepts an explicit `lfn` in `1..127`; `SETNAM` up to
    255 bytes, direct IEC `LISTEN`/`SECOND`/`CIOUT` for longer names/URLs on
    `dev >= 4`), bulk `Stream` overrides (`readBytes`..`writeLine`) using
    per-operation `chkin`/`chkout` plus `clrchn`, `$0090` status clearing, and
    EOI-on-last-byte tracking. One open channel per `File`; `open` returns
    `bool`. `mode()` derives from SA: `0` = READ, `1` = WRITE, `2`/`15` =
    UPDATE. The logical file number assigned by `open()` is readable as `lfn`.

- `c64/io/meatloaf.kt` (`package c64.io`; requires `stream.kt`, `file.kt` and `string.kt`) — Meatloaf ESP32 IEC
  `HttpClient` (secondary address `2`, full-mode HTTP/HTTPS plus RFC 6901
  JSON Pointer): `open`, `close`, `isOpen`, `isEof`, `error`,
  `hasError`, `httpStatus`, `clear`, `method`,
  `header(line[, maxLen, append])` / `header(name, value[, maxLen, append])`
  (accepts `string` or `ubyte[]`; `append = true` emits `h+`),
  `body(text[, maxLen, append])` (NUL-terminated text) /
  `bodyBytes(buf, len[, append])` (raw binary; `append = true` emits `b+`),
  `send`, `readStatus`, `readByte`,
  `beginHeaders`/`readHeaderLine`, `beginBody`/`readBody`/`readBodyString`,
  `beginJson`/`readJsonString`/`json`.
  Error constants: `ML_HTTP_IO_ERR` (`-100`), `ML_JSON_ERR` (`-99`).

- `util/screen_code.kt` — `screenCode(p: ubyte): ubyte` converts PETSCII to
  screen code for programs that write screen RAM directly (screen RAM holds
  screen codes, not PETSCII — see [PETSCII](#petscii)).

- `util/json.kt` (requires `stream.kt`) — JSON request helpers as `Stream`
  extension functions: `Stream.jsonWriteEscapedByte(b)`,
  `Stream.jsonWriteEscaped(text[, maxLen = 0xffff])` (write JSON-escaped
  `string` or `ubyte[]` text to any `Stream` or `Stream` implementor).

- `screen.kt` — C64 KERNAL screen output and direct screen RAM access:
  - `SCREEN_COLS` (40), `SCREEN_ROWS` (25), `SCREEN_SIZE` (1000).
  - Fixed-address windows `screen` (`$0400`) and `colorRam` (`$d800`).
  - `print(s: ubyte[], maxLen: uword = 0xffff)` writes a NUL-terminated
    `string` or `ubyte[]` view through `chrout`; `println(s = "", maxLen = 0xffff)`
    appends `\r` (`0x0D`) (call `println()` for a blank line).
  - `printAt(row, col, s[, color = 0xff, maxLen = 0xffff])` positions the
    cursor with KERNAL `plot`, prints the `string` or `ubyte[]` view, and
    when an explicit colour is given sets and restores the text colour.
  - `clearScreen^0xe544()` clears the screen through the KERNAL.

- `input.kt` (requires `kernal.kt` and `screen.kt`) — keyboard input:
  - `waitKey(): ubyte` polls `getin` (`GETIN`, `$FFE4`) until a non-zero
    PETSCII byte arrives from the keyboard buffer and returns it.
  - `inputLine(var buf: ubyte[], maxLen: uword): uword` reads a line into `buf`
    (capacity `maxLen` bytes including the NUL terminator) at the current
    KERNAL cursor position, so call it after `println` to get a field on the
    next line. Reverse-video block cursor, insert-at-cursor typing, cursor
    left/right, delete/backspace, Return, and a scrolling window when the
    text is wider than the screen from the cursor column. Returns the stored
    length and always NUL-terminates; on Return the KERNAL cursor moves to
    the start of the next line.

- `fixdec.kt` (`package wolin`) — integer-only 7-significant-digit decimal
  floating-point arithmetic with zero IEEE-754 `float` or 32-bit division
  runtime helpers:
  `struct Dec { var mantissa: udword; var exp: byte; var neg: ubyte }` with
  canonical zero `(0, 0, 0)` and exponent range `-99..99`. Error codes:
  `DEC_OK`, `DEC_ERR_SYNTAX`, `DEC_ERR_OVERFLOW`, `DEC_ERR_DIV0`,
  `DEC_ERR_RANGE`. Operations: `decZero`, `decCopy`, `decIsZero`, `decFromU32`,
  `decNeg`, `decAbs`, `decCmp`, `decAdd`, `decSub`, `decMul`, `decDiv`,
  `decParse`, `decFormat` (plain in `[1e-4, 1e7)`, scientific outside), and
  `decPlain`.

- `math_int.kt` — xorshift32 integer pseudo-random generator: 32-bit state,
  period 2^32 − 1, shifts and xors only. The sequence is deterministic;
  `seedRandomInt(seed: udword)` selects it and maps a zero seed to a nonzero
  default (zero is a fixed point). Draw with `randomUdword()`,
  `randomUword()` (high 16 bits), or `randomUbyte()` (high 8 bits).
  Not cryptographic.

- `math_float.kt` — the same xorshift32 core with its own state.
  `seedRandomFloat(seed: udword)` seeds it; `randomFloat(): float` returns a
  uniform value in `[0, 1)` with 23 mantissa bits, without an
  integer-to-float conversion or a division: the top 23 state bits become
  the significand of a float in `[1, 2)` and `1.0` is subtracted. Not
  cryptographic.

- `heap.kt` — C64 RAM free-list allocator and the compiler's closure/owner
  runtime. `heapInit()` manages free RAM between the end of static BSS and
  `HEAP_STACK_RESERVE` (`4096`) bytes below the software stack;
  `heapInitRange(start, end)` selects an explicit arena.
  `heapAlloc(bytes: uword): uword` / `heapFree(ptr: uword)` split and
  coalesce 2-byte-aligned blocks (minimum 4 bytes), with
  `heapIsAllocated(ptr)`, `heapAvailable()`, `heapBytesFree()`,
  `heapBytesUsed()`, `heapLargestFreeBlock()`. Plain `heapAlloc` returns
  uninitialised payload bytes. `heapAllocFor<T>()` and `heapNew<T>` use the
  internal `heapAllocZeroed` helper and therefore return a zeroed block (so
  `own` fields start null before any body/assignment runs). Generic helpers
  `heapAllocFor<T>()`, `heapNew<T> { v -> … }`, `heapTryNew<T> { v -> … }`,
  `heapRead<T>(addr) { … }` and `heapWrite<T>(addr) { … }` are `inline fun`s
  with no call overhead. `heapNew<T>` returns `own T`; a failed allocation
  returns a zero owner whose drop is a no-op, and dereferencing it is
  unrecoverable. `heapTryNew<T>` returns `own T?`; on OOM it returns `null`
  without running the body, so the caller can handle failure with `== null` /
  `!= null`. `heapAllocFor<T>()` returns a raw `uword` (zero on failure). The
  file also declares the `Drop` trait, the `internal __ownFromUword<T>`
  bridge, the `internal __rcFromUword<T>` bridge, and the compiler's
  `internal` heap-closure ABI (`__closureAllocEnv`, `__closureFreeEnv`,
  `__closureBoxAlloc`, `__closureBoxRetain`, `__closureBoxRelease`).
  Reference-counted shared objects use `rcNew<T> { v -> … }` (returns
  `Rc<T>`; zero handle on OOM, unrecoverable on use) and `rcTryNew<T> { v -> … }`
  (returns `Rc<T>?`; null and skipped body on OOM). Both allocate a zeroed block
  of `2 + sizeOf<T>()` bytes (`[count: uword][payload]`), store count `1`, and
  run the body on the payload at `addr + 2`. Internal helpers `__rcRetain(handle)`
  and `__rcRelease(handle): bool` increment/decrement the count; `__rcRelease`
  returns `true` when the caller must drop the payload and call `heapFree`.

- `reu_heap.kt` (requires `c64/reu.kt`) — 24-bit REU heap allocator and
  C64 RAM cache manager for 128 KiB–16 MiB REUs. `reuHeapInit(): bool`
  probes REU presence and installed bank count, and initialises a two-level
  BAM in REU Bank 0 (reserving block 0 at `0x000000` for `reuScratch` and
  blocks `1..bamPages` for the BAM). `reuAlloc(bytes: uword): udword`
  allocates contiguous 256-byte blocks and packs `(bytes, startBlock)` into
  a `udword` handle (`REU_NULL = 0` on failure). `reuFree(handle: udword):
  bool` coalesces freed blocks in the BAM (refusing while the block is
  pinned). An 8-slot (`2048`-byte) C64 LRU/pin cache backs `reuPinRead`,
  `reuPinWrite`, `reuUnpin`, `reuFlush`, `reuFlushAll`, and the `inline fun`
  scoped-borrow helpers `reuRead<T>`/`reuWrite<T>` (plus `reuAllocFor<T>`,
  `reuAllocInit<T>`, `reuForEach<T>`, `reuForEachWrite<T>`, `reuWithTemp<T>`). Status queries:
  `reuHeapAvailable()`, `reuTotalBanks()`, `reuTotalBlocks()`,
  `reuFreeBlocks()`. Generic inline `reuNew<T> { v -> … }` returns `reuOwn T`
  from a zeroed block (zero handle on OOM, unrecoverable on use);
  `reuTryNew<T> { v -> … }` returns `reuOwn T?` (null and skipped body on OOM
  or pin failure). The `internal __reuOwnFromUword<T>` bridge is callable only
  from package `wolin`; `reuOwn` programs link `c64/reu.kt`,
  `wolin/reu_heap.kt`, and `wolin/heap.kt` for `Drop`.
  `reuReserveBlocks(startBlock: uword, count: uword): bool` atomically reserves
  a contiguous block range in the BAM so `reuAlloc`/`reuNew` never hand it out
  (used with `wolin.os` to reserve Bank 1 via
  `reuReserveBlocks(256, OS_REU_SLOT_BLOCKS)` after `reuHeapInit()`).
  Constants: `REU_NULL`, `REU_BLOCK_SIZE` (256), `REU_CACHE_SLOTS` (8),
  `REU_CACHE_BYTES` (2048). Preemption-safe across `wolin.os` tasks (masks
  `CPU.I` during BAM/cache updates); do not block while holding an explicit pin.

### Multitasking OS (`wolin/os/`, `package wolin.os`)

- `kernel.kt` — preemptive/cooperative REU-backed scheduler: `osInit`,
  `osStart`, `osSpawn`, `osYield`, `osSleep`, `osTaskExit`, `osTicks`,
  `osCurrentTask`, `osLock`/`osUnlock`/`osCritical`, panic handling, and
  resident vs process task split (`PROC_RESIDENT`,
  `OS_PROC_WINDOW_BASE = 0x6000`, `osSetTaskProcess`, process-bank table and
  first-free bank allocator).
- `sync.kt` — `Semaphore`, `Mutex`, `EventFlags`, `osKernalLock`/`Unlock`.
- `mailbox.kt` — 16-entry `Mailbox` ring buffer.
- `loader.kt` — `.wproc` validation and process startup:
  `osAllocProcBank`, `osFreeProcBank`, `osLoadProcessFromReu`,
  `osLoadLastError`; seeds process ZP and `.bss`; frees the bank when the last
  thread exits.
- `syscall_impl.kt` — resident implementations behind the fixed `$0900`
  vector table (tasks, mailboxes, semaphores, grow-memory, exec).
- `syscalls.kt` — fixed-address user declarations `sysYield^0x0900` through
  `sysExecReu^0x0924` (import from `.wproc` images; link only this file for
  processes).
- `loader.kt`, `syscall_impl.kt`, and `kernel.kt` are kernel-side; process
  images link only `stdlib/wolin/os/syscalls.kt`.

### Hardware (`c64/`)

- `kernal.kt` (`package c64.kernal`) — KERNAL entry points as fixed-address
  declarations: `readst`, `setlfs`, `setnam`, `second`, `kopen`, `close`,
  `clrchn`, `chkin`, `chkout`, `chrin`, `chrout`, `ciout`, `acptr`,
  `listen`, `talk`, `tksa`, `unlsn`, `untalk`, `load`, `save`, `membot`,
  `memtop`, `ramtas`, `iobase`, `ioinit`, `cint`, `clall`, `screen`,
  `plot`, `getin`, `scnkey`, `stop`, `rdtim`, `settim`, `udtim`, `setmsg`.
  Parameters and return values name their CPU register; overloads expose the
  Carry result (`bool`, or `out err: bool^CPU.C`) and the secondary
  register (`out hi`).
- `petscii.kt` (`package c64.petscii`) — the PETSCII control codes returned
  by `GETIN` and accepted by `CHROUT`, as `ubyte` constants in `enum
  Petscii`: `Petscii.RETURN`, `Petscii.DELETE`, the cursor keys, `HOME`,
  `CLEAR`, `INSERT`, `REVERSE_ON`/`REVERSE_OFF`, the character-set
  switches, the colour codes, the function keys, and `STOP`/`RUN`. Every
  use inlines the value; the enum occupies no storage.
- `vic.kt` (`package c64.vic`) — the VIC-II register map (`$d000-$d02f`) as
  fixed-address `ubyte` windows: `sprite0X`…`sprite7Y`, `spriteXHigh`,
  `controlRegister1`/`controlRegister2`, `rasterCounter`, `lightPenX`/`Y`,
  `spriteEnable`, `spriteYExpansion`, `screenAddressHigh`/`Low`,
  `interruptStatus`/`interruptEnable`, `spriteDataPriority`,
  `spriteMulticolor`, `spriteXExpansion`, the two read-only collision
  registers, `borderColor`, `backgroundColor0`–`backgroundColor3`,
  `multicolorBackground0`/`1`, and `spriteColor0`–`spriteColor7`. Enums name
  the values: `Color` (the 16 palette entries), `SpriteMask`,
  `InterruptSource`, `InterruptFlag`, `Control1`, `Control2`.
- `sid.kt` (`package c64.sid`) — the SID register map (`$d400-$d41f`) as
  fixed-address windows: the three voices (frequency, pulse width, control,
  attack/decay, sustain/release), the filter (cutoff, resonance and routing,
  mode and volume), and the read-only `paddle1X`/`paddle1Y`,
  `oscillator3Random`, `envelope3`. Enums: `Waveform`, `VoiceControl`,
  `FilterRouting`, `FilterMode`, `Volume`.
- `cia.kt` (`package c64.cia`) — both MOS 6526 interface adapters: CIA 1 at
  `$dc00` (`cia1*`) and CIA 2 at `$dd00` (`cia2*`), each with the sixteen
  registers (ports and directions, the two timers, the time-of-day clock,
  the serial data register, interrupt control, the two control registers).
  Enums: `CiaControl`, `TimerBClock`, `CiaInterruptSource`, `InterruptMask`,
  `JoystickButton`, `VicBank`. The control registers read back the timers'
  running state, and the interrupt control register clears its flags when
  read.
- `ultimate.kt` (`package c64.ultimate`) — the Ultimate 64 turbo control
  registers: `turboControl` (`$d031`, speed index in bits 3-0, badline
  timing in bit 7), `turboEnableBit` (`$d030`), the write-only SuperCPU
  speed-select registers (`$d07a` normal, `$d07b` turbo), and the read-only
  `superCpuModeDetect` (`$d0bc`). The registers are only decoded when the
  Ultimate menu's Turbo Mode selector is set to `U64 Turbo Registers` or
  `Turbo Enable Bit`; otherwise they read `$FF`. Enums: `TurboBadline`,
  `TurboSpeedU64`, `TurboSpeedU64E2`, `TurboEnableWrite`, `TurboEnableRead`.
  `setTurbo(speed, badline)` writes the speed index and badline bit in one
  store.
- `reu.kt` (`package c64.reu`) — the RAM Expansion Unit controller registers
  (`$df00-$df0a`) and DMA helpers for 1700/1764/1750-compatible units.
  `swapIn(c64Addr, reuAddr, length)` copies REU → C64, `swapOut` copies
  C64 → REU, `fill(c64Addr, length, value)` fills through a fixed REU byte,
  and `copy(dest, src, length)` stages a block in the REU, which makes it
  safe for overlapping ranges. `transfer(...)` runs any `ReuCommand`
  (`STASH`, `FETCH`, `SWAP`, `COMPARE`) and `setReuAddress(...)` loads the
  three REU address registers; `ReuAddressControl` names the fixed-address
  modes. `length` is the hardware transfer length: 0 means 65536 bytes, and
  a range may wrap at the end of C64 RAM or the REU. `fill` and `copy` use
  `reuScratch` (bank 0 by default); set it to an unused area first, leaving
  `length` bytes free for `copy`. The helpers restore counting mode when
  they finish.
- `hires.kt` and `hires_tables.kt` (`package c64.hires`) — the hi-res
  bitmap library and its lookup tables, linked with `--hires` (which selects
  `stdlib/link/c64-hires.ld`): code lives in `$0801-$bfff`, the stack in
  `$c000-$cfff`, I/O at `$d000-$dfff`, and the bitmap at `$e000-$ffff`
  (8000 bytes, with `$ff40-$ffff` reserved). `hiresInit(border, background,
  foreground)` selects VIC bank 3 and standard bitmap mode, fills the screen
  matrix with the cell colours, and saves `$01`, `$d011`, `$d015`, `$d016`,
  `$d018`, `$d020`, `$d021`, `$dd00` and `$cc`; `hiresDone()` restores
  them. `clear()` zeroes the bitmap. `plot`, `hline`, `vline` and `line`
  read the bitmap, so the KERNAL must be out: wrap a drawing batch with
  `setKernal(false)` / `setKernal(true)`. The `$01` values used for that
  banking are exposed as `bankIn`, `bankOut`, and `allRam`. Coordinates are
  not clipped;
  valid X is 0-319 and Y is 0-199. `waitVblank()` spins until the raster
  reaches line 250, which is vertical blank on PAL and past the visible rows
  on NTSC. Constants: `HIRES_WIDTH`,
  `HIRES_HEIGHT`, `HIRES_BITMAP_BYTES`, `HIRES_CELLS`, `HIRES_MEM_POINTERS`.
  The tables are `rowTable`, `bitMask`, `leftMask`, `rightMask`.


### Linker scripts (`link/`)

Not source files; pass them to the compiler with `-T`/`--linker-script`
(or through `--hires`/`--all-ram`, which select the first two):

- `c64-hires.ld` — the hi-res map: RAM ends at `$c000`, stack at
  `$c000-$cfff`, I/O at `$d000-$dfff`, bitmap under the KERNAL at
  `$e000-$ffff`.
- `c64-allram.ld` — the all-RAM map: code and data across `$0801-$ffff`,
  stack growing down from `$d000`.
- `c64-pinball.ld` — the `examples/pinball` map: code/LUTs/BSS in
  `$0801-$afff`, VIC bank 2 screen/sprite/charset at `$b000-$bfff`, tile
  buffers in `$c000-$cc7f`, stack at `$cc80-$cfff`, playfield buffers at
  `$e000-$f8ff`, and the hardware vectors at `$fffa-$ffff`.
- `c64-os.ld` — single-image multitasking OS map (`--os`): ZP `$0022-$008F`,
  RAM `$0801-$C7FF`, active soft stack `$C800-$CFFF`.
- `c64-gui-kernel.ld` — no-KERNAL hires GUI OS kernel (`--os-gui-kernel`): ZP
  `$0022-$007F`, RAM `$0801-$5FFF`, OS/GUI syscall jump tables at
  `$0900-$097F`, kernel text from `$0980`, VIC Bank 3 screen/bitmap at
  `$C000/$E000`.
- `c64-gui-proc.ld` — standalone GUI `.wproc` image (`--os-gui-proc`): ZP
  `$0080-$00F9`, header at `$6000` (flags bit 3), code at `$6010`, window
  `$6000-$BFFF`.
