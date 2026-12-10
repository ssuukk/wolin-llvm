package demo.pinball

import c64.vic.*
import c64.cia.*
import c64.ultimate.*
import wolin.poke
import wolin.seedRandomInt
// import wolin.seedRandomFloat // float engine commented out

var gameOver: bool = false

// Float engine disabled to save soft-float code & RAM
// fun switchEngineMode() {
//     if (!useFloatEngine) {
//         syncIntToFloat()
//         useFloatEngine = true
//     } else {
//         syncFloatToInt()
//         useFloatEngine = false
//     }
// }

fun startNewGame() {
    gameOver = false
    score = 0
    ballNum = 1
    multiplier = 1
    tilted = false

    initTableRuntime()
    resetDropTargets()
    resetRollovers()
    initFlippers()
    resetBallInt()
    // resetBallFloat() // float engine commented out
    snapCameraToBall(ballX_px, ballY_px)
    updateHudSprites()
}

fun serveNextBall() {
    tilted = false
    tiltHeat = 0
    drainPending = false
    gateLocked = false
    setGateLocked(false)
    syncGateToScreen()
    resetRollovers()
    initFlippers()
    resetBallInt()
    // resetBallFloat() // float engine commented out
    snapCameraToBall(ballX_px, ballY_px)
}

fun stepPinballFrame() {
    pollInput()

    if (mutePressed) {
        toggleSfxMute()
    }
    // if (toggleEnginePressed) {
    //     switchEngineMode()
    // }

    if (gameOver) {
        stepShake()
        if (startPressed) {
            startNewGame()
        }
        prepareCameraAndScroll(ballX_px, ballY_px)
        updateHudSprites()
        stepSidSfx()
        return
    }

    stepShake()
    stepFlippers()
    if (flipperSwingJustStarted) {
        playSfx(SFX_FLIPPER)
    }

    if (drainPending) {
        if (drainTimer > 0) {
            drainTimer = drainTimer - 1
        } else {
            if (ballNum < 3) {
                ballNum = ballNum + 1
                serveNextBall()
            } else {
                drainPending = false
                gameOver = true
            }
        }
    } else {
        stepSensorsAndTimers()
        stepPhysicsInt(collidedLatch)
        // if (useFloatEngine) {
        //     stepPhysicsFloat(collidedLatch)
        // } else {
        //     stepPhysicsInt(collidedLatch)
        // }
    }

    prepareCameraAndScroll(ballX_px, ballY_px)
    updateHudSprites()
    stepSidSfx()
}

fun main() {
    cpuIrqMask = true
    // Bank out BASIC + KERNAL ROMs early so $E000-$F8FF is readable RAM for tileKind/tileNormal
    poke(0x0001, 0x35)

    // Ultimate 64 Turbo mode (48 MHz, badlines disabled): set both $D030 and $D031
    // so Turbo activates under both 'Turbo Enable Bit' and 'U64 Turbo Registers' menu modes.
    turboEnableBit = TurboEnableWrite.MENU
    setTurbo(TurboSpeedU64.MHZ_48, TurboBadline.DISABLED)

    borderColor = Color.BLACK
    backgroundColor0 = Color.BLACK

    initSid()
    initInput()
    initTableData()
    initScrollSystem()
    initReuPlayfield()
    initHudSprites()

    showTitleScreen()

    val bootSeed: udword = (cia1TimerALow.toUdword() shl 16) | (rasterCounter.toUdword() shl 8) | 0x9e370001
    seedRandomInt(bootSeed)
    // seedRandomFloat(bootSeed xor 0x517cc1b7) // float engine commented out

    useFloatEngine = false
    startNewGame()
    setupRasterIrq()

    while (true) {
        if (frameTick) {
            frameTick = false
            // Commit & copy pending scroll/screen while raster is inside bottom border/vblank (line 249+)
            commitPendingScrollAndCopy()
            // Run physics & stage next frame while VIC displays the stable frame
            stepPinballFrame()
            // Never start a commit mid-screen if a coarse copy spilled past the previous line 249
            frameTick = false
        }
    }
}
