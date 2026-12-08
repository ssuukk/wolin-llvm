package pl.qus.wolin.sema

import pl.qus.wolin.ast.EnumDecl
import pl.qus.wolin.ast.Expr
import pl.qus.wolin.ast.FunDecl
import pl.qus.wolin.ast.Location
import pl.qus.wolin.ast.OwnCleanup
import pl.qus.wolin.ast.StructDecl

/**
 * A named declaration. `DataSymbol` is a variable (global, local or parameter),
 * `FunSymbol` a function.
 */
sealed class Symbol {
    data class DataSymbol(
        val type: WolinType,
        val location: Location?,
        val init: Expr?,
        /** `val` declarations cannot be assigned to. */
        val isVal: Boolean = false,
        /**
         * The mangled prefix of the file that declares the variable, when it
         * is not the file being emitted: a global of another file lives
         * under that file's prefix.
         */
        val prefix: String = "",
        /** The value of an anonymous enum entry, inlined instead of loaded. */
        val enumValue: Long? = null,
        /**
         * The compile-time value of a `const` declaration, inlined at every
         * use instead of loaded. Null for an ordinary variable.
         */
        val constValue: ConstValue? = null,
        /** Whether the declaration is a compile-time `const` (scalar or array). */
        val isConst: Boolean = false,
        /** Whether the declaration is `volatile`. */
        val isVolatile: Boolean = false,
        /** Whether this symbol represents a function/lambda parameter. */
        val isParam: Boolean = false,
        /** Whether indexing elements of this array/slice view is read-only (e.g. `reuRead`). */
        val isReadOnlyElements: Boolean = false,
        /** Lexically enclosing function/lambda depth (0 = global, 1 = function/method, >=2 = lambda). */
        val lambdaDepth: Int = 0,
        /** Enclosing borrowed view depth when declared (e.g. `val/var T^` inline lambda). */
        val borrowDepth: Int = 0,
        /** True when captured by an escaping closure and allocated in a heap upvalue box. */
        var isHeapBoxed: Boolean = false,
        /** The cleanup of an `own T` variable, resolved by the checker. */
        var ownCleanup: OwnCleanup? = null,
    ) : Symbol()

    /**
     * A function.
     *
     * [prefix] is the mangled prefix of the file the function is declared
     * in: the symbol is emitted as `@"<prefix>.<name>"`, so a call from
     * another file names the defining file's prefix, not the caller's.
     */
    data class FunSymbol(val decl: FunDecl, val prefix: String = "") : Symbol()

    /**
     * Multiple overloaded functions sharing the same name in a scope.
     * Used only during name lookup; [Ast.Program.resolved] always stores the
     * winning [FunSymbol].
     */
    data class FunOverloadSet(val candidates: List<FunSymbol>) : Symbol()

    /** A struct type declaration. */
    data class StructSymbol(val decl: StructDecl) : Symbol()

    /** A named enum: its name is a type and an entry receiver, not a value. */
    data class EnumSymbol(val decl: EnumDecl) : Symbol()
}

/**
 * A scope stack with shadowing. A block introduces a child scope; a declaration
 * in it shadows an outer declaration of the same name, and the shadow ends with
 * the block.
 */
class Scope(private val parent: Scope? = null) {
    private val names = mutableMapOf<String, Symbol>()

    fun declare(name: String, symbol: Symbol) { names[name] = symbol }

    /**
     * Registers [symbol] under [name], forming or extending a [FunOverloadSet]
     * when another function with the same name is already declared here.
     */
    fun declareFunction(name: String, symbol: Symbol.FunSymbol) {
        when (val existing = names[name]) {
            is Symbol.FunSymbol -> names[name] = Symbol.FunOverloadSet(listOf(existing, symbol))
            is Symbol.FunOverloadSet -> names[name] = Symbol.FunOverloadSet(existing.candidates + symbol)
            else -> names[name] = symbol
        }
    }

    fun lookup(name: String): Symbol? = names[name] ?: parent?.lookup(name)
    fun lookupLocal(name: String): Symbol? = names[name]

    fun child(): Scope = Scope(this)
}
