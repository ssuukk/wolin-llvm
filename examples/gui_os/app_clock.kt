// examples/gui_os/app_clock.kt - Wall clock / uptime .wproc app (classic Mac style)

package demo.app_clock

import wolin.gui.*
import wolin.os.*

var win = GuiWindow()
var secs: ubyte = 0
var mins: ubyte = 0
var barCanvas = Canvas(x = 8, y = 32, w = 128, h = 16, style = GuiBoxStyle.SUNKEN)
var wallValid: bool = false
var wallClock: GuiClock
@section(".bss") private var dateBuf: ubyte[10]
@section(".bss") private var timeBuf: ubyte[8]

private noinline fun formatWall() {
    guiWriteDate(dateBuf, 0, wallClock.year, wallClock.month, wallClock.day)
    guiWriteTime(timeBuf, 0, wallClock.hour, wallClock.minute, wallClock.second)
}

private fun redraw() {
    val barW: uword = if (wallValid) {
        (wallClock.second.toUword() * 124) / 60
    } else {
        (secs.toUword() * 124) / 60
    }
    win.draw {
        clear(win.fgBg)
        if (wallValid) {
            textBytes(10, 7, dateBuf, 0, 10, FontStyle.BOLD)
            textBytes(10, 19, timeBuf, 0, 8, FontStyle.BOLD)
        } else {
            text(10, 9, a"Uptime: $mins m $secs s", style = FontStyle.BOLD)
        }
        cellColor(1, 4, 16, 2, guiColor(GuiColor.CYAN, GuiColor.BLUE))
        barCanvas.draw(this)
        if (barW > 0) {
            fillRect(10, 34, barW, 12, GuiDrawMode.SET)
        }
    }
}

private const val CLOCK_MENU: MenuEntry[3] = [
    [0, a"Clock"],
    [1, a"Reset"],
    [2, a"Close"]
]

fun main() {
    win.openColors(
        col = 14, row = 5, wCols = 18, hRows = 8, title = a"Clock",
        lead = GuiColor.WHITE, bg = GuiColor.BLUE,
        chromeLead = GuiColor.LIGHT_BLUE, chromeBg = GuiColor.BLUE
    )
    win.menuBarTable(CLOCK_MENU, 3)
    redraw()

    win.eventLoop(50) {
        if (isTimeout()) {
            secs++
            if (secs >= 60) {
                secs = 0
                if (mins < 99) mins++ else mins = 0
            }
            wallValid = guiClockRead(wallClock)
            if (wallValid) formatWall()
            redraw()
        } else if (isMenu(1)) {
            secs = 0
            mins = 0
            redraw()
        } else if (isMenu(2) || isClose()) {
            win.close()
        }
    }
    sysExit()
    while (true) {}
}
