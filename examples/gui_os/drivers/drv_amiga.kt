// examples/gui_os/drivers/drv_amiga.kt - Amiga/Atari ST Quadrature Mouse WMD1 driver
//
// Decodes Port 1 2-bit Gray-code quadrature signals (X on bits 1,3; Y on bits 0,2)
// with Port 1 Fire = LMB, POTX low (< 64) = RMB, plus Port 2 joystick fallback.

package wolin.gui.drv

import c64.cia.*
import wolin.gui.*

@section(".wmd_meta")
const val drvMeta: ubyte[10] = [
    0x4d, 0x44, 0x01, 0x01,          // 'M', 'D', abi=1, flags=1
    a'A', a'M', a'I', a'G', a'A', a' '
]

// 2-bit Gray-code transition table: index = (prev << 2) | cur -> -1, 0, +1.
private const val QUAD_DELTA: byte[16] = [
    0,  1, -1,  0,
   -1,  0,  0,  1,
    1,  0,  0, -1,
    0, -1,  1,  0
]

private var prevX: ubyte = 0
private var prevY: ubyte = 0
private var joyHold: ubyte = 0

private fun extractX(j1: ubyte): ubyte {
    val b0: ubyte = if ((j1 & 0x02) != 0) 1 else 0
    val b1: ubyte = if ((j1 & 0x08) != 0) 2 else 0
    return b0 | b1
}

private fun extractY(j1: ubyte): ubyte {
    val b0: ubyte = if ((j1 & 0x01) != 0) 1 else 0
    val b1: ubyte = if ((j1 & 0x04) != 0) 2 else 0
    return b0 | b1
}

fun drvInit() {
    val j1: ubyte = guiDrvInJoy1
    prevX = extractX(j1)
    prevY = extractY(j1)
    joyHold = 0
}

fun drvPoll() {
    val j1: ubyte = guiDrvInJoy1
    val curX: ubyte = extractX(j1)
    val curY: ubyte = extractY(j1)

    var dx: byte = QUAD_DELTA[(prevX shl 2) | curX] * 2
    var dy: byte = QUAD_DELTA[(prevY shl 2) | curY] * 2
    prevX = curX
    prevY = curY

    val joy2: ubyte = guiDrvInJoy2
    if ((joy2 & 0x0f) != 0) {
        if (joyHold < 255) joyHold++
        val step: byte = if (joyHold > 10) 4 else 2
        if ((joy2 & JoystickButton.LEFT) != 0) dx = dx - step
        if ((joy2 & JoystickButton.RIGHT) != 0) dx = dx + step
        if ((joy2 & JoystickButton.UP) != 0) dy = dy - step
        if ((joy2 & JoystickButton.DOWN) != 0) dy = dy + step
    } else {
        joyHold = 0
    }

    var buttons: ubyte = 0
    if ((j1 & JoystickButton.FIRE) != 0 || (joy2 & JoystickButton.FIRE) != 0) {
        buttons = buttons | GuiMod.LMB
    }
    if (guiDrvInPotX < 64) {
        buttons = buttons | GuiMod.RMB
    }

    guiDrvOutDx = dx
    guiDrvOutDy = dy
    guiDrvOutButtons = buttons
}
