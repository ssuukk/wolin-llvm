package demo.inputline

import c64.kernal.chrout
import c64.petscii.Petscii
import wolin.inputLine
import wolin.println

// A single-line text field with a block cursor, insert mode, cursor
// left/right, backspace, and a scrolling window for long lines.
fun main() {
    var line: ubyte[80]

    while (true) {
    println("TYPE A LINE, THEN PRESS RETURN:")
    val len: uword = inputLine(line, 80)

    println("YOU TYPED:")
    var i: uword = 0
    while (i < len) {
        chrout(line[i])
        i++
    }
    chrout(Petscii.RETURN)
    }
}
