// examples/gui_os/app_timesync.kt - Headless Meatloaf wall-clock sync (no window)
//
// Launched by the STARTUP script runner. Probes Meatloaf (`X?` -> `09,...`),
// requests `T-RI` (ISO local time `YYYY-MM-DDTHH:MM:SS DDD\r`) on channel 15,
// stores it in the shared GUI wall clock, then exits and frees its REU bank.

package demo.app_timesync

import wolin.gui.*
import wolin.os.*

private var timeBuf: ubyte[32]
private var clock: GuiClock

private noinline fun readIsoTime(dev: ubyte): ubyte {
    val werr: ubyte = iecWriteCh15(dev, a"T-RI")
    if (werr != 0) return 0
    val r: uword = iecReadCh15Raw(dev, timeBuf, 31)
    val n: ubyte = r.lo
    if ((r.hi ushr 4) != 0 || n < 19) return 0
    return n
}

fun main() {
    val dev: ubyte = if (guiBootDevice >= 8 && guiBootDevice <= 30) guiBootDevice else 8
    var n: ubyte = 0
    if (iecProbeMeatloaf(dev)) n = readIsoTime(dev)
    if (n > 0 && guiClockParseIso(timeBuf, n, clock)) {
        guiClockWrite(
            clock.year,
            clock.month,
            clock.day,
            clock.hour,
            clock.minute,
            clock.second
        )
    }
    sysExit()
    while (true) {}
}
