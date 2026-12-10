// heap.kt - C64 RAM dynamic allocator: raw heapAlloc/heapFree, typed
// heapRead/heapWrite over collection handles, and the owning heapNew<T> API
// (see examples/own.kt).
//
// Run in VICE:
//   x64sc -autostart examples/heap.prg

package demo.heap

import c64.vic.*
import wolin.*

struct Entity {
    var id: ubyte
    var x: uword
    var y: ubyte
    var hp: ubyte
}

var entities: uword[4]

fun main() {
    clearScreen()
    printAt(0, 0, "C64 HEAP DEMO", Color.WHITE)

    if (!heapInit()) {
        printAt(2, 0, "HEAP INIT FAILED", Color.LIGHT_RED)
        while (true) {}
    }

    printAt(2, 0, "FREE: ${heapBytesFree()} USED: ${heapBytesUsed()}", Color.LIGHT_GREEN)
    printAt(3, 0, "LARGEST FREE: ${heapLargestFreeBlock()}", Color.CYAN)

    // `own` is not storable in arrays in v1, so collection-backed sites use
    // the untyped allocator plus a typed mutable view over the block.
    for (i: ubyte in 0 until 4) {
        val addr: uword = heapAlloc(sizeOf<Entity>())
        entities[i] = addr
        heapWrite<Entity>(addr) { e ->
            e.id = i + 1
            e.x = i.toUword() * 100 + 10
            e.y = 50
            e.hp = 90 - i * 10
        }
    }
    printAt(5, 0, "AFTER ALLOC USED: ${heapBytesUsed()}", Color.CYAN)

    // Typed read: val view, no writes possible.
    for (i: ubyte in 0 until 4) {
        heapRead<Entity>(entities[i]) { e ->
            printAt(7 + i, 0, "E${e.id}: X=${e.x} Y=${e.y} HP=${e.hp}", Color.YELLOW)
        }
    }

    // Typed write over the same blocks.
    for (i: ubyte in 0 until 4) {
        heapWrite<Entity>(entities[i]) { e ->
            e.hp = e.hp + 5
        }
    }
    heapRead<Entity>(entities[0]) { e ->
        printAt(12, 0, "AFTER HEAL: E${e.id} HP=${e.hp}", Color.LIGHT_GREEN)
    }

    heapFree(entities[0])
    heapFree(entities[1])
    printAt(14, 0, "AFTER FREE 2 USED: ${heapBytesUsed()}", Color.CYAN)

    // OOM returns 0 instead of wrapping.
    val big: uword = heapAlloc(60000)
    val oom: ubyte = if (big == 0) 1 else 0
    printAt(15, 0, "BIG ALLOC FAILED: ${oom}", Color.LIGHT_GREEN)

    heapFree(entities[2])
    heapFree(entities[3])
    printAt(17, 0, "AFTER FREE ALL USED: ${heapBytesUsed()}", Color.LIGHT_GREEN)

    // Untyped alloc/free round trip.
    val raw: uword = heapAlloc(16)
    val rawOk: ubyte = if (raw != 0) 1 else 0
    printAt(18, 0, "RAW ALLOC OK: ${rawOk} FREE: ${heapBytesFree()}", Color.CYAN)
    heapFree(raw)
    printAt(19, 0, "FINAL USED: ${heapBytesUsed()}", Color.LIGHT_GREEN)

    while (true) {}
}
