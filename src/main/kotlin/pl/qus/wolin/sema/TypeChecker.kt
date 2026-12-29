package pl.qus.wolin.sema

import pl.qus.wolin.ast.*
import pl.qus.wolin.driver.Mangler
import java.util.IdentityHashMap
import java.util.LinkedHashMap

/** Names a struct declaration may not reuse. */
private val BUILTIN_TYPE_NAMES = setOf(
    "ubyte", "byte", "uword", "word", "udword", "dword", "bool", "unit", "float", "string", "Rc",
)

/** Calls that allocate, free, or reset heap storage; an interrupt may not reach them. */
private val HEAP_HAZARD_NAMES = setOf(
    "heapInit", "heapInitRange", "heapAlloc", "heapFree", "heapNew", "rcNew", "rcTryNew",
    "__closureAllocEnv", "__closureBoxAlloc", "__closureFreeEnv", "__closureBoxRelease",
    "__rcRetain", "__rcRelease",
)

/**
 * Walks the typed AST and enforces the type rules.
 *
 * The checker throws [SemaException] on the **first** error — it does not
 * accumulate.
 *
 * The returned [Program] carries a `resolved` map that binds every variable
 * reference to the declaration it resolved to. The map uses reference identity
 * for its keys, because two references to two different declarations of the
 * same name and type must stay distinguishable.
 */
class TypeChecker {
    private var scope: Scope = Scope()
    private var resolved: MutableMap<VarRef, Symbol> = IdentityHashMap()
    private var currentReturnType: WolinType? = null
    /** Expression whose tuple result is consumed by a destructuring declaration. */
    private var tupleValueRoot: Expr? = null
    private var currentFunctionName: String = ""
    /** Labels defined in the function being checked; null outside one. */
    private var currentLabels: Set<String>? = null
    private val importResolver = ImportResolver()
    /** The imports of the file being checked. */
    private var fileImports: List<ImportDecl> = emptyList()
    /** The whole-program view the imports resolve against. */
    private var program: Ast.Program? = null

    /** The structs visible in the file being checked. */
    private var structTypes: MutableMap<String, StructDecl> = mutableMapOf()

    /** The traits visible in the file being checked. */
    private var traitTypes: MutableMap<String, TraitDecl> = mutableMapOf()

    /** The named enums visible in the file being checked. */
    private var enumTypes: MutableMap<String, EnumDecl> = mutableMapOf()

    /** The receiver of the impl method being checked, or null outside one. */
    private var currentThis: StructDecl? = null
    /** The type of `this` inside an impl method or extension function, or null outside both. */
    private var currentThisType: WolinType? = null
    /** True inside an extension function where `this` is read-only (`val`). */
    private var currentThisIsVal: Boolean = false
    /** True inside a receiver lambda (`T.() -> R`), enabling implicit `this.` method/extension calls. */
    private var inReceiverLambda: Boolean = false
    /** The `impl` block whose method body is currently being checked. */
    private var currentImpl: ImplDecl? = null

    /** Every method binding in the program, keyed by struct and method name. */
    private val methodsByStruct =
        java.util.IdentityHashMap<StructDecl, LinkedHashMap<String, MutableList<MethodBinding>>>()
    private val methodBindings = mutableListOf<MethodBinding>()
    /** One vtable per trait impl, filled while impls are prepared. */
    private val vtableInfos = mutableListOf<Ast.VTableInfo>()
    /** Traits already implemented by each struct, by declaration identity. */
    private val implementedTraits =
        java.util.IdentityHashMap<StructDecl, MutableSet<TraitDecl>>()

    /** Structs whose layout has already been computed. */
    private val preparedStructs = java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<StructDecl, Boolean>(),
    )

    /** The file that declares each struct, for resolving its field types. */
    private val structScopes = IdentityHashMap<StructDecl, FileScope>()
    /** The file that declares each trait, for synthesising shared trait default bodies. */
    private val traitScopes = IdentityHashMap<TraitDecl, FileScope>()

    /** The structs visible in each file, for recursive layout preparation. */
    private val structsByScope = IdentityHashMap<FileScope, MutableMap<String, StructDecl>>()
    private val enumsByScope = IdentityHashMap<FileScope, MutableMap<String, EnumDecl>>()
    private val traitsByScope = IdentityHashMap<FileScope, MutableMap<String, TraitDecl>>()

    /** State for order-independent constant and enum pre-resolution. */
    private val enumOwners = IdentityHashMap<EnumDecl, FileScope>()
    private val globalOwners = IdentityHashMap<GlobalDecl, FileScope>()
    private val resolvedEnums = java.util.Collections.newSetFromMap(IdentityHashMap<EnumDecl, Boolean>())
    private val visitingEnums = java.util.Collections.newSetFromMap(IdentityHashMap<EnumDecl, Boolean>())
    private val resolvedEnumEntries = IdentityHashMap<EnumDecl, MutableSet<EnumEntry>>()
    private val resolvedConstGlobals = java.util.Collections.newSetFromMap(IdentityHashMap<GlobalDecl, Boolean>())
    private val visitingGlobals = java.util.Collections.newSetFromMap(IdentityHashMap<GlobalDecl, Boolean>())
    private val checkedFieldInitialisers = IdentityHashMap<StructDecl, MutableSet<GlobalDecl>>()
    private var resolvingConstantsScope: FileScope? = null
    private var currentResolvingEnum: EnumDecl? = null

    private class LambdaContext(
        val lit: FunctionLit,
        val depth: Int,
        val enclosingThis: StructDecl?,
        val seenSymbols: IdentityHashMap<Symbol.DataSymbol, Boolean> = IdentityHashMap(),
        val captures: MutableList<CaptureInfo> = mutableListOf(),
        val capturedSymbols: MutableList<Symbol.DataSymbol> = mutableListOf(),
        var thisCaptured: CaptureInfo? = null,
        var maxBorrowDepth: Int = 0,
    )

    private var currentLambdaDepth: Int = 0
    private var currentBorrowDepth: Int = 0
    private val activeLambdas = ArrayDeque<LambdaContext>()
    private val capturingVars = IdentityHashMap<Symbol.DataSymbol, Int>()
    private val visitingInlineHigherOrder = java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
    private val inlineCallEdges = IdentityHashMap<FunDecl, MutableSet<FunDecl>>()
    private var currentCheckingFun: FunDecl? = null
    private var inDeferDepth: Int = 0
    private val funOwners = IdentityHashMap<FunDecl, FileScope>()
    private val fileGlobalsScopes = IdentityHashMap<FileScope, Scope>()
    private val monomorphizedCache = mutableMapOf<Pair<FunDecl, List<String>>, FunDecl>()
    private val monomorphizingActive = mutableSetOf<Pair<FunDecl, List<String>>>()
    private val capturedSymbolsByLit = IdentityHashMap<FunctionLit, List<Symbol.DataSymbol>>()
    private val capturingLitsBySymbol = IdentityHashMap<Symbol.DataSymbol, MutableList<FunctionLit>>()
    private val localDeclBySymbol = IdentityHashMap<Symbol.DataSymbol, LocalDecl>()
    private val taintedLitsByLocal = IdentityHashMap<Symbol.DataSymbol, MutableSet<FunctionLit>>()
    private var heapClosureRuntime: HeapClosureRuntime? = null

    /** The program's `heapFree`, resolved once for `own T` cleanups. */
    private var ownHeapFree: Symbol.FunSymbol? = null


    /** Package of the file whose declarations are being checked. */
    private var currentPackage: String = ""

    /** The file whose declarations are being checked, for visibility. */
    private var currentFile: FileScope? = null

    /** Package of each function, including monomorphised copies. */
    private val funPackages = IdentityHashMap<FunDecl, String>()

    /** Direct callees of each checked function, for the interrupt heap ban. */
    private val callEdges = IdentityHashMap<FunDecl, MutableSet<FunDecl>>()

    /** Functions that declare or use an `own T` value. */
    private val ownUsingFuns = java.util.Collections.newSetFromMap(
        IdentityHashMap<FunDecl, Boolean>(),
    )

    /** Functions containing a `freeClosure` expression. */
    private val freeClosureUsers = java.util.Collections.newSetFromMap(
        IdentityHashMap<FunDecl, Boolean>(),
    )

    /** Functions that promote a capturing closure to a heap-allocated environment. */
    private val closureHeapUsers = java.util.Collections.newSetFromMap(
        IdentityHashMap<FunDecl, Boolean>(),
    )

    /** `drop` methods of the `Drop` trait: calling one releases an owner. */
    private val dropMethods = java.util.Collections.newSetFromMap(
        IdentityHashMap<FunDecl, Boolean>(),
    )

    /** Best-effort ownership state of the `own T` values in the current body. */
    private val ownership = Ownership()

    /** Functions/methods whose parameter default expressions have been type-checked. */
    private val checkedDefaults = java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
    private val checkingDefaults = java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())

    /** True while checking a parameter default expression (forbids return/return@ outside lambdas). */
    private var inDefaultExpr: Boolean = false

    /** Currently checked default expression, for recording interrupt-hazard edges on omitted defaults. */
    private var currentCheckingDefaultExpr: Expr? = null
    private val defaultExprCallEdges = IdentityHashMap<Expr, MutableSet<FunDecl>>()
    private val defaultExprClosureHeap = java.util.Collections.newSetFromMap(IdentityHashMap<Expr, Boolean>())
    private val defaultExprFreeClosure = java.util.Collections.newSetFromMap(IdentityHashMap<Expr, Boolean>())
    private val defaultExprOwnUsers = java.util.Collections.newSetFromMap(IdentityHashMap<Expr, Boolean>())

    fun check(file: Ast.Program): Ast.Program {
        resolved = IdentityHashMap()
        program = file
        preparedStructs.clear()
        structScopes.clear()
        traitScopes.clear()
        structsByScope.clear()
        enumsByScope.clear()
        traitsByScope.clear()
        enumOwners.clear()
        globalOwners.clear()
        resolvedEnums.clear()
        visitingEnums.clear()
        resolvedEnumEntries.clear()
        resolvedConstGlobals.clear()
        visitingGlobals.clear()
        checkedFieldInitialisers.clear()
        resolvingConstantsScope = null
        currentResolvingEnum = null
        methodsByStruct.clear()
        methodBindings.clear()
        vtableInfos.clear()
        implementedTraits.clear()
        currentLambdaDepth = 0
        currentBorrowDepth = 0
        activeLambdas.clear()
        capturingVars.clear()
        visitingInlineHigherOrder.clear()
        inlineCallEdges.clear()
        currentCheckingFun = null
        inDeferDepth = 0
        funOwners.clear()
        fileGlobalsScopes.clear()
        monomorphizedCache.clear()
        monomorphizingActive.clear()
        capturedSymbolsByLit.clear()
        capturingLitsBySymbol.clear()
        localDeclBySymbol.clear()
        taintedLitsByLocal.clear()
        heapClosureRuntime = null
        ownHeapFree = null
        currentPackage = ""
        currentFile = null
        funPackages.clear()
        callEdges.clear()
        ownUsingFuns.clear()
        freeClosureUsers.clear()
        closureHeapUsers.clear()
        dropMethods.clear()
        ownership.reset()
        checkedDefaults.clear()
        checkingDefaults.clear()
        inDefaultExpr = false
        currentCheckingDefaultExpr = null
        defaultExprCallEdges.clear()
        defaultExprClosureHeap.clear()
        defaultExprFreeClosure.clear()
        defaultExprOwnUsers.clear()
        // The whole-program view: each file is checked in its own scope, so
        // a name from another package is visible only through an import.
        val scopes = file.files.ifEmpty { listOf(singleFileScope(file)) }
        scopes.forEach { scope ->
            structsByScope[scope] = visibleStructs(scope, file)
            enumsByScope[scope] = visibleEnums(scope, file)
            traitsByScope[scope] = visibleTraits(scope, file)
            scope.structs.forEach { structScopes[it] = scope }
            scope.traits.forEach { traitScopes[it] = scope }
            scope.enums.forEach { enumOwners[it] = scope }
            scope.globals.forEach { globalOwners[it] = scope }
            scope.functions.forEach { funOwners[it] = scope }
            scope.traits.forEach { trait -> trait.methods.forEach { funOwners[it] = scope } }
            scope.impls.forEach { impl -> impl.methods.forEach { funOwners[it] = scope } }
        }
        validateTypeNames(scopes)
        // A field may name another struct, so the layout of the named struct
        // is prepared first. The visiting set catches a containment cycle.
        scopes.forEach { scope ->
            scope.structs.forEach { decl ->
                prepareStruct(
                    decl,
                    structsByScope.getValue(scope),
                    enumsByScope.getValue(scope),
                    traitsByScope.getValue(scope),
                    mutableSetOf(),
                )
            }
        }
        // Traits and impls must be known before any method call is checked,
        // because a call resolves against the method table, not the AST walk.
        prepareAllTraits(scopes, file)
        scopes.forEach { prepareTraitsAndImpls(it, scopes, file) }
        scopes.forEach { scope ->
            scope.functions.forEach { fn -> funPackages[fn] = scope.packageName }
            scope.impls.forEach { impl ->
                impl.methods.forEach { method -> funPackages[method] = scope.packageName }
            }
        }
        // Resolve all enums and `const val` declarations across all files before
        // checking struct field initialisers, runtime globals, and functions, so
        // constants and enum entries can initialise struct fields and reference
        // each other across files regardless of command-line order.
        prepareConstantsAndEnums(scopes)
        checkAllStructFieldInitialisers(scopes)
        // Every file's declaration scope must exist before any body is
        // checked: a generic function is instantiated in the caller's file
        // but its body resolves in the declaring file.
        scopes.forEach { declarationScope(it, file) }
        checkStructOwnership(scopes)
        // Resolve generic bounds for every file before any body is checked: a
        // call may instantiate a template declared later in the file or in a
        // file whose body is checked afterwards.
        scopes.forEach { fileScope ->
            fileImports = fileScope.imports
            structTypes = structsByScope.getValue(fileScope)
            traitTypes = traitsByScope.getValue(fileScope)
            enumTypes = enumsByScope.getValue(fileScope)
            fileScope.functions.forEach { fn ->
                if (fn.typeParams.isNotEmpty()) validateGenericTemplate(fn)
            }
        }
        scopes.forEach { fileScope ->
            checkFile(fileScope, file)
        }
        // Ensure even uncalled trait method defaults are type-checked.
        scopes.forEach { fileScope ->
            fileScope.traits.forEach { trait ->
                trait.methods.forEach { method -> ensureParamDefaultsChecked(method) }
            }
        }
        checkInlineHigherOrderCycles()
        checkInterruptHeapSafety(scopes)
        val allMono = scopes.flatMap { it.monomorphizedFunctions }.toMutableList()
        val result = file.copy(
            resolved = resolved,
            methods = methodBindings.toList(),
            vtables = vtableInfos.toList(),
            monomorphizedFunctions = allMono,
            heapClosureRuntime = heapClosureRuntime,
        )
        shareTraitDefaults(result)
        return result
    }

    /**
     * RTA-guided shared trait defaults:
     *  - 0 live implementors: dead-stripped by RTA + LTO.
     *  - 1 live implementor (or concrete-field/inline/trivial default): keeps direct static copy.
     *  - >= 2 live implementors inheriting a non-trivial trait-polymorphic default body:
     *    emits one shared `noinline` function taking the 4-byte trait cell and rewrites
     *    each inheriting implementor method into a tiny forwarding thunk, then re-runs RTA
     *    so dynamic calls inside the shared body stay live in each implementor's vtable.
     */
    private fun shareTraitDefaults(result: Ast.Program) {
        val attempted = java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
        while (true) {
            val liveFuns = VTablePruner.analyze(result)
            if (liveFuns.isEmpty()) return

            // Group live inherited default methods by their originating trait FunDecl.
            val bySource = IdentityHashMap<FunDecl, MutableList<FunDecl>>()
            for (fn in liveFuns) {
                val src = fn.inheritedDefaultSource ?: continue
                if (fn.sharedDefaultTarget != null || src in attempted) continue
                bySource.getOrPut(src) { mutableListOf() } += fn
            }

            // Track which trait defaults already have at least one live vtable slot.
            val dynamicallyDispatched = java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
            for (vt in result.vtables) {
                val live = vt.liveMethodSlots ?: continue
                for (idx in live) {
                    val m = vt.slots.getOrNull(idx) ?: continue
                    m.inheritedDefaultSource?.let { dynamicallyDispatched.add(it) }
                }
            }

            var sharedAny = false
            for ((srcDecl, liveInheritors) in bySource) {
                if (!shouldShareDefault(srcDecl, liveInheritors.size, srcDecl in dynamicallyDispatched)) continue
                attempted.add(srcDecl)
                val traitDecl = liveInheritors.first().inheritedDefaultTrait ?: continue
                val traitScope = traitScopes[traitDecl] ?: continue
                val sharedFn = trySynthesizeSharedDefault(srcDecl, traitDecl, traitScope) ?: continue

                traitScope.monomorphizedFunctions += sharedFn
                result.monomorphizedFunctions += sharedFn
                val target = Ast.SharedDefaultTarget(sharedFn, traitScope.mangledPrefix, traitDecl.name)
                for (impl in result.impls) {
                    for (m in impl.methods) {
                        if (m.inheritedDefaultSource === srcDecl) {
                            m.sharedDefaultTarget = target
                        }
                    }
                }
                sharedAny = true
            }
            if (!sharedAny) break
        }
    }

    /**
     * Decides whether sharing [decl] across [liveImplCount] live inheriting implementors
     * is expected to shrink 6502 `.text` size.
     *
     * Calibrated against LLVM-MOS 6502 measurements with 11-byte tail-call thunks:
     *  - `noinline` defaults explicitly opt in at >= 2 live implementors.
     *  - Heavy bodies (weight >= 24) win at >= 2 implementors for both static and dynamic calls.
     *  - Medium bodies (weight >= 8) win at >= 3 implementors when dynamic dispatch is already
     *    active on the method, or >= 5 when static-only (avoiding indirect-call spill overhead).
     *  - Small/trivial defaults (weight < 8) stay cloned for direct static codegen.
     */
    private fun shouldShareDefault(decl: FunDecl, liveImplCount: Int, hasDynamicDispatch: Boolean): Boolean {
        if (decl.isInline || liveImplCount < 2) return false
        if (decl.isNoinline) return true
        val weight = defaultBodyWeight(decl.body)
        return when {
            weight >= 24 -> true
            weight >= 8 -> if (hasDynamicDispatch) liveImplCount >= 3 else liveImplCount >= 5
            else -> false
        }
    }

    private fun defaultBodyWeight(stmts: List<Stmt>): Int {
        var w = 0
        for (s in stmts) {
            w += when (s) {
                is WhileStmt -> 3 + defaultBodyWeight(s.body)
                is ForStmt -> 3 + defaultBodyWeight(s.body)
                is IfStmt -> 2 + defaultBodyWeight(s.then) + defaultBodyWeight(s.otherwise)
                is WhenStmt -> 2 + s.entries.sumOf { 1 + defaultBodyWeight(it.body) }
                is BlockStmt -> defaultBodyWeight(s.body)
                is DeferStmt -> 1 + defaultBodyWeight(s.body)
                else -> 1
            }
        }
        return w
    }

    /**
     * Builds and type-checks a shared `noinline` function for [srcDecl] on [traitDecl],
     * replacing `this` with a trait-typed parameter `__self: Trait`. Returns null if the
     * default body relies on concrete struct fields or non-trait inherent methods.
     */
    private fun trySynthesizeSharedDefault(
        srcDecl: FunDecl,
        traitDecl: TraitDecl,
        traitScope: FileScope,
    ): FunDecl? {
        val selfName = "__self"
        val selfType = WolinType(TypeKind.TRAIT, traitName = traitDecl.name)
        val sharedParams = listOf(Param(selfName, selfType, null)) + srcDecl.params.map { p ->
            Param(
                name = p.name,
                type = p.type.copy(),
                location = p.location,
                isOut = p.isOut,
                isVar = p.isVar,
                isView = p.isView,
                isVolatile = p.isVolatile,
                defaultValue = null,
            )
        }
        val sharedFn = FunDecl(
            name = "__trait_default\$${traitDecl.name}\$${srcDecl.name}",
            params = sharedParams,
            retType = srcDecl.retType?.copy(),
            body = copyBodyReplacingThis(srcDecl.body, selfName),
            isInterrupt = false,
            fixedAddress = null,
            returnAt = emptyList(),
            isNoinline = true,
            visibility = srcDecl.visibility,
        ).also { it.isSharedTraitDefault = true }
        funOwners[sharedFn] = traitScope
        funPackages[sharedFn] = traitScope.packageName

        val savedScope = scope
        val savedImports = fileImports
        val savedStructs = structTypes
        val savedTraits = traitTypes
        val savedEnums = enumTypes
        val savedFile = currentFile
        val savedPackage = currentPackage
        val savedThis = currentThis
        val savedThisType = currentThisType
        val savedThisIsVal = currentThisIsVal
        val savedImpl = currentImpl
        val savedBorrowDepth = currentBorrowDepth
        val savedLambdas = activeLambdas.toList()
        return try {
            currentFile = traitScope
            currentPackage = traitScope.packageName
            fileImports = traitScope.imports
            structTypes = structsByScope.getValue(traitScope)
            traitTypes = traitsByScope.getValue(traitScope)
            enumTypes = enumsByScope.getValue(traitScope)
            currentThis = null
            currentThisType = null
            currentThisIsVal = false
            currentImpl = null
            currentBorrowDepth = 0
            activeLambdas.clear()
            val ownerGlobals = fileGlobalsScopes[traitScope] ?: declarationScope(traitScope, requireNotNull(program))
            checkFunction(sharedFn, ownerGlobals)
            sharedFn
        } catch (_: SemaException) {
            funOwners.remove(sharedFn)
            funPackages.remove(sharedFn)
            null
        } finally {
            activeLambdas.clear()
            activeLambdas.addAll(savedLambdas)
            currentBorrowDepth = savedBorrowDepth
            currentImpl = savedImpl
            currentThis = savedThis
            currentThisType = savedThisType
            currentThisIsVal = savedThisIsVal
            currentPackage = savedPackage
            currentFile = savedFile
            scope = savedScope
            fileImports = savedImports
            structTypes = savedStructs
            traitTypes = savedTraits
            enumTypes = savedEnums
        }
    }

    /** The scope of a program built from a single file. */
    private fun singleFileScope(file: Ast.Program): FileScope = FileScope(
        fileName = "",
        packageName = file.packageName,
        globals = file.globals,
        functions = file.functions,
        structs = file.structs,
        enums = file.enums,
        traits = file.traits,
        impls = file.impls,
        imports = file.imports,
        mangledPrefix = "",
    )

    /**
     * The structs a file can name: its own, the same-package ones, and the
     * imported ones. A duplicate name in one package is a compile error.
     */
    private fun visibleStructs(fileScope: FileScope, program: Ast.Program): MutableMap<String, StructDecl> {
        val visible = LinkedHashMap<String, StructDecl>()
        fun add(decl: StructDecl) {
            val prior = visible[decl.name]
            if (prior != null && prior !== decl) {
                throw SemaException("Duplicate struct ${decl.name}")
            }
            visible[decl.name] = decl
        }
        program.files.filter { it.packageName == fileScope.packageName && it !== fileScope }
            .forEach { other ->
                other.structs.forEach {
                    if (isVisibleFrom(it.visibility, other, fileScope)) add(it)
                }
            }
        fileScope.structs.forEach { add(it) }
        fileScope.imports.forEach { import ->
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                program.files.filter { it.packageName == packageName }.forEach { other ->
                    other.structs.forEach {
                        if (isVisibleFrom(it.visibility, other, fileScope)) {
                            visible.putIfAbsent(it.name, it)
                        }
                    }
                }
            } else {
                val separator = path.lastIndexOf('.')
                if (separator >= 0) {
                    val packageName = path.substring(0, separator)
                    val name = path.substring(separator + 1)
                    program.files.filter { it.packageName == packageName }.forEach { other ->
                        other.structs.forEach {
                            if (it.name == name && isVisibleFrom(it.visibility, other, fileScope)) {
                                visible.putIfAbsent(it.name, it)
                            }
                        }
                    }
                }
            }
        }
        return visible
    }

    /**
     * The traits a file can name: its own, the same-package ones, and the
     * imported ones. A duplicate name in one package is a compile error.
     */
    private fun visibleTraits(fileScope: FileScope, program: Ast.Program): MutableMap<String, TraitDecl> {
        val visible = LinkedHashMap<String, TraitDecl>()
        fun add(decl: TraitDecl) {
            val prior = visible[decl.name]
            if (prior != null && prior !== decl) {
                throw SemaException("Duplicate trait ${decl.name}")
            }
            visible[decl.name] = decl
        }
        program.files.filter { it.packageName == fileScope.packageName && it !== fileScope }
            .forEach { other ->
                other.traits.forEach {
                    if (isVisibleFrom(it.visibility, other, fileScope)) add(it)
                }
            }
        fileScope.traits.forEach { add(it) }
        fileScope.imports.forEach { import ->
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                program.files.filter { it.packageName == packageName }.forEach { other ->
                    other.traits.forEach {
                        if (isVisibleFrom(it.visibility, other, fileScope)) {
                            visible.putIfAbsent(it.name, it)
                        }
                    }
                }
            } else {
                val separator = path.lastIndexOf('.')
                if (separator >= 0) {
                    val packageName = path.substring(0, separator)
                    val name = path.substring(separator + 1)
                    program.files.filter { it.packageName == packageName }.forEach { other ->
                        other.traits.forEach {
                            if (it.name == name && isVisibleFrom(it.visibility, other, fileScope)) {
                                visible.putIfAbsent(it.name, it)
                            }
                        }
                    }
                }
            }
        }
        return visible
    }

    /**
     * The named enums a file can name: its own, the same-package ones, and
     * the imported ones. Anonymous enums have no type name and are skipped.
     */
    private fun visibleEnums(fileScope: FileScope, program: Ast.Program): MutableMap<String, EnumDecl> {
        val visible = LinkedHashMap<String, EnumDecl>()
        fun add(decl: EnumDecl) {
            val name = decl.name ?: return
            val prior = visible[name]
            if (prior != null && prior !== decl) {
                throw SemaException("Duplicate enum $name", decl.line)
            }
            visible[name] = decl
        }
        program.files.filter { it.packageName == fileScope.packageName && it !== fileScope }
            .forEach { other ->
                other.enums.forEach {
                    if (isVisibleFrom(it.visibility, other, fileScope)) add(it)
                }
            }
        fileScope.enums.forEach { add(it) }
        fileScope.imports.forEach { import ->
            val path = import.path
            if (path.endsWith(".*")) {
                val packageName = path.removeSuffix(".*")
                program.files.filter { it.packageName == packageName }.forEach { other ->
                    other.enums.forEach {
                        if (it.name != null && isVisibleFrom(it.visibility, other, fileScope)) {
                            visible.putIfAbsent(it.name, it)
                        }
                    }
                }
            } else {
                val separator = path.lastIndexOf('.')
                if (separator >= 0) {
                    val packageName = path.substring(0, separator)
                    val name = path.substring(separator + 1)
                    program.files.filter { it.packageName == packageName }.forEach { other ->
                        other.enums.forEach {
                            if (it.name == name && isVisibleFrom(it.visibility, other, fileScope)) {
                                visible.putIfAbsent(it.name, it)
                            }
                        }
                    }
                }
            }
        }
        return visible
    }

    /**
     * Computes a struct's packed layout once. Fields are in declaration
     * order, with no padding: the 6502 has no alignment requirement. A field
     * may be a scalar, another struct, or a one-dimensional array of either;
     * the named struct's layout is prepared first.
     */
    private fun prepareStruct(
        decl: StructDecl,
        visible: MutableMap<String, StructDecl>,
        visibleEnums: MutableMap<String, EnumDecl>,
        visibleTraits: MutableMap<String, TraitDecl>,
        visiting: MutableSet<StructDecl>,
    ) {
        if (decl in preparedStructs) return
        if (!visiting.add(decl)) {
            throw SemaException("Struct ${decl.name} contains itself")
        }
        val savedStructs = structTypes
        val savedEnums = enumTypes
        val savedTraits = traitTypes
        structTypes = visible
        enumTypes = visibleEnums
        traitTypes = visibleTraits
        try {
            if (decl.name in BUILTIN_TYPE_NAMES || decl.name == "CPU") {
                throw SemaException("Struct name ${decl.name} is reserved")
            }
            if (decl.fields.isEmpty()) {
                throw SemaException("Struct ${decl.name} must have at least one field")
            }
            decl.fieldOffsets.clear()
            val seen = mutableSetOf<String>()
            var offset = 0
            for (member in decl.members) {
                when (member) {
                    is Ast.StructMember.Pad -> {
                        if (member.bytes !in 1..65535) {
                            throw SemaException(
                                "pad requires 1 positive integer byte count in 1..65535",
                                member.line,
                            )
                        }
                        offset += member.bytes
                    }
                    is Ast.StructMember.Field -> {
                        val field = member.decl
                        if (!seen.add(field.name)) {
                            throw SemaException("Duplicate field ${field.name}", field.line)
                        }
                        if (field.location is DynamicAddress) {
                            throw SemaException("Dynamic address is only allowed on local declarations", field.line)
                        }
                        if (field.location != null) {
                            throw SemaException("Struct field ${field.name} cannot have a fixed address", field.line)
                        }
                        if (field.isConst) {
                            throw SemaException("Struct field ${field.name} cannot be const", field.line)
                        }
                        if (field.offset != null) {
                            if (field.offset < offset) {
                                throw SemaException(
                                    "Struct field ${field.name} @offset(${field.offset}) precedes current offset $offset",
                                    field.line,
                                )
                            }
                            offset = field.offset
                        }
                        val type = field.declaredType
                            ?: throw SemaException("Struct field ${field.name} must declare a type", field.line)
                        resolveType(type, field.line)
                        if (typeHoldsReuOwn(type)) {
                            throw SemaException(
                                "reuOwn T is only allowed as a local variable, parameter, or return type",
                                field.line,
                            )
                        }
                        val ownField = type.kind == TypeKind.OWN ||
                            (type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.OWN)
                        val rcField = type.kind == TypeKind.RC ||
                            (type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.RC)
                        val nullableOwnerField = (type.kind == TypeKind.OWN && type.nullable) ||
                            (type.kind == TypeKind.ARRAY &&
                                type.elementType?.let { it.kind == TypeKind.OWN && it.nullable } == true)
                        if (nullableOwnerField) {
                            throw SemaException(
                                "own T? is only allowed as a local variable, parameter, or return type",
                                field.line,
                            )
                        }
                        val nullableRcField = (type.kind == TypeKind.RC && type.nullable) ||
                            (type.kind == TypeKind.ARRAY &&
                                type.elementType?.let { it.kind == TypeKind.RC && it.nullable } == true)
                        if (nullableRcField) {
                            throw SemaException(
                                "Rc<T>? is only allowed as a local variable, parameter, or return type",
                                field.line,
                            )
                        }
                        if (ownField && field.isVal) {
                            throw SemaException("own T field ${field.name} must be var", field.line)
                        }
                        if (ownField && field.init != null) {
                            throw SemaException(
                                "Struct field ${field.name} of own type cannot have an initialiser",
                                field.line,
                            )
                        }
                        if (rcField && field.isVal) {
                            throw SemaException("Rc<T> field ${field.name} must be var", field.line)
                        }
                        if (rcField && field.init != null) {
                            throw SemaException(
                                "Struct field ${field.name} of Rc type cannot have an initialiser",
                                field.line,
                            )
                        }
                        validateOwnFunctionType(type, allow = false, field.line)
                        prepareFieldType(type, field.name, visiting)
                        if (!isStructFieldType(type)) {
                            throw SemaException(
                                "Struct field ${field.name} is not a scalar, trait, struct or array type: $type",
                                field.line,
                            )
                        }
                        field.type = type
                        if (type.isSlice) {
                            throw SemaException("Unsized array type $type can only be a parameter or local view", field.line)
                        }
                        if (type.kind == TypeKind.ARRAY) {
                            validateArrayType(type, null, "field ${field.name}", field.line)
                        }
                        decl.fieldOffsets[field.name] = offset
                        offset += typeSize(type)
                    }
                }
            }
            if (offset > 65536) {
                throw SemaException("Struct ${decl.name} does not fit in the 64 KiB address space")
            }
            decl.size = offset
            if (decl.isValue) {
                if (decl.isVolatile) {
                    throw SemaException("value struct ${decl.name} cannot be volatile")
                }
                for (field in decl.fields) {
                    if (field.isVolatile) {
                        throw SemaException(
                            "value struct ${decl.name} cannot have volatile field ${field.name}",
                            field.line,
                        )
                    }
                    if (!isScalarConstType(field.type)) {
                        throw SemaException(
                            "value struct ${decl.name} field ${field.name} must have a scalar type, not ${field.type}",
                            field.line,
                        )
                    }
                }
                if (decl.size > 8) {
                    throw SemaException(
                        "value struct ${decl.name} exceeds maximum size of 8 bytes (${decl.size} bytes)",
                    )
                }
            }
            preparedStructs.add(decl)
        } finally {
            structTypes = savedStructs
            enumTypes = savedEnums
            traitTypes = savedTraits
            visiting.remove(decl)
        }
    }

    /** Prepares a struct named by a field, with the declaring file's visibility. */
    private fun prepareFieldType(type: WolinType, fieldName: String, visiting: MutableSet<StructDecl>) {
        when (type.kind) {
            TypeKind.STRUCT -> prepareNestedStruct(structDeclOf(type)!!, visiting)
            TypeKind.ARRAY -> {
                val element = type.elementType
                    ?: throw SemaException("Struct field $fieldName has no array element type")
                if (element.kind != TypeKind.STRUCT) return
                prepareNestedStruct(structDeclOf(element)!!, visiting)
            }
            else -> Unit
        }
    }

    private fun prepareNestedStruct(nested: StructDecl, visiting: MutableSet<StructDecl>) {
        val scope = structScopes[nested]
        prepareStruct(
            nested,
            scope?.let { structsByScope[it] } ?: structTypes,
            scope?.let { enumsByScope[it] } ?: enumTypes,
            scope?.let { traitsByScope[it] } ?: traitTypes,
            visiting,
        )
    }

    private fun isStructFieldType(type: WolinType): Boolean = when (type.kind) {
        TypeKind.UBYTE, TypeKind.BYTE, TypeKind.UWORD, TypeKind.WORD,
        TypeKind.UDWORD, TypeKind.DWORD,
        TypeKind.BOOL, TypeKind.FLOAT, TypeKind.STRING, TypeKind.STRUCT, TypeKind.TRAIT, TypeKind.FUNCTION,
        TypeKind.OWN, TypeKind.RC -> true
        TypeKind.REU_OWN -> false
        TypeKind.ARRAY -> when (val element = type.elementType) {
            null -> false
            else -> element.kind == TypeKind.STRUCT || element.kind == TypeKind.OWN ||
                element.kind == TypeKind.RC || isScalarFieldType(element)
        }
        else -> false
    }

    private fun isScalarFieldType(type: WolinType): Boolean = when (type.kind) {
        TypeKind.UBYTE, TypeKind.BYTE, TypeKind.UWORD, TypeKind.WORD,
        TypeKind.UDWORD, TypeKind.DWORD,
        TypeKind.BOOL, TypeKind.FLOAT, TypeKind.STRING -> true
        else -> false
    }

    /**
     * Checks struct field initialisers across all files after enums and `const val`s
     * have been resolved, so fields may be initialised with enum entries or `const val`
     * constant expressions.
     */
    private fun checkAllStructFieldInitialisers(scopes: List<FileScope>) {
        scopes.forEach { fileScope ->
            if (fileScope.structs.isEmpty()) return@forEach
            fileScope.structs.forEach { decl ->
                ensureStructDefaultsResolved(decl)
            }
        }
    }

    /**
     * Validates a struct field initialiser: a scalar literal or constant expression,
     * or for an array field, a string literal or list of constant expressions.
     */
    private fun checkFieldInitialiser(field: GlobalDecl, type: WolinType) {
        val init = field.init ?: return
        when (type.kind) {
            TypeKind.OWN -> throw SemaException(
                "Struct field ${field.name} of own type cannot have an initialiser",
                field.line,
            )
            TypeKind.RC -> throw SemaException(
                "Struct field ${field.name} of Rc type cannot have an initialiser",
                field.line,
            )
            TypeKind.REU_OWN -> throw SemaException(
                "reuOwn T is only allowed as a local variable, parameter, or return type",
                field.line,
            )
            TypeKind.STRUCT -> throw SemaException(
                "Struct field ${field.name} of struct type cannot have an initialiser",
                field.line,
            )
            TypeKind.TRAIT, TypeKind.FUNCTION -> throw SemaException(
                "Struct field ${field.name} of ${type.kind.name.lowercase()} type cannot have an initialiser",
                field.line,
            )
            TypeKind.ARRAY -> {
                val element = type.elementType
                    ?: throw SemaException("Struct field ${field.name} has no array element type", field.line)
                if (element.kind == TypeKind.STRUCT || element.kind == TypeKind.RC) {
                    throw SemaException(
                        "Struct array field ${field.name} cannot have an initialiser",
                        field.line,
                    )
                }
                val length = arrayLength(type)
                val elements: List<Expr> = when (init) {
                    is Ast.ArrayLiteral -> init.elements
                    is StringLit -> {
                        if (element.kind != TypeKind.UBYTE) {
                            throw SemaException(
                                "String initialiser needs a ubyte element type",
                                field.line,
                            )
                        }
                        if (init.bytes.size + 1 > length) {
                            throw SemaException(
                                "String initialiser too long: ${init.bytes.size + 1} for a $length-element array",
                                field.line,
                            )
                        }
                        init.bytes.map { IntLit(it.toLong(), element) } + IntLit(0, element)
                    }
                    else -> throw SemaException(
                        "Struct array field ${field.name} must be initialised with a list or a string",
                        field.line,
                    )
                }
                if (elements.size > length) {
                    throw SemaException(
                        "Too many array elements: ${elements.size} for a $length-element array",
                        field.line,
                    )
                }
                val checked = elements.map { checkFieldLiteral(it, element, field) }
                field.init = Ast.ArrayLiteral(checked, type)
            }
            else -> field.init = checkFieldLiteral(init, type, field)
        }
    }

    /** Types and folds one field initialiser expression against [expected]. */
    private fun checkFieldLiteral(expr: Expr, expected: WolinType, field: GlobalDecl): Expr {
        if (expr is StringLit) {
            expr.type = Types.string
            if (!sameType(expr.type, expected)) {
                throw SemaException(
                    "Struct field ${field.name} initialiser has type ${expr.type}, not $expected",
                    field.line,
                )
            }
            return expr
        }
        if (expr is Ast.ArrayLiteral) fieldLiteralError(field)
        val exprType = checkExpr(expr, expected.takeIf { it.isInteger })
        if (!sameType(exprType, expected)) {
            throw SemaException(
                "Struct field ${field.name} initialiser has type $exprType, not $expected",
                field.line,
            )
        }
        if (!isConstantExpr(expr)) {
            fieldLiteralError(field)
        }
        val folded = ConstFolder.fold(expr, constMapForExpr(expr), emptyMap())
            ?: fieldLiteralError(field)
        return when (folded) {
            is ConstValue.IntValue -> IntLit(ConstOps.signedOrUnsigned(folded), expected)
            is ConstValue.FloatValue -> RealLit(folded.value, expected)
            is ConstValue.BoolValue -> BoolLit(folded.value, expected)
            else -> fieldLiteralError(field)
        }
    }

    private fun fieldLiteralError(field: GlobalDecl): Nothing =
        throw SemaException(
            "Struct field ${field.name} initialiser must be a literal or constant expression",
            field.line,
        )

    /** Checks type-name collisions across structs, traits, and enums, and reserved enum names. */
    private fun validateTypeNames(scopes: List<FileScope>) {
        for (fileScope in scopes) {
            val structs = structsByScope.getValue(fileScope)
            val traits = traitsByScope.getValue(fileScope)
            val enums = enumsByScope.getValue(fileScope)
            (structs.keys intersect traits.keys).firstOrNull()?.let { name ->
                throw SemaException("Type name $name is both a struct and a trait")
            }
            (enums.keys intersect (structs.keys + traits.keys)).firstOrNull()?.let { name ->
                throw SemaException("Type name $name is both an enum and a struct or trait")
            }
            enums.values.forEach { decl ->
                val name = decl.name!!
                if (name in BUILTIN_TYPE_NAMES || name == "CPU") {
                    throw SemaException("Enum name $name is reserved", decl.line)
                }
            }
        }
    }

    /**
     * Validates all traits across every file in the program, resolves their
     * supertrait references in each trait's own declaring scope, rejects
     * hierarchy cycles, and computes flattened [TraitDecl.effectiveMethods]
     * and [TraitDecl.ancestorTraits].
     */
    private fun prepareAllTraits(scopes: List<FileScope>, program: Ast.Program) {
        val allTraits = mutableListOf<TraitDecl>()
        for (fileScope in scopes) {
            fileImports = fileScope.imports
            structTypes = structsByScope.getValue(fileScope)
            traitTypes = traitsByScope.getValue(fileScope)
            enumTypes = enumsByScope.getValue(fileScope)
            for (decl in fileScope.traits) {
                checkTraitDecl(decl)
                val seenSupers = mutableSetOf<String>()
                decl.resolvedSuperTraits = decl.superTraits.map { supName ->
                    if (!seenSupers.add(supName)) {
                        throw SemaException("Duplicate supertrait $supName in trait ${decl.name}", decl.line)
                    }
                    traitTypes[supName]
                        ?: throw SemaException("Unknown supertrait $supName in trait ${decl.name}", decl.line)
                }
                allTraits += decl
            }
        }
        val visiting = java.util.Collections.newSetFromMap(IdentityHashMap<TraitDecl, Boolean>())
        val visited = java.util.Collections.newSetFromMap(IdentityHashMap<TraitDecl, Boolean>())
        for (decl in allTraits) {
            computeTraitHierarchy(decl, visiting, visited)
        }
    }

    private data class EffectiveMethodSlot(
        var decl: FunDecl,
        var originTrait: TraitDecl,
        var defaultOrigin: TraitDecl?,
        var hasConflict: Boolean,
    )

    /**
     * Merges method declarations across [orderedTraits] (ancestors before
     * descendants) into vtable slot entries, verifying signature compatibility
     * and tracking diamond default overrides or conflicts.
     */
    private fun mergeTraitSlots(
        orderedTraits: List<TraitDecl>,
        ownerTrait: TraitDecl?,
        contextLabel: String,
        line: Int?,
    ): List<EffectiveMethodSlot> {
        val slots = mutableListOf<EffectiveMethodSlot>()
        for (t in orderedTraits) {
            for (m in t.methods) {
                val existing = slots.firstOrNull { it.decl.name == m.name && sameParams(it.decl, m) }
                if (existing == null) {
                    slots += EffectiveMethodSlot(
                        decl = m,
                        originTrait = t,
                        defaultOrigin = if (!m.isAbstract) t else null,
                        hasConflict = false,
                    )
                    continue
                }
                if (!sameType(existing.decl.retType ?: Types.unit, m.retType ?: Types.unit) ||
                    !sameParamModifiers(existing.decl, m)
                ) {
                    throw SemaException("Conflicting signatures for method ${m.name} in $contextLabel", line)
                }
                if (ownerTrait != null && t === ownerTrait) {
                    if (m.params.any { it.defaultValue != null }) {
                        throw SemaException("An overriding trait method cannot specify default parameter values", line)
                    }
                    m.defaultSourceDecl = existing.decl.defaultSourceDecl ?: existing.decl
                    existing.decl = m
                    existing.originTrait = t
                    existing.defaultOrigin = if (!m.isAbstract) t else null
                    existing.hasConflict = false
                } else {
                    val isDescendant = existing.originTrait in t.ancestorTraits
                    val isAncestor = t in existing.originTrait.ancestorTraits
                    if (isDescendant) {
                        if (m.params.any { it.defaultValue != null }) {
                            throw SemaException("An overriding trait method cannot specify default parameter values", line)
                        }
                        m.defaultSourceDecl = existing.decl.defaultSourceDecl ?: existing.decl
                    } else if (!isAncestor) {
                        val existingSrc = existing.decl.defaultSourceDecl ?: existing.decl
                        val newSrc = m.defaultSourceDecl ?: m
                        val existingHasDefaults = existingSrc.params.any { it.defaultValue != null }
                        val newHasDefaults = newSrc.params.any { it.defaultValue != null }
                        if ((existingHasDefaults || newHasDefaults) && existingSrc !== newSrc) {
                            throw SemaException("Conflicting default parameter values for method ${m.name} in $contextLabel", line)
                        }
                    }
                    if (m.isAbstract) {
                        val defOrigin = existing.defaultOrigin
                        if (defOrigin != null) {
                            if (defOrigin in t.ancestorTraits) {
                                existing.decl = m
                                existing.originTrait = t
                                existing.defaultOrigin = null
                                existing.hasConflict = false
                            } else if (defOrigin !== t) {
                                existing.hasConflict = true
                            }
                        } else if (existing.originTrait in t.ancestorTraits) {
                            existing.originTrait = t
                        }
                    } else {
                        val defOrigin = existing.defaultOrigin
                        if (defOrigin == null && !existing.hasConflict) {
                            if (existing.originTrait in t.ancestorTraits) {
                                existing.decl = m
                                existing.originTrait = t
                                existing.defaultOrigin = t
                            } else {
                                existing.hasConflict = true
                            }
                        } else if (defOrigin != null && defOrigin !== t) {
                            if (defOrigin in t.ancestorTraits) {
                                existing.decl = m
                                existing.originTrait = t
                                existing.defaultOrigin = t
                                existing.hasConflict = false
                            } else {
                                existing.hasConflict = true
                            }
                        }
                    }
                }
            }
        }
        return slots
    }

    /**
     * Computes [TraitDecl.ancestorTraits], [TraitDecl.effectiveMethods], and
     * default conflict markers for [decl] in topological supertrait order,
     * rejecting inheritance cycles.
     */
    private fun computeTraitHierarchy(
        decl: TraitDecl,
        visiting: MutableSet<TraitDecl>,
        visited: MutableSet<TraitDecl>,
    ) {
        if (decl in visiting) {
            throw SemaException("Circular trait hierarchy involving ${decl.name}", decl.line)
        }
        if (decl in visited) return
        visiting += decl
        for (sup in decl.resolvedSuperTraits) {
            computeTraitHierarchy(sup, visiting, visited)
        }
        visiting -= decl
        visited += decl

        val ancestors = mutableListOf<TraitDecl>()
        val ancestorSet = java.util.Collections.newSetFromMap(IdentityHashMap<TraitDecl, Boolean>())
        for (sup in decl.resolvedSuperTraits) {
            for (a in sup.ancestorTraits) {
                if (ancestorSet.add(a)) ancestors += a
            }
            if (ancestorSet.add(sup)) ancestors += sup
        }
        decl.ancestorTraits = ancestors

        val slots = mergeTraitSlots(ancestors + decl, ownerTrait = decl, contextLabel = "trait ${decl.name}", line = decl.line)
        decl.effectiveMethods = slots.map { it.decl }
        decl.conflictedDefaultIndices = slots.withIndex()
            .filter { it.value.hasConflict }
            .map { it.index }
            .toSet()
    }

    /**
     * Validates the impls of one file and fills the program-wide
     * method table. Runs before any body is checked: a call resolves against
     * the table, wherever in the file order the callee is declared.
     */
    private fun prepareTraitsAndImpls(
        fileScope: FileScope,
        scopes: List<FileScope>,
        program: Ast.Program,
    ) {
        fileImports = fileScope.imports
        structTypes = structsByScope.getValue(fileScope)
        traitTypes = traitsByScope.getValue(fileScope)
        enumTypes = enumsByScope.getValue(fileScope)
        // Resolve every declaration's written type before any body is
        // checked, so a file that reads another file's global sees a trait
        // type, not a not-yet-retagged struct name. Locals are resolved when
        // their statement is checked.
        fileScope.globals.forEach { resolveType(it.type, it.line) }
        fileScope.functions.forEach { fn ->
            if (fn.typeParams.isNotEmpty()) return@forEach
            val canHaveView = fn.isInline && fn.fixedAddress == null && !fn.isExternal && !fn.isInterrupt
            fn.receiverType?.let { resolveType(it) }
            fn.params.forEach { resolveType(it.type, allowViewParams = canHaveView) }
            fn.retType?.let { resolveType(it, allowTupleReturn = true) }
        }
        fileScope.impls.forEach { impl ->
            impl.methods.forEach { method ->
                method.params.forEach { resolveType(it.type, allowViewParams = method.isInline) }
                method.retType?.let { resolveType(it) }
            }
        }

        val touchedStructs = mutableListOf<StructDecl>()
        fileScope.impls.forEach { impl ->
            val struct = structTypes[impl.structName]
                ?: throw SemaException("Unknown struct ${impl.structName} in impl", impl.line)
            val ownerFile = scopes.firstOrNull { scope ->
                scope.structs.any { it === struct }
            }
            if (ownerFile !== fileScope) {
                throw SemaException(
                    "impl for ${struct.name} must be in the same file as the struct",
                    impl.line,
                )
            }
            val seenDirect = mutableSetOf<String>()
            val directTraits = impl.traitNames.map { name ->
                if (!seenDirect.add(name)) {
                    throw SemaException("Duplicate trait $name in impl for ${struct.name}", impl.line)
                }
                traitTypes[name] ?: throw SemaException("Unknown trait $name", impl.line)
            }
            val allTraits = mutableListOf<TraitDecl>()
            val closureSet = java.util.Collections.newSetFromMap(IdentityHashMap<TraitDecl, Boolean>())
            for (t in directTraits) {
                for (a in t.ancestorTraits) {
                    if (closureSet.add(a)) allTraits += a
                }
                if (closureSet.add(t)) allTraits += t
            }
            if (allTraits.isNotEmpty()) {
                val implemented = implementedTraits.getOrPut(struct) {
                    java.util.Collections.newSetFromMap(
                        java.util.IdentityHashMap<TraitDecl, Boolean>(),
                    )
                }
                for (t in allTraits) {
                    if (!implemented.add(t)) {
                        throw SemaException(
                            "Duplicate impl of trait ${t.name} for ${struct.name}",
                            impl.line,
                        )
                    }
                }
            }
            impl.methods = effectiveMethods(impl, struct, directTraits, allTraits)
            impl.methods.forEach { method -> funOwners[method] = fileScope }
            if (directTraits.isNotEmpty()) {
                impl.methods.forEach { method ->
                    if (method.visibility != Visibility.PUBLIC) {
                        throw SemaException(
                            "Method '${method.name}' implements trait '${directTraits.first().name}' and must be public",
                            impl.line,
                        )
                    }
                }
            }
            for (t in allTraits) {
                val slots = t.effectiveMethods.map { tm ->
                    impl.methods.first { it.name == tm.name && sameParams(it, tm) }
                }
                vtableInfos += Ast.VTableInfo(
                    structName = struct.name,
                    traitName = t.name,
                    prefix = fileScope.mangledPrefix,
                    slots = slots,
                    superTraitNames = t.ancestorTraits.map { it.name },
                )
            }
            if (touchedStructs.none { it === struct }) touchedStructs += struct
            val table = methodsByStruct.getOrPut(struct) { LinkedHashMap() }
            impl.methods.forEach { method ->
                checkMethodSignature(method, struct)
                if (struct.fields.any { it.name == method.name }) {
                    throw SemaException(
                        "Method ${method.name} collides with a field of ${struct.name}",
                        impl.line,
                    )
                }
                val overloads = table.getOrPut(method.name) { mutableListOf() }
                if (directTraits.isEmpty() && overloads.any { it.isInherent && sameParams(it.decl, method) }) {
                    throw SemaException(
                        "Duplicate method ${method.name} in struct ${struct.name}",
                        impl.line,
                    )
                }
                val binding = MethodBinding(
                    owner = struct.name,
                    name = method.name,
                    decl = method,
                    prefix = fileScope.mangledPrefix,
                    traitNames = directTraits.map { it.name },
                )
                if (binding.name == "drop" && binding.decl.params.isEmpty() &&
                    allTraits.any { it.name == "Drop" }
                ) {
                    dropMethods.add(binding.decl)
                }
                overloads += binding
                methodBindings += binding
            }
        }
        // Assign disambiguated trait qualifiers only when two or more impls on
        // the same struct define the same (name, paramTypes) signature.
        for (struct in touchedStructs) {
            val table = methodsByStruct[struct] ?: continue
            for ((_, overloads) in table) {
                for (bucket in groupBindingsByParams(overloads)) {
                    if (bucket.size > 1) {
                        for (b in bucket) {
                            if (!b.isInherent) {
                                b.decl.mangledTraitQualifier = b.traitNames.joinToString("_")
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Rejects recursive ownership, computes which structs contain owners, and
     * resolves the cleanup of every owner field / owner-array field.
     */
    private fun checkStructOwnership(scopes: List<FileScope>) {
        val all = scopes.flatMap { it.structs }
        fun lookupFor(decl: StructDecl): (String) -> StructDecl? {
            val scope = structScopes[decl]
            val map = scope?.let { structsByScope[it] } ?: structTypes
            return { name -> map[name] }
        }
        fun referenced(type: WolinType, lookup: (String) -> StructDecl?, label: String): List<Pair<StructDecl, String>> = when (type.kind) {
            TypeKind.STRUCT -> listOfNotNull(type.structName?.let(lookup)).map { it to label }
            TypeKind.OWN, TypeKind.REU_OWN -> type.elementType?.let { referenced(it, lookup, "own") } ?: emptyList()
            TypeKind.RC -> type.elementType?.let { referenced(it, lookup, "Rc") } ?: emptyList()
            TypeKind.ARRAY -> type.elementType?.let { referenced(it, lookup, label) } ?: emptyList()
            else -> emptyList()
        }
        val state = IdentityHashMap<StructDecl, Int>()
        fun visit(decl: StructDecl, via: String) {
            when (state[decl]) {
                1 -> throw SemaException("Struct ${decl.name} contains itself through $via")
                2 -> return
            }
            state[decl] = 1
            val lookup = lookupFor(decl)
            decl.fields.forEach { field ->
                referenced(field.type, lookup, via).forEach { (child, label) -> visit(child, label) }
            }
            state[decl] = 2
        }
        all.forEach { visit(it, "own") }

        val ownerMemo = IdentityHashMap<StructDecl, Boolean>()
        fun hasOwners(decl: StructDecl): Boolean {
            ownerMemo[decl]?.let { return it }
            val lookup = lookupFor(decl)
            val result = decl.fields.any { field ->
                when (field.type.kind) {
                    TypeKind.OWN, TypeKind.REU_OWN, TypeKind.RC -> true
                    TypeKind.ARRAY -> when (field.type.elementType?.kind) {
                        TypeKind.OWN, TypeKind.REU_OWN, TypeKind.RC -> true
                        TypeKind.STRUCT -> lookup(field.type.elementType?.structName ?: "")?.let(::hasOwners) == true
                        else -> false
                    }
                    TypeKind.STRUCT -> lookup(field.type.structName ?: "")?.let(::hasOwners) == true
                    else -> false
                }
            }
            ownerMemo[decl] = result
            return result
        }
        all.forEach { it.hasOwners = hasOwners(it) }

        val savedFile = currentFile
        val savedPackage = currentPackage
        val savedImports = fileImports
        val savedStructs = structTypes
        val savedTraits = traitTypes
        val savedEnums = enumTypes
        val savedScope = scope
        try {
            for (fileScope in scopes) {
                currentFile = fileScope
                currentPackage = fileScope.packageName
                fileImports = fileScope.imports
                structTypes = structsByScope.getValue(fileScope)
                traitTypes = traitsByScope.getValue(fileScope)
                enumTypes = enumsByScope.getValue(fileScope)
                scope = fileGlobalsScopes.getValue(fileScope)
                fileScope.structs.forEach { decl ->
                    decl.fields.forEach { field ->
                        if (decl.isVolatile && decl.hasOwners) {
                            val hasRc = decl.fields.any { typeHoldsRc(it.type) }
                            val hasOwn = decl.fields.any { typeHoldsOwn(it.type) }
                            if (hasRc && !hasOwn) {
                                throw SemaException("Rc<T> is not allowed in volatile storage", field.line)
                            }
                            throw SemaException("own T is not allowed in volatile storage", field.line)
                        }
                        if (field.isVolatile && typeHoldsReuOwn(field.type)) {
                            throw SemaException(
                                "reuOwn T is only allowed as a local variable, parameter, or return type",
                                field.line,
                            )
                        }
                        if (field.isVolatile && typeHoldsRc(field.type) && !typeHoldsOwn(field.type)) {
                            throw SemaException("Rc<T> is not allowed in volatile storage", field.line)
                        }
                        if (field.isVolatile && typeHoldsOwn(field.type)) {
                            throw SemaException("own T is not allowed in volatile storage", field.line)
                        }
                        val ownerElement = when {
                            field.type.kind == TypeKind.OWN || field.type.kind == TypeKind.RC -> field.type
                            field.type.kind == TypeKind.ARRAY &&
                                (field.type.elementType?.kind == TypeKind.OWN || field.type.elementType?.kind == TypeKind.RC) ->
                                field.type.elementType
                            else -> null
                        }
                        if (ownerElement != null) {
                            field.ownCleanup = ownCleanupFor(ownerElement, field.line)
                        }
                    }
                }
            }
        } finally {
            currentFile = savedFile
            currentPackage = savedPackage
            fileImports = savedImports
            structTypes = savedStructs
            traitTypes = savedTraits
            enumTypes = savedEnums
            scope = savedScope
        }
    }

    /** Rejects a trait declaration whose methods cannot be implemented statically. */
    private fun checkTraitDecl(decl: TraitDecl) {
        if (decl.name in BUILTIN_TYPE_NAMES || decl.name == "CPU") {
            throw SemaException("Trait name ${decl.name} is reserved", decl.line)
        }
        val seen = mutableListOf<FunDecl>()
        for (method in decl.methods) {
            if (method.visibility != Visibility.PUBLIC) {
                throw SemaException("Trait methods are always public", decl.line)
            }
            checkMethodSignature(method, null)
            if (seen.any { it.name == method.name && sameParams(it, method) }) {
                throw SemaException("Duplicate method ${method.name} in trait ${decl.name}", decl.line)
            }
            seen += method
            // The return type is resolved by now: `resolveType` inside
            // `checkMethodSignature` gave it its trait name. A method may
            // return a trait, but not the trait it belongs to — that would
            // need a trait value of the trait being returned.
            val ret = method.retType
            if (ret?.kind == TypeKind.TRAIT && ret.traitName == decl.name) {
                throw SemaException(
                    "Trait ${decl.name} method ${method.name} cannot return its own trait",
                    decl.line,
                )
            }
        }
    }

    /** A method signature must fit the receiver-plus-scalars call ABI. */
    private fun checkMethodSignature(method: FunDecl, struct: StructDecl?) {
        if (method.fixedAddress != null) {
            throw SemaException("Method ${method.name} cannot have a fixed address")
        }
        if (method.isInterrupt) {
            throw SemaException("Method ${method.name} cannot be an interrupt handler")
        }
        if (method.isNaked) {
            throw SemaException("Method ${method.name} cannot be naked")
        }
        if (method.isExternal) {
            throw SemaException("Method ${method.name} cannot be external")
        }
        if (method.isInline && method.isNoinline) {
            throw SemaException("Method ${method.name} cannot be both inline and noinline")
        }
        if (method.isAbstract && (method.isInline || method.isNoinline)) {
            throw SemaException("Abstract method ${method.name} cannot be inline or noinline")
        }
        method.params.forEach { param ->
            resolveType(param.type, allowViewParams = method.isInline)
            rejectOwningArraySignature(param.type)
            validateOwnFunctionType(param.type, allow = method.isInline)
            validateParamModifiers(param, allowOutNonStruct = false)
            if (param.location is DynamicAddress) {
                throw SemaException("Dynamic address is only allowed on local declarations")
            }
            if (param.location != null) {
                throw SemaException("Method ${method.name} takes no register parameter ${param.name}")
            }
        }
        method.retType?.let { ret ->
            resolveType(ret)
            rejectOwningArraySignature(ret)
            validateOwnFunctionType(ret, allow = false)
            if (ret.isSlice) {
                throw SemaException("Unsized array type $ret can only be a parameter or local view")
            }
            if (method.retLocation is DynamicAddress) {
                throw SemaException("Dynamic address is only allowed on local declarations")
            }
            if (ret.kind == TypeKind.STRUCT && !isValueStruct(ret)) {
                throw SemaException("A struct value is not first class: return type")
            }
        }
        if (struct != null && method.isAbstract) {
            throw SemaException("Method ${method.name} in impl for ${struct.name} needs a body")
        }
    }

    /**
     * The methods an impl actually provides: its own methods for an inherent
     * impl, or the merged methods of all implemented traits — an override
     * where present, the default body otherwise — for a trait impl.
     */
    private fun effectiveMethods(
        impl: ImplDecl,
        struct: StructDecl,
        directTraits: List<TraitDecl>,
        allTraits: List<TraitDecl>,
    ): List<FunDecl> {
        val ownSeen = mutableListOf<FunDecl>()
        impl.methods.forEach { method ->
            if (ownSeen.any { it.name == method.name && sameParams(it, method) }) {
                throw SemaException("Duplicate method ${method.name} in struct ${struct.name}", impl.line)
            }
            ownSeen += method
        }
        if (directTraits.isEmpty()) {
            return impl.methods.map { it.copy(owner = struct.name, traitName = null) }
        }
        val slots = mergeTraitSlots(
            allTraits,
            ownerTrait = null,
            contextLabel = "impl for ${struct.name}",
            line = impl.line,
        )
        val singlePlainTrait = directTraits.singleOrNull()?.takeIf { it.ancestorTraits.isEmpty() }
        for (own in impl.methods) {
            val sameName = slots.filter { it.decl.name == own.name }
            if (sameName.isEmpty()) {
                val msg = if (singlePlainTrait != null) {
                    "Trait ${singlePlainTrait.name} does not declare method ${own.name}"
                } else {
                    "Impl for ${struct.name} does not declare method ${own.name} in any implemented trait"
                }
                throw SemaException(msg, impl.line)
            }
            val matched = sameName.firstOrNull { sameParams(it.decl, own) }
                ?: if (singlePlainTrait != null && sameName.size == 1) {
                    throw SemaException(
                        "Method ${own.name} does not match trait ${singlePlainTrait.name}: " +
                            "expected ${signatureText(sameName.single().decl)}, got ${signatureText(own)}",
                        impl.line,
                    )
                } else {
                    val label = singlePlainTrait?.name ?: directTraits.joinToString(", ") { it.name }
                    throw SemaException(
                        "Trait $label does not declare method ${signatureText(own)}",
                        impl.line,
                    )
                }
            if (!sameType(matched.decl.retType ?: Types.unit, own.retType ?: Types.unit) ||
                !sameParamModifiers(matched.decl, own)
            ) {
                throw SemaException(
                    "Method ${own.name} does not match trait ${matched.originTrait.name}: " +
                        "expected ${signatureText(matched.decl)}, got ${signatureText(own)}",
                    impl.line,
                )
            }
        }
        val effective = mutableListOf<FunDecl>()
        for (slot in slots) {
            val tm = slot.decl
            val own = impl.methods.firstOrNull { it.name == tm.name && sameParams(it, tm) }
            val qualifierTrait = directTraits.singleOrNull()?.name ?: slot.originTrait.name
            if (own == null) {
                if (slot.hasConflict) {
                    throw SemaException(
                        "Impl of trait ${slot.originTrait.name} for ${struct.name} has conflicting default for method ${tm.name}",
                        impl.line,
                    )
                }
                if (tm.isAbstract) {
                    throw SemaException(
                        "Impl of trait ${slot.originTrait.name} for ${struct.name} is missing method ${tm.name}",
                        impl.line,
                    )
                }
                val copied = tm.copy(
                    body = copyBody(tm.body),
                    isAbstract = false,
                    owner = struct.name,
                    traitName = qualifierTrait,
                )
                copied.defaultSourceDecl = tm.defaultSourceDecl ?: tm
                copied.inheritedDefaultSource = tm
                copied.inheritedDefaultTrait = slot.defaultOrigin ?: slot.originTrait
                effective += copied
            } else {
                if (own.params.any { it.defaultValue != null }) {
                    throw SemaException(
                        "An overriding trait impl method cannot specify default parameter values",
                        impl.line,
                    )
                }
                val copied = own.copy(owner = struct.name, traitName = qualifierTrait)
                copied.defaultSourceDecl = tm.defaultSourceDecl ?: tm
                effective += copied
            }
        }
        return effective
    }

    private fun sameParams(a: FunDecl, b: FunDecl): Boolean =
        a.typeParams.size == b.typeParams.size &&
            a.params.size == b.params.size &&
            a.params.zip(b.params).all { (x, y) -> sameType(x.type, y.type) && x.isView == y.isView }

    /** Validates `var` / `out` parameter modifiers against [param]'s resolved type. */
    private fun validateParamModifiers(param: Param, allowOutNonStruct: Boolean) {
        if (param.isView) {
            if (param.isOut) {
                throw SemaException("A borrowed view parameter cannot be out")
            }
            if (param.defaultValue != null) {
                throw SemaException("Borrowed view parameter ${param.name} cannot have a default value")
            }
            when (param.type.kind) {
                TypeKind.UNIT, TypeKind.STRING, TypeKind.TRAIT, TypeKind.FUNCTION,
                TypeKind.OWN, TypeKind.REU_OWN, TypeKind.RC ->
                    throw SemaException("A borrowed view parameter cannot have type ${param.type}")
                else -> Unit
            }
            return
        }
        if (allowOutNonStruct) {
            if (param.isVar) {
                throw SemaException("var parameter is not supported on fixed-address functions")
            }
        } else {
            if (param.isVar && param.isOut) {
                throw SemaException("A parameter cannot be both var and out")
            }
            if (param.isVar && param.type.kind != TypeKind.STRUCT && !param.type.isSlice && !isScalarConstType(param.type)) {
                throw SemaException("var parameter is only supported for scalar, struct, and unsized array types")
            }
            if (param.isOut && param.type.kind != TypeKind.STRUCT && !isScalarConstType(param.type)) {
                throw SemaException("out parameter is only supported for scalar and struct types")
            }
        }
        if (param.isVolatile && !param.type.isSlice) {
            throw SemaException("volatile parameter is only supported for unsized array types")
        }
        if (param.defaultValue != null) {
            if (param.isOut) {
                throw SemaException("out parameter ${param.name} cannot have a default value")
            }
            if (param.isVar) {
                throw SemaException("var parameter ${param.name} cannot have a default value")
            }
        }
    }

    /** Groups struct [MethodBinding]s into buckets sharing the same `(name, paramTypes)`. */
    private fun groupBindingsByParams(bindings: List<MethodBinding>): List<List<MethodBinding>> {
        val buckets = mutableListOf<MutableList<MethodBinding>>()
        for (binding in bindings) {
            val bucket = buckets.firstOrNull { sameParams(it.first().decl, binding.decl) }
            if (bucket != null) bucket += binding else buckets += mutableListOf(binding)
        }
        return buckets
    }

    /** Whether [a] and [b] share the same parameter mutability and volatility modifiers. */
    private fun sameParamModifiers(a: FunDecl, b: FunDecl): Boolean =
        a.params.size == b.params.size &&
            a.params.zip(b.params).all { (x, y) ->
                x.isVar == y.isVar && x.isOut == y.isOut && x.isView == y.isView && x.isVolatile == y.isVolatile
            }

    // ---- constant and enum resolution ------------------------------------

    private fun prepareConstantsAndEnums(scopes: List<FileScope>) {
        scopes.forEach { fileScope ->
            fileScope.enums.forEach { decl -> ensureNamedEnumResolved(decl) }
            fileScope.globals.forEach { global ->
                if (global.isConst || global.enumDecl != null) {
                    ensureConstGlobalResolved(global, fileScope)
                }
            }
        }
    }

    private fun <T> withConstantScope(fileScope: FileScope, blockScope: Scope = constBaseScope(fileScope), block: () -> T): T {
        val savedScope = scope
        val savedImports = fileImports
        val savedStructs = structTypes
        val savedTraits = traitTypes
        val savedEnums = enumTypes
        val savedResolving = resolvingConstantsScope
        val savedFile = currentFile
        scope = blockScope
        fileImports = fileScope.imports
        structTypes = structsByScope.getValue(fileScope)
        traitTypes = traitsByScope.getValue(fileScope)
        enumTypes = enumsByScope.getValue(fileScope)
        currentFile = fileScope
        resolvingConstantsScope = fileScope
        return try {
            block()
        } finally {
            scope = savedScope
            fileImports = savedImports
            structTypes = savedStructs
            traitTypes = savedTraits
            enumTypes = savedEnums
            currentFile = savedFile
            resolvingConstantsScope = savedResolving
        }
    }

    private fun constBaseScope(fileScope: FileScope): Scope {
        val s = Scope()
        val prog = program
        structsByScope.getValue(fileScope).values.forEach { s.declare(it.name, Symbol.StructSymbol(it)) }
        enumsByScope.getValue(fileScope).values.forEach { s.declare(it.name!!, Symbol.EnumSymbol(it)) }
        fileScope.functions.filter { it.receiverType == null }.forEach { fn ->
            registerFunction(s, fn, fileScope.mangledPrefix)
        }
        if (prog != null) {
            prog.files.filter { it.packageName == fileScope.packageName && it !== fileScope }
                .forEach { other ->
                    other.functions
                        .filter { it.receiverType == null && isVisibleFrom(it.visibility, other, fileScope) }
                        .forEach { fn -> registerFunction(s, fn, other.mangledPrefix) }
                }
            fileScope.imports.forEach { import ->
                if (!import.path.endsWith(".*")) {
                    val imported = import.path.substringAfterLast('.')
                    if (imported.isNotEmpty() && imported != import.path) {
                        importResolver.resolveFunctions(imported, listOf(import), prog, fileScope)
                            .forEach { registerFunction(s, it.decl, it.prefix) }
                        importResolver.resolveStruct(imported, listOf(import), prog, fileScope)
                            ?.let { s.declare(imported, it) }
                        importResolver.resolveEnum(imported, listOf(import), prog, fileScope)
                            ?.let { s.declare(imported, it) }
                    }
                }
            }
        }
        return s
    }

    private fun dataSymbolFor(global: GlobalDecl, prefix: String): Symbol.DataSymbol = Symbol.DataSymbol(
        type = global.type,
        location = global.location,
        init = global.init,
        isVal = global.isVal,
        prefix = prefix,
        enumValue = global.enumValue,
        constValue = global.constValue.takeIf { global.isConst },
        isConst = global.isConst,
        isVolatile = global.isVolatile,
    )

    private fun findVisibleGlobal(name: String, fileScope: FileScope): Pair<GlobalDecl, FileScope>? {
        fileScope.globals.firstOrNull { it.name == name }?.let { return it to fileScope }
        val prog = program ?: return null
        prog.files.filter { it.packageName == fileScope.packageName && it !== fileScope }.forEach { other ->
            other.globals.firstOrNull {
                it.name == name && isVisibleFrom(it.visibility, other, fileScope)
            }?.let { return it to other }
        }
        for (import in fileScope.imports) {
            val path = import.path
            if (path.endsWith(".*")) {
                val pkg = path.removeSuffix(".*")
                prog.files.filter { it.packageName == pkg }.forEach { other ->
                    other.globals.firstOrNull {
                        it.name == name && isVisibleFrom(it.visibility, other, fileScope)
                    }?.let { return it to other }
                }
            } else {
                val sep = path.lastIndexOf('.')
                if (sep >= 0 && path.substring(sep + 1) == name) {
                    val pkg = path.substring(0, sep)
                    prog.files.filter { it.packageName == pkg }.forEach { other ->
                        other.globals.firstOrNull {
                            it.name == name && isVisibleFrom(it.visibility, other, fileScope)
                        }?.let { return it to other }
                    }
                }
            }
        }
        return null
    }

    private fun ensureNamedEnumResolved(decl: EnumDecl) {
        if (decl in resolvedEnums) return
        if (!visitingEnums.add(decl)) {
            throw SemaException("Circular constant dependency involving ${decl.name}", decl.line)
        }
        val ownerScope = enumOwners[decl] ?: singleFileScope(program!!)
        val resolvedSet = resolvedEnumEntries.getOrPut(decl) {
            java.util.Collections.newSetFromMap(IdentityHashMap<EnumEntry, Boolean>())
        }
        val savedEnum = currentResolvingEnum
        currentResolvingEnum = decl
        try {
            val baseScope = constBaseScope(ownerScope)
            val entryScope = baseScope.child()
            withConstantScope(ownerScope, entryScope) {
                var next = 0L
                for (entry in decl.entries) {
                    val value = evaluateEnumEntry(entry, decl.type, entry.line)
                        ?: run {
                            if (!fits(next, decl.type)) {
                                throw SemaException("Enum value out of range", entry.line)
                            }
                            next
                        }
                    entry.value = value
                    resolvedSet += entry
                    entryScope.declare(
                        entry.name,
                        Symbol.DataSymbol(
                            type = decl.type,
                            location = null,
                            init = IntLit(value, decl.type),
                            isVal = true,
                            enumValue = value,
                            constValue = ConstValue.IntValue(value, decl.type),
                            isConst = false,
                        ),
                    )
                    next = value + 1L
                }
            }
            resolvedEnums += decl
        } finally {
            currentResolvingEnum = savedEnum
            visitingEnums.remove(decl)
        }
    }

    private fun ensureAnonymousEnumResolved(decl: EnumDecl, fileScope: FileScope) {
        val globalsForEnum = fileScope.globals.filter { it.enumDecl === decl }
        if (globalsForEnum.isEmpty()) return
        if (globalsForEnum.all { it in resolvedConstGlobals }) return
        if (globalsForEnum.any { it in visitingGlobals }) {
            val culprit = globalsForEnum.first { it in visitingGlobals }
            throw SemaException("Circular constant dependency involving ${culprit.name}", culprit.line)
        }
        val baseScope = constBaseScope(fileScope)
        withConstantScope(fileScope, baseScope) {
            var next = 0L
            for (global in globalsForEnum) {
                val entry = global.enumEntry!!
                if (!visitingGlobals.add(global)) {
                    throw SemaException("Circular constant dependency involving ${global.name}", global.line)
                }
                try {
                    val index = fileScope.globals.indexOf(global)
                    if (entry.init != null) {
                        val laterNames = fileScope.globals.drop(index + 1).map { it.name }.toSet()
                        varRefs(entry.init).firstOrNull { it.name in laterNames }?.let {
                            throw SemaException("initialiser references a global that is not yet initialised")
                        }
                    }
                    val value = evaluateEnumEntry(entry, decl.type, global.line)
                        ?: run {
                            if (!fits(next, decl.type)) {
                                throw SemaException("Enum value out of range", global.line)
                            }
                            next
                        }
                    entry.value = value
                    global.enumValue = value
                    global.type = decl.type
                    global.init = IntLit(value, decl.type)
                    global.constValue = ConstValue.IntValue(value, decl.type)
                    resolvedConstGlobals += global
                    next = value + 1L
                } finally {
                    visitingGlobals.remove(global)
                }
            }
        }
    }

    private fun evaluateEnumEntry(entry: EnumEntry, enumType: WolinType, line: Int?): Long? {
        val init = entry.init ?: return null
        if (isContextualIntLiteral(init)) {
            if (!fits(literalValue(init), enumType)) {
                throw SemaException("Enum value out of range", line)
            }
        }
        val initType = checkExpr(init, enumType)
        if (!sameType(initType, enumType)) {
            throw SemaException("Enum value must have type $enumType, not $initType", line)
        }
        if (!isConstantExpr(init)) {
            throw SemaException("Enum value must be a constant expression", line)
        }
        val folded = ConstFolder.fold(init, constMapForExpr(init), emptyMap()) as? ConstValue.IntValue
            ?: throw SemaException("Enum value must be a constant expression", line)
        val value = ConstOps.signedOrUnsigned(folded)
        if (!fits(value, enumType)) {
            throw SemaException("Enum value out of range", line)
        }
        return value
    }

    private fun ensureConstGlobalResolved(global: GlobalDecl, fileScope: FileScope) {
        if (global in resolvedConstGlobals) return
        if (global.enumDecl != null) {
            ensureAnonymousEnumResolved(global.enumDecl, fileScope)
            return
        }
        if (!global.isConst) return
        if (!visitingGlobals.add(global)) {
            throw SemaException("Circular constant dependency involving ${global.name}", global.line)
        }
        try {
            withConstantScope(fileScope) {
                val index = fileScope.globals.indexOf(global)
                if (global.init != null) {
                    val laterNames = fileScope.globals.drop(index + 1).map { it.name }.toSet()
                    varRefs(global.init!!).firstOrNull { it.name in laterNames }?.let {
                        throw SemaException("initialiser references a global that is not yet initialised")
                    }
                }
                val declared = global.declaredType
                declared?.let { resolveType(it, global.line) }
                if (declared?.kind == TypeKind.ARRAY) {
                    resolveConstArrayGlobal(global, declared)
                } else {
                    resolveConstScalarGlobal(global, declared)
                }
                resolvedConstGlobals += global
            }
        } finally {
            visitingGlobals.remove(global)
        }
    }

    private fun resolveConstArrayGlobal(global: GlobalDecl, declared: WolinType) {
        val elem = declared.elementType
        if (elem == null || !(isScalarConstType(elem) || elem.kind == TypeKind.STRING || elem.kind == TypeKind.STRUCT)) {
            throw SemaException("A const array must have a scalar, string, or struct element type", global.line)
        }
        if (global.location is DynamicAddress) {
            throw SemaException("Dynamic address is only allowed on local declarations", global.line)
        }
        val init = global.init
            ?: throw SemaException("A const array must have an initialiser", global.line)
        if (elem.kind == TypeKind.STRING || elem.kind == TypeKind.STRUCT) {
            if (init !is Ast.ArrayLiteral) {
                throw SemaException(
                    if (elem.kind == TypeKind.STRING) "A const string array initialiser must be a list"
                    else "A const struct array initialiser must be a list",
                    global.line,
                )
            }
            if (global.section == ".reu_rodata" &&
                (elem.kind == TypeKind.STRING ||
                    (elem.kind == TypeKind.STRUCT && structContainsString(elem)))
            ) {
                throw SemaException("Pointer-bearing const table cannot live in .reu_rodata", global.line)
            }
            if (elem.kind == TypeKind.STRUCT) {
                val decl = structDeclOf(elem) ?: throw SemaException("Unknown struct $elem", global.line)
                ensureStructDefaultsResolved(decl)
                val checked = checkArrayInit(init, declared)
                global.init = normalizeConstStructArray(checked, decl, global.line)
            } else {
                global.init = checkArrayInit(init, declared)
            }
        } else {
            when (init) {
                is Ast.ArrayLiteral -> global.init = checkArrayInit(init, declared)
                is StringLit -> global.init = checkArrayInit(init, declared)
                is FunctionLit -> checkArrayGenerator(init, declared, global.line)
                else -> throw SemaException(
                    "A const array initialiser must be a list, string, or generator",
                    global.line,
                )
            }
        }
        global.type = declared
        resolveType(declared, global.line)
        validateArrayType(declared, global.location, global.name, global.line)
        rejectCpuRegisterVariable(
            global.name, global.location, declared, global.line,
            isVal = global.isVal, isLocal = false, hasInit = true,
        )
        rejectTraitFieldAtFixedAddress(global.name, global.location, declared, global.line)
        val constMap = constMapForExpr(global.init!!)
        if (global.init is FunctionLit) {
            global.constValue = ConstEvaluator.evaluateArray(global.init as FunctionLit, declared, constMap)
        } else {
            global.constValue = ConstFolder.fold(global.init!!, constMap, emptyMap())
                ?: throw SemaException("global initialiser must be a constant expression")
        }
    }

    private fun structContainsString(type: WolinType, seen: MutableSet<String> = mutableSetOf()): Boolean {
        val name = type.structName ?: return false
        if (!seen.add(name)) return false
        val decl = structTypes[name] ?: return false
        return decl.fields.any { field ->
            field.type.kind == TypeKind.STRING ||
                (field.type.kind == TypeKind.STRUCT && structContainsString(field.type, seen))
        }
    }

    /** Resolve field defaults for a struct referenced by a const table, once per field. */
    private fun ensureStructDefaultsResolved(decl: StructDecl) {
        val owner = structScopes[decl] ?: return
        val checked = checkedFieldInitialisers.getOrPut(decl) {
            java.util.Collections.newSetFromMap(IdentityHashMap<GlobalDecl, Boolean>())
        }
        withConstantScope(owner) {
            for (field in decl.fields) {
                if (!checked.add(field)) continue
                checkFieldInitialiser(field, field.type)
            }
        }
    }

    private fun normalizeConstStructArray(init: Expr, decl: StructDecl, line: Int?): Expr {
        val outer = init as? Ast.ArrayLiteral
            ?: throw SemaException("Struct array initialiser must be a list", line)
        return Ast.ArrayLiteral(
            outer.elements.map { element ->
                val values = (element as? Ast.ArrayLiteral)?.elements
                    ?: throw SemaException("Struct array initialiser element must be a field list", line)
                Ast.ArrayLiteral(normalizeConstStructFields(values, decl, line), Types.unit)
            },
            init.type,
        )
    }

    private fun normalizeConstStructFields(values: List<Expr>, decl: StructDecl, line: Int?): List<Expr> =
        decl.fields.mapIndexed { index, field ->
            val explicit = values.getOrNull(index)
            when (field.type.kind) {
                TypeKind.ARRAY, TypeKind.TRAIT, TypeKind.FUNCTION, TypeKind.OWN, TypeKind.RC, TypeKind.REU_OWN ->
                    throw SemaException(
                        "Const struct table field ${field.name} has unsupported type ${field.type}",
                        line,
                    )
                TypeKind.STRUCT -> {
                    val nested = structDeclOf(field.type)
                        ?: throw SemaException("Unknown struct field type ${field.type}", line)
                    ensureStructDefaultsResolved(nested)
                    val nestedValues = when (explicit) {
                        null -> emptyList()
                        is Ast.ArrayLiteral -> explicit.elements
                        else -> throw SemaException("Struct field ${field.name} must be a field list", line)
                    }
                    Ast.ArrayLiteral(normalizeConstStructFields(nestedValues, nested, line), Types.unit)
                }
                TypeKind.STRING -> explicit ?: run {
                    field.init?.let { return@mapIndexed it }
                    NullLit(Types.unit)
                }
                else -> explicit ?: run {
                    field.init?.let { return@mapIndexed it }
                    when (field.type.kind) {
                        TypeKind.FLOAT -> RealLit(0.0, field.type)
                        TypeKind.BOOL -> BoolLit(false, field.type)
                        else -> IntLit(0, field.type)
                    }
                }
            }
        }

    private fun resolveConstScalarGlobal(global: GlobalDecl, declared: WolinType?) {
        if (!global.isVal) throw SemaException("A const declaration must be a val", global.line)
        if (global.location != null) {
            throw SemaException("A const declaration cannot have a fixed address", global.line)
        }
        if (declared != null && !isScalarConstType(declared)) {
            throw SemaException("A const declaration must have a scalar type", global.line)
        }
        val init = global.init
            ?: throw SemaException("A const declaration must be initialised with a constant expression", global.line)
        if (declared?.kind == TypeKind.FLOAT && (isContextualIntLiteral(init) || init is CharLit)) {
            throw SemaException("A const declaration's type must match its value", global.line)
        }
        val initType = checkExpr(init, declared)
        if (declared != null && !sameType(initType, declared)) {
            throw SemaException("A const declaration's type must match its value", global.line)
        }
        val type = declared ?: initType
        if (!isScalarConstType(type)) {
            throw SemaException("A const declaration must have a scalar type", global.line)
        }
        if (!isConstantExpr(init)) {
            throw SemaException("A const declaration must be initialised with a constant expression", global.line)
        }
        val folded = ConstFolder.fold(init, constMapForExpr(init), emptyMap())
            ?: throw SemaException("A const declaration must be initialised with a constant expression", global.line)
        if (folded !is ConstValue.IntValue && folded !is ConstValue.BoolValue && folded !is ConstValue.FloatValue) {
            throw SemaException("A const declaration must be initialised with a constant expression", global.line)
        }
        global.type = type
        global.constValue = folded
    }

    private fun checkLocalConst(stmt: LocalDecl) {
        if (!stmt.isVal) throw SemaException("A const declaration must be a val", stmt.line)
        if (stmt.location != null) {
            throw SemaException("A const declaration cannot have a fixed address", stmt.line)
        }
        val declared = stmt.declaredType
        declared?.let { resolveType(it, stmt.line) }
        if (declared != null && !isScalarConstType(declared)) {
            throw SemaException("A const declaration must have a scalar type", stmt.line)
        }
        val init = stmt.init
            ?: throw SemaException("A const declaration must be initialised with a constant expression", stmt.line)
        if (declared?.kind == TypeKind.FLOAT && (isContextualIntLiteral(init) || init is CharLit)) {
            throw SemaException("A const declaration's type must match its value", stmt.line)
        }
        val initType = checkExpr(init, declared)
        if (declared != null && !sameType(initType, declared)) {
            throw SemaException("A const declaration's type must match its value", stmt.line)
        }
        val type = declared ?: initType
        if (!isScalarConstType(type)) {
            throw SemaException("A const declaration must have a scalar type", stmt.line)
        }
        if (!isConstantExpr(init)) {
            throw SemaException("A const declaration must be initialised with a constant expression", stmt.line)
        }
        val folded = ConstFolder.fold(init, constMapForExpr(init), emptyMap())
            ?: throw SemaException("A const declaration must be initialised with a constant expression", stmt.line)
        if (folded !is ConstValue.IntValue && folded !is ConstValue.BoolValue && folded !is ConstValue.FloatValue) {
            throw SemaException("A const declaration must be initialised with a constant expression", stmt.line)
        }
        stmt.type = type
        stmt.constValue = folded
        scope.declare(
            stmt.name,
            Symbol.DataSymbol(
                type, stmt.location, stmt.init, stmt.isVal,
                constValue = folded,
                isConst = true,
                isVolatile = stmt.isVolatile,
            ),
        )
    }

    private fun isConstantExpr(expr: Expr): Boolean = when (expr) {
        is IntLit, is RealLit, is BoolLit, is CharLit -> true
        is VarRef -> {
            val sym = resolved[expr] as? Symbol.DataSymbol
            sym != null && (sym.isConst || sym.enumValue != null)
        }
        is MemberAccess -> expr.enumValue != null ||
            (expr.owner == null && (expr.name == "lo" || expr.name == "hi") && isConstantExpr(expr.receiver))
        is UnaryOp -> expr.op in setOf("+", "-", "!", "~") && isConstantExpr(expr.operand)
        is BinaryOp -> isConstantExpr(expr.left) && isConstantExpr(expr.right)
        is IsCheck, is AsCast -> false
        is Convert -> isConstantExpr(expr.value)
        is RotateExpr -> isConstantExpr(expr.value) && (expr.count == null || isConstantExpr(expr.count))
        is JoinWordsExpr -> isConstantExpr(expr.hi) && isConstantExpr(expr.lo)
        is SizeOfExpr -> true
        is ArrayAccess -> isConstantExpr(expr.array) && isConstantExpr(expr.index)
        else -> false
    }

    private fun constMapForExpr(expr: Expr): Map<String, ConstValue> {
        val map = LinkedHashMap<String, ConstValue>()
        for (ref in varRefs(expr)) {
            val sym = resolved[ref] as? Symbol.DataSymbol ?: continue
            val value = when {
                sym.isConst && sym.constValue != null -> sym.constValue
                sym.enumValue != null -> ConstValue.IntValue(sym.enumValue, sym.type)
                else -> null
            }
            if (value != null) map[ref.name] = value
        }
        return map
    }

    private fun sameSignature(a: FunDecl, b: FunDecl): Boolean =
        sameParams(a, b) &&
            sameType(a.retType ?: Types.unit, b.retType ?: Types.unit)

    private fun signatureText(method: FunDecl): String {
        val recv = method.receiverType?.let { "$it." } ?: ""
        return "fun $recv${method.name}(${method.params.joinToString(", ") { "${it.name}: ${it.type}" }})" +
            (method.retType?.let { ": $it" } ?: "")
    }


    /**
     * Resolves a named type against the visible declarations, retagging a
     * trait name to [TypeKind.TRAIT] in place. Rejects a name no visible
     * declaration provides.
     */
    private fun resolveType(
        type: WolinType,
        line: Int? = null,
        allowViewParams: Boolean = false,
        allowTupleReturn: Boolean = false,
    ) {
        if (type.nullable && !type.isManagedType) {
            throw SemaException("Only own T, reuOwn T, or Rc<T> can be nullable", line)
        }
        when (type.kind) {
            TypeKind.STRUCT -> {
                val name = type.structName
                if (name != null && enumTypes.containsKey(name)) {
                    val enumType = enumTypes.getValue(name).type
                    type.kind = enumType.kind
                    type.structName = null
                    type.enumName = name
                    return
                }
                if (name != null && traitTypes.containsKey(name)) {
                    type.kind = TypeKind.TRAIT
                    type.traitName = name
                    return
                }
                if (name == null || structTypes[name] == null) {
                    throw SemaException("Unknown struct $name", line)
                }
            }
            TypeKind.TRAIT -> {
                val name = type.traitName
                if (name == null || traitTypes[name] == null) {
                    throw SemaException("Unknown trait $name", line)
                }
            }
            TypeKind.ARRAY -> {
                val element = type.elementType
                if (element?.kind == TypeKind.REU_OWN) {
                    throw SemaException(
                        "reuOwn T is only allowed as a local variable, parameter, or return type",
                        line,
                    )
                }
                if (element?.kind == TypeKind.OWN && element.nullable) {
                    throw SemaException(
                        "own T? is only allowed as a local variable, parameter, or return type",
                        line,
                    )
                }
                if (element?.kind == TypeKind.RC && element.nullable) {
                    throw SemaException(
                        "Rc<T>? is only allowed as a local variable, parameter, or return type",
                        line,
                    )
                }
                element?.let { resolveType(it, line, false) }
                type.indexType?.let { resolveType(it, line, false) }
            }
            TypeKind.OWN, TypeKind.REU_OWN -> {
                val element = type.elementType
                    ?: throw SemaException("own type has no element type", line)
                if (element.isOwnerType || element.isRcType) {
                    throw SemaException("Nested own type is not allowed", line)
                }
                if (element.kind == TypeKind.TYPE_PARAM) {
                    // `own T` in a generic inline template is checked after
                    // monomorphisation substitutes the concrete struct.
                    return
                }
                resolveType(element, line, false)
                if (element.kind != TypeKind.STRUCT) {
                    val label = if (type.isReuOwner) "reuOwn" else "own"
                    throw SemaException("$label requires a struct type, not $element", line)
                }
            }
            TypeKind.RC -> {
                val element = type.elementType
                    ?: throw SemaException("Rc type has no element type", line)
                if (element.isOwnerType || element.isRcType) {
                    throw SemaException("Nested own type is not allowed", line)
                }
                if (element.kind == TypeKind.TYPE_PARAM) return
                resolveType(element, line, false)
                if (element.kind != TypeKind.STRUCT) {
                    throw SemaException("Rc<T> requires a struct type, not $element", line)
                }
            }
            TypeKind.FUNCTION -> {
                if (!allowViewParams && type.paramModes.any { it.isView }) {
                    throw SemaException("Borrowed view parameter T^ is only supported on inline fun parameters", line)
                }
                if (!allowViewParams && type.receiverType != null) {
                    throw SemaException("Function type with receiver is only supported on inline fun parameters", line)
                }
                type.receiverType?.let { resolveType(it, line, false) }
                type.params.forEach { resolveType(it, line, false) }
                type.retType?.let { ret ->
                    resolveType(ret, line, false)
                    if (ret.kind == TypeKind.STRUCT) {
                        throw SemaException("A struct value is not first class: return type", line)
                    }
                }
            }
            TypeKind.TUPLE -> {
                if (!allowTupleReturn) {
                    throw SemaException("Tuple type is only allowed as a function return type", line)
                }
                if (type.tupleTypes.size !in 2..4) {
                    throw SemaException("Tuple must have 2 to 4 elements", line)
                }
                type.tupleTypes.forEach { element ->
                    resolveType(element, line, false)
                    if (!isScalarTupleElement(element)) {
                        throw SemaException("Tuple element must be a scalar type, not $element", line)
                    }
                }
            }
            TypeKind.TYPE_PARAM -> {
                throw SemaException("Unresolved type parameter ${type.typeParamName}", line)
            }
            else -> Unit
        }
    }

    /** The visible struct a type names, or null when the type is not a struct. */
    private fun structDeclOf(type: WolinType): StructDecl? {
        if (type.kind != TypeKind.STRUCT) return null
        val name = type.structName ?: throw SemaException("Struct type has no name")
        return structTypes[name] ?: throw SemaException("Unknown struct $name")
    }

    /**
     * The struct whose fields and methods an `own T` receiver exposes. An
     * owner is addressed like a struct; its element type supplies the layout.
     */
    private fun receiverStructDecl(type: WolinType): StructDecl? =
        if (type.isManagedType) {
            structDeclOf(type.elementType ?: Types.unit)
        } else {
            structDeclOf(type)
        }

    private fun registerFunction(targetScope: Scope, fn: FunDecl, prefix: String) {
        val existing = when (val sym = targetScope.lookupLocal(fn.name)) {
            is Symbol.FunSymbol -> listOf(sym)
            is Symbol.FunOverloadSet -> sym.candidates
            else -> emptyList()
        }
        if (fn.isExternal && existing.isNotEmpty() || existing.any { it.decl.isExternal }) {
            throw SemaException("External function ${fn.name} cannot be overloaded")
        }
        if (fn.isInterrupt && existing.isNotEmpty() || existing.any { it.decl.isInterrupt }) {
            throw SemaException("Interrupt handler ${fn.name} cannot be overloaded")
        }
        if (existing.any { it.decl !== fn && sameParams(it.decl, fn) }) {
            throw SemaException("Duplicate function ${signatureText(fn)}")
        }
        if (existing.none { it.decl === fn }) {
            targetScope.declareFunction(fn.name, Symbol.FunSymbol(fn, prefix))
        }
    }

    /**
     * The declaration scope of one file: its own and visible same-package
     * symbols, its imports, and its globals. Built before any body is checked
     * so a monomorphised function can resolve names in its declaring file
     * regardless of command-line order.
     */
    private fun declarationScope(fileScope: FileScope, program: Ast.Program): Scope {
        fileGlobalsScopes[fileScope]?.let { return it }
        val globals = Scope()
        structsByScope.getValue(fileScope).values.forEach {
            globals.declare(it.name, Symbol.StructSymbol(it))
        }
        enumsByScope.getValue(fileScope).values.forEach { decl ->
            globals.declare(decl.name!!, Symbol.EnumSymbol(decl))
        }

        fileScope.functions.filter { it.receiverType == null }.forEach { fn ->
            registerFunction(globals, fn, fileScope.mangledPrefix)
        }
        val visibleExts = mutableListOf<FunDecl>()
        fun checkExtensionDup(fn: FunDecl) {
            val recv = fn.receiverType ?: return
            if (visibleExts.any { existing ->
                    existing !== fn &&
                        existing.name == fn.name &&
                        existing.receiverType != null &&
                        sameType(existing.receiverType, recv) &&
                        sameParams(existing, fn)
                }
            ) {
                throw SemaException("Duplicate function ${signatureText(fn)}")
            }
            if (visibleExts.none { it === fn }) visibleExts += fn
        }
        fileScope.functions.filter { it.receiverType != null }.forEach(::checkExtensionDup)
        program.files.filter { it.packageName == fileScope.packageName && it !== fileScope }
            .forEach { other ->
                other.functions
                    .filter { it.receiverType == null && isVisibleFrom(it.visibility, other, fileScope) }
                    .forEach { fn -> registerFunction(globals, fn, other.mangledPrefix) }
                other.functions
                    .filter { it.receiverType != null && isVisibleFrom(it.visibility, other, fileScope) }
                    .forEach(::checkExtensionDup)
                other.globals
                    .filter { isVisibleFrom(it.visibility, other, fileScope) }
                    .forEach { global ->
                        globals.declare(global.name, dataSymbolFor(global, other.mangledPrefix))
                    }
            }
        fileScope.globals.forEach { global ->
            globals.declare(global.name, dataSymbolFor(global, fileScope.mangledPrefix))
        }

        fileScope.imports.forEach { import ->
            if (import.alias != null) {
                throw SemaException("import aliases are not supported in v1")
            }
            if (import.path.endsWith(".*")) {
                val packageName = import.path.removeSuffix(".*")
                if (program.files.none { it.packageName == packageName }) {
                    throw SemaException("Cannot resolve import ${import.path}")
                }
                return@forEach
            }
            val imported = import.path.substringAfterLast('.')
            if (imported.isEmpty() || imported == import.path) return@forEach
            // Traits are types, not value-scope symbols; impls resolve them
            // through the visible type maps.
            if (traitsByScope.getValue(fileScope).containsKey(imported)) return@forEach
            val importedFns = importResolver.resolveFunctions(imported, listOf(import), program, fileScope)
            val importedExts = importResolver.resolveExtensionFunctions(imported, listOf(import), program, fileScope)
            if (importedFns.isNotEmpty() || importedExts.isNotEmpty()) {
                importedFns.forEach { fnSym -> registerFunction(globals, fnSym.decl, fnSym.prefix) }
                return@forEach
            }
            val symbol = importResolver.resolve(imported, listOf(import), program, fileScope)
                ?: throw SemaException("Cannot resolve import ${import.path}")
            globals.declare(imported, symbol)
        }

        fileGlobalsScopes[fileScope] = globals
        return globals
    }

    /** Checks one file's declarations in its own scope. */
    private fun checkFile(fileScope: FileScope, program: Ast.Program) {
        currentPackage = fileScope.packageName
        currentFile = fileScope
        fileImports = fileScope.imports
        structTypes = visibleStructs(fileScope, program)
        traitTypes = visibleTraits(fileScope, program)
        enumTypes = visibleEnums(fileScope, program)
        val globals = declarationScope(fileScope, program)
        scope = globals
        // The constant value of every global checked so far: a global's
        // initialiser may reference only globals declared before it. The
        // constants of the other files of the same package come first: they
        // are initialised before this file's, in command-line order.
        val constSoFar = LinkedHashMap<String, ConstValue>()
        program.files.filter { it.packageName == fileScope.packageName && it !== fileScope }
            .forEach { other ->
                other.globals
                    .filter { isVisibleFrom(it.visibility, other, fileScope) }
                    .forEach { global -> global.constValue?.let { constSoFar[global.name] = it } }
            }
        // An imported constant of another package: its value is known at
        // build time, so a global initialised from it folds to a literal.
        fileScope.imports.forEach { import ->
            val packageName = import.path.removeSuffix(".*").substringBeforeLast('.', "")
            if (packageName.isEmpty()) return@forEach
            if (import.path.endsWith(".*")) {
                program.files.filter { it.packageName == packageName }.forEach { other ->
                    other.globals
                        .filter {
                            (it.isConst || it.enumValue != null) &&
                                isVisibleFrom(it.visibility, other, fileScope)
                        }
                        .forEach { global ->
                            val v = global.constValue
                                ?: global.enumValue?.let { ConstValue.IntValue(it, global.type) }
                            if (v != null) constSoFar[global.name] = v
                        }
                }
                return@forEach
            }
            val imported = import.path.substringAfterLast('.')
            val symbol = importResolver.resolveGlobal(imported, listOf(import), program, currentFile)
            val dataSym = symbol as? Symbol.DataSymbol
            val value = dataSym?.constValue ?: dataSym?.enumValue?.let { ConstValue.IntValue(it, dataSym.type) }
            if (value != null) constSoFar[imported] = value
        }
        // The functions this file can name, with all visible overloads for each name.
        val functionNames = mutableMapOf<String, MutableList<Symbol.FunSymbol>>()
        fun addConstFn(fn: FunDecl, prefix: String) {
            val list = functionNames.getOrPut(fn.name) { mutableListOf() }
            if (list.none { it.decl === fn }) list += Symbol.FunSymbol(fn, prefix)
        }
        fileScope.functions.filter { it.receiverType == null }.forEach { fn ->
            addConstFn(fn, fileScope.mangledPrefix)
        }
        program.files.filter { it.packageName == fileScope.packageName && it !== fileScope }
            .forEach { other ->
                other.functions
                    .filter { it.receiverType == null && isVisibleFrom(it.visibility, other, fileScope) }
                    .forEach { fn -> addConstFn(fn, other.mangledPrefix) }
            }
        fileScope.imports.forEach { import ->
            if (import.path.endsWith(".*")) {
                val pkg = import.path.removeSuffix(".*")
                program.files.filter { it.packageName == pkg }.forEach { other ->
                    other.functions
                        .filter { it.receiverType == null && isVisibleFrom(it.visibility, other, fileScope) }
                        .forEach { fn -> addConstFn(fn, other.mangledPrefix) }
                }
            } else {
                val imported = import.path.substringAfterLast('.', "")
                if (imported.isNotEmpty() && imported != import.path) {
                    importResolver.resolveFunctions(imported, listOf(import), program, currentFile)
                        .forEach { addConstFn(it.decl, it.prefix) }
                }
            }
        }
        fileScope.globals.forEachIndexed { index, global ->
            checkGlobal(global, fileScope, index, constSoFar, functionNames)
        }
        fileGlobalsScopes[fileScope] = globals
        fileScope.functions.forEach { fn ->
            if (fn.typeParams.isEmpty()) checkFunction(fn, globals) else validateGenericTemplate(fn)
        }
        fileScope.impls.forEach { impl ->
            val savedImpl = currentImpl
            currentImpl = impl
            try {
                impl.methods.forEach { method -> checkMethod(method, globals) }
            } finally {
                currentImpl = savedImpl
            }
        }
    }
    // ---- declarations -----------------------------------------------------

    private fun checkGlobal(
        global: GlobalDecl,
        fileScope: FileScope,
        index: Int,
        constSoFar: MutableMap<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ) {
        if (global in resolvedConstGlobals) {
            scope.declare(
                global.name,
                Symbol.DataSymbol(
                    global.type, global.location, global.init, global.isVal,
                    enumValue = global.enumValue,
                    constValue = global.constValue.takeIf { global.isConst },
                    isConst = global.isConst,
                    isVolatile = global.isVolatile,
                ),
            )
            global.constValue?.let { constSoFar[global.name] = it }
            return
        }
        val loc = global.location
        if (loc is DynamicAddress) {
            val laterNames = fileScope.globals.drop(index + 1).map { it.name }.toSet()
            varRefs(loc.expr).firstOrNull { it.name in laterNames }?.let {
                throw SemaException("initialiser references a global that is not yet initialised")
            }
            val addrType = checkExpr(loc.expr, Types.uword)
            if (!isConstantExpr(loc.expr)) {
                throw SemaException("Dynamic address is only allowed on local declarations", global.line)
            }
            if (!sameType(addrType, Types.uword)) {
                throw SemaException("Fixed address must be uword, not $addrType", global.line)
            }
            val folded = ConstFolder.fold(loc.expr, constMapForExpr(loc.expr), emptyMap()) as? ConstValue.IntValue
                ?: throw SemaException("Fixed address must be a constant expression", global.line)
            val addr = ConstOps.signedOrUnsigned(folded)
            if (addr !in 0L..65535L) {
                throw SemaException("Fixed address out of range: $addr", global.line)
            }
            global.location = if (loc.isArray) FixedArray(addr.toInt()) else FixedAddress(addr.toInt())
        }
        val declared = global.declaredType
        // Resolve the annotation first: a named enum is a ubyte alias, and
        // `var s: Status = Status.PENDING` must compare ubyte with ubyte.
        declared?.let { resolveType(it, global.line) }
        declared?.let {
            if (typeHoldsReuOwn(it)) {
                throw SemaException(
                    "reuOwn T is only allowed as a local variable, parameter, or return type",
                    global.line,
                )
            }
            if (typeHoldsRc(it) && !typeHoldsOwn(it)) {
                throw SemaException("Rc<T> is not allowed in globals", global.line)
            }
            if (typeHoldsOwn(it)) {
                throw SemaException("own T is not allowed in globals", global.line)
            }
            validateOwnFunctionType(it, allow = false, global.line)
        }
        if (global.isConst && declared?.kind == TypeKind.ARRAY) {
            val elem = declared.elementType
            if (elem == null || !(isScalarConstType(elem) || elem.kind == TypeKind.STRING || elem.kind == TypeKind.STRUCT)) {
                throw SemaException("A const array must have a scalar, string, or struct element type", global.line)
            }
        }
        if (global.init != null) {
            // The ordering error must beat the plain "unknown variable" the
            // reference check below would report for the same name.
            val laterNames = fileScope.globals.drop(index + 1).map { it.name }.toSet()
            varRefs(global.init!!).firstOrNull { it.name in laterNames }?.let {
                throw SemaException("initialiser references a global that is not yet initialised")
            }
        }
        val initType = global.init?.let { ini ->
            if (declared?.kind == TypeKind.TRAIT) {
                checkTraitValue(ini, declared)
                // A global's cell is static storage, filled by the file's
                // init function, which can copy a named variable's pointers
                // but cannot evaluate an expression.
                if (ini !is VarRef) {
                    throw SemaException(
                        "A global trait initialiser must name a variable",
                        global.line,
                    )
                }
                declared
            } else if (ini is Ast.ArrayLiteral) {
                if (declared == null) throw SemaException("Array literal needs an array type")
                if (declared?.kind != TypeKind.ARRAY) throw SemaException("${declared} is not an array type")
                global.init = checkArrayInit(ini, declared)
                declared
            } else if (ini is StringLit && declared?.kind == TypeKind.ARRAY) {
                global.init = checkArrayInit(ini, declared)
                declared
            } else if (ini is FunctionLit && declared?.kind == TypeKind.ARRAY) {
                checkArrayGenerator(ini, declared, global.line)
                declared
            } else if (ini is Call && isStructConstructorCall(ini)) {
                checkStructConstructorInit(ini, isGlobal = true)
            } else checkExpr(ini, declared)
        }
        if (declared != null && initType != null && !sameType(initType, declared)) {
            throw SemaException("Attempt reassign $declared $initType")
        }
        val type = declared ?: initType
            ?: throw SemaException("Variable ${global.name} has no type!")
        if (type.isSlice) {
            throw SemaException("Unsized array type $type can only be a parameter or local view", global.line)
        }
        global.type = type
        resolveType(type, global.line)
        if (typeHoldsReuOwn(type)) {
            throw SemaException(
                "reuOwn T is only allowed as a local variable, parameter, or return type",
                global.line,
            )
        }
        if (typeHoldsRc(type) && !typeHoldsOwn(type)) {
            throw SemaException("Rc<T> is not allowed in globals", global.line)
        }
        if (typeHoldsOwn(type)) {
            throw SemaException("own T is not allowed in globals", global.line)
        }
        validateOwnFunctionType(type, allow = false, global.line)
        validateArrayType(type, global.location, global.name, global.line)
        rejectCpuRegisterVariable(
            global.name, global.location, type, global.line,
            isVal = global.isVal, isLocal = false, hasInit = global.init != null,
        )
        rejectTraitFieldAtFixedAddress(global.name, global.location, type, global.line)
        if (global.isConst && type.kind == TypeKind.ARRAY &&
            global.init !is Ast.ArrayLiteral && global.init !is FunctionLit
        ) {
            throw SemaException(
                "A const array initialiser must be a list, string, or generator",
                global.line,
            )
        }
        if (type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.STRUCT) {
            global.init = global.init?.let { foldStructArrayInit(it, type) }
        }
        if (type.kind == TypeKind.ARRAY && type.elementType?.kind == TypeKind.STRUCT) {
            // Field values were folded individually; a struct array has no ConstValue.
        } else if (type.kind == TypeKind.STRUCT && global.init is Call && (global.init as Call).resolvedStructCtor != null) {
            // Field values checked individually; struct global is initialized by GlobalInitEmitter.
        } else if (global.init is FunctionLit && type.kind == TypeKind.ARRAY) {
            global.constValue = ConstEvaluator.evaluateArray(global.init as FunctionLit, type, constSoFar)
        } else if (global.init != null && type.kind != TypeKind.TRAIT) {
            global.constValue = ConstFolder.fold(global.init!!, constSoFar, functionNames)
                ?: throw SemaException("global initialiser must be a constant expression", global.line)
        }
        validateBssSectionInit(global, constSoFar, functionNames)
        scope.declare(
            global.name,
            Symbol.DataSymbol(
                type, global.location, global.init, global.isVal,
                enumValue = global.enumValue,
                constValue = global.constValue.takeIf { global.isConst },
                isConst = global.isConst,
                isVolatile = global.isVolatile,
            ),
        )
        val constValue = global.constValue
        if (constValue != null) constSoFar[global.name] = constValue
    }

    private fun isBssSection(section: String?): Boolean {
        if (section == null) return false
        return section == ".bss" || section.startsWith(".bss.") ||
            section == ".zp.bss" || section.startsWith(".zp.bss.") ||
            section == ".noinit" || section.startsWith(".noinit.")
    }

    private fun isZeroConstValue(value: ConstValue): Boolean = when (value) {
        is ConstValue.IntValue -> value.spelling == "0"
        is ConstValue.BoolValue -> !value.value
        is ConstValue.FloatValue -> value.value.toFloat().toRawBits() == 0
        is ConstValue.NullValue -> true
        is ConstValue.ArrayValue -> value.elements.all { isZeroConstValue(it) }
        is ConstValue.StringArrayValue -> value.elements.all { isZeroConstValue(it) }
        is ConstValue.StructValue -> value.fields.all { isZeroConstValue(it) }
        is ConstValue.StructArrayValue -> value.elements.all { isZeroConstValue(it) }
        is ConstValue.StringValue, is ConstValue.FunctionValue -> false
    }

    private fun isZeroExpr(
        expr: Expr,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ): Boolean {
        if (expr is Call && expr.resolvedStructCtor != null) {
            return expr.args.all { isZeroExpr(it, constSoFar, functionNames) }
        }
        if (expr is Ast.ArrayLiteral) {
            if (expr.isIncbin) return false
            return expr.elements.all { isZeroExpr(it, constSoFar, functionNames) }
        }
        val folded = ConstFolder.fold(expr, constSoFar, functionNames) ?: return false
        return isZeroConstValue(folded)
    }

    private fun validateBssSectionInit(
        global: GlobalDecl,
        constSoFar: Map<String, ConstValue>,
        functionNames: Map<String, List<Symbol.FunSymbol>>,
    ) {
        val sec = global.section ?: return
        if (!isBssSection(sec)) return
        val ini = global.init ?: return
        val cv = global.constValue
        val isZero = if (cv != null) {
            isZeroConstValue(cv)
        } else {
            global.type.kind != TypeKind.TRAIT && isZeroExpr(ini, constSoFar, functionNames)
        }
        if (!isZero) {
            throw SemaException(
                "Global '${global.name}' in section '$sec' cannot have a non-zero initialiser",
                global.line,
            )
        }
    }

    /** Every variable reference in [expr], in source order, excluding [shadowed] local names. */
    private fun varRefs(
        expr: Expr,
        out: MutableList<VarRef> = mutableListOf(),
        shadowed: Set<String> = emptySet(),
    ): List<VarRef> {
        when (expr) {
            is VarRef -> if (expr.name !in shadowed) out += expr
            is UnaryOp -> varRefs(expr.operand, out, shadowed)
            is BinaryOp -> { varRefs(expr.left, out, shadowed); varRefs(expr.right, out, shadowed) }
            is IsCheck -> varRefs(expr.value, out, shadowed)
            is AsCast -> varRefs(expr.value, out, shadowed)
            is Call -> { varRefs(expr.callee, out, shadowed); expr.args.forEach { varRefs(it, out, shadowed) } }
            is ArrayAccess -> { varRefs(expr.array, out, shadowed); varRefs(expr.index, out, shadowed) }
            is Assign -> { varRefs(expr.target, out, shadowed); varRefs(expr.value, out, shadowed) }
            is IfExpr -> {
                varRefs(expr.cond, out, shadowed)
                walkBodyVarRefs(expr.then, out, shadowed)
                walkBodyVarRefs(expr.otherwise, out, shadowed)
            }
            is WhenExpr -> {
                expr.subject?.let { varRefs(it, out, shadowed) }
                expr.entries.forEach { entry ->
                    entry.conditions.forEach { varRefs(it, out, shadowed) }
                    walkBodyVarRefs(entry.body, out, shadowed)
                }
            }
            is FunctionLit -> walkBodyVarRefs(expr.body, out, shadowed + expr.params)
            is Convert -> varRefs(expr.value, out, shadowed)
            is AsmExpr -> expr.args.forEach { varRefs(it, out, shadowed) }
            is AddrOf -> varRefs(expr.target, out, shadowed)
            is SliceExpr -> { varRefs(expr.array, out, shadowed); varRefs(expr.offset, out, shadowed) }
            is StrBytesExpr -> varRefs(expr.value, out, shadowed)
            is RotateExpr -> {
                varRefs(expr.value, out, shadowed)
                expr.count?.let { varRefs(it, out, shadowed) }
            }
            is JoinWordsExpr -> { varRefs(expr.hi, out, shadowed); varRefs(expr.lo, out, shadowed) }
            is FreeClosureExpr -> varRefs(expr.target, out, shadowed)
            is ArrayLiteral -> expr.elements.forEach { varRefs(it, out, shadowed) }
            is TupleLit -> expr.elements.forEach { varRefs(it, out, shadowed) }
            is MemberAccess -> varRefs(expr.receiver, out, shadowed)
            is StringTemplate -> expr.parts.forEach {
                if (it is Ast.StringTemplate.Value) varRefs(it.expr, out, shadowed)
            }
            else -> Unit
        }
        return out
    }

    private fun walkBodyVarRefs(stmts: List<Stmt>, out: MutableList<VarRef>, shadowed: Set<String>) {
        val localShadowed = shadowed.toMutableSet()
        for (stmt in stmts) {
            when (stmt) {
                is LocalDecl -> {
                    stmt.init?.let { varRefs(it, out, localShadowed) }
                    localShadowed += stmt.name
                }
                is DestructuringDecl -> {
                    stmt.init?.let { varRefs(it, out, localShadowed) }
                    localShadowed += stmt.names
                }
                is ExprStmt -> varRefs(stmt.expr, out, localShadowed)
                is DeferStmt -> walkBodyVarRefs(stmt.body, out, localShadowed)
                is BlockStmt -> walkBodyVarRefs(stmt.body, out, localShadowed)
                is IfStmt -> {
                    varRefs(stmt.cond, out, localShadowed)
                    walkBodyVarRefs(stmt.then, out, localShadowed)
                    walkBodyVarRefs(stmt.otherwise, out, localShadowed)
                }
                is WhileStmt -> {
                    varRefs(stmt.cond, out, localShadowed)
                    walkBodyVarRefs(stmt.body, out, localShadowed)
                }
                is ForStmt -> {
                    varRefs(stmt.start, out, localShadowed)
                    varRefs(stmt.end, out, localShadowed)
                    stmt.step?.let { varRefs(it, out, localShadowed) }
                    walkBodyVarRefs(stmt.body, out, localShadowed + stmt.varName)
                }
                is ReturnStmt -> stmt.value?.let { varRefs(it, out, localShadowed) }
                is WhenStmt -> {
                    stmt.subject?.let { varRefs(it, out, localShadowed) }
                    stmt.entries.forEach { entry ->
                        entry.conditions.forEach { varRefs(it, out, localShadowed) }
                        walkBodyVarRefs(entry.body, out, localShadowed)
                    }
                }
                else -> Unit
            }
        }
    }

    private fun resolveTemplateType(type: WolinType, line: Int? = null) {
        when (type.kind) {
            TypeKind.TYPE_PARAM -> Unit
            TypeKind.ARRAY -> {
                type.elementType?.let { resolveTemplateType(it, line) }
                type.indexType?.let { resolveTemplateType(it, line) }
            }
            TypeKind.OWN, TypeKind.REU_OWN, TypeKind.RC -> {
                type.elementType?.let { resolveTemplateType(it, line) }
            }
            TypeKind.FUNCTION -> {
                type.params.forEach { resolveTemplateType(it, line) }
                type.retType?.let { resolveTemplateType(it, line) }
            }
            else -> resolveType(type, line)
        }
    }

    private fun validateExtensionReceiver(receiverType: WolinType, fnName: String, allowTypeParam: Boolean = false) {
        if (allowTypeParam) {
            resolveTemplateType(receiverType)
        } else {
            resolveType(receiverType)
        }
        if (receiverType.kind == TypeKind.UNIT) {
            throw SemaException("Extension receiver cannot be unit: $fnName")
        }
        if (receiverType.isReuOwner) {
            throw SemaException(
                "reuOwn T is only allowed as a local variable, parameter, or return type",
            )
        }
        if (receiverType.isRcType) {
            throw SemaException(
                "Rc<T> is only allowed as a local variable, parameter, or return type",
            )
        }
        if (receiverType.kind == TypeKind.OWN) {
            throw SemaException("Extension receiver cannot be own T; extend the underlying struct instead: $fnName")
        }
    }

    private fun validateGenericTemplate(fn: FunDecl) {
        // The compiler-recognised owner bridges are declared `external` because
        // their bodies are the pointer conversion, not Wolin code.
        if (fn.isExternal && fn.name != "__ownFromUword" && fn.name != "__reuOwnFromUword" &&
            fn.name != "__rcFromUword" ||
            fn.isInterrupt || fn.isNaked || fn.fixedAddress != null
        ) {
            throw SemaException("Generic type parameters are not supported on external, interrupt, naked, or fixed-address functions: ${fn.name}")
        }
        fn.receiverType?.let { validateExtensionReceiver(it, fn.name, allowTypeParam = true) }
        fn.params.forEach { param ->
            if (param.type.kind == TypeKind.FUNCTION && param.type.paramModes.any { it.isView } && !fn.isInline) {
                throw SemaException("Borrowed view parameter T^ is only supported on inline fun parameters")
            }
            if (param.type.kind == TypeKind.FUNCTION && param.type.receiverType != null && !fn.isInline) {
                throw SemaException("Function type with receiver is only supported on inline fun parameters")
            }
        }
        fn.typeParams.forEach { name ->
            val bound = fn.typeBounds[name] ?: return@forEach
            resolveType(bound)
            if (bound.kind != TypeKind.TRAIT) {
                throw SemaException("Bound of type parameter $name must be a trait, not $bound")
            }
        }
    }

    private fun instantiateGenericFun(template: FunDecl, rawTypeArgs: List<WolinType>, line: Int?): Symbol.FunSymbol {
        if (rawTypeArgs.size != template.typeParams.size) {
            throw SemaException(
                "Function ${template.name} expects ${template.typeParams.size} type arguments but got ${rawTypeArgs.size}",
                line,
            )
        }
        val resolvedArgs = rawTypeArgs.map { arg ->
            val copy = WolinType(
                kind = arg.kind,
                nullable = arg.nullable,
                elementType = arg.elementType,
                indexType = arg.indexType,
                count = arg.count,
                params = arg.params,
                retType = arg.retType,
                structName = arg.structName,
                traitName = arg.traitName,
                isSlice = arg.isSlice,
                typeParamName = arg.typeParamName,
                paramModes = arg.paramModes,
                receiverType = arg.receiverType,
            )
            resolveType(copy, line)
            copy
        }
        template.typeParams.forEachIndexed { index, name ->
            val bound = template.typeBounds[name] ?: return@forEachIndexed
            val arg = resolvedArgs[index]
            if (!isAssignable(arg, bound)) {
                throw BoundException(
                    "Type argument $arg does not satisfy bound $bound of type parameter $name",
                    line,
                )
            }
        }
        val key = template to resolvedArgs.map { Mangler.typeTag(it) }
        monomorphizedCache[key]?.let { cached ->
            val ownerPrefix = funOwners[template]?.mangledPrefix ?: ""
            return Symbol.FunSymbol(cached, ownerPrefix)
        }
        if (!monomorphizingActive.add(key)) {
            throw SemaException("Recursive generic instantiation of ${template.name}", line)
        }
        val ownerScope = funOwners[template]
        val ownerPrefix = ownerScope?.mangledPrefix ?: ""
        val typeMap = template.typeParams.zip(resolvedArgs).toMap()
        val mono = substituteFunDecl(template, typeMap, resolvedArgs)
        monomorphizedCache[key] = mono
        if (ownerScope != null) funOwners[mono] = ownerScope
        funPackages[mono] = funPackages[template] ?: ownerScope?.packageName ?: currentPackage
        val savedScope = scope
        val savedImports = fileImports
        val savedStructs = structTypes
        val savedTraits = traitTypes
        val savedEnums = enumTypes
        val savedFile = currentFile
        val savedBorrowDepth = currentBorrowDepth
        val savedLambdas = activeLambdas.toList()
        try {
            if (ownerScope != null) {
                currentFile = ownerScope
                fileImports = ownerScope.imports
                structTypes = LinkedHashMap(structsByScope.getValue(ownerScope)).apply {
                    savedStructs.forEach { (k, v) -> putIfAbsent(k, v) }
                }
                traitTypes = LinkedHashMap(traitsByScope.getValue(ownerScope)).apply {
                    savedTraits.forEach { (k, v) -> putIfAbsent(k, v) }
                }
                enumTypes = LinkedHashMap(enumsByScope.getValue(ownerScope)).apply {
                    savedEnums.forEach { (k, v) -> putIfAbsent(k, v) }
                }
            }
            val ownerGlobals = ownerScope?.let { scope ->
                fileGlobalsScopes[scope] ?: declarationScope(scope, requireNotNull(program))
            } ?: savedScope
            currentBorrowDepth = 0
            activeLambdas.clear()
            checkFunction(mono, ownerGlobals)
            if (!isHigherOrderInlineFun(mono) && ownerScope != null && !mono.isExternal) {
                ownerScope.monomorphizedFunctions += mono
            }
        } finally {
            monomorphizingActive.remove(key)
            activeLambdas.clear()
            activeLambdas.addAll(savedLambdas)
            currentBorrowDepth = savedBorrowDepth
            scope = savedScope
            fileImports = savedImports
            structTypes = savedStructs
            traitTypes = savedTraits
            enumTypes = savedEnums
            currentFile = savedFile
        }
        return Symbol.FunSymbol(mono, ownerPrefix)
    }

    /**
     * Declares [fn]'s parameters in [target]. A borrowed view parameter binds
     * as a dynamic view over the caller's storage: read-only unless declared
     * `var`, so field, element, and scalar writes go through the pointer.
     */
    private fun declareFunctionParams(fn: FunDecl, target: Scope) {
        fn.params.forEach { param ->
            val isView = param.isView
            val isSlice = !isView && param.type.isSlice
            val isReadOnly = !param.isVar
            val isScalarMutRef = !isView && !isSlice && param.type.kind != TypeKind.STRUCT && (param.isVar || param.isOut)
            val symbol = Symbol.DataSymbol(
                param.type,
                location = if (isView) {
                    DynamicAddress(IntLit(0, Types.uword), param.type.kind == TypeKind.ARRAY)
                } else param.location,
                init = null,
                isVal = if (isView) {
                    isReadOnly
                } else {
                    !((param.type.kind == TypeKind.STRUCT && (param.isVar || param.isOut)) || isScalarMutRef)
                },
                isParam = !isView,
                isVolatile = isView || param.isVolatile,
                isReadOnlyElements = (isView || isSlice) && isReadOnly,
                lambdaDepth = 1,
                borrowDepth = currentBorrowDepth,
            )
            symbol.ownCleanup = param.ownCleanup
            target.declare(param.name, symbol)
            if (param.type.isOwnerType) {
                ownership.declare(symbol)
                currentCheckingFun?.let { ownUsingFuns.add(it) }
            } else if (param.type.isRcType) {
                currentCheckingFun?.let { ownUsingFuns.add(it) }
            }
        }
    }

    private fun checkFunction(fn: FunDecl, globals: Scope) {
        if (fn.isInterrupt) {
            if (fn.params.any { typeHoldsReuOwn(it.type) } || (fn.retType?.let { typeHoldsReuOwn(it) } == true)) {
                throw SemaException(
                    "reuOwn T is only allowed as a local variable, parameter, or return type",
                )
            }
            val hasRc = fn.params.any { typeHoldsRc(it.type) } || (fn.retType?.let { typeHoldsRc(it) } == true)
            val hasOwn = fn.params.any { typeHoldsOwn(it.type) } || (fn.retType?.let { typeHoldsOwn(it) } == true)
            if (hasRc && !hasOwn) {
                throw SemaException("Rc<T> is not allowed in an interrupt handler")
            }
            if (hasOwn) {
                throw SemaException("own T is not allowed in an interrupt handler")
            }
            if (fn.params.isNotEmpty()) {
                throw SemaException("Arguments not allowed for interrupt function!")
            }
            if (fn.retType != null) {
                throw SemaException("Return not allowed for interrupt function!")
            }
        }
        if (fn.isExternal && fn.isInterrupt) {
            throw SemaException(
                "An external function cannot be an interrupt handler: ${fn.name}",
            )
        }
        if (fn.isNaked && !fn.isInterrupt) {
            throw SemaException("A naked function must be an interrupt handler: ${fn.name}")
        }
        if (fn.isNaked && fn.isInline) {
            throw SemaException("A naked function cannot be inline: ${fn.name}")
        }
        // A naked handler has no prologue to reserve a software-stack frame
        // and no epilogue to release it: a local would be placed at the
        // interrupted program's stack pointer and overwrite its live frame.
        if (fn.isNaked && containsLocalDecl(fn.body)) {
            throw SemaException("A naked interrupt function cannot declare local variables: ${fn.name}")
        }
        if (fn.isExternal && fn.isNaked) {
            throw SemaException("An external function cannot be naked: ${fn.name}")
        }
        if (fn.isInline && fn.isNoinline) {
            throw SemaException("Function ${fn.name} cannot be both inline and noinline")
        }
        if (fn.isExternal && fn.isInline) {
            throw SemaException("An external function cannot be inline: ${fn.name}")
        }
        if (fn.isExternal && fn.isNoinline) {
            throw SemaException("An external function cannot be noinline: ${fn.name}")
        }
        if (fn.isInterrupt && fn.isInline) {
            throw SemaException("An interrupt handler cannot be inline: ${fn.name}")
        }
        val canHaveViewParam = fn.isInline && fn.fixedAddress == null && !fn.isExternal && !fn.isInterrupt
        fn.receiverType?.let { recv ->
            validateExtensionReceiver(recv, fn.name, allowTypeParam = false)
            validateOwnFunctionType(recv, allow = fn.isInline)
        }
        fn.params.forEach { param ->
            resolveType(param.type, allowViewParams = canHaveViewParam)
            rejectOwningArraySignature(param.type)
            validateOwnFunctionType(param.type, allow = fn.isInline)
            validateParamModifiers(param, allowOutNonStruct = fn.fixedAddress != null)
            if (param.location is DynamicAddress) {
                throw SemaException("Dynamic address is only allowed on local declarations")
            }
            if (param.type.isManagedType) {
                param.ownCleanup = ownCleanupFor(param.type, null)
            }
        }
        fn.retType?.let { ret ->
            resolveType(ret, allowTupleReturn = true)
            rejectOwningArraySignature(ret)
            // A returned closure value is never spliced into the caller.
            validateOwnFunctionType(ret, allow = false)
            if (ret.kind == TypeKind.TUPLE && (
                fn.isInline || fn.isExternal || fn.isInterrupt ||
                    fn.fixedAddress != null || fn.retLocation != null ||
                    fn.receiverType != null || fn.owner != null || fn.traitName != null
                )
            ) {
                throw SemaException("Tuple return is only supported on free functions")
            }
            if (ret.isManagedType) ownCleanupFor(ret, null)
            if (ret.isSlice) {
                throw SemaException("Unsized array type $ret can only be a parameter or local view")
            }
            if (fn.retLocation is DynamicAddress) {
                throw SemaException("Dynamic address is only allowed on local declarations")
            }
            if (ret.kind == TypeKind.STRUCT) {
                if (!isValueStruct(ret)) {
                    throw SemaException("A struct value is not first class: return type")
                }
                if (fn.isExternal || fn.isInterrupt || fn.fixedAddress != null || fn.retLocation != null) {
                    throw SemaException(
                        "value struct return is not supported on external, interrupt, or fixed-address functions",
                    )
                }
            }
        }
        if (fn.fixedAddress != null) checkFixedAddressFunction(fn)
        ensureParamDefaultsChecked(fn)
        val outer = scope
        val functionScope = globals.child()
        scope = functionScope
        val outerReturnType = currentReturnType
        currentReturnType = fn.retType
        val outerFunctionName = currentFunctionName
        currentFunctionName = fn.name
        val outerLabels = currentLabels
        val outerThis = currentThis
        val outerThisType = currentThisType
        val outerThisIsVal = currentThisIsVal
        currentThis = null
        currentThisType = fn.receiverType
        currentThisIsVal = fn.receiverType != null
        val outerLambdaDepth = currentLambdaDepth
        currentLambdaDepth = 1
        val outerInDeferDepth = inDeferDepth
        inDeferDepth = 0
        val outerFun = currentCheckingFun
        currentCheckingFun = fn
        val isHigherOrderInline = isHigherOrderInlineFun(fn)
        if (isHigherOrderInline) visitingInlineHigherOrder.add(fn)
        ownership.enterFunction()
        try {
            currentLabels = collectLabels(fn.body)
            declareFunctionParams(fn, functionScope)
            fn.body.forEach { checkStmt(it) }
        } finally {
            ownership.leaveFunction()
            if (isHigherOrderInline) visitingInlineHigherOrder.remove(fn)
            currentCheckingFun = outerFun
            scope = outer
            currentReturnType = outerReturnType
            currentFunctionName = outerFunctionName
            currentLabels = outerLabels
            currentThis = outerThis
            currentThisType = outerThisType
            currentThisIsVal = outerThisIsVal
            currentLambdaDepth = outerLambdaDepth
            inDeferDepth = outerInDeferDepth
        }
    }

    /**
     * Whether [stmts] contain a local declaration anywhere, including inside
     * an `if`/`when` used as an expression.
     */
    private fun containsLocalDecl(stmts: List<Stmt>): Boolean = stmts.any { s ->
        when (s) {
            is LocalDecl -> true
            is DestructuringDecl -> true
            is DeferStmt -> containsLocalDecl(s.body)
            is BlockStmt -> containsLocalDecl(s.body)
            is IfStmt ->
                containsLocalDeclInExpr(s.cond) || containsLocalDecl(s.then) || containsLocalDecl(s.otherwise)
            is WhileStmt -> containsLocalDeclInExpr(s.cond) || containsLocalDecl(s.body)
            is ForStmt -> true
            is WhenStmt ->
                (s.subject?.let(::containsLocalDeclInExpr) == true) ||
                    s.entries.any { entry -> entry.conditions.any(::containsLocalDeclInExpr) || containsLocalDecl(entry.body) }
            is ExprStmt -> containsLocalDeclInExpr(s.expr)
            is ReturnStmt -> s.value?.let(::containsLocalDeclInExpr) == true
            else -> false
        }
    }

    private fun containsLocalDeclInExpr(e: Expr): Boolean = when (e) {
        is IfExpr -> containsLocalDeclInExpr(e.cond) || containsLocalDecl(e.then) || containsLocalDecl(e.otherwise)
        is WhenExpr ->
            (e.subject?.let(::containsLocalDeclInExpr) == true) ||
                e.entries.any { entry -> entry.conditions.any(::containsLocalDeclInExpr) || containsLocalDecl(entry.body) }
        is UnaryOp -> containsLocalDeclInExpr(e.operand)
        is BinaryOp -> containsLocalDeclInExpr(e.left) || containsLocalDeclInExpr(e.right)
        is IsCheck -> containsLocalDeclInExpr(e.value)
        is AsCast -> containsLocalDeclInExpr(e.value)
        is Call -> containsLocalDeclInExpr(e.callee) || e.args.any(::containsLocalDeclInExpr) ||
            e.defaultArgs.any { containsLocalDeclInExpr(it.second) }
        is Assign -> containsLocalDeclInExpr(e.target) || containsLocalDeclInExpr(e.value)
        is ArrayAccess -> containsLocalDeclInExpr(e.array) || containsLocalDeclInExpr(e.index)
        is MemberAccess -> containsLocalDeclInExpr(e.receiver)
        is Convert -> containsLocalDeclInExpr(e.value)
        is AsmExpr -> e.args.any(::containsLocalDeclInExpr)
        is AddrOf -> containsLocalDeclInExpr(e.target)
        is SliceExpr -> containsLocalDeclInExpr(e.array) || containsLocalDeclInExpr(e.offset)
        is StrBytesExpr -> containsLocalDeclInExpr(e.value)
        is RotateExpr -> containsLocalDeclInExpr(e.value) || (e.count != null && containsLocalDeclInExpr(e.count))
        is JoinWordsExpr -> containsLocalDeclInExpr(e.hi) || containsLocalDeclInExpr(e.lo)
        is FreeClosureExpr -> containsLocalDeclInExpr(e.target)
        is ArrayLiteral -> e.elements.any(::containsLocalDeclInExpr)
        is TupleLit -> e.elements.any(::containsLocalDeclInExpr)
        is StringTemplate -> e.parts.any { it is Ast.StringTemplate.Value && containsLocalDeclInExpr(it.expr) }
        else -> false
    }

    /**
     * Checks one impl method. The receiver is not a parameter: `this` names
     * the struct storage the caller passed, and field access is an ordinary
     * member access on it.
     */
    private fun checkMethod(fn: FunDecl, globals: Scope) {
        val ownerName = fn.owner
            ?: throw SemaException("Method ${fn.name} has no struct")
        val struct = structTypes[ownerName]
            ?: throw SemaException("Unknown struct $ownerName")
        fn.params.forEach { param ->
            resolveType(param.type, allowViewParams = fn.isInline)
            rejectOwningArraySignature(param.type)
            validateOwnFunctionType(param.type, allow = fn.isInline)
            validateParamModifiers(param, allowOutNonStruct = false)
            if (param.type.isManagedType) {
                param.ownCleanup = ownCleanupFor(param.type, null)
            }
        }
        fn.retType?.let { ret ->
            resolveType(ret)
            rejectOwningArraySignature(ret)
            validateOwnFunctionType(ret, allow = false)
            if (ret.isManagedType) ownCleanupFor(ret, null)
            if (ret.kind == TypeKind.STRUCT && !isValueStruct(ret)) {
                throw SemaException("A struct value is not first class: return type")
            }
        }
        ensureParamDefaultsChecked(fn)
        val outer = scope
        val methodScope = globals.child()
        scope = methodScope
        currentReturnType = fn.retType
        currentFunctionName = fn.name
        val outerThis = currentThis
        val outerThisType = currentThisType
        val outerThisIsVal = currentThisIsVal
        currentThis = struct
        currentThisType = Types.struct(struct.name)
        currentThisIsVal = false
        val outerLambdaDepth = currentLambdaDepth
        currentLambdaDepth = 1
        val outerFun = currentCheckingFun
        currentCheckingFun = fn
        ownership.enterFunction()
        try {
            currentLabels = collectLabels(fn.body)
            declareFunctionParams(fn, methodScope)
            fn.body.forEach { checkStmt(it) }
        } finally {
            ownership.leaveFunction()
            currentCheckingFun = outerFun
            scope = outer
            currentReturnType = null
            currentFunctionName = ""
            currentLabels = null
            currentThis = outerThis
            currentThisType = outerThisType
            currentThisIsVal = outerThisIsVal
            currentLambdaDepth = outerLambdaDepth
        }
    }

    /**
     * The rules for a fixed-address function: a declaration of a routine
     * that already lives somewhere else — a KERNAL routine, for instance.
     *
     * Every parameter names the register its argument arrives in, and a
     * return type names the register the result arrives in. A `ubyte` result
     * comes from one register (A, X or Y); a `uword` result comes from a
     * pair (AX or XY), whose high byte is X in both.
     */
    private fun checkFixedAddressFunction(fn: FunDecl) {
        val seenInputs = mutableSetOf<String>()
        val seenOutputs = mutableSetOf<String>()
        for (param in fn.params) {
            if (param.isOut) {
                val outRegs = validateOutParameter(fn.name, param)
                for (r in outRegs) {
                    if (!seenOutputs.add(r)) {
                        throw SemaException(
                            "Fixed address function ${fn.name} outputs $r more than once"
                        )
                    }
                }
            } else {
                val inRegs = validateInParameter(fn.name, param)
                for (r in inRegs) {
                    if (!seenInputs.add(r)) {
                        throw SemaException(
                            "Fixed address function ${fn.name} uses $r for more than one parameter"
                        )
                    }
                }
            }
        }
        val retType = fn.retType ?: return
        val retRegs = when (retType.kind) {
            // A bool result is the Carry flag: the routine signals success or
            // failure in CPU.C, so no register is named (an explicit location,
            // if given, must be CPU.C).
            TypeKind.BOOL -> {
                val location = fn.retLocation as? CpuRegister
                if (location != null && location.name != "CPU.C") {
                    throw SemaException(
                        "Fixed address function ${fn.name} returns a bool from the Carry " +
                            "flag; a location must be CPU.C, not ${location.name}"
                    )
                }
                listOf("CPU.C")
            }
            TypeKind.UBYTE -> {
                val register = fn.retLocation as? CpuRegister
                    ?: throw SemaException(
                        "Fixed address function ${fn.name} needs a CPU register return type"
                    )
                if (!isSingleRegister(register.name)) {
                    throw SemaException(
                        "Fixed address function ${fn.name} returns one register, not ${register.name}"
                    )
                }
                listOf(register.name)
            }
            TypeKind.UWORD -> {
                val register = fn.retLocation as? CpuRegister
                    ?: throw SemaException(
                        "Fixed address function ${fn.name} needs a CPU register return type"
                    )
                expandRegisterPair(register.name)
                    ?: throw SemaException(
                        "Fixed address function ${fn.name} returns a register pair, not ${register.name}"
                    )
            }
            else -> throw SemaException(
                "Fixed address function ${fn.name} can only return ubyte, uword or bool, not $retType"
            )
        }
        for (r in retRegs) {
            if (!seenOutputs.add(r)) {
                throw SemaException(
                    "Fixed address function ${fn.name} outputs $r more than once"
                )
            }
        }
    }

    private fun validateInParameter(fnName: String, param: Param): List<String> {
        val register = param.location as? CpuRegister
            ?: throw SemaException(
                "Fixed address function $fnName needs a CPU register parameter"
            )
        return when (param.type.kind) {
            TypeKind.UBYTE -> {
                if (!isSingleRegister(register.name)) {
                    throw SemaException(
                        "Fixed address function $fnName needs a single register parameter, not ${register.name}"
                    )
                }
                listOf(register.name)
            }
            TypeKind.UWORD -> expandRegisterPair(register.name)
                ?: throw SemaException(
                    "Fixed address function $fnName needs a register pair parameter, not ${register.name}"
                )
            TypeKind.BOOL -> {
                if (register.name != "CPU.C") {
                    throw SemaException(
                        "Fixed address function $fnName bool parameter must use CPU.C, not ${register.name}"
                    )
                }
                listOf("CPU.C")
            }
            else -> throw SemaException(
                "Fixed address function $fnName parameters must be ubyte, uword or bool, not ${param.type}"
            )
        }
    }

    private fun validateOutParameter(fnName: String, param: Param): List<String> =
        when (param.type.kind) {
            TypeKind.UBYTE -> {
                val register = param.location as? CpuRegister
                    ?: throw SemaException(
                        "Fixed address function $fnName out parameter ${param.name} needs a CPU register"
                    )
                if (!isSingleRegister(register.name)) {
                    throw SemaException(
                        "Fixed address function $fnName out parameter ${param.name} needs a single register, not ${register.name}"
                    )
                }
                listOf(register.name)
            }
            TypeKind.UWORD -> {
                val register = param.location as? CpuRegister
                    ?: throw SemaException(
                        "Fixed address function $fnName out parameter ${param.name} needs a CPU register pair"
                    )
                expandRegisterPair(register.name)
                    ?: throw SemaException(
                        "Fixed address function $fnName out parameter ${param.name} needs a register pair, not ${register.name}"
                    )
            }
            TypeKind.BOOL -> {
                val register = (param.location as? CpuRegister)?.name ?: "CPU.C"
                if (param.location != null && param.location !is CpuRegister) {
                    throw SemaException(
                        "Fixed address function $fnName out parameter ${param.name} needs a CPU flag"
                    )
                }
                if (!isReadableFlag(register)) {
                    throw SemaException(
                        "Fixed address function $fnName bool out parameter must use CPU.C, CPU.N, CPU.Z or CPU.V, not $register"
                    )
                }
                listOf(register)
            }
            else -> throw SemaException(
                "Fixed address function $fnName out parameters must be ubyte, uword or bool, not ${param.type}"
            )
        }

    /** Expands a register pair name into its two single registers, or null if not a pair. */
    private fun expandRegisterPair(name: String): List<String>? = when (name) {
        "CPU.AX" -> listOf("CPU.A", "CPU.X")
        "CPU.XY" -> listOf("CPU.X", "CPU.Y")
        else -> null
    }

    /** Whether a `CPU.*` name is one of the single registers A, X and Y. */
    private fun isSingleRegister(name: String): Boolean =
        name == "CPU.A" || name == "CPU.X" || name == "CPU.Y"

    /** Whether a `CPU.*` name is a readable processor status flag. */
    private fun isReadableFlag(name: String): Boolean =
        name == "CPU.C" || name == "CPU.N" || name == "CPU.Z" || name == "CPU.V" || name == "CPU.I"

    /**
     * A mutable CPU-located variable (`var x: ubyte^CPU.X`) is rejected except
     * for `CPU.C` and `CPU.I` flags (`sec`/`clc`, `sei`/`cli`).
     *
     * A local `val` with a `CPU.*` location (`val y: ubyte^CPU.Y`,
     * `val n: bool^CPU.N`) is allowed with no `=` initialiser and captures the
     * register or flag immediately into a read-only local slot.
     */
    private fun rejectCpuRegisterVariable(
        name: String,
        location: Location?,
        type: WolinType,
        line: Int?,
        isVal: Boolean = false,
        isLocal: Boolean = false,
        hasInit: Boolean = false,
    ) {
        if (location is CpuRegister) {
            if (isVal && isLocal) {
                if (hasInit) {
                    throw SemaException(
                        "Read-only CPU register binding $name cannot have an initialiser",
                        line,
                    )
                }
                val valid = when (type.kind) {
                    TypeKind.UBYTE -> isSingleRegister(location.name)
                    TypeKind.UWORD -> expandRegisterPair(location.name) != null
                    TypeKind.BOOL -> isReadableFlag(location.name)
                    else -> false
                }
                if (valid) return
                throw SemaException(
                    "Invalid CPU register binding $name: $type^${location.name}",
                    line,
                )
            }
            if (isVal && !isLocal) {
                throw SemaException(
                    "CPU register binding $name can only be a local val (or var bool^CPU.C / var bool^CPU.I)",
                    line,
                )
            }
            val isFlag = location.name in setOf("CPU.C", "CPU.I")
            if (isFlag && type.kind == TypeKind.BOOL) return
            throw SemaException(
                "CPU register variable $name is not supported yet: " +
                    "the compiler owns the CPU registers, so a value written to " +
                    "one does not survive other code. Return it from a " +
                    "fixed-address function instead (e.g. " +
                    "`fun rdtim^0xffde(): ubyte^CPU.A`), or pass it as a parameter.",
                line,
            )
        }
    }

    /**
     * A fixed-address variable *is* the hardware address: every field is
     * reached through it. A trait field is a 4-byte cell the compiler
     * writes, and has no address of its own, so a struct at a fixed address
     * may not contain one.
     */
    private fun rejectTraitFieldAtFixedAddress(
        name: String,
        location: Location?,
        type: WolinType,
        line: Int?,
    ) {
        if (location !is FixedAddress && location !is FixedArray && location !is DynamicAddress) return
        val structType = when (type.kind) {
            TypeKind.STRUCT -> type
            TypeKind.ARRAY -> type.elementType?.takeIf { it.kind == TypeKind.STRUCT }
            else -> null
        } ?: return
        val decl = structDeclOf(structType) ?: return
        val traitField = decl.fields.firstOrNull { it.type.kind == TypeKind.TRAIT }
            ?: return
        throw SemaException(
            "Fixed-address $name may not contain trait field ${traitField.name}",
            line,
        )
    }

    // ---- statements -------------------------------------------------------

    private fun checkStmt(stmt: Stmt) {
        if (stmt is LocalDecl && stmt.isConst) {
            checkLocalConst(stmt)
            return
        }
        when (stmt) {
            is LocalDecl -> {
                val loc = stmt.location
                if (loc is DynamicAddress) {
                    val addrType = checkExpr(loc.expr, Types.uword)
                    if (!sameType(addrType, Types.uword)) {
                        throw SemaException("Dynamic address must be uword, not $addrType", stmt.line)
                    }
                    if (isConstantExpr(loc.expr)) {
                        val folded = ConstFolder.fold(loc.expr, constMapForExpr(loc.expr), emptyMap()) as? ConstValue.IntValue
                        if (folded != null) {
                            val addr = ConstOps.signedOrUnsigned(folded)
                            if (addr in 0L..65535L) {
                                stmt.location = if (loc.isArray) FixedArray(addr.toInt()) else FixedAddress(addr.toInt())
                            }
                        }
                    }
                }
                val declared = stmt.declaredType
                declared?.let { resolveType(it, stmt.line) }
                val init = stmt.init
                val initType = init?.let { ini ->
                    if (declared?.kind == TypeKind.TRAIT) {
                        checkTraitValue(ini, declared)
                        declared
                    } else if (ini is Ast.ArrayLiteral) {
                        if (declared == null) throw SemaException("Array literal needs an array type")
                        if (declared?.kind != TypeKind.ARRAY) throw SemaException("${declared} is not an array type")
                        stmt.init = checkArrayInit(ini, declared)
                        declared
                    } else if (ini is StringLit && declared?.kind == TypeKind.ARRAY && !declared.isSlice) {
                        stmt.init = checkArrayInit(ini, declared)
                        declared
                    } else if (ini is Call && isStructConstructorCall(ini)) {
                        checkStructConstructorInit(ini, isGlobal = false)
                    } else checkExpr(ini, declared)
                }
                if (declared != null && initType != null) {
                    requireNullableOwnerGate(initType, declared)
                    if (!assignableTo(initType, declared)) {
                        throw SemaException("Attempt reassign $declared $initType")
                    }
                }
                val type = declared ?: initType
                    ?: throw SemaException("Variable ${stmt.name} has no type!")
                stmt.type = type
                resolveType(type, stmt.line)
                validateOwnFunctionType(type, allow = false, stmt.line)
                if (typeHoldsReuOwn(type) && type.kind != TypeKind.REU_OWN) {
                    throw SemaException(
                        "reuOwn T is only allowed as a local variable, parameter, or return type",
                        stmt.line,
                    )
                }
                if (type.isReuOwner) {
                    if (currentCheckingFun?.isInterrupt == true ||
                        stmt.location != null ||
                        stmt.isVolatile
                    ) {
                        throw SemaException(
                            "reuOwn T is only allowed as a local variable, parameter, or return type",
                            stmt.line,
                        )
                    }
                }
                val holdsOwn = typeHoldsOwn(type)
                val holdsRc = typeHoldsRc(type)
                val owns = holdsOwn || holdsRc
                if (type.isSlice && owns) {
                    if (holdsRc && !holdsOwn) throw SemaException("Rc<T> is not allowed in array views", stmt.line)
                    throw SemaException("own T is not allowed in array views", stmt.line)
                }
                if (owns) {
                    if (currentCheckingFun?.isInterrupt == true) {
                        if (holdsRc && !holdsOwn) throw SemaException("Rc<T> is not allowed in an interrupt handler", stmt.line)
                        throw SemaException("own T is not allowed in an interrupt handler", stmt.line)
                    }
                    // A DynamicAddress view borrows caller/new storage (heapNew/heapRead/heapWrite
                    // use it); it owns nothing and registers no cleanup. Fixed and CPU addresses reject.
                    if (stmt.location != null && stmt.location !is DynamicAddress) {
                        if (holdsRc && !holdsOwn) throw SemaException("Rc<T> cannot have an explicit address", stmt.line)
                        throw SemaException("own T cannot have an explicit address", stmt.line)
                    }
                    if (stmt.isVolatile) {
                        if (holdsRc && !holdsOwn) throw SemaException("Rc<T> is not allowed in volatile storage", stmt.line)
                        throw SemaException("own T is not allowed in volatile storage", stmt.line)
                    }
                }
                if (type.isOwnerType) {
                    if (stmt.init == null) {
                        throw SemaException("An own local declaration requires an initializer", stmt.line)
                    }
                    validateOwnMoveSource(stmt.init!!)
                    stmt.ownCleanup = ownCleanupFor(type, stmt.line)
                    recordOwnUse()
                } else if (type.isRcType) {
                    if (stmt.init == null) {
                        throw SemaException("An Rc local declaration requires an initializer", stmt.line)
                    }
                    validateRcSource(stmt.init!!)
                    stmt.ownCleanup = ownCleanupFor(type, stmt.line)
                    recordOwnUse()
                } else if (owns) {
                    val elem = type.takeIf { it.kind == TypeKind.ARRAY && !it.isSlice }?.elementType
                    if (elem?.kind == TypeKind.OWN || elem?.kind == TypeKind.RC) {
                        stmt.ownCleanup = ownCleanupFor(elem, stmt.line)
                    }
                    recordOwnUse()
                }
                if (stmt.location is DynamicAddress || stmt.location is FixedAddress || stmt.location is FixedArray) {
                    when (type.kind) {
                        TypeKind.UNIT -> throw SemaException("View ${stmt.name} cannot have unit type", stmt.line)
                        TypeKind.STRING ->
                            if (stmt.location is DynamicAddress) {
                                throw SemaException("View ${stmt.name} does not support string type", stmt.line)
                            }
                        TypeKind.TRAIT -> throw SemaException("View ${stmt.name} does not support trait type $type", stmt.line)
                        else -> Unit
                    }
                }
                if (type.isSlice && stmt.init == null &&
                    stmt.location !is FixedArray && stmt.location !is DynamicAddress
                ) {
                    throw SemaException(
                        "Unsized array type $type can only be a parameter or local view",
                        stmt.line,
                    )
                }
                if (type.kind == TypeKind.ARRAY &&
                    !type.isSlice &&
                    stmt.init != null &&
                    stmt.init !is Ast.ArrayLiteral &&
                    stmt.init !is StringLit
                ) {
                    throw SemaException(
                        "Array initialiser must be a list or a string",
                        stmt.line,
                    )
                }
                validateArrayType(type, stmt.location, stmt.name, stmt.line)
                rejectCpuRegisterVariable(
                    stmt.name, stmt.location, type, stmt.line,
                    isVal = stmt.isVal, isLocal = true, hasInit = stmt.init != null,
                )
                rejectTraitFieldAtFixedAddress(stmt.name, stmt.location, type, stmt.line)
                if (type.isSlice && stmt.init != null) {
                    val sliceInit = stmt.init!!
                    if (!stmt.isVal) {
                        if (isReadOnlySliceSource(sliceInit)) {
                            throw SemaException(
                                "Cannot bind read-only view to mutable var slice ${stmt.name}",
                                stmt.line,
                            )
                        }
                        if (!stmt.isVolatile && isVolatileSliceSource(sliceInit)) {
                            throw SemaException(
                                "Cannot bind volatile array to non-volatile slice ${stmt.name}",
                                stmt.line,
                            )
                        }
                    } else if (isVolatileSliceSource(sliceInit)) {
                        stmt.isVolatile = true
                    }
                }
                val localSym = Symbol.DataSymbol(
                    type, stmt.location, stmt.init, stmt.isVal,
                    constValue = stmt.constValue.takeIf { stmt.isConst },
                    isConst = stmt.isConst,
                    isVolatile = stmt.isVolatile,
                    isReadOnlyElements = type.isSlice && stmt.isVal,
                    lambdaDepth = currentLambdaDepth,
                    borrowDepth = currentBorrowDepth,
                )
                scope.declare(stmt.name, localSym)
                localSym.ownCleanup = stmt.ownCleanup
                if (type.isOwnerType) {
                    ownership.declare(localSym)
                    stmt.init?.let(::moveOwnValue)
                    if (type.nullable) {
                        val initNow = stmt.init?.type
                        if (initNow != null && initNow.isManagedType && !initNow.nullable) {
                            ownership.markNonNull(localSym)
                        } else {
                            ownership.clearNonNull(localSym)
                        }
                    }
                } else if (type.isRcType && type.nullable) {
                    val initNow = stmt.init?.type
                    if (initNow != null && initNow.isManagedType && !initNow.nullable) {
                        ownership.markNonNull(localSym)
                    } else {
                        ownership.clearNonNull(localSym)
                    }
                }
                localDeclBySymbol[localSym] = stmt
                if (init != null) {
                    val lits = collectExprLits(init)
                    if (lits.isNotEmpty()) {
                        taintedLitsByLocal.getOrPut(localSym) {
                            java.util.Collections.newSetFromMap(IdentityHashMap())
                        }.addAll(lits)
                    }
                    exprCapturingBorrowDepth(init)?.let { reqDepth ->
                        capturingVars[localSym] = reqDepth
                    }
                }
            }

            is DestructuringDecl -> {
                val init = stmt.init ?: throw SemaException("Destructuring declaration requires an initializer", stmt.line)
                if (init !is Call) {
                    throw SemaException("Destructuring initializer must be a tuple-returning call", stmt.line)
                }
                val outerRoot = tupleValueRoot
                tupleValueRoot = init
                val initType = try {
                    checkExpr(init, null)
                } finally {
                    tupleValueRoot = outerRoot
                }
                if (initType.kind != TypeKind.TUPLE) {
                    throw SemaException("Destructuring requires a tuple value, not $initType", stmt.line)
                }
                val components = initType.tupleTypes
                if (components.size != stmt.names.size) {
                    throw SemaException(
                        "Destructuring declaration binds ${stmt.names.size} names but call returns ${components.size} values",
                        stmt.line,
                    )
                }
                stmt.componentTypes = components
                stmt.declaredTypes.forEachIndexed { index, declared ->
                    if (declared != null) {
                        resolveType(declared, stmt.line)
                        if (!sameType(declared, components[index])) {
                            throw SemaException(
                                "Destructured type $declared does not match ${components[index]}",
                                stmt.line,
                            )
                        }
                    }
                }
                stmt.names.forEachIndexed { index, name ->
                    val symbol = Symbol.DataSymbol(
                        type = components[index],
                        location = null,
                        init = null,
                        isVal = stmt.isVal,
                        lambdaDepth = currentLambdaDepth,
                        borrowDepth = currentBorrowDepth,
                    )
                    scope.declare(name, symbol)
                }
            }

            is ExprStmt -> {
                val type = checkExpr(stmt.expr, null)
                // An assignment's value is the stored owner, not a temporary:
                // the target now owns it. Any other own value in statement
                // position would need temporary cleanup, which v1 lacks.
                if (type.isManagedType && stmt.expr !is Assign) {
                    if (type.isRcType) throw SemaException("Rc<T> must be bound to a local variable")
                    throw SemaException("own T must be bound to a local variable")
                }
            }

            is DeferStmt -> {
                if (inDeferDepth > 0) {
                    throw SemaException("Nested defer is not supported", stmt.line)
                }
                val outer = scope
                val savedNull = ownership.snapshotNull()
                ownership.clearNullFacts()
                ownership.enterMutationScope()
                scope = scope.child()
                inDeferDepth++
                try {
                    stmt.body.forEach { checkStmt(it) }
                } finally {
                    val touched = ownership.leaveMutationScope()
                    inDeferDepth--
                    scope = outer
                    ownership.restoreNull(savedNull.withoutIdentity(touched))
                    for (symbol in touched) ownership.clearNonNull(symbol)
                }
            }

            is BlockStmt -> {
                val outer = scope
                scope = scope.child()
                try {
                    checkBranch(stmt.body, null)
                } finally {
                    scope = outer
                }
            }

            is IfStmt -> {
                val condFacts = checkConditionAndFacts(stmt.cond, "if")
                checkExclusiveBranches(
                    includeBefore = stmt.otherwise.isEmpty(),
                    branches = listOf(
                        { checkBranch(stmt.then, null) },
                        { checkBranch(stmt.otherwise, null) },
                    ),
                    branchNullFacts = listOf(condFacts.whenTrue, condFacts.whenFalse),
                    branchTerminates = listOf(
                        branchTerminates(stmt.then),
                        branchTerminates(stmt.otherwise),
                    ),
                )
            }

            is WhileStmt -> {
                checkLoop(
                    condition = {
                        requireBool(checkExpr(stmt.cond, null), "while")
                        conditionFacts(stmt.cond)
                    },
                ) {
                    checkBranch(stmt.body, null)
                }
            }

            is ForStmt -> checkFor(stmt)

            is ReturnStmt -> {
                if (inDefaultExpr) {
                    throw SemaException("Control-flow jump is not allowed in a default parameter value")
                }
                if (inDeferDepth > 0) {
                    throw SemaException("return is not allowed inside defer")
                }
                val expected = currentReturnType
                val value = stmt.value
                if (value == null) {
                    if (expected != null) {
                        throw SemaException("Function $currentFunctionName must return a value")
                    }
                } else {
                    if (expected?.kind == TypeKind.TUPLE && value !is TupleLit) {
                        throw SemaException("Tuple return requires a tuple literal")
                    }
                    // A struct that implements the trait is assignable to a
                    // trait-typed position, so the return needs the struct
                    // allowed through `checkExpr`.
                    val valueType = checkExpr(value, expected, allowStruct = true)
                    if (expected == null) {
                        throw SemaException("Unit function $currentFunctionName has no return type")
                    }
                    requireNullableOwnerGate(valueType, expected)
                    if (expected.kind == TypeKind.TRAIT && (valueType.kind == TypeKind.STRUCT || valueType.kind == TypeKind.TRAIT)) {
                        checkTraitAssignable(valueType, expected)
                    } else if (!isAssignable(valueType, expected)) {
                        throw SemaException("Attempt reassign $expected $valueType")
                    }
                    if (expected.isOwnerType) {
                        validateOwnMoveSource(value)
                        moveOwnValue(value)
                    } else if (expected.isRcType) {
                        validateRcSource(value)
                    }
                    tryPromoteEscapingClosures(value, "escape via return")
                    if (exprCapturingBorrowDepth(value) != null) {
                        throw SemaException("Capturing lambda cannot escape via return")
                    }
                }
            }

            is WhenStmt -> checkWhen(stmt)
            is WhenEntry -> throw SemaException("A when entry cannot appear outside a when")

            is ReturnAtStmt -> {
                if (inDefaultExpr) throw SemaException("Control-flow jump is not allowed in a default parameter value")
                if (inDeferDepth > 0) throw SemaException("return@ is not allowed inside defer")
                (stmt.target as? ReturnAtLabel)?.let { requireLabel(it.name) }
            }
            is BreakStmt -> {
                if (inDefaultExpr) throw SemaException("Control-flow jump is not allowed in a default parameter value")
                if (inDeferDepth > 0) throw SemaException("break is not allowed inside defer")
                stmt.label?.let { requireLabel(it) }
            }
            is ContinueStmt -> {
                if (inDefaultExpr) throw SemaException("Control-flow jump is not allowed in a default parameter value")
                if (inDeferDepth > 0) throw SemaException("continue is not allowed inside defer")
                stmt.label?.let { requireLabel(it) }
            }
            is LabelStmt -> Unit
        }
    }

    private fun checkFor(stmt: ForStmt) {
        if (stmt.varLocation != null) {
            throw SemaException("For loop variable cannot have a fixed address", stmt.line)
        }
        val loopType: WolinType
        val declared = stmt.declaredType
        if (declared != null) {
            resolveType(declared, stmt.line)
            if (!declared.isInteger || declared.nullable) {
                throw SemaException("For loop variable must have an integer type, not $declared", stmt.line)
            }
            val startType = checkExpr(stmt.start, declared)
            if (!sameType(startType, declared)) {
                throw SemaException("Attempt reassign $declared $startType", stmt.line)
            }
            val endType = checkExpr(stmt.end, declared)
            if (!sameType(endType, declared)) {
                throw SemaException("Attempt reassign $declared $endType", stmt.line)
            }
            loopType = declared
        } else {
            val start = stmt.start
            val end = stmt.end
            val startType: WolinType
            val endType: WolinType
            when {
                isContextualIntLiteral(start) && !isContextualIntLiteral(end) -> {
                    endType = checkExpr(end, null)
                    startType = if (endType.isInteger) checkExpr(start, endType) else checkExpr(start, null)
                }
                isContextualIntLiteral(end) && !isContextualIntLiteral(start) -> {
                    startType = checkExpr(start, null)
                    endType = if (startType.isInteger) checkExpr(end, startType) else checkExpr(end, null)
                }
                isContextualIntLiteral(start) && isContextualIntLiteral(end) -> {
                    val st = checkExpr(start, null)
                    val et = checkExpr(end, null)
                    if (st.kind != et.kind && st.isInteger && et.isInteger) {
                        val sv = literalValue(start)
                        val ev = literalValue(end)
                        val eFitsS = fits(ev, st)
                        val sFitsE = fits(sv, et)
                        when {
                            eFitsS && !sFitsE -> {
                                startType = st
                                endType = checkExpr(end, st)
                            }
                            sFitsE && !eFitsS -> {
                                endType = et
                                startType = checkExpr(start, et)
                            }
                            eFitsS -> {
                                startType = st
                                endType = checkExpr(end, st)
                            }
                            else -> {
                                startType = st
                                endType = et
                            }
                        }
                    } else {
                        startType = st
                        endType = et
                    }
                }
                else -> {
                    startType = checkExpr(start, null)
                    endType = checkExpr(end, null)
                }
            }
            if (!startType.isInteger) {
                throw SemaException("For loop variable must have an integer type, not $startType", stmt.line)
            }
            if (!endType.isInteger) {
                throw SemaException("For loop variable must have an integer type, not $endType", stmt.line)
            }
            if (!sameType(startType, endType)) {
                throw SemaException("Attempt reassign $startType $endType", stmt.line)
            }
            loopType = startType
        }

        stmt.step?.let { stepExpr ->
            val stepType = checkExpr(stepExpr, loopType)
            if (!sameType(stepType, loopType)) {
                throw SemaException("Attempt reassign $loopType $stepType", stmt.line)
            }
            if (isConstantExpr(stepExpr)) {
                val folded = ConstFolder.fold(stepExpr, constMapForExpr(stepExpr), emptyMap()) as? ConstValue.IntValue
                if (folded != null) {
                    val stepVal = ConstOps.signedOrUnsigned(folded)
                    if (stepVal <= 0L) {
                        throw SemaException("For loop step must be positive", stmt.line)
                    }
                    stmt.stepConst = stepVal
                }
            }
        }
        if (isConstantExpr(stmt.end)) {
            val folded = ConstFolder.fold(stmt.end, constMapForExpr(stmt.end), emptyMap()) as? ConstValue.IntValue
            if (folded != null) {
                stmt.endConst = ConstOps.mask(folded.bits, loopType)
            }
        }

        stmt.type = loopType
        val outer = scope
        scope = scope.child()
        try {
            scope.declare(
                stmt.varName,
                Symbol.DataSymbol(
                    loopType, location = null, init = null, isVal = true,
                    lambdaDepth = currentLambdaDepth,
                    borrowDepth = currentBorrowDepth,
                ),
            )
            checkLoop(null) { checkBranch(stmt.body, null) }
        } finally {
            scope = outer
        }
    }

    /**
     * The labels defined by [stmts], in source order: the statement walk of
     * [checkStmt], with [FunctionLit] as a boundary — a literal's body is a
     * different function. Throws on a duplicate name.
     */
    private fun collectLabels(stmts: List<Stmt>): Set<String> {
        val out = mutableSetOf<String>()
        stmts.forEach { visitLabelStmts(it, out) }
        return out
    }

    private fun visitLabelStmts(s: Stmt, out: MutableSet<String>) {
        when (s) {
            is LabelStmt ->
                if (!out.add(s.name)) throw SemaException("Label ${s.name} already defined")
            is LocalDecl -> {
                (s.location as? DynamicAddress)?.expr?.let { visitLabelExpr(it, out) }
                s.init?.let { visitLabelExpr(it, out) }
            }
            is DestructuringDecl -> s.init?.let { visitLabelExpr(it, out) }
            is BlockStmt -> s.body.forEach { visitLabelStmts(it, out) }
            is DeferStmt -> s.body.forEach { visitLabelStmts(it, out) }
            is IfStmt -> {
                visitLabelExpr(s.cond, out)
                s.then.forEach { visitLabelStmts(it, out) }
                s.otherwise.forEach { visitLabelStmts(it, out) }
            }
            is WhileStmt -> {
                visitLabelExpr(s.cond, out)
                s.body.forEach { visitLabelStmts(it, out) }
            }
            is ForStmt -> {
                visitLabelExpr(s.start, out)
                visitLabelExpr(s.end, out)
                s.step?.let { visitLabelExpr(it, out) }
                s.body.forEach { visitLabelStmts(it, out) }
            }
            is WhenStmt -> {
                s.subject?.let { visitLabelExpr(it, out) }
                s.entries.forEach { entry ->
                    entry.conditions.forEach { visitLabelExpr(it, out) }
                    entry.body.forEach { visitLabelStmts(it, out) }
                }
            }
            is ExprStmt -> visitLabelExpr(s.expr, out)
            is ReturnStmt -> s.value?.let { visitLabelExpr(it, out) }
            else -> Unit
        }
    }

    private fun visitLabelExpr(e: Expr, out: MutableSet<String>) {
        when (e) {
            is IfExpr -> {
                visitLabelExpr(e.cond, out)
                e.then.forEach { visitLabelStmts(it, out) }
                e.otherwise.forEach { visitLabelStmts(it, out) }
            }
            is WhenExpr -> {
                e.subject?.let { visitLabelExpr(it, out) }
                e.entries.forEach { entry ->
                    entry.conditions.forEach { visitLabelExpr(it, out) }
                    entry.body.forEach { visitLabelStmts(it, out) }
                }
            }
            is TupleLit -> e.elements.forEach { visitLabelExpr(it, out) }
            is UnaryOp -> visitLabelExpr(e.operand, out)
            is BinaryOp -> {
                visitLabelExpr(e.left, out)
                visitLabelExpr(e.right, out)
            }
            is IsCheck -> visitLabelExpr(e.value, out)
            is AsCast -> visitLabelExpr(e.value, out)
            is Call -> {
                visitLabelExpr(e.callee, out)
                e.args.forEach { visitLabelExpr(it, out) }
            }
            is Assign -> {
                visitLabelExpr(e.target, out)
                visitLabelExpr(e.value, out)
            }
            is ArrayAccess -> {
                visitLabelExpr(e.array, out)
                visitLabelExpr(e.index, out)
            }
            is StringTemplate -> e.parts.forEach {
                if (it is Ast.StringTemplate.Value) visitLabelExpr(it.expr, out)
            }
            is Convert -> visitLabelExpr(e.value, out)
            is AsmExpr -> e.args.forEach { visitLabelExpr(it, out) }
            is AddrOf -> visitLabelExpr(e.target, out)
            is SliceExpr -> { visitLabelExpr(e.array, out); visitLabelExpr(e.offset, out) }
            is StrBytesExpr -> visitLabelExpr(e.value, out)
            is RotateExpr -> {
                visitLabelExpr(e.value, out)
                e.count?.let { visitLabelExpr(it, out) }
            }
            is JoinWordsExpr -> { visitLabelExpr(e.hi, out); visitLabelExpr(e.lo, out) }
            is FreeClosureExpr -> visitLabelExpr(e.target, out)
            is ArrayLiteral -> e.elements.forEach { visitLabelExpr(it, out) }
            else -> Unit
        }
    }

    private fun requireLabel(name: String) {
        if (name !in (currentLabels ?: emptySet())) {
            throw SemaException("Unknown label $name")
        }
    }

    private fun checkWhen(stmt: WhenStmt) {
        checkWhenEntries(stmt.subject, stmt.entries, requireEnumExhaustive = true) { entry ->
            checkBranch(entry.body, null)
        }
    }

    private fun checkWhenExpr(expr: WhenExpr, expected: WolinType?): WolinType {
        val branchTypes = checkWhenEntries(expr.subject, expr.entries) { entry ->
            checkBranch(entry.body, expected, asValue = true)
        }
        if (expr.entries.none { it.isElse }) {
            throw SemaException("this when expression may not match any branch")
        }
        expr.type = unifyBranchTypes(branchTypes)
        return expr.type
    }

    /**
     * Checks a `when`'s subject and entries: the subject's comparability, the
     * else ordering, and each condition's type. [checkBranch] is called on
     * every entry body and its result collected; the statement form discards
     * them, the expression form unifies them into the value's type.
     */
    private fun checkWhenEntries(
        subject: Expr?,
        entries: List<WhenEntry>,
        requireEnumExhaustive: Boolean = false,
        checkBranch: (WhenEntry) -> WolinType,
    ): List<WolinType> {
        val subjectType = subject?.let { checkExpr(it, null) }
        if (subjectType?.isManagedType == true) {
            if (subjectType.isRcType) throw SemaException("Rc<T> must be bound to a local variable")
            throw SemaException("own T must be bound to a local variable")
        }
        if (subjectType != null && (subjectType.kind == TypeKind.UNIT || subjectType.kind == TypeKind.STRING)) {
            throw SemaException("when subject must be comparable, not $subjectType")
        }
        var seenElse = false
        val branchTypes = mutableListOf<WolinType>()
        val before = ownership.snapshot()
        val nullBefore = ownership.snapshotNull()
        val ends = mutableListOf<Map<Symbol.DataSymbol, OwnState>>()
        val nullEnds = mutableListOf<Set<Symbol.DataSymbol>>()
        val terminated = mutableListOf<Boolean>()
        entries.forEach { entry ->
            ownership.restore(before)
            ownership.restoreNull(nullBefore)
            var entryTrueFacts: Set<Symbol.DataSymbol>? = null
            if (entry.isElse) {
                if (seenElse) throw SemaException("A when can have only one else branch")
                seenElse = true
            } else {
                if (seenElse) throw SemaException("The else branch of a when must be last")
                entry.conditions.forEach { condition ->
                    // A literal takes the subject's type, so `when (x: uword) { 1 -> }`
                    // compares `uword`s, exactly like `x == 1`.
                    val condType = if (isContextualIntLiteral(condition) && subjectType != null && subjectType.isInteger) {
                        checkExpr(condition, subjectType)
                    } else {
                        checkExpr(condition, null)
                    }
                    if (subjectType != null) {
                        if (!sameType(condType, subjectType)) {
                            throw SemaException("when condition type $condType does not match subject type $subjectType")
                        }
                    } else {
                        requireBool(condType, "when condition")
                        val facts = conditionFacts(condition).whenTrue
                        entryTrueFacts = if (entryTrueFacts == null) {
                            facts
                        } else {
                            entryTrueFacts!!.intersectIdentity(facts)
                        }
                    }
                }
            }
            if (subjectType == null) entryTrueFacts?.let { ownership.applyNonNull(it) }
            branchTypes += checkBranch(entry)
            ends += ownership.snapshot()
            nullEnds += ownership.snapshotNull()
            terminated += branchTerminates(entry.body)
        }
        ownership.restore(ownership.merge(before, ends, includeBefore = entries.none { it.isElse }))
        val reaching = mutableListOf<Set<Symbol.DataSymbol>>()
        entries.forEachIndexed { index, _ ->
            if (!terminated[index]) reaching += nullEnds[index]
        }
        if (entries.none { it.isElse }) reaching += nullBefore
        val mergedNull = if (reaching.isEmpty()) {
            identitySymbolSet()
        } else {
            var merged = reaching.first()
            for (end in reaching.drop(1)) merged = merged.intersectIdentity(end)
            merged
        }
        ownership.restoreNull(mergedNull)
        if (requireEnumExhaustive) checkEnumWhenExhaustive(subjectType, entries)
        return branchTypes
    }

    private fun checkEnumWhenExhaustive(subjectType: WolinType?, entries: List<WhenEntry>) {
        val enumName = subjectType?.enumName ?: return
        if (entries.any { it.isElse }) return
        val decl = enumTypes[enumName] ?: return
        val covered = mutableSetOf<Long>()
        for (entry in entries) {
            for (condition in entry.conditions) {
                val folded = ConstFolder.fold(condition, constMapForExpr(condition), emptyMap()) as? ConstValue.IntValue
                    ?: throw SemaException("when over enum $enumName requires constant branches or else")
                covered += ConstOps.signedOrUnsigned(folded)
            }
        }
        val missing = decl.entries.filter { it.value !in covered }
        if (missing.isNotEmpty()) {
            throw SemaException(
                "when over enum $enumName is missing branches: ${missing.joinToString(", ") { it.name }}"
            )
        }
    }

    /**
     * Checks a list of statements and returns the type of the value they
     * produce — the type of the last expression, or `unit` when the branch
     * does not end in an expression.
     */
    private fun checkBranch(stmts: List<Stmt>, expected: WolinType?, asValue: Boolean = false): WolinType {
        if (stmts.isEmpty()) return Types.unit
        stmts.dropLast(1).forEach { checkStmt(it) }
        return when (val last = stmts.last()) {
            is ExprStmt -> {
                // A branch in a trait-typed position may be a struct or subtrait:
                // the branch's type unifies to the expected trait type.
                val traitExpected = expected?.takeIf { it.kind == TypeKind.TRAIT }
                val type = checkExpr(last.expr, expected, allowStruct = traitExpected != null)
                // A discarded branch tail cannot hold an owner: v1 has no
                // temporary-owner cleanup. An assignment tail re-owns its
                // target, so its value is not a discarded temporary. A branch
                // used as a value is caught at the consuming site (composed
                // own rvalues are rejected).
                if (!asValue && type.isManagedType && last.expr !is Assign) {
                    if (type.isRcType) throw SemaException("Rc<T> must be bound to a local variable")
                    throw SemaException("own T must be bound to a local variable")
                }
                if (traitExpected != null && (type.kind == TypeKind.STRUCT || type.kind == TypeKind.TRAIT)) {
                    checkTraitAssignable(type, traitExpected)
                    traitExpected
                } else {
                    type
                }
            }
            is BlockStmt -> {
                val outer = scope
                scope = scope.child()
                try {
                    checkBranch(last.body, expected, asValue)
                } finally {
                    scope = outer
                }
            }
            is ReturnStmt -> {
                checkStmt(last)
                expected ?: Types.unit
            }
            is IfStmt -> if (expected != null && expected.kind != TypeKind.UNIT && last.otherwise.isNotEmpty()) {
                val condFacts = checkConditionAndFacts(last.cond, "if")
                val types = checkExclusiveBranches(
                    includeBefore = last.otherwise.isEmpty(),
                    branches = listOf(
                        { checkBranch(last.then, expected, asValue = true) },
                        { checkBranch(last.otherwise, expected, asValue = true) },
                    ),
                    branchNullFacts = listOf(condFacts.whenTrue, condFacts.whenFalse),
                    branchTerminates = listOf(
                        branchTerminates(last.then),
                        branchTerminates(last.otherwise),
                    ),
                )
                unifyBranchTypes(types)
            } else {
                checkStmt(last)
                Types.unit
            }
            is WhenStmt -> if (expected != null && expected.kind != TypeKind.UNIT && last.entries.any { it.isElse }) {
                val branchTypes = checkWhenEntries(last.subject, last.entries) { entry ->
                    checkBranch(entry.body, expected, asValue = true)
                }
                unifyBranchTypes(branchTypes)
            } else {
                checkStmt(last)
                Types.unit
            }
            else -> {
                checkStmt(last)
                Types.unit
            }
        }
    }

    // ---- expressions ------------------------------------------------------

    /**
     * Types and validates an array initialiser against its declared array
     * type. A string initialiser is converted into byte elements here, so
     * every later stage sees an [ArrayLiteral] of integer elements.
     *
     * Returns the (possibly rewritten) initialiser expression.
     */
    private fun checkArrayInit(init: Expr, type: WolinType?): Expr {
        val ety = type?.elementType ?: throw SemaException("Array literal needs an array type")
        val length = arrayLength(type)
        if (ety.kind == TypeKind.STRUCT) {
            val decl = structDeclOf(ety) ?: throw SemaException("Unknown struct $ety")
            val outer = init as? Ast.ArrayLiteral
                ?: throw SemaException("Struct array initialiser must be a list")
            if (outer.elements.size > length) {
                throw SemaException("Too many array elements: ${outer.elements.size} for a $length-element array")
            }
            outer.elements.forEach { checkStructArrayElement(it, decl) }
            return Ast.ArrayLiteral(outer.elements, type!!)
        }
        if (ety.kind == TypeKind.OWN) {
            if (init is StringLit) {
                throw SemaException("String initialiser needs a ubyte element type")
            }
            val outer = init as? Ast.ArrayLiteral
                ?: throw SemaException("Array literal needs an array type")
            if (outer.elements.size > length) {
                throw SemaException("Too many array elements: ${outer.elements.size} for a $length-element array")
            }
            outer.elements.forEach { e ->
                val elemType = checkExpr(e, ety)
                requireNullableOwnerGate(elemType, ety)
                if (!assignableTo(elemType, ety)) {
                    throw SemaException("Attempt reassign $ety $elemType")
                }
                validateOwnMoveSource(e)
                moveOwnValue(e)
            }
            return Ast.ArrayLiteral(outer.elements, type!!)
        }
        if (ety.kind == TypeKind.RC) {
            if (init is StringLit) {
                throw SemaException("String initialiser needs a ubyte element type")
            }
            val outer = init as? Ast.ArrayLiteral
                ?: throw SemaException("Array literal needs an array type")
            if (outer.elements.size > length) {
                throw SemaException("Too many array elements: ${outer.elements.size} for a $length-element array")
            }
            outer.elements.forEach { e ->
                val elemType = checkExpr(e, ety)
                requireNullableOwnerGate(elemType, ety)
                if (!assignableTo(elemType, ety)) {
                    throw SemaException("Attempt reassign $ety $elemType")
                }
                validateRcSource(e)
            }
            return Ast.ArrayLiteral(outer.elements, type!!)
        }
        val elements: List<Expr> = when (init) {
            is Ast.ArrayLiteral -> {
                if (init.elements.size > length) {
                    throw SemaException("Too many array elements: ${init.elements.size} for a $length-element array")
                }
                init.elements.forEach { e ->
                    checkExpr(e, ety)
                }
                init.elements
            }
            is StringLit -> {
                if (ety.kind != TypeKind.UBYTE) {
                    throw SemaException("String initialiser needs a ubyte element type")
                }
                val bytes = init.bytes
                if (bytes.size + 1 > length) {
                    throw SemaException("String initialiser too long: ${bytes.size + 1} for a $length-element array")
                }
                bytes.map { IntLit(it.toLong(), ety) } + IntLit(0, ety)
            }
            else -> throw SemaException("Array literal needs an array type")
        }
        return Ast.ArrayLiteral(elements, type!!)
    }

    /** Validates one positional field list for an array of structs. */
    private fun checkStructArrayElement(element: Expr, decl: StructDecl) {
        val values = (element as? Ast.ArrayLiteral)?.elements
            ?: throw SemaException("Struct array initialiser element must be a field list")
        checkStructFieldList(values, decl)
    }

    /** Validates values against [decl]'s fields in declaration order. */
    private fun checkStructFieldList(values: List<Expr>, decl: StructDecl) {
        if (values.size > decl.fields.size) {
            throw SemaException("Too many fields for struct ${decl.name} in array initialiser")
        }
        values.forEachIndexed { index, value ->
            val field = decl.fields[index]
            when (field.type.kind) {
                TypeKind.STRUCT -> checkStructArrayElement(value, structDeclOf(field.type)!!)
                TypeKind.OWN -> {
                    val valueType = checkExpr(value, field.type)
                    requireNullableOwnerGate(valueType, field.type)
                    if (!assignableTo(valueType, field.type)) {
                        throw SemaException(
                            "Struct field ${field.name} initialiser has type $valueType, not ${field.type}",
                        )
                    }
                    validateOwnMoveSource(value)
                    moveOwnValue(value)
                }
                TypeKind.RC -> {
                    val valueType = checkExpr(value, field.type)
                    requireNullableOwnerGate(valueType, field.type)
                    if (!assignableTo(valueType, field.type)) {
                        throw SemaException(
                            "Struct field ${field.name} initialiser has type $valueType, not ${field.type}",
                        )
                    }
                    validateRcSource(value)
                }
                TypeKind.ARRAY, TypeKind.TRAIT, TypeKind.FUNCTION ->
                    throw SemaException(
                        "Struct field ${field.name} cannot be initialised in a struct array initialiser",
                    )
                else -> {
                    checkExpr(value, field.type.takeIf { it.isInteger })
                    if (!sameType(value.type, field.type)) {
                        throw SemaException(
                            "Struct field ${field.name} initialiser has type ${value.type}, not ${field.type}",
                        )
                    }
                }
            }
        }
    }

    /**
     * Rewrites every scalar field value of a global struct-array initialiser
     * to a literal, so the init emitter never evaluates a runtime expression.
     */
    private fun foldStructArrayInit(init: Expr, arrayType: WolinType): Expr {
        val decl = structDeclOf(arrayType.elementType!!)!!
        val outer = init as? Ast.ArrayLiteral
            ?: throw SemaException("Struct array initialiser must be a list")
        return Ast.ArrayLiteral(
            outer.elements.map { element ->
                val values = (element as Ast.ArrayLiteral).elements
                Ast.ArrayLiteral(foldStructFieldList(values, decl), Types.unit)
            },
            arrayType,
        )
    }

    private fun foldStructFieldList(values: List<Expr>, decl: StructDecl): List<Expr> =
        values.mapIndexed { index, value ->
            val field = decl.fields[index]
            when (field.type.kind) {
                TypeKind.STRUCT ->
                    Ast.ArrayLiteral(
                        foldStructFieldList(
                            (value as Ast.ArrayLiteral).elements,
                            structDeclOf(field.type)!!,
                        ),
                        Types.unit,
                    )
                else -> foldStructFieldValue(value, field)
            }
        }

    private fun foldStructFieldValue(value: Expr, field: GlobalDecl): Expr {
        if (value is StringLit) return value
        if (!isConstantExpr(value)) {
            throw SemaException("global initialiser must be a constant expression", field.line)
        }
        val folded = ConstFolder.fold(value, constMapForExpr(value), emptyMap())
            ?: throw SemaException("global initialiser must be a constant expression", field.line)
        return when (folded) {
            is ConstValue.IntValue -> IntLit(ConstOps.signedOrUnsigned(folded), field.type)
            is ConstValue.FloatValue -> RealLit(folded.value, field.type)
            is ConstValue.BoolValue -> BoolLit(folded.value, field.type)
            else -> throw SemaException("global initialiser must be a constant expression", field.line)
        }
    }

    /**
     * Checks an expression. A struct-typed expression is not a value: only a
     * member access may ask for one ([allowStruct]) and then read a field.
     */
    private fun checkExpr(expr: Expr, expected: WolinType?, allowStruct: Boolean = false): WolinType {
        val type = when (expr) {
        is IntLit -> literalType(expr.value, expected).also { expr.type = it }
        is RealLit -> Types.float.also { expr.type = it }
        is BoolLit -> Types.bool.also { expr.type = it }
        is CharLit -> Types.ubyte.also { expr.type = it }
        is StringLit -> Types.string.also { expr.type = it }
        is StringTemplate -> checkStringTemplate(expr)
        is NullLit -> {
            val type = if (expected != null && expected.isManagedType && expected.nullable) {
                expected.copy()
            } else {
                WolinType(TypeKind.UNIT, nullable = true)
            }
            type.also { expr.type = it }
        }
        is VarRef -> checkVarRef(expr, expected)
        is ThisRef -> checkThis(expr)
        is UnaryOp -> checkUnary(expr, expected)
        is BinaryOp -> checkBinary(expr, expected)
        is IsCheck -> checkIsCheck(expr)
        is AsCast -> checkAsCast(expr)
        is Assign -> checkAssign(expr)
        is Call -> checkCall(expr, expected)
        is FunctionLit -> checkFunctionLiteral(expr, expected)
        is IfExpr -> checkIfExpr(expr, expected)
        is WhenExpr -> checkWhenExpr(expr, expected)
        is ArrayAccess -> checkArrayAccess(expr)
        is MemberAccess -> checkMemberAccess(expr)
        is Convert -> checkConvert(expr)
        is AsmExpr -> checkAsm(expr, expected)
        is AddrOf -> checkAddrOf(expr)
        is SliceExpr -> checkSlice(expr)
        is StrBytesExpr -> checkStrBytes(expr)
        is RotateExpr -> checkRotate(expr, expected)
        is JoinWordsExpr -> checkJoinWords(expr)
        is SizeOfExpr -> checkSizeOf(expr)
        is FreeClosureExpr -> checkFreeClosure(expr)
        is ArrayLiteral -> throw SemaException(
            if (expr.isIncbin) "incbin can only initialise a declaration"
            else "Array literal can only initialise a declaration"
        )
        is TupleLit -> checkTupleLit(expr, expected)
        }
        if (type.kind == TypeKind.STRUCT && !allowStruct && !isValueStruct(type)) {
            throw SemaException("A struct value is not first class")
        }
        if (type.kind == TypeKind.TUPLE && tupleValueRoot !== expr &&
            !(expected?.kind == TypeKind.TUPLE && expr is TupleLit)
        ) {
            throw SemaException("A tuple value is not first class")
        }
        return type
    }

    private fun checkTupleLit(expr: TupleLit, expected: WolinType?): WolinType {
        if (expected?.kind != TypeKind.TUPLE) {
            throw SemaException("Tuple literal is only allowed as a tuple return value")
        }
        if (expr.elements.size != expected.tupleTypes.size) {
            throw SemaException(
                "Tuple literal has ${expr.elements.size} values but return type needs ${expected.tupleTypes.size}",
            )
        }
        expr.elements.forEachIndexed { index, element ->
            val elementType = checkExpr(element, expected.tupleTypes[index])
            if (!sameType(elementType, expected.tupleTypes[index])) {
                throw SemaException("Tuple element is $elementType, expected ${expected.tupleTypes[index]}")
            }
        }
        expr.type = expected
        return expected
    }

    private fun checkIsCheck(expr: IsCheck): WolinType {
        val valueType = checkExpr(expr.value, null)
        if (valueType.kind != TypeKind.TRAIT) {
            throw SemaException("Type test requires a trait value, not $valueType")
        }
        resolveType(expr.targetType)
        validateCastTarget(expr.targetType, valueType.traitName ?: error("Trait type has no name"), "test")
        return Types.bool.also { expr.type = it }
    }

    private fun checkAsCast(expr: AsCast): WolinType {
        val valueType = checkExpr(expr.value, null)
        if (valueType.kind != TypeKind.TRAIT) {
            throw SemaException("Type cast requires a trait value, not $valueType")
        }
        resolveType(expr.targetType)
        validateCastTarget(expr.targetType, valueType.traitName ?: error("Trait type has no name"), "cast")
        return expr.targetType.also { expr.type = it }
    }

    private fun validateCastTarget(target: WolinType, sourceTrait: String, label: String) {
        when (target.kind) {
            TypeKind.STRUCT -> {
                val owner = structDeclOf(target)
                    ?: throw SemaException("Unknown struct $target")
                if (!implementsTrait(owner, sourceTrait)) {
                    throw SemaException("Struct ${owner.name} does not implement trait $sourceTrait")
                }
            }
            TypeKind.TRAIT -> {
                val targetName = target.traitName
                    ?: throw SemaException("Trait type has no name")
                when {
                    targetName == sourceTrait -> Unit
                    isSubTrait(sourceTrait, targetName) -> Unit
                    isSubTrait(targetName, sourceTrait) ->
                        throw SemaException("Downcast from trait $sourceTrait to trait $targetName is not supported")
                    else ->
                        throw SemaException("Trait $targetName is not a supertrait of $sourceTrait")
                }
            }
            else -> throw SemaException(
                "Type $label target must be a trait or struct, not $target",
            )
        }
    }

    /**
     * Checks each interpolation part and bounds the fixed text. A `string`
     * part contributes no fixed bytes: its runtime length is capped by the
     * 255-byte result buffer at emit time.
     */
    private fun checkStringTemplate(expr: StringTemplate): WolinType {
        var fixed = 0
        for (part in expr.parts) when (part) {
            is Ast.StringTemplate.Literal -> {
                if (part.bytes.any { it == 0.toByte() }) {
                    throw SemaException("NUL is not allowed in a string template")
                }
                fixed += part.bytes.size
            }
            is Ast.StringTemplate.Value -> {
                val type = checkExpr(part.expr, null)
                fixed += when (type.kind) {
                    TypeKind.UBYTE -> 3
                    TypeKind.BYTE -> 4
                    TypeKind.UWORD -> 5
                    TypeKind.WORD -> 6
                    TypeKind.UDWORD -> 10
                    TypeKind.DWORD -> 11
                    TypeKind.BOOL -> 5
                    TypeKind.STRING -> 0
                    TypeKind.ARRAY -> {
                        if (type.elementType?.kind != TypeKind.UBYTE) {
                            throw SemaException(
                                "Unsupported construct: $type in string interpolation",
                            )
                        }
                        if (isVolatileSliceSource(part.expr)) {
                            throw SemaException(
                                "Volatile byte array cannot be used in string interpolation",
                            )
                        }
                        0
                    }
                    TypeKind.FLOAT -> 16
                    else -> throw SemaException(
                        "Unsupported construct: $type in string interpolation",
                    )
                }
            }
        }
        if (fixed > 255) {
            throw SemaException("String interpolation is limited to 255 bytes")
        }
        return Types.string.also { expr.type = it }
    }

    /**
     * The symbol [name] refers to: the scope first, then the imports.
     *
     * A wildcard import (`import a.b.*`) brings in names that are not known
     * until one is used, so the import is consulted when the scope has no
     * declaration of the name.
     */
    private fun lookup(name: String): Symbol? {
        val activeConstScope = resolvingConstantsScope
        if (activeConstScope != null) {
            val localSym = scope.lookup(name)
            if (localSym is Symbol.DataSymbol) return localSym
            findVisibleGlobal(name, activeConstScope)?.let { (global, ownerScope) ->
                if (global.isConst || global.enumDecl != null) {
                    ensureConstGlobalResolved(global, ownerScope)
                } else if (global.type.kind == TypeKind.UNIT) {
                    // A non-const global without a type annotation has not been checked yet;
                    // reject constant usage directly instead of leaking `unit` into expression typing.
                    throw SemaException("A const declaration must be initialised with a constant expression", global.line)
                }
                return dataSymbolFor(global, ownerScope.mangledPrefix)
            }
        }
        val symbol = scope.lookup(name)
        val program = program ?: return symbol
        val existingFns = when (symbol) {
            is Symbol.FunSymbol -> listOf(symbol)
            is Symbol.FunOverloadSet -> symbol.candidates
            null -> emptyList()
            else -> return symbol
        }
        val wildcardImports = fileImports.filter { it.path.endsWith(".*") }
        val wildcardFns = if (wildcardImports.isEmpty()) {
            emptyList()
        } else {
            importResolver.resolveFunctions(name, wildcardImports, program, currentFile)
        }
        if (symbol != null && wildcardFns.isEmpty()) return symbol
        if (symbol == null) {
            return importResolver.resolve(name, fileImports, program, currentFile)
        }
        val combined = mutableListOf<Symbol.FunSymbol>()
        val seen = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<FunDecl, Boolean>(),
        )
        for (fn in existingFns + wildcardFns) {
            if (seen.add(fn.decl)) combined += fn
        }
        return when (combined.size) {
            0 -> null
            1 -> combined.single()
            else -> Symbol.FunOverloadSet(combined)
        }
    }

    private fun checkVarRef(expr: VarRef, expected: WolinType? = null): WolinType {
        val symbol = lookup(expr.name)
            ?: throw SemaException("Unknown variable ${expr.name}")
        when (symbol) {
            is Symbol.DataSymbol -> {
                recordCapture(symbol, expr.name)
                if (symbol.type.isOwnerType) ownership.use(symbol, expr.name)
                expr.type = if (symbol.type.isManagedType &&
                    symbol.type.nullable && ownership.isNonNull(symbol)
                ) {
                    symbol.type.copy(nullable = false)
                } else {
                    symbol.type
                }
            }
            // A function name used as a typed function value takes its function signature;
            // otherwise it yields its raw 16-bit `uword` address.
            is Symbol.FunSymbol -> {
                expr.type = if (expected?.kind == TypeKind.FUNCTION) {
                    functionTypeOf(symbol.decl)
                } else {
                    Types.uword
                }
            }
            is Symbol.FunOverloadSet ->
                throw SemaException("Ambiguous function reference ${expr.name}")
            is Symbol.StructSymbol ->
                throw SemaException("Struct ${symbol.decl.name} is a type, not a value")
            is Symbol.EnumSymbol ->
                throw SemaException("Enum ${symbol.decl.name} is a type, not a value")
        }
        resolved[expr] = symbol
        return expr.type
    }

    /** `this` is the receiver of the impl method or extension function being checked. */
    private fun checkThis(expr: ThisRef): WolinType {
        val type = currentThisType
            ?: throw SemaException("this is only available in an impl method or extension function")
        expr.type = type
        return expr.type
    }

    /**
     * Whether [expr] is an integer literal that takes its type from context: a
     * literal, or one with a single sign prefix. The `-`/`+` unary arms type such
     * an operand from the expected type, so `wordValue == -1` compares `word`s,
     * exactly like `wordValue == 1`.
     */
    private fun isContextualIntLiteral(expr: Expr): Boolean =
        expr is IntLit ||
            (expr is UnaryOp && (expr.op == "-" || expr.op == "+") && expr.operand is IntLit)

    private fun checkUnary(expr: UnaryOp, expected: WolinType?): WolinType {
        when (expr.op) {
            "-" -> {
                val operand = expr.operand
                if (operand is IntLit) {
                    val type = literalType(-operand.value, expected)
                    operand.type = type
                    expr.type = type
                } else {
                    val type = checkExpr(operand, null)
                    requireNumeric(type, expr.op)
                    expr.type = enumBaseType(type)
                }
            }

            "+" -> {
                val operand = expr.operand
                if (operand is IntLit) {
                    val type = literalType(operand.value, expected?.takeIf { it.isInteger })
                    operand.type = type
                    expr.type = type
                } else {
                    val type = checkExpr(operand, null)
                    requireNumeric(type, expr.op)
                    expr.type = enumBaseType(type)
                }
            }

            "!" -> {
                requireBool(checkExpr(expr.operand, null), expr.op)
                expr.type = Types.bool
            }

            "~" -> {
                val operand = expr.operand
                if (operand is IntLit) {
                    val type = literalType(operand.value, expected?.takeIf { it.isBitwise }, allowWidth = true)
                    operand.type = type
                    expr.type = type
                } else {
                    val type = checkExpr(operand, expected?.takeIf { it.isBitwise })
                    if (!type.isBitwise) {
                        throw SemaException("Operator ~ is not defined for $type")
                    }
                    expr.type = enumBaseType(type)
                }
            }

            "++", "--" -> {
                val type = checkExpr(expr.operand, null)
                if (!type.isInteger) {
                    throw SemaException("Operator ${expr.op} is not defined for $type")
                }
                rejectUpdate(expr.operand, if (expr.op == "++") "increment" else "decrement")
                expr.type = enumBaseType(type)
            }

            else -> throw SemaException("Unknown operator ${expr.op}")
        }
        return expr.type
    }

    private fun isContextualBranchBody(stmts: List<Stmt>): Boolean {
        if (stmts.isEmpty()) return false
        if (branchTerminates(stmts)) return true
        val exprStmt = stmts.last() as? ExprStmt ?: return false
        return isContextualExpr(exprStmt.expr)
    }

    /**
     * Whether [expr] has no concrete non-literal type of its own and should
     * absorb an expected integer type from its binary peer or enclosing target:
     * an integer literal (optionally signed), or an `if`/`when` expression whose
     * value-producing branches are all contextual.
     */
    private fun isContextualExpr(expr: Expr): Boolean = when {
        isContextualIntLiteral(expr) -> true
        expr is IfExpr -> expr.otherwise.isNotEmpty() &&
            isContextualBranchBody(expr.then) &&
            isContextualBranchBody(expr.otherwise) &&
            !(branchTerminates(expr.then) && branchTerminates(expr.otherwise))
        expr is WhenExpr -> expr.entries.isNotEmpty() &&
            expr.entries.all { isContextualBranchBody(it.body) } &&
            expr.entries.any { !branchTerminates(it.body) }
        else -> false
    }

    private fun checkBinary(expr: BinaryOp, expected: WolinType?): WolinType {
        val left = expr.left
        val right = expr.right

        if (expr.op == "&&" || expr.op == "||") {
            val leftType = checkExpr(left, null)
            requireBool(leftType, expr.op)
            val leftFacts = conditionFacts(left)
            val savedNull = ownership.snapshotNull()
            ownership.applyNonNull(if (expr.op == "&&") leftFacts.whenTrue else leftFacts.whenFalse)
            val rightType = try {
                checkExpr(right, null)
            } finally {
                ownership.restoreNull(savedNull)
            }
            requireBool(rightType, expr.op)
            expr.type = Types.bool
            return expr.type
        }

        // A literal (or a literal-backed if/when expression) takes the type of
        // the operand it is combined with, so `uwordValue + 1` and
        // `(if (flag) 1 else 0) + wordValue` use the peer's type instead of
        // defaulting to `ubyte`. A bitmask is a bit pattern, so it may use the
        // operand's full width: `wordValue & 0xFF00` keeps the high byte.
        val bitwise = expr.op == "&" || expr.op == "|" || expr.op == "xor"
        val isShift = expr.op == "shl" || expr.op == "shr" || expr.op == "ushr"
        val isComparison = expr.op == "==" || expr.op == "!=" || expr.op == "<" ||
            expr.op == "<=" || expr.op == ">" || expr.op == ">="
        val operandExpected = if (!isComparison && expected != null && expected.isInteger) expected else null
        val leftType: WolinType
        val rightType: WolinType
        when {
            left is IntLit && !isContextualExpr(right) && right !is RealLit -> {
                rightType = checkExpr(right, null)
                leftType = checkContextualIntLiteral(left, rightType, bitwise)
            }
            right is IntLit && !isContextualExpr(left) && left !is RealLit -> {
                leftType = checkExpr(left, null)
                rightType = checkContextualIntLiteral(right, leftType, bitwise)
            }
            isContextualIntLiteral(right) && !isContextualExpr(left) && left !is RealLit -> {
                leftType = checkExpr(left, null)
                rightType = if (leftType.isInteger) checkExpr(right, leftType) else checkExpr(right, null)
            }
            isContextualIntLiteral(left) && !isContextualExpr(right) && right !is RealLit -> {
                rightType = checkExpr(right, null)
                leftType = if (rightType.isInteger) checkExpr(left, rightType) else checkExpr(left, null)
            }
            isShift && isContextualIntLiteral(left) && isContextualIntLiteral(right) -> {
                // With no expected type, the value takes smallestType and the
                // count takes the value's type: the count must fit the width.
                leftType = checkExpr(left, null)
                rightType = checkExpr(right, leftType)
            }
            !isShift && isContextualIntLiteral(left) && isContextualIntLiteral(right) -> {
                val lt = checkExpr(left, null)
                val rt = checkExpr(right, null)
                if (lt.kind != rt.kind && lt.isInteger && rt.isInteger) {
                    val rv = literalValue(right)
                    val lv = literalValue(left)
                    val rFitsL = if (bitwise) fitsWidth(rv, lt) else fits(rv, lt)
                    val lFitsR = if (bitwise) fitsWidth(lv, rt) else fits(lv, rt)
                    when {
                        rFitsL && !lFitsR -> {
                            leftType = lt
                            rightType = checkExpr(right, lt)
                        }
                        lFitsR && !rFitsL -> {
                            rightType = rt
                            leftType = checkExpr(left, rt)
                        }
                        rFitsL -> {
                            leftType = lt
                            rightType = checkExpr(right, lt)
                        }
                        else -> {
                            leftType = lt
                            rightType = rt
                        }
                    }
                } else {
                    leftType = lt
                    rightType = rt
                }
            }
            isContextualExpr(left) && !isContextualExpr(right) && right !is RealLit -> {
                rightType = checkExpr(right, null)
                leftType = if (rightType.isInteger) checkExpr(left, rightType) else checkExpr(left, null)
            }
            isContextualExpr(right) && !isContextualExpr(left) && left !is RealLit -> {
                leftType = checkExpr(left, null)
                rightType = if (leftType.isInteger) checkExpr(right, leftType) else checkExpr(right, null)
            }
            isContextualExpr(left) && isContextualExpr(right) -> {
                if (isShift) {
                    leftType = checkExpr(left, operandExpected)
                    rightType = if (leftType.isInteger) checkExpr(right, leftType) else checkExpr(right, null)
                } else {
                    leftType = checkExpr(left, operandExpected)
                    rightType = checkExpr(right, operandExpected ?: leftType.takeIf { it.isInteger })
                }
            }
            else -> {
                leftType = checkExpr(left, null)
                rightType = checkExpr(right, null)
            }
        }

        if (leftType.kind == TypeKind.TRAIT || rightType.kind == TypeKind.TRAIT) {
            throw SemaException("Operator ${expr.op} is not defined for trait values")
        }
        if (leftType.kind == TypeKind.STRUCT || rightType.kind == TypeKind.STRUCT) {
            throw SemaException("Operator ${expr.op} is not defined for struct values")
        }
        when (expr.op) {
            "&&", "||" -> {
                requireBool(leftType, expr.op)
                requireBool(rightType, expr.op)
                expr.type = Types.bool
            }

            "==", "!=" -> {
                val nullLeft = left is NullLit
                val nullRight = right is NullLit
                if (nullLeft != nullRight) {
                    val other = if (nullLeft) right else left
                    val otherType = if (nullLeft) rightType else leftType
                    val declaredType = when (other) {
                        is VarRef -> (resolved[other] as? Symbol.DataSymbol)?.type ?: otherType
                        else -> otherType
                    }
                    if (declaredType.isManagedType && declaredType.nullable) {
                        if (other !is VarRef) {
                            throw SemaException(
                                "nullable owner must be bound to a local variable before checking",
                            )
                        }
                        expr.type = Types.bool
                        return expr.type
                    }
                }
                if (leftType.isManagedType || rightType.isManagedType) {
                    val label = if (leftType.isRcType || rightType.isRcType) "Rc values" else "own values"
                    throw SemaException("Operator ${expr.op} is not defined for $label")
                }
                if (leftType.kind != rightType.kind) {
                    throw SemaException("Attempt reassign $leftType $rightType")
                }
                expr.type = Types.bool
            }

            "<", "<=", ">", ">=" -> {
                if (leftType.kind != rightType.kind) {
                    throw SemaException("Attempt reassign $leftType $rightType")
                }
                requireNumeric(leftType, expr.op)
                requireNumeric(rightType, expr.op)
                expr.type = Types.bool
            }

            "+", "-", "*", "/", "%" -> {
                if (leftType.kind != rightType.kind) {
                    throw SemaException("Attempt reassign $leftType $rightType")
                }
                requireNumeric(leftType, expr.op)
                requireNumeric(rightType, expr.op)
                expr.type = enumBaseType(leftType)
            }

            "&", "|", "xor" -> {
                if (leftType.kind != rightType.kind) {
                    throw SemaException("Attempt reassign $leftType $rightType")
                }
                if (!leftType.isBitwise) {
                    throw SemaException("Operator ${expr.op} is not defined for $leftType")
                }
                expr.type = enumBaseType(leftType)
            }

            "shl", "shr", "ushr" -> {
                if (leftType.kind != rightType.kind) {
                    throw SemaException("Attempt reassign $leftType $rightType")
                }
                if (!leftType.isBitwise) {
                    throw SemaException("Operator ${expr.op} is not defined for $leftType")
                }
                checkShiftCount(right, leftType)
                expr.type = enumBaseType(leftType)
            }

            else -> throw SemaException("Unknown operator ${expr.op}")
        }
        return expr.type
    }

    private fun checkAssign(expr: Assign): WolinType {
        if (expr.value is Ast.ArrayLiteral) {
            throw SemaException("Array literal can only initialise a declaration")
        }
        when (val target = expr.target) {
            is VarRef -> {
                val symbol = lookup(target.name)
                    ?: throw SemaException("Unknown variable ${target.name}")
                val data = symbol as? Symbol.DataSymbol
                    ?: throw SemaException("Cannot assign to function ${target.name}")
                if (data.isVal) {
                    throw SemaException("Cannot assign to val ${target.name}")
                }
                recordCapture(data, target.name)
                resolved[target] = symbol
                target.type = data.type

                if (data.type.kind == TypeKind.ARRAY && typeHoldsOwn(data.type)) {
                    throw SemaException("Cannot assign an owning array; assign elements instead")
                }
                checkAssignedValue(expr, data.type)
                if (data.type.isSlice) {
                    if (isReadOnlySliceSource(expr.value)) {
                        throw SemaException("Cannot assign read-only view to mutable var slice ${target.name}")
                    }
                    if (!data.isVolatile && isVolatileSliceSource(expr.value)) {
                        throw SemaException("Cannot assign volatile array to non-volatile slice ${target.name}")
                    }
                }
                if (data.type.isOwnerType) {
                    validateOwnMoveSource(expr.value)
                    moveOwnValue(expr.value)
                    ownership.reown(data)
                    updateNullableOwnerFact(data, expr.value)
                } else if (data.type.isRcType) {
                    if (expr.op != "=") {
                        throw SemaException("Operator ${expr.op} is not defined for ${data.type}")
                    }
                    validateRcSource(expr.value)
                    if (ownership.isBorrowed(data)) {
                        throw SemaException("cannot reassign ${target.name} while it is borrowed")
                    }
                    updateNullableOwnerFact(data, expr.value)
                }
                val assignedLits = collectExprLits(expr.value)
                if (assignedLits.isNotEmpty()) {
                    taintedLitsByLocal.getOrPut(data) {
                        java.util.Collections.newSetFromMap(IdentityHashMap())
                    }.addAll(assignedLits)
                }
                if (data.lambdaDepth == 0) {
                    tryPromoteEscapingClosures(expr.value, "be stored in global ${target.name}")
                }
                exprCapturingBorrowDepth(expr.value)?.let { reqDepth ->
                    if (data.lambdaDepth == 0) {
                        throw SemaException("Capturing lambda cannot be stored in global ${target.name}")
                    }
                    if (data.borrowDepth < reqDepth) {
                        throw SemaException("Capturing lambda cannot outlive its reuRead/reuWrite block")
                    }
                    capturingVars[data] = maxOf(capturingVars[data] ?: 0, reqDepth)
                }
                expr.type = data.type
            }

            is ArrayAccess -> {
                val valRoot = valRootOf(target)
                if (valRoot != null) {
                    val sym = lookup(valRoot) as? Symbol.DataSymbol
                    val kind = if (sym?.isConst == true) "constant" else "val"
                    throw SemaException("Cannot assign to $kind $valRoot")
                }
                val arrayType = checkExpr(target.array, null)
                if (arrayType.kind != TypeKind.ARRAY) {
                    throw SemaException("Cannot assign to a value that is not an array")
                }
                valFieldOf(target.array)?.let { field ->
                    throw SemaException("Cannot assign to val field ${field.name}")
                }
                if (isReadOnlySliceSource(target.array)) {
                    throw SemaException("Cannot assign to read-only view")
                }
                val indexType = checkExpr(target.index, null)
                if (!indexType.isInteger) {
                    throw SemaException("Array index must be an integer, not $indexType")
                }
                target.type = arrayType.elementType ?: Types.unit
                if (target.type.kind == TypeKind.STRUCT && !isValueStruct(target.type)) {
                    throw SemaException("Cannot assign a struct value; assign a field instead")
                }

                checkAssignedValue(expr, target.type)
                if (target.type.isOwnerType) {
                    if (expr.op != "=") {
                        throw SemaException("Operator ${expr.op} is not defined for ${target.type}")
                    }
                    validateOwnMoveSource(expr.value)
                    moveOwnValue(expr.value)
                } else if (target.type.isRcType) {
                    if (expr.op != "=") {
                        throw SemaException("Operator ${expr.op} is not defined for ${target.type}")
                    }
                    validateRcSource(expr.value)
                }
                val rootSym = (target.array as? VarRef)?.let { resolved[it] as? Symbol.DataSymbol }
                if (rootSym != null) {
                    val assignedLits = collectExprLits(expr.value)
                    if (assignedLits.isNotEmpty()) {
                        taintedLitsByLocal.getOrPut(rootSym) {
                            java.util.Collections.newSetFromMap(IdentityHashMap())
                        }.addAll(assignedLits)
                    }
                }
                if (rootSym == null || rootSym.lambdaDepth == 0 || rootSym.isParam) {
                    tryPromoteEscapingClosures(expr.value, "be stored in escaping array")
                }
                exprCapturingBorrowDepth(expr.value)?.let { reqDepth ->
                    if (rootSym == null || rootSym.lambdaDepth == 0 || rootSym.isParam) {
                        throw SemaException("Capturing lambda cannot be stored in escaping array")
                    }
                    if (rootSym.borrowDepth < reqDepth) {
                        throw SemaException("Capturing lambda cannot outlive its reuRead/reuWrite block")
                    }
                    capturingVars[rootSym] = maxOf(capturingVars[rootSym] ?: 0, reqDepth)
                }
                expr.type = target.type
            }

            is MemberAccess -> {
                val receiver = target.receiver
                if (receiver is VarRef) {
                    val symbol = lookup(receiver.name)
                    if (symbol is Symbol.EnumSymbol) {
                        throw SemaException(
                            "Cannot assign to enum entry ${symbol.decl.name}.${target.name}"
                        )
                    }
                }
                val receiverType = checkExpr(target.receiver, null, allowStruct = true)
                checkOwnReceiver(target.receiver, receiverType)
                // A `val` struct is immutable; its fields are its storage. Writing a
                // field of an owned pointee does not rewrite the handle and stays allowed.
                val valRoot = valRootOf(target)
                if (valRoot != null) {
                    throw SemaException("Cannot assign to val $valRoot")
                }
                valFieldOf(target.receiver)?.let { roField ->
                    throw SemaException("Cannot assign to val field ${roField.name}")
                }
                val owner = receiverStructDecl(receiverType)
                    ?: throw SemaException("Cannot access member ${target.name} of $receiverType")
                val field = owner.fields.firstOrNull { it.name == target.name }
                    ?: throw SemaException("Unknown field ${target.name} in ${owner.name}")
                requireFieldVisible(field, owner)
                if (field.isVal) {
                    throw SemaException("Cannot assign to val field ${field.name}")
                }
                if (field.type.kind == TypeKind.ARRAY) {
                    throw SemaException(
                        "Cannot assign an array field; assign an element instead",
                    )
                }
                target.owner = owner
                target.type = field.type
                checkAssignedValue(expr, field.type)
                if (field.type.isOwnerType) {
                    if (expr.op != "=") {
                        throw SemaException("Operator ${expr.op} is not defined for ${field.type}")
                    }
                    validateOwnMoveSource(expr.value)
                    moveOwnValue(expr.value)
                } else if (field.type.isRcType) {
                    if (expr.op != "=") {
                        throw SemaException("Operator ${expr.op} is not defined for ${field.type}")
                    }
                    validateRcSource(expr.value)
                }
                tryPromoteEscapingClosures(expr.value, "be stored in struct field ${target.name}")
                if (exprCapturingBorrowDepth(expr.value) != null) {
                    throw SemaException("Capturing lambda cannot be stored in struct field ${target.name}")
                }
                expr.type = field.type
            }

            else -> throw SemaException("Invalid assignment target")
        }
        return expr.type
    }

    /**
     * Rejects `++`/`--` on storage that cannot be updated.
     *
     * A `const` has no storage at all, and a `val` — a parameter included,
     * since a parameter is a `val` — cannot be reassigned. An array element
     * stays writable when the array is a `val`: the `val` is the reference,
     * not the elements.
     */
    private fun rejectUpdate(target: Expr, what: String) {
        if (target is ArrayAccess && target.array.type.kind != TypeKind.ARRAY) {
            throw SemaException("Cannot $what a value that is not an array")
        }
        val name = when (target) {
            is VarRef -> target.name
            is MemberAccess, is ArrayAccess -> valRootOf(target)
            else -> null
        }
        if (name == null) {
            valFieldOf(target)?.let { field ->
                throw SemaException("Cannot $what a val field ${field.name}")
            }
            if (target is ArrayAccess && isReadOnlySliceSource(target.array)) {
                throw SemaException("Cannot $what a read-only view")
            }
            return
        }
        if (name == "this") {
            throw SemaException("Cannot $what a val this")
        }
        val symbol = lookup(name) as? Symbol.DataSymbol ?: return
        when {
            symbol.constValue != null -> throw SemaException("Cannot $what a constant $name")
            symbol.isVal -> throw SemaException("Cannot $what a val $name")
        }
    }

    /**
     * The `val` variable whose struct storage an lvalue writes through, or
     * null when the write is allowed. A member of a `val` struct is its
     * storage, so it is immutable; an element of a top-level `val` array is
     * not, because the array itself is the reference. An element of an array
     * *field* is storage in the struct, so a `val` root still closes it.
     */
    private fun valRootOf(target: Expr): String? {
        if (target is ArrayAccess && target.array is VarRef) {
            val symbol = lookup(target.array.name) as? Symbol.DataSymbol
            if (symbol?.isConst == true || symbol?.isReadOnlyElements == true) return target.array.name
        }
        if (target is ArrayAccess && target.array is ThisRef && currentThisIsVal &&
            (target.array.type.isSlice || target.array.type.kind == TypeKind.STRING)
        ) {
            return "this"
        }
        val member = when (target) {
            is MemberAccess -> target
            is ArrayAccess -> target.array as? MemberAccess
            else -> null
        } ?: return null
        return valRootOfReceiver(member.receiver)
    }

    private fun valFieldOf(expr: Expr): GlobalDecl? {
        if (expr.type.isManagedType) return null
        return when (expr) {
            is MemberAccess -> {
                val field = expr.owner?.fields?.firstOrNull { it.name == expr.name }
                if (field?.isVal == true) field else valFieldOf(expr.receiver)
            }
            is ArrayAccess -> valFieldOf(expr.array)
            else -> null
        }
    }

    private fun valRootOfReceiver(receiver: Expr): String? = when (receiver) {
        is MemberAccess -> if (receiver.type.isManagedType) null else valRootOfReceiver(receiver.receiver)
        is ArrayAccess -> if (receiver.type.isManagedType) null else when (val array = receiver.array) {
            is MemberAccess -> if (array.type.isManagedType) null else valRootOfReceiver(array.receiver)
            is ThisRef -> if (currentThisIsVal && array.type.isSlice) "this" else null
            is VarRef -> {
                val symbol = lookup(array.name) as? Symbol.DataSymbol
                array.name.takeIf { symbol?.isConst == true || symbol?.isReadOnlyElements == true }
            }
            is SliceExpr -> valRootOfReceiver(array)
            else -> null
        }
        is ThisRef -> if (currentThisIsVal) "this" else null
        is SliceExpr -> when (val arr = receiver.array) {
            is MemberAccess -> valRootOfReceiver(arr.receiver)
            is ThisRef -> if (currentThisIsVal && (arr.type.isSlice || arr.type.kind == TypeKind.STRING)) "this" else null
            is VarRef -> {
                val symbol = lookup(arr.name) as? Symbol.DataSymbol
                arr.name.takeIf { symbol?.isConst == true || symbol?.isReadOnlyElements == true }
            }
            is SliceExpr -> valRootOfReceiver(arr)
            else -> null
        }
        is VarRef -> {
            val symbol = lookup(receiver.name) as? Symbol.DataSymbol
            // An owner's binding is `val`, but its object's fields stay
            // writable through the handle.
            receiver.name.takeIf { symbol?.isVal == true && !symbol.type.isManagedType }
        }
        else -> null
    }

    /**
     * Checks a value assigned to a trait-typed storage: either another trait
     * value of the same trait, or a struct that implements the trait.
     *
     * The value is checked with [target] as the expected type, so a call
     * whose result type is only known from its context sees the trait.
     */
    private fun checkTraitValue(value: Expr, target: WolinType) {
        val valueType = checkExpr(value, target, allowStruct = true)
        checkTraitAssignable(valueType, target)
    }

    /** Resolves a trait declaration by [name] in the current scope or whole program. */
    private fun traitDeclOf(name: String?): TraitDecl? =
        name?.let { traitTypes[it] ?: program?.traits?.firstOrNull { t -> t.name == it } }

    /** Whether trait [subName] equals or inherits from [supName]. */
    private fun isSubTrait(subName: String, supName: String): Boolean =
        subName == supName || traitDeclOf(subName)?.ancestorTraits?.any { it.name == supName } == true

    /** Whether a value of [source] is assignable to [target] (including trait coercion/upcast). */
    private fun isAssignable(source: WolinType, target: WolinType): Boolean {
        if (target.kind != TypeKind.TRAIT) return assignableTo(source, target)
        val targetName = target.traitName ?: return false
        return when (source.kind) {
            TypeKind.TRAIT -> isSubTrait(source.traitName ?: return false, targetName)
            TypeKind.STRUCT -> {
                val owner = structDeclOf(source) ?: return false
                implementsTrait(owner, targetName)
            }
            else -> false
        }
    }

    /**
     * Unifies branch result types: returns the shared type when identical, or
     * the most specific common supertrait when all branches are trait values.
     */
    private fun unifyBranchTypes(types: List<WolinType>): WolinType {
        if (types.isEmpty()) return Types.unit
        val first = types.first()
        if (types.all { sameType(it, first) }) return first
        if (types.all { it.kind == TypeKind.TRAIT && it.traitName != null }) {
            val firstDecl = traitDeclOf(first.traitName) ?: return Types.unit
            val candidates = listOf(firstDecl) + firstDecl.ancestorTraits.reversed()
            val common = candidates.firstOrNull { cand ->
                types.all { isSubTrait(it.traitName!!, cand.name) }
            }
            if (common != null) return WolinType(TypeKind.TRAIT, traitName = common.name)
        }
        return Types.unit
    }

    /**
     * Whether a value of type [valueType] may be stored in a trait-typed
     * position of type [target]: a trait assignable to [target], or a struct
     * that implements the trait.
     */
    private fun checkTraitAssignable(valueType: WolinType, target: WolinType) {
        val traitName = target.traitName
            ?: throw SemaException("Trait type has no name")
        when (valueType.kind) {
            TypeKind.TRAIT -> {
                val sourceName = valueType.traitName ?: throw SemaException("Trait type has no name")
                if (!isSubTrait(sourceName, traitName)) {
                    throw SemaException("Attempt reassign $target $valueType")
                }
            }
            TypeKind.STRUCT -> {
                val owner = structDeclOf(valueType)
                    ?: throw SemaException("Unknown struct $valueType")
                if (!implementsTrait(owner, traitName)) {
                    throw SemaException("Struct ${owner.name} does not implement trait $traitName")
                }
            }
            TypeKind.REU_OWN -> throw SemaException("reuOwn T cannot be used as a trait value")
            TypeKind.RC -> throw SemaException("Rc<T> cannot be used as a trait value")
            else -> throw SemaException("Attempt reassign $target $valueType")
        }
    }

    /** Whether [struct] has an `impl Struct : Trait` for [traitName]. */
    private fun implementsTrait(struct: StructDecl, traitName: String): Boolean =
        implementedTraits[struct]?.any { it.name == traitName } == true

    /**
     * Checks the value of an assignment against the target's type, according to
     * the assignment operator:
     *
     * - `=` — the value's type must equal the target's type.
     * - `+=`, `-=`, `*=`, `/=`, `%=` — read-modify-write: the arithmetic rule
     *   applies, so the value has the target's type. An integer literal takes
     *   the target's type contextually; any other value of a different type is
     *   an error, because there is no promotion.
     * - `:=`, `.=`, `&=`, `|=` — a bit mask: the value is an integer, but it
     *   need not have the target's type; it only has to fit the target's width.
     */
    private fun checkAssignedValue(expr: Assign, targetType: WolinType) {
        if (targetType.kind == TypeKind.TRAIT) {
            if (expr.op != "=") {
                throw SemaException("Operator ${expr.op} is not defined for $targetType")
            }
            checkTraitValue(expr.value, targetType)
            return
        }
        if (targetType.kind == TypeKind.STRUCT) {
            if (!isValueStruct(targetType)) {
                throw SemaException("A struct value is not first class")
            }
            if (expr.op != "=") {
                throw SemaException("Operator ${expr.op} is not defined for $targetType")
            }
            val valueType = checkExpr(expr.value, targetType)
            if (!sameType(valueType, targetType)) {
                throw SemaException("Attempt reassign $targetType $valueType")
            }
            return
        }
        when (expr.op) {
            "=" -> {
                val valueType = checkExpr(expr.value, targetType)
                requireNullableOwnerGate(valueType, targetType)
                if (!assignableTo(valueType, targetType)) {
                    throw SemaException("Attempt reassign $targetType $valueType")
                }
            }

            "+=", "-=", "*=", "/=", "%=" -> {
                requireNumeric(targetType, expr.op)
                // An integer literal takes an *integer* target's type
                // contextually. A float target does not take an integer
                // literal — that would be a promotion, and there is none.
                val expected = if (targetType.isInteger) targetType else null
                val valueType = checkExpr(expr.value, expected)
                if (!sameType(valueType, targetType)) {
                    throw SemaException("Attempt reassign $targetType $valueType")
                }
            }

            ":=", ".=", "&=", "|=" -> {
                if (!targetType.isInteger) {
                    throw SemaException("Operator ${expr.op} is not defined for $targetType")
                }
                val valueType = checkExpr(expr.value, null)
                if (!valueType.isInteger) {
                    throw SemaException("Operator ${expr.op} is not defined for $valueType")
                }
                val literal = maskLiteral(expr.value)
                if (literal != null && !fitsWidth(literal, targetType)) {
                    throw SemaException("Value out of range")
                }
            }

            else -> throw SemaException("Unknown assignment operator ${expr.op}")
        }
    }

    /** All extension functions named [name] visible in the current file (same file, same package, imports). */
    private fun lookupExtensions(name: String): List<Symbol.FunSymbol> {
        val result = mutableListOf<Symbol.FunSymbol>()
        val seen = java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
        fun add(fn: FunDecl, prefix: String) {
            if (fn.receiverType != null && fn.name == name && seen.add(fn)) {
                result += Symbol.FunSymbol(fn, prefix)
            }
        }
        val file = currentFile
        if (file != null) {
            file.functions.forEach { add(it, file.mangledPrefix) }
        }
        val prog = program
        if (prog != null) {
            if (file != null) {
                prog.files.filter { it.packageName == file.packageName && it !== file }.forEach { other ->
                    other.functions
                        .filter { isVisibleFrom(it.visibility, other, file) }
                        .forEach { add(it, other.mangledPrefix) }
                }
            }
            importResolver.resolveExtensionFunctions(name, fileImports, prog, file).forEach {
                add(it.decl, it.prefix)
            }
        }
        return result
    }

    /**
     * Specificity rank for matching [actual] receiver type against extension
     * receiver [target], or null if incompatible. Lower rank is more specific:
     * 0 = exact (or `own T` auto-borrowed to `T`), 1 = array/string -> slice,
     * 2 = trait / supertrait coercion.
     */
    private fun receiverMatchRank(actual: WolinType, target: WolinType): Int? = when {
        sameType(actual, target) -> 0
        actual.isManagedType && target.kind == TypeKind.STRUCT &&
            actual.elementType != null && sameType(actual.elementType, target) -> 0
        target.isSlice && assignableTo(actual, target) -> 1
        target.kind == TypeKind.TRAIT && isAssignable(actual, target) -> 2
        else -> null
    }

    private fun hasMatchingExtension(name: String, receiverType: WolinType, typeArgs: List<WolinType>): Boolean {
        val allExts = lookupExtensions(name)
        if (allExts.isEmpty()) return false
        if (typeArgs.isNotEmpty()) {
            return allExts.any { it.decl.typeParams.size == typeArgs.size }
        }
        return allExts.any { ext ->
            ext.decl.typeParams.isEmpty() &&
                ext.decl.receiverType?.let { receiverMatchRank(receiverType, it) } != null
        }
    }

    /**
     * Picks the most specific extension in [group] (candidates sharing the same
     * `(name, paramTypes)` signature), or returns the competing list when ambiguous.
     */
    private fun pickMostSpecificExtension(
        group: List<Pair<Symbol.FunSymbol, Int>>,
    ): Pair<Symbol.FunSymbol, List<Symbol.FunSymbol>?> {
        val minRank = group.minOf { it.second }
        val best = group.filter { it.second == minRank }
        if (best.size == 1) return best.single().first to null
        if (minRank == 2) {
            val minimal = best.filter { cand ->
                val candTrait = cand.first.decl.receiverType?.traitName ?: return@filter false
                best.none { other ->
                    val otherTrait = other.first.decl.receiverType?.traitName ?: return@none false
                    otherTrait != candTrait && isSubTrait(otherTrait, candTrait)
                }
            }
            if (minimal.size == 1) return minimal.single().first to null
            return minimal.first().first to minimal.map { it.first }
        }
        return best.first().first to best.map { it.first }
    }

    /**
     * Attempts to resolve `callee.receiver.<name>(...)` as a visible extension
     * function call. Returns the call's result type if matched, or null when no
     * visible extension applies (so the caller can report member errors).
     */
    private fun tryResolveExtensionCall(expr: Call, callee: MemberAccess, receiverType: WolinType): WolinType? {
        val allExts = lookupExtensions(callee.name)
        if (allExts.isEmpty()) return null
        val matched: List<Pair<Symbol.FunSymbol, Int>> = if (expr.typeArgs.isNotEmpty()) {
            val genericExts = allExts.filter { it.decl.typeParams.isNotEmpty() }
            if (genericExts.isEmpty()) return null
            val arityMatches = genericExts.filter { it.decl.typeParams.size == expr.typeArgs.size }
            if (arityMatches.isEmpty()) {
                if (genericExts.size == 1) {
                    instantiateGenericFun(genericExts.single().decl, expr.typeArgs, expr.line)
                }
                throw SemaException(
                    "No generic extension ${callee.name} takes ${expr.typeArgs.size} type arguments",
                    expr.line,
                )
            }
            val boundFailures = mutableListOf<BoundException>()
            val instantiated = mutableListOf<Pair<Symbol.FunSymbol, Int>>()
            for (candidate in arityMatches) {
                val mono = try {
                    instantiateGenericFun(candidate.decl, expr.typeArgs, expr.line)
                } catch (e: BoundException) {
                    boundFailures += e
                    continue
                }
                val recv = mono.decl.receiverType ?: continue
                val rank = receiverMatchRank(receiverType, recv)
                if (rank != null) {
                    instantiated += mono to rank
                }
            }
            if (instantiated.isEmpty()) {
                if (boundFailures.isNotEmpty()) throw boundFailures.first()
                throw SemaException(
                    "Extension function ${callee.name} cannot be called on receiver of type $receiverType",
                    expr.line,
                )
            }
            instantiated
        } else {
            val nonGeneric = allExts.filter { it.decl.typeParams.isEmpty() }
            val candidates = nonGeneric.mapNotNull { sym ->
                val rank = sym.decl.receiverType?.let { receiverMatchRank(receiverType, it) }
                if (rank != null) sym to rank else null
            }
            if (candidates.isEmpty()) {
                if (allExts.any { it.decl.typeParams.isNotEmpty() }) {
                    throw SemaException("Extension function ${callee.name} requires type arguments", expr.line)
                }
                return null
            }
            candidates
        }

        // Group by parameter signature, picking the most specific receiver per bucket.
        val buckets = mutableListOf<MutableList<Pair<Symbol.FunSymbol, Int>>>()
        for (entry in matched) {
            val bucket = buckets.firstOrNull { sameParams(it.first().first.decl, entry.first.decl) }
            if (bucket != null) bucket += entry else buckets += mutableListOf(entry)
        }
        val resolvedBuckets = buckets.map { pickMostSpecificExtension(it) }
        val chosenIdx = resolveOverload(callee.name, resolvedBuckets.map { it.first.decl }, expr)
        val (chosen, ambiguousGroup) = resolvedBuckets[chosenIdx]
        if (ambiguousGroup != null) {
            val receivers = ambiguousGroup.mapNotNull { it.decl.receiverType?.toString() }.distinct().joinToString(", ")
            throw SemaException(
                "Ambiguous extension function ${callee.name} for receiver $receiverType (defined for $receivers)",
                expr.line,
            )
        }
        val targetReceiver = chosen.decl.receiverType!!
        if (targetReceiver.isSlice && isVolatileSliceSource(callee.receiver)) {
            throw SemaException("Cannot pass volatile array to non-volatile slice receiver", expr.line)
        }
        if (receiverType.isManagedType) {
            borrowedOwnerRoot(callee.receiver)?.let(ownership::borrow)
        }
        recordCallEdge(chosen.decl)
        if (isHigherOrderInlineFun(chosen.decl)) {
            if (chosen.decl in visitingInlineHigherOrder) {
                throw SemaException("Higher-order inline function ${chosen.decl.name} cannot be recursive")
            }
            currentCheckingFun?.let { caller ->
                inlineCallEdges.getOrPut(caller) {
                    java.util.Collections.newSetFromMap(IdentityHashMap())
                }.add(chosen.decl)
            }
            expr.inlinedCallee = chosen.decl
            expr.inlinedCalleePrefix = chosen.prefix
        }
        expr.resolvedExtension = chosen.decl
        expr.extensionPrefix = chosen.prefix
        expr.receiverTraitTarget = coercedTraitTarget(receiverType, targetReceiver)
        expr.type = chosen.decl.retType ?: Types.unit
        return expr.type
    }

    private fun checkCall(expr: Call, expected: WolinType?): WolinType {
        // A borrow taken by any argument lives until this call ends, including
        // the spliced bodies of its inlined lambdas and callee.
        ownership.beginBorrowScope()
        try {
            return checkCallArguments(expr, expected)
        } finally {
            ownership.endBorrowScope()
        }
    }

    private fun checkCallArguments(expr: Call, expected: WolinType?): WolinType {
        val callee = expr.callee
        if (callee is MemberAccess) {
            val receiverType = checkExpr(callee.receiver, null, allowStruct = true)
            checkOwnReceiver(callee.receiver, receiverType)
            if (receiverType.isManagedType) {
                borrowedOwnerRoot(callee.receiver)?.let(ownership::borrow)
            }
            // Receiver-lambda invocation: `recv.body(args...)` where `body` is an inline
            // parameter of function type `R.(...) -> T`.
            val recvLambdaSym = scope.lookup(callee.name) as? Symbol.DataSymbol
            if (recvLambdaSym != null &&
                recvLambdaSym.type.kind == TypeKind.FUNCTION &&
                recvLambdaSym.type.receiverType != null
            ) {
                if (expr.argNames.any { it != null }) {
                    throw SemaException("Named arguments are not allowed on function-value calls", expr.line)
                }
                if (expr.typeArgs.isNotEmpty()) {
                    throw SemaException("Function value ${callee.name} does not take type arguments", expr.line)
                }
                val expectedRecv = recvLambdaSym.type.receiverType
                if (!isAssignable(receiverType, expectedRecv)) {
                    throw SemaException("Receiver $receiverType is not assignable to $expectedRecv for ${callee.name}", expr.line)
                }
                checkFunctionValueArgs(expr, callee.name, recvLambdaSym.type, expr.args)
                expr.receiverLambdaName = callee.name
                expr.receiverLambdaReceiver = callee.receiver
                expr.receiverLambdaArg0 = false
                expr.type = recvLambdaSym.type.retType ?: Types.unit
                return expr.type
            }
            if (expr.typeArgs.isNotEmpty()) {
                tryResolveExtensionCall(expr, callee, receiverType)?.let { return it }
            }
            if (receiverType.kind == TypeKind.TRAIT) {
                val trait = traitTypes[receiverType.traitName]
                    ?: throw SemaException("Unknown trait ${receiverType.traitName}")
                val matching = trait.effectiveMethods.withIndex().filter { it.value.name == callee.name }
                if (matching.isNotEmpty() &&
                    (expr.typeArgs.isEmpty() &&
                        (matching.any { bindCallArguments(callee.name, it.value, expr) is ArgBindResult.Ok } ||
                            !hasMatchingExtension(callee.name, receiverType, expr.typeArgs)))
                ) {
                    val chosenIdx = resolveOverload(callee.name, matching.map { it.value }, expr)
                    val chosen = matching[chosenIdx]
                    expr.traitSlot = chosen.index
                    expr.resolvedMethod = chosen.value
                    recordCallEdge(chosen.value)
                    // A dynamic trait call can reach any impl of the receiver trait,
                    // including impls of its sub-traits.
                    receiverType.traitName?.let { traitName ->
                        methodBindings.filter { binding ->
                            binding.name == chosen.value.name &&
                                binding.decl.params.size == chosen.value.params.size &&
                                binding.traitNames.any { bindingTrait -> isSubTrait(bindingTrait, traitName) }
                        }.forEach { binding -> recordCallEdge(binding.decl) }
                    }
                    expr.type = chosen.value.retType ?: Types.unit
                    return expr.type
                }
                if (matching.isNotEmpty() && expr.typeArgs.isNotEmpty()) {
                    throw SemaException("Type arguments are not supported on method calls", expr.line)
                }
                tryResolveExtensionCall(expr, callee, receiverType)?.let { return it }
                if (matching.isNotEmpty()) {
                    resolveOverload(callee.name, matching.map { it.value }, expr)
                }
                throw SemaException("Trait ${trait.name} has no method ${callee.name}")
            }
            val owner = receiverStructDecl(receiverType)
            if (owner == null) {
                tryResolveExtensionCall(expr, callee, receiverType)?.let { return it }
                throw SemaException("Unsupported construct: member call ${callee.name}")
            }
            val candidates = methodsByStruct[owner]?.get(callee.name)
            val visibleCandidates = candidates?.filter {
                isVisibleFrom(it.decl.visibility, structScopes[owner], currentFile)
            }.orEmpty()
            if (visibleCandidates.isEmpty()) {
                tryResolveExtensionCall(expr, callee, receiverType)?.let { return it }
                if (candidates.isNullOrEmpty()) {
                    throw SemaException("Struct ${owner.name} has no method ${callee.name}")
                }
                val hidden = candidates.first { it.decl.visibility != Visibility.PUBLIC }
                throw SemaException(
                    "Cannot access ${hidden.decl.visibility.name.lowercase()} method '${callee.name}' of ${owner.name}",
                )
            }
            if (expr.typeArgs.isEmpty() &&
                visibleCandidates.none { bindCallArguments(callee.name, it.decl, expr) is ArgBindResult.Ok } &&
                hasMatchingExtension(callee.name, receiverType, expr.typeArgs)
            ) {
                tryResolveExtensionCall(expr, callee, receiverType)?.let { return it }
            }
            val groups = groupBindingsByParams(visibleCandidates)
            val thisCallImpl = if (callee.receiver is ThisRef && currentThis === owner) currentImpl else null
            val resolvedGroupBindings = groups.map { group ->
                val implMatch = thisCallImpl?.let { imp ->
                    group.firstOrNull { b -> imp.methods.any { it === b.decl } }
                }
                val inherent = group.firstOrNull { it.isInherent }
                when {
                    implMatch != null -> implMatch to null
                    inherent != null -> inherent to null
                    group.size == 1 -> group.single() to null
                    else -> group.first() to group
                }
            }
            val chosenIdx = resolveOverload(callee.name, resolvedGroupBindings.map { it.first.decl }, expr)
            val (binding, ambiguousGroup) = resolvedGroupBindings[chosenIdx]
            if (ambiguousGroup != null) {
                val traitsList = ambiguousGroup.flatMap { it.traitNames }.distinct().joinToString(", ")
                throw SemaException("Ambiguous method ${callee.name} in struct ${owner.name} (defined in $traitsList)")
            }
            if (expr.typeArgs.isNotEmpty()) {
                throw SemaException("Type arguments are not supported on method calls", expr.line)
            }
            expr.resolvedMethod = binding.decl
            expr.methodPrefix = binding.prefix
            recordCallEdge(binding.decl)
            if (isHigherOrderInlineFun(binding.decl)) {
                if (binding.decl in visitingInlineHigherOrder) {
                    throw SemaException("Higher-order inline method ${binding.decl.name} cannot be recursive")
                }
                currentCheckingFun?.let { caller ->
                    inlineCallEdges.getOrPut(caller) {
                        java.util.Collections.newSetFromMap(IdentityHashMap())
                    }.add(binding.decl)
                }
                expr.inlinedCallee = binding.decl
                expr.inlinedCalleePrefix = binding.prefix
            }
            expr.type = binding.decl.retType ?: Types.unit
            return expr.type
        }
        if (callee !is VarRef) {
            throw SemaException("Unsupported call target")
        }
        if (callee.name == "defer") {
            throw SemaException("defer cannot be used as an expression", expr.line)
        }
        if (inReceiverLambda && currentThisType != null && scope.lookup(callee.name) == null) {
            if (hasImplicitReceiverCallable(currentThisType!!, callee.name, expr.typeArgs)) {
                expr.callee = MemberAccess(ThisRef(currentThisType!!), callee.name, Types.unit)
                return checkCallArguments(expr, expected)
            }
        }
        val symbol = lookup(callee.name)
        if (symbol == null) {
            if (callee.name == "nop" || callee.name == "brk") {
                if (expr.argNames.any { it != null }) {
                    throw SemaException("Named arguments are not allowed on ${callee.name}", expr.line)
                }
                if (expr.args.isNotEmpty()) {
                    throw SemaException("Function ${callee.name} expects 0 arguments but got ${expr.args.size}")
                }
                expr.type = Types.unit
                return Types.unit
            }
            throw SemaException("Unknown function ${callee.name}")
        }
        when (symbol) {
            is Symbol.StructSymbol -> {
                if (symbol.decl.isValue) {
                    return checkStructConstructorInit(expr, isGlobal = false)
                }
                throw SemaException("Struct ${symbol.decl.name} is a type, not a function")
            }
            is Symbol.EnumSymbol ->
                throw SemaException("Enum ${symbol.decl.name} is a type, not a function")
            is Symbol.FunSymbol -> {
                val targetSym = if (symbol.decl.typeParams.isNotEmpty() || expr.typeArgs.isNotEmpty()) {
                    if (symbol.decl.typeParams.isEmpty()) {
                        throw SemaException("Function ${symbol.decl.name} does not take type arguments", expr.line)
                    }
                    instantiateGenericFun(symbol.decl, expr.typeArgs, expr.line)
                } else {
                    symbol
                }
                checkOwnBridgeAccess(targetSym.decl)
                resolved[callee] = targetSym
                recordCallEdge(targetSym.decl)
                callee.type = functionTypeOf(targetSym.decl)
                val inlineHigherOrder = isHigherOrderInlineFun(targetSym.decl)
                if (inlineHigherOrder) {
                    if (targetSym.decl in visitingInlineHigherOrder) {
                        throw SemaException("Higher-order inline function ${targetSym.decl.name} cannot be recursive")
                    }
                    currentCheckingFun?.let { caller ->
                        inlineCallEdges.getOrPut(caller) {
                            java.util.Collections.newSetFromMap(IdentityHashMap())
                        }.add(targetSym.decl)
                    }
                    expr.inlinedCallee = targetSym.decl
                    expr.inlinedCalleePrefix = targetSym.prefix
                }
                checkCallArgs(expr, callee.name, targetSym.decl, inlineLambdas = inlineHigherOrder)
                expr.type = targetSym.decl.retType ?: Types.unit
                return expr.type
            }
            is Symbol.FunOverloadSet -> {
                val matchingCandidates = if (expr.typeArgs.isNotEmpty()) {
                    val genericMatches = symbol.candidates.filter { it.decl.typeParams.size == expr.typeArgs.size }
                    if (genericMatches.isEmpty()) {
                        throw SemaException("No overload of ${callee.name} takes ${expr.typeArgs.size} type arguments", expr.line)
                    }
                    val boundFailures = mutableListOf<BoundException>()
                    val viable = genericMatches.mapNotNull { candidate ->
                        try {
                            instantiateGenericFun(candidate.decl, expr.typeArgs, expr.line)
                        } catch (e: BoundException) {
                            boundFailures += e
                            null
                        }
                    }
                    if (viable.isEmpty()) throw boundFailures.first()
                    viable
                } else {
                    val nonGeneric = symbol.candidates.filter { it.decl.typeParams.isEmpty() }
                    if (nonGeneric.isEmpty()) {
                        throw SemaException("Function ${callee.name} requires type arguments", expr.line)
                    }
                    nonGeneric
                }
                val chosenIdx = resolveOverload(callee.name, matchingCandidates.map { it.decl }, expr)
                val chosen = matchingCandidates[chosenIdx]
                checkOwnBridgeAccess(chosen.decl)
                resolved[callee] = chosen
                recordCallEdge(chosen.decl)
                callee.type = functionTypeOf(chosen.decl)
                if (isHigherOrderInlineFun(chosen.decl)) {
                    if (chosen.decl in visitingInlineHigherOrder) {
                        throw SemaException("Higher-order inline function ${chosen.decl.name} cannot be recursive")
                    }
                    currentCheckingFun?.let { caller ->
                        inlineCallEdges.getOrPut(caller) {
                            java.util.Collections.newSetFromMap(IdentityHashMap())
                        }.add(chosen.decl)
                    }
                    expr.inlinedCallee = chosen.decl
                    expr.inlinedCalleePrefix = chosen.prefix
                }
                expr.type = chosen.decl.retType ?: Types.unit
                return expr.type
            }
            // A `uword` holds a 16-bit code address; calling through it is an
            // indirect call. The signature is not known here, so the result
            // type is inferred from the expected type, and the arguments are
            // checked only for well-formedness.
            is Symbol.DataSymbol -> {
                if (expr.argNames.any { it != null }) {
                    throw SemaException("Named arguments are not allowed on indirect or function-value calls", expr.line)
                }
                // A function-pointer-typed variable is called through the
                // pointer: its signature is known, so the arguments are
                // checked against it.
                if (symbol.type.kind == TypeKind.FUNCTION) {
                    if (expr.typeArgs.isNotEmpty()) {
                        throw SemaException("Function value ${callee.name} does not take type arguments", expr.line)
                    }
                    resolved[callee] = symbol
                    callee.type = symbol.type
                    val expectedRecv = symbol.type.receiverType
                    if (expectedRecv != null) {
                        // Direct receiver-lambda invocation form: `body(receiver, args...)`.
                        val expectedTotal = symbol.type.params.size + 1
                        if (expr.args.size != expectedTotal) {
                            throw SemaException(
                                "Function ${callee.name} expects $expectedTotal arguments " +
                                    "(receiver + ${symbol.type.params.size}) but got ${expr.args.size}"
                            )
                        }
                        val recvArg = expr.args[0]
                        val recvType = checkExpr(recvArg, expectedRecv, allowStruct = true)
                        if (!isAssignable(recvType, expectedRecv)) {
                            throw SemaException("Attempt reassign $expectedRecv $recvType")
                        }
                        checkFunctionValueArgs(expr, callee.name, symbol.type, expr.args.drop(1))
                        expr.receiverLambdaName = callee.name
                        expr.receiverLambdaReceiver = recvArg
                        expr.receiverLambdaArg0 = true
                        expr.type = symbol.type.retType ?: Types.unit
                        return expr.type
                    }
                    checkFunctionValueArgs(expr, callee.name, symbol.type, expr.args)
                    expr.type = symbol.type.retType ?: Types.unit
                    return expr.type
                }
                if (symbol.type.kind != TypeKind.UWORD) {
                    throw SemaException("${callee.name} not function")
                }
                // The signature of a function called through a `uword` is
                // unknown, so its result type is taken from the context. A
                // trait result cannot be assumed: the callee returns
                // whatever its real signature says.
                if (expected?.kind == TypeKind.TRAIT) {
                    throw SemaException(
                        "A function called through a uword cannot return a trait value",
                    )
                }
                resolved[callee] = symbol
                callee.type = symbol.type
                expr.args.forEach { checkExpr(it, null) }
                expr.type = expected ?: Types.ubyte
                return expr.type
            }
        }
    }

    private fun checkAsm(expr: AsmExpr, expected: WolinType?): WolinType {
        for (arg in expr.args) {
            val argType = checkExpr(arg, if (isContextualIntLiteral(arg)) Types.ubyte else null)
            if (!argType.isInteger && argType.kind != TypeKind.BOOL && argType.kind != TypeKind.STRING) {
                throw SemaException("Unsupported inline asm operand type $argType")
            }
        }
        val hasOutput = expr.constraints != null &&
            expr.constraints.split(',').any { it.trim().startsWith("=") }
        val retType = if (hasOutput) {
            expected?.takeIf { it.isInteger || it.kind == TypeKind.BOOL } ?: Types.ubyte
        } else {
            Types.unit
        }
        expr.type = retType
        return retType
    }

    private fun checkAddrOf(expr: AddrOf): WolinType {
        checkExpr(expr.target, null, allowStruct = true)
        when (val target = expr.target) {
            is VarRef -> {
                val sym = resolved[target]
                if (sym is Symbol.DataSymbol) {
                    if ((sym.isConst && sym.type.kind != TypeKind.ARRAY) || sym.enumValue != null) {
                        throw SemaException("Cannot take address of constant ${target.name}")
                    }
                    if (sym.location is CpuRegister) {
                        throw SemaException("Cannot take address of CPU register ${target.name}")
                    }
                    if (sym.isParam &&
                        sym.type.kind != TypeKind.ARRAY &&
                        sym.type.kind != TypeKind.TRAIT &&
                        sym.type.kind != TypeKind.STRING &&
                        sym.type.kind != TypeKind.STRUCT
                    ) {
                        throw SemaException("Cannot take address of parameter ${target.name}")
                    }
                }
            }
            is StringLit -> Unit
            is MemberAccess -> {
                if (target.enumValue != null) {
                    throw SemaException("Cannot take address of constant ${target.name}")
                }
            }
            is ArrayAccess -> Unit
            is ThisRef -> {
                if (target.type.kind != TypeKind.ARRAY &&
                    target.type.kind != TypeKind.TRAIT &&
                    target.type.kind != TypeKind.STRING &&
                    target.type.kind != TypeKind.STRUCT
                ) {
                    throw SemaException("Cannot take address of parameter this")
                }
            }
            else -> throw SemaException("Cannot take address of expression")
        }
        return Types.uword.also { expr.type = it }
    }

    private fun checkSlice(expr: SliceExpr): WolinType {
        val arrayType = checkExpr(expr.array, null)
        val elemType = when (arrayType.kind) {
            TypeKind.ARRAY -> arrayType.elementType ?: Types.unit
            TypeKind.STRING -> Types.ubyte
            else -> throw SemaException("slice target must be an array or string, not $arrayType")
        }
        if (typeHoldsOwn(elemType)) {
            throw SemaException("own T is not allowed in array views")
        }
        val offsetType = checkExpr(expr.offset, null)
        if (!offsetType.isInteger) {
            throw SemaException("slice offset must be an integer, not $offsetType")
        }
        return Types.slice(elemType).also { expr.type = it }
    }

    /**
     * `strBytes(text)` is a zero-cost `ubyte[]` view over a `string`: both
     * values are a 2-byte pointer to PETSCII bytes.
     */
    private fun checkStrBytes(expr: StrBytesExpr): WolinType {
        val valueType = checkExpr(expr.value, Types.string)
        if (valueType.kind != TypeKind.STRING) {
            throw SemaException("strBytes expects a string, not $valueType")
        }
        return Types.slice(Types.ubyte).also { expr.type = it }
    }

    private fun checkRotate(expr: RotateExpr, expected: WolinType?): WolinType {
        val opName = if (expr.left) "rol" else "ror"
        val valType = checkExpr(expr.value, expected?.takeIf { it.isBitwise })
        if (!valType.isBitwise) {
            throw SemaException("$opName requires an integer operand, not $valType")
        }
        expr.count?.let { countExpr ->
            val cntType = checkExpr(
                countExpr,
                if (isContextualIntLiteral(countExpr)) valType else null,
            )
            if (!cntType.isInteger) {
                throw SemaException("$opName count must be an integer, not $cntType")
            }
            checkShiftCount(countExpr, valType)
        }
        return valType.also { expr.type = it }
    }

    private fun checkJoinWords(expr: JoinWordsExpr): WolinType {
        val partExpected = if (expr.targetType.kind == TypeKind.UWORD) Types.ubyte else Types.uword
        val hiType = checkExpr(expr.hi, partExpected)
        val loType = checkExpr(expr.lo, partExpected)
        if (hiType.kind != partExpected.kind) {
            throw SemaException("${expr.targetType} high part must be $partExpected, not $hiType")
        }
        if (loType.kind != partExpected.kind) {
            throw SemaException("${expr.targetType} low part must be $partExpected, not $loType")
        }
        return expr.targetType.also { expr.type = it }
    }

    private fun checkSizeOf(expr: SizeOfExpr): WolinType {
        val subjectType = if (expr.targetType != null) {
            resolveType(expr.targetType, expr.line)
            if (expr.targetType.kind == TypeKind.ARRAY && !expr.targetType.isSlice) {
                validateArrayType(expr.targetType, null, "sizeOf", expr.line)
            }
            expr.targetType
        } else {
            val target = expr.targetExpr ?: throw SemaException("sizeOf missing target", expr.line)
            checkExpr(target, null, allowStruct = true)
        }
        if (subjectType.kind == TypeKind.UNIT || subjectType.isSlice) {
            throw SemaException("Cannot take sizeOf unsized type $subjectType", expr.line)
        }
        val bytes = typeSize(subjectType)
        if (bytes !in 1..65535) {
            throw SemaException("sizeOf($subjectType) = $bytes exceeds uword range", expr.line)
        }
        expr.byteSize = bytes
        return Types.uword.also { expr.type = it }
    }

    private fun literalValue(expr: Expr): Long = when (expr) {
        is IntLit -> expr.value
        is UnaryOp -> when (expr.op) {
            "-" -> -(expr.operand as IntLit).value
            "+" -> (expr.operand as IntLit).value
            else -> throw IllegalArgumentException("Not a contextual int literal: $expr")
        }
        else -> throw IllegalArgumentException("Not a contextual int literal: $expr")
    }

    private fun defaultSource(fn: FunDecl): FunDecl = fn.defaultSourceDecl ?: fn

    /**
     * Type-checks [fn]'s parameter default expressions once, in [fn]'s declaring
     * file scope with earlier parameters (and `this` for inherent methods) visible.
     */
    private fun ensureParamDefaultsChecked(fn: FunDecl) {
        val src = defaultSource(fn)
        if (src.typeParams.isNotEmpty()) return
        if (src.params.none { it.defaultValue != null }) {
            checkedDefaults.add(src)
            return
        }
        if (!checkedDefaults.add(src)) return
        if (!checkingDefaults.add(src)) return

        val ownerScope = funOwners[src]
        val savedScope = scope
        val savedPackage = currentPackage
        val savedFile = currentFile
        val savedImports = fileImports
        val savedStructs = structTypes
        val savedTraits = traitTypes
        val savedEnums = enumTypes
        val savedThis = currentThis
        val savedThisType = currentThisType
        val savedThisIsVal = currentThisIsVal
        val savedReturnType = currentReturnType
        val savedFunctionName = currentFunctionName
        val savedLabels = currentLabels
        val savedLambdaDepth = currentLambdaDepth
        val savedBorrowDepth = currentBorrowDepth
        val savedInDeferDepth = inDeferDepth
        val savedInDefaultExpr = inDefaultExpr
        val savedCheckingFun = currentCheckingFun
        val savedCheckingDefault = currentCheckingDefaultExpr
        val savedLambdas = activeLambdas.toList()
        val canHaveViewParam = src.isInline && src.fixedAddress == null && !src.isExternal && !src.isInterrupt
        val inlineHigherOrder = isHigherOrderInlineFun(src)

        ownership.enterFunction()
        try {
            if (ownerScope != null) {
                currentFile = ownerScope
                currentPackage = ownerScope.packageName
                fileImports = ownerScope.imports
                structTypes = LinkedHashMap(structsByScope.getValue(ownerScope)).apply {
                    savedStructs.forEach { (k, v) -> putIfAbsent(k, v) }
                }
                traitTypes = LinkedHashMap(traitsByScope.getValue(ownerScope)).apply {
                    savedTraits.forEach { (k, v) -> putIfAbsent(k, v) }
                }
                enumTypes = LinkedHashMap(enumsByScope.getValue(ownerScope)).apply {
                    savedEnums.forEach { (k, v) -> putIfAbsent(k, v) }
                }
            }
            val ownerGlobals = ownerScope?.let { sc ->
                fileGlobalsScopes[sc] ?: declarationScope(sc, requireNotNull(program))
            } ?: savedScope
            val paramScope = ownerGlobals.child()
            scope = paramScope
            // Inherent impl methods and extension functions have `this` in default expressions.
            currentThis = if (src.owner != null && src.traitName == null) structTypes[src.owner] else null
            currentThisType = when {
                src.owner != null && src.traitName == null -> Types.struct(src.owner)
                src.receiverType != null -> src.receiverType
                else -> null
            }
            currentThisIsVal = src.receiverType != null
            currentReturnType = null
            currentFunctionName = src.name
            currentLabels = emptySet()
            currentLambdaDepth = 1
            currentBorrowDepth = 0
            inDeferDepth = 0
            inDefaultExpr = true
            currentCheckingFun = null
            activeLambdas.clear()

            src.params.forEach { param ->
                resolveType(param.type, allowViewParams = canHaveViewParam)
                validateOwnFunctionType(param.type, allow = src.isInline)
                validateParamModifiers(param, allowOutNonStruct = src.fixedAddress != null)
                if (param.type.isManagedType && param.ownCleanup == null) {
                    param.ownCleanup = ownCleanupFor(param.type, null)
                }
                val defExpr = param.defaultValue
                if (defExpr != null) {
                    currentCheckingDefaultExpr = defExpr
                    when {
                        param.type.kind == TypeKind.STRUCT -> {
                            val defType = checkExpr(defExpr, param.type, allowStruct = true)
                            if (!isAssignable(defType, param.type)) {
                                throw SemaException("Attempt reassign ${param.type} $defType")
                            }
                            param.defaultTraitTarget = null
                        }
                        param.type.kind == TypeKind.TRAIT -> {
                            val defType = checkExpr(defExpr, param.type, allowStruct = true)
                            checkTraitAssignable(defType, param.type)
                            param.defaultTraitTarget = coercedTraitTarget(defType, param.type)
                        }
                        defExpr is FunctionLit && inlineHigherOrder && param.type.kind == TypeKind.FUNCTION -> {
                            val defType = checkFunctionLiteral(defExpr, param.type, isInlined = true)
                            if (!isAssignable(defType, param.type)) {
                                throw SemaException("Attempt reassign ${param.type} $defType")
                            }
                            param.defaultTraitTarget = null
                        }
                        else -> {
                            val defType = checkExpr(defExpr, param.type)
                            if (!isAssignable(defType, param.type)) {
                                throw SemaException("Attempt reassign ${param.type} $defType")
                            }
                            param.defaultTraitTarget = null
                        }
                    }
                    if (param.type.isOwnerType) {
                        validateOwnMoveSource(defExpr)
                        moveOwnValue(defExpr)
                    } else if (param.type.isRcType) {
                        validateRcSource(defExpr)
                    }
                    if (!param.isView && param.type.isSlice) {
                        checkSliceArg(defExpr, param)
                    }
                    currentCheckingDefaultExpr = null
                }
                // Declare this parameter so subsequent parameters' defaults can reference it.
                val isView = param.isView
                val isSlice = !isView && param.type.isSlice
                val isReadOnly = !param.isVar
                val isScalarMutRef = !isView && !isSlice && param.type.kind != TypeKind.STRUCT && (param.isVar || param.isOut)
                val sym = Symbol.DataSymbol(
                    param.type,
                    location = if (isView) {
                        DynamicAddress(IntLit(0, Types.uword), param.type.kind == TypeKind.ARRAY)
                    } else param.location,
                    init = null,
                    isVal = if (isView) {
                        isReadOnly
                    } else {
                        !((param.type.kind == TypeKind.STRUCT && (param.isVar || param.isOut)) || isScalarMutRef)
                    },
                    isParam = !isView,
                    isVolatile = isView || param.isVolatile,
                    isReadOnlyElements = (isView || isSlice) && isReadOnly,
                    lambdaDepth = 1,
                    borrowDepth = 0,
                )
                sym.ownCleanup = param.ownCleanup
                paramScope.declare(param.name, sym)
                if (param.type.isOwnerType) {
                    ownership.declare(sym)
                }
            }
        } finally {
            ownership.leaveFunction()
            checkingDefaults.remove(src)
            activeLambdas.clear()
            activeLambdas.addAll(savedLambdas)
            scope = savedScope
            currentPackage = savedPackage
            currentFile = savedFile
            fileImports = savedImports
            structTypes = savedStructs
            traitTypes = savedTraits
            enumTypes = savedEnums
            currentThis = savedThis
            currentThisType = savedThisType
            currentThisIsVal = savedThisIsVal
            currentReturnType = savedReturnType
            currentFunctionName = savedFunctionName
            currentLabels = savedLabels
            currentLambdaDepth = savedLambdaDepth
            currentBorrowDepth = savedBorrowDepth
            inDeferDepth = savedInDeferDepth
            inDefaultExpr = savedInDefaultExpr
            currentCheckingFun = savedCheckingFun
            currentCheckingDefaultExpr = savedCheckingDefault
        }
    }

    private sealed class ArgBindResult {
        data class Ok(
            val argToParam: List<Int>,
            val missingDefaults: List<Int>,
        ) : ArgBindResult()
        data class Err(val message: String, val isArityOnly: Boolean = false) : ArgBindResult()
    }

    /** Validates call-site argument naming syntax (no positional arg after a named arg inside parens). */
    private fun validateCallArgOrder(expr: Call) {
        if (expr.argNames.isEmpty()) return
        val inParenCount = expr.args.size - expr.trailingLambdaCount
        var sawNamed = false
        for (i in 0 until inParenCount) {
            if (expr.argNames.getOrNull(i) != null) {
                sawNamed = true
            } else if (sawNamed) {
                throw SemaException("Positional argument is not allowed after a named argument", expr.line)
            }
        }
    }

    /** Binds [expr]'s positional, named, and trailing-lambda arguments to [fn]'s parameters. */
    private fun bindCallArguments(name: String, fn: FunDecl, expr: Call): ArgBindResult {
        val params = fn.params
        val defSrc = defaultSource(fn)
        val args = expr.args
        val argNames = expr.argNames
        val trailing = expr.trailingLambdaCount
        val inParenCount = args.size - trailing
        val hasAnyDefaults = defSrc.params.any { it.defaultValue != null }

        if (argNames.isEmpty() && !hasAnyDefaults && trailing == 0) {
            return if (args.size == params.size) {
                ArgBindResult.Ok((0 until args.size).toList(), emptyList())
            } else {
                ArgBindResult.Err("Function $name expects ${params.size} arguments but got ${args.size}", isArityOnly = true)
            }
        }

        val bound = BooleanArray(params.size)
        val mapping = IntArray(args.size) { -1 }

        for (i in 0 until inParenCount) {
            val argName = argNames.getOrNull(i)
            if (argName == null) {
                if (i >= params.size) {
                    val msg = if (!hasAnyDefaults && argNames.isEmpty()) {
                        "Function $name expects ${params.size} arguments but got ${args.size}"
                    } else {
                        "Function $name expects at most ${params.size} arguments but got ${args.size}"
                    }
                    return ArgBindResult.Err(msg, isArityOnly = true)
                }
                mapping[i] = i
                bound[i] = true
            } else {
                val p = params.indexOfFirst { it.name == argName }
                if (p < 0) {
                    return ArgBindResult.Err("No parameter named '$argName' in function $name")
                }
                if (bound[p]) {
                    return ArgBindResult.Err("Argument for parameter '$argName' is already passed")
                }
                mapping[i] = p
                bound[p] = true
            }
        }

        for (t in 0 until trailing) {
            val argIdx = inParenCount + t
            val targetParam = params.size - trailing + t
            if (targetParam < 0 || targetParam >= params.size) {
                val msg = if (!hasAnyDefaults && argNames.isEmpty()) {
                    "Function $name expects ${params.size} arguments but got ${args.size}"
                } else {
                    "Function $name expects at most ${params.size} arguments but got ${args.size}"
                }
                return ArgBindResult.Err(msg, isArityOnly = true)
            }
            if (bound[targetParam]) {
                return ArgBindResult.Err("Argument for parameter '${params[targetParam].name}' is already passed")
            }
            mapping[argIdx] = targetParam
            bound[targetParam] = true
        }

        val missingDefaults = mutableListOf<Int>()
        for (p in params.indices) {
            if (!bound[p]) {
                if (defSrc.params[p].defaultValue != null) {
                    missingDefaults += p
                } else if (!hasAnyDefaults && argNames.isEmpty()) {
                    return ArgBindResult.Err(
                        "Function $name expects ${params.size} arguments but got ${args.size}",
                        isArityOnly = true,
                    )
                } else {
                    return ArgBindResult.Err("No value passed for parameter '${params[p].name}'")
                }
            }
        }
        return ArgBindResult.Ok(mapping.toList(), missingDefaults)
    }

    /** Records resolved argument mapping, default expressions, trait targets, and interrupt edges on [expr]. */
    private fun applyCallBinding(
        expr: Call,
        chosenFn: FunDecl,
        binding: ArgBindResult.Ok,
        explicitTraitTargets: List<WolinType?>,
    ) {
        val defSrc = defaultSource(chosenFn)
        ensureParamDefaultsChecked(defSrc)
        val isIdentity = binding.argToParam.size == chosenFn.params.size &&
            binding.argToParam.withIndex().all { (i, p) -> i == p }
        expr.argMapping = if (isIdentity) null else binding.argToParam

        val targets = MutableList<WolinType?>(chosenFn.params.size) { null }
        for (i in expr.args.indices) {
            targets[binding.argToParam[i]] = explicitTraitTargets[i]
        }
        for (p in binding.missingDefaults) {
            targets[p] = defSrc.params[p].defaultTraitTarget
        }
        expr.argTraitTargets = targets

        if (binding.missingDefaults.isNotEmpty()) {
            expr.defaultArgs = binding.missingDefaults.map { p -> p to defSrc.params[p].defaultValue!! }
            expr.defaultOwnerPrefix = funOwners[defSrc]?.mangledPrefix ?: ""
            expr.defaultParamNames = defSrc.params.map { it.name }
            for ((_, defExpr) in expr.defaultArgs) {
                defaultExprCallEdges[defExpr]?.forEach { recordCallEdge(it) }
                if (defExpr in defaultExprClosureHeap) recordClosureHeapUse()
                if (defExpr in defaultExprFreeClosure) recordFreeClosureUse()
                if (defExpr in defaultExprOwnUsers) recordOwnUse()
            }
        } else {
            expr.defaultArgs = emptyList()
            expr.defaultOwnerPrefix = ""
            expr.defaultParamNames = emptyList()
        }
    }

    private fun recordOwnUse() {
        currentCheckingFun?.let { ownUsingFuns.add(it) }
        currentCheckingDefaultExpr?.let { defaultExprOwnUsers.add(it) }
    }

    private fun recordFreeClosureUse() {
        currentCheckingFun?.let { freeClosureUsers.add(it) }
        currentCheckingDefaultExpr?.let { defaultExprFreeClosure.add(it) }
    }

    private fun recordClosureHeapUse() {
        currentCheckingFun?.let { closureHeapUsers.add(it) }
        currentCheckingDefaultExpr?.let { defaultExprClosureHeap.add(it) }
    }

    /**
     * Resolves a call to [name] among [candidates], returning the index of the
     * winning declaration in [candidates] after type-checking [expr.args].
     */
    private fun resolveOverload(name: String, candidates: List<FunDecl>, expr: Call): Int {
        validateCallArgOrder(expr)
        val bindings = candidates.map { bindCallArguments(name, it, expr) }
        val viable = candidates.indices.filter { bindings[it] is ArgBindResult.Ok }
        if (viable.isEmpty()) {
            if (candidates.size == 1) {
                val err = bindings[0] as ArgBindResult.Err
                throw SemaException(err.message, expr.line)
            }
            if (expr.argNames.isEmpty()) {
                throw SemaException("No overload of $name takes ${expr.args.size} arguments", expr.line)
            }
            throw SemaException("No matching overload for call to $name", expr.line)
        }
        if (viable.size == 1) {
            val idx = viable.single()
            val chosenFn = candidates[idx]
            checkCallArgs(expr, name, chosenFn, inlineLambdas = isHigherOrderInlineFun(chosenFn))
            return idx
        }

        // Pre-check non-lambda arguments once with no expected type so literals
        // receive smallestType and AST nodes are not mutated across probes.
        val argTypes = expr.args.mapIndexed { i, arg ->
            if (arg is FunctionLit) null else {
                val allowStruct = viable.any { idx ->
                    val paramIdx = (bindings[idx] as ArgBindResult.Ok).argToParam[i]
                    val k = candidates[idx].params[paramIdx].type.kind
                    k == TypeKind.STRUCT || k == TypeKind.TRAIT
                }
                checkExpr(arg, null, allowStruct = allowStruct)
            }
        }

        fun matchesLambda(arg: FunctionLit, paramType: WolinType): Boolean =
            paramType.kind == TypeKind.FUNCTION && paramType.params.size == arg.params.size

        fun matchesExact(idx: Int): Boolean {
            val fn = candidates[idx]
            val bind = bindings[idx] as ArgBindResult.Ok
            return expr.args.indices.all { i ->
                val arg = expr.args[i]
                val param = fn.params[bind.argToParam[i]]
                if (arg is FunctionLit) {
                    matchesLambda(arg, param.type)
                } else {
                    exactParamMatch(argTypes[i]!!, param)
                }
            }
        }

        fun narrowNoDefaults(indices: List<Int>): List<Int> {
            if (indices.size <= 1) return indices
            val noDefaults = indices.filter { (bindings[it] as ArgBindResult.Ok).missingDefaults.isEmpty() }
            return if (noDefaults.size == 1) noDefaults else indices
        }

        val exact = narrowNoDefaults(viable.filter { matchesExact(it) })
        if (exact.size == 1) {
            val chosen = exact.single()
            val chosenFn = candidates[chosen]
            val bind = bindings[chosen] as ArgBindResult.Ok
            val params = chosenFn.params
            val inlineLambdas = isHigherOrderInlineFun(chosenFn)
            expr.args.forEachIndexed { i, arg ->
                val param = params[bind.argToParam[i]]
                if (arg is FunctionLit) {
                    checkFunctionLiteral(arg, param.type, isInlined = inlineLambdas)
                }
                checkChosenParamArg(arg, param)
            }
            applyCallBinding(expr, chosenFn, bind, List(expr.args.size) { null })
            return chosen
        }
        if (exact.size > 1) {
            throw SemaException("Ambiguous overload for call to $name", expr.line)
        }

        fun matchesContextual(idx: Int): Boolean {
            val fn = candidates[idx]
            val bind = bindings[idx] as ArgBindResult.Ok
            return expr.args.indices.all { i ->
                val arg = expr.args[i]
                val param = fn.params[bind.argToParam[i]]
                when {
                    arg is NullLit -> param.type.isManagedType && param.type.nullable
                    isContextualIntLiteral(arg) -> param.type.isInteger && fits(literalValue(arg), param.type)
                    arg is FunctionLit -> matchesLambda(arg, param.type)
                    else -> contextualParamMatch(argTypes[i]!!, param)
                }
            }
        }

        val contextual = narrowNoDefaults(viable.filter { matchesContextual(it) })
        if (contextual.size == 1) {
            val chosen = contextual.single()
            val chosenFn = candidates[chosen]
            val bind = bindings[chosen] as ArgBindResult.Ok
            val params = chosenFn.params
            val inlineLambdas = isHigherOrderInlineFun(chosenFn)
            val explicitTargets = MutableList<WolinType?>(expr.args.size) { null }
            expr.args.forEachIndexed { i, arg ->
                val param = params[bind.argToParam[i]]
                if (arg is FunctionLit) {
                    checkFunctionLiteral(arg, param.type, isInlined = inlineLambdas)
                } else if (isContextualIntLiteral(arg)) {
                    checkExpr(arg, param.type)
                }
                checkChosenParamArg(arg, param)
                explicitTargets[i] = coercedTraitTarget(arg.type, param.type)
            }
            applyCallBinding(expr, chosenFn, bind, explicitTargets)
            return chosen
        }
        if (contextual.size > 1) {
            throw SemaException("Ambiguous overload for call to $name", expr.line)
        }
        val argDesc = expr.args.indices.joinToString(", ") { i -> argTypes[i]?.toString() ?: "lambda" }
        throw SemaException("No matching overload for call to $name($argDesc)", expr.line)
    }

    /** Returns [paramType] when [argType] needs a temporary trait cell for a struct/subtrait coercion. */
    private fun coercedTraitTarget(argType: WolinType, paramType: WolinType): WolinType? =
        if (paramType.kind == TypeKind.TRAIT &&
            (argType.kind == TypeKind.STRUCT || (argType.kind == TypeKind.TRAIT && argType.traitName != paramType.traitName))
        ) paramType else null

    /**
     * Enforces borrow source, move, and `var`/`out` storage rules on an
     * already-typed argument [arg] for [param].
     */
    private fun checkChosenParamArg(arg: Expr, param: Param) {
        if (param.isView) {
            checkBorrowArg(arg, param)
            return
        }
        if (param.type.isOwnerType) {
            validateOwnMoveSource(arg)
            moveOwnValue(arg)
        } else if (param.type.isRcType) {
            validateRcSource(arg)
        }
        if (param.type.kind == TypeKind.STRUCT) {
            checkStructParamArg(arg, arg.type, param)
        } else if (param.isOut || (param.isVar && !param.type.isSlice)) {
            checkOutArgument(arg, param.type, if (param.isOut) "out" else "var")
        }
        if (param.type.isSlice) {
            checkSliceArg(arg, param)
        }
    }

    private fun checkStructParamArg(argument: Expr, argumentType: WolinType, param: Param) {
        if (argumentType.kind == TypeKind.REU_OWN) {
            if (argumentType.nullable) {
                throw SemaException("nullable own T must be checked for null before use")
            }
            if (!sameType(argumentType.elementType ?: Types.unit, param.type)) {
                throw SemaException("Attempt reassign ${param.type} $argumentType")
            }
            borrowedOwnerRoot(argument)?.let(ownership::borrow)
            return
        }
        val root = reuOwnerRootExpr(argument)
        if (root != null && (param.isVar || param.isOut)) {
            if (!sameType(argumentType, param.type)) {
                throw SemaException("Attempt reassign ${param.type} $argumentType")
            }
            val roField = valFieldOf(argument)
            if (roField != null) {
                val kindLabel = if (param.isOut) "out" else "mutable struct"
                throw SemaException("Cannot pass val field ${roField.name} to $kindLabel parameter")
            }
            return
        }
        if (param.isVar || param.isOut) {
            checkMutableStructArg(argument, param)
        } else if (!isAssignable(argumentType, param.type)) {
            throw SemaException("Attempt reassign ${param.type} $argumentType")
        }
    }

    private fun reuOwnerRootExpr(expr: Expr): Symbol.DataSymbol? {
        var current: Expr = expr
        while (true) {
            current = when (current) {
                is VarRef -> {
                    val symbol = resolved[current] as? Symbol.DataSymbol
                    return symbol?.takeIf { it.type.kind == TypeKind.REU_OWN }
                }
                is MemberAccess -> current.receiver
                is ArrayAccess -> current.array
                else -> return null
            }
        }
    }

    /** Whether [expr]'s elements are read-only and cannot be bound to a mutable `var T[]` view. */
    private fun isReadOnlySliceSource(expr: Expr): Boolean = when (expr) {
        is StringLit, is StringTemplate, is StrBytesExpr -> true
        is SliceExpr -> isReadOnlySliceSource(expr.array)
        is VarRef -> {
            if (expr.type.kind == TypeKind.STRING) true
            else {
                val sym = resolved[expr] as? Symbol.DataSymbol
                sym?.isConst == true || sym?.isReadOnlyElements == true
            }
        }
        is MemberAccess -> {
            if (expr.type.kind == TypeKind.STRING) true
            else valRootOf(expr) != null || valFieldOf(expr) != null
        }
        is ThisRef -> currentThisIsVal && (expr.type.isSlice || expr.type.kind == TypeKind.STRING)
        is ArrayAccess -> expr.type.kind == TypeKind.STRING || isReadOnlySliceSource(expr.array)
        is IfExpr -> expr.type.kind == TypeKind.STRING ||
            (expr.then.lastOrNull() as? ExprStmt)?.expr?.let(::isReadOnlySliceSource) == true ||
            (expr.otherwise.lastOrNull() as? ExprStmt)?.expr?.let(::isReadOnlySliceSource) == true
        is WhenExpr -> expr.type.kind == TypeKind.STRING ||
            expr.entries.any { (it.body.lastOrNull() as? ExprStmt)?.expr?.let(::isReadOnlySliceSource) == true }
        else -> expr.type.kind == TypeKind.STRING
    }

    private fun isVolatileType(type: WolinType): Boolean = when (type.kind) {
        TypeKind.STRUCT -> structDeclOf(type)?.isVolatile == true
        TypeKind.ARRAY -> type.elementType?.let(::isVolatileType) == true
        else -> false
    }

    /** Whether [expr] refers to volatile or fixed-address storage that requires a `volatile T[]` view. */
    private fun isVolatileSliceSource(expr: Expr): Boolean = when (expr) {
        is StringLit, is StringTemplate, is StrBytesExpr -> false
        is SliceExpr -> isVolatileSliceSource(expr.array)
        is VarRef -> {
            val sym = resolved[expr] as? Symbol.DataSymbol
            sym?.isVolatile == true ||
                sym?.location is FixedAddress ||
                sym?.location is FixedArray ||
                sym?.location is DynamicAddress ||
                isVolatileType(expr.type)
        }
        is MemberAccess -> {
            val field = expr.owner?.fields?.firstOrNull { it.name == expr.name }
            field?.isVolatile == true ||
                expr.owner?.isVolatile == true ||
                isVolatileSliceSource(expr.receiver) ||
                isVolatileType(expr.type)
        }
        is ArrayAccess -> isVolatileSliceSource(expr.array) || isVolatileType(expr.type)
        is IfExpr -> (expr.then.lastOrNull() as? ExprStmt)?.expr?.let(::isVolatileSliceSource) == true ||
            (expr.otherwise.lastOrNull() as? ExprStmt)?.expr?.let(::isVolatileSliceSource) == true
        is WhenExpr -> expr.entries.any { (it.body.lastOrNull() as? ExprStmt)?.expr?.let(::isVolatileSliceSource) == true }
        else -> isVolatileType(expr.type)
    }

    private fun checkSliceArg(argument: Expr, param: Param) {
        if (param.isVar && isReadOnlySliceSource(argument)) {
            throw SemaException("Cannot pass read-only view to mutable var slice parameter ${param.name}")
        }
        if (!param.isVolatile && isVolatileSliceSource(argument)) {
            throw SemaException("Cannot pass volatile array to non-volatile slice parameter ${param.name}")
        }
    }

    /** The package of the function body being checked. */
    private fun currentCheckPackage(): String =
        currentCheckingFun?.let { funPackages[it] } ?: currentPackage

    /** The compiler-recognised owner bridge is library-only. */
    private fun checkOwnBridgeAccess(decl: FunDecl) {
        if (decl.name == "__ownFromUword" && currentCheckPackage() != "wolin") {
            throw SemaException("ownFromUword is only available in package wolin")
        }
        if (decl.name == "__reuOwnFromUword" && currentCheckPackage() != "wolin") {
            throw SemaException("reuOwnFromUword is only available in package wolin")
        }
        if (decl.name == "__rcFromUword" && currentCheckPackage() != "wolin") {
            throw SemaException("rcFromUword is only available in package wolin")
        }
    }

    /** Records a direct call so interrupt handlers can be checked transitively. */
    private fun recordCallEdge(callee: FunDecl) {
        currentCheckingFun?.let { caller ->
            callEdges.getOrPut(caller) {
                java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
            }.add(callee)
        }
        currentCheckingDefaultExpr?.let { defExpr ->
            defaultExprCallEdges.getOrPut(defExpr) {
                java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
            }.add(callee)
        }
    }

    private fun declaresOwn(fn: FunDecl): Boolean =
        fn.params.any { it.type.isManagedType } || fn.retType?.isManagedType == true

    private fun isHeapHazard(fn: FunDecl): Boolean =
        fn.name in HEAP_HAZARD_NAMES || fn in dropMethods

    /**
     * Rejects an interrupt handler that directly or transitively reaches heap
     * allocation, heap free, or an owner drop. External functions are leaves:
     * their bodies are not visible, so they are assumed safe unless their own
     * name is a heap operation.
     */
    private fun checkInterruptHeapSafety(scopes: List<FileScope>) {
        val interrupts = mutableListOf<FunDecl>()
        scopes.forEach { scope ->
            scope.functions.filter { it.isInterrupt }.forEach { interrupts += it }
            scope.impls.flatMap { it.methods }.filter { it.isInterrupt }.forEach { interrupts += it }
        }
        if (interrupts.isEmpty()) return
        for (root in interrupts) {
            val visited = java.util.Collections.newSetFromMap(IdentityHashMap<FunDecl, Boolean>())
            val queue = ArrayDeque<FunDecl>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val fn = queue.removeFirst()
                if (!visited.add(fn)) continue
                // External bodies are not visible; a call to one is assumed safe.
                if (fn.isExternal) continue
                if (fn in closureHeapUsers) {
                    throw SemaException(
                        "heap allocation is not allowed in an interrupt handler (allocates a closure environment)",
                    )
                }
                if (fn in freeClosureUsers) {
                    throw SemaException(
                        "heap allocation is not allowed in an interrupt handler (calls freeClosure)",
                    )
                }
                if (fn !== root && (fn in ownUsingFuns || declaresOwn(fn))) {
                    throw SemaException(
                        "heap allocation is not allowed in an interrupt handler (calls ${fn.name})",
                    )
                }
                callEdges[fn]?.forEach { callee ->
                    if (isHeapHazard(callee)) {
                        throw SemaException(
                            "heap allocation is not allowed in an interrupt handler (calls ${callee.name})",
                        )
                    }
                    queue.add(callee)
                }
            }
        }
    }

    private fun checkCallArgs(expr: Call, name: String, fn: FunDecl, inlineLambdas: Boolean = false) {
        validateCallArgOrder(expr)
        val bind = when (val res = bindCallArguments(name, fn, expr)) {
            is ArgBindResult.Ok -> res
            is ArgBindResult.Err -> throw SemaException(res.message, expr.line)
        }
        val params = fn.params
        val explicitTargets = MutableList<WolinType?>(expr.args.size) { null }
        expr.args.forEachIndexed { index, argument ->
            val param = params[bind.argToParam[index]]
            when {
                param.isView -> checkBorrowArg(argument, param)
                param.type.kind == TypeKind.STRUCT -> {
                    val argumentType = checkExpr(argument, param.type, allowStruct = true)
                    checkStructParamArg(argument, argumentType, param)
                }
                param.type.kind == TypeKind.TRAIT -> {
                    val argumentType = checkExpr(argument, param.type, allowStruct = true)
                    checkTraitAssignable(argumentType, param.type)
                    explicitTargets[index] = coercedTraitTarget(argumentType, param.type)
                }
                param.isOut || (param.isVar && !param.type.isSlice) ->
                    checkOutArgument(argument, param.type, if (param.isOut) "out" else "var")
                argument is FunctionLit && inlineLambdas && param.type.kind == TypeKind.FUNCTION -> {
                    val argumentType = checkFunctionLiteral(argument, param.type, isInlined = true)
                    if (!isAssignable(argumentType, param.type)) {
                        throw SemaException("Attempt reassign ${param.type} $argumentType")
                    }
                }
                else -> {
                    val argumentType = checkExpr(argument, param.type)
                    requireNullableOwnerGate(argumentType, param.type)
                    if (!isAssignable(argumentType, param.type)) {
                        throw SemaException("Attempt reassign ${param.type} $argumentType")
                    }
                }
            }
            if (param.type.isOwnerType) {
                validateOwnMoveSource(argument)
                moveOwnValue(argument)
            } else if (param.type.isRcType) {
                validateRcSource(argument)
            }
            if (!param.isView && param.type.isSlice) {
                checkSliceArg(argument, param)
            }
        }
        applyCallBinding(expr, fn, bind, explicitTargets)
    }

    /**
     * Exact overload match for [param]. Only an `own T` argument gets the
     * auto-borrow element comparison; every other argument keeps the strict
     * [sameType] rule so a fixed array never exact-matches a slice view.
     */
    private fun exactParamMatch(argumentType: WolinType, param: Param): Boolean =
        if (param.isView && argumentType.isManagedType) {
            viewArgMatches(argumentType, param.type)
        } else if (param.type.kind == TypeKind.STRUCT && argumentType.kind == TypeKind.REU_OWN) {
            viewArgMatches(argumentType, param.type)
        } else {
            sameType(argumentType, param.type)
        }

    /** Contextual overload match, with `own T` auto-borrow for view parameters. */
    private fun contextualParamMatch(argumentType: WolinType, param: Param): Boolean = when {
        param.isView -> viewArgMatches(argumentType, param.type)
        param.type.kind == TypeKind.STRUCT && argumentType.kind == TypeKind.REU_OWN ->
            viewArgMatches(argumentType, param.type)
        else -> isAssignable(argumentType, param.type)
    }

    /** Whether [argumentType] may be borrowed by a view of [viewType]. */
    private fun viewArgMatches(argumentType: WolinType, viewType: WolinType): Boolean = when (argumentType.kind) {
        TypeKind.OWN, TypeKind.REU_OWN, TypeKind.RC -> sameType(argumentType.elementType ?: Types.unit, viewType)
        else -> assignableTo(argumentType, viewType)
    }

    /**
     * Checks an argument auto-borrowed by `T^` / `var T^`: an owner, a struct
     * lvalue, a field, or an array element whose address is passed. The
     * argument is never moved.
     */
    private fun checkBorrowArg(argument: Expr, param: Param) {
        val argumentType = checkExpr(argument, null, allowStruct = true)
        if (argumentType.isManagedType && argumentType.nullable) {
            throw SemaException("nullable own T must be checked for null before use")
        }
        if (!viewArgMatches(argumentType, param.type)) {
            throw SemaException("Attempt reassign ${param.type} $argumentType")
        }
        when {
            argumentType.isManagedType -> {
                if (argument !is VarRef && argument !is MemberAccess && argument !is ArrayAccess) {
                    throw SemaException("Borrow argument must be an owned variable, not a temporary owner")
                }
            }
            argument is VarRef -> {
                val symbol = resolved[argument] as? Symbol.DataSymbol
                if (symbol?.constValue != null || symbol?.enumValue != null) {
                    throw SemaException("Borrow argument must be a variable, field, or array element")
                }
            }
            argument is MemberAccess -> {
                if (argument.enumValue != null) {
                    throw SemaException("Borrow argument must be a variable, field, or array element")
                }
            }
            argument is ArrayAccess || argument is ThisRef -> Unit
            else -> throw SemaException("Borrow argument must be a variable, field, or array element")
        }
        // An owner's `val` binding is immutable but its object is not; every
        // other val root, val field, or read-only view rejects a `var` borrow.
        if (param.isVar && !argumentType.isManagedType) {
            valRootOf(argument)?.let {
                throw SemaException("Cannot pass val $it to mutable var view parameter")
            }
            valFieldOf(argument)?.let {
                throw SemaException("Cannot pass val field ${it.name} to mutable var view parameter")
            }
            if (argument is ThisRef && currentThisIsVal) {
                throw SemaException("Cannot pass val this to mutable var view parameter")
            }
            if (argument is VarRef) {
                val symbol = resolved[argument] as? Symbol.DataSymbol
                if (symbol?.isVal == true) {
                    throw SemaException("Cannot pass val ${argument.name} to mutable var view parameter")
                }
                if (symbol?.isReadOnlyElements == true) {
                    throw SemaException(
                        "Cannot pass read-only view ${argument.name} to mutable var view parameter",
                    )
                }
            }
        }
        // The borrow stays live until the call ends, so moving the root owner
        // through a later argument (or an inlined lambda body) is rejected.
        borrowedOwnerRoot(argument)?.let(ownership::borrow)
    }

    /**
     * The tracked owner at the root of a borrow lvalue: the owner variable
     * itself, or the owner behind a field or array element. `this` and plain
     * struct locals have no owner root.
     */
    private fun borrowedOwnerRoot(argument: Expr): Symbol.DataSymbol? {
        var current: Expr = argument
        while (true) {
            current = when (current) {
                is VarRef -> {
                    val symbol = resolved[current] as? Symbol.DataSymbol
                    return symbol?.takeIf { it.type.isManagedType }
                }
                is MemberAccess -> current.receiver
                is ArrayAccess -> current.array
                else -> return null
            }
        }
    }

    /** Validates that [argument] is mutable struct storage matching [param]. */
    private fun checkMutableStructArg(argument: Expr, param: Param) {
        val kindLabel = if (param.isOut) "out" else "mutable struct"
        when (argument) {
            is VarRef -> {
                val sym = resolved[argument] as? Symbol.DataSymbol
                    ?: throw SemaException("Argument to $kindLabel parameter must be a mutable struct, not ${argument.name}")
                if (sym.isVal) {
                    throw SemaException("Cannot pass val ${argument.name} to $kindLabel parameter")
                }
            }
            is ThisRef -> {
                if (currentThisIsVal) {
                    throw SemaException("Cannot pass val this to $kindLabel parameter")
                }
            }
            is ArrayAccess, is MemberAccess -> {
                val valRoot = valRootOf(argument)
                if (valRoot != null) {
                    throw SemaException("Cannot pass val $valRoot to $kindLabel parameter")
                }
                val roField = valFieldOf(argument)
                if (roField != null) {
                    throw SemaException("Cannot pass val field ${roField.name} to $kindLabel parameter")
                }
            }
            else -> throw SemaException("Argument to $kindLabel parameter must be mutable struct storage")
        }
        if (!sameType(argument.type, param.type)) {
            throw SemaException("Attempt reassign ${param.type} ${argument.type}")
        }
    }

    private fun checkOutArgument(argument: Expr, paramType: WolinType, label: String = "out") {
        when (argument) {
            is VarRef -> {
                val argType = checkExpr(argument, null)
                val sym = resolved[argument] as? Symbol.DataSymbol
                    ?: throw SemaException("Argument to $label parameter must be a mutable variable, not ${argument.name}")
                if (sym.constValue != null || sym.enumValue != null) {
                    throw SemaException("Cannot pass constant ${argument.name} to $label parameter")
                }
                if (sym.isVal) {
                    throw SemaException("Cannot pass val ${argument.name} to $label parameter")
                }
                if (sym.location is CpuRegister) {
                    throw SemaException("Cannot pass CPU flag variable ${argument.name} to $label parameter")
                }
                if (!sameType(argType, paramType)) {
                    throw SemaException("Attempt reassign $paramType $argType")
                }
            }
            is ArrayAccess -> {
                val argType = checkExpr(argument, null)
                if (argument.array.type.kind == TypeKind.STRING) {
                    throw SemaException("Cannot pass string element to $label parameter")
                }
                if (valRootOf(argument) != null || valFieldOf(argument) != null) {
                    throw SemaException("Cannot pass val element to $label parameter")
                }
                if (argType.kind == TypeKind.STRUCT) {
                    throw SemaException("Cannot pass struct element to $label parameter")
                }
                if (!sameType(argType, paramType)) {
                    throw SemaException("Attempt reassign $paramType $argType")
                }
            }
            is MemberAccess -> {
                val argType = checkExpr(argument, null)
                if (argument.enumValue != null) {
                    throw SemaException("Cannot pass enum entry to $label parameter")
                }
                if (valRootOf(argument) != null || valFieldOf(argument) != null) {
                    throw SemaException("Cannot pass val field to $label parameter")
                }
                if (argType.kind == TypeKind.ARRAY || argType.kind == TypeKind.STRUCT) {
                    throw SemaException("Cannot pass ${argument.name} to $label parameter")
                }
                if (!sameType(argType, paramType)) {
                    throw SemaException("Attempt reassign $paramType $argType")
                }
            }
            else -> throw SemaException("Argument to $label parameter must be a mutable variable, array element, or field")
        }
    }

    private fun enumBaseType(t: WolinType): WolinType =
        if (t.enumName != null) t.copy(enumName = null) else t

    private fun isValueStruct(type: WolinType): Boolean =
        type.kind == TypeKind.STRUCT && structTypes[type.structName]?.isValue == true

    private fun isScalarConstType(t: WolinType): Boolean = when (t.kind) {
        TypeKind.UBYTE, TypeKind.BYTE, TypeKind.UWORD, TypeKind.WORD,
        TypeKind.UDWORD, TypeKind.DWORD,
        TypeKind.BOOL, TypeKind.FLOAT -> true
        else -> false
    }

    /** Type-checks an array generator `{ index -> ... }` against `(indexType) -> elementType`. */
    private fun checkArrayGenerator(lit: FunctionLit, arrayType: WolinType, line: Int?) {
        val elem = arrayType.elementType
        if (elem == null || !isScalarConstType(elem)) {
            throw SemaException("Array generator requires a scalar element type", line)
        }
        if (lit.params.size != 1) {
            throw SemaException("Array generator must take 1 index parameter", line)
        }
        val indexType = arrayType.indexType ?: Types.ubyte
        val fnType = WolinType(TypeKind.FUNCTION, params = listOf(indexType), retType = elem)
        checkFunctionLiteral(lit, fnType)
    }

    private fun isHigherOrderInlineFun(decl: FunDecl): Boolean =
        decl.isInline && decl.fixedAddress == null && !decl.isExternal && !decl.isInterrupt &&
            decl.params.any { it.type.kind == TypeKind.FUNCTION }

    private fun checkInlineHigherOrderCycles() {
        val state = IdentityHashMap<FunDecl, Int>() // 1 = visiting, 2 = done
        fun dfs(fn: FunDecl) {
            when (state[fn]) {
                1 -> throw SemaException("Higher-order inline function ${fn.name} cannot be recursive")
                2 -> return
            }
            state[fn] = 1
            inlineCallEdges[fn]?.forEach { target ->
                if (isHigherOrderInlineFun(target)) dfs(target)
            }
            state[fn] = 2
        }
        inlineCallEdges.keys.filter(::isHigherOrderInlineFun).forEach(::dfs)
    }

    private fun checkFunctionLiteral(expr: FunctionLit, expected: WolinType?, isInlined: Boolean = false): WolinType {
        // The parameter types come from the expected type at the literal's
        // site; without one there is nothing to infer them from.
        val paramTypes = FunctionLiteralInfer.infer(expr, expected)
        expr.paramTypes = paramTypes
        expr.paramOwnCleanups = paramTypes.map { type ->
            if (type.isManagedType) ownCleanupFor(type, null) else null
        }
        expr.isInlined = isInlined
        val retType = expected?.retType ?: Types.unit
        if (!isInlined &&
            (paramTypes.any { it.isReuOwner } || retType.isReuOwner)
        ) {
            throw SemaException(
                "reuOwn T is only allowed as a local variable, parameter, or return type",
            )
        }
        val rcParamOrRet = paramTypes.any { it.isRcType } || retType.isRcType
        val ownParamOrRet = paramTypes.any { it.isOwnerType } || retType.isOwnerType
        if (!isInlined && rcParamOrRet && !ownParamOrRet) {
            throw SemaException("Rc<T> is not allowed in non-inlined function types")
        }
        if (!isInlined && ownParamOrRet) {
            throw SemaException("own T is not allowed in non-inlined function types")
        }
        val outer = scope
        val literalScope = scope.child()
        scope = literalScope
        val outerLabels = currentLabels
        currentLabels = collectLabels(expr.body)
        val outerThis = currentThis
        val outerThisType = currentThisType
        val outerThisIsVal = currentThisIsVal
        val outerInReceiverLambda = inReceiverLambda
        val lambdaRecvType = expected?.receiverType
        if (lambdaRecvType != null && !isInlined) {
            throw SemaException("Receiver lambda is only supported on inline fun parameters")
        }
        if (lambdaRecvType != null) {
            currentThisType = lambdaRecvType
            currentThis = receiverStructDecl(lambdaRecvType)
            currentThisIsVal = false
            inReceiverLambda = true
        } else if (!isInlined) {
            currentThis = null
            currentThisType = null
            currentThisIsVal = false
            inReceiverLambda = false
        }
        val outerReturnType = currentReturnType
        val hasViewParams = expected?.paramModes?.any { it.isView } == true
        if (hasViewParams && !isInlined) {
            throw SemaException("Borrowed view parameter T^ is only supported on inline fun parameters")
        }
        val outerLambdaDepth = currentLambdaDepth
        val newDepth = if (isInlined) {
            currentLambdaDepth
        } else {
            val d = if (currentLambdaDepth == 0) 1 else currentLambdaDepth + 1
            currentLambdaDepth = d
            d
        }
        val outerBorrowDepth = currentBorrowDepth
        if (hasViewParams) currentBorrowDepth++
        val outerInDefaultExpr = inDefaultExpr
        if (!isInlined) inDefaultExpr = false
        val ctx = if (isInlined) null else LambdaContext(expr, newDepth, outerThis).also { activeLambdas.addLast(it) }
        if (!isInlined) ownership.enterFunction()
        val inlineNullBefore = if (isInlined) ownership.snapshotNull() else null
        if (isInlined) ownership.enterMutationScope()
        try {
            expr.params.forEachIndexed { index, name ->
                val mode = expected?.paramModes?.getOrNull(index)
                val isView = mode?.isView == true
                val isReadOnly = if (isView) mode!!.isReadOnly else true
                val symbol = Symbol.DataSymbol(
                    paramTypes[index],
                    location = if (isView) DynamicAddress(IntLit(0, Types.uword), paramTypes[index].kind == TypeKind.ARRAY) else null,
                    init = null,
                    isVal = isReadOnly,
                    isParam = !isView,
                    isVolatile = isView,
                    isReadOnlyElements = isView && isReadOnly,
                    lambdaDepth = newDepth,
                    borrowDepth = currentBorrowDepth,
                )
                literalScope.declare(name, symbol)
                if (paramTypes[index].isOwnerType) ownership.declare(symbol)
            }
            currentReturnType = if (isInlined) outerReturnType else retType.takeIf { it.kind != TypeKind.UNIT }
            if (retType.kind != TypeKind.UNIT) {
                val valueType = checkBranch(expr.body, retType, asValue = true)
                if (!isAssignable(valueType, retType)) {
                    throw SemaException("Attempt reassign $retType $valueType")
                }
                if (retType.isOwnerType) {
                    val tail = validateOwnValueTail(expr.body)
                    if (tail != null) moveOwnValue(tail)
                } else if (retType.isRcType) {
                    validateRcValueTail(expr.body)
                }
            } else {
                expr.body.forEach { checkStmt(it) }
            }
        } finally {
            if (!isInlined) ownership.leaveFunction()
            if (isInlined) {
                val touched = ownership.leaveMutationScope()
                ownership.restoreNull(inlineNullBefore!!.withoutIdentity(touched))
            }
            if (ctx != null) activeLambdas.removeLast()
            currentBorrowDepth = outerBorrowDepth
            inDefaultExpr = outerInDefaultExpr
            currentLambdaDepth = outerLambdaDepth
            scope = outer
            currentLabels = outerLabels
            currentThis = outerThis
            currentThisType = outerThisType
            currentThisIsVal = outerThisIsVal
            inReceiverLambda = outerInReceiverLambda
            currentReturnType = outerReturnType
        }
        if (ctx != null) {
            val collected = buildList {
                ctx.thisCaptured?.let { add(it) }
                addAll(ctx.captures)
            }
            val collectedSymbols = ctx.capturedSymbols.toList()
            val inlineEnvEligible = collected.isNotEmpty() &&
                collected.all { it.mode == CaptureMode.BY_VALUE && !it.isDynamic } &&
                collected.sumOf { sizeOf(it.type) } <= 2
            expr.captures = collected
            expr.isInlineEnv = inlineEnvEligible
            capturedSymbolsByLit[expr] = collectedSymbols
        } else {
            expr.captures = emptyList()
            expr.isInlineEnv = false
        }
        expr.type = WolinType(
            TypeKind.FUNCTION,
            params = paramTypes,
            retType = retType,
            paramModes = expected?.paramModes.orEmpty(),
            receiverType = lambdaRecvType,
        )
        return expr.type
    }

    private fun isStructConstructorCall(call: Call): Boolean {
        val callee = call.callee as? VarRef ?: return false
        return lookup(callee.name) is Symbol.StructSymbol
    }

    private fun checkStructConstructorInit(call: Call, isGlobal: Boolean): WolinType {
        val callee = call.callee as VarRef
        val sym = lookup(callee.name) as Symbol.StructSymbol
        val decl = sym.decl
        if (call.typeArgs.isNotEmpty()) {
            throw SemaException("Struct ${decl.name} does not take type arguments", call.line)
        }
        if (call.trailingLambdaCount > 0) {
            throw SemaException("Struct ${decl.name} constructor does not accept trailing lambdas", call.line)
        }
        val assigned = mutableSetOf<String>()
        val fieldInits = mutableListOf<Pair<GlobalDecl, Expr>>()
        var seenNamed = false
        call.args.forEachIndexed { idx, arg ->
            val argName = call.argNames.getOrNull(idx)
            val field = if (argName != null) {
                seenNamed = true
                decl.fields.firstOrNull { it.name == argName }
                    ?: throw SemaException("Struct ${decl.name} has no field $argName", call.line)
            } else {
                if (seenNamed) {
                    throw SemaException("Positional argument cannot follow a named argument", call.line)
                }
                if (idx >= decl.fields.size) {
                    throw SemaException(
                        "Struct ${decl.name} has ${decl.fields.size} fields but got ${call.args.size} arguments",
                        call.line,
                    )
                }
                decl.fields[idx]
            }
            if (!assigned.add(field.name)) {
                throw SemaException("Duplicate field initializer '${field.name}' for struct ${decl.name}", call.line)
            }
            requireFieldVisible(field, decl)
            val checkedExpr: Expr = when {
                arg is Call && isStructConstructorCall(arg) -> {
                    val nestedType = checkStructConstructorInit(arg, isGlobal)
                    if (!sameType(nestedType, field.type)) {
                        throw SemaException("Attempt reassign ${field.type} $nestedType", call.line)
                    }
                    arg
                }
                arg is Ast.ArrayLiteral && field.type.kind == TypeKind.ARRAY && !field.type.isSlice -> {
                    checkArrayInit(arg, field.type)
                }
                arg is StringLit && field.type.kind == TypeKind.ARRAY && !field.type.isSlice -> {
                    checkArrayInit(arg, field.type)
                }
                else -> {
                    val argType = checkExpr(arg, field.type)
                    if (!assignableTo(argType, field.type)) {
                        throw SemaException("Attempt reassign ${field.type} $argType", call.line)
                    }
                    if (field.type.isOwnerType) {
                        validateOwnMoveSource(arg)
                        moveOwnValue(arg)
                    } else if (field.type.isRcType) {
                        validateRcSource(arg)
                    }
                    if (isGlobal && arg !is StringLit && !isConstantExpr(arg)) {
                        throw SemaException("Global struct field '${field.name}' initialiser must be a constant expression", call.line)
                    }
                    arg
                }
            }
            fieldInits += field to checkedExpr
        }
        val structType = Types.struct(decl.name)
        resolved[callee] = sym
        call.resolvedStructCtor = decl
        call.structFieldInits = fieldInits
        call.type = structType
        return structType
    }

    private fun hasImplicitReceiverCallable(receiverType: WolinType, name: String, typeArgs: List<WolinType>): Boolean {
        if (receiverType.kind == TypeKind.TRAIT) {
            val trait = traitTypes[receiverType.traitName]
            if (trait != null && trait.effectiveMethods.any { it.name == name }) return true
        }
        val owner = receiverStructDecl(receiverType)
        if (owner != null) {
            val cands = methodsByStruct[owner]?.get(name)
            if (cands != null && cands.any { isVisibleFrom(it.decl.visibility, structScopes[owner], currentFile) }) {
                return true
            }
        }
        return hasMatchingExtension(name, receiverType, typeArgs)
    }

    private fun checkFunctionValueArgs(expr: Call, name: String, fnType: WolinType, valueArgs: List<Expr>) {
        val params = fnType.params
        if (params.size != valueArgs.size) {
            throw SemaException(
                "Function $name expects ${params.size} arguments " +
                    "but got ${valueArgs.size}"
            )
        }
        valueArgs.forEachIndexed { index, argument ->
            val paramType = params[index]
            val paramMode = fnType.paramModes.getOrNull(index)
            val isViewArg = paramMode?.isView == true
            val argumentType = checkExpr(
                argument,
                paramType,
                allowStruct = isViewArg || paramType.kind == TypeKind.STRUCT || paramType.kind == TypeKind.TRAIT,
            )
            if (!assignableTo(argumentType, paramType)) {
                throw SemaException("Attempt reassign $paramType $argumentType")
            }
            if (!isViewArg && paramType.isSlice && isVolatileSliceSource(argument)) {
                throw SemaException("Cannot pass volatile array to non-volatile slice parameter")
            }
            if (paramType.isOwnerType) {
                validateOwnMoveSource(argument)
                moveOwnValue(argument)
            } else if (paramType.isRcType) {
                validateRcSource(argument)
            }
            if (isViewArg && !paramMode!!.isReadOnly) {
                val valRoot = valRootOf(argument)
                if (valRoot != null) {
                    throw SemaException("Cannot pass val $valRoot to mutable var view parameter")
                }
                if (argument is ThisRef && currentThisIsVal) {
                    throw SemaException("Cannot pass val this to mutable var view parameter")
                }
                if (argument is VarRef) {
                    val argSym = resolved[argument] as? Symbol.DataSymbol
                    if (argSym?.isReadOnlyElements == true) {
                        throw SemaException("Cannot pass read-only view ${argument.name} to mutable var view parameter")
                    }
                }
            }
        }
        expr.argTraitTargets = params.mapIndexed { index, pType ->
            coercedTraitTarget(valueArgs[index].type, pType)
        }
    }

    private fun recordCapture(sym: Symbol.DataSymbol, name: String) {
        if (sym.lambdaDepth <= 0 || sym.lambdaDepth >= currentLambdaDepth) return
        if (sym.isConst || sym.enumValue != null) return
        if (sym.location is CpuRegister) {
            throw SemaException("Cannot capture CPU register $name")
        }
        val mode = if (
            sym.isVal &&
            sym.type.kind != TypeKind.STRUCT &&
            sym.type.kind != TypeKind.ARRAY &&
            sym.type.kind != TypeKind.TRAIT &&
            sym.type.kind != TypeKind.FUNCTION &&
            sym.location !is DynamicAddress
        ) CaptureMode.BY_VALUE else CaptureMode.BY_REF
        val effectiveBorrow = maxOf(
            if (mode == CaptureMode.BY_REF || sym.location is DynamicAddress) sym.borrowDepth else 0,
            capturingVars[sym] ?: 0,
        )
        for (ctx in activeLambdas) {
            if (ctx.depth > sym.lambdaDepth) {
                if (typeHoldsManaged(sym.type)) {
                    if (typeHoldsReuOwn(sym.type)) {
                        throw SemaException(
                            "reuOwn T is only allowed as a local variable, parameter, or return type",
                        )
                    }
                    if (typeHoldsRc(sym.type) && !typeHoldsOwn(sym.type)) {
                        throw SemaException("Rc<T> is not allowed in non-inlined closures")
                    }
                    throw SemaException("own T is not allowed in non-inlined closures")
                }
                if (ctx.seenSymbols.put(sym, true) == null) {
                    ctx.captures += CaptureInfo(
                        name = name,
                        type = sym.type,
                        mode = mode,
                        isVolatile = sym.isVolatile,
                        isDynamic = sym.location is DynamicAddress,
                        isThis = false,
                        borrowDepth = effectiveBorrow,
                        isParam = sym.isParam,
                        isHeapBoxed = sym.isHeapBoxed,
                    )
                    ctx.capturedSymbols += sym
                    capturingLitsBySymbol.getOrPut(sym) { mutableListOf() }.add(ctx.lit)
                }
                if (effectiveBorrow > ctx.maxBorrowDepth) {
                    ctx.maxBorrowDepth = effectiveBorrow
                }
            }
        }
    }

    private fun recordThisCapture(struct: StructDecl) {
        for (ctx in activeLambdas) {
            if (ctx.thisCaptured == null) {
                ctx.thisCaptured = CaptureInfo(
                    name = "__this",
                    type = Types.struct(struct.name),
                    mode = CaptureMode.BY_REF,
                    isVolatile = struct.isVolatile,
                    isDynamic = false,
                    isThis = true,
                    borrowDepth = 0,
                )
            }
        }
    }

    private fun checkFreeClosure(expr: FreeClosureExpr): WolinType {
        val targetType = checkExpr(expr.target, null)
        if (targetType.kind != TypeKind.FUNCTION) {
            throw SemaException("freeClosure requires a function-typed closure, not $targetType", expr.line)
        }
        if (heapClosureRuntime == null) {
            heapClosureRuntime = resolveHeapClosureRuntimeOrNull()
                ?: throw SemaException("freeClosure requires stdlib/wolin/heap.kt (missing wolin.__closureFreeEnv)", expr.line)
        }
        recordFreeClosureUse()
        return Types.unit.also { expr.type = it }
    }

    private fun resolveHeapClosureRuntimeOrNull(): HeapClosureRuntime? {
        fun findFn(name: String, expectedParams: List<WolinType>, expectedReturn: WolinType): Symbol.FunSymbol? {
            fun matches(fn: FunDecl): Boolean {
                if (fn.name != name || fn.params.size != expectedParams.size) return false
                if (!fn.params.zip(expectedParams).all { (p, t) -> sameType(p.type, t) }) return false
                return sameType(fn.retType ?: Types.unit, expectedReturn)
            }
            val fromScope = when (val sym = lookup(name)) {
                is Symbol.FunSymbol -> sym.takeIf { matches(it.decl) }
                is Symbol.FunOverloadSet -> sym.candidates.firstOrNull { matches(it.decl) }
                else -> null
            }
            if (fromScope != null) return fromScope
            val prog = program ?: return null
            for (file in prog.files) {
                if (file.packageName != "wolin") continue
                val fn = file.functions.firstOrNull { matches(it) }
                if (fn != null) return Symbol.FunSymbol(fn, file.mangledPrefix)
            }
            return null
        }
        val allocEnv = findFn("__closureAllocEnv", listOf(Types.uword), Types.uword) ?: return null
        val freeEnv = findFn("__closureFreeEnv", listOf(Types.uword), Types.unit) ?: return null
        val boxAlloc = findFn("__closureBoxAlloc", listOf(Types.uword), Types.uword) ?: return null
        val boxRetain = findFn("__closureBoxRetain", listOf(Types.uword), Types.unit) ?: return null
        val boxRelease = findFn("__closureBoxRelease", listOf(Types.uword), Types.unit) ?: return null
        return HeapClosureRuntime(allocEnv, freeEnv, boxAlloc, boxRetain, boxRelease)
    }

    /**
     * Resolves the direct calls that release an `own T`: the `Drop` impl's
     * `drop` method and `heapFree`. Null only when [type] is not an owner, or
     * is still the type parameter of a generic template.
     */
    /**
     * Moves [expr] when it names a tracked `own T` local or parameter. A
     * temporary owner produced by a call is consumed by the move itself and
     * has no source state to update.
     */
    private fun moveOwnValue(expr: Expr) {
        if (expr !is VarRef) return
        val symbol = resolved[expr] as? Symbol.DataSymbol ?: return
        if (symbol.type.isOwnerType) ownership.move(symbol, expr.name)
    }

    /**
     * An `own` rvalue is move-ready only when it is a direct variable move or
     * a call (including `heapNew`). A composed expression (an `if`/`when`
     * selecting between owners) has no single source handle to zero, so v1
     * rejects it instead of risking a double drop.
     */
    private fun validateOwnMoveSource(expr: Expr) {
        when (expr) {
            is VarRef, is Call, is NullLit -> Unit
            is MemberAccess, is ArrayAccess -> {
                if (!expr.type.isOwnerType) {
                    throw SemaException("own T must come from a call or a variable move")
                }
                valRootOf(expr)?.let { throw SemaException("Cannot move from val $it") }
                valFieldOf(expr)?.let { throw SemaException("Cannot move from val field ${it.name}") }
            }
            else -> throw SemaException("own T must come from a call or a variable move")
        }
    }

    private fun validateRcSource(expr: Expr) {
        when (expr) {
            is VarRef, is Call, is NullLit, is MemberAccess, is ArrayAccess -> Unit
            else -> throw SemaException("Rc<T> must come from a call or a variable")
        }
    }

    private fun validateRcValueTail(stmts: List<Stmt>): Expr? {
        val last = stmts.lastOrNull() ?: return null
        if (last is ExprStmt) {
            validateRcSource(last.expr)
            return last.expr
        }
        if (branchTerminates(stmts)) return null
        throw SemaException("Rc<T> must come from a call or a variable")
    }

    /**
     * Validates the tail of a statement list that produces an `own` value (an
     * inlined lambda's result in v1). Returns the move source so the caller
     * can mark it moved. A composed `if`/`when` tail has no single handle to
     * zero and is rejected, unless every path terminates — then no tail value
     * is produced. A trailing block is rejected the same way: the emitter does
     * not turn block tails into values, so an own value there would be lost.
     * A non-local `return` tail is validated by the return statement itself.
     */
    private fun validateOwnValueTail(stmts: List<Stmt>): Expr? {
        val last = stmts.lastOrNull() ?: return null
        if (last is ExprStmt) {
            validateOwnMoveSource(last.expr)
            return last.expr
        }
        if (branchTerminates(stmts)) return null
        throw SemaException("own T must come from a call or a variable move")
    }

    /** Whether the statement list leaves the enclosing body on every path. */
    private fun branchTerminates(stmts: List<Stmt>): Boolean {
        val last = stmts.lastOrNull() ?: return false
        return when (last) {
            is ReturnStmt, is ReturnAtStmt, is BreakStmt, is ContinueStmt -> true
            is BlockStmt -> branchTerminates(last.body)
            is IfStmt ->
                last.otherwise.isNotEmpty() &&
                    branchTerminates(last.then) && branchTerminates(last.otherwise)
            is WhenStmt ->
                last.entries.any { it.isElse } && last.entries.all { branchTerminates(it.body) }
            else -> false
        }
    }

    /** Whether [type] is or contains an `own T` handle in the current file's visible structs. */
    private fun typeHoldsOwn(type: WolinType): Boolean =
        typeContainsOwn(type) { name -> structTypes[name] }

    /** Whether [type] is or contains an `Rc<T>` handle. */
    private fun typeHoldsRc(type: WolinType): Boolean =
        typeContainsRc(type) { name -> structTypes[name] }

    /** Whether [type] is or contains any compiler-managed handle. */
    private fun typeHoldsManaged(type: WolinType): Boolean =
        typeContainsManaged(type) { name -> structTypes[name] }

    /** Whether [type] is or contains a `reuOwn T` handle. */
    private fun typeHoldsReuOwn(type: WolinType): Boolean =
        typeContainsReuOwn(type) { name -> structTypes[name] }

    /** Rejects owning arrays in function/method parameter and return positions. */
    private fun rejectOwningArraySignature(type: WolinType, line: Int? = null) {
        if (type.kind != TypeKind.ARRAY || !typeHoldsManaged(type)) return
        if (typeHoldsRc(type) && !typeHoldsOwn(type)) {
            if (type.isSlice) throw SemaException("Rc<T> is not allowed in array views", line)
            throw SemaException("Rc<T> arrays are only allowed as local variables or struct fields", line)
        }
        if (type.isSlice) throw SemaException("own T is not allowed in array views", line)
        throw SemaException("own T arrays are only allowed as local variables or struct fields", line)
    }

    /** Rejects `own` (or owning aggregates) nested in a closure value that is never spliced. */
    private fun validateOwnFunctionType(type: WolinType, allow: Boolean, line: Int? = null) {
        if (allow || type.kind != TypeKind.FUNCTION) return
        if (type.params.any { typeHoldsReuOwn(it) } || (type.retType?.let { typeHoldsReuOwn(it) } == true)) {
            throw SemaException(
                "reuOwn T is only allowed as a local variable, parameter, or return type",
                line,
            )
        }
        val hasRc = type.params.any { typeHoldsRc(it) } || (type.retType?.let { typeHoldsRc(it) } == true)
        val hasOwn = type.params.any { typeHoldsOwn(it) } || (type.retType?.let { typeHoldsOwn(it) } == true)
        if (hasRc && !hasOwn) {
            throw SemaException("Rc<T> is not allowed in non-inlined function types", line)
        }
        if (hasOwn) {
            throw SemaException("own T is not allowed in non-inlined function types", line)
        }
    }

    /** An owner receiver must be named or field/element storage, never a temporary. */
    private fun checkOwnReceiver(receiver: Expr, receiverType: WolinType) {
        if (receiverType.isManagedType) {
            if (receiverType.nullable) {
                throw SemaException("nullable own T must be checked for null before use")
            }
            if (receiver !is VarRef && receiver !is MemberAccess && receiver !is ArrayAccess) {
                if (receiverType.isRcType) {
                    throw SemaException("Rc<T> must be bound to a local variable")
                }
                throw SemaException("own T must be bound to a local variable")
            }
        }
    }

    private data class NullFacts(
        val whenTrue: Set<Symbol.DataSymbol> = emptySet(),
        val whenFalse: Set<Symbol.DataSymbol> = emptySet(),
    )

    private fun identitySymbolSet(): MutableSet<Symbol.DataSymbol> =
        java.util.Collections.newSetFromMap(IdentityHashMap())

    private fun Set<Symbol.DataSymbol>.unionIdentity(other: Collection<Symbol.DataSymbol>): Set<Symbol.DataSymbol> {
        val out = identitySymbolSet()
        out.addAll(this)
        out.addAll(other)
        return out
    }

    private fun Set<Symbol.DataSymbol>.intersectIdentity(other: Set<Symbol.DataSymbol>): Set<Symbol.DataSymbol> {
        val out = identitySymbolSet()
        for (symbol in this) if (other.contains(symbol)) out.add(symbol)
        return out
    }

    private fun Set<Symbol.DataSymbol>.withoutIdentity(removed: Set<Symbol.DataSymbol>): Set<Symbol.DataSymbol> {
        val out = identitySymbolSet()
        for (symbol in this) if (!removed.contains(symbol)) out.add(symbol)
        return out
    }

    private fun nullableOwnerSymbol(expr: Expr): Symbol.DataSymbol? =
        (expr as? VarRef)?.let { resolved[it] as? Symbol.DataSymbol }?.takeIf {
            it.type.isManagedType && it.type.nullable
        }

    private fun conditionFacts(cond: Expr): NullFacts = when (cond) {
        is BinaryOp -> when (cond.op) {
            "==", "!=" -> {
                val symbol = when {
                    cond.left is NullLit -> nullableOwnerSymbol(cond.right)
                    cond.right is NullLit -> nullableOwnerSymbol(cond.left)
                    else -> null
                }
                if (symbol == null) {
                    NullFacts()
                } else if (cond.op == "!=") {
                    NullFacts(whenTrue = identitySymbolSet().apply { add(symbol) })
                } else {
                    NullFacts(whenFalse = identitySymbolSet().apply { add(symbol) })
                }
            }
            "&&" -> {
                val leftFacts = conditionFacts(cond.left)
                val rightFacts = conditionFacts(cond.right)
                NullFacts(whenTrue = leftFacts.whenTrue.unionIdentity(rightFacts.whenTrue))
            }
            "||" -> {
                val leftFacts = conditionFacts(cond.left)
                val rightFacts = conditionFacts(cond.right)
                NullFacts(whenFalse = leftFacts.whenFalse.unionIdentity(rightFacts.whenFalse))
            }
            else -> NullFacts()
        }
        is UnaryOp -> if (cond.op == "!") {
            val inner = conditionFacts(cond.operand)
            NullFacts(whenTrue = inner.whenFalse, whenFalse = inner.whenTrue)
        } else NullFacts()
        else -> NullFacts()
    }

    private fun checkConditionAndFacts(cond: Expr, what: String): NullFacts {
        requireBool(checkExpr(cond, null), what)
        return conditionFacts(cond)
    }

    private fun requireNullableOwnerGate(source: WolinType, target: WolinType) {
        if (target.isManagedType && !target.nullable &&
            source.isManagedType && source.nullable && source.kind == target.kind
        ) {
            throw SemaException("nullable own T must be checked for null before use")
        }
    }

    private fun updateNullableOwnerFact(symbol: Symbol.DataSymbol, value: Expr) {
        if (!symbol.type.isManagedType || !symbol.type.nullable) return
        val type = value.type
        if (type.isManagedType && !type.nullable) {
            ownership.markNonNull(symbol)
        } else {
            ownership.clearNonNull(symbol)
        }
    }

    /**
     * Checks mutually exclusive branches from the same ownership snapshot and
     * joins the states they leave. [includeBefore] adds the fall-through path
     * of a branch without an `else`. Nullable-owner facts are narrowed by
     * [branchNullFacts] and only paths that reach the join contribute.
     */
    private fun <T> checkExclusiveBranches(
        includeBefore: Boolean,
        branches: List<() -> T>,
        branchNullFacts: List<Set<Symbol.DataSymbol>>? = null,
        branchTerminates: List<Boolean>? = null,
    ): List<T> {
        val before = ownership.snapshot()
        val nullBefore = ownership.snapshotNull()
        val ends = mutableListOf<Map<Symbol.DataSymbol, OwnState>>()
        val reachingNull = mutableListOf<Set<Symbol.DataSymbol>>()
        val results = mutableListOf<T>()
        branches.forEachIndexed { index, branch ->
            ownership.restore(before)
            ownership.restoreNull(nullBefore)
            branchNullFacts?.getOrNull(index)?.let { ownership.applyNonNull(it) }
            results += branch()
            ends += ownership.snapshot()
            if (branchTerminates?.getOrNull(index) != true) {
                reachingNull += ownership.snapshotNull()
            }
        }
        ownership.restore(ownership.merge(before, ends, includeBefore))
        val mergedNull = if (reachingNull.isEmpty()) {
            identitySymbolSet()
        } else {
            var merged = reachingNull.first()
            for (end in reachingNull.drop(1)) merged = merged.intersectIdentity(end)
            merged
        }
        ownership.restoreNull(mergedNull)
        return results
    }

    /** Checks a loop body with fresh condition facts and conservative exit facts. */
    private fun checkLoop(condition: (() -> NullFacts?)?, body: () -> Unit) {
        val nullBefore = ownership.snapshotNull()
        ownership.enterLoop()
        ownership.enterMutationScope()
        try {
            val facts = if (condition != null) {
                ownership.restoreNull(nullBefore)
                condition()
            } else {
                null
            }
            ownership.clearNullFacts()
            facts?.let { ownership.applyNonNull(it.whenTrue) }
            body()
        } finally {
            val touched = ownership.leaveMutationScope()
            ownership.leaveLoop()
            ownership.restoreNull(nullBefore.withoutIdentity(touched))
        }
    }

    private fun ownCleanupFor(type: WolinType, line: Int?): OwnCleanup? {
        if (!type.isManagedType) return null
        val element = type.elementType ?: return null
        if (element.kind == TypeKind.TYPE_PARAM) return null
        val label = when {
            type.isReuOwner -> "reuOwn"
            type.isRcType -> "Rc<T>"
            else -> "own"
        }
        val struct = structDeclOf(element)
            ?: throw SemaException("$label requires a struct type, not $element", line)
        // Per binding: an inherent or unrelated zero-param `drop` must not be
        // mistaken for the destructor, while a `Drop` inherited through an
        // ancestor trait (`trait Base : Drop`) still qualifies.
        val binding = methodsByStruct[struct]?.get("drop")?.firstOrNull { binding ->
            binding.decl.params.isEmpty() &&
                binding.traitNames.any { traitName -> isSubTrait(traitName, "Drop") }
        } ?: throw SemaException("$label $element has no Drop impl", line)
        val dropSymbol = Mangler.methodSymbol(binding.prefix, binding.decl)
        if (type.isRcType) {
            val free = ownHeapFreeOrNull()
                ?: throw SemaException("Rc<T> requires wolin.heapFree", line)
            val retain = wolinFunctionOrNull("__rcRetain", listOf(Types.uword), Types.uword)
            val release = wolinFunctionOrNull("__rcRelease", listOf(Types.uword), Types.bool)
            if (retain == null || release == null) {
                throw SemaException("Rc<T> requires wolin.rc runtime", line)
            }
            return OwnCleanup(
                dropSymbol = dropSymbol,
                freeSymbol = Mangler.functionSymbol(free.prefix, free.decl),
                elementType = element,
                isRc = true,
                retainSymbol = Mangler.functionSymbol(retain.prefix, retain.decl),
                releaseSymbol = Mangler.functionSymbol(release.prefix, release.decl),
            )
        }
        if (type.isReuOwner) {
            if (containsTraitOrFunctionField(element)) {
                throw SemaException("reuOwn T cannot contain trait or function fields", line)
            }
            val size = typeSize(element)
            if (size !in 1..2048) {
                throw SemaException("reuOwn T size must fit the REU cache (1..2048 bytes)", line)
            }
            val pinRead = wolinFunctionOrNull("reuPinRead", listOf(Types.udword), Types.uword)
            val pinWrite = wolinFunctionOrNull("reuPinWrite", listOf(Types.udword), Types.uword)
            val unpin = wolinFunctionOrNull("reuUnpin", listOf(Types.udword), Types.unit)
            val free = wolinFunctionOrNull("reuFree", listOf(Types.udword), Types.bool)
            if (pinRead == null || pinWrite == null || unpin == null || free == null) {
                throw SemaException("reuOwn T requires wolin.reu_heap", line)
            }
            return OwnCleanup(
                dropSymbol = dropSymbol,
                freeSymbol = Mangler.functionSymbol(free.prefix, free.decl),
                elementType = element,
                isReu = true,
                pinReadSymbol = Mangler.functionSymbol(pinRead.prefix, pinRead.decl),
                pinWriteSymbol = Mangler.functionSymbol(pinWrite.prefix, pinWrite.decl),
                unpinSymbol = Mangler.functionSymbol(unpin.prefix, unpin.decl),
            )
        }
        val free = ownHeapFreeOrNull()
            ?: throw SemaException("own T requires wolin.heapFree", line)
        return OwnCleanup(
            dropSymbol = dropSymbol,
            freeSymbol = Mangler.functionSymbol(free.prefix, free.decl),
            elementType = element,
        )
    }

    private fun containsTraitOrFunctionField(type: WolinType): Boolean {
        val visited = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<StructDecl, Boolean>(),
        )
        fun walk(t: WolinType): Boolean {
            return when (t.kind) {
                TypeKind.TRAIT, TypeKind.FUNCTION -> true
                TypeKind.ARRAY -> t.elementType?.let(::walk) == true
                TypeKind.STRUCT -> {
                    val decl = structDeclOf(t) ?: return false
                    if (!visited.add(decl)) return false
                    decl.fields.any { walk(it.type) }
                }
                else -> false
            }
        }
        return walk(type)
    }

    private fun wolinFunctionOrNull(
        name: String,
        expectedParams: List<WolinType>,
        expectedReturn: WolinType,
    ): Symbol.FunSymbol? {
        fun matches(fn: FunDecl): Boolean =
            fn.name == name && fn.params.size == expectedParams.size &&
                fn.params.zip(expectedParams).all { (p, t) -> sameType(p.type, t) } &&
                sameType(fn.retType ?: Types.unit, expectedReturn)
        val fromScope = when (val sym = lookup(name)) {
            is Symbol.FunSymbol -> sym.takeIf { matches(it.decl) }
            is Symbol.FunOverloadSet -> sym.candidates.firstOrNull { matches(it.decl) }
            else -> null
        }
        return fromScope ?: program?.files?.asSequence()
            ?.filter { it.packageName == "wolin" }
            ?.mapNotNull { file ->
                file.functions.firstOrNull(::matches)?.let { Symbol.FunSymbol(it, file.mangledPrefix) }
            }
            ?.firstOrNull()
    }

    /** The program's `heapFree(uword)`, whether or not the file imports it. */
    private fun ownHeapFreeOrNull(): Symbol.FunSymbol? {
        ownHeapFree?.let { return it }
        fun matches(fn: FunDecl): Boolean =
            fn.name == "heapFree" && fn.params.size == 1 &&
                sameType(fn.params[0].type, Types.uword) &&
                sameType(fn.retType ?: Types.unit, Types.unit)
        val fromScope = when (val sym = lookup("heapFree")) {
            is Symbol.FunSymbol -> sym.takeIf { matches(it.decl) }
            is Symbol.FunOverloadSet -> sym.candidates.firstOrNull { matches(it.decl) }
            else -> null
        }
        val resolved = fromScope ?: program?.files?.asSequence()
            ?.filter { it.packageName == "wolin" }
            ?.mapNotNull { file ->
                file.functions.firstOrNull(::matches)?.let { Symbol.FunSymbol(it, file.mangledPrefix) }
            }
            ?.firstOrNull()
        ownHeapFree = resolved
        return resolved
    }

    private fun collectExprLits(expr: Expr, visitedSyms: MutableSet<Symbol.DataSymbol> = java.util.Collections.newSetFromMap(IdentityHashMap())): List<FunctionLit> = when (expr) {
        is FunctionLit -> listOf(expr)
        is IsCheck -> collectExprLits(expr.value, visitedSyms)
        is AsCast -> collectExprLits(expr.value, visitedSyms)
        is VarRef -> {
            val sym = resolved[expr] as? Symbol.DataSymbol
            if (sym != null && !sym.isParam && visitedSyms.add(sym)) {
                taintedLitsByLocal[sym].orEmpty().toList()
            } else emptyList()
        }
        is IfExpr -> {
            val l1 = expr.then.lastOrNull()?.let { (it as? ExprStmt)?.expr }?.let { collectExprLits(it, visitedSyms) }.orEmpty()
            val l2 = expr.otherwise.lastOrNull()?.let { (it as? ExprStmt)?.expr }?.let { collectExprLits(it, visitedSyms) }.orEmpty()
            l1 + l2
        }
        is WhenExpr -> expr.entries.flatMap { entry ->
            entry.body.lastOrNull()?.let { (it as? ExprStmt)?.expr }?.let { collectExprLits(it, visitedSyms) }.orEmpty()
        }
        is ArrayAccess -> {
            val sym = (expr.array as? VarRef)?.let { resolved[it] as? Symbol.DataSymbol }
            if (sym != null && !sym.isParam && visitedSyms.add(sym)) {
                taintedLitsByLocal[sym].orEmpty().toList()
            } else emptyList()
        }
        else -> emptyList()
    }

    private fun tryPromoteEscapingClosures(expr: Expr, reason: String) {
        val lits = collectExprLits(expr)
        if (lits.isEmpty()) return
        val candidates = lits.filter { it.captures.isNotEmpty() && !it.isInlineEnv && !it.isHeapEnv }
        if (candidates.isEmpty()) return

        for (lit in candidates) {
            if (lit.captures.any { it.borrowDepth > 0 }) {
                throw SemaException("Capturing lambda cannot outlive its reuRead/reuWrite block")
            }
            if (lit.captures.any { it.isThis }) {
                throw SemaException("Capturing lambda capturing 'this' cannot $reason")
            }
            val syms = capturedSymbolsByLit[lit].orEmpty()
            for (sym in syms) {
                if (sym.type.kind == TypeKind.STRUCT ||
                    sym.type.kind == TypeKind.ARRAY ||
                    sym.type.kind == TypeKind.TRAIT ||
                    sym.type.kind == TypeKind.FUNCTION ||
                    sym.location is DynamicAddress
                ) {
                    throw SemaException("Capturing lambda capturing ${sym.type} cannot $reason")
                }
                if (!sym.isVal && (sym.location != null || sym.isParam)) {
                    throw SemaException("Capturing lambda cannot $reason")
                }
            }
        }
        val rt = heapClosureRuntime ?: resolveHeapClosureRuntimeOrNull()
            ?: throw SemaException("Capturing lambda cannot $reason (requires stdlib/wolin/heap.kt)")
        heapClosureRuntime = rt
        recordClosureHeapUse()

        for (lit in candidates) {
            lit.isHeapEnv = true
            val syms = capturedSymbolsByLit[lit].orEmpty()
            for (sym in syms) {
                if (!sym.isVal && !sym.isHeapBoxed) {
                    sym.isHeapBoxed = true
                    localDeclBySymbol[sym]?.isHeapBoxed = true
                    for (otherLit in capturingLitsBySymbol[sym].orEmpty()) {
                        val otherSyms = capturedSymbolsByLit[otherLit].orEmpty()
                        val offset = if (otherLit.captures.firstOrNull()?.isThis == true) 1 else 0
                        otherLit.captures = otherLit.captures.mapIndexed { idx, cap ->
                            val symIdx = idx - offset
                            if (symIdx >= 0 && symIdx < otherSyms.size && otherSyms[symIdx] === sym) {
                                cap.copy(isHeapBoxed = true)
                            } else {
                                cap
                            }
                        }
                    }
                }
            }
        }
    }

    private fun exprCapturingBorrowDepth(expr: Expr): Int? = when (expr) {
        is FunctionLit -> if (expr.captures.isEmpty() || expr.isInlineEnv || expr.isHeapEnv) null else expr.captures.maxOf { it.borrowDepth }
        is IsCheck -> exprCapturingBorrowDepth(expr.value)
        is AsCast -> exprCapturingBorrowDepth(expr.value)
        is VarRef -> {
            val sym = resolved[expr] as? Symbol.DataSymbol
            when {
                sym == null -> null
                sym.isParam && sym.type.kind == TypeKind.FUNCTION -> 0
                sym in capturingVars -> {
                    val tainted = taintedLitsByLocal[sym]
                    if (tainted != null && tainted.isNotEmpty() && tainted.all { it.captures.isEmpty() || it.isInlineEnv || it.isHeapEnv }) {
                        null
                    } else {
                        capturingVars[sym]
                    }
                }
                else -> null
            }
        }
        is IfExpr -> {
            val d1 = expr.then.lastOrNull()?.let { (it as? ExprStmt)?.expr }?.let(::exprCapturingBorrowDepth)
            val d2 = expr.otherwise.lastOrNull()?.let { (it as? ExprStmt)?.expr }?.let(::exprCapturingBorrowDepth)
            listOfNotNull(d1, d2).maxOrNull()
        }
        is WhenExpr -> expr.entries.mapNotNull { entry ->
            entry.body.lastOrNull()?.let { (it as? ExprStmt)?.expr }?.let(::exprCapturingBorrowDepth)
        }.maxOrNull()
        is ArrayAccess -> {
            val sym = (expr.array as? VarRef)?.let { resolved[it] as? Symbol.DataSymbol }
            if (sym != null && sym in capturingVars) {
                val tainted = taintedLitsByLocal[sym]
                if (tainted != null && tainted.isNotEmpty() && tainted.all { it.captures.isEmpty() || it.isInlineEnv || it.isHeapEnv }) {
                    null
                } else {
                    capturingVars[sym]
                }
            } else null
        }
        else -> null
    }

    private fun checkIfExpr(expr: IfExpr, expected: WolinType?): WolinType {
        val condFacts = checkConditionAndFacts(expr.cond, "if")
        val types = checkExclusiveBranches(
            includeBefore = expr.otherwise.isEmpty(),
            branches = listOf(
                { checkBranch(expr.then, expected, asValue = true) },
                { checkBranch(expr.otherwise, expected, asValue = true) },
            ),
            branchNullFacts = listOf(condFacts.whenTrue, condFacts.whenFalse),
            branchTerminates = listOf(
                branchTerminates(expr.then),
                branchTerminates(expr.otherwise),
            ),
        )
        expr.type = unifyBranchTypes(types)
        return expr.type
    }

    private fun checkArrayAccess(expr: ArrayAccess): WolinType {
        val arrayType = checkExpr(expr.array, null)
        val elementType = when (arrayType.kind) {
            TypeKind.ARRAY -> arrayType.elementType ?: Types.unit
            // A string is an array of bytes; indexing it yields a `ubyte`.
            TypeKind.STRING -> Types.ubyte
            else -> throw SemaException("Cannot index a value of type $arrayType")
        }
        val indexType = checkExpr(expr.index, null)
        if (!indexType.isInteger) {
            throw SemaException("Array index must be an integer, not $indexType")
        }
        expr.type = elementType
        return expr.type
    }

    private fun requireFieldVisible(field: GlobalDecl, owner: StructDecl) {
        if (!isVisibleFrom(field.visibility, structScopes[owner], currentFile)) {
            throw SemaException(
                "Cannot access ${field.visibility.name.lowercase()} field '${field.name}' of ${owner.name}",
            )
        }
    }

    private fun checkMemberAccess(expr: MemberAccess): WolinType {
        val receiver = expr.receiver
        if (receiver is VarRef) {
            val symbol = lookup(receiver.name)
            if (symbol is Symbol.EnumSymbol) {
                val decl = symbol.decl
                if (decl in visitingEnums) {
                    if (decl !== currentResolvingEnum) {
                        throw SemaException("Circular constant dependency involving ${decl.name}", expr.receiver.let { decl.line })
                    }
                    val entry = decl.entries.firstOrNull { it.name == expr.name }
                        ?: throw SemaException("Unknown enum entry ${expr.name} in ${decl.name}")
                    val resolvedSet = resolvedEnumEntries[decl]
                    if (resolvedSet == null || entry !in resolvedSet) {
                        throw SemaException("Enum entry ${decl.name}.${expr.name} is not yet defined", entry.line)
                    }
                    expr.enumValue = entry.value
                    expr.type = decl.type.copy(enumName = decl.name)
                    return expr.type
                }
                ensureNamedEnumResolved(decl)
                val entry = decl.entries.firstOrNull { it.name == expr.name }
                    ?: throw SemaException("Unknown enum entry ${expr.name} in ${decl.name}")
                expr.enumValue = entry.value
                expr.type = decl.type.copy(enumName = decl.name)
                return expr.type
            }
        }
        val receiverType = checkExpr(expr.receiver, null, allowStruct = true)
        checkOwnReceiver(expr.receiver, receiverType)
        if (expr.name == "lo" || expr.name == "hi") {
            val partType = when (receiverType.kind) {
                TypeKind.UWORD, TypeKind.WORD -> Types.ubyte
                TypeKind.UDWORD, TypeKind.DWORD -> Types.uword
                else -> null
            }
            if (partType != null) {
                expr.type = partType
                return partType
            }
        }
        val owner = receiverStructDecl(receiverType)
            ?: throw SemaException("Cannot access member ${expr.name} of $receiverType")
        val field = owner.fields.firstOrNull { it.name == expr.name }
            ?: throw SemaException("Unknown field ${expr.name} in ${owner.name}")
        requireFieldVisible(field, owner)
        expr.owner = owner
        expr.type = field.type
        return expr.type
    }

    /**
     * An explicit conversion: the operand must be an integer or a float, the
     * result is the named target type. This is the only way a value changes
     * numeric type — there is no promotion anywhere else. Float-to-integer
     * truncates and saturates; integer-to-float rounds per IEEE-754.
     */
    private fun checkConvert(expr: Convert): WolinType {
        val valueType = checkExpr(expr.value, null)
        val numericSource = valueType.isInteger || valueType.kind == TypeKind.FLOAT
        val numericTarget = expr.to.isInteger || expr.to.kind == TypeKind.FLOAT
        if (!numericSource || !numericTarget) {
            throw SemaException("${expr.to} conversion requires an integer or float, not $valueType")
        }
        expr.type = expr.to
        return expr.type
    }

    // ---- type rules -------------------------------------------------------

    /**
     * Checks an explicit array count against the index type and the address
     * space. Domain-sized arrays keep their historical sizing (and are not
     * capped here); an explicit count is a promise the compiler can check.
     */
    private fun validateArrayType(type: WolinType, location: Location?, name: String, line: Int?) {
        if (type.kind != TypeKind.ARRAY || type.isSlice) return
        val element = type.elementType ?: throw SemaException("Array $name has no element type", line)
        // A domain-sized scalar array keeps its historical sizing. A struct
        // or trait array is checked even without an explicit count: its
        // elements are larger than one byte.
        if (type.count == null &&
            element.kind != TypeKind.STRUCT && element.kind != TypeKind.TRAIT &&
            element.kind != TypeKind.OWN && element.kind != TypeKind.RC
        ) return
        val indexType = type.indexType ?: Types.ubyte
        val length = arrayLength(type)
        if (length < 1) throw SemaException("Array length must be at least 1", line)
        val domain = arrayDomain(indexType)
        if (length > domain) {
            throw SemaException(
                "Array length $length exceeds the $indexType index range $domain",
                line,
            )
        }
        val bytes = length.toLong() * typeSize(element)
        if (bytes > 65536) {
            throw SemaException("Array $name does not fit in the 64 KiB address space", line)
        }
        if (location is FixedArray && location.address.toLong() + bytes > 65536) {
            throw SemaException("Array $name does not fit in the 64 KiB address space", line)
        }
    }

    /** The size in bytes of a storage type (a scalar or a struct). */
    private fun typeSize(type: WolinType): Int = when (type.kind) {
        TypeKind.STRUCT -> structDeclOf(type)?.size ?: 0
        TypeKind.TRAIT -> 4
        TypeKind.ARRAY -> arrayLength(type) * typeSize(type.elementType ?: Types.ubyte)
        else -> sizeOf(type)
    }

    /** The index type's domain: 256 for `ubyte`/`byte`, 65536 for `uword`/`word`. */
    private fun arrayDomain(indexType: WolinType): Int =
        if (indexType.kind == TypeKind.UWORD || indexType.kind == TypeKind.WORD) 65536 else 256

    /**
     * The type of an integer literal: the expected type when the context
     * supplies one, the smallest type that holds the value otherwise.
     *
     * [allowWidth] admits the value as a bit pattern of the expected type's
     * width, so a signed `word` accepts `0xFF00` as a mask.
     */
    private fun literalType(
        value: Long,
        expected: WolinType?,
        allowWidth: Boolean = false,
    ): WolinType {
        if (expected != null && (expected.isInteger || expected.kind == TypeKind.FLOAT)) {
            val fitsExpected = if (allowWidth) fitsWidth(value, expected) else fits(value, expected)
            if (expected.isInteger && !fitsExpected) {
                throw SemaException("Value out of range")
            }
            return expected
        }
        return smallestType(value)
    }

    /** Types an [IntLit] against its operand; [allowWidth] is for bit masks. */
    private fun checkContextualIntLiteral(
        expr: IntLit,
        expected: WolinType,
        allowWidth: Boolean,
    ): WolinType = literalType(expr.value, expected, allowWidth).also { expr.type = it }

    /**
     * Whether [value] fits into the *width* of [type]. A bit mask is a bit
     * pattern, so `0xFF` fits an `ubyte` even though it does not fit a
     * `byte`.
     */
    private fun fitsWidth(value: Long, type: WolinType): Boolean = when (type.kind) {
        TypeKind.UBYTE -> value in 0..255
        TypeKind.BYTE -> value in -128..255
        TypeKind.UWORD -> value in 0..65535
        TypeKind.WORD -> value in -32768..65535
        TypeKind.UDWORD -> value in 0L..4294967295L
        TypeKind.DWORD -> value in -2147483648L..4294967295L
        else -> false
    }

    /**
     * The literal value of a bit mask, or null when the mask is not a literal.
     *
     * A negated literal is a `UnaryOp`, not an `IntLit`, so the width check
     * has to see through the negation. The value to check is the literal's own
     * value, not its negation: `-1` is the bit pattern `0xFF`, whose magnitude
     * `1` fits an `ubyte`.
     */
    private fun maskLiteral(value: Expr): Long? = when (value) {
        is IntLit -> value.value
        is UnaryOp -> if (value.op == "-") (value.operand as? IntLit)?.value else null
        else -> null
    }

    /**
     * Rejects a shift count that is a compile-time constant outside
     * `0 until width`. The count has the value's type, so the width is the
     * value's width. A count that is not a constant is masked at runtime.
     */
    private fun checkShiftCount(count: Expr, type: WolinType) {
        val value = shiftCountValue(count) ?: return
        val width = bitWidth(type)
        if (value < 0) throw SemaException("Shift count $value is negative")
        if (value >= width) throw SemaException("Shift count $value is not less than the width $width")
    }

    private fun bitWidth(type: WolinType): Int = when (type.kind) {
        TypeKind.UBYTE, TypeKind.BYTE -> 8
        TypeKind.UWORD, TypeKind.WORD -> 16
        TypeKind.UDWORD, TypeKind.DWORD -> 32
        else -> 8
    }

    /**
     * The signed value of a constant shift count, or null when it is not a
     * compile-time constant. A sign prefix is read as `-`/`+` applies, so
     * `b shl -1` is the count -1; a `const` is read from its declared value.
     */
    private fun shiftCountValue(count: Expr): Long? = when (count) {
        is IntLit -> count.value
        is UnaryOp -> when (count.op) {
            "-" -> (count.operand as? IntLit)?.let { -it.value }
            "+" -> (count.operand as? IntLit)?.value
            else -> null
        }
        is VarRef -> {
            val const = (lookup(count.name) as? Symbol.DataSymbol)?.constValue
            (const as? ConstValue.IntValue)?.spelling?.toLongOrNull()
        }
        else -> null
    }

    private fun requireBool(type: WolinType, what: String) {
        if (type.kind != TypeKind.BOOL) {
            throw SemaException("$what requires a bool condition, not $type")
        }
    }

    private fun requireNumeric(type: WolinType, op: String) {
        if (!type.isInteger && type.kind != TypeKind.FLOAT) {
            throw SemaException("Operator $op is not defined for $type")
        }
    }

    private fun functionTypeOf(decl: FunDecl): WolinType = WolinType(
        TypeKind.FUNCTION,
        params = decl.params.map { it.type },
        retType = decl.retType ?: Types.unit
    )
}
