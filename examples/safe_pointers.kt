// safe_pointers.kt - how Wolin's safe pointers work and when they die.
//
// Three layers, weakest guarantee to strongest:
//
//   1. T^            a 2-byte borrowed view. No owner, no heap header.
//                   Lifetime = the call (parameter) or the enclosing
//                   reuRead/reuWrite block. The compiler rejects storing,
//                   returning, or capturing the view so it cannot escape.
//
//   2. own T         a unique owning handle for a C64-heap struct.
//                   Lifetime = the local's scope. The compiler emits
//                   T.drop() then heapFree() on every exit path
//                   (fallthrough, return, break, continue, non-local return).
//                   A move copies the handle and zeroes the source, so only
//                   one handle can ever drop the object.
//
//   3. reuRead/reuWrite  a pinned view into an object stored in REU.
//                   Lifetime = the block. Entry pins the 256-byte block into
//                   the C64 cache and binds a T^ view; every exit path calls
//                   reuUnpin. Writes stay dirty in the cache and are copied
//                   back on eviction, on reuFlush/reuFlushAll, or on free
//                   (discarded, because the object is dead).
//
// Build:  wolin-build examples/safe_pointers.yml
// Run:    x64sc -reu -reusize 512 -autostart examples/safe_pointers.prg

package demo.safepointers

import c64.vic.*
import wolin.*

struct Hero {
    var id: ubyte
    var hp: ubyte
    var ammo: ubyte
}

var drops: ubyte = 0

impl Hero : Drop {
    fun drop() {
        // Fields are still live here. The compiler frees the block after
        // this returns; drop() must not call heapFree itself.
        drops++
    }
}

fun makeHero(id: ubyte, hp: ubyte): own Hero {
    return heapNew<Hero> { h ->
        h.id = id
        h.hp = hp
        h.ammo = 10
    }
}

// T^ parameters borrow caller storage. Passing an `own Hero` auto-borrows:
// the caller keeps the only owner and the pointer is not moved.
fun damage(var h: Hero^, n: ubyte) {
    h.hp -= n
}

fun hpOf(h: Hero^): ubyte {
    return h.hp
}

// The owner is declared in this function, so it cannot outlive the return.
// The compiler drops it before the value is returned to the caller.
fun temporaryHeroHp(): ubyte {
    val h: own Hero = makeHero(2, 60)
    damage(h, 25)
    return hpOf(h)
}

// A write borrow can return from the enclosing function. The compiler emits
// reuUnpin before the ret, so the cache slot is released on this path too.
fun reuDamageAndMaybeReturn(h: udword): ubyte {
    reuWrite<Hero>(h) { v ->
        v.hp -= 30
        if (v.hp < 60) {
            return v.hp
        }
    }
    return 0
}

fun main() {
    clearScreen()
    printAt(0, 0, "SAFE POINTERS IN WOLIN", Color.WHITE)
    printAt(1, 0, "OWN / T^ / REU BORROW", Color.CYAN)

    if (!heapInit()) {
        printAt(3, 0, "C64 HEAP INIT FAILED", Color.LIGHT_RED)
        while (true) {}
    }

    // --- own T: unique owner, dropped at scope exit -------------------
    printAt(3, 0, "OWN T: ONE OWNER, AUTO DROP", Color.YELLOW)
    var a: own Hero = makeHero(1, 100)
    damage(a, 30)                    // borrow, not move
    printAt(4, 0, "HP VIA T^: ${hpOf(a)}", Color.LIGHT_GREEN)

    // Move: `b` takes the object and `a` becomes 0. Only `b` can drop it.
    val b: own Hero = a
    damage(b, 10)
    printAt(5, 0, "AFTER MOVE: ${hpOf(b)}", Color.LIGHT_GREEN)

    // The temporary owner dies inside temporaryHeroHp().
    val tempHp: ubyte = temporaryHeroHp()
    printAt(6, 0, "TEMP SCOPE HP: ${tempHp}", Color.LIGHT_GREEN)
    printAt(7, 0, "DROPS SO FAR: ${drops}", Color.LIGHT_GREEN)

    // --- T^: borrows cannot escape ------------------------------------
    printAt(9, 0, "T^: CALL-SCOPED BORROW", Color.YELLOW)
    printAt(10, 0, "2-BYTE ADDRESS, NO OWNER", Color.CYAN)
    printAt(11, 0, "CANNOT STORE OR RETURN IT", Color.CYAN)

    // --- REU: pinned view with a block-scoped lifetime ----------------
    if (!reuHeapInit()) {
        printAt(13, 0, "NO REU DETECTED", Color.LIGHT_RED)
        while (true) {}
    }

    printAt(13, 0, "REU: PINNED VIEW, REU-HEAP OBJECT", Color.YELLOW)
    val freeBefore: udword = reuFreeBlocks()
    val rh: udword = reuAllocInit<Hero> { h ->
        h.id = 3
        h.hp = 100
        h.ammo = 7
    }

    // reuRead pins read-only: the view is `val` and element writes are
    // rejected. The block is unpinned when the block exits.
    reuRead<Hero>(rh) { v ->
        printAt(14, 0, "READ HP: ${v.hp}", Color.LIGHT_GREEN)
    }

    // reuWrite pins writable and marks the cache slot dirty.
    reuWrite<Hero>(rh) { v ->
        v.hp -= 30
    }

    // Explicit commit. Without it the bytes stay dirty in the C64 cache and
    // are written on the next eviction (or lost if the program resets).
    reuFlush(rh)
    reuRead<Hero>(rh) { v ->
        printAt(15, 0, "AFTER WRITE: ${v.hp}", Color.LIGHT_GREEN)
    }

    // Early return through a live borrow still unpins.
    val earlyHp: ubyte = reuDamageAndMaybeReturn(rh)
    printAt(16, 0, "EARLY RETURN HP: ${earlyHp}", Color.LIGHT_GREEN)

    val freed: bool = reuFree(rh)
    val blocksBack: ubyte = if (freed && reuFreeBlocks() == freeBefore) 1 else 0
    printAt(17, 0, "REU FREE OK: ${blocksBack}", Color.LIGHT_GREEN)

    // --- summary ------------------------------------------------------
    printAt(19, 0, "LIFECYCLE", Color.YELLOW)
    printAt(20, 0, "OWN: DROP AT SCOPE EXIT", Color.CYAN)
    printAt(21, 0, "T^: DIES AT CALL/BLOCK END", Color.CYAN)
    printAt(22, 0, "REU: UNPIN AT BLOCK END", Color.CYAN)
    printAt(23, 0, "REU WRITES: DIRTY UNTIL FLUSH", Color.CYAN)

    while (true) {}
}
