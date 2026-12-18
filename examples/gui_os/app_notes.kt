// examples/gui_os/app_notes.kt - Declarative TextBox notes app
//
// Features:
//   - Overlapping draggable window with BLACK on YELLOW palette (zero color clash!)
//   - Live CIA1 keyboard typing + Backspace via the `TextBox` widget
//   - Top Menu Bar "Edit" menu with "Clear" (1) and "Close" (2)

package demo.app_notes

import wolin.gui.*
import wolin.os.*

private const val PAL_BG: ubyte = (GuiColor.BLACK shl 4) | GuiColor.YELLOW
private const val PAL_CHROME: ubyte = (GuiColor.BLACK shl 4) | GuiColor.LIGHT_GRAY

var win = GuiWindow()
var lblPrompt = Label(x = 6, y = 4, text = a"Type here:", style = FontStyle.BOLD)
var inputBox = TextBox(x = 6, y = 16, w = 148, h = 14, maxLen = 22)

private fun redraw() {
    win.draw {
        clear(PAL_BG)
        lblPrompt.draw(this)
        inputBox.draw(this)
    }
}

fun main() {
    win.open(col = 18, row = 11, wCols = 20, hRows = 6, title = a"Notes", fgBg = PAL_BG, chrome = PAL_CHROME)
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
