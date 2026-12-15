// rc.kt - reference-counted shared owners (Rc<T>) with automatic retain/release.
//
// Run in VICE:
//   x64sc -autostart examples/rc.prg
//
// Copies of an Rc<T> handle share one heap object. The last release calls
// Entity.drop, then frees the refcount header block. The screen reports the
// shared value, drop count, and the heap-clean check.

package demo.rc

import c64.vic.*
import wolin.*

struct Entity {
    var id: ubyte
    var hp: ubyte
}

struct Party {
    var leader: Rc<Entity>
    var members: Rc<Entity>[ubyte, 2]
}

var drops: ubyte = 0

impl Entity : Drop {
    fun drop() {
        drops++
    }
}

fun make(id: ubyte, hp: ubyte): Rc<Entity> {
    return rcNew<Entity> { e ->
        e.id = id
        e.hp = hp
    }
}

fun hpOf(e: Entity^): ubyte {
    return e.hp
}

fun damage(var e: Entity^, n: ubyte) {
    e.hp -= n
}

// Aliases share one object; passing and returning copies retain/release it.
// The last of boss, a, b, viaParam and returned releases the object once.
fun sharedDemo(): ubyte {
    val boss: Rc<Entity> = make(1, 100)
    val a: Rc<Entity> = boss
    val b: Rc<Entity> = boss
    damage(a, 10)
    damage(b, 5)
    val viaParam: Rc<Entity> = b
    val returned: Rc<Entity> = boss
    return hpOf(returned)
}

// Struct fields and local arrays retain their copies; cleanup releases each
// slot in reverse order.
fun fieldDemo(): ubyte {
    val a: Rc<Entity> = make(2, 60)
    val b: Rc<Entity> = make(3, 20)
    var party: Party
    party.leader = b
    party.members[0] = a
    party.members[1] = a
    a.hp = 50
    return party.leader.hp + party.members[1].hp
}

// Nullable Rc widens and narrows like own T?; rcTryNew returns null on OOM.
fun nullableDemo(): ubyte {
    val maybe: Rc<Entity>? = rcTryNew<Entity> { e ->
        e.id = 4
        e.hp = 42
    }
    if (maybe == null) {
        return 0
    }
    val copy: Rc<Entity> = maybe
    return hpOf(copy)
}

fun main() {
    clearScreen()
    printAt(0, 0, "RC SHARED OWNERSHIP", Color.WHITE)

    if (!heapInit()) {
        printAt(2, 0, "HEAP INIT FAILED", Color.LIGHT_RED)
        while (true) {}
    }

    val sharedHp: ubyte = sharedDemo()
    val fieldHp: ubyte = fieldDemo()
    val tryHp: ubyte = nullableDemo()

    printAt(2, 0, "SHARED HP: ${sharedHp}", Color.YELLOW)
    printAt(3, 0, "FIELD HP: ${fieldHp}", Color.YELLOW)
    printAt(4, 0, "TRY NEW HP: ${tryHp}", Color.YELLOW)
    printAt(6, 0, "DROPS: ${drops}", Color.LIGHT_GREEN)
    printAt(7, 0, "HEAP USED: ${heapBytesUsed()}", Color.LIGHT_GREEN)

    val clean: ubyte = if (heapBytesUsed() == 0) 1 else 0
    printAt(8, 0, "CLEAN: ${clean}", Color.LIGHT_GREEN)

    while (true) {}
}
