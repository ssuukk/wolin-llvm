// examples/gui_os/drivers/drv_joy2.kt - Dedicated Port 2 Joystick WMD1 driver
//
// Smooth 3-tier acceleration (1 px -> 3 px -> 5 px) on Control Port 2.
// Port 2 Fire = LMB, Port 1 Fire = RMB.

package wolin.gui.drv

import c64.cia.*
import wolin.gui.*

@section(".wmd_meta")
const val drvMeta: ubyte[10] = [
    0x4d, 0x44, 0x01, 0x00,          // 'M', 'D', abi=1, flags=0
    a'J', a'O', a'Y', a'2', a' ', a' '
]

private var holdTicks: ubyte = 0

fun drvInit() {
    holdTicks = 0
}

fun drvPoll() {
    val joy2: ubyte = guiDrvInJoy2
    var dx: byte = 0
    var dy: byte = 0

    if ((joy2 & 0x0f) != 0) {
        if (holdTicks < 255) holdTicks++
        val step: byte = if (holdTicks > 18) 5 else if (holdTicks > 6) 3 else 1
        if ((joy2 & JoystickButton.LEFT) != 0) dx = dx - step
        if ((joy2 & JoystickButton.RIGHT) != 0) dx = dx + step
        if ((joy2 & JoystickButton.UP) != 0) dy = dy - step
        if ((joy2 & JoystickButton.DOWN) != 0) dy = dy + step
    } else {
        holdTicks = 0
    }

    var buttons: ubyte = 0
    if ((joy2 & JoystickButton.FIRE) != 0) {
        buttons = buttons | GuiMod.LMB
    }
    if ((guiDrvInJoy1 & JoystickButton.FIRE) != 0) {
        buttons = buttons | GuiMod.RMB
    }

    guiDrvOutDx = dx
    guiDrvOutDy = dy
    guiDrvOutButtons = buttons
}
