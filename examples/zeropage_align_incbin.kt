// zeropage_align_incbin.kt - @zeropage variables, @align(N) buffers & tables,
// @section placement, and incbin("...") binary asset inclusion.
//
// Build:
//   wolinc stdlib/c64/kernal.kt stdlib/c64/vic.kt stdlib/c64/cia.kt \
//       stdlib/wolin/screen.kt stdlib/wolin/mem.kt \
//       examples/zeropage_align_incbin.kt -o zeropage_align_incbin.prg

package demo.placement

import c64.vic.*
import wolin.*

// Placed in free C64 zero-page ($0022..$008F) by LLVM-MOS.
@zeropage
var frame: ubyte = 0
@zeropage
var phase: ubyte = 0

// 256-byte page-aligned LUT avoids +1 cycle page-crossing penalties on indexed reads.
@align(256)
const val Y_TABLE: ubyte[32] = [
    120, 128, 136, 143, 150, 155, 160, 163,
    164, 163, 160, 155, 150, 143, 136, 128,
    120, 112, 104,  97,  90,  85,  80,  77,
     76,  77,  80,  85,  90,  97, 104, 112
]

// 64-byte aligned buffer verified at runtime via addrOf.
@align(64)
var alignedBuffer: ubyte[64]

// Explicit section placement (raw ASCII section name).
@section(".rodata")
val previewHeader: ubyte[] = incbin("ball_sprite.bin", 0, 12)

// Binary sprite embedded directly at VIC-II block $C0 ($3000) via compact loop init.
const val SPRITE_ADDR: uword = 0x3000
const val SPRITE_BLOCK: ubyte = (SPRITE_ADDR / 64).toUbyte()
var sprite0Shape: ubyte[64]^0x3000 = incbin("ball_sprite.bin")
var sprite0Ptr: ubyte^0x07f8

fun main() {
    clearScreen()

    spriteEnable := SpriteMask.SPRITE0
    spriteColor0 = Color.YELLOW
    sprite0X = 160
    sprite0Y = Y_TABLE[0]
    sprite0Ptr = SPRITE_BLOCK // block 192 * 64 = $3000

    val zpAddr: uword = addrOf(frame)
    val lutAddr: uword = addrOf(Y_TABLE)
    val bufAddr: uword = addrOf(alignedBuffer)
    printAt(0, 0, "@ZEROPAGE + @ALIGN + INCBIN", Color.WHITE)
    printAt(2, 0, "ZP=${zpAddr} LUT=${lutAddr} BUF=${bufAddr}", Color.LIGHT_GREEN)
    printAt(3, 0, "HEADER[1]=${previewHeader[1]}", Color.CYAN)

    while (true) {
        // Wait for raster line 250.
        while (rasterCounter != 250) {}
        while (rasterCounter == 250) {}

        frame++
        if ((frame & 0x01) == 0) {
            phase = (phase + 1) & 31
            sprite0Y = Y_TABLE[phase]
        }
    }
}
