// examples/gui_os/app_timeprefs.kt - Wall clock, time zone & Meatloaf sync prefs (.wproc)
//
// Lets the user set the shared OS wall clock manually, set Meatloaf's time zone
// (`T-WZ:<IANA-or-POSIX>`), and sync the OS clock from Meatloaf's local ISO time
// (`T-RI`). Shows the current Meatloaf time zone (`T-RZ`) and OS clock.

package demo.app_timeprefs

import wolin.gui.*
import wolin.os.*

private const val WIN_COL: ubyte = 4
private const val WIN_ROW: ubyte = 3
private const val WIN_W_COLS: ubyte = 28
private const val WIN_H_ROWS: ubyte = 20
private const val WIN_W_PX: uword = 224
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()

private var win = GuiWindow()
private var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 40)
private var btnSync = Button(x = 10, y = 28, w = 124, h = 15, label = a"Sync Meatloaf")
private var btnSet = Button(x = 10, y = 80, w = 90, h = 15, label = a"Set Clock")
private var btnZone = Button(x = 160, y = 110, w = 54, h = 16, label = a"Set TZ")
private var timeBox = TextBox(x = 10, y = 60, w = 204, h = 16, maxLen = 19)
private var tzBox = TextBox(x = 10, y = 110, w = 144, h = 16, maxLen = 27)

@section(".bss") private var bootDevice: ubyte = 0
@section(".bss") private var focus: ubyte = 0
@section(".bss") private var hasClock: bool = false
@section(".bss") private var clockNow: GuiClock
@section(".bss") private var parsedClock: GuiClock
@section(".bss") private var osClockBuf: ubyte[19]
@section(".bss") private var tzValBuf: ubyte[40]
@section(".bss") private var tzValLen: ubyte = 0
@section(".bss") private var timeBuf: ubyte[32]
@section(".bss") private var timeLen: ubyte = 0

private noinline fun formatOsClock() {
    guiWriteDate(osClockBuf, 0, clockNow.year, clockNow.month, clockNow.day)
    osClockBuf[10] = a' '
    guiWriteTime(osClockBuf, 11, clockNow.hour, clockNow.minute, clockNow.second)
}

private noinline fun refreshClock() {
    hasClock = guiClockRead(clockNow)
    if (hasClock) formatOsClock()
}

private noinline fun hitBox(ev: GuiEvent^, x: uword, y: ubyte, w: uword, h: ubyte): bool {
    return ev.x >= x && ev.x < x + w && ev.y >= y && ev.y < y + h
}

// --- Meatloaf IEC commands ---

private noinline fun readMeatloafIso(dev: ubyte): bool {
    val werr: ubyte = iecWriteCh15(dev, a"T-RI")
    if (werr != 0) return false
    val r: uword = iecReadCh15Raw(dev, timeBuf, 31)
    val n: ubyte = r.lo
    val err: ubyte = r.hi ushr 4
    if (err != 0 || n < 19) return false
    timeLen = n
    return true
}

private noinline fun readMeatloafTz(dev: ubyte): bool {
    val werr: ubyte = iecWriteCh15(dev, a"T-RZ")
    tzValLen = 0
    if (werr != 0) return false
    val r: uword = iecReadCh15Raw(dev, tzValBuf, 38)
    val n: ubyte = r.lo
    val err: ubyte = r.hi ushr 4
    if (err != 0 || n == 0) return false
    var k: ubyte = 0
    while (k < n && k < 38) {
        val b: ubyte = tzValBuf[k]
        if (b == 13 || b == 10) break
        k++
    }
    tzValLen = k
    return k > 0
}

// --- Actions ---

private noinline fun syncFromMeatloaf() {
    sb.setText(a"Syncing from Meatloaf...")
    redraw()
    if (!iecProbeMeatloaf(bootDevice)) {
        tzValLen = 0
        sb.setText(a"Meatloaf not found")
        redraw()
        return
    }
    if (!readMeatloafIso(bootDevice)) {
        sb.setText(a"Meatloaf time read failed")
        redraw()
        return
    }
    if (!guiClockParseIso(timeBuf, timeLen, parsedClock)) {
        sb.setText(a"Invalid Meatloaf time")
        redraw()
        return
    }
    if (!guiClockWrite(
            parsedClock.year,
            parsedClock.month,
            parsedClock.day,
            parsedClock.hour,
            parsedClock.minute,
            parsedClock.second
        )
    ) {
        sb.setText(a"Invalid Meatloaf date/time")
        redraw()
        return
    }
    readMeatloafTz(bootDevice)
    refreshClock()
    sb.setText(a"Clock synced from Meatloaf")
    redraw()
}

private noinline fun digitsAt(buf: ubyte[], off: ubyte, count: ubyte): bool {
    for (i: ubyte in 0 until count) {
        if (!guiClockIsDigit(buf[off + i])) return false
    }
    return true
}

private noinline fun applyManualTime() {
    if (timeBox.len < 19) {
        sb.setText(a"Enter YYYY-MM-DD HH:MM:SS")
        redraw()
        return
    }
    val b: ubyte[] = timeBox.buf
    if (!digitsAt(b, 0, 4) || !digitsAt(b, 5, 2) || !digitsAt(b, 8, 2) ||
        !digitsAt(b, 11, 2) || !digitsAt(b, 14, 2) || !digitsAt(b, 17, 2)
    ) {
        sb.setText(a"Invalid date/time format")
        redraw()
        return
    }
    if (b[4] != a'-' || b[7] != a'-' ||
        b[10] != a' ' && b[10] != a'T' ||
        b[13] != a':' || b[16] != a':'
    ) {
        sb.setText(a"Invalid date/time format")
        redraw()
        return
    }
    val year: uword = guiClockPair(b, 0).toUword() * 100 + guiClockPair(b, 2).toUword()
    val month: ubyte = guiClockPair(b, 5)
    val day: ubyte = guiClockPair(b, 8)
    val hour: ubyte = guiClockPair(b, 11)
    val minute: ubyte = guiClockPair(b, 14)
    val second: ubyte = guiClockPair(b, 17)
    if (!guiClockWrite(year, month, day, hour, minute, second)) {
        sb.setText(a"Invalid date/time value")
        redraw()
        return
    }
    refreshClock()
    sb.setText(a"OS clock set")
    redraw()
}

private noinline fun applyTimezone() {
    if (tzBox.len == 0) {
        sb.setText(a"Enter a time zone first")
        redraw()
        return
    }
    sb.setText(a"Setting Meatloaf time zone...")
    redraw()
    if (!iecProbeMeatloaf(bootDevice)) {
        tzValLen = 0
        sb.setText(a"Meatloaf not found")
        redraw()
        return
    }
    timeBuf[0] = a'T'
    timeBuf[1] = a'-'
    timeBuf[2] = a'W'
    timeBuf[3] = a'Z'
    timeBuf[4] = a':'
    var i: ubyte = 0
    while (i < tzBox.len && i < 27) {
        timeBuf[5 + i] = tzBox.buf[i]
        i++
    }
    val werr: ubyte = iecWriteCh15Bytes(bootDevice, timeBuf, 5 + i)
    var ok: bool = false
    if (werr == 0) {
        val (err, n) = iecReadCh15Status(bootDevice, timeBuf, 31)
        if (err == 0 && n >= 2 && timeBuf[0] == a'0' && timeBuf[1] == a'0') {
            ok = true
        }
    }
    readMeatloafTz(bootDevice)
    if (ok) {
        sb.setText(a"Time zone set; sync to update clock")
    } else {
        sb.setText(a"Time zone set failed")
    }
    redraw()
}

private noinline fun redraw() {
    timeBox.focused = focus == 1
    tzBox.focused = focus == 2
    win.draw {
        clear(win.fgBg)

        text(10, 4, a"OS Clock:", FontStyle.BOLD)
        if (hasClock) {
            textBytes(74, 4, osClockBuf, 0, 19, FontStyle.BOLD)
        } else {
            text(74, 4, a"not set", FontStyle.NORMAL)
        }
        text(10, 15, a"Meatloaf TZ:", FontStyle.BOLD)
        if (tzValLen > 0) {
            var n: ubyte = tzValLen
            if (n > 24) n = 24
            textBytes(86, 15, tzValBuf, 0, n, FontStyle.NORMAL)
        } else {
            text(86, 15, a"--", FontStyle.NORMAL)
        }

        btnSync.draw(this)
        text(10, 50, a"Set time (YYYY-MM-DD HH:MM:SS):", FontStyle.NORMAL)
        timeBox.draw(this)
        btnSet.draw(this)
        text(10, 100, a"Time zone (IANA or POSIX):", FontStyle.NORMAL)
        tzBox.draw(this)
        btnZone.draw(this)
        sb.draw(this)
    }
}

private const val TIMEPREFS_MENU: MenuEntry[10] = [
    [0, a"Time"],
    [1, a"Sync Meatloaf"],
    [2, a"Set Clock"],
    [3, a"Set Zone"],
    [4, a"Close"],
    [0, a"Edit"],
    [10, a"Cut"],
    [11, a"Copy"],
    [12, a"Paste"],
    [13, a"Select All"]
]

fun main() {
    val bd: ubyte = guiBootDevice
    bootDevice = if (bd >= 8 && bd <= 30) bd else 8
    focus = 1

    win.openColors(
        col = WIN_COL, row = WIN_ROW, wCols = WIN_W_COLS, hRows = WIN_H_ROWS,
        title = a"Time Prefs",
        lead = GuiColor.BLACK, bg = GuiColor.WHITE,
        chromeLead = GuiColor.BLACK, chromeBg = GuiColor.WHITE
    )
    win.menuBarTable(TIMEPREFS_MENU, 10)
    refreshClock()
    if (iecProbeMeatloaf(bootDevice)) {
        readMeatloafTz(bootDevice)
        sb.setText(a"Ready - Meatloaf connected")
    } else {
        tzValLen = 0
        sb.setText(a"Meatloaf not found - set time manually")
    }
    redraw()

    win.eventLoop(50) {
        if (isTimeout()) {
            refreshClock()
            if (win.running) redraw()
        } else if (isClose() || isMenu(4)) {
            win.close()
        } else if (isMenu(1)) {
            syncFromMeatloaf()
        } else if (isMenu(2)) {
            applyManualTime()
        } else if (isMenu(3)) {
            applyTimezone()
        } else if (isMenu(10)) {
            if (focus == 1 && timeBox.cut()) redraw()
            else if (focus == 2 && tzBox.cut()) redraw()
        } else if (isMenu(11)) {
            if (focus == 1) timeBox.copy()
            else if (focus == 2) tzBox.copy()
        } else if (isMenu(12)) {
            if (focus == 1 && timeBox.paste()) redraw()
            else if (focus == 2 && tzBox.paste()) redraw()
        } else if (isMenu(13)) {
            if (focus == 1 && timeBox.selectAll()) redraw()
            else if (focus == 2 && tzBox.selectAll()) redraw()
        } else if (this.type == GuiEventType.MOUSE_MOVE || isMouseUp()) {
            if (timeBox.onEvent(this) || tzBox.onEvent(this)) {
                redraw()
            }
        } else if (isMouseDown()) {
            if (hitBox(this, timeBox.x, timeBox.y, timeBox.w, timeBox.h)) {
                focus = 1
                timeBox.focused = true
                tzBox.focused = false
                timeBox.onEvent(this)
                redraw()
            } else if (hitBox(this, tzBox.x, tzBox.y, tzBox.w, tzBox.h)) {
                focus = 2
                timeBox.focused = false
                tzBox.focused = true
                tzBox.onEvent(this)
                redraw()
            } else if (btnSync.onEvent(this)) {
                syncFromMeatloaf()
            } else if (btnSet.onEvent(this)) {
                applyManualTime()
            } else if (btnZone.onEvent(this)) {
                applyTimezone()
            } else if (focus != 0) {
                focus = 0
                redraw()
            }
        } else if (isKeyDown()) {
            val key: ubyte = keyChar()
            when (focus) {
                1 -> {
                    if (key == GuiKey.RETURN) {
                        applyManualTime()
                    } else if (timeBox.onEvent(this)) {
                        redraw()
                    }
                }
                2 -> {
                    if (key == GuiKey.RETURN) {
                        applyTimezone()
                    } else if (tzBox.onEvent(this)) {
                        redraw()
                    }
                }
                else -> {}
            }
        }
    }
    sysExit()
    while (true) {}
}
