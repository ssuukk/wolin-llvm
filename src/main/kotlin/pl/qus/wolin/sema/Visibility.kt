package pl.qus.wolin.sema

import pl.qus.wolin.ast.FileScope
import pl.qus.wolin.ast.Visibility

/**
 * Whether a declaration with [visibility] declared in [owner] may be named
 * from [viewer].
 *
 * `public` is visible everywhere, `internal` inside one package, and
 * `private` inside one file. A missing owner or viewer means a single-file
 * AST built directly by the tests; there is no boundary to enforce.
 */
fun isVisibleFrom(visibility: Visibility, owner: FileScope?, viewer: FileScope?): Boolean = when {
    visibility == Visibility.PUBLIC -> true
    owner == null || viewer == null -> true
    visibility == Visibility.INTERNAL -> owner.packageName == viewer.packageName
    else -> owner === viewer
}
