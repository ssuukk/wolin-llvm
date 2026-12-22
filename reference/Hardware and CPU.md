## Fixed addresses and hardware

`var x: T^0xADDR` (or `^CONST_VAL`, `^(CONST_EXPR)`, `^Enum.ENTRY` of type `uword`)
declares the variable *at* the address: reads and writes
(including array element indexing and `++`/`--` on fixed-address arrays and
fixed-address struct fields) are direct `volatile` loads and stores of the
variable's width, and the variable has no storage of its own.

A `string` variable is a pointer, so its fixed-address slot holds a 2-byte
pointer; reads load that pointer and index the bytes it points at, exactly
like a global or local string.

```kotlin
var border: ubyte^0xd020         // the VIC-II border colour register
var screen: ubyte[ubyte]^0x0400  // screen RAM

fun main() {
    border = 6
    screen[10] = 13
}
```

### Dynamic memory-attached variables (`^expr`) and `addrOf`

Global `^0xADDR` (and constant `uword` expression) declarations fix a variable
at a compile-time constant address (folding to `FixedAddress`/`FixedArray` with
no runtime pointer capture). Inside a function, a local `var` or `val` may
instead attach to any runtime `uword` address expression via `^(expr)` (or
`^ident`), and `addrOf(target)` obtains the `uword` address of an existing
variable, array, struct field, or element:

```kotlin
fun writeWordAt(addr: uword, value: uword) {
    var cell: uword^(addr) = value   // volatile 16-bit write at runtime address
}

fun readOffset(base: uword, off: ubyte): ubyte {
    val byteAt: ubyte^(base + off.toUword())
    return byteAt                    // volatile 8-bit read
}

var spriteData: ubyte[64]

fun main() {
    val ptr: uword = addrOf(spriteData)
    val elemAddr: uword = addrOf(spriteData[3])
    val vicAddr: uword = addrOf(border) // works on fixed-address ^0xD020 too
    writeWordAt(0x0400, ptr)
}
```

- **Pointer capture at declaration.** `var x: T^(expr)` evaluates `expr`
  once at the declaration site, stores the resulting `ptr`, and performs
  `volatile` loads/stores on every subsequent read or write of `x`. Local
  fixed-size arrays `var buf: T[N]^(expr)` and unsized views
  `val v: T[]^(expr)` are also supported.
- **String views.** A fixed-address string (`var s: string^0x500`) is a
  2-byte pointer variable at that address: a read loads the pointer, exactly
  like a global or local string. A string view at a runtime `^(expr)`
  address is rejected (`View ... does not support string type`).
- **No separate `peek`/`poke` compiler primitive.** Dynamic `^expr` locals
  are the underlying language mechanism; `../stdlib/wolin/mem.kt` wraps them
  into `inline fun peek`, `poke`, `peekWord`, and `pokeWord`.
- **`addrOf(target)`.** Accepts a global/local scalar, array, struct,
  fixed-address variable (`^0xD020`), dynamic `^expr` variable, array
  element (`arr[i]`), or struct field (`s.f`) and returns its `uword`
  address. Cannot take a `CPU.*` flag, `const` scalar, or function literal.
- **`sizeOf<T>()` and `sizeOf(expr)`.** Returns the compile-time byte size
  of `T` (or `expr`'s type) as a constant `uword` (`1..65535`). Constant-folds
  in `const val`, `enum` entries, and global initialisers. Rejects `unit`,
  unsized slice views (`T[]`), type locations, and sizes `> 65535`.
- **Scoped REU borrow (`reuRead<T>(handle) { v -> ... }` / `reuWrite<T>(handle) { v -> ... }`).**
  Requires `../stdlib/wolin/reu_heap.kt` (`stdlib/c64/reu.kt` + `stdlib/wolin/reu_heap.kt`).
  Evaluates `handle` (`udword`) once, pins it via `reuPinRead`/`reuPinWrite`,
  and if the returned cache address is non-zero binds `v` as a local `T^(addr)`
  view (`val` with read-only elements for `reuRead`, mutable `var` for `reuWrite`),
  executes the block inline in the enclosing function's scope, and automatically
  calls `reuUnpin` in LIFO order on normal exit, `return`, `return@`, `break`,
  and `continue`. Evaluates to `bool` (`true` if pinned and executed, `false`
  for `REU_NULL` or cache exhaustion).
- **Restrictions.** Runtime `^(expr)` is local-only (globals require a
  constant `uword` address), must type-check as `uword`, and cannot declare
  a `const`, `CPU.*`, or `string` variable.

### Placement attributes (`@zeropage`, `@align`, `@section`)

File-scope declarations (`var`, `val`, and `const val` arrays) accept
linker placement annotations to control zero-page usage, alignment, and
custom sections; functions and `impl` methods also accept `@section("name")`:

```kotlin
@zeropage var irqFlag: bool          // .zp.bss (zero-initialised)
@zeropage var pointer: uword = 0x0400 // .zp.data (initialised before main)
@zeropage const val masks: ubyte[4] = [1, 2, 4, 8] // .zp.rodata

@align(64) var sprite0: ubyte[64]    // 64-byte aligned VIC-II sprite block
@align(256) const val sineTable: ubyte[256] = { i -> i } // page-aligned LUT
@section(".myram") var custom: ubyte[16] // custom ELF/linker section

@section(".reu_rodata") const val MENU_BLOB: ubyte[64] = [ /* in REU Bank:$C000+ */ ]
@section(".ovl0") private fun coldRoutine() { /* paged into $B000 on demand */ }
```

- **`@zeropage`.** Places the variable in LLVM-MOS zero-page (`$0022..$008F`,
  avoiding LLVM-MOS's `__rc0..__rc31` virtual registers): `.zp.rodata` for
  `const` arrays, `.zp.bss` for zero-initialised globals, and `.zp.data`
  for non-zero initialisers. Pointers to `@zeropage` variables remain
  uniform 16-bit pointers (`addrOf` works identically).
- **`@align(n)`.** Emits LLVM `, align n` for a power of two `n` in
  `1..65536`. On the 6502 this prevents hardware misalignments (such as 64-byte
  VIC sprites or 2048-byte charsets) and eliminates `+1` cycle page-cross
  penalties on hot indexed table reads (`@align(256)`).
- **`@section("name")`.** Emits `section "name"` verbatim in raw ASCII (not
  PETSCII-converted), for custom memory maps (`--linker-script`) and per-process
  REU `.reu_rodata` / `.ovl0`–`.ovl7` overlays (`--os-gui-proc`). Functions
  annotated with `@section` automatically receive LLVM `noinline` so LTO never
  inlines overlay code across section boundaries.
- **Restrictions.** On variables, placement attributes are rejected on locals,
  struct fields, `^0xADDR` fixed-address variables, and scalar `const`
  declarations; `@zeropage` takes no arguments and cannot be combined with
  `@section`. On functions, `@section` cannot be combined with `inline`,
  `external`, or `^0xADDR` fixed-address declarations.

### Inline assembly, `nop()`, and `brk()`

Cycle-exact or privileged 6502 instructions can be emitted directly with
`asm(...)`, `nop()`, and `brk()`:

```kotlin
fun waitBadline() {
    nop()
    asm("sta $d020\nlda #$06")   // raw ASCII, $hex preserved literally
}

fun incBorderViaAsm(color: ubyte) {
    asm("sta $d020", "a", color) // pass operand in A
}

fun triggerMonitor() {
    brk()
}
```

- **Side-effect form `asm("template")`.** Emits an assembly block with type
  `unit` and LLVM-MOS's full conservative clobber mask
  (`"~{a},~{x},~{y},~{flags},~{memory}"`), forcing the backend to preserve any
  live registers around the block.
- **Constraint form `asm("template", "constraints", operands...)`.** Passes
  additional arguments directly to LLVM `call ... asm sideeffect` with the
  supplied constraint string.
- **Raw ASCII & literal `$` (no PETSCII).** Unlike normal Wolin strings,
  `asm` templates and constraints are **never** PETSCII-converted (so
  lowercase mnemonics `lda`/`sta` stay lowercase) and `$` followed by hex
  digits (`$d020`, `$0400`) is kept verbatim instead of expanding as string
  interpolation. `${...}` interpolation inside inline `asm` is rejected.
- **`nop()` and `brk()`.** Built-in `unit` intrinsics emitting single-word
  `nop` and `brk` inline assembly with empty clobbers (`""`).

### CPU registers

A mutable `var` cannot live in a general CPU register: `var x: ubyte^CPU.X` is
rejected by the checker. The exception for `var` is a writable status flag:
`var maskInterrupts: bool^CPU.I` (the interrupt flag) and
`var carry: bool^CPU.C` (the carry flag). A write lowers to `sei`/`cli` for
`CPU.I` or `sec`/`clc` for `CPU.C`; a read returns the bit as a `bool`.

Read-only local `val` bindings (`val y: ubyte^CPU.Y`, `val w: uword^CPU.XY`,
`val n: bool^CPU.N`, `val z: bool^CPU.Z`, `val v: bool^CPU.V`,
`val c: bool^CPU.C`, `val i: bool^CPU.I`) are allowed **without** an `=`
initialiser. They capture the register or flag immediately at the declaration
point into a read-only local slot. Because LLVM may still schedule instructions
between a ROM call and the following statement, prefer `out` parameters when
capturing secondary results from ROM routines.

| Register | Type | Notes |
|---|---|---|
| `CPU.A` `CPU.X` `CPU.Y` | `ubyte` | ROM parameters/returns/out, local `val` |
| `CPU.AX` `CPU.XY` | `uword` | 16-bit pairs (low byte first); ROM parameters/returns/out, local `val` |
| `CPU.C` | `bool` | Carry flag; `var`, local `val`, ROM parameters/returns/out |
| `CPU.I` | `bool` | Interrupt flag; `var`, local `val` |
| `CPU.N` `CPU.Z` `CPU.V` | `bool` | Negative, Zero, Overflow flags; local `val`, ROM `out` |

### ROM calls

A function declared with a fixed address and **no body** is a ROM (or any
fixed-address) routine. Every input parameter names the register (`CPU.A/X/Y`),
register pair (`CPU.AX/XY` on `uword`), or Carry flag (`bool^CPU.C`) it
arrives in. A `bool^CPU.C` input emits `sec`/`clc` immediately before `jsr`.

An `out` parameter captures an additional register (`CPU.A/X/Y`), register pair
(`CPU.AX/XY`), or status flag (`CPU.C/N/Z/V`) atomically inside the `jsr`
wrapper and writes it to the caller's mutable variable, array element, or
struct field. A return type names the primary result register, register pair,
or Carry flag (`bool` / `bool^CPU.C`).

```kotlin
fun chrout^0xffd2(c: ubyte^CPU.A)
fun setLfs^0xffba(lfn: ubyte^CPU.A, channel: ubyte^CPU.Y, dev: ubyte^CPU.X)
fun setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)
fun membot^0xff9c(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY
fun rdtim^0xffde(out hi: ubyte^CPU.Y): uword^CPU.AX
fun chkin^0xffc6(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A

fun main() {
    chrout('A')
    setLfs(0, 0, 8)          // LFS to drive 8
    var hi: ubyte = 0
    val loMid = rdtim(hi)
    var err: bool = false
    val status = chkin(0, err)
}
```

A pair lists its registers low byte first: `CPU.AX` uses `A` as the low byte
and `X` as the high byte; `CPU.XY` uses `X` as the low byte and `Y` as the
high byte, the layout the C64 kernal uses for 16-bit addresses and values.

Every fixed-address call conservatively informs LLVM that `A`, `X`, `Y`,
the tracked status flags (`C`, `V`), and `memory` may be overwritten by the
routine, so live values in the caller are spilled and reloaded safely even
when the wrapper is inlined under `-O2`/`-flto`. Duplicate input registers or
duplicate output registers on the same declaration are rejected.

### `return@<address>`

Tail-jumps to a fixed address instead of returning — the "continue with the
ROM routine" idiom. Each function may carry several sites; the address lives
at the site.

```kotlin
fun patch() {
    // ... do the patch ...
    return@0xea31        // jump into the ROM, not back to the caller
}
```

### Interrupts

`interrupt fun` marks a function as a 6502 interrupt handler. The
modifier's only effect is the function's exit: a normal exit emits `rti`
(return from interrupt) instead of the usual `rts`. A 6502 interrupt
handler was entered by the interrupt mechanism, not by a `jsr`, so it must
return with `rti`.

The backend emits a prologue and epilogue around the body that save and
restore A, X, Y and the software stack pointer, so a handler may freely use
the CPU registers and declare local variables.

An `interrupt fun` may not take arguments and may not return a value:
"Arguments not allowed for interrupt function!", "Return not allowed for
interrupt function!".

**Installing the handler.** The compiler does not install the handler; the
program writes its address to an IRQ vector:

```kotlin
var irqVector: uword^0x0314 = 0
irqVector = raster
```

Two vectors, two exit styles:

- **$FFFE** (the hardware IRQ vector): the handler runs with only the CPU's
  pushed status and return address on the stack, so its `rti` exit is
  correct; the prologue's A/X/Y save/restore keeps the interrupted program
  safe.
- **$0314** (the KERNAL's IRQ vector): the KERNAL's IRQ entry ($FF48) has
  already saved A, X, Y on the stack before `jmp ($0314)`, so a bare `rti`
  would pop those saved registers instead of the return address. A handler
  installed here must end with `return@0xea31`: the KERNAL's default IRQ
  tail ($EA31 → $EA81) re-runs the KERNAL's own IRQ work (cursor blink, key
  scan, jiffy clock), acknowledges the CIA1 interrupt, restores the saved
  A, X, Y, and performs the final `rti`.

**`return@<address>`** turns the exit into a `jmp <address>` instead of the
`rti`. Inside a handler the standard form is `return@0xea31`; outside
handlers it tail-jumps into fixed ROM code. Inside an `interrupt fun` that
contains `return@<address>`, the compiler still preserves `A`, `X`, `Y`,
`__rc0`/`__rc1`, and all clobbered `__rc*` zero-page virtual registers via an
`"interrupt"` body behind a `naked` trampoline, leaving the original entry stack
intact for `$EA31`/`$EA81`. Any plain `return` or fall-through path in the
same `interrupt fun` still exits via `rti` (never `rts`).

```kotlin
interrupt fun raster() {
    // ... do the handler's work ...
    return@0xea31   // jmp $EA31: the KERNAL finishes the IRQ
}
```

**`naked interrupt fun`.** Omits the automatic LLVM register-saving prologue
and epilogue (emitting `naked` on the IR function). Normal fall-through and
`return` still exit via `rti`, and `return@<address>` still emits `jmp
<address>`. Use `naked interrupt fun` for cycle-exact raster handlers where
you explicitly save and restore only the registers you use in inline `asm`,
or perform a minimal state transition with no C/Wolin register clobbers.
A naked handler **cannot declare local variables**: with no prologue there
is no software-stack frame to reserve or release, so a local would be placed
at the interrupted program's stack pointer and overwrite its live frame.
`naked` is rejected on non-interrupt functions (`"naked modifier is only
allowed on interrupt functions"`) and cannot be combined with `inline`.

**Custom linker scripts (`--linker-script`, `-T`, and `--all-ram`).** By
default `wolinc` links against LLVM-MOS's standard C64 map. Two linker modes
open up the rest of the 64 KiB address space:

- `--all-ram`: selects `../stdlib/link/c64-allram.ld`, expanding usable program
  RAM across `$0800..$FFFF` (stack anchored in `$0200..$07FF`). Programs
  enabling `--all-ram` are responsible for banking out BASIC, KERNAL, and
  I/O via `$01` before reading or writing above `$9FFF` and for installing
  their own `$FFFE`/`$FFFA` vectors if KERNAL is banked out.
- `--os`: selects `../stdlib/link/c64-os.ld` for the single-image
  `package wolin.os` REU-backed multitasking map (exporting
  `.zp.noinit`/`.noinit` bounds and a 2 KiB active soft-stack window at
  `$C800..$CFFF`) and enables `--stack-interp`. See
  [Multitasking OS](Multitasking%20OS.md).
- `--os-gui-kernel`: selects `../stdlib/link/c64-gui-kernel.ld` for the
  no-KERNAL hires GUI OS resident kernel (`$01 = $35`): ZP `$0022-$007F`
  (`-mlto-zp=94`), RAM `$0801-$5CFF`, fixed OS/GUI syscall jump tables at
  `$0900-$097F`, kernel text from `$0980`, `$5D00-$5FFF` reserved for the
  768-byte resident mouse driver slot (`WMD1`), and VIC Bank 3 screen/bitmap at
  `$C000/$E000`. Enables `--stack-interp`.
- `--os-gui-proc`: selects `../stdlib/link/c64-gui-proc.ld` for a standalone
  GUI `.wproc` process image: ZP `$0080-$00F9` (`-mlto-zp=122`), 16-byte header
  at `$6000` (flags bit 3 = GUI, bit 4 = REU extension), code at `$6010`,
  window `$6000-$BFFF`, plus optional REU-backed `.reu_rodata` and `.ovl0`–`.ovl7`
  4 KiB code overlays at `$B000-$BFFF` stored in `procBank:$C000-$FF7F`. Enables
  `--stack-interp`.
- `--os-gui-drv`: selects `../stdlib/link/c64-gui-drv.ld` for a 768-byte
  loadable resident mouse driver (`WMD1`) at `$5D00-$5FFF` with zero private ZP
  (`-mlto-zp=0`, `-nostartfiles`), 16-byte header (`JMP drvInit`, `JMP drvPoll`,
  `'M','D'`, ABI v1, flags, 6-byte name). Enables `--stack-interp`.
- `--stack-interp`: allocates `"${expr}"` interpolation buffers via entry-block
  `alloca [256 x i8]` on the soft stack instead of static `.bss` globals, making
  string interpolation reentrant across tasks.
- `--linker-script <path>` / `-T <path>`: supplies a custom `.ld` script to
  `mos-c64-clang`. All profile selectors (`--hires`, `--all-ram`, `--os`,
  `--os-gui-kernel`, `--os-gui-proc`, `--os-gui-drv`, and `--linker-script`) are
  mutually exclusive.
