// examples/gui_os/app_clock.kt - Live uptime clock .wproc app (airy Classic Mac style)

package demo.app_clock

import wolin.gui.*
import wolin.os.*

private const val PAL_WHITE: ubyte = 0x01 // BLACK on WHITE

var win = GuiWindow()
var secs: ubyte = 0
var mins: ubyte = 0
var barCanvas = Canvas(x = 12, y = 26, w = 120, h = 12, style = GuiBoxStyle.SUNKEN)

private fun redraw() {
    val barW: uword = (secs.toUword() * 116) / 60
    win.draw {
        clear(PAL_WHITE)
        text(12, 9, a"Uptime: $mins m $secs s", style = FontStyle.BOLD)
        barCanvas.draw(this)
        if (barW > 0) {
            fillRect(14, 28, barW, 8, GuiDrawMode.SET)
        }
    }
}

fun main() {
    win.open(col = 14, row = 5, wCols = 18, hRows = 8, title = a"Clock", fgBg = PAL_WHITE, chrome = PAL_WHITE)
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
