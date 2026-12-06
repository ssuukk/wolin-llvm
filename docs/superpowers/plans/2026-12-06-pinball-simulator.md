# C64 Ultimate Pinball Simulator Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a 40×80 scrolling Hires pinball simulator for PAL Commodore 64 / Ultimate 64 Turbo in Wolin (`examples/pinball/`), featuring VIC Bank 1 smooth vertical scrolling, 38-column nudge shake, bottom-border opening with `sprite0` multiplexing for an 8-sprite HUD, `$D01F` + metadata-map collision, 3-state `8×4` flippers with pivot-distance lever-arm physics, SID SFX, and runtime-switchable `16.16` `dword` and IEEE-754 `float` physics engines.

**Architecture:** A custom linker script (`stdlib/link/c64-pinball.ld`) keeps compiled code/LUTs/soft-float in `$0801–$5FFF`, reserves VIC Bank 1 (`$6000–$7FFF`) for Screen RAM (`$6000`), Hires Charset (`$6800`), and Sprite Shapes (`$7000–$7FFF`, `$7FFF = $00` idle byte), and places the 40×80 playfield/collision maps at `$8000–$B1FF` below the `$C000–$CFFF` soft stack (`__stack = $D000`). A 3-stage raster IRQ (`lines 40, 245, 249`) opens the bottom border, multiplexes `sprite0`, reads `$D01F`, scans CIA1 directly, steps the active physics engine in world space, updates the camera/scroll, and drives 3-voice SID SFX.

**Tech Stack:** Wolin `.wtk`, LLVM-MOS (`mos-c64-clang`), GNU Make, Python 3 (optional offline asset/LUT generator), VICE (`x64sc`) PAL/Warp.

**Spec:** `docs/superpowers/specs/2026-12-06-pinball-simulator-design.md`

---

## Global Constraints

- **Target:** PAL (312 lines, 50 Hz) + Ultimate 64 Turbo (`c64.ultimate.turboControl` at `$D031`, `TurboBadline.DISABLED`).
- **Memory boundaries:**
  - `.text`/`.rodata`/`.data`/`.bss` must fit in `$0801–$5FFF` (`LENGTH = 0x57FF`).
  - VIC Bank 1 (`cia2PortA` bits `0–1 = %10`): Screen `$6000–$63FF`, Charset `$6800–$6FFF` (`$D018 = 0x8A`), Sprites `$7000–$7FFF` (blocks `192–255`), `$7FFF = 0x00`.
  - Playfield arrays (`4 × 3200 = 12,800` bytes) fixed at `$8000–$B1FF`; soft stack `__stack = 0xD000`.
- **Wolin language rules:** No implicit integer/float promotions (`toWord()`, `toDword()`, `.toUbyte()`, etc. must be explicit); variables shared with `interrupt fun` must be `volatile`; fixed-address arrays use `T[N]^addr`.
- **Ball speed cap:** `≤ 4.5 px/frame` so `$D01F` cannot tunnel across an 8 px wall tile in one frame.

---

### Task 1: Linker Script, Build Target & Boot Skeleton

**Files:**
- Create: `stdlib/link/c64-pinball.ld`
- Modify: `Makefile`
- Create: `examples/pinball/main.wtk`

**Interfaces:**
- Consumes: `c64.vic.*`, `c64.cia.*`, `c64.ultimate.*`, `commodore.ld`, `unmap-basic.o`.
- Produces: `make examples/pinball.prg` compiling `examples/pinball/*.wtk` with `-T stdlib/link/c64-pinball.ld`.

- [x] **Step 1: Create `stdlib/link/c64-pinball.ld`**
  - Define `ram (rw) : ORIGIN = 0x0801, LENGTH = 0x57FF` (ending at `$6000`).
  - `INCLUDE commodore.ld`, `INPUT(unmap-basic.o)`, `__stack = 0xD000;`, and `OUTPUT_FORMAT` matching `stdlib/link/c64-hires.ld`.
- [x] **Step 2: Wire `examples/pinball.prg` in `Makefile`**
  - Add an explicit rule building `examples/pinball.prg` from `$(wildcard examples/pinball/*.wtk) $(STDLIB) stdlib/c64/sid.wtk stdlib/c64/ultimate.wtk stdlib/link/c64-pinball.ld $(COMPILER_SRC)` using `-T stdlib/link/c64-pinball.ld`.
  - Add `examples/pinball.prg` to `all` (or `PROGRAMS`).
- [x] **Step 3: Create minimal `examples/pinball/main.wtk` boot skeleton**
  - Configure `turboControl = TurboSpeedU64.MHZ_48 | TurboBadline.DISABLED`.
  - Switch `cia2PortA` bits `0–1` to VIC Bank 1 (`%10`), set `screenAddressHigh = 0x8A` (`$6000` screen, `$6800` charset), zero `$7FFF`, clear `$6000–$63E7`, and set `borderColor = Color.BLACK`, `backgroundColor0 = Color.BLACK`.
- [x] **Step 4: Build and inspect `.prg.map`**
  - Run `make examples/pinball.prg`.
  - Verify `.bss` ends below `$6000` and `__stack = 0xD000` in `examples/pinball.prg.map`.

---

### Task 2: Hires Charset, Sprite Graphics & Trigonometry Lookup Tables

**Files:**
- Create: `examples/pinball/assets.wtk` (and optionally `examples/pinball/gen_assets.py` + `.bin` files if generated offline)

**Interfaces:**
- Produces:
  - `customCharset: ubyte[2048]^0x6800` (256 Hires 8×8 chars: `0x20` blank, walls, diagonals, curves, bumpers, slings, targets, rollovers, spinner, plunger frames, 3-state left/right flipper glyph tiles).
  - `ballSprite: ubyte[64]^0x7000` (`12×12` circular ball in top-left of `24×21` sprite canvas; block `192`).
  - `digitSprites: ubyte[640]^0x7040` (10 pre-baked `24×21` arcade digits `'0'..'9'`; blocks `193..202`).
  - `hudBallMultSprite: ubyte[64]^0x72C0` (dynamic `sprite7` buffer; block `203`).
  - `hudStatusSprite: ubyte[64]^0x7300` (dynamic `sprite0` multiplexed buffer; block `204`).
  - `hudGlyphs` (`0..9`, `B`, `X`, `I`, `N`, `T`, `F`, `L`, ` `, etc. compact `7×9` bitmaps for painting `sprite7` and `sprite0`).
  - `COS_INT: dword[64]`, `SIN_INT: dword[64]` (`16.16` fixed-point unit vectors at `5.625°` steps).
  - `COS_FLT: float[64]`, `SIN_FLT: float[64]` (IEEE-754 `float` unit vectors).
  - `SQRT_INT_LUT` / `SQRT_FLT_LUT` (lookup table for `0..255` integer distances used in bumper/flipper arm calculations).

- [x] **Step 1: Define the 256-character Hires charset layout and glyph bitmaps**
  - Reserve `0x20` as empty (`0x00 * 8`).
  - Allocate char ranges for outer rails, 45°/22.5°/67.5° angled walls, top arch curves, pop bumpers (idle + flash), slingshots, drop targets (up/down), rollover stars, spinner frames, 4 plunger compression frames, one-way gate (open/closed), and non-blank tiles for the `3` left and `3` right flipper frames.
- [x] **Step 2: Author the `12×12` ball sprite and `24×21` huge digits `'0'..'9'`**
  - Ensure the `12×12` ball sits at pixel `(0..11, 0..11)` inside `ballSprite` for clean coordinate alignment and `$D01F` consistency.
  - Design crisp `24×21` seven-segment / beveled arcade digits for `0..9`.
- [x] **Step 3: Generate and embed `COS`/`SIN`/`SQRT` tables for both `dword` (`16.16`) and `float`**
  - Mark read-only tables `@align(256)` where beneficial.
- [x] **Step 4: Verify compilation and asset placement**
  - Run `make examples/pinball.prg` and confirm VIC assets sit strictly inside `$6800–$733F` and code/rodata stays below `$6000`.

---

### Task 3: 40×80 Playfield Map & Element Metadata (`$8000–$B1FF`)

**Files:**
- Create: `examples/pinball/table_data.wtk`

**Interfaces:**
- Consumes: `assets.wtk` character IDs.
- Produces:
  - Fixed-address buffers:
    - `playfieldScreen: ubyte[3200]^0x8000`
    - `playfieldColor: ubyte[3200]^0x8C80`
    - `tileKind: ubyte[3200]^0x9900`
    - `tileNormal: ubyte[3200]^0xA580`
  - `TileKind` constants (`EMPTY`, `WALL`, `BUMPER`, `SLING_L`, `SLING_R`, `FLIPPER_L`, `FLIPPER_R`, `PLUNGER`, `GATE`, `TARGET`, `ROLLOVER`, `SPINNER`, `DRAIN`).
  - `initTableData()`: builds the full 40×80 table and metadata in RAM at startup.
  - Helper `setTableCell(row, col, ch, colr, kind, normalIdx)` and region builders (lines, arches, bumpers, targets).

- [x] **Step 1: Define `TileKind` constants and fixed-address 40×80 arrays at `$8000–$B1FF`**
  - Verify total size (`12,800` bytes = `$8000..$B1FF`) leaves `$B200..$CFFF` free for the stack.
- [x] **Step 2: Build the 38-column table layout (`cols 1..38`, with `cols 0` and `39` masked)**
  - `cols 37..38`: plunger lane (`rows 10..77`), spring plunger at `rows 73..77`, one-way gate at `rows 8..10`.
  - `col 36`: divider wall between playfield and plunger lane.
  - `rows 1..14`: top curved arch feeding 3 rollover lanes (`A-B-C`) and upper orbit.
  - `rows 16..30`: 3 pop bumpers in triangle formation with radial inward/outward normal indices (`0..63`).
  - `rows 24..44`: left orbit spinner + 4-target drop-target bank along angled wall.
  - `rows 54..68`: inlanes (`cols 3..8`, `28..33`), outlanes (`cols 1..2`, `34..35`), and 2 diagonal slingshots (`rows 56..64`).
  - `rows 68..75`: left and right `8×4` flipper regions (`cols 9..16` and `19..26`), leaving a ~24 px center drain gap (`rows 76..79` = `TILE_DRAIN`).
- [x] **Step 3: Assign accurate inward `tileNormal` angles (`0..63`) to every solid cell**
  - Ensure opposing walls (left vs. right, upper vs. lower arch) have properly oriented outward-from-wall normals.
- [x] **Step 4: Compile and verify `initTableData()` fits cleanly in `$0801–$5FFF`**
  - Run `make examples/pinball.prg` and inspect `.prg.map`.

---

### Task 4: 38-Column Smooth Scroll, Nudge Shake & Open-Border Raster IRQ

**Files:**
- Create: `examples/pinball/vic_scroll.wtk`

**Interfaces:**
- Consumes: `c64.vic.*`, `table_data.wtk` (`playfieldScreen`, `playfieldColor`), physics/input/HUD/SFX step callbacks.
- Produces:
  - `setupRasterIrq()`
  - `updateCameraAndScroll(ballY_px: uword)`
  - `triggerNudgeShake()` / `stepShake()`
  - 3-stage raster IRQ handlers: `irqTopPlayfield` (line `40`), `irqPreBottomBorder` (line `245`), `irqBottomBorder` (line `249` / `0xF9`).
  - Shared `@zeropage volatile` screen-space ball coordinates and `collidedFlag` latched from `$D01F`.

- [x] **Step 1: Implement camera tracking (`scrollY`) and nudge shake (`shakeX`, `shakeY`)**
  - Slew `scrollY` smoothly (`MAX_SCROLL_STEP = 6 px/frame`) toward `ballY_px - 92`, clamping to `[0, 456]`, with immediate multi-row jump if `ballY_px - scrollY` nears `[36, 148]`.
  - Compute `fineY = 7 - ((scrollY + shakeY) & 7)` and `coarseRow = (scrollY + shakeY) shr 3`.
  - Compute `fineX = (shakeX & 7)` (centered around baseline offset in `CSEL = 0` 38-col mode).
- [x] **Step 2: Implement fast screen + color copy on `coarseRow` change**
  - When `coarseRow != prevCoarseRow`, copy `23 × 40 = 920` bytes from `playfieldScreen` / `playfieldColor` to `$6000` / `$D800`, and clear row `23`/`24` (`920..999`) to space (`0x20`) / black so the bottom border transition is seam-free.
- [x] **Step 3: Implement the 3-stage raster IRQ (`line 40 → line 245 → line 249 → line 40`)**
  - **Line 40:** Ensure `RSEL = 0`, `CSEL = 0`, apply `fineX`/`fineY`, enable only `SpriteMask.SPRITE0`, set `sprite0Ptr = BALL_BLOCK` (192), `sprite0Color = Color.WHITE`, `sprite0X`/`spriteXHigh`/`sprite0Y` for the ball.
  - **Line 245:** Set `RSEL = 1` so line 247 does not close the bottom border.
  - **Line 249 (`0xF9`):** Clear `RSEL = 0` to open the bottom border; latch `$D01F` (`collidedFlag = (spriteBackgroundCollision & SpriteMask.SPRITE0) != 0`); multiplex `sprite0` + enable `sprite0..7` at `Y = 252` for the HUD; run per-frame input scan, physics step, camera/scroll copy, HUD refresh, and SID SFX update; chain or `rti` cleanly (`return@0xea31` or direct `rti` with CIA1 disabled).
- [x] **Step 4: Verify in VICE (`x64sc -pal`)**
  - Confirm clean 38-col display, smooth `YSCROLL` across multiple rows, open bottom border with zero `$7FFF` stripe artifacts, and stable raster timing under Warp/U64 turbo.

---

### Task 5: Multiplexed 8-Sprite Bottom-Border HUD

**Files:**
- Create: `examples/pinball/hud_sprites.wtk`

**Interfaces:**
- Consumes: `assets.wtk` (`digitSprites`, `hudBallMultSprite`, `hudStatusSprite`, `hudGlyphs`), game state (`score`, `ballNum`, `multiplier`, `useFloatEngine`, `tilted`).
- Produces:
  - `initHudSprites()` (sets fixed X coordinates and colors for `sprite0..7` in bottom border).
  - `updateHudSprites()` (dirty-checked updates: `sprite1..6` pointers for 6 score digits; `sprite7` bitmap repaint on ball/multiplier change; `sprite0` bitmap repaint on `INT`/`FLT`/`TLT` change).
  - `applyHudToVic()` / `restoreBallToVic()` helpers called by `irqBottomBorder` (line `249`) and `irqTopPlayfield` (line `40`).

- [x] **Step 1: Configure bottom-border X spacing and colors for `sprite0..7`**
  - Lay out `sprite1..6` across the left/center for the 6-digit score, `sprite7` for `B1 ×2`, and `sprite0` for `INT`/`FLT`/`TLT`.
- [x] **Step 2: Implement dirty-flagged score digit pointer assignment (`sprite1..6`)**
  - Extract 6 decimal digits from `score` (displaying `score / 10` or `000000..999999`) and write block indices `193 + digit` to `hudPtrs[1..6]`.
- [x] **Step 3: Implement `7×9` glyph blitter for `sprite7` (`B1×1`) and `sprite0` (`INT`/`FLT`/`TLT`)**
  - Only redraw `hudBallMultSprite` / `hudStatusSprite` when `ballNum`, `multiplier`, `useFloatEngine`, or `tilted` changes.
- [x] **Step 4: Verify in VICE**
  - Confirm all 8 sprites render crisply at `Y = 252` in the opened bottom border while `sprite0` simultaneously renders the ball inside the playfield without flicker or overlap.

---

### Task 6: Direct CIA1 Keyboard Matrix Polling

**Files:**
- Create: `examples/pinball/input.wtk`

**Interfaces:**
- Consumes: `c64.cia.*` (`cia1PortA`, `cia1PortADirection`, `cia1PortB`, `cia1PortBDirection`).
- Produces:
  - `pollInput()` (called once per frame in IRQ).
  - Boolean hold & rising/falling-edge flags: `leftFlipperHeld`, `rightFlipperHeld`, `plungerHeld`, `plungerJustReleased`, `nudgePressed`, `toggleEnginePressed`, `mutePressed`, `startPressed`.

- [x] **Step 1: Implement C64 CIA1 matrix scan helper `scanRow(colMask: ubyte): ubyte`**
  - Set `cia1PortADirection = 0xff`, `cia1PortBDirection = 0x00`, write `~colMask` to `cia1PortA`, read `~cia1PortB`.
- [x] **Step 2: Map simultaneous keys and edge detectors**
  - Left Flipper: `LShift` (row/col in matrix) OR `Z`.
  - Right Flipper: `RShift` OR `/`.
  - Plunger: `Return` (track `prevPlungerHeld` to detect release).
  - Nudge: `Space` (rising edge + cooldown check).
  - Engine toggle: `F1` (rising edge).
  - Mute: `M` (rising edge).
- [x] **Step 3: Verify in VICE**
  - Confirm simultaneous `LShift + RShift` and `Z + /` trigger independent HUD/flipper indicators without key ghosting or KERNAL repeat lag.

---

### Task 7: 3-State `8×4` Flippers & Lever-Arm Kinematics

**Files:**
- Create: `examples/pinball/flippers.wtk`

**Interfaces:**
- Consumes: `table_data.wtk`, `input.wtk`, `assets.wtk`.
- Produces:
  - Flipper state (`leftState`, `rightState` in `0..2`; `leftSwingingUp`, `rightSwingingUp`).
  - Pivot constants (`LEFT_PIVOT_X/Y`, `RIGHT_PIVOT_X/Y`, `FLIPPER_LEN`).
  - `stepFlippers()`: updates `0→1→2` / `2→1→0` state machines (disabled when `tilted`) and stamps the `8×4` char/color/`tileKind`/`tileNormal` block into `playfieldScreen`/`playfieldColor`/`tileKind`/`tileNormal` (forcing a screen refresh if visible in the viewport).
  - `checkSweptFlipperCatch(...)`: tests whether the ball sits inside the swept wedge of a rising flipper during `0→1` or `1→2` transitions.

- [x] **Step 1: Define the 3 animation frames (`8×4` char/normal stamps) for Left and Right flippers**
  - Blank corner cells map to `0x20` / `TileKind.EMPTY` so surrounding walls/inlanes aren't overwritten unnecessarily.
- [x] **Step 2: Implement `stepFlippers()` animation + map stamping**
  - Advance state by `1` per frame toward target (`2` if held and not tilted, `0` otherwise), recording `swingingUp` whenever state increases.
- [x] **Step 3: Implement pivot-distance lever-arm helper (`computeFlipperArmRatio`)**
  - Return normalized arm `r ∈ [0.15, 1.0]` based on `|ballX - pivotX| / FLIPPER_LEN` and flipper surface normal `(nx, ny)` for the current frame.
- [x] **Step 4: Implement `checkSweptFlipperCatch` and verify visually in VICE**
  - Pressing `LShift`/`Z` and `RShift`/`/` smoothly animates both `8×4` flippers across their 3 frames.

---

### Task 8: Shared Collision Dispatch & Table Element Behavior

**Files:**
- Create: `examples/pinball/physics_common.wtk`

**Interfaces:**
- Consumes: `table_data.wtk`, `flippers.wtk`, `hud_sprites.wtk`, `sid_sfx.wtk`.
- Produces:
  - Shared world constants (`WORLD_W = 320`, `WORLD_H = 640`, `BALL_RADIUS = 6`, `MAX_SPEED = 4.5`).
  - Shared screen-projection state (`ballScreenX: uword`, `ballScreenY: uword`).
  - `probeCollisionCell(cx: uword, cy: uword): uword` (checks center + 3×3 neighborhood in `tileKind` to find the impacted solid cell).
  - Interactive element handlers:
    - `onBumperHit(cellIdx)`, `onSlingHit(cellIdx)`, `onTargetHit(cellIdx)` (drops target & checks bank reset bonus), `onRolloverCheck(cellIdx)`, `onSpinnerCheck(cellIdx, speed)`, `onPlungerGateCheck()`, `onBallDrain()`.
  - `switchEngineMode(toFloat: bool)` converting live `(posX, posY, velX, velY)` seamlessly between `16.16` `dword` and `float`.

- [x] **Step 1: Implement `probeCollisionCell` (3×3 neighborhood search around ball center)**
  - Prioritize closest non-`EMPTY` solid `tileKind` cell to `(ballX, ballY)`.
- [x] **Step 2: Implement interactive playfield elements & scoring**
  - Pop bumper flash timer + score (`100 * multiplier`).
  - Slingshot kick + score (`50 * multiplier`).
  - Drop-target knock-down (`tileKind = EMPTY`, lowered char) + full-bank reset bonus (`1000 * multiplier`).
  - Rollover `A-B-C` lane lights + multiplier increment (`×1..×4`).
  - Plunger one-way gate (`GATE` opens while moving up in plunger lane, locks to `WALL` once ball enters top arch).
  - Plunger hold compression (`0..4` spring frames) and launch impulse on `Return` release.
- [x] **Step 3: Implement `onBallDrain()` and tilt tracking**
  - Nudge increments tilt heat (decays over time); exceeding threshold sets `tilted = true` until ball drains.

---

### Task 9: Integer Physics Engine (`16.16` `dword` Fixed-Point)

**Files:**
- Create: `examples/pinball/physics_int.wtk`

**Interfaces:**
- Consumes: `assets.wtk` (`COS_INT`, `SIN_INT`), `physics_common.wtk`, `flippers.wtk`.
- Produces:
  - `@zeropage var intPosX: dword`, `intPosY: dword`, `intVelX: dword`, `intVelY: dword`.
  - `inline fun mulFP(a: dword, b: dword): dword` (overflow-safe `16.16` multiply using `(a shr 4) * (b shr 4) shr 8` or equivalent).
  - `stepPhysicsInt(collided: bool)`: gravity, drag/rolling friction, velocity clamp (`≤ 4.5 px/frame`), `$D01F` + `probeCollisionCell` normal reflection (`v' = v - (1 + e) * (v·n) * n`), push-out, flipper lever-arm kick, bumper/sling impulse, plunger launch, and nudge impulse.
  - `syncIntToFloat()` / `syncFloatToInt()` state converters.

- [x] **Step 1: Implement overflow-safe `mulFP` and fixed-point constants**
  - Verify `GRAVITY_FP`, `MAX_VEL_FP`, `RESTITUTION_WALL_FP`, `FLIPPER_KICK_FP` in `16.16` `dword`.
- [x] **Step 2: Implement `stepPhysicsInt(collided: bool)`**
  - Apply gravity + slight air/table rolling drag.
  - Clamp speed so `|vx|, |vy|` (and vector magnitude via fast octagonal or `SQRT_INT_LUT`) stays `≤ 4.5 px/frame`.
  - Handle `collided == true` via `probeCollisionCell`, push out along `(COS_INT[norm], SIN_INT[norm])`, and reflect/kick by `tileKind`.
  - Handle swept-flipper catch and non-blocking rollover/spinner/drain sensors.
- [x] **Step 3: Export `ballX_px` / `ballY_px` (`(intPosX shr 16).toUword()`) and verify in VICE**
  - Confirm smooth gravity, plunger shot around top arch, crisp wall/bumper bounces, and zero sticking or tunneling.

---

### Task 10: Float Physics Engine (`IEEE-754 float`)

**Files:**
- Create: `examples/pinball/physics_float.wtk`

**Interfaces:**
- Consumes: `assets.wtk` (`COS_FLT`, `SIN_FLT`), `physics_common.wtk`, `flippers.wtk`.
- Produces:
  - `var fltPosX: float`, `fltPosY: float`, `fltVelX: float`, `fltVelY: float`.
  - `stepPhysicsFloat(collided: bool)` implementing identical table physics rules in native IEEE-754 `float`.
  - `F1` runtime toggle wiring in `physics_common.wtk`.

- [x] **Step 1: Implement `stepPhysicsFloat(collided: bool)`**
  - Mirror gravity, drag, speed clamping (`≤ 4.5f`), vector reflection (`dot = vx * nx + vy * ny`), push-out, flipper lever-arm scaling (`r * FLIPPER_KICK_FLT`), bumper/sling/plunger/nudge impulses.
- [x] **Step 2: Implement lossless mid-game `F1` toggle (`INT ↔ FLT`)**
  - Convert position and velocity cleanly between `16.16 dword` and `float` on the toggle frame and mark `hudStatusDirty = true`.
- [x] **Step 3: Build & benchmark both engines in VICE (and check binary size)**
  - Run `make examples/pinball.prg` and verify soft-float fits well within `$0801–$5FFF`.
  - Test live `F1` toggling mid-flight in VICE while ball is moving.

---

### Task 11: Non-Blocking 3-Voice SID Sound Effects

**Files:**
- Create: `examples/pinball/sid_sfx.wtk`

**Interfaces:**
- Consumes: `c64.sid.*`.
- Produces:
  - `initSid()` (sets master volume, clears voices).
  - `playSfx(sfxId: ubyte)` (`SFX_FLIPPER`, `SFX_BUMPER`, `SFX_SLING`, `SFX_TARGET`, `SFX_ROLLOVER`, `SFX_PLUNGER`, `SFX_SPINNER`, `SFX_TILT`, `SFX_DRAIN`).
  - `stepSidSfx()` (called every frame at 50 Hz to advance pitch sweeps and release gates without blocking).

- [x] **Step 1: Implement per-voice timer/pitch-sweep state**
  - Voice 1: bumpers & slingshots; Voice 2: flipper clack & plunger spring; Voice 3: targets, rollovers, spinner ticks, tilt buzz, drain.
- [x] **Step 2: Wire `M` mute toggle and verify audio in VICE**
  - Confirm crisp sound effects with zero frame drops or stuck notes.

---

### Task 12: Game Loop & Full End-to-End Verification

**Files:**
- Modify: `examples/pinball/main.wtk`

**Interfaces:**
- Integrates all modules (`table_data`, `assets`, `vic_scroll`, `hud_sprites`, `input`, `flippers`, `physics_common`, `physics_int`, `physics_float`, `sid_sfx`).

- [x] **Step 1: Wire full initialization and attract/play/game-over loop in `main.wtk`**
  - Initialize U64 Turbo (`$D031`), SID, table data, HUD sprites, initial ball in plunger lane, and 3-stage raster IRQ.
  - Handle 3-ball game lifecycle (`Ball 1..3`, Game Over prompt/restart on `Return` or `Space`).
- [x] **Step 2: Full build & map audit**
  - Run `make clean && make examples/pinball.prg`.
  - Inspect `examples/pinball.prg.map` to verify `$0801–$5FFF` code/data fit and zero overlap with `$6000–$7FFF` or `$8000–$CFFF`.
- [x] **Step 3: Full VICE PAL + Warp verification checklist**
  - Verify clean open bottom border with 6 huge digits (`sprite1..6`), Ball/Mult (`sprite7`), and `INT`/`FLT`/`TLT` (`sprite0` multiplexed).
  - Verify plunger hold/release launches through the one-way gate into top arch and rollovers.
  - Verify 3-state flippers, pivot lever-arm shot control, pop bumpers, slingshots, drop targets, spinner, nudge `XSCROLL`/`YSCROLL` shake + tilt, and seamless `F1` runtime switch between Integer and Float physics.
