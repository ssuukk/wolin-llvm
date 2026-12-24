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
    bootPathLen = iecReadBootPath(bootPath, 95)
    if (bootPathLen > 0 && bootPath[bootPathLen - 1] != 0x2f && bootPathLen < 95) {
        bootPath[bootPathLen] = 0x2f
        bootPathLen++
    }
    bootPath[bootPathLen] = 0
}

// Build bootPath + [name] into nameBuf; returns length.
private noinline fun buildPath(name: ubyte[], nameLen: ubyte): ubyte {
    return iecPathCopy(nameBuf, 120, bootPath, bootPathLen, name, nameLen)
}

private noinline fun execStaged(dev: ubyte, len: ubyte): bool {
    if (len == 0 || len > 127) return false
    val res: uword = iecStageExec(dev, 2, nameBuf, len)
    return res.lo != 0xff
}

private noinline fun loadScript(dev: ubyte): bool {
    var p: ubyte = iecPathCopy(nameBuf, 120, bootPath, bootPathLen, fnStartup, 7)
    // ",S,R" requests a sequential read on 1541/SD2IEC/Meatloaf.
    p = iecPathAppendStr(nameBuf, p, a",S,R", 127)

    val openErr: ubyte = iecStageOpen(dev, 2, nameBuf, p)
    if (openErr != 0) {
        guiIecOpClose(dev, 2)
        return false
    }

    var total: uword = 0
    var done: bool = false
    while (!done) {
        val r: uword = iecReadChunk(dev, 2, 64, nameBuf, 64)
        val got: ubyte = r.lo
        val hi: ubyte = r.hi
        for (k: ubyte in 0 until got) {
            if (total < STARTUP_BUF_MAX) {
                scriptBuf[total] = nameBuf[k]
                total++
            }
        }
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
    if (!hasUrlScheme(s, e)) {
        p = iecPathCopySlice(nameBuf, 0, bootPath, 0, bootPathLen.toUword(), 120)
    }
    p = iecPathCopySlice(nameBuf, p, scriptBuf, s, e - s, 127)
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
