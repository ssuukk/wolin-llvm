package demo.pinball

import c64.vic.Color
import c64.reu.*

const val WORLD_W: uword = 320
const val WORLD_H: uword = 640
const val BALL_RADIUS: uword = 6

const val START_BALL_X: uword = 296
const val START_BALL_Y: uword = 576

@zeropage var ballX_px: uword = START_BALL_X
@zeropage var ballY_px: uword = START_BALL_Y

// Interactive table state
var bumperFlash: ubyte[3]
var targetsDownCount: ubyte = 0
var targetHitCooldown: ubyte = 0
var rolloverMask: ubyte = 0
var inRolloverCol: ubyte = 0
var spinnerSpinTimer: ubyte = 0
var spinnerAnimFrame: ubyte = 0
var gateLocked: bool = false

var plungerPower: ubyte = 0
var plungerHoldTick: ubyte = 0
var pendingLaunchPow: ubyte = 0

var tiltHeat: ubyte = 0
var tiltDecayTick: ubyte = 0
var nudgeCooldown: ubyte = 0
var pendingNudgeDir: byte = 0 // 0=none, -1/1 alternating impulse

var drainPending: bool = false
var drainTimer: ubyte = 0

// 10.6 fixed point: 64 subpixel units per pixel.
// const val FP_SCALE: float = 64.0 // float engine commented out

fun nextRng(): ubyte {
    return (plungerHoldTick + rasterLatchSeed())
}

volatile var probeDelta: word = 1
var rngMix: ubyte = 0x5a

fun rasterLatchSeed(): ubyte {
    rngMix = rngMix + 17
    return rngMix
}

volatile var syncR0: ubyte = 0
volatile var syncC0: ubyte = 0
volatile var syncW: ubyte = 0
volatile var syncH: ubyte = 0

/* Float engine commented out
fun uwordToFloatFP(v: uword): float {
    return v.toFloat() / FP_SCALE
}

fun wordToFloatFP(v: word): float {
    if (v < 0) {
        return .0 - uwordToFloatFP((-v).toUword())
    }
    return uwordToFloatFP(v.toUword())
}

fun floatToUwordFP(f: float): uword {
    return (f * FP_SCALE).toUword()
}

fun floatToWordFP(f: float): word {
    if (f < .0) {
        return -(((.0 - f) * FP_SCALE).toUword().toWord())
    }
    return ((f * FP_SCALE).toUword()).toWord()
}
*/

fun initTableRuntime() {
    bumperFlash[0] = 0
    bumperFlash[1] = 0
    bumperFlash[2] = 0
    targetsDownCount = 0
    targetHitCooldown = 0
    rolloverMask = 0
    inRolloverCol = 0
    spinnerSpinTimer = 0
    spinnerAnimFrame = 0
    gateLocked = false
    setGateLocked(false)
    syncGateToScreen()
    plungerPower = 0
    plungerHoldTick = 0
    pendingLaunchPow = 0
    drawPlungerGraphic(0)
    syncPlungerToScreen()
    tiltHeat = 0
    tiltDecayTick = 0
    nudgeCooldown = 0
    pendingNudgeDir = 0
    drainPending = false
    drainTimer = 0
    tilted = false
}

fun doSyncRegion() {
    val h: ubyte = syncH
    val w: ubyte = syncW
    val r0: ubyte = syncR0
    val c0: ubyte = syncC0
    var r: ubyte = 0
    while (r < h) {
        val row: ubyte = r0 + r
        if (reuAvailable) {
            val rowOff: uword = cellIndex(row, c0)
            val reuOff: udword = rowOff.toUdword()
            swapOut(0xe000 + rowOff, REU_SCR_BASE + reuOff, w.toUword())
            swapOut(0xec80 + rowOff, REU_META_BASE + reuOff, w.toUword())
        }
        if (prevCoarseRow != 255 && row >= prevCoarseRow) {
            val relRow: ubyte = row - prevCoarseRow
            if (relRow < 23) {
                var srcIdx: uword = cellIndex(row, c0)
                var dstIdx: uword = relRow.toUword() * TABLE_COLS + c0.toUword()
                var c: ubyte = 0
                while (c < w) {
                    screenRam[dstIdx] = playfieldScreen[srcIdx]
                    colorRam[dstIdx] = playfieldMeta[srcIdx]
                    srcIdx = srcIdx + 1
                    dstIdx = dstIdx + 1
                    c = c + 1
                }
            }
        }
        r = r + 1
    }
}

fun syncRegionToScreen(r0: ubyte, c0: ubyte, w: ubyte, h: ubyte) {
    syncR0 = r0
    syncC0 = c0
    syncW = w
    syncH = h
    doSyncRegion()
}

fun syncBumperToScreen(row: ubyte, col: ubyte) {
    syncRegionToScreen(row, col, 2, 2)
}

fun syncPlungerToScreen() {
    syncRegionToScreen(PLUNGER_HEAD_ROW, PLUNGER_COL_L, 2, 5)
}

fun syncGateToScreen() {
    syncRegionToScreen(GATE_ROW_START, GATE_COL, 1, 7)
}

fun resetDropTargets() {
    targetsDownCount = 0
    var r: ubyte = TARGET_ROW_0
    while (r <= TARGET_ROW_3) {
        setTableCell(r, TARGET_COL, CH_TARGET_UP, Color.LIGHT_RED, TILE_TARGET, NORM_LEFT)
        r = r + 3
    }
    syncRegionToScreen(TARGET_ROW_0, TARGET_COL, 1, 10)
}

fun resetRollovers() {
    rolloverMask = 0
    var ri: ubyte = 0
    while (ri < 3) {
        setTableCell(ROLLOVER_ROW, ROLLOVER_COLS[ri], CH_ROLLOVER_A_OFF + ri, Color.LIGHT_GREEN, TILE_ROLLOVER, NORM_UP)
        ri = ri + 1
    }
    syncRegionToScreen(ROLLOVER_ROW, ROLLOVER_A_COL, 9, 1)
}

// RAM view of active VIC Bank 2 Hires Charset ($B800-$BFFF) for exact pixel-level collision checks
var charsetRam: ubyte[uword, 2048]^0xb800

@section(".rodata") const val MASK_LEFT_8: ubyte[8] = [0xff, 0x7f, 0x3f, 0x1f, 0x0f, 0x07, 0x03, 0x01]
@section(".rodata") const val MASK_RIGHT_8: ubyte[8] = [0x80, 0xc0, 0xe0, 0xf0, 0xf8, 0xfc, 0xfe, 0xff]

var probeHitCx: word = 0
var probeHitCy: word = 0

// Exact pixel-vs-charset collision probe over the 12x12 ball sprite box [bx-6..bx+5, by-6..by+5].
// Matches rendered sprite pixels (ballScreenX = 18 + ballX_px + fineX) symmetrically on both sides.
fun probeCollisionCell(cx: uword, cy: uword): uword {
    val x0: word = cx.toWord() - 6
    val x1: word = cx.toWord() + 5
    val y0: word = cy.toWord() - 6
    val y1: word = cy.toWord() + 5

    var rStart: word = y0 shr 3
    if (rStart < 0) rStart = 0
    var rEnd: word = y1 shr 3
    if (rEnd >= TABLE_ROWS.toWord()) rEnd = TABLE_ROWS.toWord() - 1

    var cStart: word = x0 shr 3
    if (cStart < 0) cStart = 0
    var cEnd: word = x1 shr 3
    if (cEnd >= TABLE_COLS.toWord()) cEnd = TABLE_COLS.toWord() - 1

    var bestSolidIdx: uword = 0xffff
    var bestSolidDist: word = 32767

    var rr: word = rStart
    var rowOff: uword = rr.toUword() * TABLE_COLS
    while (rr <= rEnd) {
        val cellY0: word = rr shl 3
        var ly0: word = y0 - cellY0
        if (ly0 < 0) ly0 = 0
        var ly1: word = y1 - cellY0
        if (ly1 > 7) ly1 = 7

        var cc: word = cStart
        while (cc <= cEnd) {
            val idx: uword = rowOff + cc.toUword()
            val k: ubyte = getCellKind(idx)
            if (k != TILE_EMPTY && k != TILE_ROLLOVER && k != TILE_SPINNER && k != TILE_DRAIN && k != TILE_GATE) {
                val cellX0: word = cc shl 3
                var lx0: word = x0 - cellX0
                if (lx0 < 0) lx0 = 0
                var lx1: word = x1 - cellX0
                if (lx1 > 7) lx1 = 7

                val xMask: ubyte = MASK_LEFT_8[lx0.toUbyte()] & MASK_RIGHT_8[lx1.toUbyte()]
                val chBase: uword = playfieldScreen[idx].toUword() shl 3
                var pixelHit: bool = false
                var ly: uword = ly0.toUword()
                val lyEndU: uword = ly1.toUword()
                while (ly <= lyEndU) {
                    if ((charsetRam[chBase + ly] & xMask) != 0) {
                        pixelHit = true
                        break
                    }
                    ly = ly + 1
                }

                if (pixelHit) {
                    var dx: word = cx.toWord() - (cellX0 + 4)
                    if (dx < 0) dx = -dx
                    var dy: word = cy.toWord() - (cellY0 + 4)
                    if (dy < 0) dy = -dy
                    val d: word = dx + dy
                    if (d < bestSolidDist) {
                        bestSolidDist = d
                        bestSolidIdx = idx
                        probeHitCx = cellX0 + 4
                        probeHitCy = cellY0 + 4
                    }
                }
            }
            cc = cc + 1
        }
        rowOff = rowOff + TABLE_COLS
        rr = rr + 1
    }
    return bestSolidIdx
}

fun addScore(pts: udword) {
    if (tilted) return
    score = score + pts * multiplier.toUdword()
}

@section(".rodata") const val BUMPER_ROWS: ubyte[3] = [BUMPER0_ROW, BUMPER1_ROW, BUMPER2_ROW]
@section(".rodata") const val BUMPER_COLS: ubyte[3] = [BUMPER0_COL, BUMPER1_COL, BUMPER2_COL]

fun drawAndSyncBumper(bIdx: ubyte, lit: bool) {
    val br: ubyte = BUMPER_ROWS[bIdx]
    val bc: ubyte = BUMPER_COLS[bIdx]
    drawBumper2x2(br, bc, lit)
    syncRegionToScreen(br, bc, 2, 2)
}

fun onBumperHit(cellIdx: uword) {
    var bIdx: ubyte = 2
    if (ballX_px < 112) bIdx = 0
    else if (ballX_px > 160) bIdx = 1
    bumperFlash[bIdx] = 6
    drawAndSyncBumper(bIdx, true)
    addScore(100)
    playSfx(SFX_BUMPER)
}

fun onSlingHit() {
    addScore(50)
    playSfx(SFX_SLING)
}

fun onTargetHit(cellIdx: uword) {
    if (targetHitCooldown > 0) return
    val br: ubyte = (ballY_px shr 3).toUbyte()
    var row: ubyte = TARGET_ROW_0
    var bestD: ubyte = 255
    var r: ubyte = TARGET_ROW_0
    while (r <= TARGET_ROW_3) {
        val d: ubyte = if (br >= r) (br - r) else (r - br)
        if (d < bestD) {
            bestD = d
            row = r
        }
        r = r + 3
    }
    val idx: uword = cellIndex(row, TARGET_COL)
    if (playfieldScreen[idx] == CH_TARGET_UP) {
        setTableCell(row, TARGET_COL, CH_TARGET_DOWN, Color.DARK_GRAY, TILE_EMPTY, NORM_UP)
        syncRegionToScreen(row, TARGET_COL, 1, 1)
        targetsDownCount = targetsDownCount + 1
        targetHitCooldown = 5
        addScore(250)
        playSfx(SFX_TARGET)
        if (targetsDownCount >= 4) {
            addScore(1000)
            resetDropTargets()
        }
    }
}

// Rollover column loop removes 3x duplicate code
@section(".rodata") const val ROLLOVER_COLS: ubyte[3] = [ROLLOVER_A_COL, ROLLOVER_B_COL, ROLLOVER_C_COL]
@section(".rodata") const val ROLLOVER_MASKS: ubyte[3] = [0x01, 0x02, 0x04]

fun stepSensorsAndTimers() {
    // 1. Pop bumper flash decay
    var bi: ubyte = 0
    while (bi < 3) {
        if (bumperFlash[bi] > 0) {
            bumperFlash[bi] = bumperFlash[bi] - 1
            if (bumperFlash[bi] == 0) {
                drawAndSyncBumper(bi, false)
            }
        }
        bi = bi + 1
    }
    if (targetHitCooldown > 0) targetHitCooldown = targetHitCooldown - 1

    // 2. One-way gate check
    if (!gateLocked && ballX_px < 268 && ballY_px < 120) {
        gateLocked = true
        setGateLocked(true)
        syncGateToScreen()
    }

    // 3. A-B-C rollovers (table-driven loop)
    val bRow: ubyte = (ballY_px shr 3).toUbyte()
    val bCol: ubyte = (ballX_px shr 3).toUbyte()
    if (bRow >= ROLLOVER_ROW - 1 && bRow <= ROLLOVER_ROW + 1) {
        var ri: ubyte = 0
        while (ri < 3) {
            if (bCol == ROLLOVER_COLS[ri]) {
                val rId: ubyte = ri + 1
                if (inRolloverCol != rId) {
                    inRolloverCol = rId
                    val mask: ubyte = ROLLOVER_MASKS[ri]
                    if ((rolloverMask & mask) == 0) {
                        rolloverMask = rolloverMask | mask
                        setTableCell(ROLLOVER_ROW, bCol, CH_ROLLOVER_A_ON + ri, Color.WHITE, TILE_ROLLOVER, NORM_UP)
                        syncRegionToScreen(ROLLOVER_ROW, bCol, 1, 1)
                        addScore(100)
                        playSfx(SFX_ROLLOVER)
                    }
                }
            }
            ri = ri + 1
        }
        if (rolloverMask == 0x07) {
            addScore(500)
            if (multiplier < 4) multiplier = multiplier + 1
            resetRollovers()
        }
    } else {
        inRolloverCol = 0
    }

    // 4. Left orbit spinner
    if (bRow == SPINNER_ROW && bCol >= SPINNER_COL_START && bCol <= SPINNER_COL_END) {
        if (spinnerSpinTimer < 12) spinnerSpinTimer = 14
    }
    if (spinnerSpinTimer > 0) {
        spinnerSpinTimer = spinnerSpinTimer - 1
        spinnerAnimFrame = (spinnerAnimFrame + 1) & 3
        val chS: ubyte = CH_SPINNER_0 + spinnerAnimFrame
        var sc: ubyte = SPINNER_COL_START
        while (sc <= SPINNER_COL_END) {
            setTableCell(SPINNER_ROW, sc, chS, Color.WHITE, TILE_SPINNER, NORM_DOWN)
            sc = sc + 1
        }
        syncRegionToScreen(SPINNER_ROW, SPINNER_COL_START, 3, 1)
        addScore(20)
        if ((spinnerSpinTimer & 3) == 0) playSfx(SFX_SPINNER)
    }

    // 5. Plunger charge & release (only active when ball rests in shooter lane bottom)
    val inShooterBottom: bool = (ballX_px >= 286 && ballY_px >= 555)
    if (plungerHeld && inShooterBottom) {
        plungerHoldTick = plungerHoldTick + 1
        if ((plungerHoldTick & 1) == 0 && plungerPower < 15) {
            plungerPower = plungerPower + 1
            drawPlungerGraphic(plungerPower shr 2)
            syncPlungerToScreen()
        }
    } else if (plungerJustReleased) {
        if (inShooterBottom && plungerPower > 0) {
            pendingLaunchPow = plungerPower
            playSfx(SFX_PLUNGER)
        }
        plungerPower = 0
        drawPlungerGraphic(0)
        syncPlungerToScreen()
    } else if (plungerPower > 0 && !plungerHeld) {
        plungerPower = 0
        drawPlungerGraphic(0)
        syncPlungerToScreen()
    }

    // 6. Nudge & tilt heat decay
    if (nudgeCooldown > 0) nudgeCooldown = nudgeCooldown - 1
    tiltDecayTick = tiltDecayTick + 1
    if (tiltDecayTick >= 20) {
        tiltDecayTick = 0
        if (tiltHeat > 0) tiltHeat = tiltHeat - 1
    }
    if (nudgePressed && nudgeCooldown == 0 && !tilted) {
        nudgeCooldown = 12
        triggerNudgeShake()
        pendingNudgeDir = if ((nextRng() & 1) == 0) 1 else -1
        tiltHeat = tiltHeat + 36
        if (tiltHeat >= 100) {
            tilted = true
            playSfx(SFX_TILT)
        } else {
            playSfx(SFX_SLING)
        }
    }

    // 7. Drain sensor (row >= 76 in main playfield)
    if (!drainPending && bRow >= DRAIN_ROW_START && ballX_px < 280) {
        drainPending = true
        drainTimer = 45
        playSfx(SFX_DRAIN)
    }
}
