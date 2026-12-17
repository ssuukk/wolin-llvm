// examples/gui_os/kernel.kt - Resident Wolin GUI OS Microkernel ($0801-$5FFF)
//
// Boots into no-KERNAL ($01 = $35) VIC Bank 3 320x200 hires mode with
// 48 MHz Ultimate 64 turbo, spawns the 50 Hz hardware-cursor Input Driver
// (1351 mouse on Port 1 + Port 2 joystick + CIA1 keyboard) and Display Server
// (REU Bank 5), then launches desktop `.wproc` apps either from IEC device 8
// (disk.d64 / Meatloaf, zero KERNAL ROM!) or from pre-packed REU Banks 6..9.

package demo.gui_os

import c64.vic.*
import wolin.gui.*
import wolin.os.*

// PETSCII unshifted uppercase == ASCII uppercase (0x41..0x5A) for 1541/Meatloaf!
private var fnHello: ubyte[6] = a"HELLO"
private var fnClock: ubyte[6] = a"CLOCK"
private var fnNotes: ubyte[6] = a"NOTES"
private var fnCalc: ubyte[5] = a"CALC"

private fun bootAppsTask(arg: uword) {
    guiIecInit()
    var loadedFromDisk: bool = false
    if (guiIecAnyDevice()) {
        val t1: ubyte = osLoadGuiProcessFromIec(8, addrOf(fnHello), 5, 2)
        if (t1 != TASK_NONE) {
            loadedFromDisk = true
            osLoadGuiProcessFromIec(8, addrOf(fnClock), 5, 2)
            osLoadGuiProcessFromIec(8, addrOf(fnNotes), 5, 2)
            osLoadGuiProcessFromIec(8, addrOf(fnCalc), 4, 2)
        }
    }
    if (!loadedFromDisk) {
        // Fallback: boot pre-packed apps from REU Banks 6..9.
        var i: ubyte = 0
        while (i < 4) {
            val bank: ubyte = osAllocProcBank()
            if (bank != 0) {
                osLoadProcessFromReu(bank, 2)
                osSleep(6)
            }
            i++
        }
    }
    osTaskExit()
}

fun main() {
    guiInitVideo(Color.DARK_GRAY, Color.BLACK, Color.LIGHT_GRAY)
    if (osInit(useKernalIrq = false)) {
        guiEventsInit()

        // Bank 5: Display Server / Window Manager (priority 5)
        val srvBank: ubyte = osAllocProcBank()
        if (srvBank != 0) {
            osLoadProcessFromReu(srvBank, 5)
        }

        // Priority 6 resident 50 Hz input + hardware sprite cursor driver
        osSpawn(guiInputTask, 0, 6)
        // Priority 1 one-shot app launcher so each app draws its window
        // immediately as soon as it finishes loading from disk/Meatloaf.
        osSpawn(bootAppsTask, 0, 1)
        osStart()
    }
    while (true) {}
}
