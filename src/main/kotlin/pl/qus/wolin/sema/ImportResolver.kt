package pl.qus.wolin.sema

import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.FileScope
import pl.qus.wolin.ast.ImportDecl

/**
 * Resolves an imported name to the declaration it names.
 *
 * An import path is `package.symbol` — the last part is the name the symbol
 * becomes visible under, the rest is the package it comes from. A wildcard
 * import (`package.*`) brings every symbol of that package into scope.
 *
 * [viewer] is the file doing the importing; declarations the viewer may not
 * access are skipped.
 */
class ImportResolver {

    /**
     * The symbol [name] refers to through [imports], or null when no import
     * brings it in.
     */
    fun resolve(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
        viewer: FileScope? = null,
    ): Symbol? {
        val fns = resolveFunctions(name, imports, program, viewer)
        if (fns.size == 1) return fns.single()
        if (fns.size > 1) return Symbol.FunOverloadSet(fns)
        return resolveGlobal(name, imports, program, viewer)
            ?: resolveStruct(name, imports, program, viewer)
            ?: resolveEnum(name, imports, program, viewer)
    }

    /**
     * The struct [name] refers to through [imports], or null when no import
     * brings it in.
     */
    fun resolveStruct(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
        viewer: FileScope? = null,
    ): Symbol? {
        for (import in imports) {
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                for (scope in program.files) {
                    if (scope.packageName != packageName) continue
                    val decl = scope.structs.firstOrNull {
                        it.name == name && isVisibleFrom(it.visibility, scope, viewer)
                    }
                    if (decl != null) return Symbol.StructSymbol(decl)
                }
                continue
            }
            val separator = path.lastIndexOf('.')
            if (separator < 0) continue
            val packageName = path.substring(0, separator)
            val importedName = path.substring(separator + 1)
            if (importedName != name) continue
            for (scope in program.files) {
                if (scope.packageName != packageName) continue
                val decl = scope.structs.firstOrNull {
                    it.name == importedName && isVisibleFrom(it.visibility, scope, viewer)
                }
                if (decl != null) return Symbol.StructSymbol(decl)
            }
        }
        return null
    }

    /**
     * The named enum [name] refers to through [imports], or null when no
     * import brings it in. Anonymous enums have no name to import.
     */
    fun resolveEnum(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
        viewer: FileScope? = null,
    ): Symbol? {
        for (import in imports) {
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                for (scope in program.files) {
                    if (scope.packageName != packageName) continue
                    val decl = scope.enums.firstOrNull {
                        it.name == name && isVisibleFrom(it.visibility, scope, viewer)
                    }
                    if (decl != null) return Symbol.EnumSymbol(decl)
                }
                continue
            }
            val separator = path.lastIndexOf('.')
            if (separator < 0) continue
            val packageName = path.substring(0, separator)
            val importedName = path.substring(separator + 1)
            if (importedName != name) continue
            for (scope in program.files) {
                if (scope.packageName != packageName) continue
                val decl = scope.enums.firstOrNull {
                    it.name == importedName && isVisibleFrom(it.visibility, scope, viewer)
                }
                if (decl != null) return Symbol.EnumSymbol(decl)
            }
        }
        return null
    }

    /**
     * The global [name] refers to through [imports], or null when no import
     * brings it in.
     */
    fun resolveGlobal(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
        viewer: FileScope? = null,
    ): Symbol? {
        for (import in imports) {
            if (import.alias != null) {
                throw SemaException("import aliases are not supported in v1")
            }
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                for (scope in program.files) {
                    if (scope.packageName != packageName) continue
                    val global = scope.globals.firstOrNull {
                        it.name == name && isVisibleFrom(it.visibility, scope, viewer)
                    }
                    if (global != null) return dataSymbol(global, scope)
                }
                continue
            }
            val separator = path.lastIndexOf('.')
            if (separator < 0) continue
            val packageName = path.substring(0, separator)
            val importedName = path.substring(separator + 1)
            if (importedName != name) continue
            for (scope in program.files) {
                if (scope.packageName != packageName) continue
                val global = scope.globals.firstOrNull {
                    it.name == name && isVisibleFrom(it.visibility, scope, viewer)
                }
                if (global != null) return dataSymbol(global, scope)
            }
        }
        return null
    }

    /**
     * All non-extension functions [name] refers to through [imports] (across all matching
     * files in the imported package), deduplicated by declaration identity.
     */
    fun resolveFunctions(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
        viewer: FileScope? = null,
    ): List<Symbol.FunSymbol> = resolveFunctionsMatching(name, imports, program, viewer, extension = false)

    /**
     * All extension functions [name] refers to through [imports] (across all matching
     * files in the imported package), deduplicated by declaration identity.
     */
    fun resolveExtensionFunctions(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
        viewer: FileScope? = null,
    ): List<Symbol.FunSymbol> = resolveFunctionsMatching(name, imports, program, viewer, extension = true)

    private fun resolveFunctionsMatching(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
        viewer: FileScope?,
        extension: Boolean,
    ): List<Symbol.FunSymbol> {
        val result = mutableListOf<Symbol.FunSymbol>()
        val seenDecls = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<pl.qus.wolin.ast.FunDecl, Boolean>(),
        )
        for (import in imports) {
            if (import.alias != null) {
                throw SemaException("import aliases are not supported in v1")
            }
            val path = import.path
            val packageName: String
            if (path.endsWith(".*")) {
                packageName = path.removeSuffix(".*")
            } else {
                val separator = path.lastIndexOf('.')
                if (separator < 0) continue
                packageName = path.substring(0, separator)
                val importedName = path.substring(separator + 1)
                if (importedName != name) continue
            }
            for (scope in program.files) {
                if (scope.packageName != packageName) continue
                for (fn in scope.functions) {
                    if ((fn.receiverType != null) == extension &&
                        fn.name == name &&
                        isVisibleFrom(fn.visibility, scope, viewer) &&
                        seenDecls.add(fn)
                    ) {
                        result += Symbol.FunSymbol(fn, scope.mangledPrefix)
                    }
                }
            }
        }
        return result
    }

    private fun dataSymbol(global: pl.qus.wolin.ast.GlobalDecl, scope: FileScope): Symbol.DataSymbol =
        Symbol.DataSymbol(
            global.type, global.location, global.init, global.isVal,
            scope.mangledPrefix, global.enumValue, global.constValue.takeIf { global.isConst },
            global.isConst, global.isVolatile,
        )
}
