// examples/gui_os/app_wifiprefs.kt - Meatloaf WiFi Preferences (.wproc)
//
// Controls Meatloaf's native `WIFI` command on IEC Device #30, channel 15:
//   - WIFI                         -> 0,<disabled|connected|disconnected>,<ssid>,<ip>,<rssi>
//   - WIFI:SCAN                    -> 0,<count>
//   - WIFI:SCAN,<n>                -> 0,<rssi>,<ssid>   (1-based)
//   - WIFI:CONNECT[,<ssid>[,<pw>]] -> 0,connected,<ssid>,<ip>
//   - WIFI:DISCONNECT              -> 0,disconnected
//   - WIFI:ENABLE / WIFI:DISABLE   -> 0,enabled / 0,disabled
//   - WIFI:LIST[,<n>]              -> 0,<count> / 0,<saved_ssid>
//   - WIFI:FORGET,<ssid|n>         -> 0,forgot,<ssid>
//
// Commands to Device #30 are PETSCII-decoded (`mstr::toUTF8`) and arguments are
// URL-decoded (`mstr::urlDecode`); responses are PETSCII-encoded. This app
// handles the PETSCII + `%XX` round-trip transparently so mixed-case, spaces,
// commas, `%`, symbols, and UTF-8 SSIDs/passphrases pass losslessly.

package demo.app_wifiprefs

import wolin.gui.*
import wolin.os.*

private const val WIFI_DEV: ubyte = 30
private const val WIN_COL: ubyte = 3
private const val WIN_ROW: ubyte = 2
private const val WIN_W_COLS: ubyte = 31
private const val WIN_H_ROWS: ubyte = 21
private const val WIN_W_PX: uword = 248
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()

private const val LIST_X: uword = 6
private const val LIST_Y: ubyte = 44
private const val LIST_W: uword = 224
private const val LIST_ROW_H: ubyte = 10
private const val LIST_VIS_ROWS: ubyte = 5
private const val MAX_NETS: ubyte = 20
private const val NET_STRIDE: uword = 34 // 32 B ssid + 1 B len + 1 B signed rssi

private const val SSID_MAX: ubyte = 32
private const val PASS_MAX: ubyte = 63
private const val FIELD_VIS_CHARS: ubyte = 21

private const val FOCUS_LIST: ubyte = 0
private const val FOCUS_SSID: ubyte = 1
private const val FOCUS_PASS: ubyte = 2

private const val MODE_SCAN: ubyte = 0
private const val MODE_SAVED: ubyte = 1

private const val STATE_UNKNOWN: ubyte = 0
private const val STATE_CONNECTED: ubyte = 1
private const val STATE_DISCONNECTED: ubyte = 2
private const val STATE_DISABLED: ubyte = 3

enum WifiMenuId : ubyte {
    REFRESH = 1,
    SCAN = 2,
    SAVED = 3,
    ENABLE = 4,
    DISABLE = 5,
    DISCONNECT = 6,
    CLOSE = 7,
    CUT = 20,
    COPY = 21,
    PASTE = 22,
    SELECT_ALL = 23
}

private const val WIFI_MENU: MenuEntry[13] = [
    [0, a"WiFi"],
    [WifiMenuId.REFRESH, a"Refresh Status"],
    [WifiMenuId.SCAN, a"Scan Networks"],
    [WifiMenuId.SAVED, a"Saved Networks"],
    [WifiMenuId.ENABLE, a"Enable WiFi"],
    [WifiMenuId.DISABLE, a"Disable WiFi"],
    [WifiMenuId.DISCONNECT, a"Disconnect"],
    [WifiMenuId.CLOSE, a"Close"],
    [0, a"Edit"],
    [WifiMenuId.CUT, a"Cut"],
    [WifiMenuId.COPY, a"Copy"],
    [WifiMenuId.PASTE, a"Paste"],
    [WifiMenuId.SELECT_ALL, a"Select All"]
]

private const val HEX_UPPER: ubyte[16] = [
    0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37,
    0x38, 0x39, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46
]

private var win = GuiWindow()
private var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 40)
private var scrollBar = ScrollBar(x = 232, y = LIST_Y, h = 52, total = 0, visible = LIST_VIS_ROWS, scrollPos = 0)

private var btnScan = Button(x = 6, y = 26, w = 48, h = 14, label = a"Scan")
private var btnSaved = Button(x = 58, y = 26, w = 52, h = 14, label = a"Saved")
private var btnToggle = Button(x = 114, y = 26, w = 62, h = 14, label = a"Disable")
private var btnConn = Button(x = 180, y = 26, w = 62, h = 14, label = a"Disc.")
private var btnJoin = Button(x = 188, y = 100, w = 54, h = 15, label = a"Join")
private var btnForget = Button(x = 188, y = 118, w = 54, h = 15, label = a"Forget")

private var ssidLine = GuiLineState(maxLen = SSID_MAX)
private var passLine = GuiLineState(maxLen = PASS_MAX)

@section(".bss") private var ssidBuf: ubyte[34]
@section(".bss") private var passBuf: ubyte[66]
@section(".bss") private var focus: ubyte = 0
@section(".bss") private var listMode: ubyte = 0
@section(".bss") private var wifiState: ubyte = 0
@section(".bss") private var meatloafOk: bool = false

@section(".bss") private var curSsid: ubyte[34]
@section(".bss") private var curSsidLen: ubyte = 0
@section(".bss") private var curIp: ubyte[20]
@section(".bss") private var curIpLen: ubyte = 0
@section(".bss") private var curRssi: ubyte[8]
@section(".bss") private var curRssiLen: ubyte = 0

@section(".bss") private var netCount: ubyte = 0
@section(".bss") private var netSel: ubyte = 0
@section(".bss") private var netEntries: ubyte[uword, 680] // 20 * 34 B

@section(".bss") private var cmdBuf: ubyte[240]
@section(".bss") private var respBuf: ubyte[128]
@section(".bss") private var respLen: ubyte = 0
@section(".bss") private var lineTmp: ubyte[48]

// --- PETSCII / URL encoding helpers for Device #30 `WIFI` ---

private noinline fun petsciiToAscii(b: ubyte): ubyte {
    if (b >= 0x41 && b <= 0x5a) return b + 32
    if (b >= 0xc1 && b <= 0xda) return b & 0x7f
    if (b == 0xa0) return a' '
    return b
}

// Append ASCII/UTF-8 [src[0..len-1]] encoded for Meatloaf's `toUTF8()` + `urlDecode()`:
//   a..z -> 0x41..0x5A (PETSCII lowercase -> toUTF8 -> a..z)
//   A..Z -> 0xC1..0xDA (PETSCII uppercase -> toUTF8 -> A..Z)
//   0..9, '-', '_', '.', ' ' -> verbatim
//   everything else (',', '%', symbols, UTF-8) -> %XX (A..F -> toUTF8 -> a..f -> urlDecode -> exact byte)
private noinline fun appendWifiArg(pos: ubyte, src: ubyte[], len: ubyte): ubyte {
    var p: ubyte = pos
    var i: ubyte = 0
    while (i < len && p < 236) {
        val b: ubyte = src[i]
        if (b >= a'a' && b <= a'z') {
            cmdBuf[p] = b - 32
            p++
        } else if (b >= a'A' && b <= a'Z') {
            cmdBuf[p] = b | 0x80
            p++
        } else if ((b >= a'0' && b <= a'9') || b == a'-' || b == a'_' || b == a'.' || b == a' ') {
            cmdBuf[p] = b
            p++
        } else {
            if (p + 3 > 238) break
            cmdBuf[p] = a'%'; p++
            cmdBuf[p] = HEX_UPPER[b ushr 4]; p++
            cmdBuf[p] = HEX_UPPER[b & 0x0f]; p++
        }
        i++
    }
    return p
}

// Append an uppercase-ASCII command word (e.g. "WIFI:CONNECT,") which
// Meatloaf's `toUTF8()` converts cleanly to lowercase "wifi:connect,".
private noinline fun appendCmdWord(pos: ubyte, s: string): ubyte {
    var p: ubyte = pos
    var i: ubyte = 0
    while (s[i] != 0 && p < 238) {
        cmdBuf[p] = s[i]
        p++; i++
    }
    return p
}

// Send a `WIFI...` command to Device #30 ch 15 and read back the PETSCII reply
// into `respBuf[0..respLen-1]` (decoded to ASCII/UTF-8). Retries with OS sleep
// so long ESP32 scans/joins keep the desktop cursor responsive.
private noinline fun wifiExec(cmdLen: ubyte, maxRetries: ubyte): bool {
    respLen = 0
    val werr: ubyte = iecStageWrite(WIFI_DEV, IEC_CLIENT_CMD_CHANNEL, cmdBuf, cmdLen)
    if (werr != 0) return false
    var attempt: ubyte = 0
    while (attempt <= maxRetries) {
        val r: uword = iecReadCh15Raw(WIFI_DEV, respBuf, 126)
        val err: ubyte = r.hi ushr 4
        val n: ubyte = r.lo
        if (err == 0 && n > 0) {
            var k: ubyte = 0
            while (k < n) {
                val b: ubyte = respBuf[k]
                if (b == 13 || b == 10 || b == 0) break
                respBuf[k] = petsciiToAscii(b)
                k++
            }
            respBuf[k] = 0
            respLen = k
            return k > 0
        }
        if (attempt < maxRetries) {
            sysSleep(25) // ~0.5 s cooperative wait
        }
        attempt++
    }
    return false
}

// Parse comma-separated field [fieldIdx] (0-based) from `respBuf` into `dst`.
private noinline fun parseRespField(fieldIdx: ubyte, var dst: ubyte[], maxLen: ubyte): ubyte {
    var cur: ubyte = 0
    var i: ubyte = 0
    while (i < respLen && cur < fieldIdx) {
        if (respBuf[i] == a',') cur++
        i++
    }
    if (cur != fieldIdx) {
        dst[0] = 0
        return 0
    }
    var n: ubyte = 0
    while (i < respLen && respBuf[i] != a',' && n < maxLen) {
        dst[n] = respBuf[i]
        n++; i++
    }
    dst[n] = 0
    return n
}

// Copy remainder of `respBuf` starting at field [fieldIdx] (preserves commas in SSIDs!).
private noinline fun parseRespTail(fieldIdx: ubyte, var dst: ubyte[], maxLen: ubyte): ubyte {
    var cur: ubyte = 0
    var i: ubyte = 0
    while (i < respLen && cur < fieldIdx) {
        if (respBuf[i] == a',') cur++
        i++
    }
    if (cur != fieldIdx) {
        dst[0] = 0
        return 0
    }
    var n: ubyte = 0
    while (i < respLen && n < maxLen) {
        dst[n] = respBuf[i]
        n++; i++
    }
    dst[n] = 0
    return n
}

private noinline fun parseUbyteField(buf: ubyte[], len: ubyte): ubyte {
    var v: uword = 0
    var i: ubyte = 0
    while (i < len) {
        val c: ubyte = buf[i]
        if (c < a'0' || c > a'9') break
        v = v * 10 + (c - a'0').toUword()
        if (v > 255) return 255
        i++
    }
    return v.lo
}

private noinline fun parseSignedByte(buf: ubyte[], len: ubyte): ubyte {
    var neg: bool = false
    var i: ubyte = 0
    if (len > 0 && buf[0] == a'-') {
        neg = true
        i = 1
    }
    var v: ubyte = 0
    while (i < len) {
        val c: ubyte = buf[i]
        if (c < a'0' || c > a'9') break
        v = v * 10 + (c - a'0')
        i++
    }
    return if (neg) (0 - v) else v
}

private noinline fun respCode(): ubyte {
    if (respLen == 0) return 0xff
    val c: ubyte = respBuf[0]
    if (c >= a'0' && c <= a'9') return c - a'0'
    return 0xff
}

private noinline fun showRespMessage() {
    val n: ubyte = parseRespTail(1, lineTmp, 40)
    if (n > 0) sb.setTextBytes(lineTmp, n)
    else sb.setText(a"WiFi command error")
}

private noinline fun syncButtonLabels() {
    if (wifiState == STATE_DISABLED) {
        btnToggle.label = a"Enable"
    } else {
        btnToggle.label = a"Disable"
    }
    if (wifiState == STATE_CONNECTED) {
        btnConn.label = a"Disc."
    } else {
        btnConn.label = a"Reconn"
    }
}

// --- Network table helpers (netEntries: 20 x 34 B) ---

private noinline fun storeNetEntry(idx: ubyte, src: ubyte[], len: ubyte, rssi: ubyte) {
    if (idx >= MAX_NETS) return
    val base: uword = idx.toUword() * NET_STRIDE
    var n: ubyte = if (len > SSID_MAX) SSID_MAX else len
    var i: ubyte = 0
    while (i < n) {
        netEntries[base + i.toUword()] = src[i]
        i++
    }
    netEntries[base + 32] = n
    netEntries[base + 33] = rssi
}

private noinline fun loadNetSsid(idx: ubyte, var dst: ubyte[], maxLen: ubyte): ubyte {
    if (idx >= netCount) {
        dst[0] = 0
        return 0
    }
    val base: uword = idx.toUword() * NET_STRIDE
    var n: ubyte = netEntries[base + 32]
    if (n > maxLen) n = maxLen
    var i: ubyte = 0
    while (i < n) {
        dst[i] = netEntries[base + i.toUword()]
        i++
    }
    dst[n] = 0
    return n
}

private noinline fun selectNetIntoSsid(idx: ubyte) {
    val n: ubyte = loadNetSsid(idx, ssidBuf, SSID_MAX)
    ssidLine.len = n
    ssidLine.pos = n
    ssidLine.mark = GUI_NO_MARK
    ssidLine.dragging = false
}

private noinline fun syncListScroll() {
    if (netCount == 0) {
        netSel = 0
        scrollBar.total = 0
        scrollBar.scrollPos = 0
        return
    }
    if (netSel >= netCount) netSel = netCount - 1
    scrollBar.total = netCount
    if (netCount <= LIST_VIS_ROWS) {
        scrollBar.scrollPos = 0
    } else {
        val maxS: ubyte = netCount - LIST_VIS_ROWS
        if (scrollBar.scrollPos > maxS) scrollBar.scrollPos = maxS
        if (netSel < scrollBar.scrollPos) scrollBar.scrollPos = netSel
        else if (netSel >= scrollBar.scrollPos + LIST_VIS_ROWS) {
            scrollBar.scrollPos = netSel - LIST_VIS_ROWS + 1
        }
    }
}

// --- Meatloaf WIFI actions ---

private noinline fun refreshStatus() {
    val clen: ubyte = appendCmdWord(0, a"WIFI")
    if (!wifiExec(clen, 2)) {
        meatloafOk = false
        wifiState = STATE_UNKNOWN
        curSsidLen = 0
        curIpLen = 0
        curRssiLen = 0
        syncButtonLabels()
        sb.setText(a"Meatloaf device #30 not found")
        redraw()
        return
    }
    if (respCode() != 0) {
        meatloafOk = false
        wifiState = STATE_UNKNOWN
        syncButtonLabels()
        sb.setText(a"Device #30: unsupported WIFI cmd")
        redraw()
        return
    }
    meatloafOk = true
    val stLen: ubyte = parseRespField(1, lineTmp, 16)
    if (stLen > 0 && lineTmp[0] == a'c') {
        wifiState = STATE_CONNECTED
    } else if (stLen >= 3 && lineTmp[0] == a'd' && lineTmp[2] == a's' && stLen == 8) {
        wifiState = STATE_DISABLED
    } else {
        wifiState = STATE_DISCONNECTED
    }
    curSsidLen = parseRespField(2, curSsid, SSID_MAX)
    curIpLen = parseRespField(3, curIp, 18)
    curRssiLen = parseRespField(4, curRssi, 6)
    syncButtonLabels()
    if (ssidLine.len == 0 && curSsidLen > 0) {
        var i: ubyte = 0
        while (i < curSsidLen) {
            ssidBuf[i] = curSsid[i]
            i++
        }
        ssidBuf[curSsidLen] = 0
        ssidLine.len = curSsidLen
        ssidLine.pos = curSsidLen
    }
    if (wifiState == STATE_CONNECTED) {
        sb.setText(a"Connected")
    } else if (wifiState == STATE_DISABLED) {
        sb.setText(a"WiFi is disabled")
    } else {
        sb.setText(a"WiFi disconnected")
    }
    redraw()
}

private noinline fun scanNetworks() {
    sb.setText(a"Scanning WiFi networks...")
    redraw()
    val clen: ubyte = appendCmdWord(0, a"WIFI:SCAN")
    if (!wifiExec(clen, 24)) {
        sb.setText(a"WiFi scan timed out")
        redraw()
        return
    }
    if (respCode() != 0) {
        showRespMessage()
        redraw()
        return
    }
    val cntLen: ubyte = parseRespField(1, lineTmp, 8)
    var count: ubyte = parseUbyteField(lineTmp, cntLen)
    if (count > MAX_NETS) count = MAX_NETS

    listMode = MODE_SCAN
    netCount = 0
    netSel = 0
    var idx: ubyte = 1
    while (idx <= count) {
        var p: ubyte = appendCmdWord(0, a"WIFI:SCAN,")
        p = guiBufAppendDec(cmdBuf, p, idx.toUword(), 238)
        if (wifiExec(p, 2) && respCode() == 0) {
            val rLen: ubyte = parseRespField(1, lineTmp, 8)
            val rssi: ubyte = parseSignedByte(lineTmp, rLen)
            val sLen: ubyte = parseRespTail(2, lineTmp, SSID_MAX)
            if (sLen > 0) {
                storeNetEntry(netCount, lineTmp, sLen, rssi)
                netCount++
            }
        }
        idx++
    }
    syncListScroll()
    sb.clear()
    sb.appendText(a"Found ")
    sb.appendDec(netCount.toUword())
    sb.appendText(a" networks")
    redraw()
}

private noinline fun loadSavedNetworks() {
    sb.setText(a"Loading saved networks...")
    redraw()
    val clen: ubyte = appendCmdWord(0, a"WIFI:LIST")
    if (!wifiExec(clen, 2)) {
        sb.setText(a"Failed to list saved networks")
        redraw()
        return
    }
    if (respCode() != 0) {
        showRespMessage()
        redraw()
        return
    }
    val cntLen: ubyte = parseRespField(1, lineTmp, 8)
    var count: ubyte = parseUbyteField(lineTmp, cntLen)
    if (count > MAX_NETS) count = MAX_NETS

    listMode = MODE_SAVED
    netCount = 0
    netSel = 0
    var idx: ubyte = 1
    while (idx <= count) {
        var p: ubyte = appendCmdWord(0, a"WIFI:LIST,")
        p = guiBufAppendDec(cmdBuf, p, idx.toUword(), 238)
        if (wifiExec(p, 2) && respCode() == 0) {
            val sLen: ubyte = parseRespTail(1, lineTmp, SSID_MAX)
            if (sLen > 0) {
                storeNetEntry(netCount, lineTmp, sLen, 0)
                netCount++
            }
        }
        idx++
    }
    syncListScroll()
    sb.clear()
    sb.appendDec(netCount.toUword())
    sb.appendText(a" saved networks")
    redraw()
}

private noinline fun joinNetwork() {
    if (ssidLine.len == 0) {
        sb.setText(a"Select or enter an SSID")
        redraw()
        return
    }
    sb.clear()
    sb.appendText(a"Joining ")
    sb.appendBytes(ssidBuf, if (ssidLine.len > 24) 24 else ssidLine.len)
    sb.appendText(a"...")
    redraw()

    var p: ubyte = appendCmdWord(0, a"WIFI:CONNECT,")
    p = appendWifiArg(p, ssidBuf, ssidLine.len)
    if (passLine.len > 0) {
        cmdBuf[p] = a','; p++
        p = appendWifiArg(p, passBuf, passLine.len)
    }
    if (!wifiExec(p, 50)) {
        sb.setText(a"Connect timed out")
        redraw()
        return
    }
    if (respCode() != 0) {
        showRespMessage()
        redraw()
        return
    }
    // Clear password field on successful join and refresh live IP/RSSI.
    passLine.len = 0
    passLine.pos = 0
    passLine.mark = GUI_NO_MARK
    passBuf[0] = 0
    refreshStatus()
}

private noinline fun toggleEnable() {
    val enabling: bool = (wifiState == STATE_DISABLED)
    sb.setText(if (enabling) a"Enabling WiFi..." else a"Disabling WiFi...")
    redraw()
    val clen: ubyte = appendCmdWord(0, if (enabling) a"WIFI:ENABLE" else a"WIFI:DISABLE")
    if (!wifiExec(clen, 12)) {
        sb.setText(a"Toggle WiFi failed")
        redraw()
        return
    }
    refreshStatus()
}

private noinline fun disconnectOrReconnect() {
    if (wifiState == STATE_CONNECTED) {
        sb.setText(a"Disconnecting...")
        redraw()
        val clen: ubyte = appendCmdWord(0, a"WIFI:DISCONNECT")
        wifiExec(clen, 6)
        refreshStatus()
    } else {
        sb.setText(a"Reconnecting to saved WiFi...")
        redraw()
        val clen: ubyte = appendCmdWord(0, a"WIFI:CONNECT")
        if (!wifiExec(clen, 50)) {
            sb.setText(a"Reconnect timed out")
            redraw()
            return
        }
        if (respCode() != 0) {
            showRespMessage()
            redraw()
            return
        }
        refreshStatus()
    }
}

private noinline fun forgetNetwork() {
    if (ssidLine.len == 0) {
        sb.setText(a"Select or enter SSID to forget")
        redraw()
        return
    }
    sb.setText(a"Forgetting network...")
    redraw()
    var p: ubyte = appendCmdWord(0, a"WIFI:FORGET,")
    p = appendWifiArg(p, ssidBuf, ssidLine.len)
    if (!wifiExec(p, 4)) {
        sb.setText(a"Forget command failed")
        redraw()
        return
    }
    if (respCode() != 0) {
        showRespMessage()
        redraw()
        return
    }
    sb.setText(a"Forgot saved network")
    if (listMode == MODE_SAVED) {
        loadSavedNetworks()
    } else {
        redraw()
    }
}

// --- Rendering ---

private noinline fun drawField(
    var b: DrawBatch^,
    x: uword,
    y: ubyte,
    w: uword,
    line: GuiLineState^,
    buf: ubyte[],
    focused: bool
) {
    b.box(x, y, w, 15, GuiBoxStyle.SUNKEN)
    var start: ubyte = 0
    if (line.pos > FIELD_VIS_CHARS) start = line.pos - FIELD_VIS_CHARS
    var vlen: ubyte = line.len - start
    if (vlen > FIELD_VIS_CHARS) vlen = FIELD_VIS_CHARS
    guiDrawEditableSlice(b, x + 4, y + 4, x + w - 2, buf, start, vlen, line.pos, line.mark, focused)
}

private noinline fun drawRssiText(var dst: ubyte[], rssiByte: ubyte): ubyte {
    // rssiByte is signed int8 (negative dBm, e.g. 0xCC = -52)
    var p: ubyte = 0
    var mag: ubyte = rssiByte
    if ((rssiByte & 0x80) != 0) {
        dst[p] = a'-'; p++
        mag = 0 - rssiByte
    }
    p = guiBufAppendDec(dst, p, mag.toUword(), 10)
    return guiBufAppendStr(dst, p, a"dB", 10)
}

private noinline fun redraw() {
    win.draw {
        clear(win.fgBg)

        // Header status lines
        text(6, 4, a"WiFi:", FontStyle.BOLD)
        if (!meatloafOk) {
            text(38, 4, a"No Meatloaf (#30)")
        } else if (wifiState == STATE_CONNECTED) {
            text(38, 4, a"Connected")
            if (curIpLen > 0) textBytes(98, 4, curIp, 0, curIpLen)
            if (curRssiLen > 0) {
                var rp: ubyte = guiBufAppendBytes(lineTmp, 0, curRssi, curRssiLen, 10)
                rp = guiBufAppendStr(lineTmp, rp, a"dB", 10)
                textBytes(196, 4, lineTmp, 0, rp)
            }
        } else if (wifiState == STATE_DISABLED) {
            text(38, 4, a"Disabled")
        } else {
            text(38, 4, a"Disconnected")
        }

        text(6, 14, a"SSID:", FontStyle.BOLD)
        if (curSsidLen > 0) {
            val showLen: ubyte = if (curSsidLen > 28) 28 else curSsidLen
            textBytes(38, 14, curSsid, 0, showLen)
        } else {
            text(38, 14, a"(none)")
        }

        // Action bar
        btnScan.draw(this)
        btnSaved.draw(this)
        btnToggle.draw(this)
        btnConn.draw(this)

        // Network list box
        box(LIST_X, LIST_Y, LIST_W, 52, GuiBoxStyle.SUNKEN)
        if (netCount == 0) {
            text(LIST_X + 6, LIST_Y + 6, if (listMode == MODE_SAVED) a"(no saved networks)" else a"Click Scan to find WiFi")
        } else {
            var row: ubyte = 0
            while (row < LIST_VIS_ROWS) {
                val idx: ubyte = scrollBar.scrollPos + row
                if (idx >= netCount) break
                val ry: ubyte = LIST_Y + 2 + (row * LIST_ROW_H)
                val sel: bool = (idx == netSel)
                if (sel) {
                    fillRect(LIST_X + 2, ry, LIST_W - 4, LIST_ROW_H - 1, GuiDrawMode.SET)
                }
                val st: ubyte = if (sel) FontStyle.INVERT else FontStyle.NORMAL
                val nlen: ubyte = loadNetSsid(idx, lineTmp, 26)
                textBytes(LIST_X + 5, ry + 1, lineTmp, 0, nlen, st)
                if (listMode == MODE_SCAN) {
                    val rssi: ubyte = netEntries[idx.toUword() * NET_STRIDE + 33]
                    val rlen: ubyte = drawRssiText(lineTmp, rssi)
                    textBytes(LIST_X + 184, ry + 1, lineTmp, 0, rlen, st)
                } else {
                    text(LIST_X + 186, ry + 1, a"saved", st)
                }
                row++
            }
        }
        scrollBar.draw(this)

        // SSID & Passphrase inputs + Join / Forget buttons
        text(6, 104, a"SSID:", FontStyle.BOLD)
        drawField(this, 40, 100, 144, ssidLine, ssidBuf, focus == FOCUS_SSID)
        btnJoin.draw(this)

        text(6, 122, a"Pass:", FontStyle.BOLD)
        drawField(this, 40, 118, 144, passLine, passBuf, focus == FOCUS_PASS)
        btnForget.draw(this)

        sb.draw(this)
    }
}

// --- Input handling ---

private noinline fun handleFieldMouse(
    ev: GuiEvent^,
    x: uword,
    y: ubyte,
    w: uword,
    var line: GuiLineState^,
    buf: ubyte[],
    fieldFocus: ubyte
): bool {
    var start: ubyte = 0
    if (line.pos > FIELD_VIS_CHARS) start = line.pos - FIELD_VIS_CHARS
    var vlen: ubyte = line.len - start
    if (vlen > FIELD_VIS_CHARS) vlen = FIELD_VIS_CHARS
    val wasDrag: bool = line.dragging
    val hit: bool = ev.isMouseDown() && ev.x >= x && ev.x < x + w && ev.y >= y && ev.y < y + 15
    if (hit) focus = fieldFocus
    if (hit || wasDrag) {
        if (guiLineHandleMouse(line, buf, ev, x + 4, x, y, w, 15, start, start + vlen)) {
            return true
        }
    }
    return hit
}

fun main() {
    win.openColors(
        col = WIN_COL, row = WIN_ROW, wCols = WIN_W_COLS, hRows = WIN_H_ROWS,
        title = a"WiFi Prefs"
    )
    win.menuBarTable(WIFI_MENU, 13)
    focus = FOCUS_LIST
    listMode = MODE_SCAN
    refreshStatus()

    win.eventLoop {
        if (isClose() || isMenu(WifiMenuId.CLOSE)) {
            win.close()
        } else if (isMenu(WifiMenuId.REFRESH)) {
            refreshStatus()
        } else if (isMenu(WifiMenuId.SCAN) || btnScan.clicked(this)) {
            scanNetworks()
        } else if (isMenu(WifiMenuId.SAVED) || btnSaved.clicked(this)) {
            loadSavedNetworks()
        } else if (isMenu(WifiMenuId.ENABLE)) {
            wifiState = STATE_DISABLED
            toggleEnable()
        } else if (isMenu(WifiMenuId.DISABLE)) {
            wifiState = STATE_DISCONNECTED
            toggleEnable()
        } else if (isMenu(WifiMenuId.DISCONNECT)) {
            wifiState = STATE_CONNECTED
            disconnectOrReconnect()
        } else if (btnToggle.clicked(this)) {
            toggleEnable()
        } else if (btnConn.clicked(this)) {
            disconnectOrReconnect()
        } else if (btnJoin.clicked(this)) {
            joinNetwork()
        } else if (btnForget.clicked(this)) {
            forgetNetwork()
        } else if (isMenu(WifiMenuId.CUT)) {
            if (focus == FOCUS_SSID && guiLineCut(ssidLine, ssidBuf)) redraw()
            else if (focus == FOCUS_PASS && guiLineCut(passLine, passBuf)) redraw()
        } else if (isMenu(WifiMenuId.COPY)) {
            if (focus == FOCUS_SSID) guiLineCopy(ssidLine, ssidBuf)
            else if (focus == FOCUS_PASS) guiLineCopy(passLine, passBuf)
            else if (netCount > 0 && netSel < netCount) {
                val n: ubyte = loadNetSsid(netSel, lineTmp, SSID_MAX)
                if (n > 0) guiClipWriteBytes(lineTmp, n.toUword())
            }
        } else if (isMenu(WifiMenuId.PASTE)) {
            if (focus == FOCUS_SSID && guiLinePaste(ssidLine, ssidBuf)) redraw()
            else if (focus == FOCUS_PASS && guiLinePaste(passLine, passBuf)) redraw()
        } else if (isMenu(WifiMenuId.SELECT_ALL)) {
            if (focus == FOCUS_SSID && guiLineSelectAll(ssidLine)) redraw()
            else if (focus == FOCUS_PASS && guiLineSelectAll(passLine)) redraw()
        } else if (handleFieldMouse(this, 40, 100, 144, ssidLine, ssidBuf, FOCUS_SSID)) {
            passLine.dragging = false
            redraw()
        } else if (handleFieldMouse(this, 40, 118, 144, passLine, passBuf, FOCUS_PASS)) {
            ssidLine.dragging = false
            redraw()
        } else if (scrollBar.onEvent(this)) {
            if (netSel < scrollBar.scrollPos) netSel = scrollBar.scrollPos
            else if (netSel >= scrollBar.scrollPos + LIST_VIS_ROWS) {
                netSel = scrollBar.scrollPos + LIST_VIS_ROWS - 1
            }
            redraw()
        } else if (isMouseDown() && this.x >= LIST_X + 2 && this.x < LIST_X + LIST_W - 2 &&
            this.y >= LIST_Y + 2 && this.y < LIST_Y + 2 + LIST_VIS_ROWS * LIST_ROW_H
        ) {
            focus = FOCUS_LIST
            val row: ubyte = (this.y - (LIST_Y + 2)) / LIST_ROW_H
            val idx: ubyte = scrollBar.scrollPos + row
            if (idx < netCount) {
                val same: bool = (idx == netSel)
                netSel = idx
                selectNetIntoSsid(idx)
                if (same) focus = FOCUS_PASS
                redraw()
            }
        } else if (isKeyDown()) {
            val ch: ubyte = keyChar()
            if (ch == 9 || ch == GuiKey.F1) {
                if (focus == FOCUS_SSID) focus = FOCUS_PASS
                else if (focus == FOCUS_PASS) focus = FOCUS_LIST
                else focus = FOCUS_SSID
                redraw()
            } else if (focus == FOCUS_SSID) {
                if (ch == GuiKey.RETURN) {
                    focus = FOCUS_PASS
                    redraw()
                } else if (guiLineHandleKey(ssidLine, ssidBuf, this)) {
                    redraw()
                }
            } else if (focus == FOCUS_PASS) {
                if (ch == GuiKey.RETURN) {
                    joinNetwork()
                } else if (guiLineHandleKey(passLine, passBuf, this)) {
                    redraw()
                }
            } else {
                if (ch == GuiKey.UP && netSel > 0) {
                    netSel--
                    syncListScroll()
                    selectNetIntoSsid(netSel)
                    redraw()
                } else if (ch == GuiKey.DOWN && netSel + 1 < netCount) {
                    netSel++
                    syncListScroll()
                    selectNetIntoSsid(netSel)
                    redraw()
                } else if (ch == GuiKey.RETURN && netCount > 0) {
                    selectNetIntoSsid(netSel)
                    focus = FOCUS_PASS
                    redraw()
                }
            }
        }
    }
    sysExit()
    while (true) {}
}
