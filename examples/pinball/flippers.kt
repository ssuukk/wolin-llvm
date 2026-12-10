package demo.pinball

import c64.vic.Color

// Pivot & arm constants matching gen_assets.py 8x4 flipper geometry
const val LEFT_PIVOT_X: uword = 79    // col 9 * 8 + 7
const val LEFT_PIVOT_Y: uword = 567   // row 69 * 8 + 15
const val RIGHT_PIVOT_X: uword = 208  // col 19 * 8 + 56
const val RIGHT_PIVOT_Y: uword = 567  // row 69 * 8 + 15
const val FLIPPER_LEN: uword = 50

// 16-entry normalized lever arm factors [0.25 .. 1.00] in 2.6 byte (16..64) and float
@section(".rodata") const val ARM_FACTOR_INT: byte[16] = [
    16, 19, 22, 26, 29, 32, 35, 38,
    42, 45, 48, 51, 54, 58, 61, 64
]

/* Float engine commented out
@section(".rodata") const val ARM_FACTOR_FLT: float[16] = [
    .25, .30, .35, .40, .45, .50, .55, .60,
    .65, .70, .75, .80, .85, .90, .95, 1.0
]
*/

var leftFlipperState: ubyte = 0
var rightFlipperState: ubyte = 0
var leftSwingingUp: bool = false
var rightSwingingUp: bool = false
var flipperSwingJustStarted: bool = false

// (syncCellToScreen removed: callers use syncRegionToScreen)

volatile var flipH: ubyte = 4
volatile var flipW: ubyte = 8

fun stampFlipper(isRight: bool, state: ubyte) {
    val baseRow: ubyte = if (isRight) RIGHT_FLIPPER_ROW else LEFT_FLIPPER_ROW
    val baseCol: ubyte = if (isRight) RIGHT_FLIPPER_COL else LEFT_FLIPPER_COL
    val kindVal: ubyte = if (isRight) TILE_FLIPPER_R else TILE_FLIPPER_L

    var ty: ubyte = 0
    val hLim: ubyte = flipH
    val wLim: ubyte = flipW
    while (ty < hLim) {
        var tx: ubyte = 0
        while (tx < wLim) {
            val stampIdx: ubyte = (ty shl 3) + tx
            var ch: ubyte = CH_EMPTY
            var norm: ubyte = NORM_UP
            if (!isRight) {
                if (state == 0) {
                    ch = FLIPPER_L0_CH[stampIdx]
                    norm = FLIPPER_L0_NORM[stampIdx]
                } else if (state == 1) {
                    ch = FLIPPER_L1_CH[stampIdx]
                    norm = FLIPPER_L1_NORM[stampIdx]
                } else {
                    ch = FLIPPER_L2_CH[stampIdx]
                    norm = FLIPPER_L2_NORM[stampIdx]
                }
            } else {
                if (state == 0) {
                    ch = FLIPPER_R0_CH[stampIdx]
                    norm = FLIPPER_R0_NORM[stampIdx]
                } else if (state == 1) {
                    ch = FLIPPER_R1_CH[stampIdx]
                    norm = FLIPPER_R1_NORM[stampIdx]
                } else {
                    ch = FLIPPER_R2_CH[stampIdx]
                    norm = FLIPPER_R2_NORM[stampIdx]
                }
            }

            val row: ubyte = baseRow + ty
            val col: ubyte = baseCol + tx
            if (ch == CH_EMPTY) {
                setTableCell(row, col, CH_EMPTY, Color.BLACK, TILE_EMPTY, NORM_UP)
            } else {
                setTableCell(row, col, ch, Color.LIGHT_RED, kindVal, norm)
            }
            tx = tx + 1
        }
        ty = ty + 1
    }
    syncRegionToScreen(baseRow, baseCol, 8, 4)
}

fun initFlippers() {
    leftFlipperState = 0
    rightFlipperState = 0
    leftSwingingUp = false
    rightSwingingUp = false
    flipperSwingJustStarted = false
    stampFlipper(false, 0)
    stampFlipper(true, 0)
}

fun stepFlippers() {
    leftSwingingUp = false
    rightSwingingUp = false
    flipperSwingJustStarted = false

    val targetL: ubyte = if (leftFlipperHeld && !tilted) 2 else 0
    if (leftFlipperState < targetL) {
        if (leftFlipperState == 0) flipperSwingJustStarted = true
        leftFlipperState = leftFlipperState + 1
        leftSwingingUp = true
        stampFlipper(false, leftFlipperState)
    } else if (leftFlipperState > targetL) {
        leftFlipperState = leftFlipperState - 1
        stampFlipper(false, leftFlipperState)
    }

    val targetR: ubyte = if (rightFlipperHeld && !tilted) 2 else 0
    if (rightFlipperState < targetR) {
        if (rightFlipperState == 0) flipperSwingJustStarted = true
        rightFlipperState = rightFlipperState + 1
        rightSwingingUp = true
        stampFlipper(true, rightFlipperState)
    } else if (rightFlipperState > targetR) {
        rightFlipperState = rightFlipperState - 1
        stampFlipper(true, rightFlipperState)
    }
}

fun computeFlipperArmIdx(ballX_px: uword, isRight: bool): ubyte {
    var dx: word = 0
    if (!isRight) {
        dx = ballX_px.toWord() - LEFT_PIVOT_X.toWord()
    } else {
        dx = RIGHT_PIVOT_X.toWord() - ballX_px.toWord()
    }
    if (dx <= 0) return 0
    if (dx >= FLIPPER_LEN.toWord()) return 15
    val idx: uword = (dx.toUword() * 15) / FLIPPER_LEN
    if (idx > 15) return 15
    return idx.toUbyte()
}

// Compute realistic shot normal (strongly upward ~45..51) from pivot->tip contact position (armIdx 0..15):
// base (0..4) pulls slightly toward pivot side; mid (5..10) drives straight up (48); tip (11..15) whips cross-court!
fun getFlipperShotNormIdx(isRight: bool, armIdx: ubyte): ubyte {
    // Offset from vertical (48): -2 (near base), -1, 0 (mid), +1, +2 (cross-court tip)
    var off: byte = 2
    if (armIdx < 4) off = -2
    else if (armIdx < 7) off = -1
    else if (armIdx < 11) off = 0
    else if (armIdx < 14) off = 1

    if (!isRight) {
        return (48 + off.toWord()).toUbyte()
    }
    return (48 - off.toWord()).toUbyte()
}
