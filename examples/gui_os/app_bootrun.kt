// examples/gui_os/app_bootrun.kt - Headless STARTUP script runner (deployed as START)
//
// Reads `STARTUP` from the boot path (SEQ file, channel 2), closes it, then
// executes one target per line via sysGuiIec EXEC: a boot-path-relative file
// name or a URL with a scheme (`://`). Blank lines and lines starting with
// `#` or `;` are ignored. Falls back to launching HELLO (IEC, then REU Bank
// 15) when no script command launched anything, then exits.

package demo.app_bootrun

import wolin.gui.*
import wolin.os.*

private const val STARTUP_BUF_MAX: uword = 800

private var scriptBuf: ubyte[uword, 800]
private var scriptLen: uword = 0
private var bootPath: ubyte[96]
private var bootPathLen: ubyte = 0
private var nameBuf: ubyte[128]
private var fnStartup: ubyte[8] = a"STARTUP"
private var fnHello: ubyte[6] = a"HELLO"

private fun bootDevice(): ubyte {
    val d: ubyte = guiBootDevice
    return if (d >= 8 && d <= 30) d else 8
}

private noinline fun readBootPath() {
    sysGuiBatchLock()
    val n: ubyte = guiIecOpBootPath(0)
    var i: ubyte = 0
    while (i < n && i < 95) {
        bootPath[i] = guiSysBatchBuf[i.toUword()]
        i++
    }
    sysGuiBatchUnlock()
    bootPathLen = i
    if (bootPathLen > 0 && bootPath[bootPathLen - 1] != 0x2f && bootPathLen < 95) {
        bootPath[bootPathLen] = 0x2f
        bootPathLen++
    }
    bootPath[bootPathLen] = 0
}

// Build bootPath + [name] into nameBuf; returns length.
private noinline fun buildPath(name: ubyte[], nameLen: ubyte): ubyte {
    var p: ubyte = 0
    var i: ubyte = 0
    while (i < bootPathLen && p < 120) {
        nameBuf[p] = bootPath[i]
        p++
        i++
    }
    i = 0
    while (i < nameLen && p < 120) {
        nameBuf[p] = name[i]
        p++
        i++
    }
    return p
}

private noinline fun execStaged(dev: ubyte, len: ubyte): bool {
    if (len == 0 || len > 127) return false
    sysGuiBatchLock()
    var k: ubyte = 0
    while (k < len) {
        guiSysBatchBuf[k.toUword()] = nameBuf[k]
        k++
    }
    val res: uword = guiIecOpExec(dev, 2, len)
    sysGuiBatchUnlock()
    return res.lo != 0xff
}

private noinline fun loadScript(dev: ubyte): bool {
    var p: ubyte = 0
    var i: ubyte = 0
    while (i < bootPathLen && p < 120) {
        nameBuf[p] = bootPath[i]
        p++
        i++
    }
    i = 0
    while (i < 7 && p < 123) {
        nameBuf[p] = fnStartup[i]
        p++
        i++
    }
    // ",S,R" requests a sequential read on 1541/SD2IEC/Meatloaf.
    nameBuf[p] = 0x2c
    p++
    nameBuf[p] = 0x53
    p++
    nameBuf[p] = 0x2c
    p++
    nameBuf[p] = 0x52
    p++

    sysGuiBatchLock()
    var c: ubyte = 0
    while (c < p) {
        guiSysBatchBuf[c.toUword()] = nameBuf[c]
        c++
    }
    val openErr: ubyte = guiIecOpOpen(dev, 2, p)
    sysGuiBatchUnlock()
    if (openErr != 0) {
        guiIecOpClose(dev, 2)
        return false
    }

    var total: uword = 0
    var done: bool = false
    while (!done) {
        sysGuiBatchLock()
        val r: uword = guiIecOpRead(dev, 2, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi
        var k: ubyte = 0
        while (k < got) {
            if (total < STARTUP_BUF_MAX) {
                scriptBuf[total] = guiSysBatchBuf[k.toUword()]
                total++
            }
            k++
        }
        sysGuiBatchUnlock()
        val err: ubyte = hi ushr 4
        val eof: bool = (hi & 1) != 0
        if (err != 0 || eof || got == 0 || total >= STARTUP_BUF_MAX) done = true
    }
    guiIecOpClose(dev, 2)
    scriptLen = total
    return total > 0
}

private noinline fun hasUrlScheme(start: uword, end: uword): bool {
    var i: uword = start
    while (i + 2 < end && i - start < 16) {
        if (scriptBuf[i] == 0x3a &&
            scriptBuf[i + 1] == 0x2f &&
            scriptBuf[i + 2] == 0x2f
        ) return true
        i++
    }
    return false
}

private noinline fun launchLine(dev: ubyte, start: uword, end: uword): bool {
    var s: uword = start
    while (s < end && (scriptBuf[s] == 0x20 || scriptBuf[s] == 0x09)) s++
    if (s >= end) return false
    if (scriptBuf[s] == 0x23 || scriptBuf[s] == 0x3b) return false
    var e: uword = end
    while (e > s && (scriptBuf[e - 1] == 0x20 || scriptBuf[e - 1] == 0x09)) e--
    if (e <= s) return false

    var p: ubyte = 0
    var i: ubyte = 0
    if (!hasUrlScheme(s, e)) {
        while (i < bootPathLen && p < 120) {
            nameBuf[p] = bootPath[i]
            p++
            i++
        }
    }
    var idx: uword = s
    while (idx < e && p < 127) {
        nameBuf[p] = scriptBuf[idx]
        p++
        idx++
    }
    return execStaged(dev, p)
}

private noinline fun runScript(dev: ubyte): bool {
    if (!loadScript(dev)) return false
    var didLaunch: bool = false
    var i: uword = 0
    var lineStart: uword = 0
    while (i < scriptLen) {
        val ch: ubyte = scriptBuf[i]
        if (ch == 0x0d || ch == 0x0a) {
            if (i > lineStart) {
                if (launchLine(dev, lineStart, i)) didLaunch = true
            }
            lineStart = i + 1
        }
        i++
    }
    if (lineStart < scriptLen) {
        if (launchLine(dev, lineStart, scriptLen)) didLaunch = true
    }
    return didLaunch
}

private noinline fun launchHello(dev: ubyte): bool {
    val len: ubyte = buildPath(fnHello, 5)
    return execStaged(dev, len)
}

fun main() {
    val dev: ubyte = bootDevice()
    readBootPath()
    var launched: bool = false
    launched = runScript(dev)
    if (!launched) {
        if (!launchHello(dev)) {
            sysExecReu(15, 2)
        }
    }
    sysExit()
    while (true) {}
}
