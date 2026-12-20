package wolin.gui

import c64.cia.*
import c64.sid.*
import wolin.os.*

// 50 Hz resident Input Driver for no-KERNAL Wolin GUI OS.
//
// Scans:
//   1. Commodore 1351 proportional mouse on Control Port 1 (SID $D419/$D41A
//      POTX/POTY + CIA1 Port B buttons), with Control Port 2 joystick fallback.
//   2. CIA1 8x8 keyboard matrix ($DC00/$DC01) with Port 1 button masking,
//      Shift/Ctrl/C= modifier decoding, debounce, and key-repeat.
//
// Updates the hardware sprite cursor immediately at 50 Hz (zero lag even when
// a .wproc app is busy or swapping) and posts raw GuiEvents into
// `guiServerInputQueue`.

const val INPUT_REPEAT_DELAY: ubyte = 20   // ~400 ms at 50 Hz
const val INPUT_REPEAT_RATE: ubyte = 4     // ~80 ms repeat interval

// CIA1 8x8 keyboard matrix tables indexed by (col * 8 + row).
// Modifier positions (LShift=15, RShift=52, Ctrl=58, C==61) store 0.
private const val KBD_UNSHIFTED: ubyte[64] = [
    // col 0: DEL, RET, CRSR-R, F7, F1, F3, F5, CRSR-D
    0x08, 0x0d, 0x83, 0x88, 0x85, 0x86, 0x87, 0x81,
    // col 1: 3, w, a, 4, z, s, e, LSHIFT
    0x33, 0x77, 0x61, 0x34, 0x7a, 0x73, 0x65, 0x00,
    // col 2: 5, r, d, 6, c, f, t, x
    0x35, 0x72, 0x64, 0x36, 0x63, 0x66, 0x74, 0x78,
    // col 3: 7, y, g, 8, b, h, u, v
    0x37, 0x79, 0x67, 0x38, 0x62, 0x68, 0x75, 0x76,
    // col 4: 9, i, j, 0, m, k, o, n
    0x39, 0x69, 0x6a, 0x30, 0x6d, 0x6b, 0x6f, 0x6e,
    // col 5: +, p, l, -, ., :, @, ,
    0x2b, 0x70, 0x6c, 0x2d, 0x2e, 0x3a, 0x40, 0x2c,
    // col 6: \, *, ;, HOME, RSHIFT, =, ^, /
    0x5c, 0x2a, 0x3b, 0x84, 0x00, 0x3d, 0x5e, 0x2f,
    // col 7: 1, _(left-arrow, PETSCII/ASCII 0x5F), CTRL, 2, SPACE, C=, q, ESC(RUN/STOP)
    0x31, 0x5f, 0x00, 0x32, 0x20, 0x00, 0x71, 0x1b
]

private const val KBD_SHIFTED: ubyte[64] = [
    // col 0: DEL, RET, CRSR-L, F7, F1, F3, F5, CRSR-U
    0x08, 0x0d, 0x82, 0x88, 0x85, 0x86, 0x87, 0x80,
    // col 1: #, W, A, $, Z, S, E, LSHIFT
    0x23, 0x57, 0x41, 0x24, 0x5a, 0x53, 0x45, 0x00,
    // col 2: %, R, D, &, C, F, T, X
    0x25, 0x52, 0x44, 0x26, 0x43, 0x46, 0x54, 0x58,
    // col 3: ', Y, G, (, B, H, U, V
    0x27, 0x59, 0x47, 0x28, 0x42, 0x48, 0x55, 0x56,
    // col 4: ), I, J, 0, M, K, O, N
    0x29, 0x49, 0x4a, 0x30, 0x4d, 0x4b, 0x4f, 0x4e,
    // col 5: +, P, L, _, >, [, {, <
    0x2b, 0x50, 0x4c, 0x5f, 0x3e, 0x5b, 0x7b, 0x3c,
    // col 6: |, }, ], HOME, RSHIFT, =, ~, ?
    0x7c, 0x7d, 0x5d, 0x84, 0x00, 0x3d, 0x7e, 0x3f,
    // col 7: !, ~, CTRL, ", SPACE, C=, Q, ESC
    0x21, 0x7e, 0x00, 0x22, 0x20, 0x00, 0x51, 0x1b
]

// Compact C= (Commodore) override table for CIA1 matrix indices 43..57 (15 B):
//   43 '-' -> '_', 45 ':' -> '{', 46 '@' -> '`', 48 '£' -> '|',
//   49 '*' -> '}', 50 ';' -> '}', 54 '↑' -> '~', 57 '←' -> '`'.
// Index 24 ('7'/'\'') also maps to '`' with C=.
private const val KBD_CBM_PUNCT: ubyte[15] = [
    0x5f, 0x00, 0x7b, 0x60, 0x00, 0x7c, 0x7d, 0x7d,
    0x00, 0x00, 0x00, 0x7e, 0x00, 0x00, 0x60
]

// Decode a CIA1 matrix index (0..63) with modifier bits (GuiMod.SHIFT / GuiMod.CBM)
// into a full printable ASCII character (0x20..0x7E) or GuiKey control code.
fun guiKbdDecode(idx: ubyte, mods: ubyte): ubyte {
    if ((mods & GuiMod.CBM) != 0) {
        if (idx == 24) return 0x60
        if (idx >= 43 && idx <= 57) {
            val c: ubyte = KBD_CBM_PUNCT[idx - 43]
            if (c != 0) return c
        }
    }
    if ((mods & GuiMod.SHIFT) != 0) return KBD_SHIFTED[idx]
    return KBD_UNSHIFTED[idx]
}

private const val COL_MASK: ubyte[8] = [0xfe, 0xfd, 0xfb, 0xf7, 0xef, 0xdf, 0xbf, 0x7f]
private const val ROW_BIT: ubyte[8] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80]

// --- Driver state ---

@section(".bss") internal var inPrevPotX: ubyte = 0
@section(".bss") internal var inPrevPotY: ubyte = 0
@section(".bss") internal var inMouseDetected: bool = false
@section(".bss") internal var inPrevButtons: ubyte = 0
@section(".bss") internal var inJoyHoldTicks: ubyte = 0
@section(".bss") internal var inLastKeyCode: ubyte = 0
@section(".bss") internal var inLastKeyChar: ubyte = 0
@section(".bss") internal var inRepeatTimer: ubyte = 0
@section(".bss") internal var inCurrentMods: ubyte = 0

fun guiInputInit() {
    guiEnsureEventsInit()
    guiCursorInit()

    // Select Control Port 1 paddle lines on CIA1 Port A bits 7..6 = 01,
    // keeping bits 5..0 as inputs for Port 2 joystick.
    cia1PortBDirection = 0x00
    cia1PortADirection = 0xc0
    cia1PortA = 0x40

    inPrevPotX = paddle1X
    inPrevPotY = paddle1Y
    inMouseDetected = (inPrevPotX != 0xff || inPrevPotY != 0xff)
    inPrevButtons = 0
    inJoyHoldTicks = 0
    inLastKeyCode = 0xff
    inLastKeyChar = 0
    inRepeatTimer = 0
    inCurrentMods = 0
}

private noinline fun postInputEvent(type: ubyte, x: uword, y: ubyte, mods: ubyte, param: uword) {
    var ev: GuiEvent
    ev.type = type
    ev.winId = 0
    ev.x = x
    ev.y = y
    ev.mods = mods
    ev.param = param
    guiPostServerInput(ev)
}

// Inject a synthetic input event into the Window Server input queue (useful for
// automated VICE tests and macro/remote control).
fun guiInputInjectEvent(ev: GuiEvent^): bool {
    return guiPostServerInput(ev)
}

// Clamp and apply pointer delta ([dx], [dy]), updating hardware cursor sprites.
// Returns true if position changed.
internal fun guiApplyPointerDelta(dx: word, dy: word): bool {
    if (dx == 0 && dy == 0) return false
    var nx: word = guiCursorX.toWord() + dx
    var ny: word = guiCursorY.toWord() + dy
    if (nx < 0) nx = 0
    if (nx >= GUI_WIDTH.toWord()) nx = GUI_WIDTH.toWord() - 1
    if (ny < 0) ny = 0
    if (ny >= GUI_HEIGHT.toWord()) ny = GUI_HEIGHT.toWord() - 1
    val ux: uword = nx.toUword()
    val uy: ubyte = ny.toUbyte()
    if (ux == guiCursorX && uy == guiCursorY) return false
    guiCursorSetPos(ux, uy)
    return true
}

// Perform one 50 Hz scan of 1351 mouse, Port 2 joystick fallback, and CIA1 keyboard.
fun guiInputPollOnce() {
    // 1. Read Port 2 joystick while Port A bits 5..0 are inputs.
    val joy2: ubyte = ~cia1PortA

    // 2. Read SID 1351 proportional mouse POTX/POTY (Port 1 selected via PA7..6=01).
    //    Apply Commodore 1351 +/-1 LSB deadzone to eliminate analog ADC jitter.
    val potX: ubyte = paddle1X
    val potY: ubyte = paddle1Y
    var dx: word = 0
    var dy: word = 0
    if (!inMouseDetected && (potX != 0xff || potY != 0xff)) {
        inMouseDetected = true
        inPrevPotX = potX
        inPrevPotY = potY
    } else if (inMouseDetected) {
        val dx7: ubyte = (potX - inPrevPotX) & 0x7f
        val dy7: ubyte = (inPrevPotY - potY) & 0x7f // Y axis is inverted on 1351
        val sdx: word = if (dx7 < 64) dx7.toWord() else (dx7.toWord() - 128)
        val sdy: word = if (dy7 < 64) dy7.toWord() else (dy7.toWord() - 128)
        if (sdx > 1 || sdx < -1) {
            dx = sdx
            inPrevPotX = potX
        }
        if (sdy > 1 || sdy < -1) {
            dy = sdy
            inPrevPotY = potY
        }
    }

    // 3. Port 2 joystick fallback movement with simple 2-speed acceleration.
    val joyDir: ubyte = joy2 & 0x0f
    if (joyDir != 0) {
        if (inJoyHoldTicks < 255) inJoyHoldTicks++
        val step: word = if (inJoyHoldTicks > 10) 4 else 2
        if ((joy2 & JoystickButton.LEFT) != 0) dx = dx - step
        if ((joy2 & JoystickButton.RIGHT) != 0) dx = dx + step
        if ((joy2 & JoystickButton.UP) != 0) dy = dy - step
        if ((joy2 & JoystickButton.DOWN) != 0) dy = dy + step
    } else {
        inJoyHoldTicks = 0
    }

    // 4. Scan CIA1 keyboard matrix + Port 1 mouse buttons atomically.
    osLock()
    cia1PortBDirection = 0x00
    cia1PortADirection = 0xff
    cia1PortA = 0xff
    val joy1: ubyte = ~cia1PortB

    var mods: ubyte = 0
    var pressedIdx: ubyte = 0xff
    var col: ubyte = 0
    while (col < 8) {
        cia1PortA = COL_MASK[col]
        val rows: ubyte = (~cia1PortB) & (~joy1)
        if (rows != 0) {
            var row: ubyte = 0
            while (row < 8) {
                if ((rows & ROW_BIT[row]) != 0) {
                    val idx: ubyte = (col shl 3) | row
                    if (idx == 15 || idx == 52) {
                        mods = mods | GuiMod.SHIFT
                    } else if (idx == 58) {
                        mods = mods | GuiMod.CTRL
                    } else if (idx == 61) {
                        mods = mods | GuiMod.CBM
                    } else if (pressedIdx == 0xff) {
                        pressedIdx = idx
                    }
                }
                row++
            }
        }
        col++
    }
    // Restore Port 1 paddle select & Port 2 joystick inputs immediately.
    cia1PortADirection = 0xc0
    cia1PortA = 0x40
    osUnlock()

    // 5. Merge mouse/joystick button state into modifier byte.
    var buttons: ubyte = 0
    if ((joy1 & JoystickButton.FIRE) != 0 || (joy2 & JoystickButton.FIRE) != 0) {
        buttons = buttons | GuiMod.LMB
    }
    if ((joy1 & JoystickButton.UP) != 0) {
        buttons = buttons | GuiMod.RMB
    }
    val fullMods: ubyte = mods | buttons
    inCurrentMods = fullMods

    // 6. Update hardware sprite cursor and post pointer / button events.
    if (guiApplyPointerDelta(dx, dy)) {
        postInputEvent(GuiEventType.MOUSE_MOVE, guiCursorX, guiCursorY, fullMods, 0)
    }
    val newlyPressed: ubyte = buttons & (~inPrevButtons)
    val newlyReleased: ubyte = inPrevButtons & (~buttons)
    inPrevButtons = buttons
    if (newlyPressed != 0) {
        postInputEvent(GuiEventType.MOUSE_DOWN, guiCursorX, guiCursorY, fullMods, uword(0, newlyPressed))
    }
    if (newlyReleased != 0) {
        postInputEvent(GuiEventType.MOUSE_UP, guiCursorX, guiCursorY, fullMods, uword(0, newlyReleased))
    }

    // 7. Debounce and key-repeat state machine.
    if (pressedIdx == 0xff) {
        if (inLastKeyCode != 0xff && inLastKeyChar != 0) {
            postInputEvent(GuiEventType.KEY_UP, guiCursorX, guiCursorY, fullMods, uword(0, inLastKeyChar))
        }
        inLastKeyCode = 0xff
        inLastKeyChar = 0
        inRepeatTimer = 0
    } else if (pressedIdx != inLastKeyCode) {
        val ch: ubyte = guiKbdDecode(pressedIdx, mods)
        inLastKeyCode = pressedIdx
        inLastKeyChar = ch
        inRepeatTimer = INPUT_REPEAT_DELAY
        if (ch != 0) {
            postInputEvent(GuiEventType.KEY_DOWN, guiCursorX, guiCursorY, fullMods, uword(0, ch))
        }
    } else {
        if (inRepeatTimer > 0) {
            inRepeatTimer--
            if (inRepeatTimer == 0) {
                inRepeatTimer = INPUT_REPEAT_RATE
                if (inLastKeyChar != 0) {
                    postInputEvent(GuiEventType.KEY_DOWN, guiCursorX, guiCursorY, fullMods, uword(0, inLastKeyChar))
                }
            }
        }
    }
}

// Resident 50 Hz Input Driver task (spawn at priority 6).
fun guiInputTask(arg: uword) {
    guiInputInit()
    while (true) {
        guiInputPollOnce()
        osSleep(1)
    }
}
