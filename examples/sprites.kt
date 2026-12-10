// sprites.kt - a 1-color smiley (sprite 0) and a multicolor arrow
// (sprite 1) bouncing across the screen.
//
// VIC-II sprite format, verified against VICE's own memsprite viewer:
// a sprite is 16 rows of 3 bytes (B0 B1 B2), 64 bytes per sprite; the
// 64th byte of each block is ignored.
//   1-color rows:  B0 bit 7 = column 0 (leftmost) down to B0 bit 0 =
//                  column 7; B1 bit 7 = column 8 down to B1 bit 0 =
//                  column 15; B2 = 0.
//   multicolor rows: B0 and B1 hold four 2-bit color pairs each (eight
//                  2-pixel-wide pixels per row): 00 = transparent,
//                  01 -> $d025, 10 -> $d026, 11 -> $d027; B2 = 1 (the
//                  per-row multicolor flag).
//
// The sprite shapes are stored in static arrays at $02000 and $02040
// (free VIC-bank-0 RAM, clear of the loaded program).
// Sprite pointers ($07F8/$07F9) are set so the VIC-II reads directly
// from those arrays.
//
// Build:
//   java -cp "$(./gradlew -q printClasspath)" pl.qus.wolin.driver.MainKt \
//    stdlib/c64/kernal.kt stdlib/wolin/screen.kt stdlib/c64/vic.kt \
//    examples/sprites.kt -o examples/sprites.prg

package demo.sprites

import c64.vic.*
import wolin.*

var screen: ubyte[uword]^0x0400
var colorRam: ubyte[uword]^0xd800

// --- sprite 0: a 1-color smiley (face ON, eyes and mouth OFF) ---

// Sprite shape as a static array: 16 rows x 3 bytes (B0 B1 B2), declared
// with an array initialiser. Element i -> index i; the rest of the array
// stays zero. Binary constants, three bytes per row.
var smiley: ubyte[ubyte]^0x2000 = [
    0b00000000, 0b00000000, 0b00000000,
    0b00001111, 0b11110000, 0b00000000,
    0b00111111, 0b11111100, 0b00000000,
    0b01111111, 0b11111110, 0b00000000,
    0b01111111, 0b11111110, 0b00000000,
    0b01110011, 0b11001110, 0b00000000,
    0b01110011, 0b11001110, 0b00000000,
    0b01111111, 0b11111110, 0b00000000,
    0b01111111, 0b11111110, 0b00000000,
    0b01111000, 0b00011110, 0b00000000,
    0b01110000, 0b00001110, 0b00000000,
    0b01100000, 0b00000110, 0b00000000,
    0b00110000, 0b00001100, 0b00000000,
    0b00111111, 0b11111100, 0b00000000,
    0b00001111, 0b11110000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000
]

// --- sprite 1: multicolor arrow (pink shaft, yellow head) ---

// Arrow shape: 16 rows x 3 bytes (B0 B1 B2); B2 is the multicolor row
// flag (1 here, so B0/B1 carry 2-bit color pairs).
var arrow: ubyte[ubyte]^0x2040 = [
    0b00000000, 0b00000000, 0b00000001,
    0b00000000, 0b00000000, 0b00000001,
    0b00000000, 0b00001100, 0b00000001,
    0b01010000, 0b00111100, 0b00000001,
    0b01010000, 0b11111100, 0b00000001,
    0b01010000, 0b11111111, 0b00000001,
    0b01010000, 0b11111111, 0b00000001,
    0b01010000, 0b11111111, 0b00000001,
    0b01010000, 0b11111100, 0b00000001,
    0b01010000, 0b00111100, 0b00000001,
    0b01010000, 0b00001100, 0b00000001,
    0b01010000, 0b00000000, 0b00000001,
    0b01010000, 0b00000000, 0b00000001,
    0b00000000, 0b00000000, 0b00000001,
    0b00000000, 0b00000000, 0b00000001,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
0b00000000, 0b00000000, 0b00000000,
    0b00000000, 0b00000000, 0b00000001
]

const val SPRITE0_ADDR: uword = 0x2000
const val SPRITE0_BLOCK: ubyte = (SPRITE0_ADDR / 64).toUbyte()
const val SPRITE1_BLOCK: ubyte = SPRITE0_BLOCK + 1

fun main() {
    // Set sprite pointers. The VIC-II reads 8 pointer bytes from the
    // 8 bytes after the 1000-byte screen matrix. With screen base
    // $0400, the pointers are at $07F8-$07FF. Each pointer is a block
    // number; data address = block * 64 within the current VIC bank.
    //   block 0x80 -> $2000 (sprite 0: smiley)
    //   block 0x81 -> $2040 (sprite 1: arrow)
    screen[0x3F8] = SPRITE0_BLOCK
    screen[0x3F9] = SPRITE1_BLOCK

    clearScreen()
    printAt(16, 0, "SPRITE 0: 1-COLOR SMILEY", Color.YELLOW)
    printAt(20, 0, "SPRITE 1: MULTICOLOR ARROW", Color.YELLOW)

    borderColor = Color.WHITE
    backgroundColor0 = Color.RED
    backgroundColor1 = Color.CYAN
    backgroundColor2 = Color.PINK
    backgroundColor3 = Color.GREEN // the arrow shaft color: pair 01 -> $d025 (pink)
    multicolorBackground1 = Color.YELLOW // the arrow head color: pair 11 -> $d027

    spriteColor0 = Color.YELLOW // the smiley: yellow
    spriteEnable = SpriteMask.SPRITE0 | SpriteMask.SPRITE1 // sprites 0 and 1
    spriteMulticolor = SpriteMask.SPRITE1 // bit 1: sprite 1 in multicolor
    sprite0X = 100
    sprite0Y = 100
    sprite1X = 200
    sprite1Y = 200
}
