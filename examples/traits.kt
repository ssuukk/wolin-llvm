// traits.kt — every trait feature the compiler implements.
//
// Build:
//   wolin-build examples/traits.yml
//
// A trait is a set of method signatures. A struct opts in with
// `impl Type : Trait`; a trait name is also a type (`var s: Shape`), so a
// trait value can be a local, a global, a parameter, an array element, a
// struct field, or the result of a function or method. A call through a
// trait value dispatches at runtime through a static vtable.

package demo.traits

import wolin.println

// A required method, a default body, and a default body that calls the
// required one. The default is copied into every implementor and checked
// there, so `twice` reaches that implementor's own `area`; an impl may also
// override a default.
trait Shape {
    fun area(): uword
    fun name(): string { return "shape" }
    fun twice(): uword { return this.area() * 2 }
}

// A second trait whose method returns the *first* trait. A trait method may
// return a different trait; returning its own trait is rejected.
trait Holder {
    fun held(): Shape
}

struct Rect {
    var w: ubyte
    var h: ubyte
}

// Inherent methods: not part of any trait, dispatched statically.
impl Rect {
    fun set(w: ubyte, h: ubyte) {
        this.w = w
        this.h = h
    }
}

impl Rect : Shape {
    fun area(): uword { return this.w.toUword() * this.h.toUword() }
    fun name(): string { return "rect" }        // overrides the default body
}

struct Square {
    var side: ubyte
}

impl Square : Shape {
    fun area(): uword { return this.side.toUword() * this.side.toUword() }
    // `name` and `twice` come from the trait's default bodies.
}

impl Rect : Holder { fun held(): Shape { return this } }
impl Square : Holder { fun held(): Shape { return this } }

// A struct field may be a trait value: a 4-byte cell in the packed layout.
// It has no initialiser — the field must be assigned before it is read.
struct Slot {
    var tag: ubyte
    var shape: Shape
}

var rect: Rect
var square: Square
var box: Slot

// A trait array: every element is a data pointer plus a vtable pointer, so
// one array holds different structs behind the same trait.
var shapes: Shape[ubyte, 3]
var holders: Holder[ubyte, 2]

// A trait parameter: the cell's address is passed, so the callee reads the
// same struct and vtable. No copy.
fun areaOf(s: Shape): uword { return s.area() }

fun sameArea(a: Shape, b: Shape): bool { return a.area() == b.area() }

// A bounded type parameter: the bound gives `s` the Shape methods, and the
// instantiation with `Rect` keeps the concrete type, so the call is static.
fun <T : Shape> staticArea(s: T): uword { return s.area() }

// A trait return. The return carries the cell's *contents* — the two
// pointers packed into one 32-bit value — because the callee's frame dies
// with the call. The caller unpacks them into a fresh cell.
fun pick(which: bool): Shape { return if (which) rect else square }

// A trait-typed `when`: the branches are two different structs, and the
// expression unifies to the trait type.
fun byIndex(i: ubyte): Shape { return when (i) { 0 -> rect; else -> square } }

fun main() {
    // Static dispatch: the receiver's struct type picks the method.
    rect.set(3, 4)
    square.side = 5

    // Coerce a struct to a trait value.
    var r: Shape = rect
    var q: Shape = square

    // A trait value may be a local, and copying one copies both pointers.
    var alias: Shape = q

    shapes[0] = rect
    shapes[1] = square
    shapes[2] = pick(true)
    holders[0] = rect
    holders[1] = square

    // A trait value stored in a struct field, from a trait method's result.
    box.tag = 7
    box.shape = holders[1].held()

    // One call site, three possible implementations: the vtable picks one.
    for (i in 0 until 3) {
        println("${i} ${shapes[i].name()} area=${shapes[i].area()} twice=${shapes[i].twice()}")
    }

    println("local=${q.name()} alias=${alias.area()}")
    println("param area=${areaOf(r)} same=${sameArea(r, shapes[0])}")
    println("bounded area=${staticArea<Rect>(rect)}")
    println("pick=${pick(false).name()} ${pick(false).area()} when=${byIndex(1).area()}")
    println("field=${box.shape.name()} area=${box.shape.area()} tag=${box.tag}")

    // A trait method returning another trait, called through the vtable.
    var held: Shape = holders[0].held()
    println("held=${held.name()} ${held.area()}")

    // Downcasting compares the trait cell's vtable with the concrete
    // struct's static vtable symbol. `as` yields a non-owning struct view
    // usable for fields and methods.
    if (shapes[0] is Rect) {
        println("rect width=${(shapes[0] as Rect).w}")
    }
    if (shapes[1] !is Rect) {
        println("square side=${(shapes[1] as Square).side}")
    }

    while (true) {}
}
