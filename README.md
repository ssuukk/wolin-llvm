# wolinc — the Wolin compiler

Wolin is a Kotlin-inspired language for the Commodore 64. The compiler, `wolinc`
emits LLVM IR and hands it to the LLVM-MOS toolchain, so the backend, the optimiser 
and the linker are the upstream ones rather than a hand-written code generator.

Wolin looks like Kotlin, but it compiles for a 6502. The syntax is Kotlin-shaped; the semantics are 6502. It adds hardware and memory mechanisms Kotlin has no equivalent for.

## Close to hardware

- **Hardware variables.** `var border: ubyte^0xd020` *is* the VIC-II border register
- **CPU registers as named locals.** `fun foo(a: ubyte^CPU.A, b: ubyte^CPU.X): ubyte^CPU.A` names the registers each argument arrives in and the return register; `out` parameters capture secondary results (`out hi: ubyte^CPU.Y`) around the `jsr`.
- **Interrupt functions.** `interrupt fun` and `naked interrupt fun` are 6502 ISRs; `return@0xea31` tail-jumps into the KERNAL; 
- **Inline assembly.** write a whole block of assembly or use just Wolin functions `asm(...)`, `nop()`, and `brk()` to emit raw instructions; 
- **ROM routines are declarations.** `fun chrout^0xffd2(c: ubyte^CPU.A)` names the register each argument arrives in, and `out` parameters capture secondary results (`out hi: ubyte^CPU.Y`) around the `jsr`.
- **6502-oriented operators.** `shl`, `shr`, `ushr`, `rol`, `ror`, `xor`, `~`, plus in-place bit mutations (`:=` sets, `.=` clears, `&=`/`|=` mask). Precedence differs from Kotlin: `&` is multiplicative, `|` additive, and shifts are infix.
- **Memory maps as build flags.** `--hires` selects the bitmap map, `--all-ram` exposes the full `$0801-$ffff`, and `-T` takes a custom linker script.
- **PETSCII strings.** Source strings and character literals are converted to PETSCII at compile time; `"${expr}"` interpolation has a static 256-byte buffer per template site.
- **An exact-width numeric model.** `ubyte`/`byte`, `uword`/`word`, `udword`/`dword`, and IEEE-754 `float`; no implicit promotion, mixed types are a compile error, and explicit `to*()` conversions are the only way across widths. `.lo`/`.hi` and `uword(hi, lo)`/`udword(hi, lo)` split and join words.
- **Powerful and architecture-optimized arrays.** `ubyte[ubyte]` optimizes for 6510 architecture. Unsized `T[]` views accept any array or `slice(arr, offset)`;

## Your C compiler can't do these

- **Closures without mandatory heap allocation.** Immutable captures up to two bytes pack into the closure cell's 2-byte environment slot and escape freely; mutable `var` upvalues and larger captures are heap-boxed with refcounted upvalues. Higher-order `inline fun` and trailing lambdas splice at the call site, and `return` inside them is a non-local return.
- **`trait` + `impl`, bringing Rust to Kotlin.** A struct opts in with `impl Type : Trait`; traits may have default bodies and supertraits. A trait is also a type: its value is a 4-byte `(data, vtable)` cell, dispatch goes through a static per-`(struct, trait)` vtable, and upcasts are O(1).
- **String interpolation.** Outputting text was never easier: `println("Hello, ${name}!")` compiles to a single `chrout` call with a PETSCII string in a static buffer. The compiler generates the buffer and the code to fill it at compile time.

## Heap without pointers?

- **No general-purpose pointers; three explicit memory mechanisms.** Fixed-address `T^0xADDR` names storage at an address; a borrow parameter `T^` / `var T^` passes caller storage by reference with no copy and cannot escape the call; `own T` is a 2-byte move-only owner. Kotlin has none of these.
- **Ownership with compiler-inserted cleanup.** `own T` requires `impl T : Drop`; at every scope exit the compiler emits a null test, `drop()`, then `heapFree()`. Moves zero the source, and the checker rejects use after move. Drops and `defer` share one LIFO stack.
- **Shared ownership with `Rc<T>`.** A separate 2-byte reference-counted handle (`rcNew<T>` / `rcTryNew<T>`) copies by retaining and releases automatically at scope exit, replacing fields and array elements safely. The last reference runs `Drop`, releases nested owners, then frees the block.

## Goodies

- **Compile-time tables and typed enums.** `const val` scalars and arrays fold at compile time, global arrays can use `{ i -> ... }` generators, and enums take an underlying integer type, autonumber, and constant-expression entries. `@zeropage`, `@align(n)`, and `@section("name")` control placement.
- **Multi-value returns.** Free functions can return 2–4 scalar values as `(ubyte, ubyte)` and callers destructure them with `val (count, flags) = read2()`. The ABI is a packed stack out-parameter (no heap, no tuple values).
- **Flexible array initializers.** initialisers may be lists, strings, compile-time generators `{ i -> ... }`, or `incbin("file.bin")`. Declare a sprite at a specific address and load its shape from a file? No problem!
- **Rust interop.** `external fun` declares a symbol from a linked Rust archive; a symbol map (`--rust-map`) bridges Wolin's mangled names and the Rust exports.
- **A C64 standard library.** KERNAL calls, VIC-II, SID, CIA, Ultimate 64 turbo registers, REU DMA, hi-res graphics, screen/keyboard, bounded string functions, trait-based I/O, Meatloaf HTTP/DOS clients, and a `pico]OS`-inspired REU-backed preemptive multitasking kernel (`wolin.os`).

## Requirements

| Tool | Why | Where |
|---|---|---|
| **JDK 21** | builds and runs the compiler | `java -version` |
| **Gradle** | the build | `./gradlew` |
| **LLVM-MOS SDK** | `mos-c64-clang`: validates the IR and links the `.prg` | `~/.local/share/rust-mos/sdk-*/` |
| **VICE** (`x64sc`) | only for the integration tests, which run real 6502 code | `x64sc` on `PATH` |
| **Xvfb** (`xvfb-run`) | runs VICE headless, so tests do not open windows | `xvfb-run` on `PATH` |

The SDK is found under `~/.local/share/rust-mos`; `-S <dir>` overrides the
search.

## Build

```bash
./gradlew build
```

The compiler's main class is `pl.qus.wolin.driver.MainKt`. To run it without
installing:

```bash
java -cp "$(./gradlew -q printClasspath)" pl.qus.wolin.driver.MainKt --help
```

## Compile a program

```kotlin
// hello.kt
var border: ubyte^0xd020

fun main() {
    border = 6
    while (true) {}
}
```

```bash
java -cp "$(./gradlew -q printClasspath)" pl.qus.wolin.driver.MainKt \
    -o hello.prg hello.kt
```

`hello.prg` is a loadable C64 program. `var border: ubyte^0xd020` is a
fixed-address variable: it is the VIC-II border register, and the compiler
emits a direct load or store — no address is loaded first.

## Build a program with wolin-build

`tools/wolin-build` is a small Rust helper that resolves imports and invokes
the compiler with the right file list. Build it once:

```bash
cargo build --release --manifest-path tools/wolin-build/Cargo.toml
```

A program directory carries a YAML config:

```yaml
name: main.kt
linker: ../../stdlib/link/c64-pinball.ld   # optional
output: ../pinball.prg                     # optional
```

Run it with the config path:

```bash
tools/wolin-build/target/release/wolin-build examples/pinball/build.yml
```

Every example has a config in `examples/`. The tool scans the config
directory and the stdlib (`WOLIN_STDLIB`, else `<repo>/stdlib`), resolves the
import closure, and runs the compiler with absolute paths. See
`tools/wolin-build/README.md` for the full config reference.

## CLI

```
wolinc [options] <file.kt>...
  -o, --output <file>     output .prg (default: first input's name)
  -d, --debug             keep intermediate .ll files
  -e, --emit-ir           write .ll and stop
  -S, --sdk <dir>         llvm-mos SDK path (overrides discovery)
      --target <name>     c64 (default)
      --keep-ir           keep the .ll next to the .prg
      --rust-archive <f>  link a Rust archive into the program (repeatable)
      --rust-map <file>   symbol map: '<wolin symbol> = <rust symbol>' per line
      --hires                 link with the hi-res memory map
      --all-ram               link with the full $0800..$FFFF RAM map (banking out ROMs via $01)
      --os                    link with the REU multitasking OS map (enables --stack-interp)
      --stack-interp          allocate string interpolation buffers on the soft stack
      --file-section <file>=<section>
                             place functions from <file> in <section> unless annotated
  -T, --linker-script <file>  link with a custom .ld script
```

Every link writes `<output>.map` next to the `.prg`: symbol addresses, sizes,
and the section layout, as produced by the SDK linker.

Several input files compile into one program: each file becomes its own LLVM
module, and the driver module calls them. The files are checked together, so
a name from another package resolves through an import.

## Tests

```bash
./gradlew test
```

The integration tests compile a program, run it under VICE and read the
memory back, so they test the generated code on a real 6502 — not just the
IR's shape.

# Bonus - Wolin OS

This project also contains a whole multitasking, UTF-8 enabled operating system for the C64, written in Wolin. It is a preemptive multitasking kernel with a REU-backed soft stack, a simple scheduler, and a small standard library. The OS is designed to be lightweight and efficient, making it suitable for running multiple tasks on the limited resources of the Commodore 64.

Example Wolin OS application:

```kotlin
// examples/gui_os/app_hello.kt - Welcome & Wolin OS info showcase app
//
// Demonstrates:
//   - Unified Classic Mac window theme & proportional REU WFN1 UTF-8 text
//     (English, Polish, German, Greek, and Russian Cyrillic)
//   - Quick overview of Wolin OS features (48 MHz U64 turbo, Window Switcher,
//     and Task Manager)

package demo.app_hello

import wolin.gui.*
import wolin.os.*

var win = GuiWindow()

private fun redraw() {
    win.draw {
        clear(win.fgBg)
        text(10, 7, u"Welcome to Wolin OS", FontStyle.BOLD)
        line(8, 19, 231, 19, GuiDrawMode.SET)

        text(10, 25, u"Hello! • Cześć! • Grüß dich! • Γεια! • Привет!")
        line(8, 37, 231, 37, GuiDrawMode.SET)

        text(10, 43, u"Preemptive No-KERNAL C64 OS", FontStyle.BOLD)
        text(10, 54, u"320x200 hires GUI, REU apps & UTF-8.")

        text(10, 68, u"Turbo & IEC:", FontStyle.BOLD)
        text(10, 79, u"Uses 48 MHz mode if enabled on U64")
        text(10, 90, u"(auto-drops to 1 MHz for IEC I/O).")

        text(10, 104, u"Window & Task Switcher:", FontStyle.BOLD)
        text(10, 115, u"C=+Space / Ctrl+Space cycles windows,")
        text(10, 126, u"add Shift for reverse, or use Win menu.")
        text(10, 137, u"Open Tasks icon for live task monitor.")
    }
}

fun main() {
    win.openColors(
        col = 4, row = 3, wCols = 30, hRows = 21, title = a"Hello",
        lead = GuiColor.PURPLE, bg = GuiColor.WHITE,
        chromeLead = GuiColor.WHITE, chromeBg = GuiColor.PURPLE
    )
    win.menuBar {
        menu(a"File") {
            item(1, a"Close")
        }
    }
    redraw()

    win.eventLoop {
        if (isMenu(1) || isClose() || (isKeyDown() && keyChar() == GuiKey.ESC)) {
            win.close()
        }
    }
    sysExit()
    while (true) {}
}
```
