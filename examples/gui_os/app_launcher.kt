// examples/gui_os/app_launcher.kt - Icon-grid application launcher .wproc
//
// Fetches 24x16 line-art icons from REU Bank 0 ($9800), blits them as 3x2
// cells via DrawBatch.blitCellsAt (server BLIT_CELLS), and launches apps via
// REU fallback bank or IEC EXEC from the boot path.

package demo.app_launcher

import c64.reu.*
import wolin.gui.*
import wolin.os.*

private const val WIN_COL: ubyte = 3
private const val WIN_ROW: ubyte = 3
private const val WIN_W_COLS: ubyte = 34
private const val WIN_H_ROWS: ubyte = 21
private const val WIN_W_PX: uword = 272
private const val GRID_COLS: ubyte = 4
private const val MAX_ICONS: ubyte = 16
private const val STATUS_Y: ubyte = ((WIN_H_ROWS - 2) * 8 - 13).toUbyte()
private const val ICON_REU_BASE: uword = 0x9800
private const val ICON_BYTES: uword = 48
private const val DBLCLICK_TICKS: uword = 32

private var win = GuiWindow()
private var sb = StatusBar(x = 1, y = STATUS_Y, w = WIN_W_PX - 2, maxChars = 42)
@section(".bss") private var bootDevice: ubyte
@section(".bss") private var selected: ubyte
@section(".bss") private var lastClickTick: uword
@section(".bss") private var lastClickIdx: ubyte
@section(".bss") private var labelX: uword[16]
@section(".bss") private var iconCache: ubyte[uword, 768]

private fun strLenB(s: string): ubyte {
    var n: ubyte = 0
    while (n < 255 && s[n] != 0) n++
    return n
}

private noinline fun setStatusWithLabel(prefix: string, idx: ubyte) {
    sb.setText(prefix)
    sb.appendText(GUI_APPS[idx].label)
}

private noinline fun showSelected() {
    setStatusWithLabel(a"Selected: ", selected)
}

private noinline fun loadIcons() {
    for (i: ubyte in 0 until GUI_APP_COUNT) {
        val glyph: ubyte = GUI_APPS[i].glyph
        swapIn(
            addrOf(iconCache) + i.toUword() * ICON_BYTES,
            udword(0, ICON_REU_BASE + glyph.toUword() * ICON_BYTES),
            ICON_BYTES
        )
    }
}

private noinline fun measureLabels() {
    withBatch {
        for (i: ubyte in 0 until GUI_APP_COUNT) {
            val label: string = GUI_APPS[i].label
            var len: ubyte = 0
            while (len < 60 && label[len] != 0) {
                guiSysBatchBuf[len.toUword()] = label[len]
                len++
            }
            val w: uword = sysGuiMeasureText(len, FontStyle.NORMAL)
            val col: ubyte = i % GRID_COLS
            val tileX: uword = 8 + col.toUword() * 64
            labelX[i] = if (w < 64) tileX + ((64 - w) ushr 1) else tileX
        }
    }
}

private noinline fun redraw() {
    win.draw {
        clear(win.fgBg)
        for (i: ubyte in 0 until GUI_APP_COUNT) {
            val col: ubyte = i % GRID_COLS
            val row: ubyte = i / GRID_COLS
            val tileX: uword = 8 + col.toUword() * 64
            val tileY: ubyte = (8 + row * 32).toUbyte()
            if (i == selected) {
                box(tileX + 6, tileY, 52, 26, GuiBoxStyle.SUNKEN)
            }
            val iconCol: ubyte = 3 + col * 8
            val iconRow: ubyte = 1 + row * 4
            blitCellsAt(iconCol, iconRow, 3, 2, addrOf(iconCache), i.toUword() * ICON_BYTES)
            text(labelX[i], (tileY + 16).toUbyte(), GUI_APPS[i].label, FontStyle.NORMAL)
        }
        sb.draw(this)
    }
}

private noinline fun launchSelected() {
    val idx: ubyte = selected
    setStatusWithLabel(a"Loading ", idx)
    redraw()
    val target: string = GUI_APPS[idx].target
    val res: ubyte = guiLaunchApp(
        bootDevice,
        strBytes(target),
        0,
        strLenB(target),
        GUI_APPS[idx].bank
    )
    if (res == GUI_LAUNCH_OK) {
        setStatusWithLabel(a"Started ", idx)
    } else if (res == GUI_LAUNCH_NO_TASK) {
        sb.setText(a"No free REU bank/task")
    } else {
        setStatusWithLabel(a"Load failed: ", idx)
    }
    redraw()
}

private noinline fun tileAt(x: uword, y: ubyte): ubyte {
    if (y >= STATUS_Y) return 0xff
    for (i: ubyte in 0 until GUI_APP_COUNT) {
        val col: ubyte = i % GRID_COLS
        val row: ubyte = i / GRID_COLS
        val tx: uword = 8 + col.toUword() * 64
        val ty: ubyte = (8 + row * 32).toUbyte()
        if (x >= tx && x < tx + 64 && y >= ty && y < ty + 26) {
            return i
        }
    }
    return 0xff
}

private const val LAUNCHER_MENU: MenuEntry[3] = [
    [0, a"Launcher"],
    [1, a"Launch"],
    [2, a"Close"]
]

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
    win.menuBarTable(LAUNCHER_MENU, 3)
    sb.setText(a"Double-click an icon to launch")
    redraw()

    win.eventLoop {
        if (isClose() || isMenu(2)) {
            win.close()
        } else if (isMenu(1)) {
            launchSelected()
        } else if (isKeyDown()) {
            val ch: ubyte = keyChar()
            if (ch == GuiKey.LEFT && (selected % GRID_COLS) > 0) {
                selected--
                showSelected()
                redraw()
            } else if (ch == GuiKey.RIGHT && (selected % GRID_COLS) < GRID_COLS - 1 && selected + 1 < GUI_APP_COUNT) {
                selected++
                showSelected()
                redraw()
            } else if (ch == GuiKey.UP && selected >= GRID_COLS) {
                selected = selected - GRID_COLS
                showSelected()
                redraw()
            } else if (ch == GuiKey.DOWN && selected + GRID_COLS < GUI_APP_COUNT) {
                selected = selected + GRID_COLS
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
}
