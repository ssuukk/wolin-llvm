# Hi-res Routines Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a 320×200 hi-res library with `setKernal`, `clear`, `plot` and `line`, and a `--hires` link mode that puts the bitmap under the KERNAL and reserves `$C000-$CFFF` for the soft stack.

**Architecture:** A custom `link.ld` in the link work directory is found first because the driver passes `-Wl,-L,<workDir>`. The bitmap is `$E000-$FFFF` in VIC bank 3; stores reach the RAM under the KERNAL, so drawing writes need no banking. `setKernal(false)` is the caller's one switch for a whole drawing batch; `plot` and `line` assume it and do no banking themselves. The table-driven plot follows the Codebase64 TWW/Creators routine; the line is the standard Bresenham.

**Tech Stack:** Kotlin/JVM 21, Gradle, LLVM-MOS SDK v23.2.0, VICE 3.10 binary monitor.

**Spec:** `docs/superpowers/specs/2026-12-03-hires-memory-design.md`

## Global Constraints

- Bitmap `$E000-$FFFF`; 8000 bytes used; `$FF40-$FFFF` is not bitmap.
- Video matrix `$DC00-$DFFF`; colour RAM `$D800-$DBFF`.
- Code/rodata/data/bss `$0801-$BFFF`; soft stack `$C000-$CFFF`, `__stack = $D000`.
- `$D018 = $78`; CIA2 `$DD00` bits 0-1 = `%00`; `$D011 = $3B`; `$D016 = $08`.
- `--hires` is the only new CLI switch; it selects `stdlib/link/c64-hires.ld`.
- Public routines are exactly `hiresInit(border, background, foreground)`, `hiresDone()`, `setKernal(visible)`, `clear()`, `plot(x, y)`, `line(x0, y0, x1, y1)`.
- Coordinates are the caller's responsibility: `0 <= x < 320`, `0 <= y < 200`. No clipping.
- `hiresInit` must run before `setKernal`, `plot` or `line`.
- `setKernal(false)` is required before `plot`/`line`; it disables interrupts and leaves them disabled. `setKernal(true)` restores the KERNAL and the caller's previous interrupt state. No KERNAL calls between the two.
- Do not clear or write `$FFFA-$FFFF`.

## Review Focus

- The `x = 255` / `x = 256` boundary: `plot` must map both X values to byte columns 31 and 32; the second half adds 32.
- `setKernal` state: `false` leaves the KERNAL out and interrupts disabled; `true` restores the saved banking and the caller's original interrupt state.
- Read-modify-write: two plots in the same byte must preserve both bits.
- `line` direction: reverse, vertical, horizontal and single-point lines must hit the same pixels as the forward form.
- `hiresDone` must restore `$D011`, `$D016`, `$D018`, `$DD00`, `$D020`, `$D021`, `$CC` and `$01`.
- `clear` must zero exactly 8000 bytes; the last 192 bytes are outside the bitmap.
- Misuse (plot before init, out-of-range coordinates, KERNAL calls while banked out) is documented, not defended against; the cost is part of the speed budget.

---

### Task 1: `--hires` link mode

**Files:**
- Create: `stdlib/link/c64-hires.ld`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Linker.kt`
- Modify: `src/main/kotlin/pl/qus/wolin/driver/Main.kt`
- Test: `src/test/kotlin/pl/qus/wolin/it/CliTest.kt`

**Interfaces:**
- Consumes: the SDK's `c64/lib/link.ld` content and `commodore.ld`.
- Produces: `Linker.link(..., linkerScript: Path? = null)`; `compileToPrgFile(..., hires: Boolean = false)`; the `--hires` CLI option.

- [ ] **Step 1: Write the failing CLI tests**

Add to `CliTest`:

```kotlin
@Test fun `hires keeps the program below C000`() {
    val dir = tempDir()
    val src = dir.resolve("t.wtk")
    src.writeText("fun main() { while (true) {} }")
    val prg = dir.resolve("t.prg")
    val rc = runCli(listOf("--hires", "-o", prg.toString(), src.toString()))
    assertEquals(0, rc, errOutput)
    val map = dir.resolve("t.prg.map").readText()
    assertTrue(map.contains("__stack = 0xD000"), map)
    val bss = Regex("(?m)^\\s*([0-9a-f]+)\\s+[0-9a-f]+\\s+[0-9a-f]+\\s+1\\s+\\.bss\\s*$")
        .find(map)?.groupValues?.get(1)?.toInt(16)
    assertTrue(bss != null && bss < 0xC000, "the hires .bss must stay below $C000:\n$map")
}

@Test fun `hires rejects a program that overflows the 46K region`() {
    val dir = tempDir()
    val src = dir.resolve("t.wtk")
    src.writeText(
        """
        var pad: ubyte[uword, 47000]
        fun main() { pad[0] = 1; while (true) {} }
        """.trimIndent(),
    )
    val prg = dir.resolve("t.prg")
    val rc = runCli(listOf("--hires", "-o", prg.toString(), src.toString()))
    assertNotEquals(0, rc)
    assertTrue(errOutput.contains("will not fit in region 'ram'"), errOutput)
    // The same program fits the default $0801-$CFFF region.
    val rcDefault = runCli(listOf("-o", prg.toString(), src.toString()))
    assertEquals(0, rcDefault, errOutput)
}
```

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.it.CliTest'`
Expected: the two new tests fail because `--hires` is not a recognised option.

- [ ] **Step 3: Add the linker script**

Create `stdlib/link/c64-hires.ld` with the spec's content:

```ld
__basic_zp_start = 0x0002;
__basic_zp_end = 0x0090;

MEMORY {
    ram (rw) : ORIGIN = 0x0801, LENGTH = 0xB7FF
}

INCLUDE commodore.ld

INPUT(unmap-basic.o)

__stack = 0xD000;

OUTPUT_FORMAT {
    SHORT(ORIGIN(ram))
    TRIM(ram)
}
```

- [ ] **Step 4: Implement the link path**

`Linker.link` gains `linkerScript: Path? = null`. When it is non-null, copy it to `workDir.resolve("link.ld")` and prepend `-Wl,-L,${workDir.toAbsolutePath()}` to the clang arguments. The driver's default `-L` paths follow, so the copied `link.ld` wins; `INCLUDE commodore.ld` and `INPUT(unmap-basic.o)` still resolve from the SDK paths.

`Main`:
- Add `val hires: Boolean` to `Options`.
- Parse `--hires` and add it to the usage text.
- `compileToPrgFile` gains `hires: Boolean = false`; when true, require `Path.of("stdlib/link/c64-hires.ld")` and pass it to `linker.link`.
- A missing script prints `error: hires linker script not found: ...` and returns non-zero.

- [ ] **Step 5: Run the tests and verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.it.CliTest'`
Expected: PASS, including the existing link-map tests.

- [ ] **Step 6: Commit**

```bash
git add stdlib/link/c64-hires.ld \
        src/main/kotlin/pl/qus/wolin/driver/Linker.kt \
        src/main/kotlin/pl/qus/wolin/driver/Main.kt \
        src/test/kotlin/pl/qus/wolin/it/CliTest.kt
git commit -m "feat: add --hires link map"
```

---

### Task 2: Tables, banking, init, restore, clear

**Files:**
- Create: `stdlib/c64/hires_tables.wtk`
- Create: `stdlib/c64/hires.wtk`
- Test: `src/test/kotlin/pl/qus/wolin/it/HiresTest.kt`

**Interfaces:**
- Consumes: `--hires` from Task 1.
- Produces: `hiresInit`, `hiresDone`, `setKernal(visible: bool)`, `clear`; the tables `rowTable`, `xTable`, `bitMask`; and the state globals `bankIn`, `bankOut`, `allRam`, `cpuPort`, `interruptMask`, `kernalOut`, `irqWasEnabled`.

- [ ] **Step 1: Generate the tables**

Run the generator and commit the output:

```bash
python3 - <<'PY'
from pathlib import Path

rows = [y * 40 for y in range(200)]
xs = [x // 8 for x in range(256)]
masks = [0x80 >> (x % 8) for x in range(256)]

def table(name, typ, values, fmt=str):
    out = [f"var {name}: {typ} = ["]
    for i in range(0, len(values), 16):
        chunk = ", ".join(fmt(v) for v in values[i:i + 16])
        out.append("    " + chunk + ("," if i + 16 < len(values) else ""))
    out.append("]")
    return "\n".join(out)

text = (
    "package c64.hires\n\n"
    + table("rowTable", "uword[ubyte, 200]", rows)
    + "\n\n"
    + table("xTable", "ubyte[ubyte, 256]", xs)
    + "\n\n"
    + table("bitMask", "ubyte[ubyte, 256]", masks, lambda v: f"0x{v:02x}")
    + "\n"
)
Path("stdlib/c64/hires_tables.wtk").write_text(text)
PY
```

`hires_tables.wtk` has 912 bytes of tables. `rowTable[y] = y*40`, `xTable[x] = x/8`, `bitMask[x] = 0x80 >> (x & 7)`.

- [ ] **Step 2: Write the failing init/banking/restore/clear tests**

Create `HiresTest` with a helper that compiles:

```kotlin
private fun compileHires(program: String): Pair<Path, Path> {
    val dir = Files.createTempDirectory("wolinc-hires")
    val app = dir.resolve("app.wtk")
    app.writeText(program)
    val output = dir.resolve("out.prg").toAbsolutePath()
    val sdk = SdkLocator.locate(
        env = System.getenv(),
        globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
    )
    val workDir = Files.createTempDirectory("wolinc-hires-ir")
    val linked = compileToPrgFile(
        listOf(
            Path.of("stdlib/c64/hires_tables.wtk"),
            Path.of("stdlib/c64/hires.wtk"),
            app,
        ),
        output,
        sdk,
        workDir,
        hires = true,
    )
    check(linked != null) { "the hires program did not compile" }
    return output to workDir
}
```

Test 0, write-through under ROM. This test does not use the library. It
writes `$AA` to `$A000` and `$BB` to `$E000` with `$01 = $37`, banks all
RAM (`$01 = $34`), reads both back into `$0400`/`$0401`, restores `$01 =
$3E`, and loops:

```kotlin
var cpuPort: ubyte^0x0001
var a000: ubyte^0xa000
var e000: ubyte^0xe000
var out: ubyte[ubyte]^0x0400
fun main() {
    cpuPort = 0x37
    a000 = 0xaa
    e000 = 0xbb
    cpuPort = 0x34
    out[0] = a000
    out[1] = e000
    cpuPort = 0x3e
    while (true) {}
}
```

Compile it without `--hires`, run it, and assert `$0400 = $AA` and
`$0401 = $BB`. This is the hardware behaviour the whole map depends on.

Test 1, init state. The program calls `hiresInit(0, 0, 7)`, copies `cursorBlink` and `cia2PortA` to `$0400`/`$0401`, and loops:

```kotlin
var out: ubyte[ubyte]^0x0400
fun main() {
    hiresInit(0, 0, 7)
    out[0] = cursorBlink
    out[1] = cia2PortA
    while (true) {}
}
```

Read `$D011-$D021`, `$DC00-$DC0F` and `$0400-$0401` with `ViceRunner`. Assert:

```kotlin
assertEquals(0x3b, at(0xd011) and 0x7f)   // BMM|DEN|RSEL|YSCROLL
assertEquals(0x08, at(0xd016))            // CSEL, no multicolour, no scroll
assertEquals(0x78, at(0xd018))            // matrix $DC00, bitmap $E000
assertEquals(0x00, at(0xd020))            // border
assertEquals(0x00, at(0xd021))            // background
assertEquals(0x70, at(0xdc00))            // matrix: fg 7, bg 0
assertEquals(0x01, low[0])                // cursor blink off
assertEquals(0x00, low[1] and 0x03)       // VIC bank 3
```

Test 2, restore. Before `hiresInit`, set known values; after `hiresDone`, copy `cursorBlink` and loop. Assert the values are restored:

```kotlin
controlRegister1 = 0x1b
controlRegister2 = 0x08
memoryPointers = 0x14
cia2PortA = 0x03
borderColor = 14
backgroundColor0 = 6
cursorBlink = 0
hiresInit(0, 0, 7)
hiresDone()
out[0] = cursorBlink
out[1] = cpuPort
while (true) {}
```

Read the same registers and assert `$D011 & 0x7f == 0x1b`, `$D016 == 0x08`, `$D018 == 0x14`, `$DD00 & 3 == 3`, `$D020 == 14`, `$D021 == 6`, `$CC == 0`, and `$01 == $3E` (the crt0 value).

Test 3, `setKernal`. The program calls `hiresInit`, then records `$01`
and the I flag on both sides of `setKernal(false)`/`setKernal(true)`:

```kotlin
var out: ubyte[ubyte]^0x0400
fun main() {
    hiresInit(0, 0, 7)
    setKernal(false)
    out[0] = cpuPort
    if (interruptMask) { out[1] = 1 } else { out[1] = 0 }
    setKernal(true)
    out[2] = cpuPort
    if (interruptMask) { out[3] = 1 } else { out[3] = 0 }
    while (true) {}
}
```

VICE reads `$0400-$0403` and asserts `out[0] & 0x07 == 0x05` (KERNAL
out, I/O in), `out[1] == 1` (interrupts disabled), `out[2] & 0x07 ==
0x06` (KERNAL back in) and `out[3] == 0` (interrupts restored).

Test 4, clear. The program calls `hiresInit`, writes `bitmap[0] = 0xff`
and `$FF40 = 0x5a` (a byte outside the 8000-byte bitmap), calls `clear()`,
copies 17 bytes to `$0400-$0410` with `setKernal(false)`, restores, and
loops:

```kotlin
var out: ubyte[ubyte]^0x0400
var outside: ubyte^0xff40
fun main() {
    hiresInit(0, 0, 7)
    bitmap[0] = 0xff
    outside = 0x5a
    clear()
    var i: uword = 0
    setKernal(false)
    while (i < 16) { out[i.toUbyte()] = bitmap[i]; i++ }
    out[16] = outside
    setKernal(true)
    while (true) {}
}
```

VICE reads `$0400-$0410`; assert the first 16 bytes are 0 and the last is
`$5a`. This pins the 8000-byte bound: `clear` must not touch `$FF40`.

- [ ] **Step 3: Run the tests and verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.it.HiresTest'`
Expected: FAIL at compile time because `stdlib/c64/hires.wtk` does not exist.

- [ ] **Step 4: Implement `hires.wtk`**

Declare the fixed windows locally so the library does not depend on `vic.wtk`/`cia.wtk`:

```kotlin
package c64.hires

const val HIRES_WIDTH: uword = 320
const val HIRES_HEIGHT: ubyte = 200
const val HIRES_BITMAP_BYTES: uword = 8000

var bitmap: ubyte[uword]^0xe000
var videoMatrix: ubyte[uword]^0xdc00
var spriteEnable: ubyte^0xd015
var cpuPort: ubyte^0x0001
var controlRegister1: ubyte^0xd011
var controlRegister2: ubyte^0xd016
var memoryPointers: ubyte^0xd018
var borderColor: ubyte^0xd020
var backgroundColor0: ubyte^0xd021
var cia2PortA: ubyte^0xdd00
var cursorBlink: ubyte^0x00cc
var interruptMask: bool^CPU.I

var savedPort: ubyte
var savedControl1: ubyte
var savedControl2: ubyte
var savedMemoryPointers: ubyte
var savedCia2PortA: ubyte
var savedBorder: ubyte
var savedBackground: ubyte
var savedCursorBlink: ubyte
var bankOut: ubyte
var bankIn: ubyte
var allRam: ubyte
var kernalOut: bool = false
var irqWasEnabled: bool = false
```

`hiresInit(border, background, foreground)`:
1. `interruptMask = true`; save the eight registers above.
2. `bankIn = savedPort`; `bankOut = (savedPort & 0xf8) | 0x35` (KERNAL out, I/O in); `allRam = (savedPort & 0xf8) | 0x34` (I/O out too).
3. Blank the display (`controlRegister1 = 0`), select VIC bank 3 (`cia2PortA = (cia2PortA & 0xfc)`), set `memoryPointers = 0x78`.
4. Zero the 8000 bitmap bytes.
5. With `cpuPort = allRam`, fill the 1000 video-matrix bytes with `(foreground * 16) | background` and disable sprites; restore `cpuPort = bankIn`.
6. Set `controlRegister2 = 0x08`, `controlRegister1 = 0x3b`, `borderColor = border`, `backgroundColor0 = background`, `cursorBlink = 1`.
7. `interruptMask = false`.

`hiresDone()`: `interruptMask = true`; restore `spriteEnable`, `cursorBlink`, `cia2PortA`, `memoryPointers`, `controlRegister2`, `controlRegister1`, `borderColor`, `backgroundColor0`, then `cpuPort = savedPort`, `kernalOut = false`; `interruptMask = false`.

`setKernal(visible: bool)`:

```kotlin
fun setKernal(visible: bool) {
    if (visible) {
        cpuPort = bankIn
        if (kernalOut && irqWasEnabled) { interruptMask = false }
        kernalOut = false
    } else {
        if (!kernalOut) {
            irqWasEnabled = !interruptMask
            kernalOut = true
        }
        interruptMask = true
        cpuPort = bankOut
    }
}
```

`setKernal(false)` is idempotent: a second call does not overwrite the
saved `irqWasEnabled`. `setKernal(true)` when the KERNAL is already in
leaves the I flag alone.

`clear()`: a `uword` loop `i < 8000` storing `bitmap[i] = 0`, with the KERNAL mapped in.

- [ ] **Step 5: Run the tests and verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.it.HiresTest'`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add stdlib/c64/hires.wtk stdlib/c64/hires_tables.wtk \
        src/test/kotlin/pl/qus/wolin/it/HiresTest.kt
git commit -m "feat: add hires banking, init and clear"
```

---

### Task 3: `plot` and `line`

**Files:**
- Modify: `stdlib/c64/hires.wtk`
- Modify: `src/test/kotlin/pl/qus/wolin/it/HiresTest.kt`

**Interfaces:**
- Consumes: `setKernal(visible)` and the tables from Task 2.
- Produces: `plot(x: uword, y: ubyte)` and `line(x0: uword, y0: ubyte, x1: uword, y1: ubyte)`, both assuming the caller has already called `setKernal(false)`.

- [ ] **Step 1: Write the failing plot/line tests**

The test program calls `setKernal(false)` once, draws, and leaves the
KERNAL out so the monitor reads `$E000-$FF3F` as RAM. Do not call
`setKernal(true)` before the loop: the bitmap is unreadable through the
KERNAL.

Plot test program:

```kotlin
package app
import c64.hires.*
fun main() {
    hiresInit(0, 0, 7)
    setKernal(false)
    plot(0, 0)
    plot(7, 0)
    plot(8, 0)
    plot(255, 0)
    plot(256, 0)
    plot(319, 199)
    while (true) {}
}
```

VICE reads `$E000-$FF3F` (8000 bytes). Assert:

```kotlin
assertEquals(0x81, mem[0x0000])  // (0,0) bit 7, (7,0) bit 0
assertEquals(0x80, mem[0x0001])  // (8,0) bit 7
assertEquals(0x01, mem[0x001f])  // (255,0): byte 31, bit 0
assertEquals(0x80, mem[0x0020])  // (256,0): byte 32, bit 7
assertEquals(0x01, mem[0x1f3f])  // (319,199): last byte, bit 0
```

Read-modify-write test: `plot(0,0); plot(1,0)` must give `$C0` at `$E000`.

Line test program: `hiresInit`, `setKernal(false)`, then:

```kotlin
line(0, 0, 7, 0)     // $E000 = $FF
line(0, 1, 0, 8)     // bit 7 of $E028, $E050, ... $E140
line(0, 10, 7, 17)   // diagonal: one bit per row
line(7, 20, 0, 27)   // reverse diagonal
line(100, 100, 100, 100) // single point
```

Assert the horizontal row byte, the vertical bits at `$E028 + y*40`, the diagonal bits, and the single point. Use the table formulas to compute the expected byte/bit in the test rather than hand-writing every address.

- [ ] **Step 2: Run the tests and verify they fail**

Run: `./gradlew test --tests 'pl.qus.wolin.it.HiresTest'`
Expected: FAIL because `plot` and `line` are unresolved.

- [ ] **Step 3: Implement `plotRaw`, `plot` and `line`**

```kotlin
fun plotRaw(x: uword, y: ubyte) {
    var xl: ubyte = x.toUbyte()
    var at: uword = rowTable[y] + xTable[xl].toUword()
    if (x >= 256) { at = at + 32 }
    bitmap[at] = bitmap[at] | bitMask[xl]
}

fun plot(x: uword, y: ubyte) {
    plotRaw(x, y)
}
```

`plot` does no banking: it assumes the caller has called `setKernal(false)`.

`line` converts the endpoints to `word`, computes `dx = abs(x1-x0)`, `dy = abs(y1-y0)`, `sx`/`sy` signs, `ndy = -dy`, `err = dx - dy`. It assumes the caller has called `setKernal(false)` and loops:

```kotlin
plotRaw(x.toUword(), y.toUbyte())
if (x == tx) { if (y == ty) { break } }
var e2: word = err * 2
if (e2 >= ndy) { err = err + ndy; x = x + sx }
if (e2 <= dx) { err = err + dx; y = y + sy }
```

No `setKernal` call inside `line`. The endpoint check must be after the
plot so the end pixel is drawn.

- [ ] **Step 4: Run the tests and verify they pass**

Run: `./gradlew test --tests 'pl.qus.wolin.it.HiresTest'`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add stdlib/c64/hires.wtk \
        src/test/kotlin/pl/qus/wolin/it/HiresTest.kt
git commit -m "feat: add hires plot and line"
```

---

### Task 4: Example and documentation

**Files:**
- Create: `examples/hires.wtk`
- Modify: `Makefile`
- Modify: `README.md`
- Modify: `../../../reference/REFERENCE.md`

**Interfaces:**
- Consumes: `--hires`, `hiresInit`, `setKernal`, `clear`, `plot`, `line`.
- Produces: a buildable `examples/hires.prg` and the user-facing memory-map documentation.

- [ ] **Step 1: Add the example**

`examples/hires.wtk`:

```kotlin
package demo.hires

import c64.hires.*

fun main() {
    hiresInit(0, 0, 7)
    setKernal(false)
    clear()

    // Growing gaps give the rectangles perspective: a clean tunnel.
    var inset: uword = 0
    var step: uword = 2
    while (inset < 100) {
        var top: ubyte = inset.toUbyte()
        var bottom: ubyte = (199 - inset).toUbyte()
        var right: uword = 319 - inset
        line(inset, top, right, top)
        line(inset, bottom, right, bottom)
        line(inset, top, inset, bottom)
        line(right, top, right, bottom)
        inset = inset + step
        step = step + step
    }

    // Corner rays meet at the vanishing point.
    line(0, 0, 160, 100)
    line(0, 199, 160, 100)
    line(319, 0, 160, 100)
    line(319, 199, 160, 100)

    // Stay in the drawing bank: a static image needs no KERNAL restore.
    while (true) {}
}
```

- [ ] **Step 2: Add the Makefile rule**

Add:

```make
HIRES_STDLIB := stdlib/c64/hires_tables.wtk stdlib/c64/hires.wtk

examples/hires.prg: examples/hires.wtk $(HIRES_STDLIB) $(COMPILER_SRC)
	$(GRADLE) -q compileKotlin
	java -cp "$$($(GRADLE) -q printClasspath)" $(MAIN) --hires $(HIRES_STDLIB) $< -o $@
```

The explicit rule must win over the generic `examples/%.prg` rule.

- [ ] **Step 3: Build and run the example**

Run: `make examples/hires.prg`
Expected: the `.prg` and `.prg.map` are written.

Run the PRG under VICE (the existing test harness can autostart it) and confirm the diagonal lines are visible. If a manual run is used, `x64sc -autostart examples/hires.prg` must show the two diagonals.

- [ ] **Step 4: Document the CLI and the library**

`README.md` CLI list: add

```text
      --hires             link with the hi-res memory map
```

`../../../reference/REFERENCE.md`, stdlib section: add `stdlib/c64/hires.wtk` and
`stdlib/c64/hires_tables.wtk`, with the public functions (`setKernal`
included), the memory map (`$0801-$BFFF` code, `$C000-$CFFF` stack,
`$D000-$DFFF` I/O, `$E000-$FFFF` bitmap), the VIC bank 3 setup, and the
rule that `clear` works either way but `plot`/`line` require
`setKernal(false)` because they read the bitmap. State that `--hires` is
required, that `setKernal(true)` restores the KERNAL, and that coordinates
are not clipped.

- [ ] **Step 5: Run the full test suite**

Run: `./gradlew test --console=plain`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 6: Commit**

```bash
git add examples/hires.wtk Makefile README.md REFERENCE.md
git commit -m "docs: add hires example and memory-map notes"
```
