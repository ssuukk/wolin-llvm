package wolin.gui

import c64.cia.*
import c64.reu.*
import c64.sid.*
import wolin.os.*

// 50 Hz resident Input Driver for no-KERNAL Wolin GUI OS.
//
// Pluggable architecture (zero kernel bloat):
//   1. Mouse / pointer driver (WMD1): loaded into the fixed 768-byte resident
//      slot at `$5D00-$5FFF` (mirrored in REU Bank 0:$9D00). Polled at 50 Hz
//      with zero REU process-swap cost; hot-swappable via `sysGuiInputCtrl`.
//   2. UTF-8 keyboard map (WKM1): 528-byte table in REU Bank 0:$9A00
//      (16 B header + 4 planes x 64 x u16 Unicode BMP codepoints for Normal,
//      Shift, C=, and C=+Shift), with a compact 64-byte unshifted ASCII
//      fallback in `.rodata` if no WKM1 is loaded in REU.

const val INPUT_REPEAT_DELAY: ubyte = 20   // ~400 ms at 50 Hz
const val INPUT_REPEAT_RATE: ubyte = 4     // ~80 ms repeat interval

// Compact 64-byte unshifted ASCII fallback table indexed by (col * 8 + row),
// used only when REU Bank 0:$9A00 does not hold a valid WKM1 header.
private const val KBD_FALLBACK: ubyte[64] = [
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
    // col 7: 1, _, CTRL, 2, SPACE, C=, q, ESC
    0x31, 0x5f, 0x00, 0x32, 0x20, 0x00, 0x71, 0x1b
]

private const val COL_MASK: ubyte[8] = [0xfe, 0xfd, 0xfb, 0xf7, 0xef, 0xdf, 0xbf, 0x7f]
private const val ROW_BIT: ubyte[8] = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80]

private const val FALLBACK_KM_HDR: ubyte[16] = [
    0x57, 0x4b, 1, 0, a'F', a'A', a'L', a'L', a'B', a'A', a'C', a'K', 0, 0, 0, 0
]
private const val NONE_DRV_HDR: ubyte[10] = [
    0x4d, 0x44, 1, 0, a'N', a'O', a'N', a'E', a' ', a' '
]

// Fixed WMD1 resident mouse driver slot ($5D00-$5FFF).
private fun drvSlotInit^0x5d00()
private fun drvSlotPoll^0x5d03()
private var drvSlotHdr: ubyte[16]^0x5d00

// --- Driver state ---

@section(".bss") internal var inKeymapReady: bool = false
@section(".bss") internal var inMouseDrvReady: bool = false
@section(".bss") internal var inKeyFetchBuf: ubyte[4]
@section(".bss") internal var inPrevButtons: ubyte = 0
@section(".bss") internal var inLastKeyCode: ubyte = 0
@section(".bss") internal var inLastKeyChar: uword = 0
@section(".bss") internal var inRepeatTimer: ubyte = 0
@section(".bss") internal var inCurrentMods: ubyte = 0

// Minimal register-only Bank-0 REU DMA helper (caller sets reuC64Base & reuAddressControl).
private noinline fun inReuGo(reuOff: uword, len: uword, cmd: ubyte) {
    reuBaseLow = reuOff.lo
    reuBaseHigh = reuOff.hi
    reuBaseBank = 0
    reuTransferLength = len
    reuCommand = cmd
}

private noinline fun inBatchReu(reuOff: uword, len: uword, cmd: ubyte) {
    osLock()
    reuC64Base = 0x0300
    reuAddressControl = 0
    inReuGo(reuOff, len, cmd)
    osUnlock()
}

private noinline fun reuFetchKey(plane: ubyte, idx: ubyte): uword {
    osLock()
    reuC64Base = addrOf(inKeyFetchBuf)
    reuAddressControl = 0
    inReuGo(GUI_KEYMAP_REU_OFF + 16 + (plane.toUword() shl 7) + (idx.toUword() shl 1), 2, ReuCommand.FETCH)
    val cp: uword = uword(inKeyFetchBuf[1], inKeyFetchBuf[0])
    osUnlock()
    return cp
}

// Probe REU Bank 0:$9A00 for a valid WKM1 header ('W','K', version 1).
noinline fun guiInputProbeKeymap(): bool {
    osLock()
    reuC64Base = addrOf(inKeyFetchBuf)
    reuAddressControl = 0
    inReuGo(GUI_KEYMAP_REU_OFF, 3, ReuCommand.FETCH)
    inKeymapReady = (inKeyFetchBuf[0] == 0x57 && inKeyFetchBuf[1] == 0x4b && inKeyFetchBuf[2] == 1)
    osUnlock()
    return inKeymapReady
}

// Decode a CIA1 matrix index (0..63) with modifier bits (GuiMod.SHIFT / GuiMod.CBM)
// into a 16-bit Unicode BMP codepoint or GuiKey control code.
noinline fun guiKbdDecode(idx: ubyte, mods: ubyte): uword {
    if (idx >= 64) return 0
    if (inKeymapReady) {
        var plane: ubyte = ((mods & GuiMod.CBM) ushr 3) | ((mods & GuiMod.SHIFT) ushr 2)
        while (true) {
            val cp: uword = reuFetchKey(plane, idx)
            if (cp != 0 || plane == 0) return cp
            plane = if (plane == 3) 1 else 0
        }
    }

    var c: ubyte = KBD_FALLBACK[idx]
    if ((mods & GuiMod.SHIFT) != 0) {
        if (c >= 0x61 && c <= 0x7a) c = c - 32
        else if (c == GuiKey.DOWN) c = GuiKey.UP
        else if (c == GuiKey.RIGHT) c = GuiKey.LEFT
    }
    return uword(0, c)
}

private noinline fun isValidMouseHdr(addr: uword): bool {
    var b: ubyte[9]^addr
    return b[0] == 0x4c && b[3] == 0x4c && b[6] == 0x4d && b[7] == 0x44 && b[8] == 1
}

// Fetch the active WMD1 mouse driver from REU Bank 0:$9D00 into `$5D00-$5FFF`
// and run its init routine. Returns false if no valid driver is present.
noinline fun guiInputLoadMouseFromReu(): bool {
    osLock()
    reuC64Base = GUI_MOUSE_SLOT_ADDR
    reuAddressControl = 0
    inReuGo(GUI_MOUSE_REU_OFF, GUI_MOUSE_SLOT_SIZE, ReuCommand.FETCH)
    val ok: bool = isValidMouseHdr(GUI_MOUSE_SLOT_ADDR)
    inMouseDrvReady = ok
    if (ok) drvSlotInit()
    osUnlock()
    return ok
}

private noinline fun copyToBatch(src: ubyte[], n: ubyte) {
    var i: ubyte = 0
    while (i < n) {
        guiSysBatchBuf[i.toUword()] = src[i]
        i++
    }
}

private noinline fun guiInputCtrlDispatch(op: ubyte, len: uword): bool {
    if (op == GuiInputOp.LOAD_KEYMAP) {
        if (len != GUI_KEYMAP_SIZE || guiSysBatchBuf[0] != 0x57 || guiSysBatchBuf[1] != 0x4b || guiSysBatchBuf[2] != 1) {
            return false
        }
        inBatchReu(GUI_KEYMAP_REU_OFF, GUI_KEYMAP_SIZE, ReuCommand.STASH)
        inKeymapReady = true
        return true
    }
    if (op == GuiInputOp.GET_KEYMAP_INFO) {
        if (inKeymapReady) inBatchReu(GUI_KEYMAP_REU_OFF, 16, ReuCommand.FETCH)
        else copyToBatch(FALLBACK_KM_HDR, 16)
        return true
    }
    if (op == GuiInputOp.LOAD_MOUSE) {
        if (len < 16 || len > GUI_MOUSE_SLOT_SIZE || !isValidMouseHdr(0x0300)) return false
        osLock()
        inKeyFetchBuf[0] = 0
        reuC64Base = addrOf(inKeyFetchBuf)
        reuAddressControl = ReuAddressControl.FIX_C64
        inReuGo(GUI_MOUSE_REU_OFF, GUI_MOUSE_SLOT_SIZE, ReuCommand.STASH)
        inBatchReu(GUI_MOUSE_REU_OFF, len, ReuCommand.STASH)
        val ok: bool = guiInputLoadMouseFromReu()
        osUnlock()
        return ok
    }
    if (op == GuiInputOp.GET_MOUSE_INFO) {
        if (inMouseDrvReady) {
            inBatchReu(GUI_MOUSE_REU_OFF + 6, 10, ReuCommand.FETCH)
            return true
        }
        copyToBatch(NONE_DRV_HDR, 10)
        return false
    }
    return false
}

fun guiInputInit() {
    guiEnsureEventsInit()
    guiCursorInit()

    // Select Control Port 1 paddle lines on CIA1 Port A bits 7..6 = 01,
    // keeping bits 5..0 as inputs for Port 2 joystick.
    cia1PortBDirection = 0x00
    cia1PortADirection = 0xc0
    cia1PortA = 0x40

    inPrevButtons = 0
    inLastKeyCode = 0xff
    inLastKeyChar = 0
    inRepeatTimer = 0
    inCurrentMods = 0

    guiInputProbeKeymap()
    guiInputLoadMouseFromReu()

    osLock()
    guiInputCtrlHandler = guiInputCtrlDispatch
    guiInputCtrlReady = true
    osUnlock()
}

private noinline fun postInputEvent(type: ubyte, param: uword) {
    var ev: GuiEvent
    ev.type = type
    ev.winId = 0
    ev.x = guiCursorX
    ev.y = guiCursorY
    ev.mods = inCurrentMods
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
internal fun guiApplyPointerDelta(dx: byte, dy: byte): bool {
    if (dx == 0 && dy == 0) return false
    var nx: word = guiCursorX.toWord() + dx.toWord()
    var ny: word = guiCursorY.toWord() + dy.toWord()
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

// Perform one 50 Hz scan of CIA1 keyboard matrix and active WMD1 mouse driver.
fun guiInputPollOnce() {
    // 1. Sample Port 2 joystick and settled SID POTX/POTY before touching CIA1 Port A.
    val joy2: ubyte = ~cia1PortA
    val potX: ubyte = paddle1X
    val potY: ubyte = paddle1Y

    // 2. Scan CIA1 keyboard matrix + Port 1 buttons atomically.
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

    // 3. Poll the active resident WMD1 mouse driver atomically.
    guiDrvInJoy1 = joy1
    guiDrvInJoy2 = joy2
    guiDrvInPotX = potX
    guiDrvInPotY = potY
    guiDrvOutDx = 0
    guiDrvOutDy = 0
    guiDrvOutButtons = 0
    guiDrvOutWheel = 0
    if (inMouseDrvReady) {
        drvSlotPoll()
    }
    val dx: byte = guiDrvOutDx
    val dy: byte = guiDrvOutDy
    val buttons: ubyte = guiDrvOutButtons
    osUnlock()

    val fullMods: ubyte = mods | buttons
    inCurrentMods = fullMods

    // 4. Update hardware sprite cursor and post pointer / button events.
    if (guiApplyPointerDelta(dx, dy)) {
        postInputEvent(GuiEventType.MOUSE_MOVE, 0)
    }
    val newlyPressed: ubyte = buttons & (~inPrevButtons)
    val newlyReleased: ubyte = inPrevButtons & (~buttons)
    inPrevButtons = buttons
    if (newlyPressed != 0) {
        postInputEvent(GuiEventType.MOUSE_DOWN, uword(0, newlyPressed))
    }
    if (newlyReleased != 0) {
        postInputEvent(GuiEventType.MOUSE_UP, uword(0, newlyReleased))
    }

    // 5. Debounce and key-repeat state machine (16-bit Unicode BMP codepoints).
    if (pressedIdx == 0xff) {
        if (inLastKeyCode != 0xff && inLastKeyChar != 0) {
            postInputEvent(GuiEventType.KEY_UP, inLastKeyChar)
        }
        inLastKeyCode = 0xff
        inLastKeyChar = 0
        inRepeatTimer = 0
    } else if (pressedIdx != inLastKeyCode) {
        val ch: uword = guiKbdDecode(pressedIdx, mods)
        inLastKeyCode = pressedIdx
        inLastKeyChar = ch
        inRepeatTimer = INPUT_REPEAT_DELAY
        if (ch != 0) {
            postInputEvent(GuiEventType.KEY_DOWN, ch)
        }
    } else {
        if (inRepeatTimer > 0) {
            inRepeatTimer--
            if (inRepeatTimer == 0) {
                inRepeatTimer = INPUT_REPEAT_RATE
                if (inLastKeyChar != 0) {
                    postInputEvent(GuiEventType.KEY_DOWN, inLastKeyChar)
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
