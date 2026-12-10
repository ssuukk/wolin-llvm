## Packages, imports, multiple files

Each input file is its own LLVM module; the driver module links them and
calls into them. Files declare a package; names from the same package are
visible without an import, names from other packages need an import.

```kotlin
// lib.wtk
package lib
fun helper(): ubyte { return 7 }
var shared: ubyte = 9

// main.wtk
package app
import lib.helper
import lib.shared

fun main() {
    var r: ubyte = helper()
    var s: ubyte = shared
}
```

- `internal` declarations of a package are visible to every file in that
  package; `private` declarations are visible only in their own file. Imports
  bring only declarations the importing file may access.
- Visibility does not create a separate overload: a file that can see both a
  `private` declaration and a same-package `public`/`internal` declaration
  with the same name and signature reports a duplicate.
- `import a.b.*` (wildcard) is supported; `import a.b as c` (alias) is a
  compile error.
- A file's own globals shadow same-package globals of other files; a global
  initialiser may reference another file's function.
- Global initialisation order is command-line order, same-package files
  first.

