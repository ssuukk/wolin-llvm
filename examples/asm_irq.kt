// asm_irq.kt - cycle-tight naked raster interrupt handler and inline 6502
// assembly using nop() and asm(...) with raw ASCII & literal $hex operands.
//
// Build:
//   wolinc stdlib/c64/kernal.kt stdlib/c64/vic.kt stdlib/c64/cia.kt \
//       stdlib/wolin/screen.kt stdlib/wolin/mem.kt \
//       examples/asm_irq.kt -o asm_irq.prg

package demo.asmirq

import c64.vic.*
import c64.cia.*
import wolin.*

var maskInterrupts: bool^CPU.I
var hwIrqVector: uword^0xfffe

// Cycle-exact naked interrupt handler: no LLVM register prologue/epilogue.
// Saves and restores only the registers touched inside the handler before `rti`.
naked interrupt fun rasterBandIrq() {
    asm("pha")
    asm("lda #$0e\nsta $d020\nsta $d021")
    nop()
    nop()
    nop()
    nop()
    asm("lda #$06\nsta $d020\nsta $d021")
    asm("lda #$ff\nsta $d019")
    asm("pla")
}

fun setupHardwareRasterIrq() {
    maskInterrupts = true

    // Bank out BASIC + KERNAL ROMs ($01 = $35) so $FFFE points to RAM.
    poke(0x0001, 0x35)

    // Silence CIA timer interrupts so only VIC raster IRQs fire.
    cia1InterruptControl = 0x7f
    cia2InterruptControl = 0x7f
    val ack1: ubyte = cia1InterruptControl
    val ack2: ubyte = cia2InterruptControl

    // Fire on raster line 140.
    controlRegister1 .= Control1.RST8
    rasterCounter = 140
    interruptStatus = 0xff
    interruptEnable := InterruptSource.RASTER

    hwIrqVector = rasterBandIrq
    maskInterrupts = false
}

fun main() {
    clearScreen()
    println("NAKED IRQ + INLINE ASM DEMO")
    setupHardwareRasterIrq()
    while (true) {
        nop()
    }
}
