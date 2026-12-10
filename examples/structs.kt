// structs.kt — packed structs, field defaults, nested structs, arrays of
// structs, and dynamic traits.
//
// Build:
//   wolin-build examples/structs.yml

package demo.structs

import c64.vic.borderColor
import c64.vic.backgroundColor0
import wolin.println

// A Point carries default field values. Every Point declaration starts
// from these values: globals in the init function, locals at the declaration.
struct Point {
    var x: ubyte = 1
    var y: ubyte = 2
}

// A Sprite nests a Point and has an inline array field. Its field defaults
// are applied recursively, so a fresh Sprite has pos.x = 1 and colors[0] = 1.
struct Sprite {
    var pos: Point
    var colors: ubyte[3] = [1, 5, 7]
}

// An array of structs: element i starts at i * sizeof(Point). The nested
// list is positional; omitted fields keep the Point defaults.
var points: Point[ubyte, 3] = [[10, 20], [30, 40], [42]]

// A trait is a set of method signatures. `borderValue` is required;
// `backgroundValue` has a default body, copied into each implementor.
trait PaletteColor {
    fun borderValue(): ubyte
    fun backgroundValue(): ubyte { return this.background }
}

// Color keeps a separate border and background. It uses the trait's
// default `backgroundValue`.
struct Color {
    var border: ubyte
    var background: ubyte
}


// A method implemented on Color
impl Color {
    fun set(border: ubyte, background: ubyte) {
        this.border = border
        this.background = background
    }
}

// A method implemented on PaletteColor trait for Color
impl Color : PaletteColor {
    fun borderValue(): ubyte { return this.border }
}

// Mono has one shade and overrides both trait methods. A `PaletteColor[4]`
// holds both kinds of value: each element is a data pointer plus a vtable
// pointer, and the method call picks the implementation at runtime.
struct Mono {
    var shade: ubyte
}

impl Mono {
    fun set(shade: ubyte) {
        this.shade = shade
    }
}

// A method implemented op PaletteColor trait for Mono
impl Mono : PaletteColor {
    fun borderValue(): ubyte { return this.shade }
    fun backgroundValue(): ubyte { return 0 }
}

var colors: Color[ubyte, 3]
var mono: Mono
var palette: PaletteColor[ubyte, 4]

fun main() {
    // A local struct gets its field defaults; a local array of structs lives
    // on the stack and may use the same positional initialiser.
    var sprite: Sprite
    var local: Point[ubyte, 3] = [[0, 0], [42]]
    sprite.pos.x = local[1].x
    sprite.colors[0] = 9
    println("sprite ${sprite.pos.x} ${sprite.pos.y} ${sprite.colors[0]} ${sprite.colors[1]} point=${points[2].x}")

    colors[0].set(1, 0)
    colors[1].set(5, 7)
    colors[2].set(7, 13)
    mono.set(11)

    // Coerce each concrete struct to a trait reference. `palette` is
    // heterogeneous: the first three entries are Colors, the last is a Mono.
    palette[0] = colors[0]
    palette[1] = colors[1]
    palette[2] = colors[2]
    palette[3] = mono

    for (i in 0 until 4) {
        // One call site, four possible implementations.
        println("${i} bor=${palette[i].borderValue()} bac=${palette[i].backgroundValue()}")
    }
}
