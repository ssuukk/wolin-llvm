// own.kt - owning pointers (own T), borrows (T^), and automatic Drop.
//
// Run in VICE:
//   x64sc -autostart examples/own.prg
//
// Every `own Entity` local is released at scope exit: the compiler calls
// Entity.drop, then frees the heap block. The screen reports the drop count
// and proves the heap is empty at the end.

package demo.owning

import c64.vic.*
import wolin.*

struct Entity {
    var id: ubyte
    var hp: ubyte
}

struct Holder {
    var child: own Entity
}

var drops: ubyte = 0

impl Entity : Drop {
    fun drop() {
        // Runs with the fields still live; the compiler frees the block.
        drops++
    }
}

fun makeEntity(id: ubyte, hp: ubyte): own Entity {
    return heapNew<Entity> { e ->
        e.id = id
        e.hp = hp
    }
}

// Borrow, not move: the caller keeps the only owner.
fun damage(var e: Entity^, n: ubyte) {
    e.hp -= n
}

fun hpOf(e: Entity^): ubyte {
    return e.hp
}

// Early return: the owner drops before the value leaves the function.
fun fight(): ubyte {
    val e: own Entity = makeEntity(1, 90)
    damage(e, 25)
    if (e.hp < 70) {
        return e.hp
    }
    return 0
}

// Loop break: the owner declared in the iteration body drops on the way out.
fun scan(): ubyte {
    var total: ubyte = 0
    for (i: ubyte in 0 until 4) {
        val e: own Entity = makeEntity(i + 1, 10 + i)
        if (i == 2) {
            break
        }
        total += e.hp
    }
    return total
}

// Move: two handles, one object. The moved-from handle is zeroed, so only
// the new handle drops.
fun moved(): ubyte {
    val a: own Entity = makeEntity(4, 50)
    val b: own Entity = a
    damage(b, 20)
    return hpOf(b)
}

// Reassignment: the old object drops before the new handle is stored.
fun replaced(): ubyte {
    var e: own Entity = makeEntity(5, 1)
    e = makeEntity(6, 99)
    return e.hp
}

// Recoverable allocation: heapTryNew returns own Entity? and skips the body
// when the heap cannot allocate. Narrowing makes the owner usable after the check.
fun trySpawn(id: ubyte): ubyte {
    val e: own Entity? = heapTryNew<Entity> { v ->
        v.id = id
        v.hp = 65
    }
    if (e == null) {
        return 0
    }
    damage(e, 5)
    return e.hp
}

// Owning struct field: replacement drops the old child, move-out clears the field.
fun fieldLifecycle(): ubyte {
    var h: Holder
    h.child = makeEntity(7, 80)
    h.child = makeEntity(8, 70)
    val c: own Entity = h.child
    return c.hp
}

// Local owner array: replace one element, move one out, leave the rest owned.
fun arrayLifecycle(): ubyte {
    var kids: own Entity[ubyte, 2] = [makeEntity(9, 40), makeEntity(10, 50)]
    kids[0] = makeEntity(11, 60)
    val c: own Entity = kids[1]
    return kids[0].hp + c.hp
}

fun main() {
    clearScreen()
    printAt(0, 0, "OWN POINTERS AND DROP", Color.WHITE)

    if (!heapInit()) {
        printAt(2, 0, "HEAP INIT FAILED", Color.LIGHT_RED)
        while (true) {}
    }

    val early: ubyte = fight()
    val loopTotal: ubyte = scan()
    val movedHp: ubyte = moved()
    val replacedHp: ubyte = replaced()
    val tryHp: ubyte = trySpawn(12)
    val fieldHp: ubyte = fieldLifecycle()
    val arrayHp: ubyte = arrayLifecycle()

    printAt(2, 0, "EARLY RETURN HP: ${early}", Color.YELLOW)
    printAt(3, 0, "LOOP TOTAL: ${loopTotal}", Color.YELLOW)
    printAt(4, 0, "MOVED HP: ${movedHp}", Color.YELLOW)
    printAt(5, 0, "REASSIGNED HP: ${replacedHp}", Color.YELLOW)
    printAt(7, 0, "TRY NEW HP: ${tryHp}", Color.YELLOW)
    printAt(11, 0, "FIELD HP: ${fieldHp}", Color.YELLOW)
    printAt(12, 0, "ARRAY HP: ${arrayHp}", Color.YELLOW)

    val clean: ubyte = if (heapBytesUsed() == 0) 1 else 0
    printAt(14, 0, "DROPS: ${drops}", Color.LIGHT_GREEN)
    printAt(15, 0, "HEAP USED: ${heapBytesUsed()}", Color.LIGHT_GREEN)
    printAt(16, 0, "CLEAN: ${clean}", Color.LIGHT_GREEN)

    while (true) {}
}
