// examples/gui_os/app_tasks.kt - Live Task & REU Memory Monitor (.wproc, REU Bank 11)
//
// Launched from the "Wolin -> Task Info" menu or the "Tasks" desktop icon.
// Refreshes every 3 seconds (150 ticks) using blocking guiWaitEvent timeout.

package demo.app_tasks

import wolin.gui.*
import wolin.os.*

private const val TM_MAX_TASKS: ubyte = 16

var win = GuiWindow()

private fun stateLabel(st: ubyte): string {
    if (st == 2) return a"RUN"
    if (st == 1) return a"RDY"
    if (st == 3) return a"SLP"
    if (st == 4) return a"WAIT"
    return a"?"
}

private fun redraw() {
    var active: ubyte = 0
    for (t: ubyte in 0 until TM_MAX_TASKS) {
        val info: uword = sysGuiTaskInfo(t)
        if ((info.lo & 0x0f) != 0) active++
    }
    val totalBanks: uword = sysGuiMemInfo(0)
    val usedBanks: uword = sysGuiMemInfo(1)
    val freeBanks: uword = sysGuiMemInfo(2)
    val totalKb: uword = totalBanks shl 6
    val me: ubyte = sysCurrentTask()

    win.draw {
        clear(win.fgBg)
        // Cyan summary header strip (rows 0..4, y=0..39) above light-green task list
        cellColor(0, 0, 30, 5, guiColor(GuiColor.CYAN, GuiColor.BLACK))
        text(10, 6, a"Active Tasks: $active / 16", FontStyle.BOLD)
        text(10, 18, a"REU: $totalBanks banks ($totalKb KB)")
        text(10, 29, a"Proc banks used: $usedBanks   free: $freeBanks")
        line(6, 39, 233, 39, GuiDrawMode.SET)

        var rowY: ubyte = 46
        var shown: ubyte = 0
        var i: ubyte = 0
        while (i < TM_MAX_TASKS && shown < 7) {
            val info: uword = sysGuiTaskInfo(i)
            val packed: ubyte = info.lo
            val st: ubyte = packed & 0x0f
            if (st != 0) {
                val prio: ubyte = packed ushr 4
                val bank: ubyte = info.hi
                val stStr: string = stateLabel(st)
                if (bank == 0) {
                    if (i == me) {
                        text(10, rowY, a"T$i  P$prio  RES  $stStr *", FontStyle.MONO)
                    } else {
                        text(10, rowY, a"T$i  P$prio  RES  $stStr", FontStyle.MONO)
                    }
                } else {
                    if (i == me) {
                        text(10, rowY, a"T$i  P$prio  B$bank   $stStr *", FontStyle.MONO)
                    } else {
                        text(10, rowY, a"T$i  P$prio  B$bank   $stStr", FontStyle.MONO)
                    }
                }
                rowY = rowY + 11
                shown++
            }
            i++
        }
    }
}

private const val TASKS_MENU: MenuEntry[3] = [
    [0, a"Tasks"],
    [1, a"Refresh"],
    [2, a"Close"]
]

fun main() {
    win.openColors(
        col = 5, row = 4, wCols = 30, hRows = 18, title = a"Task Manager",
        lead = GuiColor.LIGHT_GREEN, bg = GuiColor.BLACK
    )
    win.menuBarTable(TASKS_MENU, 3)
    redraw()

    win.eventLoop(150) {
        if (isTimeout()) {
            redraw()
        } else if (isMenu(1)) {
            redraw()
        } else if (isMenu(2) || isClose()) {
            win.close()
        }
    }
    sysExit()
    while (true) {}
}
