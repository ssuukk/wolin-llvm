// examples/gui_os/kernel.kt - Resident Wolin GUI OS Microkernel ($0801-$5FFF)
//
// Boots into no-KERNAL ($01 = $35) VIC Bank 3 320x200 hires mode with
// 48 MHz Ultimate 64 turbo, spawns the 50 Hz hardware-cursor Input Driver
// and Display Server (REU Bank 5), then launches the startup script runner
// (START, REU Bank 15 HELLO fallback) on the airy cyan desktop.

package demo.gui_os

import c64.vic.*
import wolin.gui.*
import wolin.os.*

private var fnStart: ubyte[6] = a"START"
private const val HELLO_APP_BANK: ubyte = 15
private var kernalLastDev: ubyte^0x00ba

private fun bootAppsTask(arg: uword) {
    guiIecInit()
    var launched: bool = false
    if (guiIecAnyDevice()) {
        val tid: ubyte = osLoadGuiProcessFromIec(guiBootDevice, addrOf(fnStart), 5, 2)
        if (tid != TASK_NONE) {
            launched = true
        }
    }
    if (!launched) {
        // Launch pre-packed "Hello" showcase app from REU Bank 15.
        osLoadProcessFromReu(HELLO_APP_BANK, 2)
    }
    osTaskExit()
}

fun main() {
    // Preserve boot device from boot.prg ($02D8) or KERNAL $00BA before process ZP swaps.
    var dev: ubyte = guiBootDevice
    if (dev < 8 || dev > 30) {
        dev = kernalLastDev
        if (dev < 8 || dev > 30) dev = 8
        guiBootDevice = dev
    }
    guiInitVideo(Color.LIGHT_BLUE, Color.BLACK, Color.WHITE)
    guiIecDevValid = 0
    if (osInit(useKernalIrq = false)) {
        guiEventsInit()

        // Bank 5: Display Server / Window Manager (priority 5)
        val srvBank: ubyte = osAllocProcBank()
        if (srvBank != 0) {
            osLoadProcessFromReu(srvBank, 5)
        }

        // Bank 6: Shared Libraries (.wlib slots 0..7: GUIKIT, IECLIB, CLIPLIB)
        val libBank: ubyte = osAllocProcBank()
        if (libBank != 0) {
            osLibInit(libBank)
        }

        // Priority 6 resident 50 Hz input + hardware sprite cursor driver
        osSpawn(guiInputTask, 0, 6)
        // Priority 1 one-shot launcher opening the initial Hello window
        osSpawn(bootAppsTask, 0, 1)
        osStart()
    }
    while (true) {}
}
