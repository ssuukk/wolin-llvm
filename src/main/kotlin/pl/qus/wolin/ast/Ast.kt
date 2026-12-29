package pl.qus.wolin.ast

import pl.qus.wolin.sema.ConstValue
import pl.qus.wolin.sema.Symbol
import pl.qus.wolin.sema.Types
import pl.qus.wolin.sema.WolinType

/**
 * The typed AST.
 *
 * Every node is nested under [Ast] so that it is reachable as `Ast.Program`,
 * `Ast.LocalDecl` and so on; the top-level type aliases below are the same
 * types under their plain names.
 */
/** Where a declaration may be named from. */
enum class Visibility { PUBLIC, INTERNAL, PRIVATE }

sealed interface Ast {
    sealed interface Expr : Ast { val type: WolinType }
    sealed interface Stmt : Ast

    data class Program(
        val globals: List<GlobalDecl>,
        val functions: List<FunDecl>,
        val structs: List<StructDecl> = emptyList(),
        /** Named enum declarations; anonymous entries live in [globals]. */
        val enums: List<EnumDecl> = emptyList(),
        val traits: List<TraitDecl> = emptyList(),
        val impls: List<ImplDecl> = emptyList(),
        val imports: List<ImportDecl>,
        /** Which declaration each variable reference bound to. Filled by the checker. */
        val resolved: MutableMap<VarRef, Symbol> = mutableMapOf(),
        /**
         * The files the program is made of, in command-line order. Empty for
         * a program built from a single file.
         *
         * The whole-program view keeps the files apart: a name from another
         * package resolves only through an import, and each file's
         * declarations are emitted into its own module.
         */
        val files: List<FileScope> = emptyList(),
        /** The package the file declares, for a program built from one file. */
        val packageName: String = "",
        /**
         * The globals of the other files that are visible in this one: the
         * same-package globals, and the imported ones.
         */
        val visibleGlobals: List<ForeignGlobal> = emptyList(),
        /** Method bindings, filled by the checker. */
        val methods: List<MethodBinding> = emptyList(),
        /** Static vtables, filled by the checker: one per (struct, trait) impl. */
        val vtables: List<VTableInfo> = emptyList(),
        /** Monomorphised generic functions instantiated in this program. */
        val monomorphizedFunctions: MutableList<FunDecl> = mutableListOf(),
        /** Runtime closure heap helpers resolved from `stdlib/wolin/heap.kt` when Phase 2B is used. */
        val heapClosureRuntime: HeapClosureRuntime? = null,
    ) : Ast

    data class HeapClosureRuntime(
        val allocEnv: Symbol.FunSymbol,
        val freeEnv: Symbol.FunSymbol,
        val boxAlloc: Symbol.FunSymbol,
        val boxRetain: Symbol.FunSymbol,
        val boxRelease: Symbol.FunSymbol,
    )

    /**
     * One file's declarations inside the whole-program view.
     *
     * [mangledPrefix] is the prefix the file's symbols are emitted under:
     * `<package>.<file>`, the same prefix the driver module uses.
     */
    data class FileScope(
        val fileName: String,
        val packageName: String,
        val globals: List<GlobalDecl>,
        val functions: List<FunDecl>,
        val structs: List<StructDecl> = emptyList(),
        /** Named enum declarations; anonymous entries live in [globals]. */
        val enums: List<EnumDecl> = emptyList(),
        val traits: List<TraitDecl> = emptyList(),
        val impls: List<ImplDecl> = emptyList(),
        val imports: List<ImportDecl>,
        val mangledPrefix: String,
        /**
         * The globals of the other files that are visible in this one: the
         * same-package globals, and the imported ones. Each carries the
         * prefix of the file that declares it, because that is the name the
         * global is emitted under.
         */
        val visibleGlobals: List<ForeignGlobal> = emptyList(),
        /** Monomorphised generic functions belonging to this file's module. */
        val monomorphizedFunctions: MutableList<FunDecl> = mutableListOf(),
    ) : Ast

    /**
     * A simple enum declaration. A null [name] is anonymous: its entries are
     * file-scope constants of [type]. A named enum is a type name plus entries
     * accessed as `Name.ENTRY`; the name is an alias for [type] (`ubyte` by default).
     *
     * The checker evaluates every entry's constant expression and autonumbering.
     */
    data class EnumDecl(
        val name: String?,
        val entries: List<EnumEntry>,
        val line: Int? = null,
        val type: WolinType = Types.ubyte,
        val visibility: Visibility = Visibility.PUBLIC,
    ) : Ast

    /** One simple-enum entry: a name, optional expression, and its compile-time value. */
    data class EnumEntry(
        val name: String,
        var value: Long = 0,
        val line: Int? = null,
        val init: Expr? = null,
    ) : Ast

    /** One member of a struct declaration: either a named field or explicit padding. */
    sealed interface StructMember : Ast {
        data class Field(val decl: GlobalDecl) : StructMember
        data class Pad(val bytes: Int, val line: Int? = null) : StructMember
    }

    /**
     * A struct declaration: a packed layout with named fields. The checker
     * fills [size] and [fieldOffsets].
     */
    data class StructDecl(
        val name: String,
        val fields: List<GlobalDecl>,
        var size: Int = 0,
        val fieldOffsets: MutableMap<String, Int> = mutableMapOf(),
        /** A `volatile struct`: all field accesses (including through `this`) emit LLVM `volatile`. */
        val isVolatile: Boolean = false,
        /** A `value struct`: small (`<= 8 B`) scalar-only struct supporting by-value assignment and return. */
        val isValue: Boolean = false,
        val members: List<StructMember> = fields.map { StructMember.Field(it) },
        val visibility: Visibility = Visibility.PUBLIC,
    ) : Ast {
        /** True when any field (recursively) contains an `own` handle. */
        var hasOwners: Boolean = false
    }

    /** A trait declaration: method signatures, optional default bodies, and optional supertraits. */
    data class TraitDecl(
        val name: String,
        val methods: List<FunDecl>,
        val superTraits: List<String> = emptyList(),
        val line: Int? = null,
        val visibility: Visibility = Visibility.PUBLIC,
    ) : Ast {
        /** Direct supertraits resolved by the checker. */
        var resolvedSuperTraits: List<TraitDecl> = emptyList()
        /** Transitive supertraits in deterministic topological order (ancestors before descendants). */
        var ancestorTraits: List<TraitDecl> = emptyList()
        /** Flattened methods (supertraits + own) in vtable slot order, filled by the checker. */
        var effectiveMethods: List<FunDecl> = methods
        /** Method slots (name + paramTypes key) with unresolved conflicting supertrait defaults. */
        var conflictedDefaultIndices: Set<Int> = emptySet()
    }

    /** `impl Type` (inherent methods) or `impl Type : Trait, ...`. */
    data class ImplDecl(
        val structName: String,
        val traitNames: List<String> = emptyList(),
        var methods: List<FunDecl>,
        val line: Int? = null,
    ) : Ast

    /** A method attached to a struct, with the prefix of the file that implements it. */
    data class MethodBinding(
        val owner: String,
        val name: String,
        val decl: FunDecl,
        val prefix: String,
        val traitNames: List<String> = emptyList(),
    ) : Ast {
        val isInherent: Boolean get() = traitNames.isEmpty()
    }

    /**
     * One static vtable: the function-pointer table for `impl Struct : Trait`.
     *
     * [prefix] is the mangled prefix of the file that declares the struct and
     * therefore emits the table. [slots] are the trait's effective method
     * implementations in slot order, followed in the emitted constant by
     * [superTraitNames] ancestor vtable pointers.
     */
    data class VTableInfo(
        val structName: String,
        val traitName: String,
        val prefix: String,
        val slots: List<FunDecl>,
        val superTraitNames: List<String> = emptyList(),
    ) : Ast {
        val arity: Int get() = slots.size + superTraitNames.size
        /**
         * Method slot indices reachable via dynamic trait dispatch (computed by RTA).
         * Null means pruning did not run (e.g. library without `main`), so all slots emit.
         */
        var liveMethodSlots: Set<Int>? = null
        /**
         * Ancestor trait names reachable via dynamic upcast from [traitName] (computed by RTA).
         * Null means pruning did not run, so all supertrait pointers emit.
         */
        var liveSuperTraits: Set<String>? = null
    }

    /** A global of another file, visible in this one. */
    data class ForeignGlobal(val decl: GlobalDecl, val prefix: String) : Ast

    data class ImportDecl(val path: String, val alias: String?) : Ast

    /**
     * A file-scope variable. `type` is the declared type, or the inferred one
     * when the declaration has no type annotation; `declaredType` tells the two
     * apart.
     */
    data class GlobalDecl(
        val name: String,
        var type: WolinType,
        var init: Expr?,
        var location: Location?,
        /** `val` declarations cannot be assigned to. */
        val isVal: Boolean = false,
        /** The type as written in the source, or null when there was none. */
        val declaredType: WolinType? = null,
        /** The constant the initialiser folds to; filled by the checker, null without an initialiser. */
        var constValue: ConstValue? = null,
        /** The source line of the declaration, for error messages. */
        val line: Int? = null,
        /**
         * The value of an anonymous simple-enum entry: inlined as a compile-time
         * constant and never stored. Null for ordinary globals.
         */
        var enumValue: Long? = null,
        /** For an anonymous enum entry before checking, the enclosing enum declaration. */
        val enumDecl: EnumDecl? = null,
        /** For an anonymous enum entry before checking, the entry node in [enumDecl]. */
        val enumEntry: EnumEntry? = null,
        /**
         * A `const` declaration: a compile-time constant. Its value is
         * inlined at every use and the declaration has no storage.
         */
        val isConst: Boolean = false,
        /** A `volatile` declaration: every read/write emits LLVM `volatile`. */
        val isVolatile: Boolean = false,
        /** Explicit power-of-two byte alignment (`@align(n)`), or null for natural alignment. */
        val align: Int? = null,
        /** Explicit linker section name (`@section("...")`), or null for default section. */
        val section: String? = null,
        /** Place this global into C64 zero-page RAM (`@zeropage`). */
        val isZeroPage: Boolean = false,
        /** Explicit byte offset (`@offset(n)`) within a struct, or null for sequential layout. */
        val offset: Int? = null,
        val visibility: Visibility = Visibility.PUBLIC,
    ) : Ast {
        /** Resolved cleanup for an `own T` field or an array-of-`own` field. */
        var ownCleanup: OwnCleanup? = null
    }

    data class FunDecl(
        val name: String,
        val params: List<Param>,
        val retType: WolinType?,
        val body: List<Stmt>,
        val isInterrupt: Boolean,
        val fixedAddress: Int?,
        val returnAt: List<ReturnAt>,
        /**
         * The register the return value arrives in, for a fixed-address
         * function: the `^CPU.A` of `fun readst^0xffb7(): ubyte^CPU.A`.
         * Null when the function returns nothing, or returns a value that
         * does not come from a register.
         */
        val retLocation: Location? = null,
        /** A trait method with no body. */
        val isAbstract: Boolean = false,
        /**
         * An `external fun`: a declaration of a function whose body lives
         * outside the program — in a Rust archive linked into it, for
         * instance. The module declares the symbol instead of defining it.
         */
        val isExternal: Boolean = false,
        /** The struct a method belongs to, filled by the checker. */
        val owner: String? = null,
        /** The trait an implementation method comes from, if any. */
        val traitName: String? = null,
        /** `inline fun`: marked `alwaysinline` in LLVM IR. */
        val isInline: Boolean = false,
        /** `noinline fun`: marked `noinline` in LLVM IR. */
        val isNoinline: Boolean = false,
        /** `naked interrupt fun`: emitted with LLVM `naked` and no prologue/epilogue. */
        val isNaked: Boolean = false,
        /** Generic type parameter names (`fun <T>`), empty for non-generic functions. */
        val typeParams: List<String> = emptyList(),
        /** Bounds on [typeParams] (`fun <T : Shape>`), keyed by parameter name. */
        val typeBounds: Map<String, WolinType> = emptyMap(),
        val visibility: Visibility = Visibility.PUBLIC,
        /** Receiver type for an extension function (`fun Stream.foo(...)`), or null for ordinary functions. */
        val receiverType: WolinType? = null,
        /** Explicit linker section name (`@section("...")`), or null for default `.text`. */
        val section: String? = null,
        /** `@noUnroll`: attach `!llvm.loop.unroll.disable` to loops inside this function. */
        val noUnroll: Boolean = false,
    ) : Ast {
        /** REU code overlay id (0..7) when this function lives in `.ovlN`; null otherwise. */
        var overlayId: Int? = null
        /** Trait qualifier added to mangled symbol when two trait impls on one struct share a signature. */
        var mangledTraitQualifier: String? = null
        /** Concrete type arguments on a monomorphised copy of a generic [FunDecl]. */
        var monomorphizedTypeArgs: List<WolinType> = emptyList()
        /** For a trait impl method, the trait [FunDecl] whose default parameter values it inherits. */
        var defaultSourceDecl: FunDecl? = null
        /** For an impl method inheriting a trait default body, the trait's original default [FunDecl]. */
        var inheritedDefaultSource: FunDecl? = null
        /** For an impl method inheriting a trait default body, the [TraitDecl] that declared it. */
        var inheritedDefaultTrait: TraitDecl? = null
        /** Non-null when RTA replaced this inherited default with a thunk to a single shared body. */
        var sharedDefaultTarget: SharedDefaultTarget? = null
        /**
         * True on a synthesised shared trait-default function whose IR ABI splits the
         * leading `__self: Trait` parameter into `(ptr %__self_data, <args...>, ptr %__self_vt)`
         * so per-implementor thunks can tail-call it without stack-allocating a 4-byte trait cell.
         */
        var isSharedTraitDefault: Boolean = false
    }

    /** Target of a per-implementor thunk forwarding an inherited trait default to one shared body. */
    data class SharedDefaultTarget(
        val sharedFn: FunDecl,
        val ownerPrefix: String,
        val traitName: String,
    ) : Ast

    data class Param(
        val name: String,
        val type: WolinType,
        val location: Location?,
        val isOut: Boolean = false,
        val isVar: Boolean = false,
        /** A borrowed view parameter `T^`; [isVar] selects `var T^` over read-only `T^`. */
        val isView: Boolean = false,
        /** A `volatile` slice parameter (`volatile buf: T[]` / `volatile var buf: T[]`). */
        val isVolatile: Boolean = false,
        /** Default argument expression (`param: T = expr`), or null if required. */
        val defaultValue: Expr? = null,
    ) : Ast {
        /** The cleanup of an `own T` parameter, resolved by the checker. */
        var ownCleanup: OwnCleanup? = null
        /** Non-null when [defaultValue] must be packed/upcast into a temporary trait cell of this type. */
        var defaultTraitTarget: WolinType? = null
    }

    /**
     * The two direct calls that release an `own T`: the mangled `T.drop` impl
     * and the mangled `heapFree`.
     */
    data class OwnCleanup(
        val dropSymbol: String,
        val freeSymbol: String,
        val elementType: WolinType? = null,
        val isReu: Boolean = false,
        val pinReadSymbol: String? = null,
        val pinWriteSymbol: String? = null,
        val unpinSymbol: String? = null,
        val isRc: Boolean = false,
        val retainSymbol: String? = null,
        val releaseSymbol: String? = null,
    )
    data class ReturnAt(val address: Int) : Ast

    sealed class Location : Ast
    data class FixedAddress(val address: Int) : Location()
    data class CpuRegister(val name: String) : Location()      // "CPU.A", "CPU.X", "CPU.Y", "CPU.C", "CPU.I", "CPU.N", "CPU.Z", "CPU.AX", "CPU.XY"
    data class FixedArray(val address: Int) : Location()
    data class DynamicAddress(val expr: Expr, val isArray: Boolean) : Location()

    data class IntLit(val value: Long, override var type: WolinType) : Expr
    data class RealLit(val value: Double, override var type: WolinType) : Expr
    data class BoolLit(val value: Boolean, override var type: WolinType) : Expr
    data class CharLit(val value: Int, override var type: WolinType) : Expr
    data class StringLit(val bytes: ByteArray, override var type: WolinType) : Expr

    /**
     * An interpolated string: literal byte runs and expressions, in source
     * order. A literal-only string stays a [StringLit].
     */
    data class StringTemplate(
        val parts: List<Part>,
        override var type: WolinType,
        val ascii: Boolean = false,
    ) : Expr {
        sealed interface Part : Ast
        data class Literal(val bytes: ByteArray) : Part
        data class Value(val expr: Expr) : Part
    }

    data class VarRef(val name: String, override var type: WolinType) : Expr
    data class UnaryOp(val op: String, val operand: Expr, override var type: WolinType, val prefix: Boolean = false) : Expr
    data class BinaryOp(val op: String, val left: Expr, val right: Expr, override var type: WolinType) : Expr
    /** `value is Target` / `value !is Target`. */
    data class IsCheck(
        val value: Expr,
        var targetType: WolinType,
        val negated: Boolean,
        override var type: WolinType,
    ) : Expr
    /** `value as Target`; struct targets produce a non-first-class struct view. */
    data class AsCast(
        val value: Expr,
        var targetType: WolinType,
        override var type: WolinType,
    ) : Expr
    data class Call(
        var callee: Expr,
        val args: List<Expr>,
        override var type: WolinType,
        val line: Int? = null,
        val typeArgs: List<WolinType> = emptyList(),
        /** Named-argument labels parallel to [args] (`null` for positional / trailing lambda). */
        val argNames: List<String?> = emptyList(),
        /** Number of trailing lambdas attached outside parentheses. */
        val trailingLambdaCount: Int = 0,
    ) : Expr {
        /** The method this call resolves to, filled by the checker. */
        var resolvedMethod: FunDecl? = null
        /** The mangled prefix of the file that implements the method. */
        var methodPrefix: String = ""
        /** The extension function this call resolves to, filled by the checker. */
        var resolvedExtension: FunDecl? = null
        /** The mangled prefix of the file that defines [resolvedExtension]. */
        var extensionPrefix: String = ""
        /** Non-null when an extension call's receiver must be packed/upcast into a temporary trait cell. */
        var receiverTraitTarget: WolinType? = null
        /** The trait-method slot for a dynamic call, or -1 for a static call. */
        var traitSlot: Int = -1
        /** Non-null entry `i` means argument `i` (in parameter order) must be packed/upcast into a temporary trait cell. */
        var argTraitTargets: List<WolinType?> = emptyList()
        /** Non-null when this call targets a higher-order `inline fun` to splice at IR time. */
        var inlinedCallee: FunDecl? = null
        /** Mangled prefix of the file defining [inlinedCallee]. */
        var inlinedCalleePrefix: String = ""
        /** Maps syntactic argument index `i` in [args] to target parameter index, or null for identity `0..args.lastIndex`. */
        var argMapping: List<Int>? = null
        /** Omitted parameter indices paired with their checked default expressions, in ascending parameter order. */
        var defaultArgs: List<Pair<Int, Expr>> = emptyList()
        /** Mangled prefix of the file that owns [defaultArgs]. */
        var defaultOwnerPrefix: String = ""
        /** Parameter names of the declaration that owns [defaultArgs], for resolving earlier-parameter references. */
        var defaultParamNames: List<String> = emptyList()
        /** Non-null when this call invokes a receiver-lambda inline parameter (`recv.body(...)` or `body(recv, ...)`). */
        var receiverLambdaName: String? = null
        /** The receiver expression passed as `this` to [receiverLambdaName]. */
        var receiverLambdaReceiver: Expr? = null
        /** True when [receiverLambdaReceiver] came from `args[0]` (`body(recv, ...)`) rather than `callee.receiver` (`recv.body(...)`). */
        var receiverLambdaArg0: Boolean = false
        /** Non-null when this call is a struct constructor initializer (`StructName(x = 1, ...)`). */
        var resolvedStructCtor: StructDecl? = null
        /** Resolved `(field, expr)` pairs for [resolvedStructCtor], in evaluation order. */
        var structFieldInits: List<Pair<GlobalDecl, Expr>> = emptyList()
    }
    /** `this` inside an impl method: the receiver's storage. */
    data class ThisRef(override var type: WolinType) : Expr
    /** `receiver.field` — a field read or an assignment target. */
    data class MemberAccess(
        val receiver: Expr,
        val name: String,
        override var type: WolinType,
        /** The struct the field belongs to, filled by the checker. */
        var owner: StructDecl? = null,
        /** The value of a named enum entry access, filled by the checker. */
        var enumValue: Long? = null,
    ) : Expr
    data class Assign(val target: Expr, val value: Expr, override var type: WolinType, val op: String = "=") : Expr
    enum class CaptureMode { BY_VALUE, BY_REF }

    data class CaptureInfo(
        val name: String,
        val type: WolinType,
        val mode: CaptureMode,
        val isVolatile: Boolean = false,
        val isDynamic: Boolean = false,
        val isThis: Boolean = false,
        val borrowDepth: Int = 0,
        val isParam: Boolean = false,
        val isHeapBoxed: Boolean = false,
    )

    data class FunctionLit(
        val params: List<String>,
        val body: List<Stmt>,
        override var type: WolinType,
        /**
         * The parameter types, filled by the checker from the expected type at
         * the literal's site. Empty until the literal is checked.
         */
        var paramTypes: List<WolinType> = emptyList(),
        /**
         * The cleanup of each `own T` parameter, filled by the checker beside
         * [paramTypes]; null for non-owner parameters. An inlined literal's
         * owner parameters are spliced and dropped like a function's.
         */
        var paramOwnCleanups: List<OwnCleanup?> = emptyList(),
        /** Captured outer locals/params/`this`, filled by the checker. */
        var captures: List<CaptureInfo> = emptyList(),
        /** True when all captures are immutable <=2-byte values packed directly in `env_ptr`. */
        var isInlineEnv: Boolean = false,
        /** True when this literal's env is heap-allocated (`stdlib/wolin/heap.kt`). */
        var isHeapEnv: Boolean = false,
        /** True when this literal is spliced directly into an inlined higher-order call site. */
        var isInlined: Boolean = false,
    ) : Expr

    /** The statement types the checker walks. */
    data class LocalDecl(
        val name: String,
        var type: WolinType,
        var init: Expr?,
        val isVal: Boolean,
        var location: Location? = null,
        /** The type as written in the source, or null when there was none. */
        val declaredType: WolinType? = null,
        /** The source line of the declaration, for error messages. */
        val line: Int? = null,
        /**
         * A `const` declaration: a compile-time constant. Its value is
         * inlined at every use and the declaration has no storage.
         */
        val isConst: Boolean = false,
        /** The folded value of a `const` declaration. */
        var constValue: ConstValue? = null,
        /**
         * A `volatile` declaration: every read/write emits LLVM `volatile`.
         * For a `val` local slice view, the checker propagates volatility from
         * the initialiser so views over fixed-address/volatile arrays keep volatile loads.
         */
        var isVolatile: Boolean = false,
    ) : Stmt {
        /** True when this local `var` is captured by an escaping closure and allocated in a heap box. */
        var isHeapBoxed: Boolean = false
        /** The cleanup of an `own T` local, resolved by the checker. */
        var ownCleanup: OwnCleanup? = null
    }
    /** `val (a, b) = call()` destructuring declaration. */
    data class DestructuringDecl(
        val names: List<String>,
        val declaredTypes: List<WolinType?>,
        var init: Expr?,
        val isVal: Boolean,
        val line: Int? = null,
        var componentTypes: List<WolinType> = emptyList(),
    ) : Stmt

    data class ExprStmt(val expr: Expr) : Stmt
    data class IfStmt(val cond: Expr, val then: List<Stmt>, val otherwise: List<Stmt>) : Stmt
    data class WhileStmt(
        val cond: Expr,
        val body: List<Stmt>,
        val isDoWhile: Boolean,
        val noUnroll: Boolean = false,
    ) : Stmt
    enum class ForKind { UP_INCLUSIVE, UP_EXCLUSIVE, DOWN_INCLUSIVE }
    data class ForStmt(
        val varName: String,
        val declaredType: WolinType?,
        val start: Expr,
        val end: Expr,
        val step: Expr?,
        val kind: ForKind,
        val body: List<Stmt>,
        val line: Int? = null,
        val varLocation: Location? = null,
        val noUnroll: Boolean = false,
    ) : Stmt {
        var type: WolinType = Types.unit
        var stepConst: Long? = null
        var endConst: Long? = null
    }
    data class BreakStmt(val label: String?) : Stmt
    data class ContinueStmt(val label: String?) : Stmt
    data class ReturnStmt(val value: Expr?) : Stmt
    /**
     * A `return@` site. The address form is a tail jump to a fixed address;
     * the label form is a jump to a label of the same function. The target
     * lives with the statement, so each site of a function carries its own;
     * the function-level [FunDecl.returnAt] list mirrors the address sites
     * in source order.
     */
    sealed interface ReturnAtTarget : Ast
    data class ReturnAtAddress(val address: Int) : ReturnAtTarget
    data class ReturnAtLabel(val name: String) : ReturnAtTarget
    data class ReturnAtStmt(val target: ReturnAtTarget) : Stmt
    data class WhenEntry(val conditions: List<Expr>, val body: List<Stmt>, val isElse: Boolean) : Ast.Stmt

    /**
     * A `when` in statement position. With a [subject] the subject is compared
     * for equality against each condition in order; without, each condition is
     * a boolean tested directly. The first matching entry runs.
     */
    data class WhenStmt(val subject: Expr?, val entries: List<WhenEntry>) : Ast.Stmt

    /**
     * A nested block. Every block that is not a function body appears as
     * exactly one `BlockStmt` in its parent's statement list, so the block
     * boundary — and with it the scope the block introduces — survives into the
     * typed AST.
     */
    data class BlockStmt(val body: List<Stmt>) : Stmt

    /**
     * A `name@` statement: a named jump target (a label) of the enclosing
     * function. It has no type and no value.
     */
    data class LabelStmt(val name: String) : Stmt

    /**
     * A `defer { ... }` statement: registers cleanup statements that run in
     * LIFO order when the enclosing lexical block exits (fallthrough, `return`,
     * `break`, `continue`, or `return@`).
     */
    data class DeferStmt(val body: List<Stmt>, val line: Int? = null) : Stmt

    /**
     * `if` in expression position. The branches keep their statement
     * structure, so a block branch still introduces its own scope; the value of
     * the branch is the value of its last expression.
     */
    data class IfExpr(
        val cond: Expr,
        val then: List<Stmt>,
        val otherwise: List<Stmt>,
        override var type: WolinType
    ) : Expr

    /**
     * A `when` in expression position. The value is the value of the taken
     * branch — the value of its last expression, or `unit` when the branch
     * does not end in an expression. With a [subject] the subject is compared
     * for equality against each condition in order; without, each condition is
     * a boolean tested directly. The first matching entry wins.
     */
    data class WhenExpr(
        val subject: Expr?,
        val entries: List<WhenEntry>,
        override var type: WolinType
    ) : Expr

    /** `(a, b)` tuple literal, valid only as an immediate tuple return value. */
    data class TupleLit(val elements: List<Expr>, override var type: WolinType) : Expr

    /** `array[index]`. The result type is the element type of the array. */
    data class ArrayAccess(val array: Expr, val index: Expr, override var type: WolinType) : Expr

    /** `[v1, v2, …]` — an array initialiser. The type is filled by the checker. */
    data class ArrayLiteral(
        val elements: List<Expr>,
        override var type: WolinType,
        val isIncbin: Boolean = false,
    ) : Expr

    /**
     * An explicit integer conversion: `value.toByte()`, `.toUbyte()`, `.toWord()`
     * or `.toUword()`. [to] is the target type; the checker fills [type] with it.
     */
    data class Convert(val value: Expr, val to: WolinType, override var type: WolinType) : Expr

    /** The `null` literal. */
    data class NullLit(override var type: WolinType) : Expr

    /**
     * Inline 6502 assembly: `asm("template")` or
     * `asm("template", "constraints", arg0, ...)`.
     *
     * [template] and [constraints] hold raw ASCII text (not PETSCII-converted).
     */
    data class AsmExpr(
        val template: String,
        val constraints: String?,
        val args: List<Expr>,
        override var type: WolinType,
    ) : Expr

    /** `addrOf(target)` yielding the 16-bit `uword` address of [target]. */
    data class AddrOf(val target: Expr, override var type: WolinType) : Expr

    /** `slice(array, offset)` yielding an offset `T[]` slice view. */
    data class SliceExpr(val array: Expr, val offset: Expr, override var type: WolinType) : Expr

    /** `strBytes(text)` — zero-cost `ubyte[]` view over a NUL-terminated `string`. */
    data class StrBytesExpr(val value: Expr, override var type: WolinType) : Expr

    /** `rol(value[, count])` or `ror(value[, count])` bit rotation. */
    data class RotateExpr(
        val left: Boolean,
        val value: Expr,
        val count: Expr?,
        override var type: WolinType,
    ) : Expr

    /** `uword(hi, lo)` or `udword(hi, lo)` two-part integer construction. */
    data class JoinWordsExpr(
        val hi: Expr,
        val lo: Expr,
        val targetType: WolinType,
        override var type: WolinType,
    ) : Expr

    /** `sizeOf<Type>()` or `sizeOf(expr)` yielding the compile-time byte size as `uword`. */
    data class SizeOfExpr(
        val targetType: WolinType?,
        val targetExpr: Expr?,
        override var type: WolinType,
        val line: Int? = null,
    ) : Expr {
        /** Computed byte size filled by the checker. */
        var byteSize: Int = 0
    }

    /** `freeClosure(expr)` — frees a heap-allocated escaping closure environment if present. */
    data class FreeClosureExpr(
        val target: Expr,
        override var type: WolinType,
        val line: Int? = null,
    ) : Expr
}

typealias Program = Ast.Program
typealias EnumDecl = Ast.EnumDecl
typealias EnumEntry = Ast.EnumEntry
typealias StructDecl = Ast.StructDecl
typealias StructMember = Ast.StructMember
typealias TraitDecl = Ast.TraitDecl
typealias ImplDecl = Ast.ImplDecl
typealias MethodBinding = Ast.MethodBinding
typealias ImportDecl = Ast.ImportDecl
typealias GlobalDecl = Ast.GlobalDecl
typealias FunDecl = Ast.FunDecl
typealias Param = Ast.Param
typealias OwnCleanup = Ast.OwnCleanup
typealias ReturnAt = Ast.ReturnAt
typealias Location = Ast.Location
typealias FixedAddress = Ast.FixedAddress
typealias CpuRegister = Ast.CpuRegister
typealias FixedArray = Ast.FixedArray
typealias DynamicAddress = Ast.DynamicAddress
typealias Expr = Ast.Expr
typealias IntLit = Ast.IntLit
typealias RealLit = Ast.RealLit
typealias BoolLit = Ast.BoolLit
typealias CharLit = Ast.CharLit
typealias StringLit = Ast.StringLit
typealias StringTemplate = Ast.StringTemplate
typealias StringPart = Ast.StringTemplate.Part
typealias VarRef = Ast.VarRef
typealias UnaryOp = Ast.UnaryOp
typealias BinaryOp = Ast.BinaryOp
typealias IsCheck = Ast.IsCheck
typealias AsCast = Ast.AsCast
typealias Call = Ast.Call
typealias ThisRef = Ast.ThisRef
typealias MemberAccess = Ast.MemberAccess
typealias Assign = Ast.Assign
typealias CaptureMode = Ast.CaptureMode
typealias CaptureInfo = Ast.CaptureInfo
typealias FunctionLit = Ast.FunctionLit
typealias Stmt = Ast.Stmt
typealias LocalDecl = Ast.LocalDecl
typealias DestructuringDecl = Ast.DestructuringDecl
typealias ExprStmt = Ast.ExprStmt
typealias IfStmt = Ast.IfStmt
typealias WhileStmt = Ast.WhileStmt
typealias ForKind = Ast.ForKind
typealias ForStmt = Ast.ForStmt
typealias BreakStmt = Ast.BreakStmt
typealias ContinueStmt = Ast.ContinueStmt
typealias ReturnStmt = Ast.ReturnStmt
typealias ReturnAtStmt = Ast.ReturnAtStmt
typealias ReturnAtTarget = Ast.ReturnAtTarget
typealias ReturnAtAddress = Ast.ReturnAtAddress
typealias ReturnAtLabel = Ast.ReturnAtLabel
typealias LabelStmt = Ast.LabelStmt
typealias DeferStmt = Ast.DeferStmt
typealias BlockStmt = Ast.BlockStmt
typealias IfExpr = Ast.IfExpr
typealias WhenExpr = Ast.WhenExpr
typealias ArrayAccess = Ast.ArrayAccess
typealias ArrayLiteral = Ast.ArrayLiteral
typealias TupleLit = Ast.TupleLit
typealias Convert = Ast.Convert
typealias NullLit = Ast.NullLit
typealias AsmExpr = Ast.AsmExpr
typealias AddrOf = Ast.AddrOf
typealias SliceExpr = Ast.SliceExpr
typealias StrBytesExpr = Ast.StrBytesExpr
typealias RotateExpr = Ast.RotateExpr
typealias JoinWordsExpr = Ast.JoinWordsExpr
typealias SizeOfExpr = Ast.SizeOfExpr
typealias FreeClosureExpr = Ast.FreeClosureExpr
typealias HeapClosureRuntime = Ast.HeapClosureRuntime
typealias WhenEntry = Ast.WhenEntry
typealias WhenStmt = Ast.WhenStmt
typealias FileScope = Ast.FileScope
typealias ForeignGlobal = Ast.ForeignGlobal
