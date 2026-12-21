// examples/gui_os/app_hello.kt - Airy Classic Mac & UTF-8 showcase app
//
// Demonstrates:
//   - Unified BLACK-on-WHITE Classic Mac theme & generous padding
//   - Native `u"..."` UTF-8 string literals rendered from the REU WFN1 font
//     (English, Polish, Greek, and Russian Cyrillic)
//   - Declarative DrawBatch, MenuBar, Button & CheckBox widgets

package demo.app_hello

import wolin.gui.*
import wolin.os.*

var clicks: ubyte = 0
var win = GuiWindow()
var lblTitle = Label(x = 10, y = 7, text = u"Wolin OS • UTF-8", style = FontStyle.BOLD)
var btnClick = Button(x = 10, y = 73, w = 74, h = 16, label = a"Click Me", labelOffX = 12, labelOffY = 4)
var chkFast = CheckBox(x = 96, y = 76, label = a"Beep")

private fun redraw() {
    win.draw {
        clear(win.fgBg)
        lblTitle.draw(this)
        text(120, 7, u"Clicks: $clicks")
        line(6, 19, 177, 19, GuiDrawMode.SET)
        text(10, 25, u"EN: Hello, World!")
        text(10, 37, u"GR: Γεια σου, κόσμε!")
        text(10, 49, u"RU: Привет, мир!")
        text(10, 61, u"PL: Cześć, świecie!")
        btnClick.draw(this)
        chkFast.draw(this)
    }
}

fun main() {
    win.openColors(
        col = 8, row = 4, wCols = 23, hRows = 14, title = a"Hello",
        lead = GuiColor.PURPLE, bg = GuiColor.WHITE,
        chromeLead = GuiColor.WHITE, chromeBg = GuiColor.PURPLE
    )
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
