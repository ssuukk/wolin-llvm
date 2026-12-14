package wolin

import c64.kernal.*

const val SCREEN_COLS: ubyte = 40
const val SCREEN_ROWS: ubyte = 25
const val SCREEN_SIZE: uword = SCREEN_COLS.toUword() * SCREEN_ROWS.toUword()

var screen: ubyte[uword]^0x0400
var colorRam: ubyte[uword]^0xd800

// Write a NUL-terminated PETSCII string or `ubyte[]` view (up to [maxLen] bytes)
// to the screen through CHROUT.
noinline fun print(s: ubyte[], maxLen: uword = 0xffff) {
    var i: uword = 0
    while (i < maxLen && s[i] != 0) {
        chrout(s[i])
        i++
    }
}

fun println(s: ubyte[] = "", maxLen: uword = 0xffff) {
    print(s, maxLen)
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
fun printAt(row: ubyte, col: ubyte, s: ubyte[], color: ubyte = 0xff, maxLen: uword = 0xffff) {
    if (maxLen == 0 || s[0] == 0) {
        return
    }
    plot(false, row, col)
    if (color == 0xff) {
        print(s, maxLen)
        return
    }
    val code: ubyte = colorCode(color)
    var charColor: ubyte^0x0286
    val saved: ubyte = charColor
    chrout(code)
    print(s, maxLen)
    if (saved != color) {
        chrout(colorCode(saved))
    }
}

fun clearScreen^0xe544()
