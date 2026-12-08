package demo.pinball

/* Float engine commented out to save memory and soft-float overhead.
import wolin.randomFloat

const val GRAVITY_FLT: float = .0117
const val DRAG_FLT: float = .9980
const val MAX_SPEED_FLT: float = 4.4
const val MAX_SPEED_SQ_FLT: float = 19.36
const val ONE_PLUS_E_WALL_FLT: float = 1.78
const val ONE_PLUS_E_FLIP_FLT: float = 1.55
const val BUMPER_KICK_FLT: float = 3.75
const val SLING_KICK_FLT: float = 3.60
const val FLIPPER_KICK_FLT: float = 4.375

var fltPosX: float = 296.0
var fltPosY: float = 576.0
var fltVelX: float = .0
var fltVelY: float = .0
var colRandFlt: float = .0

// Launch speeds matching pendingLaunchPow 0..15 cleanly in float
@section(".rodata") const val PLUNGER_SPEED_FLT: float[16] = [
    2.50, 2.62, 2.75, 2.88, 3.00, 3.12, 3.25, 3.38,
    3.50, 3.62, 3.75, 3.88, 4.00, 4.12, 4.25, 4.40
]

// Shooter rest heights corresponding to compression 0..3 (576 + compression*8)
@section(".rodata") const val PLUNGER_REST_FLT: float[4] = [
    576.0, 584.0, 592.0, 600.0
]

fun floatToPxUword(f: float): uword {
    return f.toUword()
}

var convIntArr: uword[4]
var convFltArr: float[4]
volatile var convCount: ubyte = 4

fun syncIntToFloat() {
    convIntArr[0] = intPosX
    convIntArr[1] = intPosY
    convIntArr[2] = intVelX.toUword()
    convIntArr[3] = intVelY.toUword()
    var i: ubyte = 0
    val n: ubyte = convCount
    while (i < n) {
        if (i < 2) {
            convFltArr[i] = uwordToFloatFP(convIntArr[i])
        } else {
            convFltArr[i] = wordToFloatFP(convIntArr[i].toWord())
        }
        i = i + 1
    }
    fltPosX = convFltArr[0]
    fltPosY = convFltArr[1]
    fltVelX = convFltArr[2]
    fltVelY = convFltArr[3]
}

fun syncFloatToInt() {
    convFltArr[0] = fltPosX
    convFltArr[1] = fltPosY
    convFltArr[2] = fltVelX
    convFltArr[3] = fltVelY
    var i: ubyte = 0
    val n: ubyte = convCount
    while (i < n) {
        if (i < 2) {
            convIntArr[i] = floatToUwordFP(convFltArr[i])
        } else {
            convIntArr[i] = floatToWordFP(convFltArr[i]).toUword()
        }
        i = i + 1
    }
    intPosX = convIntArr[0]
    intPosY = convIntArr[1]
    intVelX = convIntArr[2].toWord()
    intVelY = convIntArr[3].toWord()
    ballX_px = intPosX shr 6
    ballY_px = intPosY shr 6
}

fun resetBallFloat() {
    fltPosX = 296.0
    fltPosY = 576.0
    fltVelX = .0
    fltVelY = .0
    ballX_px = START_BALL_X
    ballY_px = START_BALL_Y
}

fun clampSpeedFloat() {
    if (fltVelX > MAX_SPEED_FLT) fltVelX = MAX_SPEED_FLT
    if (fltVelX < .0 - MAX_SPEED_FLT) fltVelX = .0 - MAX_SPEED_FLT
    if (fltVelY > MAX_SPEED_FLT) fltVelY = MAX_SPEED_FLT
    if (fltVelY < .0 - MAX_SPEED_FLT) fltVelY = .0 - MAX_SPEED_FLT

    val d2: float = fltVelX * fltVelX + fltVelY * fltVelY
    if (d2 > MAX_SPEED_SQ_FLT) {
        var idxW: uword = floatToPxUword((d2 - 19.0) * 2.0)
        if (idxW > 31) idxW = 31
        val scale: float = CLAMP_SCALE_FLT[idxW.toUbyte()]
        fltVelX = fltVelX * scale
        fltVelY = fltVelY * scale
    }
}

fun reflectFloat(nx: float, ny: float, dot: float, onePlusE: float) {
    if (dot < .0) {
        val s: float = onePlusE * dot
        fltVelX = fltVelX - s * nx
        fltVelY = fltVelY - s * ny
        // Tiny realistic micro-deflection on genuine impacts (skip on resting contacts)
        if (dot < (.0 - .25)) {
            fltVelX = fltVelX + colRandFlt * .11
            fltVelY = fltVelY - colRandFlt * .09
        }
    }
    fltPosX = fltPosX + nx * .5
    fltPosY = fltPosY + ny * .5
}

fun applyFlipperKickFloat(isR: bool) {
    val armIdx: ubyte = computeFlipperArmIdx(ballX_px, isR)
    val fNorm: ubyte = getFlipperShotNormIdx(isR, armIdx)
    val fnx: float = COS_FLT[fNorm]
    val fny: float = COS_FLT[(fNorm - 16) & 63]
    val kick: float = FLIPPER_KICK_FLT * ARM_FACTOR_FLT[armIdx]
    fltPosX = fltPosX + fnx
    fltPosY = fltPosY + fny
    fltVelX = fnx * kick
    fltVelY = fny * kick
}

fun resolveCollisionCellFloat(cellIdx: uword) {
    val kind: ubyte = getCellKind(cellIdx)
    val normIdx: ubyte = tileNormal[cellIdx] & 63
    val nx: float = COS_FLT[normIdx]
    val ny: float = COS_FLT[(normIdx - 16) & 63]
    val dot: float = fltVelX * nx + fltVelY * ny

    if (kind == TILE_BUMPER) {
        fltPosX = fltPosX + nx
        fltPosY = fltPosY + ny
        fltVelX = nx * BUMPER_KICK_FLT + colRandFlt * .22
        fltVelY = ny * BUMPER_KICK_FLT - colRandFlt * .18
        onBumperHit(cellIdx)
        return
    }

    if (kind == TILE_SLING_L || kind == TILE_SLING_R) {
        fltPosX = fltPosX + nx
        fltPosY = fltPosY + ny
        fltVelX = nx * SLING_KICK_FLT + colRandFlt * .22
        fltVelY = ny * SLING_KICK_FLT - colRandFlt * .18
        onSlingHit()
        return
    }

    if (kind == TILE_TARGET) {
        reflectFloat(nx, ny, dot, ONE_PLUS_E_WALL_FLT)
        onTargetHit(cellIdx)
        return
    }

    if (kind == TILE_FLIPPER_L || kind == TILE_FLIPPER_R) {
        val isR: bool = (kind == TILE_FLIPPER_R)
        val swinging: bool = if (isR) rightSwingingUp else leftSwingingUp
        if (swinging && fltVelY > (.0 - 2.0)) {
            applyFlipperKickFloat(isR)
        } else {
            reflectFloat(nx, ny, dot, ONE_PLUS_E_FLIP_FLT)
        }
        return
    }

    reflectFloat(nx, ny, dot, ONE_PLUS_E_WALL_FLT)
}

fun stepPhysicsFloatSubstep(useHardwareLatch: bool) {
    if (pendingLaunchPow > 0) {
        var powIdx: ubyte = pendingLaunchPow
        if (powIdx > 15) powIdx = 15
        fltVelY = .0 - PLUNGER_SPEED_FLT[powIdx]
        fltVelX = colRandFlt * .16
        pendingLaunchPow = 0
    }
    if (pendingNudgeDir != 0) {
        if (pendingNudgeDir > 0) {
            fltVelX = fltVelX + .68
        } else {
            fltVelX = fltVelX - .68
        }
        fltVelY = fltVelY - .79
        pendingNudgeDir = 0
    }

    fltVelY = fltVelY + GRAVITY_FLT
    fltVelX = fltVelX * DRAG_FLT
    fltVelY = fltVelY * DRAG_FLT
    clampSpeedFloat()

    fltPosX = fltPosX + fltVelX
    fltPosY = fltPosY + fltVelY

    if (fltPosX >= 286.0) {
        val comp: ubyte = (plungerPower shr 2) & 3
        val restY: float = PLUNGER_REST_FLT[comp]
        if (fltPosY >= restY && fltVelY >= .0) {
            fltPosY = restY
            fltVelY = .0
            fltVelX = fltVelX * .5
        }
    }

    if (fltPosX < 16.0) {
        fltPosX = 16.0
        if (fltVelX < .0) fltVelX = (.0 - fltVelX) * .5
    } else if (fltPosX > 304.0) {
        fltPosX = 304.0
        if (fltVelX > .0) fltVelX = (.0 - fltVelX) * .5
    }
    if (fltPosY < 10.0) {
        fltPosY = 10.0
        if (fltVelY < .0) fltVelY = (.0 - fltVelY) * .5
    } else if (fltPosY > 626.0) {
        fltPosY = 626.0
        if (fltVelY > .0) fltVelY = .0
    }

    ballX_px = floatToPxUword(fltPosX)
    ballY_px = floatToPxUword(fltPosY)

    val centerCell: uword = cellIndex((ballY_px shr 3).toUbyte(), (ballX_px shr 3).toUbyte())
    val centerKind: ubyte = getCellKind(centerCell)
    val solidUnderBall: bool = (centerKind != TILE_EMPTY && centerKind != TILE_ROLLOVER && centerKind != TILE_SPINNER && centerKind != TILE_DRAIN && centerKind != TILE_GATE)

    if (useHardwareLatch || solidUnderBall) {
        val hitIdx: uword = probeCollisionCell(ballX_px, ballY_px)
        if (hitIdx != 0xffff) {
            resolveCollisionCellFloat(hitIdx)
            clampSpeedFloat()
            ballX_px = floatToPxUword(fltPosX)
            ballY_px = floatToPxUword(fltPosY)
        }
    }
}

fun stepPhysicsFloat(hwCollided: bool) {
    colRandFlt = randomFloat() - .5
    stepPhysicsFloatSubstep(hwCollided)
    colRandFlt = .0 - colRandFlt
    stepPhysicsFloatSubstep(false)
}
*/
