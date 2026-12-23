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

private noinline fun put2(var dst: ubyte[], off: ubyte, v: ubyte) {
    var t: ubyte = v
    var tens: ubyte = 0
    while (t >= 10) {
        t = t - 10
        tens++
    }
    dst[off] = 0x30 + tens
    dst[off + 1] = 0x30 + t
}

private noinline fun formatWall() {
    val hi: ubyte = (wallClock.year / 100).toUbyte()
    val lo: ubyte = (wallClock.year % 100).toUbyte()
    put2(dateBuf, 0, hi)
    put2(dateBuf, 2, lo)
    dateBuf[4] = 0x2d
    put2(dateBuf, 5, wallClock.month)
    dateBuf[7] = 0x2d
    put2(dateBuf, 8, wallClock.day)
    put2(timeBuf, 0, wallClock.hour)
    timeBuf[2] = 0x3a
    put2(timeBuf, 3, wallClock.minute)
    timeBuf[5] = 0x3a
    put2(timeBuf, 6, wallClock.second)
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
            wallValid = guiClockRead(wallClock)
            if (wallValid) formatWall()
            redraw()
        }
    }
    sysExit()
    while (true) {}
}
