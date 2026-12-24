## Arrays

```kotlin
var arr: ubyte[ubyte]^0x3000
arr[3] = 42
var v: ubyte = arr[3]
```

- The index may be any integer type; there are **no bounds checks**.
- `uword`-element arrays are scaled by the GEP; `ubyte` arrays are not.
- **Explicit length:** `T[N]` is an array of `N` elements with a `ubyte`
  index; `T[index, N]` names both the index type and the length. Without a
  length, the size is the index type's domain (`ubyte` → 256, `uword` →
  65536).
- An explicit length must fit the index type's domain and the 64 KiB address
  space; `uword[uword, 40000]` is rejected because two bytes per element do
  not fit.
- Global arrays without a fixed address are zero-initialised in the data
  section. Local arrays without a fixed address are stack storage.

### Array initialisers

A declaration may give an array its values with a list literal, a string
(for `ubyte`-element arrays), or — for global arrays — a compile-time
generator `{ index -> ... }`.

```kotlin
const val rowTable: uword[ubyte, 200] = { y -> (y.toUword() / 8) * 320 + (y.toUword() % 8) }
var pattern: ubyte[ubyte] = [12, 12, 12, 13]          // global, data section
var screen: ubyte[ubyte]^0x0400 = [176, 176]          // global, fixed address
var w: uword[uword] = [0, 1024, 0x3000]               // 16-bit elements
var line: ubyte[ubyte] = "HI\r\n"                     // 4 bytes + NUL
var empty: ubyte[ubyte] = []                          // explicit zero-fill

fun main() {
    var local: ubyte[ubyte]^0x2000 = [a + 1, 7]       // local fixed address
    var stack: ubyte[4] = [1, 2, 3, 4]                // local stack storage
    while (true) {}
}
```

- **Prefix fill.** Element *i* of the list goes to index *i*; the rest of
  the array stays zero. The list does not name the array's length.
- **Struct elements.** An array whose element type is a struct uses a list of
  positional field lists: `var ps: P[ubyte, 2] = [[1, 2], [3, 4]]`. Each
  inner list is not an array value; it initialises fields in declaration
  order. Prefix fill, defaults, and the global constant rule are the same as
  for scalar arrays; a local field without an initialiser stays uninitialised.
  A `const val` struct array is emitted as static aggregate data and may use
  scalar, `string`, and nested-struct fields only; omitted fields use their
  constant defaults. A `const val` string array is a pointer table in
  `.rodata` (omitted slots are null); neither pointer-bearing construct is
  allowed in `.reu_rodata`.
- **Owner elements (`own T[N]`).** A local array may have element type `own T`
  (written `own T[ubyte, 4]` or `own T[4]`). All owner slots are zeroed at
  declaration; a list initialiser moves each listed handle in and leaves the
  rest null: `var kids: own E[ubyte, 3] = [make(), make()]`. Owner arrays are
  storage-only: whole-array assignment, parameters, returns, trait methods,
  slice views, globals, and fixed/volatile storage are rejected. Scope exit
  drops each non-null handle last-to-first through a counted loop. A struct
  array whose element struct contains owner fields is zeroed and dropped per
  element the same way; its local list initialiser may move `own` field values
  in, while omitted owner fields stay null.
- **Shared `Rc` elements (`Rc<T>[N]`).** A local array may have element type
  `Rc<T>` (`Rc<T>[ubyte, 4]` or `Rc<T>[4]`). Slots start null; list initialisers
  copy listed handles in by retaining them, and elements are released
  last-to-first at scope exit via a counted loop. Replacement retains the RHS
  before releasing the old element. Whole-array assignment, parameters,
  returns, slices, globals, and fixed/volatile storage are rejected; nullable
  `Rc<T>?` elements are rejected. Struct arrays containing `Rc` fields share
  the same zeroing and release cleanup.
- **Computed generators (`{ i -> ... }`).** Accepted on global arrays
  (`const val`, `val`, and `var`) with scalar element types. The parameter
  takes the array's index type and runs from `0` to `length - 1` at compile
  time. Generator bodies support arithmetic, bitwise, shift, comparison,
  logical, and conversion operators, local `val`/`var`, `if`/`else`, `when`,
  `while`/`do ... while`, `break`/`continue`, `return`, and earlier
  compile-time constants (including earlier constant arrays). Runtime
  entities and function calls are rejected, and runaway loops hit a step
  limit.
- **Constant rule (globals).** Every element of a global array initialiser
  must fold at compile time; an element that does not (a function address,
  a non-constant expression) is a compile error.
- **Local fixed-address arrays** may use arbitrary runtime expressions;
  the values are stored at function entry.
- **String initialisers** (`ubyte`-element arrays only): the string's bytes
  plus the NUL terminator, prefix fill, remainder zero.
- **Count check.** The list (or string + NUL) may not exceed the explicit
  length or, without one, the index type's domain; longer lists are a compile
  error.
- **Accepted positions:** global array initialiser (constant elements),
  global fixed-address array initialiser (constant elements), and a local
  array initialiser (runtime expressions, in stack or fixed-address
  storage). Anywhere else — `var x = [1, 2]` with no declared type,
  `arr = [1, 2]` in assignment position, a call argument — is a compile
  error.

### Unsized array views (`T[]`) and `slice(arr, offset)`

A function parameter or a local `val`/`var` view can use the unsized array
view syntax `T[]` to accept any array whose element type is `T`, regardless
of the caller's index type (`ubyte` or `uword`), explicit length, or
location (`var` RAM, `const val` ROM, or `^0xADDR` fixed hardware):

```kotlin
fun fill(volatile var buf: ubyte[], len: ubyte, v: ubyte) {
    var i: ubyte = 0
    while (i < len) {
        buf[i] = v
        i++
    }
}

fun first(s: ubyte[]): ubyte {
    return s[0]
}

var screen: ubyte[uword, 1000]^0x0400
var sprites: ubyte[64]

fun main() {
    fill(screen, 40, 32)
    fill(slice(screen, 40), 40, 160) // pointer view starting at screen[40]
    volatile var row2: ubyte[] = slice(screen, 80)
    fill(row2, 40, 42)
    fill(sprites, 64, 0)
    val a: ubyte = first("hello")    // string implicitly converts to read-only ubyte[]
    val b: ubyte = first(sprites)
}
```

- **Representation.** A `T[]` value passes a 16-bit base pointer (`ptr`)
  with no runtime length header and no bounds check. Indexing computes
  `getelementptr` scaled by `sizeOf(T)`.
- **Read-only by default (`T[]`) vs mutable (`var T[]`).** Like borrowed
  views (`T^` / `var T^`), an unsized view parameter `buf: T[]` and a local
  `val v: T[] = ...` are **read-only**: element writes (`buf[i] = ...`,
  `buf[i]++`, `buf[i].field = ...`) are compile errors. Mark a parameter
  `var buf: T[]` (or a local `var v: T[] = ...`) to allow mutations; passing
  a `string`, `const val` array, read-only `T[]`, `val` local slice, or
  `slice(...)` of a read-only source to `var T[]` is rejected at compile time.
- **Implicit `string` → read-only `ubyte[]`.** A `string` is implicitly
  assignable to a read-only `ubyte[]` view (parameter or `val` local view)
  with zero instructions, so one function taking `ubyte[]` accepts both
  `string` literals/variables and `ubyte` arrays/buffers. Mutable `var ubyte[]`
  still rejects `string` to protect `.rodata`.
- **Explicit `volatile` (`volatile T[]` / `volatile var T[]`).** Unsized
  views emit normal (non-volatile) loads and stores by default so loops over
  RAM buffers and strings optimise cleanly. A fixed-address (`^0xADDR`) or
  `volatile` array cannot be passed to a non-volatile `T[]` parameter or
  bound to a non-volatile `var T[]` local; declare the slice `volatile`
  (`volatile var buf: ubyte[]`, `volatile buf: ubyte[]`) to accept hardware
  and volatile arrays alongside ordinary RAM arrays. A `val` local slice
  inherits volatility from its initialiser.
- **`slice(arr, offset)`.** Returns a `T[]` view pointing `offset`
  elements into `arr` (where `arr` is any sized array, another `T[]` view,
  or a `string`, yielding read-only `ubyte[]`; `offset` is an integer
  promoted to `uword`). Does not copy bytes; preserves read-only and
  volatility qualifiers.
- **`strBytes(s)`.** Explicit zero-cost read-only `ubyte[]` view over a
  `string` (equivalent to passing `s` directly to a read-only `ubyte[]`).
- **Overload preference.** When a function has both an exact sized-array
  overload (`fun draw(buf: ubyte[16])`) or `string` overload (`fun f(s: string)`)
  and a slice overload (`fun draw(buf: ubyte[])`), calling it with a
  `ubyte[16]` or `string` selects the exact overload; other arrays fall back
  to `T[]`.
- **Restrictions.** `T[]` is rejected on globals, struct fields, and return
  types (`"Unsized array type T[] can only be a parameter or local view"`),
  except when a `ubyte[]` declaration is initialised with `incbin(...)`
  (see below). Assigning a `ubyte[]` from a `uword[4]` rejects with
  `"Attempt reassign ubyte[] uword[ubyte, 4]"`.

### Binary embedding with `incbin`

`incbin(path[, offset[, length]])` embeds raw bytes from an external file at
compile time as a `ubyte` array initialiser:

```kotlin
const val CHARSET: ubyte[] = incbin("assets/font.bin")       // length & index inferred
var screen: ubyte[uword, 1000]^0x0400 = incbin("map.bin")    // fixed-address copy loop
val frame2: ubyte[] = incbin("sprites.bin", 64, 64)          // 64-byte subrange from offset 64
```

- **Raw binary (no PETSCII conversion).** Bytes are read verbatim from disk.
  The path string itself is also treated as raw ASCII (no PETSCII case swap).
- **Relative path resolution.** Relative paths resolve against the
  directory containing the `.kt` source file that writes `incbin(...)`.
- **Size inference (`ubyte[]` or omitted type).** Declaring `const val D:
  ubyte[] = incbin(...)`, `val d = incbin(...)`, or `var s: ubyte[]^0x2000
  = incbin(...)` infers `ubyte[ubyte, N]` for `N <= 256` or `ubyte[uword,
  N]` for `N` in `257..65536`.
- **Optional `offset` and `length`.** `offset` defaults to `0`; `length`
  defaults to the remainder of the file from `offset`. Both must be
  compile-time integer literals inside the file's bounds (`length >= 1`).
- **Compact fixed-address copy.** Any fixed-address array initialised with
  more than 4 constant elements (including `incbin` into `^0x2000` or
  `^0x0400`) emits a `private unnamed_addr constant` table and a counted
  `volatile` copy loop rather than hundreds of unrolled `store volatile`
  instructions.
- **Restrictions.** Target element type must be `ubyte`. `incbin` is only
  valid as a declaration initialiser; using it in an expression or call
  argument fails with `"incbin can only initialise a declaration"`.
