package wolin.gui

import c64.cia.*

// Shared Port 2 joystick direction mapping for resident WMD1 mouse drivers.
// Acceleration/polling stays in each driver; this converts held direction bits
// into a packed signed step: low byte = dx, high byte = dy.
fun joystickDelta(joy2: ubyte, step: byte): uword {
    var dx: byte = 0
    var dy: byte = 0
    if ((joy2 & JoystickButton.LEFT) != 0) dx = dx - step
    if ((joy2 & JoystickButton.RIGHT) != 0) dx = dx + step
    if ((joy2 & JoystickButton.UP) != 0) dy = dy - step
    if ((joy2 & JoystickButton.DOWN) != 0) dy = dy + step
    return uword(dy.toUbyte(), dx.toUbyte())
}
