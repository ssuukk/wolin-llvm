package wolin.gui

// Standard client-side GUI controls implementing `Widget`:
//   - Label     : static or dynamic text
//   - Button    : beveled clickable button with optional cell color strip
//   - CheckBox  : 10x10 toggleable checkbox with label
//   - TextBox   : sunken single-line keyboard input field with Backspace & cursor
//   - ListView  : airy 12px-pitch vertical list with optional mini-icons & type column
//   - PathBar   : 16px top path/header strip with bottom divider
//   - ScrollBar : 9px vertical scrollbar with up/down arrow boxes & thumb
//   - StatusBar : 13px bottom strip (12px visible above border) with top rule & 6-dot grip
//   - Canvas    : framed custom drawing region with hit-testing

enum ListIcon {
    NONE = 0,
    VOLUME = 1,
    FOLDER = 2,
    APP = 3
}

// --- Label ---

struct Label {
    var x: uword = 0
    var y: ubyte = 0
    var text: string
    var style: ubyte = FontStyle.NORMAL
}

impl Label : Widget {
    fun draw(var b: DrawBatch^) {
        b.text(this.x, this.y, this.text, this.style)
    }

    fun onEvent(ev: GuiEvent^): bool {
        return false
    }
}

// --- Button ---

struct Button {
    var x: uword = 0
    var y: ubyte = 0
    var w: uword = 64
    var h: ubyte = 15
    var label: string
    var style: ubyte = FontStyle.BOLD
    var labelOffX: ubyte = 10
    var labelOffY: ubyte = 4
    var cellFgBg: ubyte = 0
}

impl Button : Widget {
    fun draw(var b: DrawBatch^) {
        if (this.cellFgBg != 0) {
            val c0: ubyte = (this.x ushr 3).toUbyte()
            val r0: ubyte = this.y ushr 3
            val c1: ubyte = ((this.x + this.w + 7) ushr 3).toUbyte()
            val r1: ubyte = (this.y + this.h + 7) ushr 3
            b.cellColor(c0, r0, c1 - c0, r1 - r0, this.cellFgBg)
        }
        b.box(this.x, this.y, this.w, this.h, GuiBoxStyle.RAISED)
        b.text(this.x + this.labelOffX.toUword(), this.y + this.labelOffY, this.label, this.style)
    }

    fun onEvent(ev: GuiEvent^): bool {
        return this.clicked(ev)
    }
}

impl Button {
    fun clicked(ev: GuiEvent^): bool {
        return ev.type == GuiEventType.MOUSE_DOWN && guiHitRect(ev, this.x, this.y, this.w, this.h)
    }
}

// --- CheckBox ---

struct CheckBox {
    var x: uword = 0
    var y: ubyte = 0
    var label: string
    var checked: bool = false
}

impl CheckBox : Widget {
    fun draw(var b: DrawBatch^) {
        b.box(this.x, this.y, 10, 10, GuiBoxStyle.SUNKEN)
        if (this.checked) {
            b.line(this.x + 2, this.y + 2, this.x + 7, this.y + 7, GuiDrawMode.SET)
            b.line(this.x + 7, this.y + 2, this.x + 2, this.y + 7, GuiDrawMode.SET)
        }
        b.text(this.x + 14, this.y + 2, this.label, FontStyle.NORMAL)
    }

    fun onEvent(ev: GuiEvent^): bool {
        if (ev.type == GuiEventType.MOUSE_DOWN && guiHitRect(ev, this.x, this.y, 80, 12)) {
            this.checked = !this.checked
            return true
        }
        return false
    }
}

// --- Shared single-line selection + I-beam caret renderer ---

noinline fun guiDrawEditableSlice(
    var b: DrawBatch^,
    textX: uword,
    textY: ubyte,
    maxRightX: uword,
    buf: ubyte[],
    start: ubyte,
    visLen: ubyte,
    pos: ubyte,
    mark: ubyte,
    focused: bool
) {
    val end: ubyte = start + visLen
    if (visLen > 0) {
        b.textBytes(textX, textY, buf, start, visLen, FontStyle.NORMAL)
    }
    if (!focused) return
    if (mark != GUI_NO_MARK && mark != pos) {
        var selS: ubyte = if (mark < pos) mark else pos
        var selE: ubyte = if (mark > pos) mark else pos
        if (selS < start) selS = start
        if (selE > end) selE = end
        if (selS < selE) {
            val sx: uword = textX + guiTextRangePx(buf, start, selS)
            var sw: uword = guiTextRangePx(buf, selS, selE)
            if (sx < maxRightX && sw > 0) {
                if (sx + sw > maxRightX) sw = maxRightX - sx
                val hy: ubyte = if (textY > 0) textY - 1 else 0
                b.fillRect(sx, hy, sw, 9, GuiDrawMode.INVERT)
            }
            return
        }
    }
    if (pos >= start && pos <= end) {
        var cx: uword = textX + guiTextRangePx(buf, start, pos)
        if (cx >= maxRightX) cx = maxRightX - 1
        val cy0: ubyte = if (textY > 0) textY - 1 else 0
        b.line(cx, cy0, cx, textY + 7, GuiDrawMode.INVERT)
    }
}

// --- TextBox ---

struct TextBox {
    var x: uword = 0
    var y: ubyte = 0
    var w: uword = 128
    var h: ubyte = 16
    var maxLen: ubyte = 24
    var len: ubyte = 0
    var pos: ubyte = 0
    var mark: ubyte = GUI_NO_MARK
    var dragging: bool = false
    var buf: ubyte[28]
    var focused: bool = true
}

private inline fun textBoxLoadState(tb: TextBox^, var s: GuiLineState^) {
    s.len = tb.len
    s.pos = tb.pos
    s.mark = tb.mark
    s.dragging = tb.dragging
    s.maxLen = if (tb.maxLen > 27) 27 else tb.maxLen
}

private inline fun textBoxSaveState(var tb: TextBox^, s: GuiLineState^) {
    tb.len = s.len
    tb.pos = s.pos
    tb.mark = s.mark
    tb.dragging = s.dragging
}

impl TextBox : Widget {
    noinline fun draw(var b: DrawBatch^) {
        b.box(this.x, this.y, this.w, this.h, GuiBoxStyle.SUNKEN)
        guiDrawEditableSlice(
            b, this.x + 5, this.y + 4, this.x + this.w - 2,
            this.buf, 0, this.len, this.pos, this.mark, this.focused
        )
    }

    noinline fun onEvent(ev: GuiEvent^): bool {
        var s: GuiLineState
        textBoxLoadState(this, s)
        if (ev.type == GuiEventType.MOUSE_DOWN ||
            ev.type == GuiEventType.MOUSE_MOVE ||
            ev.type == GuiEventType.MOUSE_UP
        ) {
            if (ev.type == GuiEventType.MOUSE_DOWN && guiHitRect(ev, this.x, this.y, this.w, this.h)) {
                this.focused = true
            }
            val changed: bool = guiLineHandleMouse(
                s, this.buf, ev,
                this.x + 5, this.x, this.y, this.w, this.h,
                0, this.len
            )
            textBoxSaveState(this, s)
            return changed
        }
        if (ev.type != GuiEventType.KEY_DOWN || !this.focused) return false
        val changed: bool = guiLineHandleKey(s, this.buf, ev)
        textBoxSaveState(this, s)
        return changed
    }
}

impl TextBox {
    noinline fun clear() {
        this.len = 0
        this.pos = 0
        this.mark = GUI_NO_MARK
        this.dragging = false
        this.buf[0] = 0
    }

    noinline fun selectAll(): bool {
        var s: GuiLineState
        textBoxLoadState(this, s)
        val ok: bool = guiLineSelectAll(s)
        textBoxSaveState(this, s)
        return ok
    }

    noinline fun copy(): bool {
        var s: GuiLineState
        textBoxLoadState(this, s)
        return guiLineCopy(s, this.buf)
    }

    noinline fun cut(): bool {
        var s: GuiLineState
        textBoxLoadState(this, s)
        val ok: bool = guiLineCut(s, this.buf)
        textBoxSaveState(this, s)
        return ok
    }

    noinline fun paste(): bool {
        var s: GuiLineState
        textBoxLoadState(this, s)
        val ok: bool = guiLinePaste(s, this.buf)
        textBoxSaveState(this, s)
        return ok
    }
}

// --- PathBar ---

struct PathBar {
    var x: uword = 1
    var y: ubyte = 0
    var w: uword = 214
    var path: string
}

impl PathBar : Widget {
    fun draw(var b: DrawBatch^) {
        b.text(this.x + 12, this.y + 4, this.path, FontStyle.NORMAL)
        b.line(this.x, this.y + 15, this.x + this.w - 1, this.y + 15, GuiDrawMode.SET)
    }

    fun onEvent(ev: GuiEvent^): bool {
        return false
    }
}

impl PathBar {
    fun clicked(ev: GuiEvent^): bool {
        return ev.type == GuiEventType.MOUSE_DOWN && guiHitRect(ev, this.x, this.y, this.w, 15)
    }
}

// --- ScrollBar ---

struct ScrollBar {
    var x: uword = 205
    var y: ubyte = 15
    var h: ubyte = 98
    var total: ubyte = 0
    var visible: ubyte = 7
    var scrollPos: ubyte = 0
}

impl ScrollBar : Widget {
    fun draw(var b: DrawBatch^) {
        b.scrollBar(this.x, this.y, this.h, this.total, this.visible, this.scrollPos)
    }

    fun onEvent(ev: GuiEvent^): bool {
        if (ev.type != GuiEventType.MOUSE_DOWN) return false
        val next: ubyte = guiScrollBarClick(
            ev.x, ev.y, this.x, this.y, this.h, this.total, this.visible, this.scrollPos
        )
        if (next == this.scrollPos) return false
        this.scrollPos = next
        return true
    }
}

// --- StatusBar ---
//
// Bottom status strip: 1px rule at `y`, text at `x+7, y+3`, and a 6-dot
// diagonal resize grip at `y+10`. The app owns the display text via `buf` /
// `len`; `maxChars` caps visible bytes to keep text clear of the grip.

struct StatusBar {
    var x: uword = 1
    var y: ubyte = 113
    var w: uword = 214
    var maxChars: ubyte = 40
    var len: ubyte = 0
    var buf: ubyte[64]
}

private fun statusTextLimit(maxChars: ubyte): ubyte {
    return if (maxChars > 63) 63 else maxChars
}

impl StatusBar {
    fun setText(s: string): ubyte {
        this.len = guiBufSetStr(this.buf, s, statusTextLimit(this.maxChars))
        return this.len
    }

    fun setStatusMsg(s: string): ubyte {
        return this.setText(s)
    }

    fun setTextBytes(src: ubyte[], n: ubyte): ubyte {
        val lim: ubyte = statusTextLimit(this.maxChars)
        var count: ubyte = if (n > lim) lim else n
        var i: ubyte = 0
        while (i < count) {
            this.buf[i] = src[i]
            i++
        }
        this.buf[count] = 0
        this.len = count
        return count
    }

    fun appendText(s: string): ubyte {
        val lim: ubyte = statusTextLimit(this.maxChars)
        val start: ubyte = if (this.len > lim) lim else this.len
        this.len = guiBufAppendStr(this.buf, start, s, lim)
        return this.len
    }

    fun appendDec(value: uword): ubyte {
        val lim: ubyte = statusTextLimit(this.maxChars)
        val start: ubyte = if (this.len > lim) lim else this.len
        this.len = guiBufAppendDec(this.buf, start, value, lim)
        return this.len
    }

    fun appendBytes(src: ubyte[], n: ubyte): ubyte {
        val lim: ubyte = statusTextLimit(this.maxChars)
        val start: ubyte = if (this.len > lim) lim else this.len
        this.len = guiBufAppendBytes(this.buf, start, src, n, lim)
        return this.len
    }

    fun clear() {
        this.len = 0
        this.buf[0] = 0
    }
}

impl StatusBar : Widget {
    fun draw(var b: DrawBatch^) {
        b.line(this.x, this.y, this.x + this.w - 1, this.y, GuiDrawMode.SET)
        var visLen: ubyte = this.len
        if (visLen > this.maxChars) visLen = this.maxChars
        if (visLen > 64) visLen = 64
        if (visLen > 0) {
            b.textBytes(this.x + 7, this.y + 3, this.buf, 0, visLen, FontStyle.NORMAL)
        }
        // Classic 3-dot diagonal resize grip anchored to the strip.
        val gx: uword = this.x + this.w - 3
        val gy: ubyte = this.y + 10
        b.fillRect(gx, gy, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx - 2, gy, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx - 4, gy, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx, gy - 2, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx - 2, gy - 2, 1, 1, GuiDrawMode.SET)
        b.fillRect(gx, gy - 4, 1, 1, GuiDrawMode.SET)
    }

    fun onEvent(ev: GuiEvent^): bool {
        return false
    }
}

// --- ListView ---

private fun drawMiniIcon(var b: DrawBatch^, x: uword, y: ubyte, kind: ubyte, mode: ubyte) {
    if (kind == ListIcon.VOLUME) {
        b.line(x, y, x + 6, y, mode)
        b.line(x, y + 6, x + 6, y + 6, mode)
        b.line(x, y, x, y + 6, mode)
        b.line(x + 6, y, x + 6, y + 6, mode)
        b.line(x + 2, y + 2, x + 4, y + 2, mode)
        b.fillRect(x + 4, y + 4, 1, 1, mode)
    } else if (kind == ListIcon.FOLDER) {
        b.line(x, y, x + 3, y, mode)
        b.line(x, y + 1, x + 6, y + 1, mode)
        b.line(x, y + 6, x + 6, y + 6, mode)
        b.line(x, y, x, y + 6, mode)
        b.line(x + 6, y + 1, x + 6, y + 6, mode)
    } else if (kind == ListIcon.APP) {
        b.line(x + 1, y, x + 5, y, mode)
        b.line(x + 1, y + 6, x + 5, y + 6, mode)
        b.line(x + 1, y, x + 1, y + 6, mode)
        b.line(x + 5, y, x + 5, y + 6, mode)
        b.line(x + 2, y + 2, x + 4, y + 2, mode)
    }
}

struct ListView {
    var x: uword = 0
    var y: ubyte = 0
    var w: uword = 120
    var visibleRows: ubyte = 5
    var rowHeight: ubyte = 12
    var bordered: bool = true
    var subColX: uword = 0
    var count: ubyte = 0
    var selected: ubyte = 0
    var activated: bool = false
    var items: string[8]
    var subItems: string[8]
    var icons: ubyte[8]
}

impl ListView : Widget {
    fun draw(var b: DrawBatch^) {
        val rh: ubyte = this.rowHeight
        val padY: ubyte = if (this.bordered) 2 else 0
        if (this.bordered) {
            val totalH: ubyte = (this.visibleRows * rh) + 4
            b.box(this.x, this.y, this.w, totalH, GuiBoxStyle.SUNKEN)
        }
        var i: ubyte = 0
        while (i < this.count && i < this.visibleRows && i < 8) {
            val ry: ubyte = this.y + padY + (i * rh)
            val sel: bool = (i == this.selected)
            val textSt: ubyte = if (sel) FontStyle.INVERT else FontStyle.NORMAL
            val iconMode: ubyte = if (sel) GuiDrawMode.CLEAR else GuiDrawMode.SET
            if (sel) {
                b.fillRect(this.x + 2, ry, this.w - 4, rh - 1, GuiDrawMode.SET)
            }
            var tx: uword = this.x + 6
            if (this.icons[i] != ListIcon.NONE) {
                drawMiniIcon(b, this.x + 6, ry + 2, this.icons[i], iconMode)
                tx = this.x + 17
            }
            b.text(tx, ry + 2, this.items[i], textSt)
            if (this.subColX > 0) {
                b.text(this.x + this.subColX, ry + 2, this.subItems[i], textSt)
            }
            i++
        }
    }

    fun onEvent(ev: GuiEvent^): bool {
        this.activated = false
        if (this.count == 0) return false
        val rh: ubyte = this.rowHeight
        val padY: ubyte = if (this.bordered) 2 else 0
        if (ev.type == GuiEventType.MOUSE_DOWN) {
            val listH: ubyte = this.visibleRows * rh
            if (guiHitRect(ev, this.x + 2, this.y + padY, this.w - 4, listH)) {
                val idx: ubyte = (ev.y - (this.y + padY)) / rh
                if (idx < this.count) {
                    if (idx == this.selected) {
                        this.activated = true
                    } else {
                        this.selected = idx
                    }
                    return true
                }
            }
        } else if (ev.type == GuiEventType.KEY_DOWN) {
            val ch: ubyte = guiEventKeyCode(ev)
            if (ch == GuiKey.UP && this.selected > 0) {
                this.selected--
                return true
            }
            if (ch == GuiKey.DOWN && this.selected + 1 < this.count) {
                this.selected++
                return true
            }
            if (ch == GuiKey.RETURN) {
                this.activated = true
                return true
            }
        }
        return false
    }
}

impl ListView {
    fun clearItems() {
        this.count = 0
        this.selected = 0
        this.activated = false
    }

    fun addItem(label: string, sub: string = a"", icon: ubyte = ListIcon.NONE) {
        if (this.count < 8) {
            this.items[this.count] = label
            this.subItems[this.count] = sub
            this.icons[this.count] = icon
            this.count++
        }
    }
}

// --- Canvas ---

struct Canvas {
    var x: uword = 0
    var y: ubyte = 0
    var w: uword = 96
    var h: ubyte = 48
    var style: ubyte = GuiBoxStyle.SUNKEN
}

impl Canvas : Widget {
    fun draw(var b: DrawBatch^) {
        b.box(this.x, this.y, this.w, this.h, this.style)
    }

    fun onEvent(ev: GuiEvent^): bool {
        return false
    }
}

impl Canvas {
    fun hitTest(ev: GuiEvent^): bool {
        return guiHitRect(ev, this.x, this.y, this.w, this.h)
    }
}
