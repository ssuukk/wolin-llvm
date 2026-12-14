// slices_and_mem.kt - unsized array views (T[]), slice(arr, offset),
// addrOf(target), local runtime ^expr variables, and wolin.mem helpers.
//
// Build:
//   wolinc stdlib/c64/kernal.kt stdlib/c64/vic.kt stdlib/c64/cia.kt \
//       stdlib/wolin/screen.kt stdlib/wolin/mem.kt \
//       examples/slices_and_mem.kt -o slices_and_mem.prg

package demo.slices

import c64.vic.*
import wolin.*

const val VIC_BASE: uword = 0xd000
enum VicAddr : uword {
    BORDER = VIC_BASE + 0x20,
    BG0
}

var screen: ubyte[uword, 1000]^0x0400
var colorRam: ubyte[uword, 1000]^0xd800
var scratchRow: ubyte[40]

// Accepts any ubyte array: fixed hardware RAM, static RAM, or an offset slice().
fun fillSpan(volatile var buf: ubyte[], count: ubyte, value: ubyte) {
    for (i in 0 until count) {
        buf[i] = value
    }
}

fun main() {
    clearScreen()

    // Use dynamic local ^expr attachment directly on VIC-II border ($D020).
    val vicBase: uword = 0xd000
    var border: ubyte^(vicBase + 0x0020) = Color.BLACK

    // Use stdlib/wolin/mem.kt inline helpers (`peek` / `poke`) with `: uword` enum address.
    poke(VicAddr.BG0, Color.BLUE)
    val bg: ubyte = peek(VicAddr.BG0)

    // Fill one RAM buffer and slice directly into rows 5 and 6 of screen RAM.
    fillSpan(scratchRow, 40, 42) // '*' screen code
    fillSpan(slice(screen, 200), 40, scratchRow[0])
    fillSpan(slice(colorRam, 200), 40, Color.YELLOW)
    fillSpan(slice(screen, 240), 40, 160) // reverse space
    fillSpan(slice(colorRam, 240), 40, Color.CYAN)

    // Inspect addresses in Wolin via addrOf(...).
    val screenPtr: uword = addrOf(screen)
    val rowPtr: uword = addrOf(scratchRow[0])
    printAt(0, 0, "SLICES + ADDROF + DYNAMIC ^EXPR", Color.WHITE)
    printAt(2, 0, "SCREEN=${screenPtr} ROW=${rowPtr} BG=${bg}", Color.LIGHT_BLUE)

    while (true) {}
}
