package demo.pinball

import c64.vic.Color
import c64.vic.SpriteMask

// Game HUD state (mutated by gameplay modules, rendered on dirty flag)
var score: udword = 0
var ballNum: ubyte = 1
var multiplier: ubyte = 1
var useFloatEngine: bool = false
var tilted: bool = false

var prevScore: udword = 0xffffffff
var prevBallMultPacked: ubyte = 255
var prevStatusPacked: ubyte = 255

fun initHudSprites() {
    // Sprites 1..6: huge 24x21 digits (left-to-center across bottom border)
    hudSpriteXLo[1] = 32
    hudSpriteXLo[2] = 58
    hudSpriteXLo[3] = 84
    hudSpriteXLo[4] = 110
    hudSpriteXLo[5] = 136
    hudSpriteXLo[6] = 162

    // Sprite 7: Ball + Multiplier badge
    hudSpriteXLo[7] = 212

    // Sprite 0 (multiplexed): INT / FLT / TLT badge at X = 280 (bit 8 in hudSpriteXHi)
    hudSpriteXLo[0] = 24
    hudSpriteXHi = SpriteMask.SPRITE0

    hudSpriteColors[1] = Color.YELLOW
    hudSpriteColors[2] = Color.YELLOW
    hudSpriteColors[3] = Color.YELLOW
    hudSpriteColors[4] = Color.YELLOW
    hudSpriteColors[5] = Color.YELLOW
    hudSpriteColors[6] = Color.YELLOW
    hudSpriteColors[7] = Color.CYAN
    hudSpriteColors[0] = Color.LIGHT_GREEN

    hudSpritePtrs[0] = HUD_STATUS_BLOCK
    hudSpritePtrs[7] = HUD_BALLMULT_BLOCK

    prevScore = 0xffffffff
    prevBallMultPacked = 255
    prevStatusPacked = 255
    updateHudSprites()
}

fun renderHudGlyph9(dstIdx: uword, glyphIdx: ubyte, isBallMult: bool) {
    val gBase: uword = glyphIdx.toUword() * 9
    var r: ubyte = 0
    while (r < 9) {
        val bits: ubyte = HUD_GLYPHS[gBase + r.toUword()] shl 1
        if (isBallMult) {
            hudBallMultSprite[dstIdx + (r.toUword() * 3)] = bits
        } else {
            // Double height (2x) inside sprite0 for crisp badge legibility
            val rowOff: uword = dstIdx + (r.toUword() * 6)
            hudStatusSprite[rowOff] = bits
            hudStatusSprite[rowOff + 3] = bits
        }
        r = r + 1
    }
}

fun clearSpriteBuf64(isBallMult: bool) {
    var i: ubyte = 0
    while (i < 64) {
        if (isBallMult) {
            hudBallMultSprite[i] = 0
        } else {
            hudStatusSprite[i] = 0
        }
        i = i + 1
    }
}

@section(".rodata") const val POW10_UD: udword[5] = [
    100000, 10000, 1000, 100, 10
]
volatile var digitLoopLim: ubyte = 5

fun extractScoreDigits(valScore: udword) {
    var rem: udword = valScore
    if (rem > 999999) rem = 999999

    var i: ubyte = 0
    val n: ubyte = digitLoopLim
    while (i < n) {
        val unit: udword = POW10_UD[i]
        var d: ubyte = 0
        while (rem >= unit) {
            rem = rem - unit
            d = d + 1
        }
        hudSpritePtrs[1 + i] = DIGIT_SPRITE_BASE + d
        i = i + 1
    }
    hudSpritePtrs[6] = DIGIT_SPRITE_BASE + rem.toUbyte()
}

@section(".rodata") const val STATUS_GLYPHS: ubyte[9] = [
    HUD_GLYPH_I, HUD_GLYPH_N, HUD_GLYPH_T,
    HUD_GLYPH_F, HUD_GLYPH_L, HUD_GLYPH_T,
    HUD_GLYPH_T, HUD_GLYPH_L, HUD_GLYPH_T
]

@section(".rodata") const val STATUS_COLORS: ubyte[3] = [
    Color.LIGHT_GREEN, Color.YELLOW, Color.RED
]

volatile var statusGlyphLim: ubyte = 3

@section(".rodata") const val BM_DST_SLOTS: ubyte[4] = [3, 4, 34, 35]
volatile var bmSlotLim: ubyte = 4

fun updateHudSprites() {
    if (score != prevScore) {
        prevScore = score
        extractScoreDigits(score)
    }

    val bmPacked: ubyte = ((ballNum & 0x0f) shl 4) | (multiplier & 0x0f)
    if (bmPacked != prevBallMultPacked) {
        prevBallMultPacked = bmPacked
        clearSpriteBuf64(true)
        var bi: ubyte = 0
        val bn: ubyte = bmSlotLim
        while (bi < bn) {
            var g: ubyte = HUD_GLYPH_B
            if (bi == 1) g = ballNum & 0x0f
            else if (bi == 2) g = HUD_GLYPH_X
            else if (bi == 3) g = multiplier & 0x0f
            renderHudGlyph9(BM_DST_SLOTS[bi].toUword(), g, true)
            bi = bi + 1
        }
    }

    var stPacked: ubyte = 0
    if (useFloatEngine) stPacked = 1
    if (tilted) stPacked = 2
    if (stPacked != prevStatusPacked) {
        prevStatusPacked = stPacked
        clearSpriteBuf64(false)
        hudSpriteColors[0] = STATUS_COLORS[stPacked]
        val base: ubyte = stPacked * 3
        var col: ubyte = 0
        val n: ubyte = statusGlyphLim
        while (col < n) {
            renderHudGlyph9(3 + col.toUword(), STATUS_GLYPHS[base + col], false)
            col = col + 1
        }
    }
}
