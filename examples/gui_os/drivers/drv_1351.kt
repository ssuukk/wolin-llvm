// examples/gui_os/drivers/drv_1351.kt - Default WMD1 mouse driver (Commodore 1351 + Port 2 joystick)
//
// Compiled with `--os-gui-drv` into the fixed 768-byte resident slot ($5D00-$5FFF).
// Reads settled SID POTX/POTY ($02E2/$02E3) with +/-1 LSB deadzone plus Port 1
// mouse buttons ($02DC) and Port 2 joystick fallback ($02DD) with 2-speed acceleration.

package wolin.gui.drv

import c64.cia.*
import wolin.gui.*

@section(".wmd_meta")
const val drvMeta: ubyte[10] = [
    0x4d, 0x44, 0x01, 0x01,          // 'M', 'D', abi=1, flags=1 (keep Port 1 paddle select)
    a'1', a'3', a'5', a'1', a' ', a' '
]

private var prevPotX: ubyte = 0
private var prevPotY: ubyte = 0
private var mouseDetected: bool = false
private var joyHoldTicks: ubyte = 0

fun drvInit() {
    prevPotX = guiDrvInPotX
    prevPotY = guiDrvInPotY
    mouseDetected = (prevPotX != 0xff || prevPotY != 0xff)
    joyHoldTicks = 0
}

fun drvPoll() {
    val potX: ubyte = guiDrvInPotX
    val potY: ubyte = guiDrvInPotY
    var dx: word = 0
    var dy: word = 0

    if (!mouseDetected && (potX != 0xff || potY != 0xff)) {
        mouseDetected = true
        prevPotX = potX
        prevPotY = potY
    } else if (mouseDetected) {
        val dx7: ubyte = (potX - prevPotX) & 0x7f
        val dy7: ubyte = (prevPotY - potY) & 0x7f
        val sdx: word = if (dx7 < 64) dx7.toWord() else (dx7.toWord() - 128)
        val sdy: word = if (dy7 < 64) dy7.toWord() else (dy7.toWord() - 128)
        if (sdx > 1 || sdx < -1) {
            dx = sdx
            prevPotX = potX
        }
        if (sdy > 1 || sdy < -1) {
            dy = sdy
            prevPotY = potY
        }
    }

    val joy2: ubyte = guiDrvInJoy2
    if ((joy2 & 0x0f) != 0) {
        if (joyHoldTicks < 255) joyHoldTicks++
        val step: word = if (joyHoldTicks > 10) 4 else 2
        if ((joy2 & JoystickButton.LEFT) != 0) dx = dx - step
        if ((joy2 & JoystickButton.RIGHT) != 0) dx = dx + step
        if ((joy2 & JoystickButton.UP) != 0) dy = dy - step
        if ((joy2 & JoystickButton.DOWN) != 0) dy = dy + step
    } else {
        joyHoldTicks = 0
    }

    if (dx > 127) dx = 127
    if (dx < -127) dx = -127
    if (dy > 127) dy = 127
    if (dy < -127) dy = -127

    var buttons: ubyte = 0
    val joy1: ubyte = guiDrvInJoy1
    if ((joy1 & JoystickButton.FIRE) != 0 || (joy2 & JoystickButton.FIRE) != 0) {
        buttons = buttons | GuiMod.LMB
    }
    if ((joy1 & JoystickButton.UP) != 0) {
        buttons = buttons | GuiMod.RMB
    }

    guiDrvOutDx = dx.toByte()
    guiDrvOutDy = dy.toByte()
    guiDrvOutButtons = buttons
}
