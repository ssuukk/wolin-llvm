// reu_heap.kt - 24-bit REU heap with `sizeOf`, `reuAllocInit`, `reuForEach`,
// `reuForEachWrite`, `reuRead`, and `reuWrite`.
//
// Run in VICE with REU enabled:
//   x64sc -reu -reusize 512 -autostart examples/reu_heap.prg

package demo.reuheap

import c64.vic.*
import wolin.*

struct Entity {
    var id: ubyte
    var x: uword
    var y: ubyte
    var hp: ubyte
}

struct ReuOwned {
    var hp: ubyte
}

var handles: udword[12]
var ownedDrops: ubyte = 0

impl ReuOwned : Drop {
    fun drop() { ownedDrops++ }
}

fun tryOwned(): ubyte {
    val e: reuOwn ReuOwned? = reuTryNew<ReuOwned> { v -> v.hp = 42 }
    if (e == null) { return 0 }
    return e.hp
}

fun main() {
    clearScreen()
    printAt(0, 0, "REU HEAP DEMO", Color.WHITE)

    if (!reuHeapInit()) {
        printAt(2, 0, "NO REU DETECTED!", Color.LIGHT_RED)
        while (true) {}
    }

    val banks: uword = reuTotalBanks()
    val kb: udword = banks.toUdword() * 64
    printAt(2, 0, "REU: ${kb} KB (${reuFreeBlocks()} FREE BLKS)", Color.LIGHT_GREEN)

    // Allocate 12 entities (> 8 cache slots) and initialise each in one call.
    for (i: ubyte in 0 until 12) {
        handles[i] = reuAllocInit<Entity> { e ->
            e.id = i + 1
            e.x = i.toUword() * 24 + 16
            e.y = 50 + i * 10
            e.hp = 100 - i * 5
        }
    }

    printAt(4, 0, "AFTER ALLOC: ${reuFreeBlocks()} FREE BLKS", Color.CYAN)

    // Bulk read through reuForEach: pins, reads, and unpins each entity.
    val visited: ubyte = reuForEach<Entity>(handles, 12) { i, e ->
        if (i < 10) {
            printAt(6 + i, 0, "E${e.id}: X=${e.x} Y=${e.y} HP=${e.hp}", Color.YELLOW)
        }
    }
    printAt(16, 0, "FOR EACH VISITED: ${visited}", Color.CYAN)

    // Bulk mutate through reuForEachWrite, then verify one entity.
    reuForEachWrite<Entity>(handles, 12) { _, e ->
        e.hp = e.hp + 5
    }
    reuRead<Entity>(handles[0]) { e ->
        printAt(17, 0, "AFTER HP+5: E${e.id} HP=${e.hp}", Color.LIGHT_GREEN)
    }

    for (i: ubyte in 0 until 12) {
        reuFree(handles[i])
    }
    printAt(18, 0, "AFTER FREE: ${reuFreeBlocks()} FREE BLKS", Color.LIGHT_GREEN)

    val ownedHp: ubyte = tryOwned()
    printAt(20, 0, "REUOWN HP: ${ownedHp} DROPS: ${ownedDrops}", Color.LIGHT_GREEN)

    while (true) {}
}
