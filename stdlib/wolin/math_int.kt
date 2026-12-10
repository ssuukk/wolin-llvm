package wolin

// Integer pseudo-random generator.
//
// xorshift32 (Marsaglia, 2003): 32 bits of state, period 2^32 - 1, and
// only shifts and xors — no multiply, division, or lookup table.  The
// high state bits feed the narrower outputs because the low bits of a
// xorshift are the weakest.
//
// The sequence is deterministic.  `seedRandomInt` selects a run; seed it
// from a hardware counter (CIA, raster) when variety is wanted.  State
// zero is a fixed point, so the seed function replaces it with a default.
// Not cryptographic.
//
// Link order: `math_int.kt` before the program.

var randomIntState: udword = 0x9e3779b9

fun seedRandomInt(seed: udword) {
    randomIntState = seed
    if (randomIntState == 0) {
        randomIntState = 0x9e3779b9
    }
}

// Advance the state and return the full 32-bit value.
fun randomUdword(): udword {
    var x: udword = randomIntState
    x = x xor (x shl 13)
    x = x xor (x shr 17)
    x = x xor (x shl 5)
    randomIntState = x
    return x
}

// Advance the state and return its high 16 bits.
fun randomUword(): uword {
    return (randomUdword() shr 16).toUword()
}

// Advance the state and return its high 8 bits.
fun randomUbyte(): ubyte {
    return (randomUdword() shr 24).toUbyte()
}
