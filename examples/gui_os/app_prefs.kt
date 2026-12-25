// examples/gui_os/app_prefs.kt - Pluggable Keyboard Layout & Mouse Driver Preferences (.wproc)
//
// Displays the active WKM1 UTF-8 keyboard layout and active WMD1 resident mouse
// driver, hot-swaps layouts (US, PL, DE) and mouse drivers (1351, JOY2, AMIGA)
// from the boot device via `sysGuiInputCtrl`, and includes a live UTF-8 TextBox
// for immediate typing tests.

package demo.app_prefs

import wolin.gui.*
import wolin.os.*

private const val WIN_COL: ubyte = 6
private const val WIN_ROW: ubyte = 4
private const val WIN_W_COLS: ubyte = 28
private const val WIN_H_ROWS: ubyte = 19
private const val WIN_W_PX: uword = 224
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()

private var win = GuiWindow()
private var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 40)

private var btnUs = Button(x = 10, y = 40, w = 62, h = 15, label = a"US")
private var btnPl = Button(x = 79, y = 40, w = 62, h = 15, label = a"PL (UTF8)")
private var btnDe = Button(x = 148, y = 40, w = 62, h = 15, label = a"DE (QWZ)")

private var btn1351 = Button(x = 10, y = 72, w = 62, h = 15, label = a"1351")
private var btnJoy2 = Button(x = 79, y = 72, w = 62, h = 15, label = a"JOY2")
private var btnAmiga = Button(x = 148, y = 72, w = 62, h = 15, label = a"AMIGA")

private var testBox = TextBox(x = 10, y = 102, w = 200, h = 16, maxLen = 24)

@section(".bss") private var bootDevice: ubyte = 0
@section(".bss") private var keymapName: ubyte[9]
@section(".bss") private var mouseName: ubyte[7]
@section(".bss") private var loadBuf: ubyte[uword, 776]
@section(".bss") private var nameBuf: ubyte[112]

private noinline fun refreshActiveInfo() {
    withBatch {
        if (guiInputGetKeymapInfo()) {
            for (i: ubyte in 0 until 8) {
                keymapName[i] = guiSysBatchBuf[(4 + i).toUword()]
            }
            keymapName[8] = 0
        } else {
            keymapName[0] = a'?'
            keymapName[1] = 0
        }
        if (guiInputGetMouseInfo()) {
            for (i: ubyte in 0 until 6) {
                mouseName[i] = guiSysBatchBuf[(4 + i).toUword()]
            }
            mouseName[6] = 0
        } else {
            mouseName[0] = a'N'
            mouseName[1] = a'O'
            mouseName[2] = a'N'
            mouseName[3] = a'E'
            mouseName[4] = 0
        }
    }
}

// Read a file from bootDevice (honoring Meatloaf boot path prefix if present)
// into `loadBuf[0..775]`, returning total bytes read (0 on error).
private noinline fun readBootFile(fileName: string): uword {
    var p: ubyte = iecReadBootPath(nameBuf, 95)
    var j: ubyte = 0
    while (fileName[j] != 0 && p < 108) {
        nameBuf[p] = fileName[j]
        p++
        j++
    }
    val openErr: ubyte = iecStageOpen(bootDevice, 2, nameBuf, p)
    if (openErr != 0) return 0

    var total: uword = 0
    while (total < 776) {
        val rem: uword = 776 - total
        val ask: ubyte = if (rem > 240) 240 else rem.lo
        val res: uword = iecReadChunkInto(bootDevice, 2, ask, loadBuf, total, 776)
        val got: ubyte = res.lo
        val eof: bool = (res.hi & 0x01) != 0
        val err: ubyte = res.hi ushr 4
        total = total + got.toUword()
        if (err != 0 || eof || got == 0) break
    }
    guiIecOpClose(bootDevice, 2)
    return total
}

private noinline fun installKeymapFile(fileName: string, label: string) {
    sb.setText(a"Loading keymap...")
    redraw()
    val total: uword = readBootFile(fileName)
    if (total < GUI_KEYMAP_SIZE) {
        sb.setText(a"Keymap file not found")
        redraw()
        return
    }
    var off: uword = 0
    if (total == GUI_KEYMAP_SIZE + 2 && loadBuf[0] == 0x00 && loadBuf[1] == 0x60) {
        off = 2
    }
    if (total - off != GUI_KEYMAP_SIZE) {
        sb.setText(a"Invalid keymap size")
        redraw()
        return
    }
    var ok: bool = false
    withBatch {
        for (i: uword in 0 until GUI_KEYMAP_SIZE.toUword()) {
            guiSysBatchBuf[i] = loadBuf[off + i]
        }
        ok = guiInputLoadKeymap(GUI_KEYMAP_SIZE)
    }
    if (ok) {
        refreshActiveInfo()
        sb.setText(label)
    } else {
        sb.setText(a"Invalid WKM1 header")
    }
    redraw()
}

private noinline fun installMouseFile(fileName: string, label: string) {
    sb.setText(a"Loading mouse driver...")
    redraw()
    val total: uword = readBootFile(fileName)
    if (total < 16) {
        sb.setText(a"Driver file not found")
        redraw()
        return
    }
    var off: uword = 0
    if (total >= 18 && loadBuf[0] == 0x00 && loadBuf[1] == 0x5d) {
        off = 2
    }
    val payLen: uword = total - off
    if (payLen < 16 || payLen > GUI_MOUSE_SLOT_SIZE) {
        sb.setText(a"Invalid driver size")
        redraw()
        return
    }
    var ok: bool = false
    withBatch {
        for (i: uword in 0 until payLen) {
            guiSysBatchBuf[i] = loadBuf[off + i]
        }
        ok = guiInputLoadMouse(payLen)
    }
    if (ok) {
        refreshActiveInfo()
        sb.setText(label)
    } else {
        sb.setText(a"Invalid WMD1 header")
    }
    redraw()
}

private noinline fun drawTrimmed(var b: DrawBatch^, x: uword, y: ubyte, src: ubyte[], maxLen: ubyte, st: ubyte) {
    var n: ubyte = 0
    while (n < maxLen && src[n] != 0) n++
    while (n > 0 && src[n - 1] == a' ') n--
    if (n > 0) b.textBytes(x, y, src, 0, n, st)
}

private noinline fun redraw() {
    win.draw {
        clear(win.fgBg)

        // Active status banner
        box(6, 5, 208, 22, GuiBoxStyle.SINGLE)
        text(12, 8, a"Active Keymap:", FontStyle.BOLD)
        drawTrimmed(this, 100, 8, keymapName, 8, FontStyle.NORMAL)
        text(12, 17, a"Active Mouse:", FontStyle.BOLD)
        drawTrimmed(this, 100, 17, mouseName, 6, FontStyle.NORMAL)

        // Keyboard layout selector
        text(10, 31, a"Keyboard Layout (WKM1 UTF-8):", FontStyle.BOLD)
        btnUs.draw(this)
        btnPl.draw(this)
        btnDe.draw(this)

        // Mouse driver selector
        text(10, 62, a"Mouse Driver (WMD1 $5D00):", FontStyle.BOLD)
        btn1351.draw(this)
        btnJoy2.draw(this)
        btnAmiga.draw(this)

        // Live UTF-8 test input
        text(10, 92, a"UTF-8 Test (C=+a/c/e/l/n/o/s/x/z):", FontStyle.NORMAL)
        testBox.draw(this)

        sb.draw(this)
    }
}

private const val PREFS_MENU: MenuEntry[9] = [
    [0, a"Prefs"],
    [1, a"Refresh"],
    [2, a"Clear Test"],
    [3, a"Close"],
    [0, a"Edit"],
    [10, a"Cut"],
    [11, a"Copy"],
    [12, a"Paste"],
    [13, a"Select All"]
]

fun main() {
    val bd: ubyte = guiBootDevice
    bootDevice = if (bd >= 8 && bd <= 30) bd else 8

    win.openColors(
        col = WIN_COL, row = WIN_ROW, wCols = WIN_W_COLS, hRows = WIN_H_ROWS,
        title = a"Input Prefs",
        lead = GuiColor.BLACK, bg = GuiColor.WHITE,
        chromeLead = GuiColor.BLACK, chromeBg = GuiColor.WHITE
    )
    win.menuBarTable(PREFS_MENU, 9)
    refreshActiveInfo()
    sb.setText(a"Click a layout or driver to switch")
    redraw()

    win.eventLoop {
        if (isClose() || isMenu(3)) {
            win.close()
        } else if (isMenu(1)) {
            refreshActiveInfo()
            sb.setText(a"Refreshed active input status")
            redraw()
        } else if (isMenu(2)) {
            testBox.clear()
            redraw()
        } else if (isMenu(10)) {
            if (testBox.cut()) redraw()
        } else if (isMenu(11)) {
            testBox.copy()
        } else if (isMenu(12)) {
            if (testBox.paste()) redraw()
        } else if (isMenu(13)) {
            if (testBox.selectAll()) redraw()
        } else if (btnUs.onEvent(this)) {
            installKeymapFile(a"KEYMAP_US", a"Switched keymap to US")
        } else if (btnPl.onEvent(this)) {
            installKeymapFile(a"KEYMAP_PL", a"Switched keymap to PL (UTF-8)")
        } else if (btnDe.onEvent(this)) {
            installKeymapFile(a"KEYMAP_DE", a"Switched keymap to DE (QWERTZ)")
        } else if (btn1351.onEvent(this)) {
            installMouseFile(a"M1351", a"Switched mouse to 1351 + Joy2")
        } else if (btnJoy2.onEvent(this)) {
            installMouseFile(a"MJOY2", a"Switched mouse to JOY2")
        } else if (btnAmiga.onEvent(this)) {
            installMouseFile(a"MAMIGA", a"Switched mouse to AMIGA")
        } else if (testBox.onEvent(this)) {
            redraw()
        }
    }
    sysExit()
    while (true) {}
}
