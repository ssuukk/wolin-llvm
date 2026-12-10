package demo.pinball

import c64.vic.Color

const val TABLE_COLS: uword = 40
const val TABLE_ROWS: uword = 80
const val TABLE_SIZE: uword = 3200

// Fixed 40x80 playfield & collision arrays ($C000, $E000, $EC80)
var tileNormal: ubyte[uword, 3200]^0xc000
var playfieldScreen: ubyte[uword, 3200]^0xe000
var playfieldMeta: ubyte[uword, 3200]^0xec80 // high nibble = tileKind (0..12), low nibble = color (0..15)

inline fun getCellKind(idx: uword): ubyte {
    return playfieldMeta[idx] shr 4
}

inline fun getCellColor(idx: uword): ubyte {
    return playfieldMeta[idx] & 0x0f
}

// Collision element types
const val TILE_EMPTY: ubyte = 0
const val TILE_WALL: ubyte = 1
const val TILE_BUMPER: ubyte = 2
const val TILE_SLING_L: ubyte = 3
const val TILE_SLING_R: ubyte = 4
const val TILE_FLIPPER_L: ubyte = 5
const val TILE_FLIPPER_R: ubyte = 6
const val TILE_PLUNGER: ubyte = 7
const val TILE_GATE: ubyte = 8
const val TILE_TARGET: ubyte = 9
const val TILE_ROLLOVER: ubyte = 10
const val TILE_SPINNER: ubyte = 11
const val TILE_DRAIN: ubyte = 12

// 64-step angle convention (0 = +X right, 16 = +Y down, 32 = -X left, 48 = -Y up)
const val NORM_RIGHT: ubyte = 0
const val NORM_DOWN_RIGHT: ubyte = 8
const val NORM_DOWN: ubyte = 16
const val NORM_DOWN_LEFT: ubyte = 24
const val NORM_LEFT: ubyte = 32
const val NORM_UP_LEFT: ubyte = 40
const val NORM_UP: ubyte = 48
const val NORM_UP_RIGHT: ubyte = 56

// Key table element anchor coordinates
const val BUMPER0_ROW: ubyte = 19
const val BUMPER0_COL: ubyte = 11
const val BUMPER1_ROW: ubyte = 19
const val BUMPER1_COL: ubyte = 21
const val BUMPER2_ROW: ubyte = 27
const val BUMPER2_COL: ubyte = 16

const val ROLLOVER_ROW: ubyte = 10
const val ROLLOVER_A_COL: ubyte = 13
const val ROLLOVER_B_COL: ubyte = 17
const val ROLLOVER_C_COL: ubyte = 21

const val SPINNER_ROW: ubyte = 30
const val SPINNER_COL_START: ubyte = 3
const val SPINNER_COL_END: ubyte = 5

const val TARGET_COL: ubyte = 33
const val TARGET_ROW_0: ubyte = 25
const val TARGET_ROW_1: ubyte = 28
const val TARGET_ROW_2: ubyte = 31
const val TARGET_ROW_3: ubyte = 34

const val PLUNGER_COL_L: ubyte = 36
const val PLUNGER_COL_R: ubyte = 37
const val PLUNGER_HEAD_ROW: ubyte = 73
const val PLUNGER_KNOB_ROW: ubyte = 77

const val GATE_COL: ubyte = 34
const val GATE_ROW_START: ubyte = 5
const val GATE_ROW_END: ubyte = 11

const val LEFT_FLIPPER_ROW: ubyte = 69
const val LEFT_FLIPPER_COL: ubyte = 9
const val RIGHT_FLIPPER_ROW: ubyte = 69
const val RIGHT_FLIPPER_COL: ubyte = 19

const val DRAIN_ROW_START: ubyte = 77

fun cellIndex(row: ubyte, col: ubyte): uword {
    return row.toUword() * TABLE_COLS + col.toUword()
}

fun setTableCell(row: ubyte, col: ubyte, ch: ubyte, colr: ubyte, kind: ubyte, normIdx: ubyte) {
    val idx: uword = cellIndex(row, col)
    playfieldScreen[idx] = ch
    playfieldMeta[idx] = (kind shl 4) | (colr & 0x0f)
    tileNormal[idx] = normIdx
}

fun drawBumper2x2(row: ubyte, col: ubyte, lit: bool) {
    val colr: ubyte = if (lit) Color.YELLOW else Color.RED
    val baseCh: ubyte = if (lit) CH_BUMP_LIT_TL else CH_BUMP_TL
    setTableCell(row, col, baseCh, colr, TILE_BUMPER, NORM_UP_LEFT)
    setTableCell(row, col + 1, baseCh + 1, colr, TILE_BUMPER, NORM_UP_RIGHT)
    setTableCell(row + 1, col, baseCh + 2, colr, TILE_BUMPER, NORM_DOWN_LEFT)
    setTableCell(row + 1, col + 1, baseCh + 3, colr, TILE_BUMPER, NORM_DOWN_RIGHT)
}

fun drawPlungerGraphic(compression: ubyte) {
    var springCh: ubyte = CH_PLUNGER_SPRING_0
    if (compression == 1) springCh = CH_PLUNGER_SPRING_1
    if (compression == 2) springCh = CH_PLUNGER_SPRING_2
    if (compression >= 3) springCh = CH_PLUNGER_SPRING_3

    val headRow: ubyte = PLUNGER_HEAD_ROW + compression
    var r: ubyte = PLUNGER_HEAD_ROW
    while (r <= PLUNGER_KNOB_ROW) {
        var chL: ubyte = CH_EMPTY
        var chR: ubyte = CH_EMPTY
        var colr: ubyte = Color.LIGHT_GRAY
        var kind: ubyte = TILE_EMPTY
        if (r == headRow) {
            chL = CH_PLUNGER_HEAD
            chR = CH_PLUNGER_HEAD
            colr = Color.YELLOW
            kind = TILE_PLUNGER
        } else if (r > headRow && r < PLUNGER_KNOB_ROW) {
            chL = springCh
            chR = springCh
            colr = Color.MEDIUM_GRAY
            kind = TILE_PLUNGER
        } else if (r == PLUNGER_KNOB_ROW) {
            chL = CH_PLUNGER_ROD
            chR = CH_PLUNGER_ROD
            colr = Color.LIGHT_GRAY
            kind = TILE_PLUNGER
        }
        setTableCell(r, PLUNGER_COL_L, chL, colr, kind, NORM_UP)
        setTableCell(r, PLUNGER_COL_R, chR, colr, kind, NORM_UP)
        r = r + 1
    }
}

fun setGateLocked(locked: bool) {
    val ch: ubyte = if (locked) CH_GATE_CLOSED else CH_GATE_OPEN
    val colr: ubyte = if (locked) Color.ORANGE else Color.LIGHT_GRAY
    val kind: ubyte = if (locked) TILE_WALL else TILE_GATE
    var r: ubyte = GATE_ROW_START
    while (r <= GATE_ROW_END) {
        setTableCell(r, GATE_COL, ch, colr, kind, NORM_LEFT)
        r = r + 1
    }
}

fun initTableData() {
    var i: uword = 0
    while (i < TABLE_SIZE) {
        playfieldScreen[i] = CH_EMPTY
        playfieldMeta[i] = Color.BLACK
        tileNormal[i] = NORM_UP
        i = i + 1
    }

    // Decode compact static spans [count, r0, c0, dr+128, dc+128, ch, colr, kind, norm]
    var p: uword = 0
    while (TABLE_SPANS[p] != 0) {
        val cnt: ubyte = TABLE_SPANS[p]
        var rr: word = TABLE_SPANS[p + 1].toWord()
        var cc: word = TABLE_SPANS[p + 2].toWord()
        val dr: word = TABLE_SPANS[p + 3].toWord() - 128
        val dc: word = TABLE_SPANS[p + 4].toWord() - 128
        val ch: ubyte = TABLE_SPANS[p + 5]
        val colr: ubyte = TABLE_SPANS[p + 6]
        val kind: ubyte = TABLE_SPANS[p + 7]
        val norm: ubyte = TABLE_SPANS[p + 8]

        var k: ubyte = 0
        while (k < cnt) {
            setTableCell(rr.toUbyte(), cc.toUbyte(), ch, colr, kind, norm)
            rr = rr + dr
            cc = cc + dc
            k = k + 1
        }
        p = p + 9
    }

    setGateLocked(false)
    drawPlungerGraphic(0)
    drawBumper2x2(BUMPER0_ROW, BUMPER0_COL, false)
    drawBumper2x2(BUMPER1_ROW, BUMPER1_COL, false)
    drawBumper2x2(BUMPER2_ROW, BUMPER2_COL, false)
}
