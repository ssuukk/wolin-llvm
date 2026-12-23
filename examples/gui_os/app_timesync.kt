// examples/gui_os/app_timesync.kt - Headless Meatloaf wall-clock sync (no window)
//
// Launched by the STARTUP script runner. Probes Meatloaf (`X?` -> `09,...`),
// requests `T-RI` (ISO local time `YYYY-MM-DDTHH:MM:SS DDD\r`) on channel 15,
// stores it in the shared GUI wall clock, then exits and frees its REU bank.

package demo.app_timesync

import wolin.gui.*
import wolin.os.*

private var cmdProbe: ubyte[3] = a"X?"
private var cmdTime: ubyte[5] = a"T-RI"
private var timeBuf: ubyte[32]
private var timeLen: ubyte = 0
private var clock: GuiClock

private fun bootDevice(): ubyte {
    val d: ubyte = guiBootDevice
    return if (d >= 8 && d <= 30) d else 8
}

private noinline fun probeMeatloaf(dev: ubyte): bool {
    sysGuiBatchLock()
    guiSysBatchBuf[0] = cmdProbe[0]
    guiSysBatchBuf[1] = cmdProbe[1]
    val werr: ubyte = guiIecOpWrite(dev, 15, 2)
    var ok: bool = false
    if (werr == 0) {
        val r: uword = guiIecOpRead(dev, 15, 8)
        val n: ubyte = r.lo
        val err: ubyte = r.hi ushr 4
        if (err == 0 && n >= 2 &&
            guiSysBatchBuf[0] == 0x30 && guiSysBatchBuf[1] == 0x39
        ) {
            ok = true
        }
    }
    sysGuiBatchUnlock()
    return ok
}

private noinline fun readIsoTime(dev: ubyte): bool {
    sysGuiBatchLock()
    var i: ubyte = 0
    while (i < 4) {
        guiSysBatchBuf[i.toUword()] = cmdTime[i]
        i++
    }
    val werr: ubyte = guiIecOpWrite(dev, 15, 4)
    var ok: bool = false
    if (werr == 0) {
        val r: uword = guiIecOpRead(dev, 15, 31)
        val n: ubyte = r.lo
        val err: ubyte = r.hi ushr 4
        if (err == 0 && n >= 19) {
            var k: ubyte = 0
            while (k < n && k < 31) {
                timeBuf[k] = guiSysBatchBuf[k.toUword()]
                k++
            }
            timeLen = n
            ok = true
        }
    }
    sysGuiBatchUnlock()
    return ok
}

fun main() {
    val dev: ubyte = bootDevice()
    if (probeMeatloaf(dev) && readIsoTime(dev)) {
        if (guiClockParseIso(timeBuf, timeLen, clock)) {
            guiClockWrite(
                clock.year,
                clock.month,
                clock.day,
                clock.hour,
                clock.minute,
                clock.second
            )
        }
    }
    sysExit()
    while (true) {}
}
