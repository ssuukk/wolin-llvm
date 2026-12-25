# Wolin GUI OS Shared Libraries (`.wlib`) Design

Date: 2026-12-25

## Goal

Eliminate per-app static duplication of common GUI and IEC client libraries
(`batch`, `fmt`, `clipboard`, `controls`, `iec_client`) across `--os-gui-proc`
apps by introducing REU-backed, demand-paged, preemption-safe shared libraries
(`.wlib`) mapped into a fixed `$A000–$BFFF` (8 KiB) execution window.

## Constraints & Ground Truth

- **Resident kernel RAM (`$0801–$5CFF`):** `kernel.prg` currently sits at
  `$5CCE` (50 B free before the `$5D00` WMD1 slot) and ZP `$007E` (2 B free).
  Replacing `OS_HIGHEST_BIT[256]` in `stdlib/wolin/os/kernel.kt` with a 16-byte
  nibble lookup reclaims ~220 B of resident kernel RAM, comfortably hosting the
  ~100 B `.wlib` runtime with 0 ZP bytes used.
- **Unswapped page-2 RAM:** `$0260–$027F` (32 B) is unused in no-KERNAL mode
  (`$01 = $35`) and safely outside test dump ranges (`$0200–$022F`) and
  existing OS scratch (`$02A7–$02EC`).
- **Process window (`$6000–$BFFF`):** `gui_server` (Bank 5) and legacy
  non-`.wlib` apps retain the full 24 KiB `$6000–$BFFF` window unchanged.
  Apps opting into `--wlib` use `$6000–$9FFF` (16 KiB; with optional overlays
  at `$9000–$9FFF`), leaving `$A000–$BFFF` (8 KiB) as the read-only `.wlib`
  execution window.
- **REU storage:** Bank 6 (`$060000–$06FFFF`, 64 KiB) is reserved as the
  shared-library bank (8 × 8 KiB slots at `$0000, $2000, ..., $E000`). Existing
  pre-packed `gui_os.reu` apps start at Bank 9, so Banks 6–8 were unused.
  Dynamic kernels that do not call `osLibInit()` leave `osLibBank == 0`,
  keeping all existing Bank-6 unit tests 100% compatible.
- **Reentrancy on LLVM-MOS:** Libraries compiled with `--os-gui-lib` are pure
  and stateless: `zpAvail = 0` and link-time `ASSERT`s enforce
  `SIZEOF(.data) == 0`, `SIZEOF(.bss) == 0`, and `SIZEOF(.noinit) == 0`.
  All locals live on the per-task soft stack (`$C800–$CFFF`) or `__rc`
  registers (swapped per task). Any stateful object (`GuiWindow`, `DrawBatch`,
  `TextBox`, `GuiLineState`, `StatusBar`, etc.) is owned by the caller and
  passed by pointer.
- **No self-eviction:** A `.wlib` cannot import another `.wlib` (enforced by
  `wolinc` rejecting `--os-gui-lib` + `--wlib`), guaranteeing `$A000–$BFFF`
  can never be overwritten while executing inside itself.

## Architecture

### 1. `.wlib` Binary Format (`WL1`, VMA `$A000–$BFFF`)

PRG-style binary with 2-byte load header (`$00 $A0`), followed by:

```text
$A000-$A00F  16-byte WL1 header:
               [0..1]  'W', 'L' magic (0x57, 0x4C)
               [2]     version = 1
               [3]     slot (0..7)
               [4..5]  codeSize (uword LE, bytes from $A000..__wlib_end, <= 8192)
               [6]     pages (ubyte, ceil(codeSize / 256), 1..32)
               [7]     exportCount (ubyte)
               [8..15] 8-byte ASCII name (uppercase, space-padded)
$A010+       exportCount x 3-byte `JMP target` vector table:
               export k is at fixed address $A010 + k * 3
...          .text + .rodata (ending at __wlib_end <= $C000)
```

Alongside `<out>.wlib`, `--os-gui-lib <slot>` emits `<out>.wlib.exports`:

```text
slot=0
wolin.gui.batch.DrawBatch.text$u16$u8$str$u8 = 0xA010
wolin.gui.controls.TextBox.onEvent$view_S8_GuiEvent = 0xA013
...
```

### 2. Compiler & Linker Support (`wolinc`)

- **`--os-gui-lib <slot>` (`0..7`):**
  - Links with `stdlib/link/c64-gui-lib.ld`, `-Oz`, `-nostartfiles`, `zpAvail = 0`.
  - Exports every non-private, non-inline, non-external, non-fixed-address,
    non-generic top-level function and struct/trait method defined in the input
    files (excluding `syscalls.kt` declarations which have fixed addresses).
  - Emits the `.wlib_header` (`WL1` header + `JMP` table) in `DriverModule`
    and anchors all exported symbols in `@llvm.used` so LTO keeps them and
    cannot mark them `norecurse` / static-stack.
  - Writes `<output>.exports` mapping each exported mangled symbol to its
    slot and `$A010 + k*3` vector address.
- **`--wlib <file.exports>` (repeatable, used with `--os-gui-proc`):**
  - Parses one or more `.wlib.exports` files into a symbol → `(slot, addr)` map.
  - When `ModuleEmitter` emits a function or method present in the map, it
    replaces the body with a tiny `noinline` trampoline:
    ```llvm
    %prev = call i8 @"wolin.gui.syscalls.sysGuiLibEnter$u8"(i8 <slot>)
    %res  = call <retTy> inttoptr (i16 <addr> to ptr)(<params...>)
    call void @"wolin.gui.syscalls.sysGuiLibLeave$u8"(i8 %prev)
    ret <retTy> %res
    ```
  - Uncalled trampolines are dead-stripped by LLVM `-flto`.
  - Inline DSL helpers (`win.draw`, `win.eventLoop`, `b.line`, `withBatch`),
    structs, enums, `const val` tables, and `Widget` trait vtables continue to
    work with **zero source changes** to apps or stdlib `.kt` files.
  - Passes `-Wl,--defsym=__wlib_enabled=1` to `c64-gui-proc.ld`, capping the
    app's resident RAM at `$A000` (and shifting any per-process `.ovl0–.ovl7`
    window to `$9000–$9FFF`).

### 3. Kernel Runtime & Preemption Safety

Unswapped page-2 control block (`$0260–$0279`, 26 B):
- `$0260`: `osActiveLib` (`0..7` currently mapped at `$A000`, `0xFF` = none)
- `$0261–$0270`: `osTcbLib[16]` (active `.wlib` slot per task, `0xFF` = none)
- `$0271–$0278`: `osLibPages[8]` (page count per slot `0..7`, `0` = absent)
- `$0279`: `osLibBank` (REU bank holding `.wlib` slots; `0` = disabled)

Two zero-`__rc`-overhead fixed syscalls in `GuiSyscallRuntime.kt`:
- `$0966` `sysGuiLibEnter(slot: ubyte^CPU.A): ubyte^CPU.A`:
  - `php; sei`, saves previous `osTcbLib[curTask]`, sets `osTcbLib[curTask] = slot`.
  - Fast path: if `slot == osActiveLib`, skips DMA (~24 cycles!).
  - Slow path: calls `__wolin_wlib_fetch` (REU FETCH `osLibBank:(slot<<5):00` → `$A000`, `osLibPages[slot]*256` B, sets `osActiveLib = slot`).
  - Returns previous slot in `A`, `plp; rts`.
- `$0969` `sysGuiLibLeave(prev: ubyte^CPU.A)`:
  - `php; sei`, sets `osTcbLib[curTask] = prev`.
  - Lazy leave: if `prev == 0xFF` (returning to app code), leaves `osActiveLib`
    cached in `$A000–$BFFF` so the next call hits with 0 DMA.
  - If `prev != 0xFF` and `prev != osActiveLib`, re-FETCHes `prev`.
  - `plp; rts`.

Context-switch integration in `OsSwitchRuntime.kt`:
- When fetching an incoming process with `osTcbProcPages[y] > 0x40` (overlaps
  `$A000`, e.g. `gui_server`), sets `osActiveLib = 0xFF`.
- For any non-resident incoming task, if `osLibBank != 0`, `osTcbLib[y] != 0xFF`,
  and `osTcbLib[y] != osActiveLib`, calls `__wolin_wlib_fetch` before `RTI`.
- Read-only `.wlib`s are never STASHed; app-to-app switches sharing `GUIKIT`
  incur **0 bytes** of library DMA and swap much smaller app images.

### 4. Initial Shared Libraries & Boot Integration

- **Slot 0 — `GUIKIT` (`guikit.wlib`, REU Bank 6:`$0000`):**
  `batch.kt`, `fmt.kt`, `clipboard.kt`, `widget.kt`, `controls.kt`.
- **Slot 1 — `IECLIB` (`ieclib.wlib`, REU Bank 6:`$2000`):**
  `iec_client.kt` (and room up to 8 KiB for future pure IEC/URL helpers).
- **`boot.kt`:** Clears Bank 6 slot headers, loads `GUIKIT` and `IECLIB` into
  Bank 6:`$0000`/`$2000`.
- **`kernel.kt`:** Reserves Bank 6 via `osAllocProcBank()` right after
  `gui_server` (Bank 5) and calls `osLibInit(libBank)` to probe loaded slots.
- **`build.sh`:** Builds `guikit.wlib` and `ieclib.wlib`, packs them into
  `gui_os.reu` (Bank 6), copies `GUIKIT`/`IECLIB` to `meatloaf/`, `disk.d64`,
  and `meatloaf.d81`, and links GUI apps with `--wlib`.

## Non-goals

- Runtime dynamic loading / unloading (`dlopen`/`dlclose`) of arbitrary `.wlib`
  paths by apps (can be added later on top of the same `osLibPages[0..7]` table).
- Stateful `.wlib`s with per-process `.bss` (pure/stateless libraries cover the
  biggest duplication today; per-process scratch can be added later if needed).
- Cross-`.wlib` calls (library A calling library B).
