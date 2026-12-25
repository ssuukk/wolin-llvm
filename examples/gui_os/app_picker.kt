// examples/gui_os/app_picker.kt - Standalone IEC/Meatloaf file picker .wproc
//
// Launched by apps that need Open/Save selection. Receives a 64-byte request
// block through Bank 0:$7E00, renders the shared file_req UI in its own
// window, then publishes a 64-byte result block to Bank 0:$7E40 before exit.

package demo.gui_os_picker

import c64.reu.*
import wolin.gui.*
import wolin.os.*

private const val WIN_COL: ubyte = 4
private const val WIN_ROW: ubyte = 1
private const val WIN_W_COLS: ubyte = 32
private const val WIN_H_ROWS: ubyte = 22

private const val PANEL_X: uword = 4
private const val PANEL_Y: ubyte = 3
private const val PANEL_W: uword = 248
private const val PANEL_H: ubyte = 155

private var win = GuiWindow()
@section(".bss") private var initialName: ubyte[56]

private noinline fun redraw() {
    win.draw {
        clear(win.fgBg)
        fileReqDraw(this)
    }
}

fun main() {
    var block: ubyte[64]
    val loadErr: ubyte = filePickLoadBlock(FILE_PICK_BLOCK_REQ, block, 64)
    if (loadErr != 0 || block[0] != FILE_PICK_MAGIC_0 || block[1] != FILE_PICK_MAGIC_1) {
        filePickPublishResult(FILE_REQ_CANCEL, 8, initialName, 0)
        sysExit()
        while (true) {}
    }

    var mode: ubyte = block[2]
    if (mode != FILE_REQ_SAVE) mode = FILE_REQ_OPEN
    val device: ubyte = block[3]
    var nameLen: ubyte = block[4]
    if (nameLen > FILE_PICK_MAX_NAME) nameLen = FILE_PICK_MAX_NAME
    for (i: ubyte in 0 until nameLen) {
        initialName[i] = block[(5 + i).toUbyte()]
    }
    initialName[nameLen] = 0

    val title: string = if (mode == FILE_REQ_SAVE) a"Save" else a"Open"
    win.openColors(
        col = WIN_COL, row = WIN_ROW, wCols = WIN_W_COLS, hRows = WIN_H_ROWS,
        title = title,
        lead = GuiColor.BLACK, bg = GuiColor.WHITE,
        chromeLead = GuiColor.BLACK, chromeBg = GuiColor.WHITE
    )

    fileReqBegin(mode, device, initialName, nameLen, PANEL_X, PANEL_Y, PANEL_W, PANEL_H)
    redraw()

    var result: ubyte = FILE_REQ_NONE
    win.eventLoop {
        if (isClose()) {
            result = FILE_REQ_CANCEL
            win.close()
        } else if (isKeyDown()) {
            val r: ubyte = fileReqKey(this.param, this.mods)
            if (r == FILE_REQ_ACCEPT || r == FILE_REQ_CANCEL) {
                result = r
                win.close()
            } else if (r == FILE_REQ_CHANGED) {
                redraw()
            }
        } else if (isMouseDown() || this.type == GuiEventType.MOUSE_MOVE || isMouseUp()) {
            val r: ubyte = fileReqMouseEvent(this)
            if (r == FILE_REQ_ACCEPT || r == FILE_REQ_CANCEL) {
                result = r
                win.close()
            } else if (r == FILE_REQ_CHANGED) {
                redraw()
            }
        }
    }

    val pickedDevice: ubyte = fileReqDevice()
    if (result == FILE_REQ_ACCEPT) {
        val n: ubyte = fileReqCopyName(initialName, FILE_PICK_MAX_NAME)
        filePickPublishResult(FILE_REQ_ACCEPT, pickedDevice, initialName, n)
    } else {
        filePickPublishResult(FILE_REQ_CANCEL, pickedDevice, initialName, 0)
    }
    fileReqEnd()
    win.close()
    sysExit()
    while (true) {}
}
