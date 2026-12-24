package wolin.gui

// Client-side declarative drawing, menu, and window DSL for `--os-gui-proc` apps.
//
// Zero heap allocation, zero runtime closure overhead: all DSL builders inline
// directly into the caller and serialize straight into the resident 832-byte
// `guiSysBatchBuf` ($0300-$063F). DrawBatch automatically flushes intermediate
// chunks with GUI_DRAW_MORE_FLAG when a frame exceeds 832 bytes so full-screen
// apps can emit arbitrarily large draw lists without clipping or flicker.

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
inline fun GuiEvent.keyChar(): ubyte { return if (this.param.hi == 0) this.param.lo else 0 }
inline fun GuiEvent.keyCodepoint(): uword { return guiEventKeyChar(this) }
fun GuiEvent.isMenu(itemId: ubyte): bool {
    return this.type == GuiEventType.MENU_ACTION && this.y == itemId
}
fun GuiEvent.isClose(): bool { return this.type == GuiEventType.CLOSE }

// Synthetic event delivered by GuiWindow.eventLoop when the wait timeout expires.
fun GuiEvent.isTimeout(): bool { return this.type == GuiEventType.TIMER }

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

    private noinline fun ensureSpace(need: uword): bool {
        if (need > GUI_BATCH_BUF_SIZE) return false
        if (this.pos + need <= GUI_BATCH_BUF_SIZE) return true
        if (this.winId == GUI_WIN_NONE) return false
        if (!sysGuiDraw(this.winId, this.pos | GUI_DRAW_MORE_FLAG)) return false
        this.pos = 0
        return true
    }

    private noinline fun emit8(op: ubyte, a: uword, b: ubyte, c: uword, d: ubyte, e: ubyte) {
        if (!this.ensureSpace(8)) return
        var p: uword = this.pos
        guiSysBatchBuf[p] = op; p++
        guiSysBatchBuf[p] = a.lo; p++; guiSysBatchBuf[p] = a.hi; p++
        guiSysBatchBuf[p] = b; p++
        guiSysBatchBuf[p] = c.lo; p++; guiSysBatchBuf[p] = c.hi; p++
        guiSysBatchBuf[p] = d; p++
        guiSysBatchBuf[p] = e; p++
        this.pos = p
    }

    noinline fun clear(fgBg: ubyte) {
        if (!this.ensureSpace(2)) return
        var p: uword = this.pos
        guiSysBatchBuf[p] = GuiDrawOp.CLEAR; p++
        guiSysBatchBuf[p] = fgBg; p++
        this.pos = p
    }

    noinline fun cellColor(col: ubyte, row: ubyte, wCols: ubyte, hRows: ubyte, fgBg: ubyte) {
        if (!this.ensureSpace(6)) return
        var p: uword = this.pos
        guiSysBatchBuf[p] = GuiDrawOp.SET_CELL_COLOR; p++
        guiSysBatchBuf[p] = col; p++
        guiSysBatchBuf[p] = row; p++
        guiSysBatchBuf[p] = wCols; p++
        guiSysBatchBuf[p] = hRows; p++
        guiSysBatchBuf[p] = fgBg; p++
        this.pos = p
    }

    inline fun fillRect(x: uword, y: ubyte, w: uword, h: ubyte, mode: ubyte = GuiDrawMode.SET) {
        this.emit8(GuiDrawOp.FILL_RECT, x, y, w, h, mode)
    }

    inline fun box(x: uword, y: ubyte, w: uword, h: ubyte, style: ubyte = GuiBoxStyle.SINGLE) {
        this.emit8(GuiDrawOp.DRAW_BOX, x, y, w, h, style)
    }

    inline fun line(x0: uword, y0: ubyte, x1: uword, y1: ubyte, mode: ubyte = GuiDrawMode.SET) {
        this.emit8(GuiDrawOp.DRAW_LINE, x0, y0, x1, y1, mode)
    }

    inline fun scrollBar(
        x: uword,
        y: ubyte,
        h: ubyte,
        total: ubyte,
        visible: ubyte,
        scrollPos: ubyte
    ) {
        this.emit8(GuiDrawOp.DRAW_SCROLLBAR, x, y, uword(total, h), visible, scrollPos)
    }

    noinline fun text(x: uword, y: ubyte, s: string, style: ubyte = FontStyle.NORMAL) {
        val len: ubyte = guiStrLen(s)
        if (!this.ensureSpace(6 + len.toUword())) return
        var p: uword = this.pos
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

    noinline fun textBytes(
        x: uword,
        y: ubyte,
        buf: ubyte[],
        start: ubyte,
        len: ubyte,
        style: ubyte = FontStyle.NORMAL
    ) {
        if (len == 0) return
        if (!this.ensureSpace(6 + len.toUword())) return
        var p: uword = this.pos
        guiSysBatchBuf[p] = GuiDrawOp.DRAW_TEXT; p++
        guiSysBatchBuf[p] = x.lo; p++; guiSysBatchBuf[p] = x.hi; p++
        guiSysBatchBuf[p] = y; p++
        guiSysBatchBuf[p] = style; p++
        guiSysBatchBuf[p] = len; p++
        var i: ubyte = 0
        while (i < len) {
            guiSysBatchBuf[p] = buf[start + i]; p++
            i++
        }
        this.pos = p
    }

    noinline fun textWithCursorSlice(
        x: uword,
        y: ubyte,
        buf: ubyte[],
        start: ubyte,
        len: ubyte,
        cursorPos: ubyte,
        style: ubyte = FontStyle.NORMAL
    ) {
        val total: ubyte = len + 1
        if (!this.ensureSpace(6 + total.toUword())) return
        var p: uword = this.pos
        guiSysBatchBuf[p] = GuiDrawOp.DRAW_TEXT; p++
        guiSysBatchBuf[p] = x.lo; p++; guiSysBatchBuf[p] = x.hi; p++
        guiSysBatchBuf[p] = y; p++
        guiSysBatchBuf[p] = style; p++
        guiSysBatchBuf[p] = total; p++
        var i: ubyte = 0
        while (i < len) {
            val idx: ubyte = start + i
            if (idx == cursorPos) {
                guiSysBatchBuf[p] = a'_'; p++
            }
            guiSysBatchBuf[p] = buf[idx]; p++
            i++
        }
        if (cursorPos >= start + len) {
            guiSysBatchBuf[p] = a'_'; p++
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
        if (!this.ensureSpace(6 + total.toUword())) return
        var p: uword = this.pos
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

    // Blit a grid of raw 8x8 bitmap cells from [bufAddr]+[startOff] using the
    // server's BLIT_CELLS opcode. `col`/`row` are client cells; bytes are in
    // row-major cell order (wCols*8 bytes per cell row).
    noinline fun blitCellsAt(
        col: ubyte,
        row: ubyte,
        wCols: ubyte,
        hRows: ubyte,
        bufAddr: uword,
        startOff: uword
    ) {
        val bytes: uword = (wCols.toUword() * hRows.toUword()) shl 3
        if (!this.ensureSpace(5 + bytes)) return
        var p: uword = this.pos
        guiSysBatchBuf[p] = GuiDrawOp.BLIT_CELLS; p++
        guiSysBatchBuf[p] = col; p++
        guiSysBatchBuf[p] = row; p++
        guiSysBatchBuf[p] = wCols; p++
        guiSysBatchBuf[p] = hRows; p++
        var src: ubyte[uword]^bufAddr
        var i: uword = 0
        while (i < bytes) {
            guiSysBatchBuf[p] = src[startOff + i]
            p++
            i++
        }
        this.pos = p
    }

    fun flush(): bool {
        if (this.winId == GUI_WIN_NONE || this.pos == 0) return false
        val len: uword = this.pos
        this.pos = 0
        return sysGuiDraw(this.winId, len)
    }
}

// Shared click hit-test for the 10px Classic Mac vertical scrollbar drawn by
// `DrawBatch.scrollBar`. Returns the updated `scrollPos` (unchanged if outside
// the scrollbar or already at the limit).
noinline fun guiScrollBarClick(
    clickX: uword,
    clickY: ubyte,
    x: uword,
    y: ubyte,
    h: ubyte,
    total: ubyte,
    visible: ubyte,
    scrollPos: ubyte
): ubyte {
    if (total <= visible) return scrollPos
    if (clickX < x || clickX >= x + 10 || clickY < y || clickY >= y + h) return scrollPos
    val maxScroll: ubyte = total - visible
    if (clickY < y + 10) {
        return if (scrollPos > 0) scrollPos - 1 else 0
    }
    if (clickY >= y + h - 10) {
        return if (scrollPos < maxScroll) scrollPos + 1 else maxScroll
    }
    val pageStep: ubyte = if (visible > 1) visible - 1 else 1
    if (clickY < y + (h ushr 1)) {
        return if (scrollPos > pageStep) scrollPos - pageStep else 0
    }
    return if (scrollPos + pageStep < maxScroll) scrollPos + pageStep else maxScroll
}

// --- Declarative Top Menu Bar DSL ---

// Flat menu entry: id 0 starts a menu (label = title); other ids add items.
struct MenuEntry {
    var id: ubyte
    var label: string
}

struct MenuBuilder {
    var pos: uword = 0
    var itemCount: ubyte = 0
}

impl MenuBuilder {
    noinline fun item(id: ubyte, label: string) {
        val len: ubyte = guiStrLen(label)
        var p: uword = this.pos
        if (p + 2 + len.toUword() > 256) return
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
// `guiSysBatchBuf` ($0300-$063F) is a single resident staging area shared by
// all `.wproc` apps. Batch construction must be serialized across preempting
// apps; otherwise one app can overwrite another's in-progress batch and the
// victim flushes a mixed batch to its own window surface. GuiWindow methods
// acquire the kernel `guiBatchMutex` via sysGuiBatchLock/Unlock directly.

// Explicit lock sections below span several syscalls (or return early on
// error) and therefore unlock explicitly on every path.

// --- Window lifecycle & event-loop wrapper ---

struct GuiWindow {
    var id: ubyte = GUI_WIN_NONE
    var running: bool = false
    var fgBg: ubyte = 0x01
}

impl GuiWindow {
    noinline fun open(
        col: ubyte,
        row: ubyte,
        wCols: ubyte,
        hRows: ubyte,
        title: string,
        fgBg: ubyte = 0x01,
        chrome: ubyte = 0xff,
        flags: ubyte = GuiWinFlag.CHROME
    ): ubyte {
        var tlen: ubyte = guiStrLen(title)
        if (tlen > 24) tlen = 24
        val effChrome: ubyte = if (chrome == 0xff) fgBg else chrome
        sysGuiBatchLock()
        guiSysBatchBuf[0] = col
        guiSysBatchBuf[1] = row
        guiSysBatchBuf[2] = wCols
        guiSysBatchBuf[3] = hRows
        guiSysBatchBuf[4] = fgBg
        guiSysBatchBuf[5] = effChrome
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
        this.fgBg = fgBg
        return wid
    }

    // Open a window using explicit lead (foreground) and background colors,
    // with optional independent title-bar chrome colors (defaults to lead/bg).
    inline fun openColors(
        col: ubyte,
        row: ubyte,
        wCols: ubyte,
        hRows: ubyte,
        title: string,
        lead: ubyte = GuiColor.BLACK,
        bg: ubyte = GuiColor.WHITE,
        chromeLead: ubyte = lead,
        chromeBg: ubyte = bg,
        flags: ubyte = GuiWinFlag.CHROME
    ): ubyte {
        return this.open(
            col = col,
            row = row,
            wCols = wCols,
            hRows = hRows,
            title = title,
            fgBg = guiColor(lead, bg),
            chrome = guiColor(chromeLead, chromeBg),
            flags = flags
        )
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

    // Compact table-driven equivalent of `menuBar { ... }` for fixed menus.
    noinline fun menuBarTable(entries: MenuEntry[], entryCount: ubyte): bool {
        // Explicit lock spans the whole wire buffer build plus sysGuiSetMenu;
        // batch.kt stays independent of fmt.kt's withBatch helper.
        sysGuiBatchLock()
        var p: uword = 1
        var menuCount: ubyte = 0
        var itemCount: ubyte = 0
        var countSlot: uword = 0
        var i: ubyte = 0
        while (i < entryCount) {
            val id: ubyte = entries[i].id
            val label: string = entries[i].label
            val len: ubyte = guiStrLen(label)
            if (id == 0) {
                if (menuCount != 0) guiSysBatchBuf[countSlot] = itemCount
                itemCount = 0
            } else {
                guiSysBatchBuf[p] = id; p++
            }
            guiSysBatchBuf[p] = len; p++
            var j: ubyte = 0
            while (j < len) {
                guiSysBatchBuf[p] = label[j]; p++
                j++
            }
            if (id == 0) {
                countSlot = p
                guiSysBatchBuf[p] = 0; p++
                menuCount++
            } else {
                itemCount++
            }
            i++
        }
        if (menuCount != 0) guiSysBatchBuf[countSlot] = itemCount
        guiSysBatchBuf[0] = menuCount
        val ok: bool = sysGuiSetMenu(this.id, p)
        sysGuiBatchUnlock()
        return ok
    }

    inline fun eventLoop(timeout: uword = 0, body: GuiEvent.() -> unit) {
        var ev: GuiEvent
        while (this.running) {
            if (guiWaitEvent(ev, timeout)) {
                ev.body()
            } else if (timeout != 0) {
                ev.type = GuiEventType.TIMER
                ev.body()
            }
        }
    }
}
