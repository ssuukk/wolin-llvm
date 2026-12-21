// examples/gui_os/app_clock.kt - Live uptime clock .wproc app (airy Classic Mac style)

package demo.app_clock

import wolin.gui.*
import wolin.os.*

var win = GuiWindow()
var secs: ubyte = 0
var mins: ubyte = 0
var barCanvas = Canvas(x = 8, y = 24, w = 128, h = 16, style = GuiBoxStyle.SUNKEN)

private fun redraw() {
    val barW: uword = (secs.toUword() * 124) / 60
    win.draw {
        clear(win.fgBg)
        text(10, 9, a"Uptime: $mins m $secs s", style = FontStyle.BOLD)
        cellColor(1, 3, 16, 2, guiColor(GuiColor.CYAN, GuiColor.BLUE))
        barCanvas.draw(this)
        if (barW > 0) {
            fillRect(10, 26, barW, 12, GuiDrawMode.SET)
        }
    }
}

fun main() {
    win.openColors(
        col = 14, row = 5, wCols = 18, hRows = 8, title = a"Clock",
        lead = GuiColor.WHITE, bg = GuiColor.BLUE,
        chromeLead = GuiColor.LIGHT_BLUE, chromeBg = GuiColor.BLUE
    )
    win.menuBar {
        menu(a"Clock") {
            item(1, a"Reset")
            item(2, a"Close")
        }
    }
    redraw()

    var ev: GuiEvent
    while (win.running) {
        if (guiWaitEvent(ev, 50)) {
            if (ev.isMenu(1)) {
                secs = 0
                mins = 0
                redraw()
            } else if (ev.isMenu(2) || ev.isClose()) {
                win.close()
            }
        } else {
            secs++
            if (secs >= 60) {
                secs = 0
                if (mins < 99) mins++ else mins = 0
            }
            redraw()
        }
    }
    sysExit()
    while (true) {}
}
