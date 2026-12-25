package wolin.gui

import c64.reu.*
import wolin.os.*

// Display Server & Window Manager loop running as a standalone `--os-gui-proc`
// process (`gui_server.wproc`, REU Bank 5, $6000-$BFFF, priority 5).
//
// Communicates with the resident microkernel strictly via fixed syscalls
// (`sysGuiServerWait`, `sysGuiServerPopInput`, `sysGuiServerReply`,
// `sysGuiServerPostApp`) and resident scratch ($02B8-$02CB, $0300-$04FF).

const val GUI_LAUNCHER_APP_BANK: ubyte = 9
const val GUI_FILES_APP_BANK: ubyte = 10
const val GUI_TASKS_APP_BANK: ubyte = 11
const val GUI_WEB_APP_BANK: ubyte = 12
const val TM_MAX_TASKS: ubyte = 16
private const val SYS_APP_COUNT: ubyte = 4

@section(".bss") var guiDragWin: ubyte = 0
@section(".bss") internal var guiDragOffCol: ubyte = 0
@section(".bss") internal var guiDragOffRow: ubyte = 0
@section(".bss") internal var guiMouseCaptureWin: ubyte = 0
@section(".bss") internal var guiServerReady: bool = false
@section(".bss") private var guiSwallowSpaceUp: bool = false
@section(".bss") private var guiSysAppTid: ubyte[4]
private var guiTitleCmp: ubyte[24]^0xff98

private const val GUI_OVL_SYSAPP: ubyte = 2

@section(".ovl2")
private const val SYS_APP_NAMES: ubyte[21] = [
    0x46, 0x49, 0x4c, 0x45, 0x53,                   // "FILES"    (slot 0, off 0, len 5)
    0x54, 0x41, 0x53, 0x4b, 0x53,                   // "TASKS"    (slot 1, off 5, len 5)
    0x57, 0x45, 0x42,                               // "WEB"      (slot 2, off 10, len 3)
    0x4c, 0x41, 0x55, 0x4e, 0x43, 0x48, 0x45, 0x52  // "LAUNCHER" (slot 3, off 13, len 8)
]
@section(".ovl2")
private const val SYS_APP_OFF: ubyte[4] = [0, 5, 10, 13]
@section(".ovl2")
private const val SYS_APP_LEN: ubyte[4] = [5, 5, 3, 8]
@section(".ovl2")
private const val SYS_APP_BANK: ubyte[4] = [
    GUI_FILES_APP_BANK, GUI_TASKS_APP_BANK, GUI_WEB_APP_BANK, GUI_LAUNCHER_APP_BANK
]
// Window titles used to locate an already-running core app regardless of which
// REU bank it was loaded into. Packed ASCII: "Volumes", "Task Manager", "Web", "Launcher".
@section(".ovl2")
private const val SYS_APP_TITLES: ubyte[30] = [
    0x56, 0x6f, 0x6c, 0x75, 0x6d, 0x65, 0x73,                               // "Volumes" (0, 7)
    0x54, 0x61, 0x73, 0x6b, 0x20, 0x4d, 0x61, 0x6e, 0x61, 0x67, 0x65, 0x72, // "Task Manager" (7, 12)
    0x57, 0x65, 0x62,                                                       // "Web" (19, 3)
    0x4c, 0x61, 0x75, 0x6e, 0x63, 0x68, 0x65, 0x72                          // "Launcher" (22, 8)
]
@section(".ovl2")
private const val SYS_APP_TITLE_OFF: ubyte[4] = [0, 7, 19, 22]
@section(".ovl2")
private const val SYS_APP_TITLE_LEN: ubyte[4] = [7, 12, 3, 8]

// --- App activation helpers (used by Desktop Icons and Wolin -> Launcher; Overlay 2) --

// Locate an existing window whose title matches the packed title table entry.
// Avoids matching process banks: dynamically loaded apps can land in the same
// REU bank number as a pre-packed core app (e.g. prefs in bank 11).
@section(".ovl2")
private fun guiFindAppWindowByTitle(titleOff: ubyte, titleLen: ubyte): ubyte {
    var w: ubyte = 0
    while (w < GUI_MAX_WINDOWS) {
        if (guiWinUsed[w] && guiWinTitleLen[w] == titleLen) {
            guiReuXfer(
                GUI_TITLE_TMP_ADDR, guiWinReuBank(w),
                guiWinReuBase(w) + GUI_TITLE_REU_OFFSET,
                titleLen.toUword(), ReuCommand.FETCH
            )
            var i: ubyte = 0
            var match: bool = true
            while (i < titleLen) {
                if (guiTitleCmp[i] != SYS_APP_TITLES[titleOff + i]) {
                    match = false
                    break
                }
                i++
            }
            if (match) return w
        }
        w++
    }
    return GUI_WIN_NONE
}

@section(".ovl2")
private fun guiFindAppWindow(tid: ubyte): ubyte {
    var w: ubyte = 0
    while (w < GUI_MAX_WINDOWS) {
        if (guiWinUsed[w] && guiWinOwner[w] == tid) return w
        w++
    }
    return GUI_WIN_NONE
}

// Focus an already-running core system app (slot 0 = Files, slot 1 = Tasks,
// slot 2 = Web, slot 3 = Launcher), or launch it on demand from `guiBootDevice`
// when IEC is attached, or from its pre-packed REU bank in REU-only mode.
@section(".ovl2")
private fun guiActivateSystemAppOvl(slot: ubyte) {
    if (slot >= SYS_APP_COUNT) return
    val bank: ubyte = SYS_APP_BANK[slot]
    var tid: ubyte = guiSysAppTid[slot]
    if (tid < TM_MAX_TASKS) {
        if ((sysGuiTaskInfo(tid).lo & 0x0f) == 0) {
            tid = GUI_TASK_NONE
            guiSysAppTid[slot] = GUI_TASK_NONE
        }
    } else {
        tid = GUI_TASK_NONE
    }
    if (tid != GUI_TASK_NONE) {
        val wid: ubyte = guiFindAppWindow(tid)
        if (wid != GUI_WIN_NONE) {
            guiFocusWindow(wid)
            return
        }
    }
    val existing: ubyte = guiFindAppWindowByTitle(SYS_APP_TITLE_OFF[slot], SYS_APP_TITLE_LEN[slot])
    if (existing != GUI_WIN_NONE) {
        guiSysAppTid[slot] = guiWinOwner[existing]
        guiFocusWindow(existing)
        return
    }
    var spawned: ubyte = GUI_TASK_NONE
    if (guiIecOpProbe()) {
        // Booted with IEC/Meatloaf: ALWAYS load from boot device + saved boot
        // path via guiRowBuf ($0640) so dynamically allocated REU banks (which
        // may hold HELLO/LAUNCHER/etc. in Banks 9..12!) are never mis-launched.
        var dev: ubyte = guiBootDevice
        if (dev < 8 || dev > 30) dev = 8
        guiRowInvalidate()
        val blen: ubyte = guiIecOpBootPath(0x80)
        val off: ubyte = SYS_APP_OFF[slot]
        val nlen: ubyte = SYS_APP_LEN[slot]
        var i: ubyte = 0
        while (i < nlen) {
            guiRowBuf[(blen + i).toUword()] = SYS_APP_NAMES[off + i]
            i++
        }
        val res: uword = guiIecOpExec(dev, 2, (blen + nlen) | 0x80)
        spawned = res.lo
    } else {
        // REU-only mode (no IEC drive attached): launch pre-packed REU bank.
        spawned = sysExecReu(bank, 2)
    }
    if (spawned < TM_MAX_TASKS) {
        guiSysAppTid[slot] = spawned
    }
}

noinline fun guiActivateSystemApp(slot: ubyte) {
    val prev: ubyte = procOvlEnter(GUI_OVL_SYSAPP)
    defer { procOvlLeave(prev) }
    guiActivateSystemAppOvl(slot)
}

fun guiTaskManagerOpen() {
    guiActivateSystemApp(1)
}

fun guiLauncherOpen() {
    guiActivateSystemApp(3)
}

fun guiCloseSystemWindow(wid: ubyte) {
    // All system tools (Task Manager, Volumes, Launcher) run as standard .wproc apps.
}

fun guiServerInit() {
    if (guiServerReady) return
    guiCompositorInit()
    guiReuFill(GUI_CLIP_REU_BANK, GUI_CLIP_HDR_REU_OFF, GUI_CLIP_HDR_SIZE, 0)
    guiDragWin = GUI_WIN_NONE
    guiDragOffCol = 0
    guiDragOffRow = 0
    guiMouseCaptureWin = GUI_WIN_NONE
    guiSwallowSpaceUp = false
    guiSysAppTid[0] = GUI_TASK_NONE
    guiSysAppTid[1] = GUI_TASK_NONE
    guiSysAppTid[2] = GUI_TASK_NONE
    guiSysAppTid[3] = GUI_TASK_NONE
    guiServerReady = true
    guiCompositeDirty()
}

internal noinline fun postSimpleWinEvent(wid: ubyte, type: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    if (guiWinOwner[wid] == GUI_OWNER_SYSTEM) return
    var ev: GuiEvent
    ev.type = type
    ev.winId = wid
    ev.x = 0
    ev.y = 0
    ev.mods = 0
    ev.param = 0
    guiServerSendToTask(guiWinOwner[wid], ev)
}

// Change active focus to [wid], emitting BLUR/FOCUS and swapping the Top Menu Bar.
noinline fun guiFocusWindow(wid: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    val prev: ubyte = guiActiveWin
    if (prev == wid) return
    guiMouseCaptureWin = GUI_WIN_NONE
    if (prev < GUI_MAX_WINDOWS && guiWinUsed[prev]) {
        postSimpleWinEvent(prev, GuiEventType.BLUR)
    }
    guiRaiseWindow(wid)
    guiMenuLoadForActive()
    postSimpleWinEvent(wid, GuiEventType.FOCUS)
}

// Cycle open windows (Alt-Tab equivalent: C=+Space / Ctrl+Space forward,
// Shift+C=+Space / Shift+Ctrl+Space backward).
noinline fun guiCycleWindow(reverse: bool) {
    guiDragWin = GUI_WIN_NONE
    guiMouseCaptureWin = GUI_WIN_NONE
    guiMenuCloseDropdown()
    if (guiWinZCount < 2) return
    if (!reverse) {
        val nextWid: ubyte = guiWinZOrder[0]
        guiFocusWindow(nextWid)
    } else {
        val prev: ubyte = guiActiveWin
        if (prev < GUI_MAX_WINDOWS && guiWinUsed[prev]) {
            postSimpleWinEvent(prev, GuiEventType.BLUR)
        }
        val nextWid: ubyte = guiDemoteTopWindow()
        guiMenuLoadForActive()
        postSimpleWinEvent(nextWid, GuiEventType.FOCUS)
    }
}

private noinline fun forwardClientMouse(wid: ubyte, raw: GuiEvent^, clamp: bool = false) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    if (guiWinOwner[wid] == GUI_OWNER_SYSTEM) return
    val clientX0: uword = guiWinCol[wid].toUword() shl 3
    val clientY0: ubyte = guiWinClientRow0(wid) shl 3
    val clientW: uword = guiWinRowBytes(wid)
    val clientH: ubyte = guiWinClientHRows(wid) shl 3
    if (clientW == 0 || clientH == 0) return
    var lx: uword = 0
    var ly: ubyte = 0
    if (clamp) {
        if (raw.x > clientX0) {
            val dx: uword = raw.x - clientX0
            lx = if (dx < clientW) dx else clientW - 1
        }
        if (raw.y > clientY0) {
            val dy: ubyte = raw.y - clientY0
            ly = if (dy < clientH) dy else clientH - 1
        }
    } else {
        if (raw.x < clientX0 || raw.y < clientY0) return
        lx = raw.x - clientX0
        ly = raw.y - clientY0
        if (lx >= clientW || ly >= clientH) return
    }
    var outEv: GuiEvent
    outEv.type = raw.type
    outEv.winId = wid
    outEv.x = lx
    outEv.y = ly
    outEv.mods = raw.mods
    outEv.param = raw.param
    guiServerSendToTask(guiWinOwner[wid], outEv)
}

// Process one raw input event inside gui_server.wproc.
noinline fun guiServerProcessEvent(ev: GuiEvent^) {
    if (ev.type == GuiEventType.MOUSE_DOWN) {
        if ((ev.param.lo & GuiMod.LMB) != 0) {
            if (guiOpenMenuIdx != GUI_MENU_NONE) {
                guiMenuHandleDropClick(ev.x, ev.y)
                return
            }
            if (guiMenuBarEnabled && ev.y < (GUI_MENUBAR_ROWS shl 3)) {
                guiMenuHandleBarClick(ev.x)
                return
            }
            val col: ubyte = (ev.x ushr 3).toUbyte()
            val row: ubyte = ev.y ushr 3
            val wid: ubyte = guiCellOwnerAt(col, row)
            if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid]) {
                if (wid != guiActiveWin) {
                    guiFocusWindow(wid)
                }
                val hasChrome: bool = (guiWinFlags[wid] & GuiWinFlag.CHROME) != 0
                if (hasChrome && row >= guiWinRow[wid] && row < guiWinRow[wid] + GUI_CHROME_ROWS) {
                    val leftX: uword = guiWinCol[wid].toUword() shl 3
                    val topY: ubyte = guiWinRow[wid] shl 3
                    if (ev.x >= leftX + 3 && ev.x < leftX + 16 &&
                        ev.y >= topY + 2 && ev.y < topY + 14
                    ) {
                        postSimpleWinEvent(wid, GuiEventType.CLOSE)
                    } else {
                        guiDragWin = wid
                        guiDragOffCol = col - guiWinCol[wid]
                        guiDragOffRow = row - guiWinRow[wid]
                    }
                    return
                }
                guiMouseCaptureWin = wid
                forwardClientMouse(wid, ev, false)
            } else if (wid == GUI_OWNER_DESKTOP) {
                guiDesktopHandleClick(col, row)
            }
        } else if (guiActiveWin < GUI_MAX_WINDOWS && guiWinUsed[guiActiveWin]) {
            forwardClientMouse(guiActiveWin, ev, false)
        }
    } else if (ev.type == GuiEventType.MOUSE_MOVE) {
        if (guiDragWin != GUI_WIN_NONE) {
            if (guiDragWin < GUI_MAX_WINDOWS && guiWinUsed[guiDragWin]) {
                val curCol: ubyte = (ev.x ushr 3).toUbyte()
                val curRow: ubyte = ev.y ushr 3
                val targetCol: ubyte = if (curCol > guiDragOffCol) curCol - guiDragOffCol else 0
                val targetRow: ubyte = if (curRow > guiDragOffRow) curRow - guiDragOffRow else 0
                guiMoveWindow(guiDragWin, targetCol, targetRow)
            } else {
                guiDragWin = GUI_WIN_NONE
            }
            return
        }
        if (guiOpenMenuIdx != GUI_MENU_NONE) {
            guiMenuHandleHover(ev.x, ev.y)
            return
        }
        if (guiMouseCaptureWin != GUI_WIN_NONE) {
            if (guiMouseCaptureWin < GUI_MAX_WINDOWS && guiWinUsed[guiMouseCaptureWin]) {
                forwardClientMouse(guiMouseCaptureWin, ev, true)
            } else {
                guiMouseCaptureWin = GUI_WIN_NONE
            }
            return
        }
        val act: ubyte = guiActiveWin
        if (act < GUI_MAX_WINDOWS && guiWinUsed[act] &&
            (guiWinFlags[act] & GuiWinFlag.MOUSE_MOVE) != 0
        ) {
            forwardClientMouse(act, ev, false)
        }
    } else if (ev.type == GuiEventType.MOUSE_UP) {
        if (guiDragWin != GUI_WIN_NONE) {
            guiDragWin = GUI_WIN_NONE
            return
        }
        if (guiMouseCaptureWin != GUI_WIN_NONE) {
            val cap: ubyte = guiMouseCaptureWin
            guiMouseCaptureWin = GUI_WIN_NONE
            forwardClientMouse(cap, ev, true)
            return
        }
        if (guiActiveWin < GUI_MAX_WINDOWS && guiWinUsed[guiActiveWin]) {
            forwardClientMouse(guiActiveWin, ev, false)
        }
    } else if (ev.type == GuiEventType.KEY_DOWN || ev.type == GuiEventType.KEY_UP) {
        // Global window-cycle hotkey: C=+Space or Ctrl+Space (+ Shift for reverse).
        if (ev.param == 0x0020) {
            if (ev.type == GuiEventType.KEY_DOWN && (ev.mods & (GuiMod.CBM | GuiMod.CTRL)) != 0) {
                guiSwallowSpaceUp = true
                guiCycleWindow((ev.mods & GuiMod.SHIFT) != 0)
                return
            }
            if (ev.type == GuiEventType.KEY_UP && guiSwallowSpaceUp) {
                guiSwallowSpaceUp = false
                return
            }
        }
        val act: ubyte = guiActiveWin
        if (act < GUI_MAX_WINDOWS && guiWinUsed[act] && guiWinOwner[act] != GUI_OWNER_SYSTEM) {
            var keyEv: GuiEvent
            keyEv.type = ev.type
            keyEv.winId = act
            keyEv.x = 0
            keyEv.y = 0
            keyEv.mods = ev.mods
            keyEv.param = ev.param
            guiServerSendToTask(guiWinOwner[act], keyEv)
        }
    }
}

// Handle one synchronous RPC request placed in $02C4-$02C8 (+ $0300-$063F).
private noinline fun handleRpc() {
    val op: ubyte = guiRpcOp
    val caller: ubyte = guiRpcCallerTid
    val argY: ubyte = guiRpcArgY
    val argAX: uword = uword(guiRpcArgX, guiRpcArgA)
    guiRpcRetA = 0
    guiRpcRetX = 0
    guiRpcRetC = 0

    if (op == GuiRpcOp.CREATE_WINDOW) {
        val col: ubyte = guiSysBatchBuf[0]
        val row: ubyte = guiSysBatchBuf[1]
        val wCols: ubyte = guiSysBatchBuf[2]
        val hRows: ubyte = guiSysBatchBuf[3]
        val fgBg: ubyte = guiSysBatchBuf[4]
        val chromeFgBg: ubyte = guiSysBatchBuf[5]
        var tlen: ubyte = guiSysBatchBuf[6]
        if (tlen > GUI_WIN_TITLE_MAX) tlen = GUI_WIN_TITLE_MAX
        val wid: ubyte = guiCreateWindow(
            caller, col, row, wCols, hRows, fgBg, chromeFgBg, argY, 0x0307, tlen
        )
        if (wid != GUI_WIN_NONE) {
            guiMenuLoadForActive()
            guiCompositeDirty()
        }
        guiRpcRetA = wid
    } else if (op == GuiRpcOp.DESTROY_WINDOW) {
        val wid: ubyte = argAX.lo
        if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid] && guiWinOwner[wid] == caller) {
            if (wid == guiMouseCaptureWin) guiMouseCaptureWin = GUI_WIN_NONE
            guiDestroyWindow(wid)
            guiCompositeDirty()
        }
    } else if (op == GuiRpcOp.DRAW) {
        val wid: ubyte = argY
        val more: bool = (argAX & GUI_DRAW_MORE_FLAG) != 0
        var len: uword = argAX & 0x7fff
        if (len > GUI_BATCH_BUF_SIZE) len = GUI_BATCH_BUF_SIZE
        val ok: bool = wid < GUI_MAX_WINDOWS &&
            guiWinUsed[wid] &&
            guiWinOwner[wid] == caller &&
            guiExecDrawBatchAddr(wid, 0x0300, len)
        if (ok && !more) {
            guiCompositeDirty()
        }
        guiRpcRetC = if (ok) 1 else 0
    } else if (op == GuiRpcOp.SET_MENU) {
        val wid: ubyte = argY
        val ok: bool = wid < GUI_MAX_WINDOWS &&
            guiWinUsed[wid] &&
            guiWinOwner[wid] == caller &&
            guiMenuSetForWindow(wid, 0x0300, argAX)
        if (ok) {
            guiCompositeDirty()
        }
        guiRpcRetC = if (ok) 1 else 0
    } else if (op == GuiRpcOp.MEASURE_TEXT) {
        val w: uword = guiMeasureTextAddr(0x0300, argAX.lo, argY)
        guiRpcRetA = w.lo
        guiRpcRetX = w.hi
    }
    sysGuiServerReply()
}

// Main entry loop for `gui_server.wproc` (Bank 5, priority 5).
fun guiServerRun() {
    guiServerInit()
    var ev: GuiEvent
    while (true) {
        val bits: ubyte = sysGuiServerWait()
        if ((bits & GuiWakeBit.RPC) != 0) {
            handleRpc()
        }
        if ((bits & GuiWakeBit.INPUT) != 0) {
            var any: bool = false
            while (sysGuiServerPopInput()) {
                copyEventFromSrvBuf(ev)
                guiServerProcessEvent(ev)
                any = true
            }
            if (any) {
                guiCompositeDirty()
            }
        }
        guiMenuClockTick()
    }
}
