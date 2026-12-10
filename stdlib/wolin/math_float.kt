package wolin

// Float pseudo-random generator.
//
// The core is the same xorshift32 step as `math_int.kt`, with its own
// state, so the two libraries can be linked together and seeded
// independently.  See `math_int.kt` for the algorithm and its limits.
//
// `randomFloat` returns a value in [0, 1) with 23 mantissa bits.  The top
// 23 state bits become the significand of a float in [1, 2); subtracting
// 1.0 is exact (Sterbenz), so the result is uniform on that grid.  No
// integer-to-float conversion and no division is needed.  The bits are
// written through a `udword` view of the destination, which matches the
// IEEE-754 single layout this compiler uses.
//
// Not cryptographic.
//
// Link order: `math_float.kt` before the program.

var randomFloatState: udword = 0x9e3779b9

fun seedRandomFloat(seed: udword) {
    randomFloatState = seed
    if (randomFloatState == 0) {
        randomFloatState = 0x9e3779b9
    }
}

fun randomFloat(): float {
    var x: udword = randomFloatState
    x = x xor (x shl 13)
    x = x xor (x shr 17)
    x = x xor (x shl 5)
    randomFloatState = x

    var f: float = .0
    var bits: udword^(addrOf(f))
    bits = 0x3f800000 | (x shr 9)
    return f - 1.0
}
