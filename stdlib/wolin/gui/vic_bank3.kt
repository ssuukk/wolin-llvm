package wolin.gui

import c64.cia.*
import c64.vic.*

// No-KERNAL ($01 = $35) VIC Bank 3 ($C000-$FFFF) hires framebuffer primitives
// for the Wolin graphical OS.
//
// Layout inside VIC Bank 3 (pure RAM to VIC-II; no Character ROM shadow):
//   $C000-$C3E7  Screen matrix: 40x25 cell fg/bg colors (high nibble = fg, low = bg)
//   $C3F8-$C3FF  Sprite pointers 0..7
//   $C400-$C7FF  16 hardware sprite shapes (indices 16..31, 64 bytes each)
//   $E000-$FF3F  320x200 hires bitmap (8000 bytes, direct CPU R/W under $01 = $35)
//   $FFFA-$FFFF  Hardware NMI / RESET / IRQ vectors

const val GUI_WIDTH: uword = 320
const val GUI_HEIGHT: ubyte = 200
const val GUI_COLS: ubyte = 40
const val GUI_ROWS: ubyte = 25
const val GUI_BITMAP_ADDR: uword = 0xe000
const val GUI_BITMAP_BYTES: uword = 8000
const val GUI_SCREEN_ADDR: uword = 0xc000
const val GUI_SCREEN_CELLS: uword = 1000
const val GUI_SPRITE_PTRS_ADDR: uword = 0xc3f8
const val GUI_SPRITE_MEM_ADDR: uword = 0xc400
const val GUI_SPRITE_BASE_PTR: ubyte = 16

// $01 = $35: BASIC and KERNAL ROMs unmapped, I/O mapped at $D000-$DFFF.
const val GUI_CPU_PORT_ALLRAM_IO: ubyte = 0x35

// VIC Bank 3 memory pointers: screen at +$0000 ($C000), bitmap at +$2000 ($E000).
const val GUI_VIC_MEM_PTRS: ubyte = 0x08

// Precomputed cell-row offsets for O(1) cell addressing without multiplication.
const val GUI_ROW_CELL_OFF: uword[25] = { r -> r.toUword() * 40 }
const val GUI_ROW_BITMAP_OFF: uword[25] = { r -> r.toUword() * 320 }

// --- Direct hardware windows ---

var guiBitmap: ubyte[uword]^0xe000
var guiScreen: ubyte[uword]^0xc000
var guiSpritePtrs: ubyte[8]^0xc3f8
var guiSpriteMem: ubyte[uword]^0xc400

private var guiCpuPort: ubyte^0x0001
private var guiIrqMask: bool^CPU.I

// Pack 4-bit foreground (bits 7..4) and background (bits 3..0) into a hires cell attribute.
inline fun guiColorByte(fg: ubyte, bg: ubyte): ubyte {
    return ((fg & 0x0f) shl 4) | (bg & 0x0f)
}

// Wait until the raster enters vertical blank (line >= 250 or RST8 set).
inline fun guiWaitVblank() {
    while ((controlRegister1 & Control1.RST8) == 0 && rasterCounter < 250) {}
}

// Fill the entire 8000-byte hires bitmap with [pattern].
fun guiClearBitmap(pattern: ubyte = 0) {
    var i: uword = 0
    while (i < GUI_BITMAP_BYTES) {
        guiBitmap[i] = pattern
        i++
    }
}

// Fill all 1000 cell color attributes in the screen matrix with [fgBg].
fun guiFillScreenColor(fgBg: ubyte) {
    var i: uword = 0
    while (i < GUI_SCREEN_CELLS) {
        guiScreen[i] = fgBg
        i++
    }
}

// Compute the 0..999 screen-matrix index of cell ([col], [row]).
inline fun guiCellOffset(col: ubyte, row: ubyte): uword {
    return GUI_ROW_CELL_OFF[row] + col.toUword()
}

// Compute the 0..7992 byte offset into guiBitmap of cell ([col], [row]).
inline fun guiBitmapCellOffset(col: ubyte, row: ubyte): uword {
    return GUI_ROW_BITMAP_OFF[row] + (col.toUword() shl 3)
}

// Set the fg/bg color byte of a single 8x8 cell.
inline fun guiSetCellColor(col: ubyte, row: ubyte, fgBg: ubyte) {
    guiScreen[guiCellOffset(col, row)] = fgBg
}

// Initialize no-KERNAL ($01 = $35) VIC Bank 3 320x200 hires bitmap mode.
// By default leaves IRQs masked ([leaveIrqDisabled] = true) because unmapping
// KERNAL ROM removes $FFFE's ROM vector; osStart() installs __osTickIrqHw at
// $FFFE and re-enables interrupts on its first RTI. Pass false only if a valid
// RAM IRQ vector is already installed at $FFFE.
fun guiInitVideo(
    border: ubyte = Color.DARK_GRAY,
    fg: ubyte = Color.BLACK,
    bg: ubyte = Color.LIGHT_GRAY,
    leaveIrqDisabled: bool = true
) {
    val savedI: bool = guiIrqMask
    guiIrqMask = true

    // Unmap BASIC and KERNAL ROMs; keep I/O visible at $D000-$DFFF.
    guiCpuPort = GUI_CPU_PORT_ALLRAM_IO

    // Blank screen during VBlank while switching VIC bank and mode.
    guiWaitVblank()
    controlRegister1 = 0x0b
    spriteEnable = 0

    // Select VIC Bank 3 ($C000-$FFFF): CIA2 PA bits 1..0 = %00.
    cia2PortADirection = cia2PortADirection | 0x03
    cia2PortA = (cia2PortA & 0xfc) | VicBank.BANK3
    screenAddressHigh = GUI_VIC_MEM_PTRS

    borderColor = border
    backgroundColor0 = bg

    guiClearBitmap(0)
    guiFillScreenColor(guiColorByte(fg, bg))

    // Standard 40-column hires bitmap mode (BMM=1, MCM=0, DEN=1, RSEL=1, CSEL=1).
    controlRegister2 = 0x08
    guiWaitVblank()
    controlRegister1 = 0x3b

    if (!leaveIrqDisabled) {
        guiIrqMask = savedI
    }
}
