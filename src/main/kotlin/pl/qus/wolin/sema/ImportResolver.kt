package pl.qus.wolin.sema

import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.ImportDecl

/**
 * Resolves an imported name to the declaration it names.
 *
 * An import path is `package.symbol` — the last part is the name the symbol
 * becomes visible under, the rest is the package it comes from. A wildcard
 * import (`package.*`) brings every symbol of that package into scope.
 */
class ImportResolver {

    /**
     * The symbol [name] refers to through [imports], or null when no import
     * brings it in.
     */
    fun resolve(name: String, imports: List<ImportDecl>, program: Ast.Program): Symbol? {
        val fns = resolveFunctions(name, imports, program)
        if (fns.size == 1) return fns.single()
        if (fns.size > 1) return Symbol.FunOverloadSet(fns)
        return resolveGlobal(name, imports, program)
            ?: resolveStruct(name, imports, program)
            ?: resolveEnum(name, imports, program)
    }

    /**
     * The struct [name] refers to through [imports], or null when no import
     * brings it in.
     */
    fun resolveStruct(name: String, imports: List<ImportDecl>, program: Ast.Program): Symbol? {
        for (import in imports) {
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                val scope = program.files.firstOrNull {
                    it.packageName == packageName && it.structs.any { s -> s.name == name }
                }
                if (scope != null) {
                    return Symbol.StructSymbol(scope.structs.first { it.name == name })
                }
                continue
            }
            val separator = path.lastIndexOf('.')
            if (separator < 0) continue
            val packageName = path.substring(0, separator)
            val importedName = path.substring(separator + 1)
            if (importedName != name) continue
            val scope = program.files.firstOrNull {
                it.packageName == packageName && it.structs.any { s -> s.name == importedName }
            }
            if (scope != null) {
                return Symbol.StructSymbol(scope.structs.first { it.name == importedName })
            }
        }
        return null
    }

    /**
     * The named enum [name] refers to through [imports], or null when no
     * import brings it in. Anonymous enums have no name to import.
     */
    fun resolveEnum(name: String, imports: List<ImportDecl>, program: Ast.Program): Symbol? {
        for (import in imports) {
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                val scope = program.files.firstOrNull {
                    it.packageName == packageName && it.enums.any { e -> e.name == name }
                }
                if (scope != null) {
                    return Symbol.EnumSymbol(scope.enums.first { it.name == name })
                }
                continue
            }
            val separator = path.lastIndexOf('.')
            if (separator < 0) continue
            val packageName = path.substring(0, separator)
            val importedName = path.substring(separator + 1)
            if (importedName != name) continue
            val scope = program.files.firstOrNull {
                it.packageName == packageName && it.enums.any { e -> e.name == importedName }
            }
            if (scope != null) {
                return Symbol.EnumSymbol(scope.enums.first { it.name == importedName })
            }
        }
        return null
    }

    /**
     * The global [name] refers to through [imports], or null when no import
     * brings it in.
     */
    fun resolveGlobal(name: String, imports: List<ImportDecl>, program: Ast.Program): Symbol? {
        for (import in imports) {
            if (import.alias != null) {
                throw SemaException("import aliases are not supported in v1")
            }
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                val scope = program.files.firstOrNull {
                    it.packageName == packageName && it.globals.any { g -> g.name == name }
                }
                if (scope != null) {
                    val global = scope.globals.first { it.name == name }
                    return Symbol.DataSymbol(
                        global.type, global.location, global.init, global.isVal,
                        scope.mangledPrefix, global.enumValue, global.constValue.takeIf { global.isConst },
                        global.isConst, global.isVolatile,
                    )
                }
                continue
            }
            val separator = path.lastIndexOf('.')
            if (separator < 0) continue
            val packageName = path.substring(0, separator)
            val importedName = path.substring(separator + 1)
            if (importedName != name) continue
            val scope = program.files.firstOrNull {
                it.packageName == packageName && it.globals.any { g -> g.name == name }
            }
            if (scope != null) {
                val global = scope.globals.first { it.name == name }
                return Symbol.DataSymbol(
                    global.type, global.location, global.init, global.isVal,
                    scope.mangledPrefix, global.enumValue, global.constValue.takeIf { global.isConst },
                    global.isConst, global.isVolatile,
                )
            }
        }
        return null
    }

    /**
     * All functions [name] refers to through [imports] (across all matching
     * files in the imported package), deduplicated by declaration identity.
     */
    fun resolveFunctions(
        name: String,
        imports: List<ImportDecl>,
        program: Ast.Program,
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
                    if (fn.name == name && seenDecls.add(fn)) {
                        result += Symbol.FunSymbol(fn, scope.mangledPrefix)
                    }
                }
            }
        }
        return result
    }
}
