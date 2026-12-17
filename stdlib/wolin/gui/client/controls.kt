package wolin.gui

// Standard client-side GUI controls implementing `Widget`:
//   - Label    : static or dynamic text
//   - Button   : beveled clickable button with optional cell color strip
//   - CheckBox : 10x10 toggleable checkbox with label
//   - TextBox  : sunken single-line keyboard input field with Backspace & cursor
//   - ListView : sunken selectable vertical list with click & cursor-key nav
//   - Canvas   : framed custom drawing region with hit-testing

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
    var h: ubyte = 14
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

// --- TextBox ---

struct TextBox {
    var x: uword = 0
    var y: ubyte = 0
    var w: uword = 128
    var h: ubyte = 14
    var maxLen: ubyte = 20
    var len: ubyte = 0
    var pos: ubyte = 0
    var buf: ubyte[24]
}

impl TextBox : Widget {
    fun draw(var b: DrawBatch^) {
        b.box(this.x, this.y, this.w, this.h, GuiBoxStyle.SUNKEN)
        b.textWithCursorAt(this.x + 4, this.y + 3, this.buf, this.len, this.pos, FontStyle.NORMAL)
    }

    fun onEvent(ev: GuiEvent^): bool {
        if (ev.type != GuiEventType.KEY_DOWN) return false
        val ch: ubyte = ev.param.lo
        if (ch == GuiKey.LEFT && this.pos > 0) {
            this.pos--
            return true
        }
        if (ch == GuiKey.RIGHT && this.pos < this.len) {
            this.pos++
            return true
        }
        if (ch == GuiKey.BACKSPACE && this.pos > 0) {
            var i: ubyte = this.pos - 1
            while (i + 1 < this.len) {
                this.buf[i] = this.buf[i + 1]
                i++
            }
            this.len--
            this.pos--
            return true
        }
        if (ch >= 0x20 && ch <= 0x7e && this.len < this.maxLen) {
            var i: ubyte = this.len
            while (i > this.pos) {
                this.buf[i] = this.buf[i - 1]
                i--
            }
            this.buf[this.pos] = ch
            this.len++
            this.pos++
            return true
        }
        return false
    }
}

impl TextBox {
    fun clear() {
        this.len = 0
        this.pos = 0
    }
}

// --- ListView ---

struct ListView {
    var x: uword = 0
    var y: ubyte = 0
    var w: uword = 120
    var visibleRows: ubyte = 5
    var count: ubyte = 0
    var selected: ubyte = 0
    var items: string[8]
}

impl ListView : Widget {
    fun draw(var b: DrawBatch^) {
        val totalH: ubyte = (this.visibleRows * 9) + 4
        b.box(this.x, this.y, this.w, totalH, GuiBoxStyle.SUNKEN)
        var i: ubyte = 0
        while (i < this.count && i < this.visibleRows && i < 8) {
            val ry: ubyte = this.y + 2 + (i * 9)
            if (i == this.selected) {
                b.fillRect(this.x + 2, ry, this.w - 4, 8, GuiDrawMode.SET)
                b.text(this.x + 4, ry + 1, this.items[i], FontStyle.INVERT)
            } else {
                b.text(this.x + 4, ry + 1, this.items[i], FontStyle.NORMAL)
            }
            i++
        }
    }

    fun onEvent(ev: GuiEvent^): bool {
        if (this.count == 0) return false
        if (ev.type == GuiEventType.MOUSE_DOWN) {
            val totalH: ubyte = (this.visibleRows * 9) + 4
            if (guiHitRect(ev, this.x + 2, this.y + 2, this.w - 4, totalH - 4)) {
                val idx: ubyte = (ev.y - (this.y + 2)) / 9
                if (idx < this.count && idx != this.selected) {
                    this.selected = idx
                    return true
                }
            }
        } else if (ev.type == GuiEventType.KEY_DOWN) {
            val ch: ubyte = ev.param.lo
            if (ch == GuiKey.UP && this.selected > 0) {
                this.selected--
                return true
            }
            if (ch == GuiKey.DOWN && this.selected + 1 < this.count) {
                this.selected++
                return true
            }
        }
        return false
    }
}

impl ListView {
    fun addItem(label: string) {
        if (this.count < 8) {
            this.items[this.count] = label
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
