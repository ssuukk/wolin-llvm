# Wolin Graphical OS (`wolin.gui`) Architecture & Design Spec

**Status:** draft 2026-12-17.
**Predecessors:**
- `docs/superpowers/specs/2026-12-15-reu-multitasking-os-design.md`
- `docs/superpowers/specs/2026-12-15-reu-process-swapping-design.md`

**Scope:** Architecture for a preemptive multitasking, 320×200 hires graphical operating system built on `wolin.os`'s dual-process-type architecture (resident system tasks + REU-swapped `.wproc` processes), targeting **Ultimate 64 (48 MHz turbo + 8–16 MB REU + Meatloaf IEC I/O)** with **C64 KERNAL ROM permanently banked out (`$01 = $35`)** and selective `c64-nokernal` Rust I/O routines. Fully testable in VICE (`x64sc`).

---

## 1. Core Architectural Choices

1. **No KERNAL ROM (`$01 = $35`):**
   - Permanently unmaps BASIC and KERNAL ROMs; hardware IRQ vector at `$FFFE` drives `__osTickIrqHw` directly.
   - Frees Zero Page `$0090–$00FA` (107 B), RAM `$0200–$07FF` (1.5 KiB), and `$E000–$FFFF` (8 KiB directly readable/writable RAM).
   - Disk and Meatloaf IEC I/O use selective Rust routines from `c64-nokernal` linked via `wolinc --rust-archive` / `--rust-map` inside a resident I/O service.
2. **OS-Owned VIC Bank 3 Hires Framebuffer (`$C000–$FFFF`):**
   - Bitmap at `$E000–$FF3F`, screen matrix at `$C000–$C3FF`, hardware sprites at `$C400–$C7FF`, hardware vectors at `$FFFA–$FFFF`.
   - Completely decoupled from the `.wproc` process window (`$6000–$BFFF`), so process swaps never flicker or corrupt the display, and apps get a contiguous 24 KiB window with no hires memory holes.
   - Standard hires mode (`BMM=1, MCM=0`) does not use `$D800` Color RAM; foreground/background colors live solely in `$C000–$C3FF`.
3. **Two-Level Event Architecture (Blocking Per-App Event Loops):**
   - **System level:** Resident Input Driver (50 Hz) + Resident Window Server / Compositor (`procBank = 0`, zero window swap).
   - **App level:** Every GUI `.wproc` runs a blocking `guiWaitEvent(ev, timeout)` loop. Idle apps remain `WAITING` with **0% CPU and 0 REU swaps** until an event targets them.
4. **8×8 Cell-Aligned Windows + Retained REU Backing Stores:**
   - Desktop grid is `40 × 25` cells: row `0` is the **Top Menu Bar** (Mac/GEOS/Amiga style), rows `1..24` (`320 × 192` px) are the window desktop.
   - Snapping window frames to 8×8 cell boundaries eliminates C64 color attribute clash between overlapping windows and makes compositing pure byte-aligned REU DMA (`FETCH` directly from window REU surface → VIC `$E000`/`$C000`).
5. **Hybrid Widget & Rendering Model:**
   - **Resident in Window Server:** Compositor, window chrome, top menu bar & dropdowns, **resident proportional/monospace font & character routines**, and a shared 2D hires draw-command interpreter.
   - **Client-side in `.wproc` (`wolin.gui` library):** Idiomatic Wolin widgets (`trait Widget`, structs, closures) that emit compact draw-command batches via a single `sysGuiDraw` syscall—keeping `.wproc` binaries small (~4–10 KiB) for fast REU swaps and fast Meatloaf loads.

---

## 2. Hardware Performance Model (48 MHz CPU vs. 1 MHz Bus)

| Subsystem | Throughput / Limit | Architectural Consequence |
|---|---|---|
| **U64 6510 CPU + Internal RAM** | 48 MHz (~960k cycles / 50 Hz frame) | Text rendering, clipping, hit-testing, dirty-cell scanning, and widget logic are effectively instant (< 1 ms) |
| **REU DMA (`$DF00–$DF0A`)** | 24-bit address (**max 16 MB**, 256 × 64 KiB banks); synced to 1 MHz bus (**~1 µs/byte**) | Swapping a 10 KiB `.wproc` costs ~10 ms each way; **never** swap a `.wproc` on mouse motion, window dragging, menu browsing, or idle polling |
| **VIC-II Hires + Sprites** | 320×200 (2 colors / 8×8 cell) + 8 hardware sprites | Mouse cursor uses hardware sprites 0+1 (updated at 50 Hz in resident input driver → lag-free even during heavy app work or swaps) |
| **Meatloaf / IEC (`$DD00`)** | Cycle-timed for 1 MHz | Resident I/O service temporarily sets `$D031` to 1 MHz during raw IEC transfers and restores 48 MHz immediately after |

---

## 3. Memory Map (`$01 = $35`, No KERNAL)

### 3.1 C64 64 KiB RAM Layout

```text
$0000-$0001  (  2 B)  6510 I/O port ($01 = $35: RAM at $A000/$E000, I/O at $D000)
$0002-$0021  ( 32 B)  __rc0..__rc31          Swapped per task (REU Bank 1 slot)
$0022-$007F  ( 94 B)  Kernel / GUI ZP        Resident (.zp.data/.zp.bss/.zp.noinit)
$0080-$00F9  (122 B)  Process ZP             Swapped per process (procBank +$0120)
$00FA        (  1 B)  Reserved
$00FB-$00FE  (  4 B)  OsSwitchRuntime ZP     Unswapped switcher scratch
$00FF        (  1 B)  Reserved
$0100-$01FF  (256 B)  6502 HW stack          Active slice swapped per task (Bank 1)
$0200-$02A6  (167 B)  Input / cursor state   Resident driver state
$02A7-$02A8  (  2 B)  OsSwitchRuntime tmp    Unswapped scratch
$02B0-$02FF  ( 80 B)  Syscall scratch        Args, return values, small struct copy
$0300-$04FF  (512 B)  GUI command batch buf  Resident staging for sysGuiDraw / menus
$0500-$06FF  (512 B)  GUI event queues       Per-app 8-byte event ring buffers
$0700-$07FF  (256 B)  I/O / staging scratch  Path/command buffer for Meatloaf I/O
$0801-$08FF  (255 B)  BASIC boot stub + init Sets $01=$35, 48 MHz turbo, jumps to kernel
$0900-$097F  (128 B)  Syscall jump table     42 x 3-byte JMP vectors ($0900-$092D existing + GUI/IO)
$0980-$5FFF  (~22 K)  Resident OS            Kernel, switcher, loader, nokernal IEC,
                                             Input Driver, Window Server, Compositor,
                                             2D Hires Engine, Resident System Font, Menu Bar
$6000-$BFFF  ( 24 K)  Process window         Contiguous .wproc window (96 pages max)
$C000-$C3FF  (  1 K)  VIC Bank 3 Screen RAM  40x25 fg/bg color cells + sprite ptrs $C3F8-$C3FF
$C400-$C7FF  (  1 K)  VIC Bank 3 Sprites     16 x 64-byte sprites (cursor, hourglass, I-beam...)
$C800-$CFFF  (  2 K)  Active task soft stack Active slice swapped per task (Bank 1)
$D000-$DFFF  (  4 K)  Hardware I/O           VIC-II, SID, CIA1, CIA2, REU, U64 turbo
$E000-$FF3F  (8000 B) VIC Bank 3 Bitmap      320x200 hires framebuffer (direct CPU R/W)
$FF40-$FFF9  (186 B)  Free gap               Optional trampoline / extra sprite slots
$FFFA-$FFFF  (  6 B)  Hardware vectors       NMI, RESET, IRQ (__osTickIrqHw)
```

*(Note: `$D018 = $08` and `CIA2 $DD00` bits `1..0 = %00` select VIC Bank 3 with screen matrix at `$C000` and bitmap at `$E000`. VIC-II sees pure RAM across all of Bank 3—no Character ROM mirror exists in Bank 3.)*

### 3.2 REU Bank Layout (8–16 MB = 128–256 × 64 KiB Banks)

```text
Bank 0       ($000000-$00FFFF)  reuScratch + reu_heap BAM + system assets (extra fonts, clipboard)
Bank 1       ($010000-$01FFFF)  16 x 4 KiB task context slots (stacks + __rc* + static frames)
Banks 2..5   ($020000-$05FFFF)  Window Surface Pool: 16 fixed 16 KiB slots (winId 0..15)
                                  slot + $0000..$1F3F  (8000 B) Client bitmap (cell-row layout)
                                  slot + $2000..$23E7  (1000 B) Client color cells (fg/bg)
                                  slot + $2400..$3FFF  (7 KiB)  Per-window menu data / scratch
Banks 6..31  ($060000-$1FFFFF)  .wproc Process Banks (up to 26 concurrent process images)
                                  +$0120..$0199  (122 B) Process ZP mirror ($0080-$00F9)
                                  +$6000..$BFFF  ( 24 K) Process RAM window mirror (active pages only)
Banks 32..N  ($200000+       )  Shared reu_heap (6–14 MB): documents, images, HTTP bodies, RAM disk
```

Address math for window `winId` (`0..15`) needs zero multiplication:
- `bank = 2 + (winId >> 2)`
- `baseOffset = (winId & 3) << 14` (`$0000`, `$4000`, `$8000`, or `$C000`)

---

## 4. Dual-Process System Topology

### 4.1 Resident System Tasks (`procBank = 0`, zero window swap)

| Task | Priority | Responsibility |
|---|---|---|
| **Tick IRQ (`__osTickIrqHw`)** | IRQ | 50 Hz CIA1 tick; updates OS ticks & preemption; optionally nudges Input Driver |
| **Input Driver** | 6 (High) | Scans 1351 mouse (SID `$D419/$D41A` + CIA1 buttons) / joystick fallback + CIA1 `$DC00/$DC01` keyboard matrix at 50 Hz; updates **hardware sprite 0+1 cursor immediately**; posts raw input events to Window Server |
| **Window Server / Compositor** | 5 | Owns all windows, z-order, `cellOwner[1000]`, dirty-cell bitmask `dirty[125]`, top menu bar & dropdowns, live window dragging, 2D draw-batch execution, and REU→VIC compositing; dispatches semantic `GuiEvent`s to app event queues |
| **I/O & Loader Service** | 4 | Wraps `c64-nokernal` IEC + Meatloaf protocol (files, directories, HTTP/JSON, `.wproc` launch from disk/network); drops turbo to 1 MHz only around IEC byte transfers so UI stays responsive |
| **Idle Task** | 0 | Low-power spin when nothing is runnable |

### 4.2 User GUI Applications (`.wproc`, `procBank >= 6`, Priority 1–3)

- Independently compiled with a new `--os-gui-proc` linker profile (`ORIGIN = $6000`, `LENGTH = $6000`, ZP `$0080–$00F9`).
- Communicate exclusively through the fixed syscall table (`$0900`), the resident staging buffer, and REU handles (`udword`) for bulk data (documents, images, clipboard, HTTP responses).
- Block inside `guiWaitEvent()` when idle; may spawn helper threads (`sysSpawnThread`) in the same `procBank` for background computation without UI stalls.

---

## 5. Event System

### 5.1 Event Packet (`GuiEvent`, 8 bytes)

```kotlin
enum GuiEventType {
    NONE        = 0,
    MOUSE_DOWN  = 1,
    MOUSE_UP    = 2,
    MOUSE_MOVE  = 3,   // coalesced in queue; opt-in per window flag
    KEY_DOWN    = 4,
    KEY_UP      = 5,
    MENU_ACTION = 6,   // x.lo = menuId, y = itemId
    FOCUS       = 7,
    BLUR        = 8,
    RESIZE      = 9,   // x.lo = newWCols, y = newHRows
    CLOSE       = 10,  // user clicked window close box
    TIMER       = 11,  // param = timerId
    USER        = 12   // app-internal / cross-process custom event
}

struct GuiEvent {
    var type: ubyte
    var winId: ubyte
    var x: uword       // client-relative pixel X (or menuId)
    var y: ubyte       // client-relative pixel Y (or itemId)
    var mods: ubyte    // bit0=LMB, bit1=RMB, bit2=Shift, bit3=Ctrl, bit4=C=
    var param: uword   // ASCII/PETSCII code, timer ID, or user data
}
```

### 5.2 Queueing & Coalescing
- Each active GUI task owns an 8-slot ring buffer (`64 B`, 8 active GUI apps = `512 B` in `$0500–$06FF`).
- **Coalescing:** If an unread `MOUSE_MOVE` is already at the tail of a queue, the new `MOUSE_MOVE` overwrites it in place. Mouse tracking is opt-in per window flag so apps that only care about clicks never wake on mouse motion.
- **Blocking wait with timeout:** `sysGuiWaitEvent(var ev: GuiEvent^, timeoutTicks: uword): bool` uses `osBlockOnQueue`; `timeout = 0` waits indefinitely, non-zero enables animations/clocks without busy spinning.

---

## 6. Compositor, Chrome & Top Menu Bar

### 6.1 Desktop Grid & Hit-Testing
- Row `0` (`y = 0..7`): **Top Menu Bar** — OS/System menu on the left (app launcher, About, Task Monitor), active app’s registered menus next, system clock / free REU indicator on the right.
- Rows `1..24` (`y = 8..199`): Overlapping windows snapped to 8×8 cells (`col: 0..39`, `row: 1..24`, `wCols`, `hRows`).
- **Window Chrome** (drawn by the resident Window Server):
  - Top cell row of each window (`row`) is the **title bar** (inverted/accent color when focused, muted when unfocused) with close gadget `[×]` on the left and title text rendered in the resident font.
  - Client area is `(col, row + 1)` with size `(wCols, hRows - 1)` (optionally 1px outer frame on left/right/bottom drawn inside the outer edge pixels of the border cells).
- **`cellOwner: ubyte[1000]`** (resident `.bss`):
  - Rebuilt only when windows open, close, move, or change z-order (1,000 bytes takes ~0.15 ms at 48 MHz).
  - Gives **O(1) mouse hit-testing** (`owner = cellOwner[(y >> 3) * 40 + (x >> 3)]`) and **O(1) compositor lookup**.

### 6.2 Zero-Copy Horizontal Span Compositing
Because C64 hires stores 8 vertical bytes per cell sequentially across each row, a contiguous horizontal span of `k` visible cells of a window is **contiguous in both the window's REU backing store and VIC `$E000`**:

1. Scan dirty bitmask `dirty[125]` row by row (`r = 0..24`).
2. Group adjacent dirty cells on row `r` that share the same `cellOwner`.
3. For each run `(r, cStart, count)`:
   - **Desktop (`0xFE`):** fill `$E000` cells with desktop dither pattern & `$C000` with desktop color directly via 48 MHz CPU.
   - **Menu bar / open dropdown (`0xFD`):** render directly via resident menu engine.
   - **Window title bar:** render directly via resident chrome + font renderer.
   - **Window client area:** issue **two direct REU `FETCH` transfers**:
     - Bitmap: `count * 8` bytes from `winReuBitmap + localRow * (wCols * 8) + localCol * 8` → `$E000 + r * 320 + cStart * 8`.
     - Colors: `count` bytes from `winReuColor + localRow * wCols + localCol` → `$C000 + r * 40 + cStart`.
4. Clear dirty bits.

A full 30×18 window redraws in **~4.8 ms** (~1/4 of a 50 Hz frame); typical button/text updates touch 4–20 cells (**< 0.3 ms**).

---

## 7. Resident Font, Character Routines & 2D Draw Batch Engine

### 7.1 Resident System Font (`864 bytes`)
Always resident in kernel `.rodata`:
- **96 printable ASCII glyphs** (`0x20..0x7F`), 8 bytes each (`768 B`, MSB-aligned, 1–8 px wide, 7 px height + 1 px spacing).
- **96-byte advance-width table** (`96 B`, e.g. `i`/`l` = 2–3 px, standard = 5–6 px, `m`/`w` = 7 px → ~55–65 chars across 320 px).
- **On-the-fly styles (0 extra ROM bytes):**
  - `STYLE_NORMAL` (proportional)
  - `STYLE_MONO` (fixed 6 px or 8 px advance using the same bitmap table—great for terminals/hex viewers)
  - `STYLE_BOLD` (`row | (row ushr 1)`)
  - `STYLE_INVERT` (XOR `0xFF` for active menus, buttons, selections)
- **Additional REU Fonts (extensible):** Any extra 864 B font in REU Bank 0 can be DMA-fetched into a resident 1 KiB alternate-font slot in < 1 ms.

### 7.2 Pixel-Aligned Character Blitter
- Each glyph spans at most two adjacent 8-pixel cells (`cellX = x >> 3`, `shift = x & 7`).
- Clips cleanly against the window’s client pixel bounds `(0..wCols*8-1, 0..clientHRows*8-1)`.
- Companion helper `guiMeasureText(str, len, style): uword` computes pixel width for button centering, text cursor placement, and menu layout.

### 7.3 Draw Command Batch Protocol
Instead of one syscall per pixel/character, an app packs multiple operations into a compact byte buffer (up to 512 B) and commits them in **one `sysGuiDraw(winId, bufAddr, len)` syscall**:

| Opcode | Payload | Effect |
|---|---|---|
| `OP_CLEAR` | `fgBg: u8` | Clear entire client bitmap to 0 and fill color cells with `fgBg` |
| `OP_SET_CELL_COLOR` | `col, row, w, h, fgBg` | Set cell attributes in client backing store |
| `OP_FILL_RECT` | `x: u16, y: u8, w: u16, h: u8, mode` | Fill pixel rect (`SET`, `CLEAR`, `INVERT`, `DITHER`) |
| `OP_DRAW_BOX` | `x: u16, y: u8, w: u16, h: u8, style` | 1 px outline, rounded/bevel button frame, or sunken field |
| `OP_DRAW_LINE` | `x0: u16, y0: u8, x1: u16, y1: u8, mode` | Fast `hline`/`vline` + Bresenham line |
| `OP_DRAW_TEXT` | `x: u16, y: u8, style, len, chars...` | Render string with resident proportional/mono font |
| `OP_BLIT_BYTES` | `col, row, w, h, bytes...` | Raw cell-aligned bitmap upload (icons, paint, charts) |

The Window Server executes the batch into a small resident cell-row working buffer synced to the window’s REU backing store, marks only touched screen cells dirty, and schedules compositing.

---

## 8. Client-Side Wolin Widget Library (`wolin.gui`)

Linked into `.wproc` GUI apps (~1.5–2.5 KiB):
- **`DrawBatch`** builder struct (fluent helpers: `clear()`, `box()`, `fillRect()`, `text()`, `flush(winId)`).
- **`trait Widget`** (`bounds()`, `draw(var batch: DrawBatch^)`, `onEvent(ev: GuiEvent^): bool`).
- Core widgets: `Label`, `Button` (with `onClick` closure), `CheckBox`, `TextBox` (single-line input), `ListView`, `Canvas`.
- **`MenuBuilder`**: registers the app’s top-bar menu titles & item IDs with the Window Server once at startup; Window Server handles dropdown drawing, mouse tracking, and hover highlighting locally, sending a single `MENU_ACTION` event upon selection.

---

## 9. Meatloaf & `c64-nokernal` I/O Integration

- Selectively import only needed IEC routines from `c64-nokernal` (Rust `no_std` archive linked via `--rust-archive` + `--rust-map`): `listen`, `talk`, `unlisten`, `untalk`, `second`, `tksa`, `ciout`, `acptr` (plus JiffyDOS fast-protocol support if available).
- Every low-level IEC transfer runs inside a tiny turbo guard:
  ```kotlin
  val prevTurbo = turboControl
  turboControl = TurboSpeedU64.MHZ_1 | TurboBadline.ENABLED
  defer { turboControl = prevTurbo }
  // IEC transfer
  ```
- Resident **I/O Service** serializes IEC access across all processes (replacing `osKernalLock`) and exposes:
  - Process loader `osLoadProcessFromIec` / `sysExecFile(path)` (replaces KERNAL `LOAD` in `loader.kt`)
  - Streamed file read/write & directory listing (device 8 / Meatloaf)
  - Meatloaf HTTP/JSON client helpers that can stream large payloads directly into an REU allocation (`udword` handle).

---

## 10. Phased Implementation Roadmap

### Phase 0 — No-KERNAL Foundation & VIC Bank 3 Boot
- Add `--os-gui-kernel` (`c64-gui-kernel.ld`) and `--os-gui-proc` (`c64-gui-proc.ld`) linker scripts matching §3.1 (`$01 = $35`, `$0022–$007F` / `$0080–$00F9` ZP split, `$6000–$BFFF` process window, VIC Bank 3 reserved).
- Update `OsSwitchRuntime` process ZP swap size (`122 B` via `__os_proc_zp_size`) and `loader.kt` window base (`$6000`) + process bank start (Bank 6).
- Boot straight into VIC Bank 3 hires mode under `__osTickIrqHw` (`$FFFE`) and verify in VICE.

### Phase 1 — Input Driver, Hardware Cursor & Event Queues
- Direct CIA1 keyboard matrix scanner (modifiers + key repeat + ASCII/PETSCII table) and 1351 proportional mouse + joystick fallback driver at 50 Hz.
- Hardware sprite 0+1 mouse cursor in `$C400–$C7FF` (2-color arrow + hourglass).
- Kernel `GuiEvent` ring buffers (`$0500–$06FF`) with `MOUSE_MOVE` coalescing and blocking `sysGuiWaitEvent(ev, timeout)`.

### Phase 2 — Resident Font, 2D Engine & Compositor
- Resident 864-byte proportional/monospace font + pixel-clipped character renderer + `guiMeasureText`.
- Direct-RAM 2D primitives (`FILL_RECT`, `BOX`, `LINE`, `DRAW_TEXT`, `SET_CELL_COLOR`) + draw-batch interpreter.
- Window table (up to 16 windows), 16 KiB REU backing-store allocator (Banks 2..5), `cellOwner[1000]`, `dirty[125]`, and zero-copy REU span compositor.

### Phase 3 — Window Manager Chrome & Top Menu Bar
- Active/inactive title bars, close gadget `[×]`, click-to-focus, and live 8×8 cell-snapped window dragging.
- Top menu bar (row 0) with system menu, per-app registered menus, dropdown tracking, and `MENU_ACTION` delivery.

### Phase 4 — `c64-nokernal` Meatloaf I/O & Process Launcher
- Integrate selected `c64-nokernal` Rust IEC routines (with 1 MHz turbo guard for U64) into the resident I/O service.
- Replace KERNAL `LOAD` with no-KERNAL IEC `.wproc` loading (`sysExecFile`); verify loading apps from disk image in VICE and from Meatloaf on Ultimate 64.

### Phase 5 — `wolin.gui` Client Toolkit & First Desktop Apps
- Client widget library (`DrawBatch`, `Widget`, `Label`, `Button`, `TextBox`, `ListView`, `Canvas`, `MenuBuilder`).
- Build a multi-app demo desktop: resident Desktop/System Menu + 3 `.wproc` apps loaded from disk/Meatloaf (e.g., **Clock**, **Calculator / Notepad**, and **Meatloaf File/HTTP Browser**) running concurrently.
