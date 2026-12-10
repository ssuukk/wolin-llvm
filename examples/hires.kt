package demo.hires

import c64.hires.*

fun main() {
    hiresInit(0, 0, 7)
    setKernal(false)
    clear()

    // Growing gaps give the rectangles perspective: a clean tunnel.
    var inset: uword = 0
    var step: uword = 2
    while (inset < 100) {
        var top: ubyte = inset.toUbyte()
        var bottom: ubyte = (199 - inset).toUbyte()
        var right: uword = 319 - inset
        line(inset, top, right, top)
        line(inset, bottom, right, bottom)
        line(inset, top, inset, bottom)
        line(right, top, right, bottom)
        inset = inset + step
        step = step + step
    }

    // Corner rays meet at the vanishing point.
    line(0, 0, 160, 100)
    line(0, 199, 160, 100)
    line(319, 0, 160, 100)
    line(319, 199, 160, 100)

    // Stay in the drawing bank: a static image needs no KERNAL restore.
    while (true) {}
}
