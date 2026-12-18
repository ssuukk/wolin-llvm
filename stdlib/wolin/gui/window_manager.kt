package wolin.gui

import wolin.os.*

// Display Server & Window Manager loop running as a standalone `--os-gui-proc`
// process (`gui_server.wproc`, REU Bank 5, $6000-$BFFF, priority 5).
//
// Communicates with the resident microkernel strictly via fixed syscalls
// (`sysGuiServerWait`, `sysGuiServerPopInput`, `sysGuiServerReply`,
// `sysGuiServerPostApp`) and resident scratch ($02B8-$02CB, $0300-$04FF).

@section(".bss") var guiDragWin: ubyte = 0
@section(".bss") internal var guiDragOffCol: ubyte = 0
@section(".bss") internal var guiServerReady: bool = false
@section(".bss") private var guiTaskManagerWin: ubyte = 0
@section(".bss") private var guiTaskManagerLastTick: uword = 0
@section(".bss") private var guiLauncherWin: ubyte = 0

const val TASK_MANAGER_REFRESH_TICKS: uword = 150 // 3 s at 50 Hz
const val LAUNCHER_APP_COUNT: ubyte = 4
private const val LN_FG_BG: ubyte = 0x0f   // BLACK on LIGHT_GRAY
private const val LN_CHROME: ubyte = 0x16  // WHITE on BLUE
private const val LN_BTN_X: uword = 8
private const val LN_BTN_W: uword = 144
private const val LN_BTN_Y0: ubyte = 16
private const val LN_BTN_STEP: ubyte = 14
private const val LN_BTN_H: ubyte = 12
private const val LN_TITLE: ubyte[8] = [
    0x4c, 0x61, 0x75, 0x6e, 0x63, 0x68, 0x65, 0x72
] // "Launcher"

const val TM_MAX_TASKS: ubyte = 16
private const val TM_FG_BG: ubyte = 0x0f     // BLACK on LIGHT_GRAY
private const val TM_CHROME: ubyte = 0x16    // WHITE on BLUE
private const val TM_TITLE: ubyte[12] = [
    0x54, 0x61, 0x73, 0x6b, 0x20, 0x4d, 0x61, 0x6e, 0x61, 0x67, 0x65, 0x72
] // "Task Manager"

@section(".bss") private var guiTaskLine: ubyte[40]
@section(".bss") private var guiTaskLineLen: ubyte = 0

private noinline fun tmPutCh(ch: ubyte) {
    if (guiTaskLineLen < 40) {
        guiTaskLine[guiTaskLineLen] = ch
        guiTaskLineLen++
    }
}

private noinline fun tmPutStr(s: string) {
    var i: ubyte = 0
    while (i < 40 && s[i] != 0) {
        tmPutCh(s[i])
        i++
    }
}

private noinline fun tmPutDec(vIn: uword) {
    var v: uword = vIn
    var div: uword = 10000
    var started: bool = false
    while (div > 0) {
        var d: ubyte = 0
        while (v >= div) {
            v = v - div
            d++
        }
        if (d != 0 || started || div == 1) {
            tmPutCh(0x30 + d)
            started = true
        }
        if (div == 10000) div = 1000
        else if (div == 1000) div = 100
        else if (div == 100) div = 10
        else if (div == 10) div = 1
        else div = 0
    }
}

private noinline fun tmBegin() {
    guiTaskLineLen = 0
}

private noinline fun tmDrawAt(wid: ubyte, x: uword, y: ubyte, style: ubyte) {
    guiSurfDrawTextAddr(wid, x, y, style, addrOf(guiTaskLine), 0, guiTaskLineLen)
}

private noinline fun guiTaskManagerRender(wid: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    guiSurfaceClear(wid, TM_FG_BG)

    var active: ubyte = 0
    var t: ubyte = 0
    while (t < TM_MAX_TASKS) {
        val info: uword = sysGuiTaskInfo(t)
        if ((info.lo & 0x0f) != 0) active++
        t++
    }
    var wins: ubyte = 0
    var w: ubyte = 0
    while (w < GUI_MAX_WINDOWS) {
        if (guiWinUsed[w]) wins++
        w++
    }

    val totalBanks: uword = sysGuiMemInfo(0)
    val usedBanks: uword = sysGuiMemInfo(1)
    val freeBanks: uword = sysGuiMemInfo(2)

    tmBegin()
    tmPutStr(a"Tasks: ")
    tmPutDec(active.toUword())
    tmPutStr(a"/16  Wins: ")
    tmPutDec(wins.toUword())
    tmPutStr(a"/12")
    tmDrawAt(wid, 5, 2, FontStyle.BOLD)

    tmBegin()
    tmPutStr(a"REU: ")
    tmPutDec(totalBanks)
    tmPutStr(a" banks (")
    tmPutDec(totalBanks shl 6)
    tmPutStr(a"K)")
    tmDrawAt(wid, 5, 11, FontStyle.NORMAL)

    tmBegin()
    tmPutStr(a"Proc used: ")
    tmPutDec(usedBanks)
    tmPutStr(a"  free: ")
    tmPutDec(freeBanks)
    tmDrawAt(wid, 5, 20, FontStyle.NORMAL)

    guiSurfHLine(wid, 4, 235, 29, GuiDrawMode.SET)

    val me: ubyte = sysCurrentTask()
    var rowY: ubyte = 34
    var shown: ubyte = 0
    t = 0
    while (t < TM_MAX_TASKS && shown < 10) {
        val info: uword = sysGuiTaskInfo(t)
        val packed: ubyte = info.lo
        val st: ubyte = packed & 0x0f
        if (st != 0) {
            val prio: ubyte = packed ushr 4
            val bank: ubyte = info.hi
            tmBegin()
            tmPutStr(a"T")
            tmPutDec(t.toUword())
            tmPutStr(a" P")
            tmPutDec(prio.toUword())
            if (bank == 0) {
                tmPutStr(a" RES ")
            } else {
                tmPutStr(a" B")
                tmPutDec(bank.toUword())
                tmPutStr(a" ")
            }
            if (st == 2) tmPutStr(a"RUN")
            else if (st == 1) tmPutStr(a"RDY")
            else if (st == 3) tmPutStr(a"SLP")
            else if (st == 4) tmPutStr(a"WAIT")
            else tmPutStr(a"?")
            if (t == me) tmPutStr(a" *")
            tmDrawAt(wid, 5, rowY, FontStyle.MONO)
            rowY = rowY + 9
            shown++
        }
        t++
    }
    guiRowFlush()
    guiTaskManagerLastTick = sysTicks()
}

// Periodically refresh the Task Manager popup while it is open (every 3 s).
private noinline fun guiTaskManagerPeriodic() {
    if (guiTaskManagerWin >= GUI_MAX_WINDOWS || !guiWinUsed[guiTaskManagerWin]) return
    val now: uword = sysTicks()
    if (now - guiTaskManagerLastTick >= TASK_MANAGER_REFRESH_TICKS) {
        guiTaskManagerRender(guiTaskManagerWin)
        guiCompositeDirty()
    }
}

// --- Server-owned Demo Launcher popup ---------------------------------------

private noinline fun guiLauncherRender(wid: ubyte) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    guiSurfaceClear(wid, LN_FG_BG)
    tmBegin()
    tmPutStr(a"Select a demo:")
    tmDrawAt(wid, 8, 3, FontStyle.BOLD)

    var i: ubyte = 0
    while (i < LAUNCHER_APP_COUNT) {
        val y: ubyte = LN_BTN_Y0 + (i * LN_BTN_STEP)
        guiSurfDrawBox(wid, LN_BTN_X, y, LN_BTN_W, LN_BTN_H, GuiBoxStyle.RAISED)
        tmBegin()
        if (i == 0) {
            tmPutStr(a"Hello")
        } else if (i == 1) {
            tmPutStr(a"Clock")
        } else if (i == 2) {
            tmPutStr(a"Notes")
        } else {
            tmPutStr(a"Calculator")
        }
        tmDrawAt(wid, LN_BTN_X + 8, y + 2, FontStyle.BOLD)
        i++
    }
    guiRowFlush()
}

private noinline fun guiLauncherAppTask(bank: ubyte): ubyte {
    var t: ubyte = 0
    while (t < TM_MAX_TASKS) {
        val info: uword = sysGuiTaskInfo(t)
        if ((info.lo & 0x0f) != 0 && info.hi == bank) {
            return t
        }
        t++
    }
    return GUI_TASK_NONE
}

private noinline fun guiLauncherAppWindow(tid: ubyte): ubyte {
    var w: ubyte = 0
    while (w < GUI_MAX_WINDOWS) {
        if (guiWinUsed[w] && guiWinOwner[w] == tid) return w
        w++
    }
    return GUI_WIN_NONE
}

private noinline fun guiLauncherActivate(appId: ubyte) {
    val bank: ubyte = (6 + appId).toUbyte()
    val tid: ubyte = guiLauncherAppTask(bank)
    if (tid != GUI_TASK_NONE) {
        // Already running: raise its window to the front.
        val wid: ubyte = guiLauncherAppWindow(tid)
        if (wid != GUI_WIN_NONE) {
            guiFocusWindow(wid)
        }
        return
    }
    // Closed: relaunch from the app's original REU process bank (6..9).
    sysExecReu(bank, 2)
}

private noinline fun guiLauncherHandleClick(lx: uword, ly: ubyte): bool {
    if (lx < LN_BTN_X || lx >= LN_BTN_X + LN_BTN_W) return false
    var i: ubyte = 0
    while (i < LAUNCHER_APP_COUNT) {
        val y: ubyte = LN_BTN_Y0 + (i * LN_BTN_STEP)
        if (ly >= y && ly < y + LN_BTN_STEP) {
            guiLauncherActivate(i)
            return true
        }
        i++
    }
    return false
}

// Open (or focus & refresh) the server-owned Launcher window.
fun guiLauncherOpen() {
    if (guiLauncherWin < GUI_MAX_WINDOWS && guiWinUsed[guiLauncherWin]) {
        guiFocusWindow(guiLauncherWin)
        guiLauncherRender(guiLauncherWin)
        return
    }
    val prev: ubyte = guiActiveWin
    val wid: ubyte = guiCreateWindow(
        GUI_OWNER_SYSTEM, 10, 5, 20, 10,
        LN_FG_BG, LN_CHROME, GuiWinFlag.CHROME,
        LN_TITLE, 8
    )
    if (wid == GUI_WIN_NONE) return
    guiLauncherWin = wid
    guiMenuLoadForActive()
    if (prev < GUI_MAX_WINDOWS && guiWinUsed[prev] && prev != wid) {
        postSimpleWinEvent(prev, GuiEventType.BLUR)
    }
    guiLauncherRender(wid)
}

// Close the server-owned Launcher popup and restore focus to the top app.
fun guiLauncherClose() {
    val wid: ubyte = guiLauncherWin
    guiLauncherWin = GUI_WIN_NONE
    if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid]) {
        guiDestroyWindow(wid)
        val newAct: ubyte = guiActiveWin
        if (newAct < GUI_MAX_WINDOWS && guiWinUsed[newAct]) {
            guiMarkDirtyRect(guiWinCol[newAct], guiWinRow[newAct], guiWinWCols[newAct], 1)
            postSimpleWinEvent(newAct, GuiEventType.FOCUS)
        }
    }
}

// Close whichever server-owned system window owns [wid].
fun guiCloseSystemWindow(wid: ubyte) {
    if (wid == guiTaskManagerWin) {
        guiTaskManagerClose()
    } else if (wid == guiLauncherWin) {
        guiLauncherClose()
    }
}

// Open (or focus & refresh) the server-owned Task Manager / memory popup.
fun guiTaskManagerOpen() {
    if (guiTaskManagerWin < GUI_MAX_WINDOWS && guiWinUsed[guiTaskManagerWin]) {
        guiFocusWindow(guiTaskManagerWin)
        guiTaskManagerRender(guiTaskManagerWin)
        return
    }
    val prev: ubyte = guiActiveWin
    val wid: ubyte = guiCreateWindow(
        GUI_OWNER_SYSTEM, 5, 4, 30, 18,
        TM_FG_BG, TM_CHROME, GuiWinFlag.CHROME,
        TM_TITLE, 12
    )
    if (wid == GUI_WIN_NONE) return
    guiTaskManagerWin = wid
    guiMenuLoadForActive()
    if (prev < GUI_MAX_WINDOWS && guiWinUsed[prev] && prev != wid) {
        postSimpleWinEvent(prev, GuiEventType.BLUR)
    }
    guiTaskManagerRender(wid)
}

// Close the server-owned Task Manager popup and restore focus to the top app.
fun guiTaskManagerClose() {
    val wid: ubyte = guiTaskManagerWin
    guiTaskManagerWin = GUI_WIN_NONE
    if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid]) {
        guiDestroyWindow(wid)
        val newAct: ubyte = guiActiveWin
        if (newAct < GUI_MAX_WINDOWS && guiWinUsed[newAct]) {
            guiMarkDirtyRect(guiWinCol[newAct], guiWinRow[newAct], guiWinWCols[newAct], 1)
            postSimpleWinEvent(newAct, GuiEventType.FOCUS)
        }
    }
}

fun guiServerInit() {
    if (guiServerReady) return
    guiCompositorInit()
    guiDragWin = GUI_WIN_NONE
    guiDragOffCol = 0
    guiTaskManagerWin = GUI_WIN_NONE
    guiTaskManagerLastTick = 0
    guiLauncherWin = GUI_WIN_NONE
    guiServerReady = true
    guiCompositeDirty()
}

private noinline fun postSimpleWinEvent(wid: ubyte, type: ubyte) {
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
    if (prev < GUI_MAX_WINDOWS && guiWinUsed[prev]) {
        postSimpleWinEvent(prev, GuiEventType.BLUR)
    }
    guiRaiseWindow(wid)
    guiMenuLoadForActive()
    postSimpleWinEvent(wid, GuiEventType.FOCUS)
}

private noinline fun forwardClientMouse(wid: ubyte, raw: GuiEvent^) {
    if (wid >= GUI_MAX_WINDOWS || !guiWinUsed[wid]) return
    if (guiWinOwner[wid] == GUI_OWNER_SYSTEM) return
    val clientX0: uword = guiWinCol[wid].toUword() shl 3
    val clientY0: ubyte = guiWinClientRow0(wid) shl 3
    val clientW: uword = guiWinRowBytes(wid)
    val clientH: ubyte = guiWinClientHRows(wid) shl 3
    if (raw.x < clientX0 || raw.y < clientY0) return
    val lx: uword = raw.x - clientX0
    val ly: ubyte = raw.y - clientY0
    if (lx >= clientW || ly >= clientH) return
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
            if (guiMenuBarEnabled && ev.y < 8) {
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
                if (hasChrome && row == guiWinRow[wid]) {
                    val leftX: uword = guiWinCol[wid].toUword() shl 3
                    if (ev.x < leftX + 10) {
                        if (guiWinOwner[wid] == GUI_OWNER_SYSTEM) {
                            guiCloseSystemWindow(wid)
                        } else {
                            postSimpleWinEvent(wid, GuiEventType.CLOSE)
                        }
                    } else {
                        guiDragWin = wid
                        guiDragOffCol = col - guiWinCol[wid]
                    }
                    return
                }
                if (guiWinOwner[wid] == GUI_OWNER_SYSTEM) {
                    if (wid == guiLauncherWin) {
                        val clientX0: uword = guiWinCol[wid].toUword() shl 3
                        val clientY0: ubyte = guiWinClientRow0(wid) shl 3
                        if (ev.x >= clientX0 && ev.y >= clientY0) {
                            guiLauncherHandleClick(ev.x - clientX0, ev.y - clientY0)
                        }
                    }
                } else {
                    forwardClientMouse(wid, ev)
                }
            }
        } else if (guiActiveWin < GUI_MAX_WINDOWS && guiWinUsed[guiActiveWin]) {
            forwardClientMouse(guiActiveWin, ev)
        }
    } else if (ev.type == GuiEventType.MOUSE_MOVE) {
        if (guiDragWin != GUI_WIN_NONE) {
            if (guiDragWin < GUI_MAX_WINDOWS && guiWinUsed[guiDragWin]) {
                val curCol: ubyte = (ev.x ushr 3).toUbyte()
                val curRow: ubyte = ev.y ushr 3
                val targetCol: ubyte = if (curCol > guiDragOffCol) curCol - guiDragOffCol else 0
                guiMoveWindow(guiDragWin, targetCol, curRow)
            } else {
                guiDragWin = GUI_WIN_NONE
            }
            return
        }
        if (guiOpenMenuIdx != GUI_MENU_NONE) {
            guiMenuHandleHover(ev.x, ev.y)
            return
        }
        val act: ubyte = guiActiveWin
        if (act < GUI_MAX_WINDOWS && guiWinUsed[act] &&
            (guiWinFlags[act] & GuiWinFlag.MOUSE_MOVE) != 0
        ) {
            forwardClientMouse(act, ev)
        }
    } else if (ev.type == GuiEventType.MOUSE_UP) {
        if (guiDragWin != GUI_WIN_NONE) {
            guiDragWin = GUI_WIN_NONE
            return
        }
        if (guiActiveWin < GUI_MAX_WINDOWS && guiWinUsed[guiActiveWin]) {
            forwardClientMouse(guiActiveWin, ev)
        }
    } else if (ev.type == GuiEventType.KEY_DOWN || ev.type == GuiEventType.KEY_UP) {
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

// Handle one synchronous RPC request placed in $02C4-$02C8 (+ $0300-$04FF).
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
        var titleTmp: ubyte[24]
        var i: ubyte = 0
        while (i < tlen) {
            titleTmp[i] = guiSysBatchBuf[7 + i.toUword()]
            i++
        }
        val wid: ubyte = guiCreateWindow(
            caller, col, row, wCols, hRows, fgBg, chromeFgBg, argY, titleTmp, tlen
        )
        if (wid != GUI_WIN_NONE) {
            guiMenuLoadForActive()
            guiCompositeDirty()
        }
        guiRpcRetA = wid
    } else if (op == GuiRpcOp.DESTROY_WINDOW) {
        val wid: ubyte = argAX.lo
        if (wid < GUI_MAX_WINDOWS && guiWinUsed[wid] && guiWinOwner[wid] == caller) {
            guiDestroyWindow(wid)
            guiCompositeDirty()
        }
    } else if (op == GuiRpcOp.DRAW) {
        val wid: ubyte = argY
        var len: uword = argAX
        if (len > 512) len = 512
        val ok: bool = wid < GUI_MAX_WINDOWS &&
            guiWinUsed[wid] &&
            guiWinOwner[wid] == caller &&
            guiExecDrawBatchAddr(wid, 0x0300, len)
        if (ok) {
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
        guiTaskManagerPeriodic()
    }
}
