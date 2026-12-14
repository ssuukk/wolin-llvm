package c64.hires

// Hi-res bitmap mode for VIC bank 3.
//
// The bitmap is at $e000-$ffff, the 8000 bytes under the KERNAL ROM. The
// CPU writes through the ROM into that RAM, but reads see the ROM: plot and
// line therefore need the KERNAL banked out. The caller wraps a drawing
// batch with setKernal(false) / setKernal(true).
//
// The video matrix is at $dc00-$dfff under I/O and is written only at init,
// with all RAM mapped. Colour RAM stays at $d800-$dbff.

const val HIRES_WIDTH: uword = 320
const val HIRES_HEIGHT: ubyte = 200
const val HIRES_BITMAP_BYTES: uword = (HIRES_WIDTH / 8) * HIRES_HEIGHT.toUword()
const val HIRES_CELLS: uword = (HIRES_WIDTH / 8) * (HIRES_HEIGHT / 8).toUword()

// CPU port ($01) banking bits: preserve bits 7-3, set bits 2-0 (LORAM/HIRAM/CHAREN).
internal const val CPU_PORT_KEEP_MASK: ubyte = 0xf8
internal const val CPU_PORT_IO_RAM: ubyte = 0x35     // BASIC & KERNAL out, I/O mapped
internal const val CPU_PORT_ALL_RAM: ubyte = 0x34    // BASIC, KERNAL & I/O out (all RAM)

// Bank 3 VIC layout: screen matrix at $dc00 (+$1c00 in bank -> %0111), bitmap at $e000 (+$2000 -> %1000).
const val HIRES_MEM_POINTERS: ubyte = 0x78

// --- Fixed windows ---

var bitmap: ubyte[uword]^0xe000
var videoMatrix: ubyte[uword]^0xdc00

var cpuPort: ubyte^0x0001
var controlRegister1: ubyte^0xd011
var controlRegister2: ubyte^0xd016
var rasterLine: ubyte^0xd012
var spriteEnable: ubyte^0xd015
var memoryPointers: ubyte^0xd018
var borderColor: ubyte^0xd020
var backgroundColor0: ubyte^0xd021
var cia2PortA: ubyte^0xdd00
var cursorBlink: ubyte^0x00cc
var interruptMask: bool^CPU.I

// --- Saved state ---

internal var savedPort: ubyte
internal var savedControl1: ubyte
internal var savedControl2: ubyte
internal var savedMemoryPointers: ubyte
internal var savedCia2PortA: ubyte
internal var savedBorder: ubyte
internal var savedBackground: ubyte
internal var savedCursorBlink: ubyte
internal var savedSpriteEnable: ubyte

// $01 values: KERNAL out with I/O in, and all RAM.
var bankIn: ubyte
var bankOut: ubyte
var allRam: ubyte
internal var kernalOut: bool = false
internal var irqWasEnabled: bool = false

// DEN must only change in vertical blank; a DEN write during a badline
// trips the VIC's VSP bug and corrupts the display. Line 250 is safely
// past the 200 visible rows on PAL and inside NTSC's vertical blank.
inline fun waitVblank() {
    while (rasterLine < 250) {}
}

// Set up VIC bank 3, the bitmap and the screen-matrix colours, then leave
// the KERNAL mapped in. The caller must call this before setKernal, plot or
// line.
fun hiresInit(border: ubyte = 0, background: ubyte = 0, foreground: ubyte = 1) {
    interruptMask = true

    savedPort = cpuPort
    savedControl1 = controlRegister1
    savedControl2 = controlRegister2
    savedMemoryPointers = memoryPointers
    savedCia2PortA = cia2PortA
    savedBorder = borderColor
    savedBackground = backgroundColor0
    savedCursorBlink = cursorBlink
    savedSpriteEnable = spriteEnable

    bankIn = savedPort
    bankOut = (savedPort & CPU_PORT_KEEP_MASK) | CPU_PORT_IO_RAM
    allRam = (savedPort & CPU_PORT_KEEP_MASK) | CPU_PORT_ALL_RAM

    // Blank the display while the VIC layout changes.
    waitVblank()
    controlRegister1 = 0
    cia2PortA = cia2PortA & 0xfc
    memoryPointers = HIRES_MEM_POINTERS
    borderColor = border
    backgroundColor0 = background

    // Writes reach the RAM under the KERNAL; reads are not needed here.
    for (i in 0 until HIRES_BITMAP_BYTES) {
        bitmap[i] = 0
    }
    // In standard bitmap mode the screen matrix holds the per-cell colours:
    // high nibble foreground, low nibble background. The matrix is under I/O,
    // so it needs all RAM, not just KERNAL out. Its last eight bytes double
    // as sprite pointers; sprites stay off.
    spriteEnable = 0
    cpuPort = allRam
    for (i in 0 until HIRES_CELLS) {
        videoMatrix[i] = (foreground * 16) | background
    }
    cpuPort = bankIn

    controlRegister2 = 0x08
    waitVblank()
    controlRegister1 = 0x3b
    cursorBlink = 1
    interruptMask = false
}

// Restore the registers saved by hiresInit and leave text mode.
fun hiresDone() {
    interruptMask = true
    spriteEnable = savedSpriteEnable
    cursorBlink = savedCursorBlink
    cia2PortA = savedCia2PortA
    memoryPointers = savedMemoryPointers
    controlRegister2 = savedControl2
    waitVblank()
    controlRegister1 = savedControl1
    borderColor = savedBorder
    backgroundColor0 = savedBackground
    cpuPort = savedPort
    kernalOut = false
    interruptMask = false
}

// Bank the KERNAL out (false) or in (true).
//
// false disables interrupts and leaves them disabled; the KERNAL ROM is
// gone, and RAM at $fffa-$ffff has no vectors. true restores the KERNAL and
// re-enables interrupts only if they were enabled before false was called.
// Repeated false calls do not overwrite that saved state.
fun setKernal(visible: bool) {
    if (visible) {
        cpuPort = bankIn
        if (kernalOut && irqWasEnabled) {
            interruptMask = false
        }
        kernalOut = false
    } else {
        if (!kernalOut) {
            irqWasEnabled = !interruptMask
            kernalOut = true
        }
        interruptMask = true
        cpuPort = bankOut
    }
}

// Zero the 8000 bitmap bytes. This is write-only, so it works with the
// KERNAL in or out.
fun clear() {
    for (i in 0 until HIRES_BITMAP_BYTES) {
        bitmap[i] = 0
    }
}

// Set one pixel. Assumes the caller has called setKernal(false).
//
// The VIC does not fetch the bitmap as a linear 40-byte rows. It addresses
// it as 25 rows of 40 character cells, each cell holding eight consecutive
// bytes for its eight pixel rows. rowTable holds the cell-row part,
// (y / 8) * 320 + (y % 8); (x & 0x1f8) adds the cell column, including the
// second half of the 320-pixel row.
internal inline fun plotRaw(x: uword, y: ubyte) {
    // (x & 0x1f8) is the cell-column offset: (x & 0xf8), plus 256 for the
    // second half of the 320-pixel row. Branchless.
    var at: uword = rowTable[y] + (x & 0x1f8)
    bitmap[at] = bitmap[at] | bitMask[(x & 7).toUbyte()]
}

// Set one pixel. The caller must wrap the drawing batch:
//   setKernal(false)
//   plot(x, y)
//   setKernal(true)
inline fun plot(x: uword, y: ubyte) {
    plotRaw(x, y)
}

// Horizontal span, inclusive. Writes one byte per eight pixels instead of
// one call per pixel; a fully covered byte is 0xff.
fun hline(x0: uword, x1: uword, y: ubyte) {
    var a: uword = x0
    var b: uword = x1
    if (a > b) {
        a = x1
        b = x0
    }
    var row: uword = rowTable[y]
    var first: ubyte = (a ushr 3).toUbyte()
    var last: ubyte = (b ushr 3).toUbyte()
    var firstAt: uword = row + (first.toUword() shl 3)
    if (first == last) {
        var mask: ubyte = leftMask[(a & 7).toUbyte()] & rightMask[(b & 7).toUbyte()]
        bitmap[firstAt] = bitmap[firstAt] | mask
        return
    }
    bitmap[firstAt] = bitmap[firstAt] | leftMask[(a & 7).toUbyte()]
    var at: uword = firstAt + 8
    for (cell in (first + 1) until last) {
        bitmap[at] = 0xff
        at = at + 8
    }
    var lastAt: uword = row + (last.toUword() shl 3)
    bitmap[lastAt] = bitmap[lastAt] | rightMask[(b & 7).toUbyte()]
}

// Vertical span, inclusive. Within one character row the eight pixel rows
// are consecutive bytes, so each row is a short write loop.
fun vline(y0: ubyte, y1: ubyte, x: uword) {
    var a: ubyte = y0
    var b: ubyte = y1
    if (a > b) {
        a = y1
        b = y0
    }
    var mask: ubyte = bitMask[(x & 7).toUbyte()]
    var xoff: uword = x & 0x1f8
    var firstCell: ubyte = a ushr 3
    var lastCell: ubyte = b ushr 3
    var startY: ubyte = a & 7
    var endY: ubyte = b & 7
    var cellBase: uword = firstCell.toUword() * 320
    for (cell in firstCell..lastCell) {
        var start: ubyte = 0
        if (cell == firstCell) {
            start = startY
        }
        var end: ubyte = 7
        if (cell == lastCell) {
            end = endY
        }
        var at: uword = cellBase + xoff + start.toUword()
        for (yy in start..end) {
            bitmap[at] = bitmap[at] | mask
            at++
        }
        cellBase = cellBase + 320
    }
}

// Line, inclusive of both endpoints. Axis-aligned lines take the byte-span
// path; everything else is Bresenham. Assumes the caller has called
// setKernal(false); no KERNAL call may happen inside.
fun line(x0: uword, y0: ubyte, x1: uword, y1: ubyte) {
    if (y0 == y1) {
        hline(x0, x1, y0)
        return
    }
    if (x0 == x1) {
        vline(y0, y1, x0)
        return
    }

    var tx: word = x1.toWord()
    var ty: word = y1.toWord()
    var x: word = x0.toWord()
    var y: word = y0.toWord()

    var dx: word = tx - x
    var dy: word = ty - y
    var sx: word = 1
    var sy: word = 1
    if (dx < 0) {
        sx = -1
        dx = -dx
    }
    if (dy < 0) {
        sy = -1
        dy = -dy
    }

    var ndy: word = -dy
    var err: word = dx - dy
    while (true) {
        plotRaw(x.toUword(), y.toUbyte())
        if (x == tx) {
            if (y == ty) {
                break
            }
        }
        var e2: word = err * 2
        if (e2 >= ndy) {
            err = err + ndy
            x = x + sx
        }
        if (e2 <= dx) {
            err = err + dx
            y = y + sy
        }
    }
}
