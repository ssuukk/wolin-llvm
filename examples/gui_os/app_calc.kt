// examples/gui_os/app_calc.kt - Compact interactive calculator .wproc app
//
// Demonstrates multi-button widget layout with zero color clash.

package demo.app_calc

import wolin.gui.*
import wolin.os.*

private const val PAL_BG: ubyte = (GuiColor.BLACK shl 4) | GuiColor.LIGHT_GRAY
private const val PAL_CHROME: ubyte = (GuiColor.WHITE shl 4) | GuiColor.BLUE

var win = GuiWindow()
var acc: uword = 0
var cur: uword = 0
var pendingOp: ubyte = 0 // 0=none, 1=add, 2=sub

var btn1 = Button(x = 6, y = 20, w = 22, h = 13, label = a"1", labelOffX = 8, labelOffY = 3)
var btn2 = Button(x = 30, y = 20, w = 22, h = 13, label = a"2", labelOffX = 8, labelOffY = 3)
var btn3 = Button(x = 54, y = 20, w = 22, h = 13, label = a"3", labelOffX = 8, labelOffY = 3)
var btnAdd = Button(x = 80, y = 20, w = 22, h = 13, label = a"+", labelOffX = 8, labelOffY = 3)

var btn4 = Button(x = 6, y = 35, w = 22, h = 13, label = a"4", labelOffX = 8, labelOffY = 3)
var btn5 = Button(x = 30, y = 35, w = 22, h = 13, label = a"5", labelOffX = 8, labelOffY = 3)
var btn6 = Button(x = 54, y = 35, w = 22, h = 13, label = a"6", labelOffX = 8, labelOffY = 3)
var btnSub = Button(x = 80, y = 35, w = 22, h = 13, label = a"-", labelOffX = 8, labelOffY = 3)

var btnClr = Button(x = 6, y = 50, w = 46, h = 13, label = a"Clr", labelOffX = 14, labelOffY = 3)
var btnEq = Button(x = 54, y = 50, w = 48, h = 13, label = a"=", labelOffX = 20, labelOffY = 3)

private fun applyPending() {
    if (pendingOp == 1) {
        acc = acc + cur
    } else if (pendingOp == 2) {
        acc = if (acc >= cur) acc - cur else 0
    } else {
        acc = cur
    }
    cur = 0
}

private fun pushDigit(d: ubyte) {
    if (cur < 6000) {
        cur = (cur * 10) + d.toUword()
    }
}

private fun redraw() {
    val shown: uword = if (cur != 0 || pendingOp == 0) cur else acc
    win.draw {
        clear(PAL_BG)
        box(6, 3, 96, 14, GuiBoxStyle.SUNKEN)
        text(10, 6, a"$shown", style = FontStyle.BOLD)
        btn1.draw(this); btn2.draw(this); btn3.draw(this); btnAdd.draw(this)
        btn4.draw(this); btn5.draw(this); btn6.draw(this); btnSub.draw(this)
        btnClr.draw(this); btnEq.draw(this)
    }
}

fun main() {
    win.open(col = 2, row = 11, wCols = 14, hRows = 10, title = a"Calc", fgBg = PAL_BG, chrome = PAL_CHROME)
    win.menuBar {
        menu(a"Calc") {
            item(1, a"Clear")
            item(2, a"Close")
        }
    }
    redraw()

    win.eventLoop {
        var dirty: bool = false
        if (btn1.clicked(this)) { pushDigit(1); dirty = true }
        else if (btn2.clicked(this)) { pushDigit(2); dirty = true }
        else if (btn3.clicked(this)) { pushDigit(3); dirty = true }
        else if (btn4.clicked(this)) { pushDigit(4); dirty = true }
        else if (btn5.clicked(this)) { pushDigit(5); dirty = true }
        else if (btn6.clicked(this)) { pushDigit(6); dirty = true }
        else if (btnAdd.clicked(this)) { applyPending(); pendingOp = 1; dirty = true }
        else if (btnSub.clicked(this)) { applyPending(); pendingOp = 2; dirty = true }
        else if (btnEq.clicked(this)) { applyPending(); pendingOp = 0; cur = acc; dirty = true }
        else if (btnClr.clicked(this) || isMenu(1)) { acc = 0; cur = 0; pendingOp = 0; dirty = true }
        else if (isMenu(2) || isClose()) { win.close() }
        if (dirty && win.running) redraw()
    }
    sysExit()
    while (true) {}
}
