// constants.kt — `const val`: compile-time constants and constant expressions.
//
// A constant's value lives in no memory and on no stack: every use of the
// name is folded and inlined at compile time, so a constant costs nothing at runtime.
//
// Build:
//   wolin-build examples/constants.yml

package demo.constants

import wolin.println
import wolin.clearScreen
import c64.kernal.chrout

// A constant with a declared type.
const val MAX_COLUMNS: ubyte = 40

// A constant whose type is inferred from the literal: ubyte.
const val MAX_ROWS = 25

// Constant expressions derived from earlier constants (no runtime code).
const val SCREEN_CELLS: uword = MAX_COLUMNS.toUword() * MAX_ROWS.toUword()
const val VIC_BASE: uword = 0xd000
const val BORDER_REG = VIC_BASE + 0x20
const val BORDER_HI = BORDER_REG.hi

// A constant of any scalar type.
const val ATTRIBUTE_MASK: uword = 0xFF00
const val TITLE: bool = true

// A local constant and local constant expression: no stack slot either.
fun showLimit(limit: ubyte) {
    const val STEP: ubyte = 10
    const val DOUBLE_STEP = STEP * 2
    println("  LIMIT=${limit} STEP=${STEP} DOUBLE=${DOUBLE_STEP}")
}

fun main() {
    clearScreen()
    chrout(19) // reverse cursor: home the text cursor to row 0, col 0

    println("COMPILE-TIME CONSTANTS ON THE C64")
    println("")
    println("A CONSTANT IS INLINED AT EVERY USE:")
    println("  MAX_COLUMNS=${MAX_COLUMNS} MAX_ROWS=${MAX_ROWS}")
    println("  SCREEN_CELLS=${SCREEN_CELLS} BORDER_REG=${BORDER_REG} HI=${BORDER_HI}")
    println("  ATTRIBUTE_MASK=${ATTRIBUTE_MASK}")
    if (TITLE) {
        println("  TITLE IS ON")
    } else {
        println("  TITLE IS OFF")
    }
    println("")

    showLimit(MAX_COLUMNS)

    // A constant works as a loop limit and in arithmetic.
    var total: ubyte = 0
    for (row in 0 until MAX_ROWS) {
        total += row
    }
    println("")
    println("THE SUM OF THE ROWS 0..${MAX_ROWS - 1} IS ${total}")

    while (true) {}
}
