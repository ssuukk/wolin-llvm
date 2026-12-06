# C64 Ultimate Pinball Simulator — Design

**Status:** approved design (ready for implementation planning)  
**Date:** 2026-12-06  
**Scope:** Multi-file Wolin project under `examples/pinball/` (plus `stdlib/link/c64-pinball.ld` and `Makefile` build target), implementing a 40×80 scrolling Hires pinball table for PAL Commodore 64 / Ultimate 64 with dual runtime-switchable physics engines (`16.16` fixed-point `dword` and IEEE-754 `float`).

---

## 1. Intent

Build a responsive, arcade-style vertical pinball simulator in Wolin that leverages:
- **Ultimate 64 Turbo** (`$D031` via `c64.ultimate.turboControl`) as the primary execution target (and VICE Warp for development testing).
- **VIC-II hardware features**: 38-column Hires custom charset, smooth vertical scrolling (`YSCROLL`), horizontal+vertical nudge shake (`XSCROLL`/`YSCROLL`), hardware sprite-background collision (`$D01F`), and bottom-border opening with `sprite0` multiplexing for a large 8-sprite HUD.
- **Two interchangeable physics engines** (16.16 `dword` integer vs. IEEE-754 `float`) sharing identical world coordinates, lookup tables, and raster IRQ driving (`examples/ball_physics.wtk` pattern), switchable at runtime for direct feel and performance comparison.

---

## 2. Target Hardware & Timing Baseline

- **Video standard:** PAL (50 Hz, 312 raster lines).
- **CPU speed:** Enable Ultimate 64 Turbo at startup via `c64.ultimate.setTurbo(...)` (or `turboControl = TurboSpeedU64.MHZ_48 | TurboBadline.DISABLED` / Elite-II compatible setting), while keeping the `16.16` integer engine clean enough to observe at 1 MHz or test in VICE Warp.
- **Interrupt architecture:** Single raster IRQ chain on `$0314` (`cia1InterruptControl = 0x7f` disables CIA1 timer IRQs; `interruptEnable` enables `InterruptSource.RASTER` only).

---

## 3. Memory Map & Linker Layout (`VIC Bank 1`)

Opening the bottom border causes the VIC-II to read the bank's idle byte at offset `$3FFF`.
- In Bank 3 (`$FFFF`), `$3FFF` collides with the 6502 IRQ vector high byte (`$FF`), producing visible stripe artifacts in the opened border.
- Bank 1 (`$4000–$7FFF`) has **no Character ROM shadow** anywhere and keeps `$7FFF` in plain writable RAM (initialized to `0x00` for a clean black open border).

We add a dedicated linker script `stdlib/link/c64-pinball.ld` partitioning RAM into non-overlapping regions:

| Address Range | Size | Purpose |
|---|---|---|
| `$0002–$008F` | ZP | Compiler ZP registers + `@zeropage` hot physics/IRQ variables |
| `$0801–$5FFF` | ~22 KiB | Program code, `.rodata` (LUTs, initializers), `.data`, `.bss`, soft-float (~3.5 KiB) |
| `$6000–$63FF` | 1 KiB | VIC Bank 1 Screen RAM (active 40×25 window; `$D018` screen bits = `8`) |
| `$6800–$6FFF` | 2 KiB | VIC Bank 1 Custom Hires Charset (256 × 8B; `$D018` char bits = `5` → `$D018 = 0x8A`) |
| `$7000–$7FFF` | 4 KiB | VIC Bank 1 Sprite shapes (`64` blocks × 64B, blocks `192–255` in VIC bank; `$7FFF = 0x00` idle byte) |
| `$8000–$CFFF` | 20 KiB | Offscreen 40×80 playfield buffers (`screen[3200]`, `color[3200]`, `tileKind[3200]`, `tileNormal[3200]` = 12.8 KiB) + soft stack growing down from `$D000` |

- CIA2 `cia2PortA` (`$DD00`) bits `0–1` = `%10` selects VIC Bank 1 (`$4000–$7FFF`).
- `spritePtrs` for Bank 1 Screen RAM `$6000` live at `$63F8–$63FF`.

---

## 4. Display, Scrolling, Border Opening & Sprite Multiplexing

### 4.1 38-Column Smooth-Scrolling Playfield

- **Graphics mode:** Hires character mode (`BMM = 0`, `ECM = 0`, `MCM = 0`), per-cell foreground color in Color RAM (`$D800–$DBE7`) and shared `backgroundColor0 = Color.BLACK`.
- **38-column mode (`CSEL = 0`):** Masks columns `0` and `39` behind the side borders (8 px per side), giving `304 px` of visible playfield width (`cols 1..38`) so horizontal `XSCROLL` nudge shaking produces zero wrap/edge artifacts.
- **24-row vertical masking + bottom border opening (`RSEL` split):**
  1. During lines `0..244`, `RSEL = 0` (24-row mode) masks the top 4-pixel `YSCROLL` edge at lines `51..54` cleanly behind the top border.
  2. **Raster IRQ 1 (line 245):**
     - Set `RSEL = 1` before line 247 so the VIC-II does not close the bottom border at line 247.
     - Keep row 24 (`lines 247..250`) blank/black so no scroll seam is visible.
  3. **Raster IRQ 2 (line 249 / `$F9`):**
     - Clear `RSEL = 0` (before line 251) so the VIC-II misses the bottom border close compare, opening the bottom border (`lines 251..311`).
     - **Latch & clear `$D01F` (`spriteBackgroundCollision`)** right after the active playfield finishes.
     - **Multiplex `sprite0` + position HUD sprites `sprite0..sprite7`** at `Y = 252` in the opened bottom border (`sprite0Ptr` switches from the ball sprite block to the Engine/Status glyph block).
     - Run **1 frame of physics, flipper animation, camera scroll, screen/color copy (if coarse row changed), SID SFX update, and CIA1 keyboard matrix scan**.
  4. **Raster IRQ 3 (line 40, top border):**
     - Restore `sprite0` back to the **ball** (`sprite0X`, `spriteXHigh`, `sprite0Y`, `sprite0Ptr = BALL_BLOCK`, `sprite0Color`), and park or leave `sprite1..7` off-screen (`Y > 249` / below active playfield, or disable/re-enable cleanly so `sprite1..7` never appear in the playfield).
     - Keep `RSEL = 0` so lines `51..54` mask the top scroll edge cleanly.

*(Note: during step 4, disabling `sprite1..7` or only enabling them at line 249 and leaving only `SPRITE0` enabled during lines `40..248` guarantees HUD sprites never collide with `$D01F` or appear inside the playfield!)*

### 4.2 Camera Projection & Nudge Shake

- World space is **`40 × 80` characters = `320 × 640` pixels** (visible X `8..311`, visible Y `0..639`).
- Camera maintains `scrollY: uword` (`0 .. 640 - VIEW_HEIGHT`, where `VIEW_HEIGHT = 184 px` for 23 visible rows + 1 blank mask row).
- Each frame:
  - Target `scrollY` centers the ball vertically (`ballY - VIEW_HEIGHT / 2`, clamped to `[0, 456]`).
  - Camera slews smoothly by up to `MAX_SCROLL_STEP = 6 px/frame`, **except** if `ballY - scrollY` would exit the safe margin `[36, VIEW_HEIGHT - 36]`, in which case `scrollY` jumps immediately across multiple rows so ultra-fast shots never leave the viewport.
  - **Nudge (`Space`):** Adds a decaying `(shakeX, shakeY)` offset (`±2 px`) to `XSCROLL` (`$D016` bits `0–2`) and `YSCROLL` (`$D011` bits `0–2`), and applies a small lateral/upward impulse to the ball (with a tilt counter that disables flippers if nudged excessively in a short window).
  - **Coarse/fine split:**
    - `fineY = (7 - ((scrollY + shakeY) & 7))` (standard C64 downward-increasing scroll mapping) → `controlRegister1` bits `0–2`.
    - `coarseRow = (scrollY + shakeY) shr 3`. Whenever `coarseRow` changes from the previous frame, copy `24 × 40 = 960` bytes from `playfieldScreen[coarseRow * 40]` → `$6000` and `playfieldColor[coarseRow * 40]` → `$D800` (with row 24 kept blank if masking the bottom edge).
  - **Ball sprite screen coordinates (derived from world space):**
    - `screenBallX = 24 + ballX_px + shakeX - BALL_SPRITE_OFFSET_X` (adjusted for `CSEL=0` / 38-col screen X origin).
    - `screenBallY = 55 + (ballY_px - scrollY) - BALL_SPRITE_OFFSET_Y`.

### 4.3 Opened Bottom-Border HUD (`sprite0..sprite7`)

All 8 sprites are enabled at raster line 249 (`Y = 252`) in the opened bottom border (`lines 252..272`):
- **`sprite1..sprite6`**: 6 huge `24×21` arcade digits displaying the score (`000000` to `999990`, or `×10` implied). Ten pre-baked digit sprite shapes (`'0'..'9'`) sit in `$7000–$727F`; updating a score digit is a single byte write to `$63F9–$63FE` (`sprite1Ptr..sprite6Ptr`).
- **`sprite7`**: Dedicated **Ball + Multiplier** sprite (`B1 ×2`, dynamically rendered into one 64-byte sprite block only when ball number or multiplier changes).
- **`sprite0` (multiplexed from ball)**: Displays **Physics Engine & Status** (`INT` / `FLT`, plus `TLT` indicator when tilted), swapping pointer/color cleanly at line 249 and restoring the ball sprite at line 40.

---

## 5. Playfield Geometry, Charset & Collision Architecture

### 5.1 38-Column Table Layout (`40 × 80` cells)

- **Columns `0` and `39`**: Masked by 38-column border (`CSEL = 0`).
- **Columns `1..35` (`280 px` wide)**: Main single-layer 2D playfield (no overlapping Z-layers so `$D01F` is always exact):
  - **Top arch & upper orbit** (`rows 1..14`): Curved guide wall leading from the plunger exit around the top loop, feeding 3 **rollover lanes** (`A-B-C`, building bonus multiplier `×1..×4`).
  - **3 Pop Bumpers** (`rows 16..28`): Arranged in a classic triangle; kick the ball radially outward using the hit cell's normal + bonus score & flash.
  - **Drop-target bank & Spinner** (`rows 24..44`): Bank of 3–4 drop targets along the left/upper wall that sink (`EMPTY`) when hit and reset for a bonus when cleared; spinner gate in the left orbit lane awarding spin ticks proportional to ball speed.
  - **2 Slingshots** (`rows 56..66`): Angled triangular kickers above the inlanes that fire strong diagonal impulses across the lower playfield.
  - **Inlanes / Outlanes** (`cols 2..8`, `cols 28..35`, `rows 58..74`): Guide balls cleanly onto the flippers or into side outlane drains.
  - **2 Flippers** (`rows 68..75`): Left flipper (`8×4` chars, pivot on left) and Right flipper (`8×4` chars, pivot on right), separated by a `~20–24 px` center drain gap (`rows 76..79` = `TILE_DRAIN`).
- **Column `36`**: Inner divider wall between main playfield and plunger lane.
- **Columns `37..38` (`16 px` wide)**: Spring plunger lane (`rows 10..77`), topped by a **one-way gate** (`row 8–10`) that opens as the ball exits upward into the top arch and closes (`TILE_WALL`) behind it so the ball cannot re-enter the plunger lane.

### 5.2 Custom 256-Character Hires Budget (`$6800–$6FFF`)

- `0x20`: Empty space (shared across playfield and blank corners of flipper 8×4 blocks).
- `~60–75` chars: Left & Right flippers (`3` animation states × `8×4` bounding box, omitting empty corner cells that map to `0x20`).
- `~160–180` chars: Curved arch segments, diagonal rails, pop bumpers (idle + lit frames), slingshots, drop targets (up/down), rollover stars, spinner frames, plunger spring compression frames (`4` steps), one-way gate (open/closed), and decorative playfield art.

### 5.3 Ball Sprite & `$D01F` + Metadata Map Collision

- **Ball sprite (`sprite0`)**: `12×12` px solid circular ball (`BALL_RADIUS = 6 px`) placed at the top-left of the `24×21` sprite canvas (so `sprite0X/Y` maps directly without wasted transparent margins causing bounding misalignment).
- **40×80 Playfield Metadata Maps (`$8000+`)**:
  - `playfieldScreen: ubyte[3200]`
  - `playfieldColor: ubyte[3200]`
  - `tileKind: ubyte[3200]` (`EMPTY`, `WALL`, `BUMPER`, `SLING_L`, `SLING_R`, `FLIPPER_L`, `FLIPPER_R`, `PLUNGER`, `GATE`, `TARGET`, `ROLLOVER`, `SPINNER`, `DRAIN`)
  - `tileNormal: ubyte[3200]` (`0..63` angle index at `5.625°` increments into shared 64-entry `cos` / `sin` lookup tables)
- **Collision resolution loop (1 physics step per 50 Hz frame, line 249):**
  1. Read `hit = (spriteBackgroundCollision & SpriteMask.SPRITE0) != 0` (cleared on read).
  2. Cap max ball speed at **`≤ 4.5 px/frame`** so the `12×12` ball never tunnels across an `8×8` wall tile in one frame without `$D01F` firing.
  3. **If `hit` is true:**
     - Sample the ball center `(cx, cy)` and 3×3 neighborhood around `(cx >> 3, cy >> 3)` in `tileKind` / `tileNormal` to identify the active solid/interactive tile nearest the ball center.
     - Dispatch by `tileKind`:
       - `WALL` / `GATE` (closed): Reflect velocity across `(nx, ny)` from `tileNormal` with wall restitution (`~0.75`) and push the ball out along `(nx, ny)` so `$D01F` clears next frame.
       - `BUMPER`: Push out + set outgoing velocity along `(nx, ny)` to bumper kick speed, score points, flash bumper color, trigger SID pop.
       - `SLING_L` / `SLING_R`: If hitting the active hypotenuse normal, kick strongly perpendicular to the sling, score, trigger SID zap.
       - `TARGET`: Reflect, mark target knocked down (`tileKind = EMPTY`, update char to lowered graphic), check bank clear bonus.
       - `FLIPPER_L` / `FLIPPER_R`: See §5.4.
  4. **Non-blocking sensor checks (by ball center cell, even if sprite overlaps soft glyph):**
     - `ROLLOVER`: Trigger once on entry (`lastCell != curCell`), light star, award points/multiplier.
     - `SPINNER`: Trigger on crossing, impart spin score ticks scaled by `|velY|`.
     - `DRAIN`: Ball lost → decrement balls remaining, reset ball to plunger lane (or Game Over state).

---

## 6. Flipper Kinematics & Arm-of-Force Model

Each flipper occupies an `8×4` char region in world space (`64×32 px`) with 3 visual/physical states (`0 = down`, `1 = mid`, `2 = up`), animated at 1 state/frame on key press (`0 → 1 → 2`) and release (`2 → 1 → 0`), and pasted directly into `playfieldScreen` / `playfieldColor` / `tileKind` / `tileNormal`.

- Each flipper defines a **fixed world-space pivot `(pivotX, pivotY)`**, length `L`, and per-state angle/normal.
- **On `$D01F` hit inside `FLIPPER_L` or `FLIPPER_R` region:**
  1. Compute lever arm `r = clamp(abs(ballCenterX - pivotX) / L, 0.15, 1.0)`.
  2. **If `swingingUp` (`state` advancing `0→1` or `1→2`):**
     - Apply an upward-and-angled kick velocity proportional to `r` (`kick = BASE_FLIPPER_KICK * r`), using the active flipper surface normal `(nx, ny)` plus slight lateral spin from `velX`.
  3. **If stationary (`down` or `held up`):**
     - Reflect gently along the flipper's current state normal with low restitution (`~0.35`) so the ball rolls naturally toward the tip for aimed shots.
- **Swept-flipper catch:** During any frame where a flipper transitions `0→1` or `1→2`, even before `$D01F` reacts, test if the ball center sits within the swept bounding wedge above that flipper (`pivotX..tipX`, `y` within the upward arc); if so, trigger the flipper impulse immediately so a fast key tap never lets the ball clip through a rising paddle.

---

## 7. Dual Physics Engines (`Integer 16.16` vs. `IEEE-754 Float`)

Both engines live side-by-side and are compiled into the same binary behind a common step signature (or top-level `if (useFloatEngine)` dispatch inside `stepPhysics()`), operating on the same world-space bounds, `64`-step `sin`/`cos`/`sqrt` lookup tables, and table constants:

### 7.1 Integer Engine (`physics_int.wtk`)

- **Representation:** `dword` **16.16 fixed-point** (`FP_SHIFT = 16`, `FP_ONE = 65536`), giving ±32768 px range (ample for `320×640`) and `1/65536 px` subpixel precision without `word` 10.6 overflow.
- **Tables:** `@align(256)` `cosInt[64]: dword`, `sinInt[64]: dword` in 16.16 fixed-point (`mulFP(a, b)` via `(a * b) shr 16` or intermediate shift-safe product avoiding 32-bit overflow: `(a shr 8) * (b shr 8)` for unit normals/velocities, since `|vel| ≤ 5 px/frame` and `|normal| ≤ 1.0`!).
  - *Important precision detail:* `(a shr 4) * (b shr 4)` shifted right by `8` (`(a shr 4) * (b shr 4) shr 8` or `mul16_16` keeping high accuracy) never overflows signed `dword` (`±2^31`) for velocities up to `±128 px/frame` and preserves 12 fractional bits per operand!
- **Reflection:** `dot = mulFP(vx, nx) + mulFP(vy, ny)`; if `dot < 0`, `v' = v - mulFP(onePlusE, mulFP(dot, n))`.

### 7.2 Float Engine (`physics_float.wtk`)

- **Representation:** Native Wolin `float` (IEEE-754 single precision, ~3.5 KiB LLVM-MOS soft-float library).
- **Tables:** `cosFlt[64]: float`, `sinFlt[64]: float`, and `sqrtFlt` LUT (or fast Newton-Raphson step if needed for radial flipper/bumper distances).
- **Reflection:** Identical vector reflection equation in `float`, syncing integer pixel `(ballX_px, ballY_px)` back to the shared camera/sprite state at the end of the step.

### 7.3 Runtime Toggle & Performance Telemetry

- Pressing **`F1`** toggles `useFloatEngine` cleanly between frames (converting `(posX, posY, velX, velY)` between `16.16 dword` and `float` once at the switchover so play continues uninterrupted!).
- `sprite0` in the bottom border updates between `INT` and `FLT`.
- Optionally measure raster line delta (`endRaster - 249`) to inspect CPU frame budget in real time (helpful when testing at 1 MHz vs. U64 48 MHz).

---

## 8. Input & SID Audio

### 8.1 Direct CIA1 Keyboard Matrix Polling (`input.wtk`)

Scanned once per frame at raster line 249 via `cia1PortA` (`$DC00`) / `cia1PortB` (`$DC01`) for zero-lag, simultaneous multi-key detection:
- **Left Flipper:** `Left Shift` OR `Z` (held = up, released = down)
- **Right Flipper:** `Right Shift` OR `/` (held = up, released = down)
- **Plunger:** `Return` (held = compress spring, released = launch proportional to compression)
- **Nudge:** `Space` (edge-triggered with cooldown + tilt counter)
- **Switch Physics Engine (`INT`/`FLT`):** `F1` (edge-triggered)
- **Mute SID SFX:** `M` (edge-triggered)

### 8.2 SID 3-Voice SFX (`sid_sfx.wtk`)

Non-blocking per-frame envelope/pitch sequencer writing `c64.sid.*` (`$D400–$D418`):
- **Voice 1:** Pop bumpers & slingshots (short punchy noise+pulse pitch sweep).
- **Voice 2:** Flipper solenoid clack & plunger spring release.
- **Voice 3:** Targets, rollover chimes, tilt buzz, and drain descend.

---

## 9. Module Structure (`examples/pinball/`)

| File | Responsibility |
|---|---|
| `stdlib/link/c64-pinball.ld` | Memory partitioning (`$0801–$5FFF` code, `$6000–$7FFF` VIC Bank 1, `$8000–$CFFF` tables/stack) |
| `examples/pinball/main.wtk` | Startup (U64 turbo, VIC Bank 1 setup, table init, raster IRQ chain) |
| `examples/pinball/vic_scroll.wtk` | 3-stage raster IRQ (lines `40`, `245`, `249`), `YSCROLL`/`XSCROLL` nudge, 960B screen+color copy, `sprite0` multiplexing |
| `examples/pinball/hud_sprites.wtk` | Pre-baked `24×21` digit sprites (`0..9`) + dynamic Ball/Mult (`sprite7`) & Engine/Tilt (`sprite0`) rendering |
| `examples/pinball/physics_common.wtk` | Shared world constants, `64`-angle `sin`/`cos` LUTs, collision dispatch (`$D01F` + 3×3 cell probe), score/state sync |
| `examples/pinball/physics_int.wtk` | `16.16` `dword` fixed-point integrator, reflection, flipper/bumper/plunger physics |
| `examples/pinball/physics_float.wtk` | IEEE-754 `float` integrator, reflection, flipper/bumper/plunger physics |
| `examples/pinball/flippers.wtk` | 3-state `8×4` flipper animation, screen/tile map stamping, pivot lever-arm & swept-catch checks |
| `examples/pinball/table_data.wtk` | 40×80 table map (`screen`, `color`, `tileKind`, `tileNormal`), custom 256-char Hires charset, ball & digit sprite shapes |
| `examples/pinball/input.wtk` | Direct CIA1 keyboard matrix polling (`$DC00`/`$DC01`) with edge/hold state |
| `examples/pinball/sid_sfx.wtk` | Non-blocking 3-voice SID sound effects |

*(Note: verify `Makefile` / `MainKt` multi-file compilation support for `examples/pinball/*.wtk` with `--link stdlib/link/c64-pinball.ld` when creating the implementation plan.)*

---

## 10. Verification Plan

1. **Compiler & Linker Verification:**
   - Build `examples/pinball.prg` via `wolinc` using `c64-pinball.ld` and inspect `.prg.map` to verify zero overlap across `$0801–$5FFF`, `$6000–$7FFF`, and `$8000–$CFFF`, and check `$7FFF == 0x00`.
2. **VICE Automated / Interactive Checks:**
   - **Raster & Border Split:** Verify in VICE (with Warp/PAL) that the bottom border opens cleanly without `$3FFF` stripes, `sprite1..6` show score, `sprite7` shows ball/multiplier, and `sprite0` cleanly multiplexes between the playfield ball and bottom-border `INT`/`FLT` badge.
   - **Scrolling & Nudge:** Verify smooth pixel-by-pixel `YSCROLL` on slow rolls, multi-row catch-up on full plunger launch, and artifact-free `XSCROLL`/`YSCROLL` shake on `Space` in 38-column mode.
   - **Dual Physics & Collisions:** Launch balls and test wall bounces, pop bumpers, slingshots, drop targets, one-way plunger gate, and flipper pivot-distance arm scaling in both `INT` and `FLT` modes (`F1` live switch), confirming no wall tunneling and clean `$D01F` recovery.
