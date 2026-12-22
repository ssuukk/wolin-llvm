package wolin.gui

// Standard client-side GUI controls implementing `Widget`:
//   - Label     : static or dynamic text
//   - Button    : beveled clickable button with optional cell color strip
//   - CheckBox  : 10x10 toggleable checkbox with label
//   - TextBox   : sunken single-line keyboard input field with Backspace & cursor
//   - ListView  : airy 12px-pitch vertical list with optional mini-icons & type column
//   - PathBar   : 16px top path/header strip with bottom divider
//   - ScrollBar : 9px vertical scrollbar with up/down arrow boxes & thumb
//   - StatusBar : 14px bottom status strip with top divider & 3-dot resize grip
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

// --- TextBox ---

struct TextBox {
    var x: uword = 0
    var y: ubyte = 0
    var w: uword = 128
    var h: ubyte = 16
    var maxLen: ubyte = 24
    var len: ubyte = 0
    var pos: ubyte = 0
    var buf: ubyte[28]
}

impl TextBox : Widget {
    fun draw(var b: DrawBatch^) {
        b.box(this.x, this.y, this.w, this.h, GuiBoxStyle.SUNKEN)
        b.textWithCursorAt(this.x + 5, this.y + 4, this.buf, this.len, this.pos, FontStyle.NORMAL)
    }

    fun onEvent(ev: GuiEvent^): bool {
        if (ev.type != GuiEventType.KEY_DOWN) return false
        val ch: ubyte = guiEventKeyCode(ev)
        var p: ubyte = this.pos
        var l: ubyte = this.len
        if (ch == GuiKey.LEFT && p > 0) {
            p--
            while (p > 0 && (this.buf[p] & 0xc0) == 0x80) p--
            this.pos = p
            return true
        }
        if (ch == GuiKey.RIGHT && p < l) {
            p++
            while (p < l && (this.buf[p] & 0xc0) == 0x80) p++
            this.pos = p
            return true
        }
        if (ch == GuiKey.BACKSPACE && p > 0) {
            while (p > 0) {
                val lead: bool = (this.buf[p - 1] & 0xc0) != 0x80
                var i: ubyte = p - 1
                while (i + 1 < l) {
                    this.buf[i] = this.buf[i + 1]
                    i++
                }
                l--
                p--
                if (lead) break
            }
            this.len = l
            this.pos = p
            return true
        }
        val cp: uword = guiEventKeyChar(ev)
        if (cp != 0) {
            var enc: ubyte[3]
            val n: ubyte = guiUtf8Encode(cp, enc)
            if (l + n <= this.maxLen) {
                var k: ubyte = 0
                while (k < n) {
                    var i: ubyte = l
                    while (i > p) {
                        this.buf[i] = this.buf[i - 1]
                        i--
                    }
                    this.buf[p] = enc[k]
                    l++
                    p++
                    k++
                }
                this.len = l
                this.pos = p
                return true
            }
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
        val x1: uword = this.x + 9
        val y1: ubyte = this.y + this.h - 1
        // Left border + top & bottom 9px arrow boxes.
        b.line(this.x, this.y, this.x, y1, GuiDrawMode.SET)
        b.line(this.x, this.y + 9, x1, this.y + 9, GuiDrawMode.SET)
        b.line(this.x, y1 - 9, x1, y1 - 9, GuiDrawMode.SET)
        // Up triangle inside top box.
        b.line(this.x + 4, this.y + 3, this.x + 4, this.y + 3, GuiDrawMode.SET)
        b.line(this.x + 3, this.y + 4, this.x + 5, this.y + 4, GuiDrawMode.SET)
        b.line(this.x + 2, this.y + 5, this.x + 6, this.y + 5, GuiDrawMode.SET)
        // Down triangle inside bottom box.
        b.line(this.x + 2, y1 - 5, this.x + 6, y1 - 5, GuiDrawMode.SET)
        b.line(this.x + 3, y1 - 4, this.x + 5, y1 - 4, GuiDrawMode.SET)
        b.line(this.x + 4, y1 - 3, this.x + 4, y1 - 3, GuiDrawMode.SET)

        // Proportional thumb when content overflows visible rows.
        if (this.total > this.visible && this.h > 26) {
            val trackH: ubyte = this.h - 22
            var thumbH: ubyte = ((this.visible.toUword() * trackH.toUword()) / this.total.toUword()).toUbyte()
            if (thumbH < 8) thumbH = 8
            val maxScroll: ubyte = this.total - this.visible
            val travel: ubyte = trackH - thumbH
            val thumbOff: ubyte = if (maxScroll > 0) {
                ((this.scrollPos.toUword() * travel.toUword()) / maxScroll.toUword()).toUbyte()
            } else {
                0
            }
            b.fillRect(this.x + 2, this.y + 11 + thumbOff, 6, thumbH, GuiDrawMode.SET)
        }
    }

    fun onEvent(ev: GuiEvent^): bool {
        if (ev.type != GuiEventType.MOUSE_DOWN) return false
        if (this.total <= this.visible) return false
        if (guiHitRect(ev, this.x, this.y, 10, 10) && this.scrollPos > 0) {
            this.scrollPos--
            return true
        }
        val maxScroll: ubyte = this.total - this.visible
        if (guiHitRect(ev, this.x, this.y + this.h - 10, 10, 10) && this.scrollPos < maxScroll) {
            this.scrollPos++
            return true
        }
        if (guiHitRect(ev, this.x, this.y + 10, 10, this.h - 20)) {
            val midY: ubyte = this.y + (this.h ushr 1)
            val pageStep: ubyte = if (this.visible > 1) this.visible - 1 else 1
            if (ev.y < midY) {
                val next: ubyte = if (this.scrollPos > pageStep) this.scrollPos - pageStep else 0
                if (next != this.scrollPos) {
                    this.scrollPos = next
                    return true
                }
            } else {
                val next: ubyte = if (this.scrollPos + pageStep < maxScroll) this.scrollPos + pageStep else maxScroll
                if (next != this.scrollPos) {
                    this.scrollPos = next
                    return true
                }
            }
        }
        return false
    }
}

// --- StatusBar ---

struct StatusBar {
    var x: uword = 1
    var y: ubyte = 113
    var w: uword = 214
    var text: string
}

impl StatusBar : Widget {
    fun draw(var b: DrawBatch^) {
        b.line(this.x, this.y, this.x + this.w - 1, this.y, GuiDrawMode.SET)
        b.text(this.x + 7, this.y + 4, this.text, FontStyle.NORMAL)
        // Classic 3-dot diagonal resize grip in bottom-right corner.
        val gx: uword = this.x + this.w - 3
        val gy: ubyte = this.y + 11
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
