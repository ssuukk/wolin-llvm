package wolin

import c64.kernal.*
import c64.petscii.Petscii

// Wait for a key press and return its PETSCII byte.
//
// Polls KERNAL GETIN ($FFE4) until a non-zero character arrives from the
// keyboard buffer (fed by the standard KERNAL IRQ via SCNKEY).
fun waitKey(): ubyte {
    var key: ubyte = 0
    while (key == 0) {
        key = getin()
    }
    return key
}

// Read a line of text from the keyboard into [buf].
//
// The field opens at the current KERNAL cursor position, so call it right
// after `println` to get a field on the next line. It draws a reverse-video
// block cursor, inserts typed characters at the cursor, and handles cursor
// left/right, delete/backspace, and Return. The field spans the screen from
// the cursor column to column 39; when the text is wider, a window scrolls
// over the buffer so the cursor stays visible.
//
// [maxLen] is the capacity of [buf] in bytes, including the NUL terminator,
// so at most `maxLen - 1` characters are stored. Returns the number of
// characters stored and always NUL-terminates. On Return the KERNAL cursor
// moves to the start of the next line, scrolling if the field was on the
// bottom row, so later output does not overwrite the field.
fun inputLine(var buf: ubyte[], maxLen: uword): uword {
    if (maxLen == 0) {
        return 0
    }
    buf[0] = 0

    var len: uword = 0
    var cursor: uword = 0
    var view: uword = 0

    // The field starts where the KERNAL cursor is: below the last println.
    val pos: uword = plot(true, 0, 0)
    val row: ubyte = pos.lo
    val startCol: ubyte = pos.hi
    val width: uword = SCREEN_COLS.toUword() - startCol.toUword()
    val base: uword = row.toUword() * SCREEN_COLS.toUword() + startCol.toUword()
    var charColor: ubyte^0x0286
    val color: ubyte = charColor

    // The KERNAL's blinking cursor would fight the block cursor drawn here.
    var cursFlag: ubyte^0xcc
    var cursState: ubyte^0xcf
    val oldCursFlag: ubyte = cursFlag
    cursFlag = 1
    cursState = 0

    var redraw: bool = true
    var done: bool = false
    var cursorVisible: bool = true
    while (true) {
        if (redraw) {
            if (cursor < view) {
                view = cursor
            } else if (cursor - view >= width) {
                view = cursor - width + 1
            }
            var x: uword = 0
            while (x < width) {
                val idx: uword = view + x
                var sc: ubyte = 0x20
                if (idx < len) {
                    sc = screenCode(buf[idx])
                }
                if (cursorVisible && idx == cursor) {
                    sc = sc | 0x80
                }
                screen[base + x] = sc
                colorRam[base + x] = color
                x++
            }
            redraw = false
        }
        if (done) {
            break
        }
        val key: ubyte = getin()
        if (key == 0) {
            continue
        }
        if (key == Petscii.RETURN) {
            done = true
            cursorVisible = false
            redraw = true
            continue
        }
        if (key == Petscii.DELETE) {
            if (cursor > 0) {
                var i: uword = cursor
                while (i < len) {
                    buf[i - 1] = buf[i]
                    i++
                }
                cursor--
                len--
                buf[len] = 0
            }
            redraw = true
            continue
        }
        if (key == Petscii.CURSOR_LEFT) {
            if (cursor > 0) {
                cursor--
            }
            redraw = true
            continue
        }
        if (key == Petscii.CURSOR_RIGHT) {
            if (cursor < len) {
                cursor++
            }
            redraw = true
            continue
        }
        if ((key >= 0x20 && key <= 0x7f) || key >= 0xa0) {
            if (len < maxLen - 1) {
                var i: uword = len
                while (i > cursor) {
                    buf[i] = buf[i - 1]
                    i--
                }
                buf[cursor] = key
                cursor++
                len++
                buf[len] = 0
            }
            redraw = true
        }
    }

    // Park the KERNAL cursor on the next row so later output starts below
    // the field. On the bottom row, CHROUT scrolls the screen once.
    if (row < SCREEN_ROWS - 1) {
        plot(false, row + 1, 0)
    } else {
        plot(false, row, 0)
        chrout(Petscii.RETURN)
    }
    cursFlag = oldCursFlag
    return len
}
