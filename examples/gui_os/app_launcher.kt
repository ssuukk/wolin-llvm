// examples/gui_os/app_launcher.kt - Icon-grid application launcher .wproc
//
// Fetches 24x16 line-art icons from REU Bank 0 ($9800), blits them as 3x2
// cells via DrawBatch.blitCellsAt (server BLIT_CELLS), and launches apps via
// REU fallback bank or IEC EXEC from the boot path.

package demo.app_launcher

import c64.reu.*
import wolin.gui.*
import wolin.os.*

private const val APP_COUNT: ubyte = 9
private const val WIN_COL: ubyte = 6
private const val WIN_ROW: ubyte = 4
private const val WIN_W_COLS: ubyte = 26
private const val WIN_H_ROWS: ubyte = 16
private const val WIN_W_PX: uword = 208
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()
private const val ICON_REU_BASE: uword = 0x9800
private const val ICON_BYTES: uword = 48
private const val DBLCLICK_TICKS: uword = 32

private const val APP_LABELS: ubyte[42] = [
    0x46, 0x69, 0x6c, 0x65, 0x73, 0x48, 0x65, 0x6c, 0x6c, 0x6f, 0x43, 0x6c, 0x6f, 0x63, 0x6b, 0x4e,
    0x6f, 0x74, 0x65, 0x73, 0x43, 0x61, 0x6c, 0x63, 0x57, 0x65, 0x62, 0x57, 0x72, 0x69, 0x74, 0x65,
    0x50, 0x72, 0x65, 0x66, 0x73, 0x54, 0x61, 0x73, 0x6b, 0x73
]
private const val APP_TARGETS: ubyte[42] = [
    0x46, 0x49, 0x4c, 0x45, 0x53, 0x48, 0x45, 0x4c, 0x4c, 0x4f, 0x43, 0x4c, 0x4f, 0x43, 0x4b, 0x4e,
    0x4f, 0x54, 0x45, 0x53, 0x43, 0x41, 0x4c, 0x43, 0x57, 0x45, 0x42, 0x57, 0x52, 0x49, 0x54, 0x45,
    0x50, 0x52, 0x45, 0x46, 0x53, 0x54, 0x41, 0x53, 0x4b, 0x53
]
private const val APP_LBL_OFF: ubyte[9] = [0, 5, 10, 15, 20, 24, 27, 32, 37]
private const val APP_LBL_LEN: ubyte[9] = [5, 5, 5, 5, 4, 3, 5, 5, 5]
private const val APP_GLYPH: ubyte[9] = [0, 1, 4, 2, 3, 6, 7, 8, 5]
private const val APP_BANK: ubyte[9] = [10, 15, 0, 0, 0, 12, 13, 14, 11]

private var win = GuiWindow()
private var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 32)
@section(".bss") private var bootDevice: ubyte
@section(".bss") private var selected: ubyte
@section(".bss") private var lastClickTick: uword
@section(".bss") private var lastClickIdx: ubyte
@section(".bss") private var labelX: uword[9]
@section(".bss") private var iconCache: ubyte[uword, 432]

private noinline fun setStatusStr(s: string): ubyte {
    var i: ubyte = 0
    while (i < 60 && s[i] != 0) {
        sb.buf[i] = s[i]
        i++
    }
    sb.buf[i] = 0
    sb.len = i
    return i
}

private noinline fun appendLabel(p: ubyte, idx: ubyte): ubyte {
    val off: ubyte = APP_LBL_OFF[idx]
    val len: ubyte = APP_LBL_LEN[idx]
    var q: ubyte = p
    var i: ubyte = 0
    while (i < len && q < 60) {
        sb.buf[q] = APP_LABELS[off + i]
        q++
        i++
    }
    sb.len = q
    return q
}

private noinline fun setStatusWithLabel(prefix: string, idx: ubyte) {
    var p: ubyte = setStatusStr(prefix)
    appendLabel(p, idx)
}

private noinline fun showSelected() {
    setStatusWithLabel(a"Selected: ", selected)
}

private noinline fun loadIcons() {
    var i: ubyte = 0
    while (i < APP_COUNT) {
        val glyph: ubyte = APP_GLYPH[i]
        swapIn(
            addrOf(iconCache) + i.toUword() * ICON_BYTES,
            udword(0, ICON_REU_BASE + glyph.toUword() * ICON_BYTES),
            ICON_BYTES
        )
        i++
    }
}

private noinline fun measureLabels() {
    sysGuiBatchLock()
    var i: ubyte = 0
    while (i < APP_COUNT) {
        val off: ubyte = APP_LBL_OFF[i]
        val len: ubyte = APP_LBL_LEN[i]
        var k: ubyte = 0
        while (k < len) {
            guiSysBatchBuf[k.toUword()] = APP_LABELS[off + k]
            k++
        }
        val w: uword = sysGuiMeasureText(len, FontStyle.NORMAL)
        val col: ubyte = i % 3
        val tileX: uword = 8 + col.toUword() * 64
        labelX[i] = if (w < 64) tileX + ((64 - w) ushr 1) else tileX
        i++
    }
    sysGuiBatchUnlock()
}

private noinline fun redraw() {
    win.draw {
        clear(win.fgBg)
        var i: ubyte = 0
        while (i < APP_COUNT) {
            val col: ubyte = i % 3
            val row: ubyte = i / 3
            val tileX: uword = 8 + col.toUword() * 64
            val tileY: ubyte = (8 + row * 32).toUbyte()
            if (i == selected) {
                box(tileX + 6, tileY, 52, 26, GuiBoxStyle.SUNKEN)
            }
            val iconCol: ubyte = 3 + col * 8
            val iconRow: ubyte = 1 + row * 4
            blitCellsAt(iconCol, iconRow, 3, 2, addrOf(iconCache), i.toUword() * ICON_BYTES)
            val off: ubyte = APP_LBL_OFF[i]
            val len: ubyte = APP_LBL_LEN[i]
            textBytes(labelX[i], (tileY + 16).toUbyte(), APP_LABELS, off, len, FontStyle.NORMAL)
            i++
        }
        sb.draw(this)
    }
}

private noinline fun launchSelected() {
    val idx: ubyte = selected
    val bank: ubyte = APP_BANK[idx]
    if (bank != 0) {
        if (sysExecReu(bank, 2) != 0xff) {
            setStatusWithLabel(a"Started ", idx)
            redraw()
            return
        }
    }
    setStatusWithLabel(a"Loading ", idx)
    redraw()
    val tOff: ubyte = APP_LBL_OFF[idx]
    val tlen: ubyte = APP_LBL_LEN[idx]
    sysGuiBatchLock()
    val blen: ubyte = guiIecOpBootPath(0)
    var k: ubyte = 0
    while (k < tlen) {
        guiSysBatchBuf[(blen + k).toUword()] = APP_TARGETS[(tOff + k).toUword()]
        k++
    }
    val res: uword = guiIecOpExec(bootDevice, 2, blen + tlen)
    sysGuiBatchUnlock()
    val tid: ubyte = res.lo
    val loadErr: ubyte = res.hi & 0x0f
    if (tid != 0xff) {
        setStatusWithLabel(a"Started ", idx)
    } else if (loadErr == 1 || loadErr == 6) {
        setStatusStr(a"No free REU bank/task")
    } else {
        setStatusWithLabel(a"Load failed: ", idx)
    }
    redraw()
}

private noinline fun tileAt(x: uword, y: ubyte): ubyte {
    if (y >= STATUS_Y) return 0xff
    var i: ubyte = 0
    while (i < APP_COUNT) {
        val col: ubyte = i % 3
        val row: ubyte = i / 3
        val tx: uword = 8 + col.toUword() * 64
        val ty: ubyte = (8 + row * 32).toUbyte()
        if (x >= tx && x < tx + 64 && y >= ty && y < ty + 24) {
            return i
        }
        i++
    }
    return 0xff
}

fun main() {
    val bd: ubyte = guiBootDevice
    bootDevice = if (bd >= 8 && bd <= 30) bd else 8
    selected = 0
    lastClickIdx = 0xff
    loadIcons()
    measureLabels()
    win.openColors(
        col = WIN_COL, row = WIN_ROW, wCols = WIN_W_COLS, hRows = WIN_H_ROWS,
        title = a"Launcher",
        lead = GuiColor.BLACK, bg = GuiColor.WHITE,
        chromeLead = GuiColor.BLACK, chromeBg = GuiColor.WHITE
    )
    win.menuBar {
        menu(a"Launcher") {
            item(1, a"Launch")
            item(2, a"Close")
        }
    }
    setStatusStr(a"Double-click an icon to launch")
    redraw()

    win.eventLoop {
        if (isClose() || isMenu(2)) {
            win.close()
        } else if (isMenu(1)) {
            launchSelected()
        } else if (isKeyDown()) {
            val ch: ubyte = keyChar()
            if (ch == GuiKey.LEFT && (selected % 3) > 0) {
                selected--
                showSelected()
                redraw()
            } else if (ch == GuiKey.RIGHT && (selected % 3) < 2 && selected + 1 < APP_COUNT) {
                selected++
                showSelected()
                redraw()
            } else if (ch == GuiKey.UP && selected >= 3) {
                selected = selected - 3
                showSelected()
                redraw()
            } else if (ch == GuiKey.DOWN && selected + 3 < APP_COUNT) {
                selected = selected + 3
                showSelected()
                redraw()
            } else if (ch == GuiKey.RETURN) {
                launchSelected()
            }
        } else if (isMouseDown()) {
            val hit: ubyte = tileAt(this.x, this.y)
            if (hit != 0xff) {
                val now: uword = sysTicks()
                if (hit == selected && hit == lastClickIdx &&
                    (now - lastClickTick) <= DBLCLICK_TICKS
                ) {
                    launchSelected()
                } else {
                    selected = hit
                    lastClickIdx = hit
                    showSelected()
                    redraw()
                    // Second click can queue while redraw runs; stamp after it.
                    lastClickTick = sysTicks()
                }
            }
        }
    }
    sysExit()
    while (true) {}
}
