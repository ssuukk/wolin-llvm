package wolin.gui

import c64.vic.*

// Hardware sprite mouse cursor (Sprites 0 + 1) in VIC Bank 3 ($C400-$C7FF).
//
// Sprite 0 (higher VIC priority, Color.WHITE) draws the cursor interior;
// Sprite 1 (behind Sprite 0, Color.BLACK) draws the 1px outline so the cursor
// stays legible over both light and dark hires cells.
//
// Sprite slot layout in $C400-$C7FF (pointers 16..31):
//   ptr 16 ($C400): Arrow fill       ptr 17 ($C440): Arrow outline
//   ptr 18 ($C480): Busy fill        ptr 19 ($C4C0): Busy outline
//   ptr 20 ($C500): I-Beam fill      ptr 21 ($C540): I-Beam outline

const val GUI_SPRITE_OFFSET_X: uword = 24
const val GUI_SPRITE_OFFSET_Y: ubyte = 50

enum CursorShape {
    ARROW = 0,
    BUSY = 1,
    IBEAM = 2
}

// Compact 2-byte-per-row sprite definitions (top 17 rows of 24x21; byte 2 and
// remaining rows are zeroed on upload to save resident kernel .rodata).
private const val CURSOR_ROWS: ubyte = 17

private const val ARROW_FILL: ubyte[34] = [
    0x00, 0x00,
    0x00, 0x00,
    0x40, 0x00,
    0x60, 0x00,
    0x70, 0x00,
    0x78, 0x00,
    0x7c, 0x00,
    0x7e, 0x00,
    0x7f, 0x00,
    0x7f, 0x80,
    0x7c, 0x00,
    0x6c, 0x00,
    0x46, 0x00,
    0x06, 0x00,
    0x03, 0x00,
    0x03, 0x00,
    0x00, 0x00
]

private const val ARROW_OUTLINE: ubyte[34] = [
    0x80, 0x00,
    0xc0, 0x00,
    0xe0, 0x00,
    0xf0, 0x00,
    0xf8, 0x00,
    0xfc, 0x00,
    0xfe, 0x00,
    0xff, 0x00,
    0xff, 0x80,
    0xff, 0xc0,
    0xff, 0xe0,
    0xfe, 0x00,
    0xef, 0x00,
    0xcf, 0x00,
    0x87, 0x80,
    0x07, 0x80,
    0x03, 0x00
]

private const val BUSY_FILL: ubyte[34] = [
    0x00, 0x00,
    0x7f, 0x00,
    0x00, 0x00,
    0x3e, 0x00,
    0x1c, 0x00,
    0x08, 0x00,
    0x08, 0x00,
    0x1c, 0x00,
    0x3e, 0x00,
    0x00, 0x00,
    0x7f, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00
]

private const val BUSY_OUTLINE: ubyte[34] = [
    0xff, 0x80,
    0xff, 0x80,
    0xff, 0x80,
    0x7f, 0x00,
    0x3e, 0x00,
    0x1c, 0x00,
    0x1c, 0x00,
    0x3e, 0x00,
    0x7f, 0x00,
    0xff, 0x80,
    0xff, 0x80,
    0xff, 0x80,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00
]

private const val IBEAM_FILL: ubyte[34] = [
    0x00, 0x00,
    0x6c, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x10, 0x00,
    0x6c, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00
]

private const val IBEAM_OUTLINE: ubyte[34] = [
    0xfe, 0x00,
    0xfe, 0x00,
    0xfe, 0x00,
    0x38, 0x00,
    0x38, 0x00,
    0x38, 0x00,
    0x38, 0x00,
    0x38, 0x00,
    0x38, 0x00,
    0x38, 0x00,
    0xfe, 0x00,
    0xfe, 0x00,
    0xfe, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00,
    0x00, 0x00
]

// Current logical screen-space cursor position (0..319, 0..199) and active shape.
@section(".bss") var guiCursorX: uword = 0
@section(".bss") var guiCursorY: ubyte = 0
@section(".bss") var guiCursorShape: ubyte = 0

private noinline fun uploadCursorSprite(slotIndex: ubyte, src: ubyte[]) {
    val base: uword = slotIndex.toUword() shl 6
    var i: uword = 0
    while (i < 64) {
        guiSpriteMem[base + i] = 0
        i++
    }
    var r: ubyte = 0
    while (r < CURSOR_ROWS) {
        val dstOff: uword = base + (r.toUword() * 3)
        val srcOff: ubyte = r shl 1
        guiSpriteMem[dstOff] = src[srcOff]
        guiSpriteMem[dstOff + 1] = src[srcOff + 1]
        r++
    }
}

fun guiCursorSetShape(shape: ubyte) {
    val clamped: ubyte = if (shape > CursorShape.IBEAM) CursorShape.ARROW else shape
    guiCursorShape = clamped
    val basePtr: ubyte = GUI_SPRITE_BASE_PTR + (clamped shl 1)
    guiSpritePtrs[0] = basePtr
    guiSpritePtrs[1] = basePtr + 1
}

fun guiCursorSetPos(x: uword, y: ubyte) {
    val cx: uword = if (x >= GUI_WIDTH) GUI_WIDTH - 1 else x
    val cy: ubyte = if (y >= GUI_HEIGHT) GUI_HEIGHT - 1 else y
    guiCursorX = cx
    guiCursorY = cy

    val sx: uword = cx + GUI_SPRITE_OFFSET_X
    val sy: ubyte = cy + GUI_SPRITE_OFFSET_Y
    sprite0X = sx.lo
    sprite1X = sx.lo
    sprite0Y = sy
    sprite1Y = sy
    if (sx.hi != 0) {
        spriteXHigh = spriteXHigh | 0x03
    } else {
        spriteXHigh = spriteXHigh & 0xfc
    }
}

fun guiCursorVisible(visible: bool) {
    if (visible) {
        spriteEnable = spriteEnable | 0x03
    } else {
        spriteEnable = spriteEnable & 0xfc
    }
}

fun guiCursorInit() {
    uploadCursorSprite(0, ARROW_FILL)
    uploadCursorSprite(1, ARROW_OUTLINE)
    uploadCursorSprite(2, BUSY_FILL)
    uploadCursorSprite(3, BUSY_OUTLINE)
    uploadCursorSprite(4, IBEAM_FILL)
    uploadCursorSprite(5, IBEAM_OUTLINE)

    spriteMulticolor = spriteMulticolor & 0xfc
    spriteXExpansion = spriteXExpansion & 0xfc
    spriteYExpansion = spriteYExpansion & 0xfc
    spriteDataPriority = spriteDataPriority & 0xfc
    spriteColor0 = Color.WHITE
    spriteColor1 = Color.BLACK

    guiCursorSetShape(CursorShape.ARROW)
    guiCursorSetPos(160, 100)
    guiCursorVisible(true)
}
