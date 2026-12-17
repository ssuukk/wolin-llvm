package wolin.gui

// Client-side declarative drawing, menu, and window DSL for `--os-gui-proc` apps.
//
// Zero heap allocation, zero runtime closure overhead: all DSL builders inline
// directly into the caller and serialize straight into the resident 512-byte
// `guiSysBatchBuf` ($0300-$04FF).

enum GuiColor {
    BLACK = 0,
    WHITE = 1,
    RED = 2,
    CYAN = 3,
    PURPLE = 4,
    GREEN = 5,
    BLUE = 6,
    YELLOW = 7,
    ORANGE = 8,
    BROWN = 9,
    LIGHT_RED = 10,
    DARK_GRAY = 11,
    GRAY = 12,
    LIGHT_GREEN = 13,
    LIGHT_BLUE = 14,
    LIGHT_GRAY = 15
}

inline fun guiColor(fg: ubyte, bg: ubyte): ubyte {
    return (fg shl 4) | (bg & 0x0f)
}

// Compute length (up to 255) of a NUL-terminated string.
internal noinline fun guiStrLen(s: string): ubyte {
    var n: ubyte = 0
    while (n < 255 && s[n] != 0) {
        n++
    }
    return n
}

// --- Ergonomic GuiEvent extension helpers ---

fun GuiEvent.isMouseDown(): bool { return this.type == GuiEventType.MOUSE_DOWN }
fun GuiEvent.isMouseUp(): bool { return this.type == GuiEventType.MOUSE_UP }
fun GuiEvent.isKeyDown(): bool { return this.type == GuiEventType.KEY_DOWN }
fun GuiEvent.keyChar(): ubyte { return this.param.lo }
fun GuiEvent.isMenu(itemId: ubyte): bool {
    return this.type == GuiEventType.MENU_ACTION && this.y == itemId
}
fun GuiEvent.isClose(): bool { return this.type == GuiEventType.CLOSE }

// --- Fluent / Receiver-DSL DrawBatch ---

struct DrawBatch {
    var winId: ubyte = GUI_WIN_NONE
    var pos: uword = 0
}

impl DrawBatch {
    fun begin(wid: ubyte) {
        this.winId = wid
        this.pos = 0
    }

    noinline fun clear(fgBg: ubyte) {
        var p: uword = this.pos
        if (p + 2 > 512) return
        guiSysBatchBuf[p] = GuiDrawOp.CLEAR; p++
        guiSysBatchBuf[p] = fgBg; p++
        this.pos = p
    }

    noinline fun cellColor(col: ubyte, row: ubyte, wCols: ubyte, hRows: ubyte, fgBg: ubyte) {
        var p: uword = this.pos
        if (p + 6 > 512) return
        guiSysBatchBuf[p] = GuiDrawOp.SET_CELL_COLOR; p++
        guiSysBatchBuf[p] = col; p++
        guiSysBatchBuf[p] = row; p++
        guiSysBatchBuf[p] = wCols; p++
        guiSysBatchBuf[p] = hRows; p++
        guiSysBatchBuf[p] = fgBg; p++
        this.pos = p
    }

    noinline fun fillRect(x: uword, y: ubyte, w: uword, h: ubyte, mode: ubyte = GuiDrawMode.SET) {
        var p: uword = this.pos
        if (p + 8 > 512) return
        guiSysBatchBuf[p] = GuiDrawOp.FILL_RECT; p++
        guiSysBatchBuf[p] = x.lo; p++; guiSysBatchBuf[p] = x.hi; p++
        guiSysBatchBuf[p] = y; p++
        guiSysBatchBuf[p] = w.lo; p++; guiSysBatchBuf[p] = w.hi; p++
        guiSysBatchBuf[p] = h; p++
        guiSysBatchBuf[p] = mode; p++
        this.pos = p
    }

    noinline fun box(x: uword, y: ubyte, w: uword, h: ubyte, style: ubyte = GuiBoxStyle.SINGLE) {
        var p: uword = this.pos
        if (p + 8 > 512) return
        guiSysBatchBuf[p] = GuiDrawOp.DRAW_BOX; p++
        guiSysBatchBuf[p] = x.lo; p++; guiSysBatchBuf[p] = x.hi; p++
        guiSysBatchBuf[p] = y; p++
        guiSysBatchBuf[p] = w.lo; p++; guiSysBatchBuf[p] = w.hi; p++
        guiSysBatchBuf[p] = h; p++
        guiSysBatchBuf[p] = style; p++
        this.pos = p
    }

    noinline fun line(x0: uword, y0: ubyte, x1: uword, y1: ubyte, mode: ubyte = GuiDrawMode.SET) {
        var p: uword = this.pos
        if (p + 8 > 512) return
        guiSysBatchBuf[p] = GuiDrawOp.DRAW_LINE; p++
        guiSysBatchBuf[p] = x0.lo; p++; guiSysBatchBuf[p] = x0.hi; p++
        guiSysBatchBuf[p] = y0; p++
        guiSysBatchBuf[p] = x1.lo; p++; guiSysBatchBuf[p] = x1.hi; p++
        guiSysBatchBuf[p] = y1; p++
        guiSysBatchBuf[p] = mode; p++
        this.pos = p
    }

    noinline fun text(x: uword, y: ubyte, s: string, style: ubyte = FontStyle.NORMAL) {
        val len: ubyte = guiStrLen(s)
        var p: uword = this.pos
        if (p + 6 + len.toUword() > 512) return
        guiSysBatchBuf[p] = GuiDrawOp.DRAW_TEXT; p++
        guiSysBatchBuf[p] = x.lo; p++; guiSysBatchBuf[p] = x.hi; p++
        guiSysBatchBuf[p] = y; p++
        guiSysBatchBuf[p] = style; p++
        guiSysBatchBuf[p] = len; p++
        var i: ubyte = 0
        while (i < len) {
            guiSysBatchBuf[p] = s[i]; p++
            i++
        }
        this.pos = p
    }

    noinline fun textWithCursorAt(
        x: uword,
        y: ubyte,
        buf: ubyte[],
        len: ubyte,
        pos: ubyte,
        style: ubyte = FontStyle.NORMAL
    ) {
        val total: ubyte = len + 1
        var p: uword = this.pos
        if (p + 6 + total.toUword() > 512) return
        guiSysBatchBuf[p] = GuiDrawOp.DRAW_TEXT; p++
        guiSysBatchBuf[p] = x.lo; p++; guiSysBatchBuf[p] = x.hi; p++
        guiSysBatchBuf[p] = y; p++
        guiSysBatchBuf[p] = style; p++
        guiSysBatchBuf[p] = total; p++
        var i: ubyte = 0
        while (i < len) {
            if (i == pos) {
                guiSysBatchBuf[p] = a'_'; p++
            }
            guiSysBatchBuf[p] = buf[i]; p++
            i++
        }
        if (pos >= len) {
            guiSysBatchBuf[p] = a'_'; p++
        }
        this.pos = p
    }

    fun flush(): bool {
        if (this.winId == GUI_WIN_NONE || this.pos == 0) return false
        return sysGuiDraw(this.winId, this.pos)
    }
}

// --- Declarative Top Menu Bar DSL ---

struct MenuBuilder {
    var pos: uword = 0
    var itemCount: ubyte = 0
}

impl MenuBuilder {
    noinline fun item(id: ubyte, label: string) {
        val len: ubyte = guiStrLen(label)
        var p: uword = this.pos
        if (p + 2 + len.toUword() > 512) return
        guiSysBatchBuf[p] = id; p++
        guiSysBatchBuf[p] = len; p++
        var i: ubyte = 0
        while (i < len) {
            guiSysBatchBuf[p] = label[i]; p++
            i++
        }
        this.pos = p
        this.itemCount++
    }
}

struct MenuBarBuilder {
    var winId: ubyte = GUI_WIN_NONE
    var pos: uword = 1
    var menuCount: ubyte = 0
}

impl MenuBarBuilder {
    fun begin(wid: ubyte) {
        this.winId = wid
        this.pos = 1
        this.menuCount = 0
    }

    noinline fun beginMenuHeader(title: string): uword {
        val tlen: ubyte = guiStrLen(title)
        var p: uword = this.pos
        guiSysBatchBuf[p] = tlen; p++
        var i: ubyte = 0
        while (i < tlen) {
            guiSysBatchBuf[p] = title[i]; p++
            i++
        }
        val countSlot: uword = p
        guiSysBatchBuf[p] = 0; p++
        this.pos = p
        return countSlot
    }

    inline fun menu(title: string, body: MenuBuilder.() -> unit) {
        val countSlot: uword = this.beginMenuHeader(title)
        var mb = MenuBuilder(pos = this.pos, itemCount = 0)
        mb.body()
        guiSysBatchBuf[countSlot] = mb.itemCount
        this.pos = mb.pos
        this.menuCount++
    }

    fun flush(): bool {
        if (this.winId == GUI_WIN_NONE) return false
        guiSysBatchBuf[0] = this.menuCount
        return sysGuiSetMenu(this.winId, this.pos)
    }
}

// --- Shared staging-buffer locking ---
//
// `guiSysBatchBuf` ($0300-$04FF) is a single resident staging area shared by
// all `.wproc` apps. Batch construction must be serialized across preempting
// apps; otherwise one app can overwrite another's in-progress batch and the
// victim flushes a mixed batch to its own window surface. GuiWindow methods
// acquire the kernel `guiBatchMutex` via sysGuiBatchLock/Unlock directly.

// --- Window lifecycle & event-loop wrapper ---

struct GuiWindow {
    var id: ubyte = GUI_WIN_NONE
    var running: bool = false
}

impl GuiWindow {
    noinline fun open(
        col: ubyte,
        row: ubyte,
        wCols: ubyte,
        hRows: ubyte,
        title: string,
        fgBg: ubyte = 0x16,
        chrome: ubyte = 0x0f,
        flags: ubyte = GuiWinFlag.CHROME
    ): ubyte {
        var tlen: ubyte = guiStrLen(title)
        if (tlen > 24) tlen = 24
        sysGuiBatchLock()
        guiSysBatchBuf[0] = col
        guiSysBatchBuf[1] = row
        guiSysBatchBuf[2] = wCols
        guiSysBatchBuf[3] = hRows
        guiSysBatchBuf[4] = fgBg
        guiSysBatchBuf[5] = chrome
        guiSysBatchBuf[6] = tlen
        var i: ubyte = 0
        while (i < tlen) {
            guiSysBatchBuf[7 + i.toUword()] = title[i]
            i++
        }
        val wid: ubyte = sysGuiCreateWindow(0, flags)
        sysGuiBatchUnlock()
        this.id = wid
        this.running = (wid != GUI_WIN_NONE)
        return wid
    }

    fun close() {
        if (this.id != GUI_WIN_NONE) {
            sysGuiDestroyWindow(this.id)
            this.id = GUI_WIN_NONE
        }
        this.running = false
    }

    inline fun draw(body: DrawBatch.() -> unit) {
        sysGuiBatchLock()
        var b = DrawBatch(winId = this.id, pos = 0)
        b.body()
        b.flush()
        sysGuiBatchUnlock()
    }

    inline fun menuBar(body: MenuBarBuilder.() -> unit) {
        sysGuiBatchLock()
        var mb = MenuBarBuilder(winId = this.id, pos = 1, menuCount = 0)
        mb.body()
        mb.flush()
        sysGuiBatchUnlock()
    }

    inline fun eventLoop(timeout: uword = 0, body: GuiEvent.() -> unit) {
        var ev: GuiEvent
        while (this.running) {
            if (guiWaitEvent(ev, timeout)) {
                ev.body()
            }
        }
    }
}
