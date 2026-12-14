package wolin

import c64.kernal.*

const val SCREEN_COLS: ubyte = 40
const val SCREEN_ROWS: ubyte = 25
const val SCREEN_SIZE: uword = SCREEN_COLS.toUword() * SCREEN_ROWS.toUword()

var screen: ubyte[uword]^0x0400
var colorRam: ubyte[uword]^0xd800

// Write [x] to the screen: every byte up to the NUL terminator goes
// through CHROUT. The index is a ubyte, so strings are capped at 255
// bytes (the v1 limit on string indexing in general).
fun print(x: string) {
    var i: ubyte = 0
    while (x[i] != 0) {
        chrout(x[i])
        i++
    }
}

// Write a NUL-terminated `ubyte[]` buffer (up to `maxLen` bytes) to the screen.
fun print(buf: ubyte[], maxLen: uword) {
    var i: uword = 0
    while (i < maxLen && buf[i] != 0) {
        chrout(buf[i])
        i++
    }
}

fun println(x: string = "") {
    print(x)
    chrout(13)
}

// Map a VIC-II palette index (0..15) to its PETSCII colour control code.
private fun colorCode(color: ubyte): ubyte {
    when (color) {
        0 -> return 0x90
        1 -> return 0x05
        2 -> return 0x1c
        3 -> return 0x9f
        4 -> return 0x9c
        5 -> return 0x1e
        6 -> return 0x1f
        7 -> return 0x9e
        8 -> return 0x81
        9 -> return 0x95
        10 -> return 0x96
        11 -> return 0x97
        12 -> return 0x98
        13 -> return 0x99
        14 -> return 0x9a
        else -> return 0x9b
    }
    return 0x9b
}

// Write [s] to the screen at row [row], column [col], in colour [color].
// When [color] is omitted (default `0xff`), keeps the current cursor colour.
//
// Uses the KERNAL PLOT call to position the cursor, then CHROUT via `print`,
// which also converts PETSCII to screen codes. When an explicit colour is
// given, the previous text colour is restored so it does not leak into later
// output.
fun printAt(row: ubyte, col: ubyte, s: string, color: ubyte = 0xff) {
    if (s[0] == 0) {
        return
    }
    plot(false, row, col)
    if (color == 0xff) {
        print(s)
        return
    }
    val code: ubyte = colorCode(color)
    var charColor: ubyte^0x0286
    val saved: ubyte = charColor
    chrout(code)
    print(s)
    if (saved != color) {
        chrout(colorCode(saved))
    }
}

fun clearScreen^0xe544()
