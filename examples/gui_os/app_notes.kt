// examples/gui_os/app_notes.kt - Airy Classic Mac Notes .wproc app

package demo.app_notes

import wolin.gui.*
import wolin.os.*

var win = GuiWindow()
var lblPrompt = Label(x = 10, y = 8, text = a"Quick note:", style = FontStyle.BOLD)
var inputBox = TextBox(x = 10, y = 22, w = 156, h = 16, maxLen = 22)

private fun redraw() {
    win.draw {
        clear(win.fgBg)
        lblPrompt.draw(this)
        inputBox.draw(this)
    }
}

fun main() {
    win.openColors(
        col = 10, row = 9, wCols = 22, hRows = 8, title = a"Notes",
        lead = GuiColor.BLACK, bg = GuiColor.YELLOW,
        chromeLead = GuiColor.BROWN, chromeBg = GuiColor.YELLOW
    )
    win.menuBar {
        menu(a"Edit") {
            item(1, a"Clear")
            item(2, a"Close")
        }
    }
    redraw()

    win.eventLoop {
        if (inputBox.onEvent(this)) {
            redraw()
        } else if (isMenu(1)) {
            inputBox.clear()
            redraw()
        } else if (isMenu(2) || isClose()) {
            win.close()
        }
    }
    sysExit()
    while (true) {}
}
