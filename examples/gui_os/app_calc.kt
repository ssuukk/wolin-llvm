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
private const val BTN_X: ubyte[19] = [
    10, 38, 66, 94,
    10, 38, 66, 94,
    10, 38, 66, 94,
    10, 38, 66, 94,
    10, 38, 66
]
private const val BTN_Y: ubyte[19] = [
    26, 26, 26, 26,
    44, 44, 44, 44,
    62, 62, 62, 62,
    80, 80, 80, 80,
    98, 98, 98
]
private const val BTN_W: ubyte[19] = [
    24, 24, 24, 24,
    24, 24, 24, 24,
    24, 24, 24, 24,
    24, 24, 24, 24,
    24, 24, 24
]
private const val BTN_H: ubyte[19] = [
    14, 14, 14, 14,
    14, 14, 14, 14,
    14, 14, 14, 14,
    14, 14, 14, 32,
    14, 14, 14
]
private const val BTN_ACT: ubyte[19] = [
    ACT_CLR, ACT_SIGN, ACT_DIV, ACT_MUL,
    7, 8, 9, ACT_SUB,
    4, 5, 6, ACT_ADD,
    1, 2, 3, ACT_EQ,
    0, ACT_DOT, ACT_BS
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

private noinline fun btnLabel(i: ubyte): string {
    if (i == 0) return a"C"
    if (i == 1) return a"+/-"
    if (i == 2) return a"/"
    if (i == 3) return a"*"
    if (i == 4) return a"7"
    if (i == 5) return a"8"
    if (i == 6) return a"9"
    if (i == 7) return a"-"
    if (i == 8) return a"4"
    if (i == 9) return a"5"
    if (i == 10) return a"6"
    if (i == 11) return a"+"
    if (i == 12) return a"1"
    if (i == 13) return a"2"
    if (i == 14) return a"3"
    if (i == 15) return a"="
    if (i == 16) return a"0"
    if (i == 17) return a"."
    return a"<-"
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

        var i: ubyte = 0
        while (i < BTN_COUNT) {
            val bx: uword = BTN_X[i].toUword()
            val by: ubyte = BTN_Y[i]
            val bw: uword = BTN_W[i].toUword()
            val bh: ubyte = BTN_H[i]
            box(bx, by, bw, bh, GuiBoxStyle.RAISED)
            var lx: uword = bx + 9
            if (i == 1) lx = bx + 3       // "+/-"
            else if (i == 17) lx = bx + 10 // "."
            else if (i == 18) lx = bx + 6  // "<-"
            val ly: ubyte = if (i == 15) by + 12 else by + 3
            text(lx, ly, btnLabel(i), FontStyle.NORMAL)
            i++
        }
    }
}

fun main() {
    clearAll()
    win.openColors(
        col = 12, row = 4, wCols = 16, hRows = 17, title = a"Calc",
        lead = GuiColor.BLACK, bg = GuiColor.LIGHT_GRAY,
        chromeLead = GuiColor.WHITE, chromeBg = GuiColor.DARK_GRAY
    )
    win.menuBar {
        menu(a"Calc") {
            item(1, a"Clear")
            item(2, a"Close")
        }
    }
    redraw()

    win.eventLoop {
        var dirty: bool = false
        if (isMenu(1)) {
            clearAll()
            dirty = true
        } else if (isMenu(2) || isClose()) {
            win.close()
        } else if (isMouseDown()) {
            var i: ubyte = 0
            while (i < BTN_COUNT) {
                val bx: uword = BTN_X[i].toUword()
                val by: ubyte = BTN_Y[i]
                if (this.x >= bx && this.x < bx + BTN_W[i].toUword() &&
                    this.y >= by && this.y < by + BTN_H[i]
                ) {
                    triggerAction(BTN_ACT[i])
                    dirty = true
                    break
                }
                i++
            }
        } else if (isKeyDown()) {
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
        if (dirty && win.running) redraw()
    }
    sysExit()
    while (true) {}
}
