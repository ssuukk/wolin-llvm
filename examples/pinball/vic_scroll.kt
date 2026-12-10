package demo.pinball

import c64.vic.*
import c64.cia.*
import c64.reu.*
import wolin.poke

const val REU_SCR_BASE: udword = 0x001000
const val REU_META_BASE: udword = 0x002000
const val REU_PROBE_ADDR: udword = 0x003000

var reuAvailable: bool = false
volatile var reuProbeWord: uword = 0

const val MAX_SCROLL_Y: word = 456
const val MAX_SCROLL_STEP: word = 9
const val CAM_MARGIN_TOP: word = 36
const val CAM_MARGIN_BOT: word = 148
const val SCREEN_WINDOW_BYTES: uword = 920 // 23 visible rows x 40 cols

const val HUD_Y: ubyte = 255

// VIC Bank 2 fixed windows ($B000 screen, $B3F8 sprite pointers, $D800 Color RAM)
var screenRam: ubyte[uword, 1000]^0xb000
var spritePtrs: ubyte[8]^0xb3f8
var colorRam: ubyte[uword, 1000]^0xd800

var hwNmiVector: uword^0xfffa
var hwIrqVector: uword^0xfffe
var cpuIrqMask: bool^CPU.I

// Shared @zeropage camera, projection, and hardware collision latch
@zeropage volatile var scrollY: word = 0
@zeropage volatile var prevCoarseRow: ubyte = 255
@zeropage volatile var fineY: ubyte = 7
@zeropage volatile var fineX: ubyte = 4
@zeropage volatile var shakeX: byte = 0
@zeropage volatile var shakeY: byte = 0
@zeropage volatile var shakeTimer: ubyte = 0

@zeropage volatile var ballScreenX: uword = 160
@zeropage volatile var ballScreenY: ubyte = 140
@zeropage volatile var collidedLatch: bool = false
@zeropage volatile var forceScreenCopy: bool = true
@zeropage volatile var frameTick: bool = false
@zeropage volatile var irqReady: bool = false

// Staged next-frame camera/scroll values computed during active display,
// then committed & copied immediately at bottom-border opening (line 249).
var pendingScrollY: word = 456
var pendingCoarseRow: ubyte = 57
var pendingFineY: ubyte = 7
var pendingFineX: ubyte = 2
var pendingBallScreenX: uword = 316
var pendingBallScreenY: ubyte = 180
var pendingCopyNeeded: bool = true

// HUD sprite mirror buffers (populated by hud_sprites.kt, applied in IRQ line 249)
@zeropage volatile var hudSpritePtrs: ubyte[8]
@zeropage volatile var hudSpriteColors: ubyte[8]
@zeropage volatile var hudSpriteXLo: ubyte[8]
@zeropage volatile var hudSpriteXHi: ubyte = 0

interrupt fun dummyNmi() {
}

inline fun onRasterGoto(line: ubyte, proc: uword) {
    hwIrqVector = proc
    controlRegister1 .= Control1.RST8
    rasterCounter = line
}

fun initScrollSystem() {
    scrollY = 456
    prevCoarseRow = 255
    fineY = 7
    fineX = 4
    shakeX = 0
    shakeY = 0
    shakeTimer = 0
    forceScreenCopy = true
    collidedLatch = false

    // Switch VIC-II to Bank 2 ($8000-$BFFF): bits 0..1 = %01
    cia2PortADirection := 0x03
    cia2PortA = (cia2PortA & 0xfc) | 0x01

    // Charset base and screen base inside VIC bank 2
    screenAddressHigh = 0xce

    // Clear all 25 rows of Screen & Color RAM once (bottom rows 23..24 remain clean black/empty)
    var i: uword = 0
    while (i < 1000) {
        screenRam[i] = CH_EMPTY
        colorRam[i] = Color.BLACK
        i = i + 1
    }

    // Center-crop 38 columns cleanly around XSCROLL = 2
    controlRegister2 = 2
    controlRegister1 = 0x17
}

fun initReuPlayfield() {
    reuProbeWord = 0x5aa5
    swapOut(addrOf(reuProbeWord), REU_PROBE_ADDR, 2)
    reuProbeWord = 0x0000
    swapIn(addrOf(reuProbeWord), REU_PROBE_ADDR, 2)
    reuAvailable = (reuProbeWord == 0x5aa5)
    if (reuAvailable) {
        // Stash full 40x80 screen ($E000) & meta/color ($EC80) tables into REU Bank 0
        swapOut(0xe000, REU_SCR_BASE, 3200)
        swapOut(0xec80, REU_META_BASE, 3200)
    }
}

fun copyPlayfieldWindow(coarseRow: ubyte) {
    val off: uword = coarseRow.toUword() * TABLE_COLS
    if (reuAvailable) {
        // 1-cycle/byte REU DMA: 920+920 bytes = ~29 scanlines, finishes cleanly inside bottom border
        val reuOff: udword = off.toUdword()
        swapIn(0xb000, REU_SCR_BASE + reuOff, SCREEN_WINDOW_BYTES)
        swapIn(0xd800, REU_META_BASE + reuOff, SCREEN_WINDOW_BYTES)
        return
    }
    val sAddr: uword = 0xe000 + off
    val mAddr: uword = 0xec80 + off
    // Free C64 user ZP pointers $FB/$FC (screen src) and $FD/$FE (meta/color src)
    poke(0xfb, sAddr.lo)
    poke(0xfc, sAddr.hi)
    poke(0xfd, mAddr.lo)
    poke(0xfe, mAddr.hi)
    // 3-stage top-to-bottom 115-byte chunk copy (dex; bpl saves cpx #$ff & keeps top rows ahead of raster beam)
    // Stage 1: bytes 0..229 (rows 0..5)
    asm("lda $fb\nsta 1f+1\nlda $fc\nsta 1f+2\nclc\nlda $fb\nadc #$73\nsta 2f+1\nlda $fc\nadc #$00\nsta 2f+2\nlda $fd\nsta 3f+1\nlda $fe\nsta 3f+2\nclc\nlda $fd\nadc #$73\nsta 4f+1\nlda $fe\nadc #$00\nsta 4f+2\nldx #$72\n9:\n1:\nlda $e000,x\nsta $b000,x\n2:\nlda $e000,x\nsta $b073,x\n3:\nlda $ec80,x\nsta $d800,x\n4:\nlda $ec80,x\nsta $d873,x\ndex\nbpl 9b")
    // Stage 2: bytes 230..459 (rows 6..11)
    asm("clc\nlda $fb\nadc #$e6\nsta 1f+1\nlda $fc\nadc #$00\nsta 1f+2\nclc\nlda $fb\nadc #$59\nsta 2f+1\nlda $fc\nadc #$01\nsta 2f+2\nclc\nlda $fd\nadc #$e6\nsta 3f+1\nlda $fe\nadc #$00\nsta 3f+2\nclc\nlda $fd\nadc #$59\nsta 4f+1\nlda $fe\nadc #$01\nsta 4f+2\nldx #$72\n9:\n1:\nlda $e000,x\nsta $b0e6,x\n2:\nlda $e000,x\nsta $b159,x\n3:\nlda $ec80,x\nsta $d8e6,x\n4:\nlda $ec80,x\nsta $d959,x\ndex\nbpl 9b")
    // Stage 3: bytes 460..919 (rows 12..22)
    asm("clc\nlda $fb\nadc #$cc\nsta 1f+1\nlda $fc\nadc #$01\nsta 1f+2\nclc\nlda $fb\nadc #$3f\nsta 2f+1\nlda $fc\nadc #$02\nsta 2f+2\nclc\nlda $fb\nadc #$b2\nsta 3f+1\nlda $fc\nadc #$02\nsta 3f+2\nclc\nlda $fb\nadc #$25\nsta 4f+1\nlda $fc\nadc #$03\nsta 4f+2\nclc\nlda $fd\nadc #$cc\nsta 5f+1\nlda $fe\nadc #$01\nsta 5f+2\nclc\nlda $fd\nadc #$3f\nsta 6f+1\nlda $fe\nadc #$02\nsta 6f+2\nclc\nlda $fd\nadc #$b2\nsta 7f+1\nlda $fe\nadc #$02\nsta 7f+2\nclc\nlda $fd\nadc #$25\nsta 8f+1\nlda $fe\nadc #$03\nsta 8f+2\nldx #$72\n9:\n1:\nlda $e000,x\nsta $b1cc,x\n2:\nlda $e000,x\nsta $b23f,x\n3:\nlda $e000,x\nsta $b2b2,x\n4:\nlda $e000,x\nsta $b325,x\n5:\nlda $ec80,x\nsta $d9cc,x\n6:\nlda $ec80,x\nsta $da3f,x\n7:\nlda $ec80,x\nsta $dab2,x\n8:\nlda $ec80,x\nsta $db25,x\ndex\nbpl 9b")
}

fun triggerNudgeShake() {
    shakeTimer = 10
    shakeX = 3
    shakeY = -3
}

fun stepShake() {
    if (shakeTimer == 0) {
        shakeX = 0
        shakeY = 0
        return
    }
    shakeTimer = shakeTimer - 1
    val phase: ubyte = shakeTimer & 3
    if (phase == 0) {
        shakeX = 0
        shakeY = 0
    } else if (phase == 1) {
        shakeX = -3
        shakeY = 2
    } else if (phase == 2) {
        shakeX = 3
        shakeY = -2
    } else {
        shakeX = -2
        shakeY = 1
    }
}

fun snapCameraToBall(ballX_px: uword, ballY_px: uword) {
    var cam: word = ballY_px.toWord() - 92
    if (cam < 0) cam = 0
    if (cam > MAX_SCROLL_Y) cam = MAX_SCROLL_Y
    scrollY = cam
    forceScreenCopy = true
    prepareCameraAndScroll(ballX_px, ballY_px)
    if (!irqReady) {
        commitPendingScrollAndCopy()
    }
}

fun prepareCameraAndScroll(ballX_px: uword, ballY_px: uword) {
    val by: word = ballY_px.toWord()
    var target: word = by - 92
    if (target < 0) target = 0
    if (target > MAX_SCROLL_Y) target = MAX_SCROLL_Y

    var cam: word = scrollY
    var diff: word = target - cam
    if (diff > MAX_SCROLL_STEP) diff = MAX_SCROLL_STEP
    if (diff < -MAX_SCROLL_STEP) diff = -MAX_SCROLL_STEP
    cam = cam + diff

    // Hard margin clamp so fast shots never exit the visible viewport before camera catches up
    var relY: word = by - cam
    if (relY < CAM_MARGIN_TOP) {
        cam = by - CAM_MARGIN_TOP
    } else if (relY > CAM_MARGIN_BOT) {
        cam = by - CAM_MARGIN_BOT
    }
    if (cam < 0) cam = 0
    if (cam > MAX_SCROLL_Y) cam = MAX_SCROLL_Y

    // Apply bounded nudge shake to final projection
    var effScrollY: word = cam + shakeY.toWord()
    if (effScrollY < 0) effScrollY = 0
    if (effScrollY > MAX_SCROLL_Y) effScrollY = MAX_SCROLL_Y

    val effU: uword = effScrollY.toUword()
    val coarse: ubyte = (effU shr 3).toUbyte()
    val nextFineY: ubyte = 7 - (effU.lo & 7)

    var fx: byte = 2 + shakeX
    if (fx < 0) fx = 0
    if (fx > 7) fx = 7
    val nextFineX: ubyte = fx.toUbyte()

    val nextBallX: uword = 18 + ballX_px + nextFineX.toUword()
    var sy: word = 48 + by - effScrollY
    if (sy < 50) sy = 50
    if (sy > 232) sy = 232
    val nextBallY: ubyte = sy.toUbyte()

    pendingScrollY = cam
    pendingCoarseRow = coarse
    pendingFineY = nextFineY
    pendingFineX = nextFineX
    pendingBallScreenX = nextBallX
    pendingBallScreenY = nextBallY
    pendingCopyNeeded = (forceScreenCopy || coarse != prevCoarseRow)
}

fun commitPendingScrollAndCopy() {
    // Publish fine scroll & ball sprite coords FIRST so irqTopPlayfield (line 40)
    // stays 100% matched to the incoming top-to-bottom playfield copy.
    cpuIrqMask = true
    scrollY = pendingScrollY
    fineY = pendingFineY
    fineX = pendingFineX
    ballScreenX = pendingBallScreenX
    ballScreenY = pendingBallScreenY
    val doCopy: bool = pendingCopyNeeded
    val nextCoarse: ubyte = pendingCoarseRow
    prevCoarseRow = nextCoarse
    forceScreenCopy = false
    pendingCopyNeeded = false
    if (irqReady) cpuIrqMask = false

    if (doCopy) {
        copyPlayfieldWindow(nextCoarse)
    }
}

inline fun applyBallSpriteToVic() {
    spriteEnable = SpriteMask.SPRITE0
    spritePtrs[0] = BALL_SPRITE_BLOCK
    spriteColor0 = Color.WHITE
    sprite0X = ballScreenX.lo
    if (ballScreenX > 255) {
        spriteXHigh = SpriteMask.SPRITE0
    } else {
        spriteXHigh = 0
    }
    sprite0Y = ballScreenY
}

inline fun applyHudSpritesToVic() {
    sprite0Y = HUD_Y
    sprite1Y = HUD_Y
    sprite2Y = HUD_Y
    sprite3Y = HUD_Y
    sprite4Y = HUD_Y
    sprite5Y = HUD_Y
    sprite6Y = HUD_Y
    sprite7Y = HUD_Y

    sprite0X = hudSpriteXLo[0]
    sprite1X = hudSpriteXLo[1]
    sprite2X = hudSpriteXLo[2]
    sprite3X = hudSpriteXLo[3]
    sprite4X = hudSpriteXLo[4]
    sprite5X = hudSpriteXLo[5]
    sprite6X = hudSpriteXLo[6]
    sprite7X = hudSpriteXLo[7]
    spriteXHigh = hudSpriteXHi

    spriteColor0 = hudSpriteColors[0]
    spriteColor1 = hudSpriteColors[1]
    spriteColor2 = hudSpriteColors[2]
    spriteColor3 = hudSpriteColors[3]
    spriteColor4 = hudSpriteColors[4]
    spriteColor5 = hudSpriteColors[5]
    spriteColor6 = hudSpriteColors[6]
    spriteColor7 = hudSpriteColors[7]

    spritePtrs[0] = hudSpritePtrs[0]
    spritePtrs[1] = hudSpritePtrs[1]
    spritePtrs[2] = hudSpritePtrs[2]
    spritePtrs[3] = hudSpritePtrs[3]
    spritePtrs[4] = hudSpritePtrs[4]
    spritePtrs[5] = hudSpritePtrs[5]
    spritePtrs[6] = hudSpritePtrs[6]
    spritePtrs[7] = hudSpritePtrs[7]

    spriteEnable = SpriteMask.ALL
}

// Stage 1 (line 40): Playfield 24-row / 38-col smooth scroll + ball sprite
interrupt fun irqTopPlayfield() {
    controlRegister1 = 0x10 | fineY
    controlRegister2 = fineX
    applyBallSpriteToVic()
    onRasterGoto(245, irqPreBottomBorder)
    interruptStatus = 0xff
}

// Stage 2 (line 245): Switch RSEL=1 before line 247 so bottom border won't close; latch $D01F
interrupt fun irqPreBottomBorder() {
    controlRegister1 := Control1.RSEL
    collidedLatch = (spriteBackgroundCollision & SpriteMask.SPRITE0) != 0
    onRasterGoto(249, irqBottomBorder)
    interruptStatus = 0xff
}

// Stage 3 (line 249 / 0xF9): Clear RSEL=0 before line 251 -> open bottom border + HUD + signal main frame step
interrupt fun irqBottomBorder() {
    controlRegister1 .= Control1.RSEL
    applyHudSpritesToVic()
    frameTick = true
    onRasterGoto(40, irqTopPlayfield)
    interruptStatus = 0xff
}

fun setupRasterIrq() {
    cpuIrqMask = true

    // Bank out BASIC + KERNAL ROMs ($01 = $35) while keeping I/O ($D000-$DFFF) mapped
    poke(0x0001, 0x35)
    hwNmiVector = dummyNmi

    cia1InterruptControl = CiaInterruptSource.ALL
    cia2InterruptControl = CiaInterruptSource.ALL
    val ack1: ubyte = cia1InterruptControl
    val ack2: ubyte = cia2InterruptControl

    interruptEnable = InterruptSource.RASTER
    onRasterGoto(40, irqTopPlayfield)
    interruptStatus = 0xff

    irqReady = true
    cpuIrqMask = false
}
