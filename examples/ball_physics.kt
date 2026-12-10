// ball_physics.kt - Interactive C64 ball physics demo using incbin, raster IRQ,
// and stdlib waitKey().
//
// Drops the ball sprite with horizontal acceleration inversely related to mass,
// then lets it bounce on the floor and walls according to elasticity.
//
// Controls (via stdlib waitKey / KERNAL GETIN):
//   Q / A  : increase / decrease mass (1..9)
//   E / D  : increase / decrease elasticity (0..9, shown as 0%..90%)
//   SPACE  : drop the ball again
//
// Build:
//   wolin-build examples/ball_physics.yml

package demo.physics

import c64.vic.*
import c64.cia.*
import c64.kernal.chrout
import wolin.*

// 10.6 fixed-point scale: 64 subpixels per screen pixel.
const val FP_SHIFT: word = 6
const val FP_SCALE: word = 1 shl FP_SHIFT
const val START_X_FP: word = 32 * FP_SCALE
const val START_Y_FP: word = 92 * FP_SCALE    // below HUD
const val MIN_X_FP: word = 22 * FP_SCALE      // ball left edge at border x=24
const val MAX_X_FP: word = 322 * FP_SCALE     // ball right edge at border x=344
const val FLOOR_Y_FP: word = 215 * FP_SCALE   // row 23 floor - 19px ball height
const val GRAVITY_FP: word = 12               // ~0.19 px/frame^2
const val MIN_BOUNCE_VY: word = -40           // stop bouncing below ~0.63 px/frame
const val MIN_ROLL_VX: word = 16              // stop rolling below 0.25 px/frame

const val MASS_MIN: ubyte = 1
const val MASS_MAX: ubyte = 9
const val ELAST_MIN: ubyte = 0
const val ELAST_MAX: ubyte = 9

// Horizontal acceleration per frame during the initial drop, indexed by mass (1..9).
// Lighter balls accelerate horizontally faster under the same horizontal force.
@align(32)
const val HORIZ_ACCEL: word[10] = [0, 22, 15, 11, 8, 6, 5, 4, 3, 2]

// Sprite 0 shape loaded via incbin into VIC-II bank 0 block $C0 ($3000).
var sprite0Shape: ubyte[64]^0x3000 = incbin("ball_sprite.bin")
var sprite0Ptr: ubyte^0x07f8
var irqVector: uword^0x0314
var maskInterrupts: bool^CPU.I

// Shared state between main() (waitKey loop) and rasterIrq().
@zeropage volatile var mass: ubyte = 3
@zeropage volatile var elasticity: ubyte = 7
@zeropage volatile var dropRequested: bool = false
@zeropage volatile var settled: bool = false

// Simulation state owned exclusively by rasterIrq().
@zeropage var posX: word = START_X_FP
@zeropage var posY: word = START_Y_FP
@zeropage var velX: word = 0
@zeropage var velY: word = 0
@zeropage var hasBounced: bool = false
@zeropage var bouncing: bool = true

fun syncSpriteRegisters() {
    val px: uword = (posX shr FP_SHIFT).toUword()
    val py: ubyte = (posY shr FP_SHIFT).toUbyte()
    sprite0X = (px & 0x00ff).toUbyte()
    if (px >= 256) {
        spriteXHigh := SpriteMask.SPRITE0
    } else {
        spriteXHigh .= SpriteMask.SPRITE0
    }
    sprite0Y = py
}

fun resetBall() {
    posX = START_X_FP
    posY = START_Y_FP
    velX = 0
    velY = 0
    hasBounced = false
    bouncing = true
    settled = false
    dropRequested = false
    syncSpriteRegisters()
}

fun stepPhysics() {
    if (dropRequested) {
        resetBall()
        return
    }
    if (settled) {
        return
    }

    // Apply horizontal acceleration (inversely proportional to mass) during initial drop.
    if (!hasBounced) {
        velX += HORIZ_ACCEL[mass]
    }
    if (bouncing) {
        velY += GRAVITY_FP
    }

    posX += velX
    posY += velY

    val elastW: word = elasticity.toWord()

    // Bounce off left and right playfield walls.
    if (posX <= MIN_X_FP) {
        posX = MIN_X_FP
        hasBounced = true
        if (velX < 0) {
            velX = -(velX * elastW) / 10
        }
    } else if (posX >= MAX_X_FP) {
        posX = MAX_X_FP
        hasBounced = true
        if (velX > 0) {
            velX = -(velX * elastW) / 10
        }
    }

    // Floor collision and restitution bounce.
    if (posY >= FLOOR_Y_FP) {
        posY = FLOOR_Y_FP
        hasBounced = true
        if (bouncing && velY > 0) {
            val nextVy: word = -(velY * elastW) / 10
            if (nextVy <= MIN_BOUNCE_VY) {
                velY = nextVy
                // Light horizontal floor friction on each bounce.
                velX = (velX * 9) / 10
            } else {
                velY = 0
                bouncing = false
            }
        }
        if (!bouncing) {
            // Rolling friction until the ball comes to rest.
            velX = (velX * 7) / 8
            if (velX > -MIN_ROLL_VX && velX < MIN_ROLL_VX) {
                velX = 0
                settled = true
            }
        }
    }

    syncSpriteRegisters()
}

// Raster IRQ at line 250: advance one physics frame and chain to KERNAL $EA31
// so SCNKEY keeps feeding the keyboard buffer for waitKey().
interrupt fun rasterIrq() {
    interruptStatus = 0xff
    stepPhysics()
    return@0xea31
}

fun setupRasterIrq() {
    maskInterrupts = true

    // Disable CIA1 timer IRQs; VIC raster IRQ drives both physics and KERNAL SCNKEY.
    cia1InterruptControl = 0x7f
    val ackCia: ubyte = cia1InterruptControl

    controlRegister1 .= Control1.RST8
    rasterCounter = 250
    interruptStatus = 0xff
    interruptEnable := InterruptSource.RASTER

    irqVector = rasterIrq
    maskInterrupts = false
}

fun drawHud() {
    printAt(1, 1, "MASS(Q/A): ${mass}   ELAST(E/D): ${elasticity}0%  ", Color.WHITE)
}

fun setupScreen() {
    clearScreen()
    // Switch to lowercase/uppercase charset so printAt ASCII case renders normally,
    // and hide the blinking KERNAL cursor ($CC = 1).
    chrout(14)
    poke(0x00cc, 1)

    borderColor = Color.BLUE
    backgroundColor0 = Color.BLACK

    printAt(0, 1, "BALL PHYSICS DEMO (RASTER IRQ)", Color.YELLOW)
    drawHud()
    printAt(3, 1, "[Q/A] MASS  [E/D] ELAST  [SPACE] DROP", Color.LIGHT_BLUE)

    for (col in 0 until 40) {
        printAt(23, col, "─", Color.LIGHT_GREEN)
    }
}

fun setupSprite() {
    sprite0Ptr = 0xc0 // block 192 * 64 = $3000
    spriteColor0 = Color.YELLOW
    spriteEnable := SpriteMask.SPRITE0
    resetBall()
}

fun main() {
    setupScreen()
    setupSprite()
    setupRasterIrq()

    while (true) {
        val key: ubyte = waitKey()
        var changed: bool = false

        when (key) {
            'q' -> {
                if (mass < MASS_MAX) {
                    mass++
                    changed = true
                }
            }
            'a' -> {
                if (mass > MASS_MIN) {
                    mass--
                    changed = true
                }
            }
            'e' -> {
                if (elasticity < ELAST_MAX) {
                    elasticity++
                    changed = true
                }
            }
            'd' -> {
                if (elasticity > ELAST_MIN) {
                    elasticity--
                    changed = true
                }
            }
            ' ', 0x0d -> {
                dropRequested = true
            }
        }

        if (changed) {
            drawHud()
            if (settled) {
                dropRequested = true
            }
        }
    }
}
