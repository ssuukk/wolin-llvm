package demo.pinball

import wolin.randomUword

// 10.6 fixed-point physics (64 = 1.0 px; pos is uword 0..40960; vel & norms fit 16-bit word!)
const val FP_ONE: word = 64
const val MAX_SPEED_FP: word = 282       // 4.4 px/substep (8.8 px/frame effective)
const val ONE_PLUS_E_WALL_FP: word = 114 // 1.78 * 64
const val ONE_PLUS_E_FLIP_FP: word = 99  // 1.55 * 64
const val BUMPER_KICK_FP: word = 240     // 3.75 * 64
const val SLING_KICK_FP: word = 230      // 3.60 * 64
const val FLIPPER_KICK_FP: word = 280    // 4.375 * 64 max at tip

@zeropage var intPosX: uword = 18944 // 296 * 64
@zeropage var intPosY: uword = 36864 // 576 * 64
@zeropage var intVelX: word = 0
@zeropage var intVelY: word = 0
var gravSubTick: ubyte = 0
var stallSubTicks: ubyte = 0
var colRandWord: uword = 0

fun mulFP(a: word, b: word): word {
    return (a * b) shr 6
}

fun resetBallInt() {
    intPosX = START_BALL_X shl 6
    intPosY = START_BALL_Y shl 6
    intVelX = 0
    intVelY = 0
    gravSubTick = 0
    stallSubTicks = 0
    ballX_px = START_BALL_X
    ballY_px = START_BALL_Y
}

fun clampSpeedInt() {
    if (intVelX > MAX_SPEED_FP) intVelX = MAX_SPEED_FP
    if (intVelX < -MAX_SPEED_FP) intVelX = -MAX_SPEED_FP
    if (intVelY > MAX_SPEED_FP) intVelY = MAX_SPEED_FP
    if (intVelY < -MAX_SPEED_FP) intVelY = -MAX_SPEED_FP

    // Magnitude clamp in 1/16 px units (ax = |vel| >> 2; 49^2 + 49^2 = 4802 < 4956)
    val ax: uword = ((if (intVelX < 0) -intVelX else intVelX) shr 2).toUword()
    val ay: uword = ((if (intVelY < 0) -intVelY else intVelY) shr 2).toUword()
    if (ax <= 49 && ay <= 49) return
    val d2: uword = ax * ax + ay * ay
    if (d2 > 4956) {
        var lutIdx: uword = (d2 - 4864) shr 7
        if (lutIdx > 63) lutIdx = 63
        val scaleFP: word = CLAMP_SCALE_INT[lutIdx.toUbyte()].toWord()
        intVelX = mulFP(intVelX, scaleFP)
        intVelY = mulFP(intVelY, scaleFP)
    }
}

fun pushOutInt(nx: word, ny: word) {
    val px: word = intPosX.toWord() + (nx shr 1)
    val py: word = intPosY.toWord() + (ny shr 1)
    if (px > 0) intPosX = px.toUword()
    if (py > 0) intPosY = py.toUword()
}

fun reflectInt(nx: word, ny: word, dot: word, onePlusE: word) {
    if (dot < 0) {
        val scale: word = mulFP(onePlusE, dot)
        intVelX = intVelX - mulFP(scale, nx)
        intVelY = intVelY - mulFP(scale, ny)
    }
    pushOutInt(nx, ny)
}

fun applyFlipperKickInt(isR: bool) {
    val armIdx: ubyte = computeFlipperArmIdx(ballX_px, isR)
    val fNorm: ubyte = getFlipperShotNormIdx(isR, armIdx)
    val fnx: word = COS_INT[fNorm].toWord()
    val fny: word = COS_INT[(fNorm - 16) & 63].toWord()
    val kick: word = mulFP(FLIPPER_KICK_FP, ARM_FACTOR_INT[armIdx].toWord())
    pushOutInt(fnx, fny)
    intVelX = mulFP(fnx, kick) + (colRandWord.lo & 7).toWord() - 3
    intVelY = mulFP(fny, kick) + (colRandWord.hi & 7).toWord() - 3
}

fun resolveCollisionCellInt(cellIdx: uword, prevX: uword, prevY: uword) {
    val kind: ubyte = getCellKind(cellIdx)
    val normIdx: ubyte = tileNormal[cellIdx] & 63
    var nx: word = COS_INT[normIdx].toWord()
    var ny: word = COS_INT[(normIdx - 16) & 63].toWord()
    var dot: word = mulFP(intVelX, nx) + mulFP(intVelY, ny)

    if (kind == TILE_BUMPER) {
        pushOutInt(nx, ny)
        intVelX = mulFP(nx, BUMPER_KICK_FP) + (colRandWord.lo & 15).toWord() - 7
        intVelY = mulFP(ny, BUMPER_KICK_FP) + (colRandWord.hi & 15).toWord() - 7
        onBumperHit(cellIdx)
        return
    }

    if (kind == TILE_SLING_L || kind == TILE_SLING_R) {
        pushOutInt(nx, ny)
        intVelX = mulFP(nx, SLING_KICK_FP) + (colRandWord.lo & 15).toWord() - 7
        intVelY = mulFP(ny, SLING_KICK_FP) + (colRandWord.hi & 15).toWord() - 7
        onSlingHit()
        return
    }

    if (kind == TILE_TARGET) {
        reflectInt(nx, ny, dot, ONE_PLUS_E_WALL_FP)
        onTargetHit(cellIdx)
        return
    }

    if (kind == TILE_FLIPPER_L || kind == TILE_FLIPPER_R) {
        val isR: bool = (kind == TILE_FLIPPER_R)
        val swinging: bool = if (isR) rightSwingingUp else leftSwingingUp
        if (swinging && intVelY > -128) {
            applyFlipperKickInt(isR)
        } else {
            reflectInt(nx, ny, dot, ONE_PLUS_E_FLIP_FP)
        }
        return
    }

    if (kind == TILE_WALL) {
        val relX: word = prevX.toWord() - probeHitCx
        val relY: word = prevY.toWord() - probeHitCy
        if (playfieldScreen[cellIdx] == CH_POST) {
            val ax: word = if (relX < 0) -relX else relX
            val ay: word = if (relY < 0) -relY else relY
            if (ax >= (ay shl 1)) {
                nx = if (relX >= 0) 64 else -64
                ny = 0
            } else if (ay >= (ax shl 1)) {
                // Never use a flat nx=0 normal on round pins so the ball cannot balance on top
                if (relX > 0) nx = 24
                else nx = -24
                ny = if (relY >= 0) 59 else -59
            } else {
                nx = if (relX >= 0) 45 else -45
                ny = if (relY >= 0) 45 else -45
            }
            dot = mulFP(intVelX, nx) + mulFP(intVelY, ny)
        } else if ((relX * nx + relY * ny) < 0) {
            // Double-sided thin walls/dividers face the side the ball approached from
            nx = -nx
            ny = -ny
            dot = mulFP(intVelX, nx) + mulFP(intVelY, ny)
        }
    }

    reflectInt(nx, ny, dot, ONE_PLUS_E_WALL_FP)
}

fun stepPhysicsIntSubstep(useHardwareLatch: bool) {
    if (pendingLaunchPow > 0) {
        // 2.5 .. 4.4 px/substep (160 .. 280 in 10.6)
        intVelY = -(160 + pendingLaunchPow.toWord() * 8)
        intVelX = (colRandWord.lo & 7).toWord() - 3
        pendingLaunchPow = 0
    }
    if (pendingNudgeDir != 0) {
        intVelX = intVelX + pendingNudgeDir.toWord() * 44
        intVelY = intVelY - 50
        pendingNudgeDir = 0
    }

    // Gravity ~0.0117 px/substep (3 out of 4 ticks = 0.75/64) + symmetric signed damping every 8th tick
    gravSubTick = (gravSubTick + 1) & 7
    if ((gravSubTick & 3) != 0) intVelY = intVelY + 1
    if (gravSubTick == 0) {
        if (intVelX > 0) intVelX = intVelX - 1
        else if (intVelX < 0) intVelX = intVelX + 1
        if (intVelY > 0) intVelY = intVelY - 1
        else if (intVelY < 0) intVelY = intVelY + 1
    }
    clampSpeedInt()

    // Save pre-step pixel coordinates so wall normals face the side the ball approached from
    val prevX_px: uword = intPosX shr 6
    val prevY_px: uword = intPosY shr 6

    // Integrate signed velocity into unsigned 10.6 position (bounded inside visible rails cols 1..38)
    var nxPos: word = intPosX.toWord() + intVelX
    if (nxPos < 1152) { // 18 px (just inside col 1 right face)
        nxPos = 1152
        if (intVelX < 0) intVelX = -(intVelX shr 1)
    } else if (nxPos > 19264) { // 301 px (just inside col 38 left face)
        nxPos = 19264
        if (intVelX > 0) intVelX = -(intVelX shr 1)
    }
    intPosX = nxPos.toUword()

    var nyPos: uword = (intPosY.toDword() + intVelY.toDword()).toUword()
    if (nyPos < 832) { // 13 px (just below row 0 bottom face)
        nyPos = 832
        if (intVelY < 0) intVelY = -(intVelY shr 1)
    } else if (nyPos > 40064) {
        nyPos = 40064
        if (intVelY > 0) intVelY = 0
    }
    intPosY = nyPos

    // Shooter lane resting cradle when plunger pulled down
    if (intPosX >= 18304) {
        val restFP: uword = (576 + ((plungerPower shr 2).toUword() shl 3)) shl 6
        if (intPosY >= restFP && intVelY >= 0) {
            intPosY = restFP
            intVelY = 0
            intVelX = intVelX shr 1
        }
    }

    ballX_px = intPosX shr 6
    ballY_px = intPosY shr 6

    // Exact symmetric pixel-vs-charset probe on every substep (no 1-frame $D01F lag or edge asymmetry)
    val hitIdx: uword = probeCollisionCell(ballX_px, ballY_px)
    if (hitIdx != 0xffff) {
        resolveCollisionCellInt(hitIdx, prevX_px, prevY_px)
        clampSpeedInt()
        ballX_px = intPosX shr 6
        ballY_px = intPosY shr 6
    }

    // Anti-stall safety net on playfield (skip shooter chute and held flipper cradles)
    //
    // The threshold must exceed the longest time a ballistic ball can stay inside
    // the slow window. At the apex of any slow arc, gravity crosses vy=-16..+16 in
    // ~40 substeps (0.75/substep, minus damping); 24 is inside that window, so the
    // net used to kick balls floating in open air. Genuinely stuck balls stay slow
    // far longer, so 64 still rescues them.
    val onHeldFlipper: bool = ((leftFlipperState == 2 || rightFlipperState == 2) && ballY_px >= 520)
    if (intPosX < 18176 && !onHeldFlipper && intVelX > -8 && intVelX < 8 && intVelY > -16 && intVelY < 16) {
        stallSubTicks = stallSubTicks + 1
        if (stallSubTicks >= 64) {
            stallSubTicks = 0
            intVelX = if ((colRandWord.lo & 1) == 0) 28 else -28
            intVelY = -20
        }
    } else {
        stallSubTicks = 0
    }
}

fun stepPhysicsInt(hwCollided: bool) {
    colRandWord = randomUword()
    stepPhysicsIntSubstep(hwCollided)
    colRandWord = colRandWord xor 0x5a3c
    stepPhysicsIntSubstep(false)
}
