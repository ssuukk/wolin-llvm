// examples/gui_os/app_hello.kt - Welcome & Wolin OS info showcase app
//
// Demonstrates:
//   - Unified Classic Mac window theme & proportional REU WFN1 UTF-8 text
//     (English, Polish, German, Greek, and Russian Cyrillic)
//   - Quick overview of Wolin OS features (48 MHz U64 turbo, Window Switcher,
//     and Task Manager)

package demo.app_hello

import wolin.gui.*
import wolin.os.*

var win = GuiWindow()

private fun redraw() {
    win.draw {
        clear(win.fgBg)
        text(10, 7, u"Welcome to Wolin OS", FontStyle.BOLD)
        line(8, 19, 231, 19, GuiDrawMode.SET)

        text(10, 25, u"Hello! • Cześć! • Grüß dich! • Γεια! • Привет!")
        line(8, 37, 231, 37, GuiDrawMode.SET)

        text(10, 43, u"Preemptive No-KERNAL C64 OS", FontStyle.BOLD)
        text(10, 54, u"320x200 hires GUI, REU apps & UTF-8.")

        text(10, 68, u"Turbo & IEC:", FontStyle.BOLD)
        text(10, 79, u"Uses 48 MHz mode if enabled on U64")
        text(10, 90, u"(auto-drops to 1 MHz for IEC I/O).")

        text(10, 104, u"Window & Task Switcher:", FontStyle.BOLD)
        text(10, 115, u"C=+Space / Ctrl+Space cycles windows,")
        text(10, 126, u"add Shift for reverse, or use Win menu.")
        text(10, 137, u"Open Tasks icon for live task monitor.")
    }
}

private const val HELLO_MENU: MenuEntry[2] = [
    [0, a"File"],
    [1, a"Close"]
]

fun main() {
    win.openColors(
        col = 4, row = 3, wCols = 30, hRows = 21, title = a"Hello",
        lead = GuiColor.PURPLE, bg = GuiColor.WHITE,
        chromeLead = GuiColor.WHITE, chromeBg = GuiColor.PURPLE
    )
    win.menuBarTable(HELLO_MENU, 2)
    redraw()

    win.eventLoop {
        if (isMenu(1) || isClose() || (isKeyDown() && keyChar() == GuiKey.ESC)) {
            win.close()
        }
    }
    sysExit()
    while (true) {}
}
