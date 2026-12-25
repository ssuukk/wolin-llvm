// examples/gui_os/app_calc.kt - Classic Mac Desk-Accessory Floating-Point Calculator (.wproc)
//
// Full 0-9 + '.' keypad, +, -, *, /, +/-, Backspace, Clear, =, and keyboard input.
// IEEE-754 single-precision `float` arithmetic with smart decimal & scientific formatting.

package demo.app_calc

import wolin.gui.*
import wolin.os.*

private const val BTN_COUNT: ubyte = 19

private const val OP_NONE: ubyte = 0
private const val OP_ADD: ubyte = 1
private const val OP_SUB: ubyte = 2
private const val OP_MUL: ubyte = 3
private const val OP_DIV: ubyte = 4

// Action codes for the 19 keypad buttons
private const val ACT_CLR: ubyte = 10
private const val ACT_SIGN: ubyte = 11
private const val ACT_DIV: ubyte = 12
private const val ACT_MUL: ubyte = 13
private const val ACT_SUB: ubyte = 14
private const val ACT_ADD: ubyte = 15
private const val ACT_EQ: ubyte = 16
private const val ACT_DOT: ubyte = 17
private const val ACT_BS: ubyte = 18

// 4-column Classic Mac keypad layout inside 128x120 px client area (16x17 window):
//   Row 0 (y=26):  C    +/-   /    *
//   Row 1 (y=44):  7     8    9    -
//   Row 2 (y=62):  4     5    6    +
//   Row 3 (y=80):  1     2    3    = (tall, h=32)
//   Row 4 (y=98):  0     .   <-
struct CalcBtn {
    var x: ubyte
    var y: ubyte
    var w: ubyte
    var h: ubyte
    var act: ubyte
    var lx: ubyte
    var ly: ubyte
    var label: string
}

private const val BTN_TABLE: CalcBtn[19] = [
    [10, 26, 24, 14, ACT_CLR,   9,  3, a"C"],
    [38, 26, 24, 14, ACT_SIGN,  3,  3, a"+/-"],
    [66, 26, 24, 14, ACT_DIV,   9,  3, a"/"],
    [94, 26, 24, 14, ACT_MUL,   9,  3, a"*"],
    [10, 44, 24, 14, 7,         9,  3, a"7"],
    [38, 44, 24, 14, 8,         9,  3, a"8"],
    [66, 44, 24, 14, 9,         9,  3, a"9"],
    [94, 44, 24, 14, ACT_SUB,   9,  3, a"-"],
    [10, 62, 24, 14, 4,         9,  3, a"4"],
    [38, 62, 24, 14, 5,         9,  3, a"5"],
    [66, 62, 24, 14, 6,         9,  3, a"6"],
    [94, 62, 24, 14, ACT_ADD,   9,  3, a"+"],
    [10, 80, 24, 14, 1,         9,  3, a"1"],
    [38, 80, 24, 14, 2,         9,  3, a"2"],
    [66, 80, 24, 14, 3,         9,  3, a"3"],
    [94, 80, 24, 32, ACT_EQ,    9, 12, a"="],
    [10, 98, 24, 14, 0,         9,  3, a"0"],
    [38, 98, 24, 14, ACT_DOT,  10,  3, a"."],
    [66, 98, 24, 14, ACT_BS,    6,  3, a"<-"]
]

var win = GuiWindow()

@section(".bss") var accVal: float = .0
@section(".bss") var lastOperand: float = .0
@section(".bss") var hasInput: bool = false
@section(".bss") var inputNeg: bool = false
@section(".bss") var inputHasDot: bool = false
@section(".bss") var inputLen: ubyte = 0
@section(".bss") var inputBuf: ubyte[14] // digits + optional '.'
@section(".bss") var pendingOp: ubyte = 0
@section(".bss") var divError: bool = false
@section(".bss") var dispBuf: ubyte[20]

private fun resetInput() {
    hasInput = false
    inputNeg = false
    inputHasDot = false
    inputLen = 0
    inputBuf[0] = 0
}

private fun clearAll() {
    accVal = .0
    lastOperand = .0
    pendingOp = OP_NONE
    divError = false
    resetInput()
}

// Parse current typed inputBuf + inputNeg into IEEE-754 float.
private noinline fun parseInputFloat(): float {
    var intPart: float = .0
    var fracPart: float = .0
    var fracDiv: float = 1.0
    var inFrac: bool = false
    var i: ubyte = 0
    while (i < inputLen) {
        val ch: ubyte = inputBuf[i]
        if (ch == a'.') {
            inFrac = true
        } else if (ch >= a'0' && ch <= a'9') {
            val d: float = (ch - a'0').toFloat()
            if (!inFrac) {
                intPart = intPart * 10.0 + d
            } else {
                fracPart = fracPart * 10.0 + d
                fracDiv = fracDiv * 10.0
            }
        }
        i++
    }
    var v: float = intPart + (fracPart / fracDiv)
    if (inputNeg && v != .0) {
        v = -v
    }
    return v
}

private noinline fun checkRange() {
    // Reject NaN / Inf / extreme overflow (comparisons with NaN are false).
    if (!(accVal >= -1.0e37 && accVal <= 1.0e37)) {
        divError = true
        accVal = .0
    } else if (accVal == .0) {
        // Normalize -0.0 to +0.0
        accVal = .0
    }
}

private noinline fun applyPending(rhs: float) {
    if (divError) return
    if (pendingOp == OP_NONE) {
        accVal = rhs
    } else if (pendingOp == OP_ADD) {
        accVal = accVal + rhs
    } else if (pendingOp == OP_SUB) {
        accVal = accVal - rhs
    } else if (pendingOp == OP_MUL) {
        accVal = accVal * rhs
    } else if (pendingOp == OP_DIV) {
        if (rhs == .0) {
            divError = true
            accVal = .0
            return
        }
        accVal = accVal / rhs
    }
    checkRange()
}

private noinline fun pushDigit(d: ubyte) {
    if (divError) clearAll()
    if (!hasInput) {
        resetInput()
        hasInput = true
    }
    // Replace single leading '0' with new digit (unless after '.')
    if (inputLen == 1 && inputBuf[0] == a'0' && !inputHasDot) {
        if (d == 0) return
        inputBuf[0] = a'0' + d
        return
    }
    if (inputLen < 11) {
        inputBuf[inputLen] = a'0' + d
        inputLen++
        inputBuf[inputLen] = 0
    }
}

private noinline fun pushDot() {
    if (divError) clearAll()
    if (!hasInput) {
        resetInput()
        hasInput = true
        inputBuf[0] = a'0'
        inputBuf[1] = a'.'
        inputLen = 2
        inputBuf[2] = 0
        inputHasDot = true
        return
    }
    if (inputHasDot) return
    if (inputLen == 0) {
        inputBuf[0] = a'0'
        inputLen = 1
    }
    if (inputLen < 11) {
        inputBuf[inputLen] = a'.'
        inputLen++
        inputBuf[inputLen] = 0
        inputHasDot = true
    }
}

private noinline fun backspace() {
    if (divError) {
        clearAll()
        return
    }
    if (!hasInput || inputLen == 0) return
    inputLen--
    if (inputBuf[inputLen] == a'.') {
        inputHasDot = false
    }
    inputBuf[inputLen] = 0
    if (inputLen == 0) {
        inputNeg = false
    }
}

private noinline fun toggleSign() {
    if (divError) return
    if (hasInput) {
        inputNeg = !inputNeg
    } else if (accVal != .0) {
        accVal = -accVal
    }
}

private noinline fun setOp(op: ubyte) {
    if (divError) return
    if (hasInput) {
        val rhs: float = parseInputFloat()
        lastOperand = rhs
        applyPending(rhs)
        resetInput()
    }
    pendingOp = op
}

private noinline fun pressEquals() {
    if (divError) return
    if (pendingOp != OP_NONE) {
        val rhs: float = if (hasInput) parseInputFloat() else accVal
        lastOperand = rhs
        applyPending(rhs)
        resetInput()
        pendingOp = OP_NONE
    }
}

private noinline fun triggerAction(act: ubyte) {
    if (act <= 9) {
        pushDigit(act)
    } else if (act == ACT_CLR) {
        clearAll()
    } else if (act == ACT_SIGN) {
        toggleSign()
    } else if (act == ACT_DOT) {
        pushDot()
    } else if (act == ACT_ADD) {
        setOp(OP_ADD)
    } else if (act == ACT_SUB) {
        setOp(OP_SUB)
    } else if (act == ACT_MUL) {
        setOp(OP_MUL)
    } else if (act == ACT_DIV) {
        setOp(OP_DIV)
    } else if (act == ACT_EQ) {
        pressEquals()
    } else if (act == ACT_BS) {
        backspace()
    }
}

private noinline fun appendU32(start: ubyte, value: udword): ubyte {
    var tmp: ubyte[12]
    var n: ubyte = 0
    var v: udword = value
    if (v == 0) {
        tmp[0] = a'0'
        n = 1
    } else {
        while (v > 0 && n < 10) {
            val rem: udword = v % 10
            tmp[n] = a'0' + rem.toUbyte()
            v = v / 10
            n++
        }
    }
    var p: ubyte = start
    while (n > 0) {
        n--
        dispBuf[p] = tmp[n]
        p++
    }
    return p
}

// Format a float into dispBuf with up to 6 significant digits, trimming trailing
// zeros, and switching cleanly to scientific notation outside [0.0001, 9999999].
private noinline fun formatFloat(value: float): ubyte {
    if (value == .0) {
        dispBuf[0] = a'0'
        dispBuf[1] = 0
        return 1
    }
    var p: ubyte = 0
    var v: float = value
    if (v < .0) {
        dispBuf[p] = a'-'
        p++
        v = -v
    }

    // Scientific notation for very large or very small magnitudes
    if (v >= 10000000.0 || v < .0001) {
        var exp: byte = 0
        while (v >= 10.0 && exp < 40) {
            v = v / 10.0
            exp++
        }
        while (v < 1.0 && exp > -40) {
            v = v * 10.0
            exp--
        }
        // Round mantissa to 4 decimal places (5 significant digits)
        var scaled: udword = (v * 10000.0 + .5).toUdword()
        if (scaled >= 100000) {
            scaled = scaled / 10
            exp++
        }
        val lead: udword = scaled / 10000
        var frac: udword = scaled % 10000
        dispBuf[p] = a'0' + lead.toUbyte()
        p++
        if (frac > 0) {
            dispBuf[p] = a'.'
            p++
            var fdigits: ubyte[4]
            var fi: ubyte = 4
            while (fi > 0) {
                fi--
                fdigits[fi] = a'0' + (frac % 10).toUbyte()
                frac = frac / 10
            }
            var flen: ubyte = 4
            while (flen > 0 && fdigits[flen - 1] == a'0') flen--
            var k: ubyte = 0
            while (k < flen) {
                dispBuf[p] = fdigits[k]
                p++; k++
            }
        }
        dispBuf[p] = a'e'
        p++
        var absExp: ubyte = 0
        if (exp < 0) {
            dispBuf[p] = a'-'
            p++
            absExp = (0 - exp).toUbyte()
        } else {
            dispBuf[p] = a'+'
            p++
            absExp = exp.toUbyte()
        }
        if (absExp >= 10) {
            dispBuf[p] = a'0' + (absExp / 10)
            p++
        }
        dispBuf[p] = a'0' + (absExp % 10)
        p++
        dispBuf[p] = 0
        return p
    }

    // Standard decimal notation: choose decimal places so total significant digits <= 6
    var fracPlaces: ubyte = 6
    if (v >= 1000000.0) fracPlaces = 0
    else if (v >= 100000.0) fracPlaces = 1
    else if (v >= 10000.0) fracPlaces = 2
    else if (v >= 1000.0) fracPlaces = 3
    else if (v >= 100.0) fracPlaces = 4
    else if (v >= 10.0) fracPlaces = 5

    var mul: float = 1.0
    var m: ubyte = 0
    while (m < fracPlaces) {
        mul = mul * 10.0
        m++
    }
    var divU: udword = 1
    m = 0
    while (m < fracPlaces) {
        divU = divU * 10
        m++
    }

    val rounded: udword = (v * mul + .5).toUdword()
    val intPart: udword = rounded / divU
    var fracPart: udword = rounded % divU

    p = appendU32(p, intPart)
    if (fracPlaces > 0 && fracPart > 0) {
        dispBuf[p] = a'.'
        p++
        var fbuf: ubyte[6]
        var fi: ubyte = fracPlaces
        while (fi > 0) {
            fi--
            fbuf[fi] = a'0' + (fracPart % 10).toUbyte()
            fracPart = fracPart / 10
        }
        var flen: ubyte = fracPlaces
        while (flen > 0 && fbuf[flen - 1] == a'0') flen--
        var k: ubyte = 0
        while (k < flen) {
            dispBuf[p] = fbuf[k]
            p++; k++
        }
    }
    dispBuf[p] = 0
    return p
}

private noinline fun formatDisplay(): ubyte {
    if (divError) {
        dispBuf[0] = a'E'
        dispBuf[1] = a'r'
        dispBuf[2] = a'r'
        dispBuf[3] = a'o'
        dispBuf[4] = a'r'
        dispBuf[5] = 0
        return 5
    }
    if (hasInput) {
        var p: ubyte = 0
        if (inputNeg && inputLen > 0) {
            dispBuf[p] = a'-'
            p++
        }
        if (inputLen == 0) {
            dispBuf[p] = a'0'
            p++
        } else {
            var i: ubyte = 0
            while (i < inputLen) {
                dispBuf[p] = inputBuf[i]
                p++; i++
            }
        }
        dispBuf[p] = 0
        return p
    }
    return formatFloat(accVal)
}

private noinline fun redraw() {
    val dlen: ubyte = formatDisplay()
    win.draw {
        clear(win.fgBg)
        // Cell-aligned sunken LCD display box (cols 1..14, rows 1..2 -> x=8..119, y=8..23)
        cellColor(1, 1, 14, 2, guiColor(GuiColor.BLACK, GuiColor.LIGHT_GREEN))
        box(8, 8, 112, 16, GuiBoxStyle.SUNKEN)
        // Pending operator indicator on left of display
        if (pendingOp == OP_ADD) text(12, 12, a"+", FontStyle.NORMAL)
        else if (pendingOp == OP_SUB) text(12, 12, a"-", FontStyle.NORMAL)
        else if (pendingOp == OP_MUL) text(12, 12, a"*", FontStyle.NORMAL)
        else if (pendingOp == OP_DIV) text(12, 12, a"/", FontStyle.NORMAL)
        // Right-aligned bold value inside display
        val textW: uword = dlen.toUword() * 6
        val dx: uword = if (textW < 96) 116 - textW else 20
        textBytes(dx, 12, dispBuf, 0, dlen, FontStyle.BOLD)

        for (i: ubyte in 0 until BTN_COUNT) {
            val bx: uword = BTN_TABLE[i].x.toUword()
            box(bx, BTN_TABLE[i].y, BTN_TABLE[i].w.toUword(), BTN_TABLE[i].h, GuiBoxStyle.RAISED)
            text(
                bx + BTN_TABLE[i].lx.toUword(),
                BTN_TABLE[i].y + BTN_TABLE[i].ly,
                BTN_TABLE[i].label,
                FontStyle.NORMAL
            )
        }
    }
}

private noinline fun copyDisplayToClip() {
    val dlen: ubyte = formatDisplay()
    if (dlen > 0 && !divError) {
        guiClipWriteBytes(dispBuf, dlen.toUword())
    }
}

private noinline fun pasteFromClip(): bool {
    var clipTmp: ubyte[24]
    val n: ubyte = guiClipReadBytes(clipTmp, 23, true)
    if (n == 0) return false
    var i: ubyte = 0
    while (i < n && clipTmp[i] == a' ') i++
    if (i >= n) return false
    var neg: bool = false
    if (clipTmp[i] == a'-') {
        neg = true
        i++
    } else if (clipTmp[i] == a'+') {
        i++
    }
    var gotDigit: bool = false
    var hadDot: bool = false
    var outLen: ubyte = 0
    var tmpIn: ubyte[14]
    while (i < n && outLen < 11) {
        val c: ubyte = clipTmp[i]
        if (c >= a'0' && c <= a'9') {
            tmpIn[outLen] = c
            outLen++
            gotDigit = true
        } else if ((c == a'.' || c == a',') && !hadDot) {
            if (outLen == 0) {
                tmpIn[0] = a'0'
                outLen = 1
            }
            if (outLen < 11) {
                tmpIn[outLen] = a'.'
                outLen++
                hadDot = true
            }
        } else {
            break
        }
        i++
    }
    if (!gotDigit) return false
    if (divError) clearAll()
    resetInput()
    var k: ubyte = 0
    while (k < outLen) {
        inputBuf[k] = tmpIn[k]
        k++
    }
    inputBuf[outLen] = 0
    inputLen = outLen
    inputNeg = neg
    inputHasDot = hadDot
    hasInput = true
    return true
}

private const val CALC_MENU: MenuEntry[6] = [
    [0, a"Calc"],
    [1, a"Clear"],
    [2, a"Close"],
    [0, a"Edit"],
    [10, a"Copy"],
    [11, a"Paste"]
]

fun main() {
    clearAll()
    win.openColors(
        col = 12, row = 4, wCols = 16, hRows = 17, title = a"Calc",
        lead = GuiColor.BLACK, bg = GuiColor.LIGHT_GRAY,
        chromeLead = GuiColor.WHITE, chromeBg = GuiColor.DARK_GRAY
    )
    win.menuBarTable(CALC_MENU, 6)
    redraw()

    win.eventLoop {
        var dirty: bool = false
        if (isMenu(1)) {
            clearAll()
            dirty = true
        } else if (isMenu(10)) {
            copyDisplayToClip()
        } else if (isMenu(11)) {
            dirty = pasteFromClip()
        } else if (isMenu(2) || isClose()) {
            win.close()
        } else if (isMouseDown()) {
            for (i: ubyte in 0 until BTN_COUNT) {
                val bx: uword = BTN_TABLE[i].x.toUword()
                val by: ubyte = BTN_TABLE[i].y
                if (this.x >= bx && this.x < bx + BTN_TABLE[i].w.toUword() &&
                    this.y >= by && this.y < by + BTN_TABLE[i].h
                ) {
                    triggerAction(BTN_TABLE[i].act)
                    dirty = true
                    break
                }
            }
        } else if (isKeyDown()) {
            val ctrl: ubyte = guiCtrlKeyLower(this)
            if (ctrl != 0) {
                if (ctrl == a'c') copyDisplayToClip()
                else if (ctrl == a'v') dirty = pasteFromClip()
            } else {
                val ch: ubyte = keyChar()
                if (ch >= a'0' && ch <= a'9') {
                    pushDigit(ch - a'0')
                    dirty = true
                } else if (ch == a'.' || ch == a',') {
                    pushDot(); dirty = true
                } else if (ch == a'+') {
                    setOp(OP_ADD); dirty = true
                } else if (ch == a'-') {
                    setOp(OP_SUB); dirty = true
                } else if (ch == a'*') {
                    setOp(OP_MUL); dirty = true
                } else if (ch == a'/') {
                    setOp(OP_DIV); dirty = true
                } else if (ch == a'=' || ch == GuiKey.RETURN) {
                    pressEquals(); dirty = true
                } else if (ch == GuiKey.BACKSPACE) {
                    backspace(); dirty = true
                } else if (ch == a'c' || ch == a'C' || ch == GuiKey.ESC) {
                    clearAll(); dirty = true
                }
            }
        }
        if (dirty && win.running) redraw()
    }
    sysExit()
    while (true) {}
}
