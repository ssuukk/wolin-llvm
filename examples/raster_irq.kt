package pl.qus.wolin

// raster interrupt colour band taken from:
// https://gist.github.com/bremensaki/8f33cd7d67b78377881c7eb7147c0f32

import c64.vic.*
import c64.cia.*

const val IRQ_MASK: ubyte = 0xff
const val SPRITE0_ADDR: uword = 0x3000
const val SPRITE0_BLOCK: ubyte = (SPRITE0_ADDR / 64).toUbyte()

var interruptRoutineVector: uword^0x314 // this is C64 raster interrupt vector
var maskInterrupts: bool^CPU.I

// Sprite 0 pointer ($07F8): block 192 -> data at 192 * 64 = $3000, where
// sprite0Shape below is initialised.
var sprite0Pointer: ubyte^2040

var sprite0Shape: ubyte[ubyte]^SPRITE0_ADDR = [
    0b00000000, 0b11111110, 0b00000000,
    0b00000011, 0b11111111, 0b10000000,
    0b00000111, 0b11111111, 0b11000000,
    0b00000111, 0b11001111, 0b11000000,
    0b00001111, 0b10110011, 0b11100000,
    0b00001111, 0b10111111, 0b11100000,
    0b00001111, 0b10110011, 0b11100000,
    0b00000111, 0b11001111, 0b11000000,
    0b00000111, 0b11111111, 0b11000000,
    0b00000111, 0b11111111, 0b11000000,
    0b00000101, 0b11111111, 0b01000000,
    0b00000010, 0b11111110, 0b10000000,
    0b00000010, 0b01111100, 0b10000000,
    0b00000001, 0b00111001, 0b00000000,
    0b00000001, 0b00111001, 0b00000000,
    0b00000000, 0b10010010, 0b00000000,
    0b00000000, 0b10010010, 0b00000000,
    0b00000000, 0b01111100, 0b00000000,
    0b00000000, 0b01111100, 0b00000000,
    0b00000000, 0b01111100, 0b00000000,
    0b00000000, 0b00111000, 0b00000000
]

fun onRasterGoto(line: ubyte, proc: uword) {
    interruptRoutineVector = proc
    // The compare line is 8-bit: clear RST8 ($d011 bit 7). Reading $d011
    // returns the current raster bit 8, so an OR-style update after line 255
    // would otherwise latch a compare line of 256+ and stop raster IRQs.
    controlRegister1 .= Control1.RST8
    rasterCounter = line
}

fun prepareSprite() {
    spriteEnable := SpriteMask.SPRITE0
    spriteXExpansion := SpriteMask.SPRITE0
    spriteYExpansion := SpriteMask.SPRITE0
    sprite0X = 100
    sprite0Y = 30
    spriteColor0 = Color.BLACK // black, like the source balloon
    sprite0Pointer = SPRITE0_BLOCK // block 0xC0 -> sprite 0 shape at $3000
}

fun openBorder() {
    interruptEnable := InterruptSource.RASTER // Enable raster interrupts
    controlRegister1 .= Control1.RST8 // High bit of raster line cleared, we're only working within single byte ranges
    onRasterGoto(0xf9, bottomRoutine)
}


// at F9 run bottom routine
interrupt fun bottomRoutine() {
    controlRegister1 .= Control1.RSEL // 24 rows
    onRasterGoto(0xff, topRoutine)
    interruptStatus = IRQ_MASK // at line ff set to 25 rows
    return@0xea31
}

// at 255 run border routine
interrupt fun topRoutine() {
    controlRegister1 := Control1.RSEL // 25 rows
    onRasterGoto(140, backgroundToWhite)
    interruptStatus = IRQ_MASK
    return@0xea31
}

// at 140 set background to white
interrupt fun backgroundToWhite() {
    onRasterGoto(160, backgroundToBlue)
    borderColor = Color.WHITE
    backgroundColor0 = Color.WHITE
    interruptStatus = IRQ_MASK
    return@0xea31
}

// at 160 set background to blue
interrupt fun backgroundToBlue() {
    onRasterGoto(0xf9, bottomRoutine)
    borderColor = Color.BLUE
    backgroundColor0 = Color.BLUE
    interruptStatus = IRQ_MASK // a 1 clears the flag, so write them all
    return@0xea31
}


/*********************************************************
* Main function
**********************************************************/

fun main() {
    maskInterrupts = true // Suspend interrupts during init
    cia1InterruptControl = CiaInterruptSource.ALL // bit 7 clear, so every source is disabled

    prepareSprite()
    openBorder()

    maskInterrupts = false

    do { } while (true)

}
