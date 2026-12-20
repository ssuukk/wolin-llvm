package wolin.gui

// Shared GUI event types and fixed-address `$0930-$0945` GUI syscall ABI.
//
// Both the resident GUI kernel and standalone `--os-gui-proc` `.wproc` apps
// import this file. It has zero kernel-internal dependencies.

enum GuiEventType {
    NONE = 0,
    MOUSE_DOWN = 1,
    MOUSE_UP = 2,
    MOUSE_MOVE = 3,
    KEY_DOWN = 4,
    KEY_UP = 5,
    MENU_ACTION = 6,
    FOCUS = 7,
    BLUR = 8,
    RESIZE = 9,
    CLOSE = 10,
    TIMER = 11,
    USER = 12
}

enum GuiMod {
    LMB = 0x01,
    RMB = 0x02,
    SHIFT = 0x04,
    CTRL = 0x08,
    CBM = 0x10
}

// Non-printable key codes delivered in GuiEvent.param.lo for KEY_DOWN / KEY_UP.
enum GuiKey {
    BACKSPACE = 0x08,
    RETURN = 0x0d,
    ESC = 0x1b,
    UP = 0x80,
    DOWN = 0x81,
    LEFT = 0x82,
    RIGHT = 0x83,
    HOME = 0x84,
    F1 = 0x85,
    F3 = 0x86,
    F5 = 0x87,
    F7 = 0x88
}

// Fixed 8-byte structured GUI event exchanged across the syscall boundary via
// the resident scratch slot at $02B8-$02BF.
struct GuiEvent {
    var type: ubyte
    var winId: ubyte
    var x: uword
    var y: ubyte
    var mods: ubyte
    var param: uword
}

const val GUI_WIN_NONE: ubyte = 0xff

enum GuiWinFlag {
    CHROME = 0x01,       // top row is window title bar with [x] gadget
    VISIBLE = 0x02,      // window is shown in z-order
    MOUSE_MOVE = 0x04    // opt-in MOUSE_MOVE delivery
}

enum FontStyle {
    NORMAL = 0x00,
    MONO = 0x01,    // fixed 6 px advance (~53 chars across 320 px)
    BOLD = 0x02,    // faux bold: row | (row ushr 1), +1 px advance in proportional mode
    INVERT = 0x04,  // clear glyph pixels instead of setting them (for inverted bars/buttons)
    MONO8 = 0x08    // fixed 8 px cell-aligned monospace (40 chars across 320 px)
}

enum GuiDrawOp {
    CLEAR = 1,          // [op, fgBg]
    SET_CELL_COLOR = 2, // [op, col, row, wCols, hRows, fgBg]
    FILL_RECT = 3,      // [op, xLo, xHi, y, wLo, wHi, h, mode]
    DRAW_BOX = 4,       // [op, xLo, xHi, y, wLo, wHi, h, style]
    DRAW_LINE = 5,      // [op, x0Lo, x0Hi, y0, x1Lo, x1Hi, y1, mode]
    DRAW_TEXT = 6,      // [op, xLo, xHi, y, style, len, bytes...]
    BLIT_CELLS = 7      // [op, col, row, wCols, hRows, rawBytes...]
}

enum GuiDrawMode {
    CLEAR = 0,
    SET = 1,
    INVERT = 2,
    DITHER = 3
}

enum GuiBoxStyle {
    SINGLE = 0,
    RAISED = 1,
    SUNKEN = 2
}

// Resident 8-byte event exchange buffer for client apps ($02B8-$02BF).
var guiSysEventBuf: GuiEvent^0x02b8

// Separate 8-byte event exchange buffer for gui_server.wproc ($02D0-$02D7) so
// server input popping/posting can never clobber a client app's received event.
var guiSrvEventBuf: GuiEvent^0x02d0

// Resident IEC boot device number ($02D8), populated by boot.prg / kernel.kt
// from KERNAL $00BA (8..30; defaults to 8 when booted without IEC).
var guiBootDevice: ubyte^0x02d8

// Resident RPC header between microkernel and gui_server.wproc ($02C4-$02CB).
enum GuiRpcOp {
    NONE = 0,
    CREATE_WINDOW = 1,
    DESTROY_WINDOW = 2,
    DRAW = 3,
    SET_MENU = 4,
    MEASURE_TEXT = 5,
    MOVE_WINDOW = 6
}

enum GuiWakeBit {
    INPUT = 0x01,
    RPC = 0x02
}

var guiRpcOp: ubyte^0x02c4
var guiRpcCallerTid: ubyte^0x02c5
var guiRpcArgY: ubyte^0x02c6
var guiRpcArgA: ubyte^0x02c7
var guiRpcArgX: ubyte^0x02c8
var guiRpcRetA: ubyte^0x02c9
var guiRpcRetX: ubyte^0x02ca
var guiRpcRetC: ubyte^0x02cb

// Resident 832-byte draw/menu/text transfer staging buffer ($0300-$063F).
const val GUI_BATCH_BUF_SIZE: uword = 832
// High bit on sysGuiDraw `len`: execute commands into the window's REU surface
// without compositing yet (used by DrawBatch auto-flushing for atomic multi-chunk frames).
const val GUI_DRAW_MORE_FLAG: uword = 0x8000
var guiSysBatchBuf: ubyte[uword, 832]^0x0300

// --- Fixed GUI syscall vectors ($0930-$0951) ---

fun sysGuiCreateWindow^0x0930(arg: uword^CPU.AX, flags: ubyte^CPU.Y): ubyte^CPU.A

fun sysGuiDestroyWindow^0x0933(winId: ubyte^CPU.A)

fun sysGuiWaitEventRaw^0x0936(timeout: uword^CPU.AX): bool

fun sysGuiPollEventRaw^0x0939(): bool

fun sysGuiPostUserEvent^0x093c(targetTid: ubyte^CPU.Y, param: uword^CPU.AX): bool

fun sysGuiDraw^0x093f(winId: ubyte^CPU.Y, len: uword^CPU.AX): bool

fun sysGuiSetMenu^0x0942(winId: ubyte^CPU.Y, len: uword^CPU.AX): bool

fun sysGuiMeasureText^0x0945(len: ubyte^CPU.A, style: ubyte^CPU.Y): uword^CPU.AX

// Display-server-only syscalls (called by gui_server.wproc in Bank 5).
fun sysGuiServerWait^0x0948(): ubyte^CPU.A

fun sysGuiServerPopInput^0x094b(): bool

fun sysGuiServerReply^0x094e()

fun sysGuiServerPostApp^0x0951(targetTid: ubyte^CPU.Y): bool

// Kernel task/memory snapshot syscalls (used by the Display Server popup).
//   sysGuiTaskInfo: A = (prio << 4) | state, X = procBank (0 = resident)
//   sysGuiMemInfo:  0 = total REU banks, 1 = used proc banks, 2 = free proc banks
fun sysGuiTaskInfo^0x0954(taskId: ubyte^CPU.A): uword^CPU.AX

fun sysGuiMemInfo^0x0957(kind: ubyte^CPU.A): uword^CPU.AX

// Client-side staging lock for the shared `guiSysBatchBuf` ($0300-$063F).
fun sysGuiBatchLock^0x095a()

fun sysGuiBatchUnlock^0x095d()

// Multiplexed no-KERNAL IEC / Meatloaf syscall ($0960).
//   opDevChan.lo = (GuiIecOp << 5) | (device & 0x1F)
//   opDevChan.hi = channel (0..15) or priority (for EXEC)
//   len          = byte count (0..255) in/out of guiSysBatchBuf ($0300)
enum GuiIecOp {
    OPEN = 0,   // returns lo = IecStatus (0 = OK)
    CLOSE = 1,  // returns lo = IecStatus
    READ = 2,   // returns lo = bytesRead (0..255), hi = (IecStatus << 4) | eofBit
    WRITE = 3,  // returns lo = IecStatus (writes guiSysBatchBuf[0..len-1] with EOI)
    EXEC = 4,      // returns lo = spawned tid (0xFF on err), hi = (iecErr << 4) | (loadErr & 0x0F)
    PROBE = 5,     // returns lo = 1 if any IEC device present, else 0
    BOOT_PATH = 6  // copies boot URL/dir from REU Bank 0:$9980 to $0300 ($0640 if flags&0x80), returns lo = len
}

fun sysGuiIec^0x0960(opDevChan: uword^CPU.AX, len: ubyte^CPU.Y): uword^CPU.AX

inline fun guiIecOpOpen(device: ubyte, channel: ubyte, nameLen: ubyte): ubyte {
    return sysGuiIec(uword(channel, (GuiIecOp.OPEN shl 5) | (device & 0x1f)), nameLen).lo
}

inline fun guiIecOpClose(device: ubyte, channel: ubyte): ubyte {
    return sysGuiIec(uword(channel, (GuiIecOp.CLOSE shl 5) | (device & 0x1f)), 0).lo
}

inline fun guiIecOpRead(device: ubyte, channel: ubyte, maxLen: ubyte): uword {
    return sysGuiIec(uword(channel, (GuiIecOp.READ shl 5) | (device & 0x1f)), maxLen)
}

inline fun guiIecOpWrite(device: ubyte, channel: ubyte, len: ubyte): ubyte {
    return sysGuiIec(uword(channel, (GuiIecOp.WRITE shl 5) | (device & 0x1f)), len).lo
}

inline fun guiIecOpExec(device: ubyte, prio: ubyte, nameLen: ubyte): uword {
    return sysGuiIec(uword(prio, (GuiIecOp.EXEC shl 5) | (device & 0x1f)), nameLen)
}

inline fun guiIecOpProbe(): bool {
    return sysGuiIec(uword(0, GuiIecOp.PROBE shl 5), 0).lo != 0
}

inline fun guiIecOpBootPath(flags: ubyte = 0): ubyte {
    return sysGuiIec(uword(0, GuiIecOp.BOOT_PATH shl 5), flags).lo
}

// --- Ergonomic client & server wrappers ---

internal inline fun copyEventFromSysBuf(var dst: GuiEvent^) {
    dst.type = guiSysEventBuf.type
    dst.winId = guiSysEventBuf.winId
    dst.x = guiSysEventBuf.x
    dst.y = guiSysEventBuf.y
    dst.mods = guiSysEventBuf.mods
    dst.param = guiSysEventBuf.param
}

internal inline fun copyEventToSysBuf(src: GuiEvent^) {
    guiSysEventBuf.type = src.type
    guiSysEventBuf.winId = src.winId
    guiSysEventBuf.x = src.x
    guiSysEventBuf.y = src.y
    guiSysEventBuf.mods = src.mods
    guiSysEventBuf.param = src.param
}

internal inline fun copyEventFromSrvBuf(var dst: GuiEvent^) {
    dst.type = guiSrvEventBuf.type
    dst.winId = guiSrvEventBuf.winId
    dst.x = guiSrvEventBuf.x
    dst.y = guiSrvEventBuf.y
    dst.mods = guiSrvEventBuf.mods
    dst.param = guiSrvEventBuf.param
}

internal inline fun copyEventToSrvBuf(src: GuiEvent^) {
    guiSrvEventBuf.type = src.type
    guiSrvEventBuf.winId = src.winId
    guiSrvEventBuf.x = src.x
    guiSrvEventBuf.y = src.y
    guiSrvEventBuf.mods = src.mods
    guiSrvEventBuf.param = src.param
}

// Helper for gui_server.wproc to deliver a GuiEvent to a client task.
fun guiServerSendToTask(tid: ubyte, ev: GuiEvent^): bool {
    copyEventToSrvBuf(ev)
    return sysGuiServerPostApp(tid)
}

// Block until a GUI event arrives for the current task (or [timeout] ticks
// elapse when timeout > 0). Returns true and populates [ev], or false on timeout.
fun guiWaitEvent(var ev: GuiEvent^, timeout: uword = 0): bool {
    if (!sysGuiWaitEventRaw(timeout)) {
        return false
    }
    copyEventFromSysBuf(ev)
    return true
}

// Non-blocking poll of the current task's GUI event queue.
fun guiPollEvent(var ev: GuiEvent^): bool {
    if (!sysGuiPollEventRaw()) {
        return false
    }
    copyEventFromSysBuf(ev)
    return true
}
