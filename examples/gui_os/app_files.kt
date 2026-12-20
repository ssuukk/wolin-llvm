// examples/gui_os/app_files.kt - "Volumes" File & App Browser (.wproc, REU Bank 10)
//
// Primary showcase window on boot: airy Cult64 / Classic Mac browser layout
// featuring PathBar, 12px-pitch ListView with mini-icons & type column,
// 9px right-hand ScrollBar, and bottom StatusBar with 3-dot resize grip.
//
// Clicking a selected row (or pressing Return) navigates into `/Apps` or `/REU`
// and launches desktop `.wproc` apps straight from REU banks.

package demo.app_files

import wolin.gui.*
import wolin.os.*

private const val PAL_WHITE: ubyte = 0x01 // BLACK on WHITE
private const val VIEW_ROOT: ubyte = 0
private const val VIEW_APPS: ubyte = 1
private const val VIEW_REU: ubyte = 2

var win = GuiWindow()
var currentView: ubyte = VIEW_ROOT

var pathBar = PathBar(x = 1, y = 0, w = 214, path = a"/")
var list = ListView(x = 1, y = 18, w = 203, visibleRows = 7, rowHeight = 12, bordered = false, subColX = 112)
var scrollBar = ScrollBar(x = 205, y = 15, h = 98, total = 4, visible = 7, scrollPos = 0)
var statusBar = StatusBar(x = 1, y = 113, w = 214, text = a"4 items")

private fun loadView(view: ubyte) {
    currentView = view
    list.clearItems()
    if (view == VIEW_ROOT) {
        pathBar.path = a"/"
        list.addItem(a"REU RAM", a"-- Volume", ListIcon.VOLUME)
        list.addItem(a"Apps", a"-- Folder", ListIcon.FOLDER)
        list.addItem(a"Drive 8", a"-- IEC", ListIcon.VOLUME)
        list.addItem(a"Tasks", a"-- System", ListIcon.APP)
        scrollBar.total = 4
        statusBar.text = a"4 items"
    } else if (view == VIEW_APPS) {
        pathBar.path = a"/Apps"
        list.addItem(a"..", a"-- Parent", ListIcon.FOLDER)
        list.addItem(a"Hello", a"-- App", ListIcon.APP)
        list.addItem(a"Clock", a"-- App", ListIcon.APP)
        list.addItem(a"Notes", a"-- App", ListIcon.APP)
        list.addItem(a"Calc", a"-- App", ListIcon.APP)
        scrollBar.total = 5
        statusBar.text = a"5 items"
    } else {
        pathBar.path = a"/REU"
        list.addItem(a"..", a"-- Parent", ListIcon.FOLDER)
        list.addItem(a"System Font", a"WFN1 UTF8", ListIcon.APP)
        list.addItem(a"GUI Server", a"Bank 5", ListIcon.APP)
        list.addItem(a"App Banks", a"Banks 6-11", ListIcon.VOLUME)
        scrollBar.total = 4
        statusBar.text = a"4 items"
    }
}

private fun redraw() {
    val totalKb: uword = sysGuiMemInfo(0) shl 6
    val freeBanks: uword = sysGuiMemInfo(2)
    win.draw {
        clear(PAL_WHITE)
        pathBar.draw(this)
        list.draw(this)
        scrollBar.draw(this)
        if (currentView == VIEW_REU) {
            text(12, 74, a"Total REU: $totalKb KB  Free banks: $freeBanks")
        }
        statusBar.draw(this)
    }
}

private fun activateSelected() {
    val idx: ubyte = list.selected
    if (currentView == VIEW_ROOT) {
        if (idx == 0) {
            loadView(VIEW_REU)
        } else if (idx == 1) {
            loadView(VIEW_APPS)
        } else if (idx == 2) {
            loadView(VIEW_APPS)
        } else if (idx == 3) {
            sysExecReu(11, 2)
        }
        redraw()
    } else if (currentView == VIEW_APPS) {
        if (idx == 0) {
            loadView(VIEW_ROOT)
            redraw()
        } else if (idx == 1) {
            sysExecReu(6, 2)
        } else if (idx == 2) {
            sysExecReu(7, 2)
        } else if (idx == 3) {
            sysExecReu(8, 2)
        } else if (idx == 4) {
            sysExecReu(9, 2)
        }
    } else {
        if (idx == 0) {
            loadView(VIEW_ROOT)
            redraw()
        }
    }
}

fun main() {
    // Centered on the 40x25 desktop: cols 6..32, rows 3..20 (leaves left & right icons visible!)
    win.open(col = 6, row = 3, wCols = 27, hRows = 18, title = a"Volumes", fgBg = PAL_WHITE, chrome = PAL_WHITE)
    win.menuBar {
        menu(a"File") {
            item(1, a"Open")
            item(2, a"Parent")
            item(3, a"Close")
        }
        menu(a"Go") {
            item(10, a"Volumes /")
            item(11, a"Apps")
            item(12, a"REU RAM")
        }
    }
    loadView(VIEW_ROOT)
    redraw()

    win.eventLoop {
        if (list.onEvent(this)) {
            if (list.activated) {
                activateSelected()
            } else {
                redraw()
            }
        } else if (scrollBar.onEvent(this)) {
            redraw()
        } else if (pathBar.clicked(this) && currentView != VIEW_ROOT) {
            loadView(VIEW_ROOT)
            redraw()
        } else if (isMenu(1)) {
            activateSelected()
        } else if (isMenu(2) || isMenu(10)) {
            loadView(VIEW_ROOT)
            redraw()
        } else if (isMenu(11)) {
            loadView(VIEW_APPS)
            redraw()
        } else if (isMenu(12)) {
            loadView(VIEW_REU)
            redraw()
        } else if (isMenu(3) || isClose()) {
            win.close()
        }
    }
    sysExit()
    while (true) {}
}
