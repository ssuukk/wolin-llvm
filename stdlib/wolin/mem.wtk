package wolin

/**
 * Dynamic memory access helpers built on top of local memory-attached
 * declarations (`var p: T^addr`).
 */

inline fun peek(addr: uword): ubyte {
    var p: ubyte^addr
    return p
}

inline fun poke(addr: uword, value: ubyte) {
    var p: ubyte^addr = value
}

inline fun peekWord(addr: uword): uword {
    var p: uword^addr
    return p
}

inline fun pokeWord(addr: uword, value: uword) {
    var p: uword^addr = value
}
