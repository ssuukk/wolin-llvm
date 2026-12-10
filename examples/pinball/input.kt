package demo.pinball

import c64.cia.*

var leftFlipperHeld: bool = false
var rightFlipperHeld: bool = false
var plungerHeld: bool = false
var plungerJustReleased: bool = false
var nudgePressed: bool = false
var toggleEnginePressed: bool = false
var mutePressed: bool = false
var startPressed: bool = false

var prevPlungerHeld: bool = false
var prevNudgeDown: bool = false
var prevF1Down: bool = false
var prevMDown: bool = false
var prevReturnDown: bool = false

fun scanKeyCol(colMask: ubyte): ubyte {
    cia1PortADirection = 0xff
    cia1PortBDirection = 0x00
    cia1PortA = 0xff - colMask
    return 0xff - cia1PortB
}

fun initInput() {
    leftFlipperHeld = false
    rightFlipperHeld = false
    plungerHeld = false
    plungerJustReleased = false
    nudgePressed = false
    toggleEnginePressed = false
    mutePressed = false
    startPressed = false
    prevPlungerHeld = false
    prevNudgeDown = false
    prevF1Down = false
    prevMDown = false
    prevReturnDown = false
}

fun pollInput() {
    val col0: ubyte = scanKeyCol(0x01) // PA0: Return (PB1), F1 (PB4)
    val col1: ubyte = scanKeyCol(0x02) // PA1: Z (PB4), LShift (PB7)
    val col4: ubyte = scanKeyCol(0x10) // PA4: M (PB4)
    val col6: ubyte = scanKeyCol(0x40) // PA6: RShift (PB4), / (PB7)
    val col7: ubyte = scanKeyCol(0x80) // PA7: Space (PB4)
    cia1PortA = 0xff

    // Hold states
    leftFlipperHeld = ((col1 & 0x90) != 0)
    rightFlipperHeld = ((col6 & 0x90) != 0)

    val retDown: bool = (col0 & 0x02) != 0
    plungerHeld = retDown
    plungerJustReleased = prevPlungerHeld && !retDown
    prevPlungerHeld = retDown

    val f1Down: bool = (col0 & 0x10) != 0
    toggleEnginePressed = f1Down && !prevF1Down
    prevF1Down = f1Down

    val mDown: bool = (col4 & 0x10) != 0
    mutePressed = mDown && !prevMDown
    prevMDown = mDown

    val spaceDown: bool = (col7 & 0x10) != 0
    nudgePressed = spaceDown && !prevNudgeDown
    prevNudgeDown = spaceDown

    startPressed = (retDown && !prevReturnDown) || nudgePressed
    prevReturnDown = retDown
}
