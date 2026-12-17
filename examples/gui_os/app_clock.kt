// examples/gui_os/app_clock.kt - Live uptime clock .wproc app
//
// Demonstrates timeout-driven periodic updates (`guiWaitEvent(ev, 50)`)
// alongside `Canvas` + custom bar graph drawing.

package demo.app_clock

import wolin.gui.*
import wolin.os.*

private const val PAL_BG: ubyte = (GuiColor.LIGHT_GREEN shl 4) | GuiColor.BLACK
private const val PAL_CHROME: ubyte = (GuiColor.BLACK shl 4) | GuiColor.LIGHT_GRAY

var win = GuiWindow()
var secs: ubyte = 0
var mins: ubyte = 0
var barCanvas = Canvas(x = 8, y = 20, w = 104, h = 10, style = GuiBoxStyle.SUNKEN)

private fun redraw() {
    val barW: uword = (secs.toUword() * 100) / 60
    win.draw {
        clear(PAL_BG)
        text(8, 5, a"Uptime $mins m $secs s", style = FontStyle.BOLD)
        barCanvas.draw(this)
        if (barW > 0) {
            fillRect(10, 22, barW, 6, GuiDrawMode.SET)
        }
    }
}

fun main() {
    win.open(col = 22, row = 2, wCols = 16, hRows = 6, title = a"Clock", fgBg = PAL_BG, chrome = PAL_CHROME)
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
            // 50 ticks (~1 s at 50 Hz) elapsed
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
