// examples/gui_os/app_hello.kt - Declarative wolin.gui showcase app
//
// Demonstrates:
//   - ASCII string literals & interpolation (a"Clicks: $clicks")
//   - Receiver-lambda DSLs (win.menuBar { menu { item } }, win.draw { ... }, win.eventLoop { ... })
//   - Struct constructor widget declarations (Label, Button, CheckBox)

package demo.app_hello

import wolin.gui.*
import wolin.os.*

private const val PAL_BG: ubyte = (GuiColor.WHITE shl 4) | GuiColor.BLUE
private const val PAL_CHROME: ubyte = (GuiColor.BLACK shl 4) | GuiColor.CYAN
private const val PAL_BTN: ubyte = (GuiColor.BLACK shl 4) | GuiColor.LIGHT_GRAY

var clicks: ubyte = 0
var win = GuiWindow()
var lblTitle = Label(x = 6, y = 2, text = a"Hello from REU!", style = FontStyle.BOLD)
var btnClick = Button(x = 6, y = 49, w = 72, h = 14, label = a"Click Me", labelOffX = 12, cellFgBg = PAL_BTN)
var chkFast = CheckBox(x = 86, y = 51, label = a"Beep")

private fun redraw() {
    win.draw {
        clear(PAL_BG)
        lblTitle.draw(this)
        text(92, 2, a"Clicks: $clicks")
        text(6, 12, a"Enable Ultimate 64 REU regs")
        text(6, 21, a"for 48MHz mode")
        text(6, 30, a"Wolin OS: REU multitasking,")
        text(6, 39, a"hires GUI, windows, apps")
        btnClick.draw(this)
        chkFast.draw(this)
    }
}

fun main() {
    win.open(col = 1, row = 2, wCols = 19, hRows = 9, title = a"Wolin OS", fgBg = PAL_BG, chrome = PAL_CHROME)
    win.menuBar {
        menu(a"File") {
            item(1, a"Reset")
            item(2, a"Close")
        }
    }
    redraw()

    win.eventLoop {
        if (btnClick.clicked(this)) {
            if (clicks < 99) clicks++ else clicks = 0
            redraw()
        } else if (chkFast.onEvent(this)) {
            redraw()
        } else if (isMenu(1)) {
            clicks = 0
            redraw()
        } else if (isMenu(2) || isClose()) {
            win.close()
        }
    }
    sysExit()
    while (true) {}
}
