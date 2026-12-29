package pl.qus.wolin.sema

import org.antlr.v4.runtime.tree.TerminalNode
import pl.qus.wolin.ast.*
import pl.qus.wolin.parser.KotlinParser
import java.nio.file.Files
import java.nio.file.Path

/** A declaration's type together with the location it is pinned to, if any. */
private data class TypeInfo(val type: WolinType, val location: Location?, val isView: Boolean = false)

/**
 * The Kotlin grammar puts jumps and loops in expression position. The builder
 * converts them back into statements and hands them to the caller through this
 * signal.
 */
private class StmtSignal(val stmt: Stmt) : RuntimeException(null, null, false, false)

/**
 * Walks a parse tree into the typed AST of `Ast.kt`.
 *
 * Every type slot is left unset — the [TypeChecker] fills them in.
 */
class AstBuilder(private val baseDir: Path? = null) {
    /** Collects the `return@<address>` sites of the function being built. */
    private var returnAtSink: MutableList<ReturnAt>? = null
    /** Active generic type parameter names in the function declaration being built. */
    private val activeTypeParams = mutableSetOf<String>()

    fun build(file: KotlinParser.KotlinFileContext): Ast.Program {
        val imports = mutableListOf<ImportDecl>()
        val globals = mutableListOf<GlobalDecl>()
        val functions = mutableListOf<FunDecl>()
        val structs = mutableListOf<StructDecl>()
        val enums = mutableListOf<EnumDecl>()
        val traits = mutableListOf<TraitDecl>()
        val impls = mutableListOf<ImplDecl>()

        file.preamble()?.importList()?.importHeader()?.forEach { header ->
            imports += ImportDecl(importPath(header), header.importAlias()?.simpleIdentifier()?.text)
        }

        file.topLevelObject().forEach { top ->
            top.propertyDeclaration()?.let { globals += buildGlobal(it); return@forEach }
            top.functionDeclaration()?.let { functions += buildFunction(it); return@forEach }
            top.structDeclaration()?.let { structs += buildStruct(it); return@forEach }
            top.enumDeclaration()?.let { declaration ->
                val built = buildEnum(declaration)
                if (built.name == null) {
                    val enumDecl = EnumDecl(null, built.entries, built.line, built.type, built.visibility)
                    globals += built.entries.map { entry ->
                        GlobalDecl(
                            name = entry.name,
                            type = built.type,
                            init = entry.init,
                            location = null,
                            isVal = true,
                            declaredType = built.type,
                            line = entry.line,
                            enumDecl = enumDecl,
                            enumEntry = entry,
                            visibility = built.visibility,
                        )
                    }
                } else {
                    enums += EnumDecl(built.name, built.entries, built.line, built.type, built.visibility)
                }
                return@forEach
            }
            top.traitDeclaration()?.let { traits += buildTrait(it); return@forEach }
            top.implDeclaration()?.let { impls += buildImpl(it); return@forEach }
            top.classDeclaration()?.let {
                unsupported("class ${it.simpleIdentifier()?.text ?: ""}")
            }
            top.objectDeclaration()?.let { unsupported("object declaration") }
            top.typeAlias()?.let { unsupported("type alias") }
            unsupported("declaration")
        }

        return Program(
            globals = globals,
            functions = functions,
            structs = structs,
            enums = enums,
            traits = traits,
            impls = impls,
            imports = imports,
        )
    }

    // ---- declarations -----------------------------------------------------

    private data class PropertyModifiers(
        val isConst: Boolean = false,
        val isVolatile: Boolean = false,
        val align: Int? = null,
        val section: String? = null,
        val isZeroPage: Boolean = false,
        val offset: Int? = null,
        val visibility: Visibility = Visibility.PUBLIC,
    ) {
        val hasPlacement: Boolean get() = align != null || section != null || isZeroPage
    }

    private fun resolveDeclaredTypeForInit(
        declaredType: WolinType?,
        init: Expr?,
        line: Int,
    ): WolinType? {
        if (init !is ArrayLiteral || !init.isIncbin) return declaredType
        if (declaredType == null) return init.type
        if (declaredType.kind != TypeKind.ARRAY) {
            throw SemaException("incbin can only initialise an array declaration, got $declaredType", line)
        }
        if (declaredType.elementType != Types.ubyte) {
            throw SemaException("incbin requires a ubyte array element type, got ${declaredType.elementType}", line)
        }
        return if (declaredType.isSlice) init.type else declaredType
    }

    private fun buildGlobal(
        ctx: KotlinParser.PropertyDeclarationContext,
        allowOffset: Boolean = false,
    ): GlobalDecl {
        val decl = ctx.variableDeclaration() ?: unsupported("multiple variable declaration")
        val info = decl.type()?.let { buildType(it) }
        if (info?.isView == true) {
            throw SemaException("Borrowed view type T^ is only allowed as a lambda parameter type", ctx.start.line)
        }
        val init = ctx.expression()?.let { buildExpression(it) }
        checkAccessors(ctx)
        val mods = checkPropertyModifiers(ctx)
        if (!allowOffset && mods.offset != null) {
            throw SemaException("@offset can only be used on struct fields", ctx.start.line)
        }
        val isVal = ctx.VAL() != null
        if (mods.isVolatile && isVal) {
            throw SemaException("A volatile declaration must be a var", ctx.start.line)
        }
        val declaredType = resolveDeclaredTypeForInit(info?.type, init, ctx.start.line)
        if (info?.location != null && mods.hasPlacement) {
            throw SemaException(
                "Placement annotations (@align, @section, @zeropage) cannot be combined with a fixed-address location",
                ctx.start.line,
            )
        }
        if (mods.isConst && declaredType?.kind != TypeKind.ARRAY && mods.hasPlacement) {
            throw SemaException(
                "Placement annotations cannot be applied to a scalar const declaration",
                ctx.start.line,
            )
        }
        val global = GlobalDecl(
            name = decl.simpleIdentifier().text,
            type = declaredType ?: Types.unit,
            init = init,
            location = info?.location,
            isVal = isVal,
            declaredType = declaredType,
            line = ctx.start.line,
            isConst = mods.isConst,
            isVolatile = mods.isVolatile,
            align = mods.align,
            section = mods.section,
            isZeroPage = mods.isZeroPage,
            offset = mods.offset,
            visibility = mods.visibility,
        )
        if (mods.isConst) checkConstDeclaration(global, ctx.start.line)
        return global
    }

    private fun buildStruct(ctx: KotlinParser.StructDeclarationContext): StructDecl {
        var isVolatile = false
        var isValue = false
        var visibility = Visibility.PUBLIC
        var seenVisibility: Visibility? = null
        ctx.modifierList()?.let { mods ->
            if (mods.annotations().isNotEmpty()) unsupported("struct annotation")
            for (modifier in mods.modifier()) {
                if (modifier.visibilityModifier() != null) {
                    visibility = visibilityOf(modifier, ctx.start.line, seenVisibility)
                    seenVisibility = visibility
                } else if (modifier.propertyModifier()?.VOLATILE() != null) {
                    isVolatile = true
                } else if (modifier.classModifier()?.VALUE() != null) {
                    isValue = true
                } else {
                    val kw = modifier.children?.firstOrNull()?.text ?: "struct modifier"
                    unsupported("struct modifier '$kw'")
                }
            }
        }
        val members = mutableListOf<StructMember>()
        for (member in ctx.structBody().structMember()) {
            member.propertyDeclaration()?.let { prop ->
                val field = buildGlobal(prop, allowOffset = true)
                if (field.align != null || field.section != null || field.isZeroPage) {
                    throw SemaException(
                        "Placement annotations (@align, @section, @zeropage) cannot be used on struct fields",
                        field.line,
                    )
                }
                if (field.isConst) {
                    throw SemaException("Struct field ${field.name} cannot be const", field.line)
                }
                members += Ast.StructMember.Field(field)
                continue
            }
            val padCtx = member.structPad() ?: continue
            val padName = padCtx.Identifier().text
            val padLine = padCtx.start.line
            if (padName != "pad") {
                unsupported("struct member '$padName'")
            }
            val args = padCtx.valueArguments().valueArgument()
            if (args.size != 1) {
                throw SemaException("pad requires 1 positive integer byte count in 1..65535", padLine)
            }
            val bytes = (buildExpression(args[0].expression()) as? IntLit)?.value
                ?: throw SemaException("pad requires 1 positive integer byte count in 1..65535", padLine)
            if (bytes !in 1..65535) {
                throw SemaException("pad requires 1 positive integer byte count in 1..65535", padLine)
            }
            members += Ast.StructMember.Pad(bytes.toInt(), padLine)
        }
        return StructDecl(
            name = ctx.simpleIdentifier().text,
            fields = members.filterIsInstance<Ast.StructMember.Field>().map { it.decl },
            isVolatile = isVolatile,
            isValue = isValue,
            members = members,
            visibility = visibility,
        )
    }

    private data class BuiltEnum(
        val name: String?,
        val entries: List<EnumEntry>,
        val line: Int,
        val type: WolinType,
        val visibility: Visibility,
    )

    /**
     * Parses the entries and optional underlying integer type of a simple enum.
     * Entry initialiser expressions and autonumbering are evaluated by [TypeChecker].
     */
    private fun buildEnum(ctx: KotlinParser.EnumDeclarationContext): BuiltEnum {
        var visibility = Visibility.PUBLIC
        var seenVisibility: Visibility? = null
        ctx.modifierList()?.let { mods ->
            if (mods.annotations().isNotEmpty()) unsupported("enum annotation")
            for (modifier in mods.modifier()) {
                if (modifier.visibilityModifier() != null) {
                    visibility = visibilityOf(modifier, ctx.start.line, seenVisibility)
                    seenVisibility = visibility
                } else {
                    val kw = modifier.children?.firstOrNull()?.text ?: "enum modifier"
                    unsupported("enum modifier '$kw'")
                }
            }
        }
        val type = ctx.type()?.let { typeCtx ->
            val info = buildType(typeCtx)
            if (info.location != null) {
                throw SemaException("An enum cannot have a fixed address", ctx.start.line)
            }
            if (!info.type.isInteger || info.type.nullable) {
                throw SemaException("Enum underlying type must be an integer type, not ${info.type}", ctx.start.line)
            }
            info.type
        } ?: Types.ubyte
        val entries = mutableListOf<EnumEntry>()
        val seen = mutableSetOf<String>()
        for (entry in ctx.enumValueBody().enumValueEntry()) {
            val name = entry.simpleIdentifier().text
            if (!seen.add(name)) throw SemaException("Duplicate enum entry $name", entry.start.line)
            val init = entry.expression()?.let { buildExpression(it) }
            entries += EnumEntry(name, value = 0L, line = entry.start.line, init = init)
        }
        return BuiltEnum(ctx.simpleIdentifier()?.text, entries, ctx.start.line, type, visibility)
    }

    private fun buildTrait(ctx: KotlinParser.TraitDeclarationContext): TraitDecl {
        var visibility = Visibility.PUBLIC
        var seenVisibility: Visibility? = null
        ctx.modifierList()?.let { mods ->
            if (mods.annotations().isNotEmpty()) unsupported("trait annotation")
            for (modifier in mods.modifier()) {
                if (modifier.visibilityModifier() != null) {
                    visibility = visibilityOf(modifier, ctx.start.line, seenVisibility)
                    seenVisibility = visibility
                } else {
                    val kw = modifier.children?.firstOrNull()?.text ?: "trait modifier"
                    unsupported("trait modifier '$kw'")
                }
            }
        }
        val names = ctx.simpleIdentifier()
        val name = names[0].text
        val superTraits = names.drop(1).map { it.text }
        val funcs = ctx.traitBody()?.functionDeclaration().orEmpty()
        return TraitDecl(
            name = name,
            methods = funcs.map { function ->
                buildFunction(
                    function, allowNonPublicVisibility = false, allowExtension = false, allowOverlay = false,
                ).copy(
                    isAbstract = function.functionBody() == null,
                    traitName = name,
                )
            },
            superTraits = superTraits,
            line = ctx.start.line,
            visibility = visibility,
        )
    }

    private fun buildImpl(ctx: KotlinParser.ImplDeclarationContext): ImplDecl {
        val names = ctx.simpleIdentifier()
        val funcs = ctx.implBody()?.functionDeclaration().orEmpty()
        return ImplDecl(
            structName = names[0].text,
            traitNames = names.drop(1).map { it.text },
            methods = funcs.map { function ->
                buildFunction(function, allowExtension = false, allowOverlay = false).copy(
                    isAbstract = function.functionBody() == null,
                )
            },
            line = ctx.start.line,
        )
    }

    private fun buildLocal(ctx: KotlinParser.PropertyDeclarationContext): Stmt {
        val multi = ctx.multiVariableDeclaration()
        if (multi != null) {
            val mods = checkPropertyModifiers(ctx, allowVisibility = false)
            if (mods.isConst || mods.isVolatile || mods.hasPlacement || mods.offset != null) {
                throw SemaException("Destructuring declarations cannot use modifiers or placement annotations", ctx.start.line)
            }
            checkAccessors(ctx)
            val init = ctx.expression()?.let { buildExpression(it) }
                ?: throw SemaException("Destructuring declaration requires an initializer", ctx.start.line)
            val decls = multi.variableDeclaration()
            if (decls.size < 2 || decls.size > 4) {
                throw SemaException("Destructuring declaration must bind 2 to 4 names", ctx.start.line)
            }
            val names = decls.map { it.simpleIdentifier().text }
            if (names.toSet().size != names.size) {
                throw SemaException("Duplicate name in destructuring declaration", ctx.start.line)
            }
            val types = decls.map { d ->
                d.type()?.let { t ->
                    val info = buildType(t)
                    if (info.location != null) {
                        throw SemaException("Destructured names cannot have fixed addresses", ctx.start.line)
                    }
                    info.type
                }
            }
            return DestructuringDecl(names, types, init, ctx.VAL() != null, ctx.start.line)
        }
        val decl = ctx.variableDeclaration() ?: unsupported("multiple variable declaration")
        val info = decl.type()?.let { buildType(it) }
        if (info?.isView == true) {
            throw SemaException("Borrowed view type T^ is only allowed as a lambda parameter type", ctx.start.line)
        }
        val init = ctx.expression()?.let { buildExpression(it) }
        checkAccessors(ctx)
        val mods = checkPropertyModifiers(ctx, allowVisibility = false)
        if (mods.offset != null) {
            throw SemaException("@offset can only be used on struct fields", ctx.start.line)
        }
        if (mods.hasPlacement) {
            throw SemaException(
                "Placement annotations (@align, @section, @zeropage) apply only to file-scope variables",
                ctx.start.line,
            )
        }
        val isVal = ctx.VAL() != null
        if (mods.isVolatile && isVal) {
            throw SemaException("A volatile declaration must be a var", ctx.start.line)
        }
        val declaredType = resolveDeclaredTypeForInit(info?.type, init, ctx.start.line)
        val local = LocalDecl(
            name = decl.simpleIdentifier().text,
            type = declaredType ?: Types.unit,
            init = init,
            isVal = isVal,
            location = info?.location,
            declaredType = declaredType,
            line = ctx.start.line,
            isConst = mods.isConst,
            isVolatile = mods.isVolatile,
        )
        if (mods.isConst) checkConstDeclaration(local, ctx.start.line)
        return local
    }

    private fun buildFunction(
        ctx: KotlinParser.FunctionDeclarationContext,
        allowNonPublicVisibility: Boolean = true,
        allowExtension: Boolean = true,
        allowOverlay: Boolean = true,
    ): FunDecl {
        if (ctx.DOT() != null && !allowExtension) {
            throw SemaException("Extension functions are only allowed at file scope", ctx.start.line)
        }
        val name = ctx.identifier()?.let { qualifiedName(it) } ?: unsupported("anonymous function")
        val modifiers = ctx.modifierList()?.modifier().orEmpty()
        var fnSection: String? = null
        var fnOverlay: Int? = null
        var fnNoUnroll = false
        for (annGroup in ctx.modifierList()?.annotations().orEmpty()) {
            val ann = annGroup.annotation() ?: unsupported("annotation")
            val labelRef = ann.LabelReference() ?: unsupported("annotation")
            val annName = labelRef.text.removePrefix("@")
            val valueArgs = ann.valueArguments()?.valueArgument().orEmpty()
            val annLine = ann.start.line
            when (annName) {
                "section" -> {
                    if (ann.typeArguments() != null || valueArgs.size != 1) {
                        throw SemaException("@section requires 1 ASCII string literal argument", annLine)
                    }
                    val sec = unwrapStringLiteral(valueArgs[0].expression())?.let(::rawAsciiString)
                        ?: throw SemaException("@section requires a constant ASCII string literal", annLine)
                    if (sec.isEmpty()) {
                        throw SemaException("@section name cannot be empty", annLine)
                    }
                    fnSection = sec
                }
                "overlay" -> {
                    if (ann.typeArguments() != null || valueArgs.size != 1) {
                        throw SemaException("@overlay requires 1 integer argument in 0..7", annLine)
                    }
                    val value = (buildExpression(valueArgs[0].expression()) as? IntLit)?.value
                        ?: throw SemaException("@overlay requires 1 integer argument in 0..7", annLine)
                    if (value !in 0L..7L) {
                        throw SemaException("@overlay id must be in 0..7", annLine)
                    }
                    val sec = ".ovl$value"
                    if (fnSection != null && fnSection != sec) {
                        throw SemaException("@overlay($value) conflicts with @section(\"$fnSection\")", annLine)
                    }
                    fnSection = sec
                    fnOverlay = value.toInt()
                }
                "noUnroll" -> {
                    if (ann.typeArguments() != null || valueArgs.isNotEmpty()) {
                        throw SemaException("@noUnroll takes no arguments", annLine)
                    }
                    fnNoUnroll = true
                }
                else -> unsupported("annotation '@$annName' on function")
            }
        }
        if (fnOverlay != null && fnSection != ".ovl$fnOverlay") {
            throw SemaException("@overlay($fnOverlay) conflicts with @section(\"$fnSection\")", ctx.start.line)
        }
        val derivedOverlay = fnOverlay ?: fnSection?.let(::overlayIdForSection)
        var visibility = Visibility.PUBLIC
        var seenVisibility: Visibility? = null
        for (m in modifiers) {
            if (m.visibilityModifier() != null) {
                val parsed = visibilityOf(m, ctx.start.line, seenVisibility)
                seenVisibility = parsed
                if (!allowNonPublicVisibility && parsed != Visibility.PUBLIC) {
                    throw SemaException("Trait methods are always public", ctx.start.line)
                }
                visibility = parsed
                continue
            }
            val fm = m.functionModifier()
            val pm = m.parameterModifier()
            val allowed = (fm != null && (fm.INTERRUPT() != null || fm.NAKED() != null || fm.EXTERNAL() != null || fm.INLINE() != null)) ||
                (pm != null && pm.NOINLINE() != null)
            if (!allowed) {
                val kw = m.children?.firstOrNull()?.text ?: "function modifier"
                unsupported("function modifier '$kw'")
            }
        }
        val isInterrupt = modifiers.any { it.functionModifier()?.INTERRUPT() != null }
        val isNaked = modifiers.any { it.functionModifier()?.NAKED() != null }
        val isExternal = modifiers.any { it.functionModifier()?.EXTERNAL() != null }
        val isInline = modifiers.any { it.functionModifier()?.INLINE() != null }
        val isNoinline = modifiers.any { it.parameterModifier()?.NOINLINE() != null }
        val fixedAddress = ctx.locationReference()?.let { locationAddress(it) }
        val typeParams = mutableListOf<String>()
        val typeBounds = LinkedHashMap<String, WolinType>()
        ctx.typeParameters()?.typeParameter()?.forEach { tp ->
            if (tp.modifierList() != null) {
                throw SemaException("Type parameter modifiers are not supported", tp.start.line)
            }
            val tpName = tp.simpleIdentifier().text
            tp.type()?.let { typeBounds[tpName] = buildType(it).type }
            if (tpName in typeParams) {
                throw SemaException("Duplicate type parameter $tpName", tp.start.line)
            }
            typeParams += tpName
        }
        val prevTypeParams = activeTypeParams.toSet()
        activeTypeParams.addAll(typeParams)
        return try {
            val receiverInfo = ctx.DOT()?.let { dot ->
                ctx.type().firstOrNull { it.stop.tokenIndex < dot.symbol.tokenIndex }
            }?.let { buildType(it) }
            if (receiverInfo != null) {
                if (receiverInfo.isView) {
                    throw SemaException("Extension receiver cannot be a borrowed view type T^", ctx.start.line)
                }
                if (receiverInfo.location != null) {
                    throw SemaException("Extension receiver cannot have a fixed address", ctx.start.line)
                }
                if (derivedOverlay != null) {
                    throw SemaException("Overlay functions are only supported as free functions: $name", ctx.start.line)
                }
                if (isInterrupt || isNaked || isExternal || fixedAddress != null) {
                    throw SemaException(
                        "Extension functions cannot be external, interrupt, naked, or fixed-address: $name",
                        ctx.start.line,
                    )
                }
            }
            if (derivedOverlay != null) {
                if (!allowOverlay) {
                    throw SemaException("Overlay functions are only supported as free functions: $name", ctx.start.line)
                }
                if (isInline || isExternal || fixedAddress != null || isInterrupt || isNaked) {
                    throw SemaException(
                        "Overlay functions cannot be inline, external, fixed-address, interrupt, or naked: $name",
                        ctx.start.line,
                    )
                }
            }
            val params = ctx.functionValueParameters()?.functionValueParameter().orEmpty().map { buildParam(it) }
            val retInfo = ctx.type().lastOrNull { type ->
                val colon = ctx.COLON() ?: return@lastOrNull false
                type.start.tokenIndex > colon.symbol.tokenIndex
            }?.let { buildType(it) }
            if (retInfo?.isView == true) {
                throw SemaException("Borrowed view type T^ cannot be a return type", ctx.start.line)
            }
            val retType = retInfo?.type

            val returnAt = mutableListOf<ReturnAt>()
            val previousSink = returnAtSink
            returnAtSink = returnAt
            val body = try {
                buildFunctionBody(ctx.functionBody())
            } finally {
                returnAtSink = previousSink
            }

            if (isExternal && ctx.functionBody() != null) {
                throw SemaException(
                    "An external function has no body: ${name}",
                    ctx.start.line,
                )
            }
            if (fnSection != null && (isInline || isExternal || fixedAddress != null)) {
                throw SemaException(
                    "@section cannot be combined with inline, external, or fixed-address functions: $name",
                    ctx.start.line,
                )
            }

            FunDecl(
                name, params, retType, body, isInterrupt, fixedAddress, returnAt,
                retLocation = retInfo?.location,
                isExternal = isExternal,
                isInline = isInline,
                isNoinline = isNoinline,
                isNaked = isNaked,
                typeParams = typeParams,
                typeBounds = typeBounds,
                visibility = visibility,
                receiverType = receiverInfo?.type,
                section = fnSection,
                noUnroll = fnNoUnroll,
            ).apply {
                overlayId = derivedOverlay
            }
        } finally {
            activeTypeParams.clear()
            activeTypeParams.addAll(prevTypeParams)
        }
    }

    private fun overlayIdForSection(section: String): Int? {
        val match = Regex("""^\.ovl([0-7])$""").matchEntire(section) ?: return null
        return match.groupValues[1].toInt()
    }

    private fun buildParam(ctx: KotlinParser.FunctionValueParameterContext): Param {
        val param = ctx.parameter() ?: unsupported("parameter")
        var isOut = false
        var isVolatile = false
        ctx.modifierList()?.let { mods ->
            if (mods.annotations().isNotEmpty()) unsupported("parameter annotation")
            for (modifier in mods.modifier()) {
                if (modifier.visibilityModifier() != null) {
                    throw SemaException(
                        "Visibility is only allowed on file-scope declarations and struct members, not parameters",
                        modifier.start.line,
                    )
                }
                when {
                    modifier.varianceAnnotation()?.OUT() != null -> isOut = true
                    modifier.propertyModifier()?.VOLATILE() != null -> isVolatile = true
                    else -> unsupported("parameter modifier ${modifier.text.trim()}")
                }
            }
        }
        val isVar = ctx.VAR() != null
        val isVal = ctx.VAL() != null
        if (isOut && (isVar || isVal)) {
            throw SemaException(
                "Parameter ${param.simpleIdentifier().text} cannot combine out with var/val",
                ctx.start.line,
            )
        }
        val info = buildType(param.type())
        if (info.isView && isOut) {
            throw SemaException(
                "Parameter ${param.simpleIdentifier().text} cannot combine out with a borrowed view",
                ctx.start.line,
            )
        }
        val defaultExpr = ctx.expression()?.let { buildExpression(it) }
        return Param(
            param.simpleIdentifier().text,
            info.type,
            info.location,
            isOut = isOut,
            isVar = isVar,
            isView = info.isView,
            isVolatile = isVolatile,
            defaultValue = defaultExpr,
        )
    }

    private fun buildFunctionBody(ctx: KotlinParser.FunctionBodyContext?): List<Stmt> {
        if (ctx == null) return emptyList()
        ctx.block()?.let { return buildStatements(it.statements()) }
        ctx.expression()?.let { return listOf(ReturnStmt(buildExpression(it))) }
        return emptyList()
    }

    private fun checkAccessors(ctx: KotlinParser.PropertyDeclarationContext) {
        if (ctx.getter() != null || ctx.setter() != null) unsupported("property accessor")
        if (ctx.BY() != null) unsupported("delegated property")
    }

    /**
     * The property's modifier list: `const` and `volatile` are supported,
     * everything else is rejected by name.
     *
     * A modifier that is parsed and ignored is a silent acceptance, so the
     * list is closed: only `const` and `volatile` have a meaning in this language.
     */
    private fun visibilityOf(
        modifier: KotlinParser.ModifierContext,
        line: Int,
        previous: Visibility? = null,
    ): Visibility {
        if (previous != null) {
            throw SemaException("Conflicting visibility modifiers", line)
        }
        val visibility = modifier.visibilityModifier()
            ?: throw SemaException("Unsupported construct: visibility modifier", line)
        return when {
            visibility.PUBLIC() != null -> Visibility.PUBLIC
            visibility.PRIVATE() != null -> Visibility.PRIVATE
            visibility.INTERNAL() != null -> Visibility.INTERNAL
            else -> throw SemaException(
                "Unsupported construct: visibility modifier '${modifier.text.trim()}'",
                line,
            )
        }
    }

    private fun checkPropertyModifiers(
        ctx: KotlinParser.PropertyDeclarationContext,
        allowVisibility: Boolean = true,
    ): PropertyModifiers {
        val modifiers = ctx.modifierList() ?: return PropertyModifiers()
        var align: Int? = null
        var section: String? = null
        var isZeroPage = false
        var offset: Int? = null
        var visibility = Visibility.PUBLIC
        var seenVisibility: Visibility? = null
        for (annGroup in modifiers.annotations()) {
            val ann = annGroup.annotation() ?: unsupported("annotation")
            val labelRef = ann.LabelReference() ?: unsupported("annotation")
            val name = labelRef.text.removePrefix("@")
            val valueArgs = ann.valueArguments()?.valueArgument().orEmpty()
            val line = ann.start.line
            when (name) {
                "align" -> {
                    if (ann.typeArguments() != null || valueArgs.size != 1) {
                        throw SemaException("@align requires 1 positive power-of-two integer argument", line)
                    }
                    val alignVal = (buildExpression(valueArgs[0].expression()) as? IntLit)?.value
                        ?: throw SemaException("@align requires a positive power-of-two integer argument", line)
                    if (alignVal !in 1..65536 || (alignVal and (alignVal - 1)) != 0L) {
                        throw SemaException("@align argument must be a positive power of two, got $alignVal", line)
                    }
                    align = alignVal.toInt()
                }
                "section" -> {
                    if (ann.typeArguments() != null || valueArgs.size != 1) {
                        throw SemaException("@section requires 1 ASCII string literal argument", line)
                    }
                    val sec = unwrapStringLiteral(valueArgs[0].expression())?.let(::rawAsciiString)
                        ?: throw SemaException("@section requires a constant ASCII string literal", line)
                    if (sec.isEmpty()) {
                        throw SemaException("@section name cannot be empty", line)
                    }
                    section = sec
                }
                "zeropage" -> {
                    if (ann.typeArguments() != null || valueArgs.isNotEmpty()) {
                        throw SemaException("@zeropage takes no arguments", line)
                    }
                    isZeroPage = true
                }
                "offset" -> {
                    if (ann.typeArguments() != null || valueArgs.size != 1) {
                        throw SemaException("@offset requires 1 integer argument in 0..65535", line)
                    }
                    val offsetVal = (buildExpression(valueArgs[0].expression()) as? IntLit)?.value
                        ?: throw SemaException("@offset requires 1 integer argument in 0..65535", line)
                    if (offsetVal !in 0..65535) {
                        throw SemaException("@offset requires 1 integer argument in 0..65535, got $offsetVal", line)
                    }
                    offset = offsetVal.toInt()
                }
                else -> unsupported("annotation")
            }
        }
        if (isZeroPage && section != null) {
            throw SemaException("Cannot combine @zeropage with @section", ctx.start.line)
        }
        var isConst = false
        var isVolatile = false
        for (modifier in modifiers.modifier()) {
            if (modifier.visibilityModifier() != null) {
                val parsed = visibilityOf(modifier, ctx.start.line, seenVisibility)
                seenVisibility = parsed
                if (!allowVisibility) {
                    throw SemaException(
                        "Visibility is only allowed on file-scope declarations and struct members",
                        ctx.start.line,
                    )
                }
                visibility = parsed
                continue
            }
            val property = modifier.propertyModifier()
            if (property != null) {
                if (property.CONST() != null) {
                    isConst = true
                    continue
                }
                if (property.VOLATILE() != null) {
                    isVolatile = true
                    continue
                }
            }
            val kw = modifier.children?.firstOrNull()?.text ?: "property modifier"
            unsupported("property modifier '$kw'")
        }
        if (isConst && isVolatile) {
            throw SemaException("A declaration cannot be both const and volatile", ctx.start.line)
        }
        return PropertyModifiers(
            isConst = isConst,
            isVolatile = isVolatile,
            align = align,
            section = section,
            isZeroPage = isZeroPage,
            offset = offset,
            visibility = visibility,
        )
    }

    /**
     * Checks syntactic invariants of a file-scope `const` declaration; expression
     * typing and constant folding happen in [TypeChecker].
     */
    private fun checkConstDeclaration(global: GlobalDecl, line: Int?) {
        if (!global.isVal) throw SemaException("A const declaration must be a val", line)
        if (global.location != null) {
            throw SemaException("A const declaration cannot have a fixed address", line)
        }
        if (global.declaredType?.kind == TypeKind.ARRAY && global.init == null) {
            throw SemaException("A const array must have an initialiser", line)
        }
    }

    /** Checks syntactic invariants of a local `const` declaration. */
    private fun checkConstDeclaration(local: LocalDecl, line: Int?) {
        if (!local.isVal) throw SemaException("A const declaration must be a val", line)
        if (local.location != null) {
            throw SemaException("A const declaration cannot have a fixed address", line)
        }
        if (local.declaredType?.kind == TypeKind.ARRAY) {
            throw SemaException("A const declaration must have a scalar type", line)
        }
    }

    // ---- statements -------------------------------------------------------

    private fun buildStatements(ctx: KotlinParser.StatementsContext?): List<Stmt> {
        if (ctx == null) return emptyList()
        return ctx.statement().flatMap { buildStatementList(it) }
    }

    /**
     * A statement may split into two: `name@ expr` in statement position is a
     * label statement followed by the expression statement. The only exception
     * is the maximal-munch `return@<address>` pair, which stays one tail-jump
     * statement.
     */
    private fun buildStatementList(ctx: KotlinParser.StatementContext): List<Stmt> {
        ctx.declaration()?.let { declaration ->
            declaration.propertyDeclaration()?.let { return listOf(buildLocal(it)) }
            declaration.functionDeclaration()?.let { unsupported("nested function") }
            declaration.classDeclaration()?.let { unsupported("class declaration") }
            declaration.typeAlias()?.let { unsupported("type alias") }
        }
        val blockLevel = ctx.blockLevelExpression()
        val label = ctx.labelDefinition()?.LabelDefinition()?.text
        if (label != null) {
            val expression = blockLevel?.expression()
            if (expression != null) {
                if (label == "return@") {
                    // The address form only when the operand is an integer
                    // literal; otherwise `return@` is the label named `return`.
                    val stmt = buildStatementExpr(expression, blockLevel.annotations().orEmpty())
                    val address = ((stmt as? ExprStmt)?.expr as? IntLit)?.value
                    if (address != null) {
                        returnAtSink?.add(ReturnAt(address.toInt()))
                        return listOf(ReturnAtStmt(ReturnAtAddress(address.toInt())))
                    }
                    return listOf(LabelStmt("return"), stmt)
                }
                return listOf(LabelStmt(label.removeSuffix("@")), buildStatementExpr(expression, blockLevel.annotations().orEmpty()))
            }
            return listOf(LabelStmt(label.removeSuffix("@")))
        }
        val expression = blockLevel?.expression() ?: unsupported("statement")
        return listOf(buildStatementExpr(expression, blockLevel.annotations().orEmpty()))
    }

    private fun buildStatementExpr(
        expression: KotlinParser.ExpressionContext,
        annotations: List<KotlinParser.AnnotationsContext> = emptyList(),
    ): Stmt {
        var noUnroll = false
        var noUnrollLine: Int? = null
        for (annGroup in annotations) {
            val ann = annGroup.annotation() ?: unsupported("annotation")
            val labelRef = ann.LabelReference() ?: unsupported("annotation")
            val annName = labelRef.text.removePrefix("@")
            val valueArgs = ann.valueArguments()?.valueArgument().orEmpty()
            val annLine = ann.start.line
            when (annName) {
                "noUnroll" -> {
                    if (ann.typeArguments() != null || valueArgs.isNotEmpty()) {
                        throw SemaException("@noUnroll takes no arguments", annLine)
                    }
                    noUnroll = true
                    noUnrollLine = annLine
                }
                else -> unsupported("annotation '@$annName' on statement")
            }
        }
        val stmt = bareWhen(expression)?.let { buildWhen(it) } ?: try {
            expressionToStatement(buildExpression(expression))
        } catch (signal: StmtSignal) {
            signal.stmt
        }
        if (!noUnroll) return stmt
        return when (stmt) {
            is WhileStmt -> stmt.copy(noUnroll = true)
            is ForStmt -> stmt.copy(noUnroll = true)
            else -> throw SemaException("@noUnroll on a statement only applies to while, do-while, or for loops", noUnrollLine)
        }
    }

    /** A bare `{ ... }` in statement position is a block, not a lambda. */
    private fun expressionToStatement(expr: Expr): Stmt = when (expr) {
        is IfExpr -> IfStmt(expr.cond, expr.then, expr.otherwise)
        is FunctionLit -> if (expr.params.isEmpty()) BlockStmt(expr.body) else ExprStmt(expr)
        is Call -> {
            val callee = expr.callee
            if (callee is VarRef && callee.name == "defer" && expr.args.size == 1 && expr.args[0] is FunctionLit) {
                DeferStmt((expr.args[0] as FunctionLit).body, expr.line)
            } else {
                ExprStmt(expr)
            }
        }
        else -> ExprStmt(expr)
    }

    /**
     * The body of an `if` or a loop. A block body stays a `BlockStmt`, so the
     * scope it introduces survives into the typed AST.
     *
     * A non-block body may be a jump — `if (c) return 5` — which the grammar
     * puts in expression position. The jump becomes the one statement of the
     * body, so the `if` around it is not lost.
     */
    private fun buildControlBody(ctx: KotlinParser.ControlStructureBodyContext?): List<Stmt> {
        if (ctx == null) return emptyList()
        ctx.block()?.let { return listOf(BlockStmt(buildStatements(it.statements()))) }
        ctx.expression()?.let { expression ->
            bareWhen(expression)?.let { return listOf(buildWhen(it)) }
            return try {
                listOf(expressionToStatement(buildExpression(expression)))
            } catch (signal: StmtSignal) {
                listOf(signal.stmt)
            }
        }
        return emptyList()
    }

    // ---- expressions ------------------------------------------------------

    private fun buildExpression(ctx: KotlinParser.ExpressionContext): Expr {
        val disjunctions = ctx.disjunction()
        if (ctx.assignmentOperator().isEmpty()) return buildDisjunction(disjunctions[0])

        var value = buildDisjunction(disjunctions[1])
        for (i in 2 until disjunctions.size) {
            value = Assign(buildDisjunction(disjunctions[i]), value, Types.unit, ctx.assignmentOperator()[i - 1].text)
        }
        return Assign(buildDisjunction(disjunctions[0]), value, Types.unit, ctx.assignmentOperator()[0].text)
    }

    private fun buildDisjunction(ctx: KotlinParser.DisjunctionContext): Expr =
        chain(ctx.conjunction(), ctx.DISJ().map { it.text }) { buildConjunction(it) }

    private fun buildConjunction(ctx: KotlinParser.ConjunctionContext): Expr =
        chain(ctx.equalityComparison(), ctx.CONJ().map { it.text }) { buildEquality(it) }

    private fun buildEquality(ctx: KotlinParser.EqualityComparisonContext): Expr =
        chain(ctx.comparison(), ctx.equalityOperation().map { it.text }) { buildComparison(it) }

    private fun buildComparison(ctx: KotlinParser.ComparisonContext): Expr {
        val operands = ctx.namedInfix()
        val operator = ctx.comparisonOperator()
        if (operator == null) return buildNamedInfix(operands[0])
        return BinaryOp(operator.text, buildNamedInfix(operands[0]), buildNamedInfix(operands[1]), Types.unit)
    }

    private fun buildNamedInfix(ctx: KotlinParser.NamedInfixContext): Expr {
        if (ctx.isOperator() != null) {
            if (ctx.inOperator().isNotEmpty()) unsupported("in check")
            val value = buildElvis(ctx.elvisExpression()[0])
            val target = buildType(ctx.type())
            val negated = ctx.isOperator().NOT_IS() != null
            return IsCheck(value, target.type, negated, Types.unit)
        }
        if (ctx.inOperator().isNotEmpty()) unsupported("in check")
        return buildElvis(ctx.elvisExpression()[0])
    }

    private fun buildElvis(ctx: KotlinParser.ElvisExpressionContext): Expr {
        if (ctx.ELVIS().isNotEmpty()) unsupported("elvis operator")
        return buildInfixCall(ctx.infixFunctionCall()[0])
    }

    private fun buildInfixCall(ctx: KotlinParser.InfixFunctionCallContext): Expr {
        val ops = ctx.simpleIdentifier().map { it.text }
        val other = ops.firstOrNull { it !in infixOperators }
        if (other != null) unsupported("infix function call '$other'")
        return if (ops.isEmpty()) {
            buildRange(ctx.rangeExpression()[0])
        } else {
            chain(ctx.rangeExpression(), ops) { buildRange(it) }
        }
    }

    private fun buildRange(ctx: KotlinParser.RangeExpressionContext): Expr {
        if (ctx.RANGE().isNotEmpty()) unsupported("range expression")
        return buildAdditive(ctx.additiveExpression()[0])
    }

    private fun buildAdditive(ctx: KotlinParser.AdditiveExpressionContext): Expr =
        chain(ctx.multiplicativeExpression(), ctx.additiveOperator().map { it.text }) { buildMultiplicative(it) }

    private fun buildMultiplicative(ctx: KotlinParser.MultiplicativeExpressionContext): Expr =
        chain(ctx.typeRHS(), ctx.multiplicativeOperation().map { it.text }) { buildTypeRhs(it) }

    private fun buildTypeRhs(ctx: KotlinParser.TypeRHSContext): Expr {
        var result = buildPrefix(ctx.prefixUnaryExpression())
        val operations = ctx.typeOperation()
        val types = ctx.type()
        for (i in operations.indices) {
            val op = operations[i]
            result = when {
                op.AS() != null -> AsCast(result, buildType(types[i]).type, Types.unit)
                op.AS_SAFE() != null -> throw SemaException("Safe cast 'as?' is not supported (use 'is' and 'as')")
                else -> unsupported("type operation")
            }
        }
        return result
    }

    private fun buildPrefix(ctx: KotlinParser.PrefixUnaryExpressionContext): Expr {
        var result = buildPostfix(ctx.postfixUnaryExpression())
        for (operation in ctx.prefixUnaryOperation().reversed()) {
            val label = operation.labelDefinition()?.text
            if (label != null) {
                if (label == "return@") {
                    val address = (result as? IntLit)?.value
                        ?: unsupported("return@<label>")
                    returnAtSink?.add(ReturnAt(address.toInt()))
                    throw StmtSignal(ReturnAtStmt(ReturnAtAddress(address.toInt())))
                }
                unsupported("label '$label'")
            }
            val op = when {
                operation.INCR() != null -> "++"
                operation.DECR() != null -> "--"
                operation.ADD() != null -> "+"
                operation.SUB() != null -> "-"
                operation.EXCL() != null -> "!"
                operation.TILDE() != null -> "~"
                else -> unsupported("prefix operator")
            }
            result = UnaryOp(op, result, Types.unit, prefix = true)
        }
        return result
    }

    private fun buildPostfix(ctx: KotlinParser.PostfixUnaryExpressionContext): Expr {
        if (ctx.callableReference() != null) unsupported("callable reference")
        return buildPostfixOps(buildAtomic(ctx.atomicExpression()), ctx.postfixUnaryOperation())
    }

    private fun buildPostfixOps(
        initial: Expr,
        operations: List<KotlinParser.PostfixUnaryOperationContext>,
    ): Expr {
        var result = initial
        for (operation in operations) {
            result = when {
                operation.INCR() != null -> UnaryOp("++", result, Types.unit)
                operation.DECR() != null -> UnaryOp("--", result, Types.unit)
                operation.EXCL().isNotEmpty() -> unsupported("not-null assertion")
                operation.callSuffix() != null -> buildCall(result, operation.callSuffix())
                operation.arrayAccess() != null -> buildArrayAccess(result, operation.arrayAccess())
                operation.memberAccessOperator() != null ->
                    buildConversion(result, operation)
                        ?: buildMemberAccess(result, operation)
                        ?: unsupported("member access")
                else -> unsupported("postfix operator")
            }
        }
        return result
    }

    /**
     * `b.toWord()` and friends: a dot call of one of the conversion names
     * with no arguments and no type arguments, possibly chained
     * (`b.toUbyte().toUword()`). Anything else — other names, arguments, type
     * arguments, a trailing lambda, a safe call (`?.`), a non-identifier
     * callee, any other postfix operation on the callee — is not a conversion
     * and returns null, so the caller rejects it as member access.
     */
    private fun buildConversion(value: Expr, operation: KotlinParser.PostfixUnaryOperationContext): Expr? {
        var current = value
        var op = operation
        while (true) {
            if (op.memberAccessOperator()?.text != ".") return null
            val inner = op.postfixUnaryExpression() ?: return null
            val name = inner.atomicExpression().simpleIdentifier()?.text ?: return null
            val ops = inner.postfixUnaryOperation()
            val call = ops.firstOrNull()?.callSuffix() ?: return null
            if (call.typeArguments() != null) return null
            if (call.valueArguments()?.valueArgument().orEmpty().isNotEmpty()) return null
            if (call.annotatedLambda().isNotEmpty()) return null
            current = when (name) {
                "toByte" -> Convert(current, Types.byte, Types.unit)
                "toUbyte" -> Convert(current, Types.ubyte, Types.unit)
                "toWord" -> Convert(current, Types.word, Types.unit)
                "toUword" -> Convert(current, Types.uword, Types.unit)
                "toDword" -> Convert(current, Types.dword, Types.unit)
                "toUdword" -> Convert(current, Types.udword, Types.unit)
                "toFloat" -> Convert(current, Types.float, Types.unit)
                "inv" -> UnaryOp("~", current, Types.unit, prefix = true)
                else -> return null
            }
            val rest = ops.subList(1, ops.size)
            if (rest.isEmpty()) return current
            if (rest.size != 1) return null
            op = rest.first()
        }
    }

    /**
     * `receiver.field`, and a call on a member (`receiver.method()`), which
     * the checker rejects because structs have no methods. A chain of
     * member accesses is not part of the first struct cut.
     */
    private fun buildMemberAccess(
        receiver: Expr,
        operation: KotlinParser.PostfixUnaryOperationContext,
    ): Expr? {
        if (operation.memberAccessOperator()?.text != ".") return null
        val inner = operation.postfixUnaryExpression() ?: return null
        val name = inner.atomicExpression().simpleIdentifier()?.text ?: return null
        return buildPostfixOps(
            MemberAccess(receiver, name, Types.unit),
            inner.postfixUnaryOperation(),
        )
    }

    private fun buildCall(callee: Expr, ctx: KotlinParser.CallSuffixContext): Expr {
        if (callee is VarRef && callee.name == "asm") {
            return buildAsmCall(ctx)
        }
        if (callee is VarRef && callee.name == "addrOf") {
            if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
                throw SemaException("addrOf does not accept lambdas or type arguments", ctx.start.line)
            }
            val args = buildPositionalIntrinsicArgs(ctx, "addrOf")
            if (args.size != 1) {
                throw SemaException("addrOf expects 1 argument, got ${args.size}", ctx.start.line)
            }
            return AddrOf(args[0], Types.uword)
        }
        if (callee is VarRef && callee.name == "slice") {
            if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
                throw SemaException("slice does not accept lambdas or type arguments", ctx.start.line)
            }
            val args = buildPositionalIntrinsicArgs(ctx, "slice")
            if (args.size != 2) {
                throw SemaException("slice expects 2 arguments (array, offset), got ${args.size}", ctx.start.line)
            }
            return SliceExpr(args[0], args[1], Types.unit)
        }
        if (callee is VarRef && callee.name == "strBytes") {
            if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
                throw SemaException("strBytes does not accept lambdas or type arguments", ctx.start.line)
            }
            val args = buildPositionalIntrinsicArgs(ctx, "strBytes")
            if (args.size != 1) {
                throw SemaException("strBytes expects 1 argument, got ${args.size}", ctx.start.line)
            }
            return StrBytesExpr(args[0], Types.unit)
        }
        if (callee is VarRef && callee.name == "incbin") {
            return buildIncbin(ctx)
        }
        if (callee is VarRef && (callee.name == "rol" || callee.name == "ror")) {
            if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
                throw SemaException("${callee.name} does not accept lambdas or type arguments", ctx.start.line)
            }
            val args = buildPositionalIntrinsicArgs(ctx, callee.name)
            if (args.size !in 1..2) {
                throw SemaException("${callee.name} expects 1 or 2 arguments, got ${args.size}", ctx.start.line)
            }
            return RotateExpr(callee.name == "rol", args[0], args.getOrNull(1), Types.unit)
        }
        if (callee is VarRef && (callee.name == "uword" || callee.name == "udword")) {
            if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
                throw SemaException("${callee.name} does not accept lambdas or type arguments", ctx.start.line)
            }
            val args = buildPositionalIntrinsicArgs(ctx, callee.name)
            if (args.size != 2) {
                throw SemaException("${callee.name} expects 2 arguments (hi, lo), got ${args.size}", ctx.start.line)
            }
            val targetType = if (callee.name == "uword") Types.uword else Types.udword
            return JoinWordsExpr(args[0], args[1], targetType, Types.unit)
        }
        if (callee is VarRef && callee.name == "defer") {
            val line = ctx.start.line
            if (ctx.typeArguments() != null) {
                throw SemaException("defer does not accept type arguments", line)
            }
            val valArgs = ctx.valueArguments()?.valueArgument().orEmpty()
            if (valArgs.isNotEmpty()) {
                throw SemaException("defer does not accept value arguments", line)
            }
            val lambdas = ctx.annotatedLambda()
            if (lambdas.size != 1) {
                throw SemaException("defer expects a single trailing block { ... }", line)
            }
            val lambda = lambdas.single()
            if (lambda.unescapedAnnotation().isNotEmpty() || lambda.LabelDefinition() != null) {
                unsupported("annotated lambda")
            }
            val lit = buildFunctionLiteral(lambda.functionLiteral()) as FunctionLit
            if (lit.params.isNotEmpty()) {
                throw SemaException("defer block cannot take parameters", line)
            }
            return Call(callee, listOf(lit), Types.unit, line)
        }
        if (callee is VarRef && callee.name == "freeClosure") {
            val line = ctx.start.line
            if (ctx.typeArguments() != null) {
                throw SemaException("freeClosure does not take type arguments", line)
            }
            if (ctx.annotatedLambda().isNotEmpty()) {
                throw SemaException("freeClosure does not take a lambda", line)
            }
            val valArgs = buildPositionalIntrinsicArgs(ctx, "freeClosure")
            if (valArgs.size != 1) {
                throw SemaException("freeClosure expects 1 closure argument, got ${valArgs.size}", line)
            }
            return FreeClosureExpr(valArgs.single(), Types.unit, line)
        }
        if (callee is VarRef && callee.name == "sizeOf") {
            if (ctx.annotatedLambda().isNotEmpty()) {
                throw SemaException("sizeOf does not accept trailing lambdas", ctx.start.line)
            }
            val typeArgs = ctx.typeArguments()?.typeProjection().orEmpty()
            val valArgs = ctx.valueArguments()?.valueArgument().orEmpty()
            valArgs.forEach { rejectSpreadOrNamed(it, "sizeOf") }
            return when {
                typeArgs.size == 1 && valArgs.isEmpty() -> {
                    val proj = typeArgs.single()
                    if (proj.typeProjectionModifierList() != null || proj.type() == null) {
                        throw SemaException("sizeOf expects a concrete type argument", ctx.start.line)
                    }
                    val info = buildType(proj.type()!!)
                    if (info.location != null || info.isView) {
                        throw SemaException("sizeOf type cannot have a location", ctx.start.line)
                    }
                    SizeOfExpr(info.type, null, Types.uword, ctx.start.line)
                }
                typeArgs.isEmpty() && valArgs.size == 1 -> {
                    val arg = buildExpression(valArgs.single().expression())
                    SizeOfExpr(null, arg, Types.uword, ctx.start.line)
                }
                else -> throw SemaException(
                    "sizeOf expects either one type argument sizeOf<T>() or one expression sizeOf(expr)",
                    ctx.start.line,
                )
            }
        }
        val parsedTypeArgs = ctx.typeArguments()?.typeProjection().orEmpty().map { proj ->
            if (proj.typeProjectionModifierList() != null || proj.type() == null) {
                throw SemaException("Expected a concrete type argument", ctx.start.line)
            }
            val info = buildType(proj.type()!!)
            if (info.location != null || info.isView) {
                throw SemaException("Type argument cannot have a location", ctx.start.line)
            }
            info.type
        }
        val rawValArgs = ctx.valueArguments()?.valueArgument().orEmpty()
        val valArgs = mutableListOf<Expr>()
        val valArgNames = mutableListOf<String?>()
        for (va in rawValArgs) {
            if (va.MULT() != null) unsupported("spread operator")
            valArgNames += va.simpleIdentifier()?.text
            valArgs += buildExpression(va.expression())
        }
        val lambdaArgs = ctx.annotatedLambda().map { lambda ->
            if (lambda.unescapedAnnotation().isNotEmpty() || lambda.LabelDefinition() != null) {
                unsupported("annotated lambda")
            }
            buildFunctionLiteral(lambda.functionLiteral())
        }
        val allNames = if (valArgNames.any { it != null }) {
            valArgNames + List(lambdaArgs.size) { null }
        } else {
            emptyList()
        }
        return Call(
            callee = callee,
            args = valArgs + lambdaArgs,
            type = Types.unit,
            line = ctx.start.line,
            typeArgs = parsedTypeArgs,
            argNames = allNames,
            trailingLambdaCount = lambdaArgs.size,
        )
    }

    private fun rejectSpreadOrNamed(va: KotlinParser.ValueArgumentContext, intrinsic: String) {
        if (va.MULT() != null) unsupported("spread operator")
        if (va.simpleIdentifier() != null) {
            throw SemaException("Named arguments are not allowed on $intrinsic", va.start.line)
        }
    }

    private fun buildPositionalIntrinsicArgs(ctx: KotlinParser.CallSuffixContext, intrinsic: String): List<Expr> =
        ctx.valueArguments()?.valueArgument().orEmpty().map { va ->
            rejectSpreadOrNamed(va, intrinsic)
            buildExpression(va.expression())
        }

    private fun buildAsmCall(ctx: KotlinParser.CallSuffixContext): AsmExpr {
        if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
            throw SemaException("Inline asm does not accept lambdas or type arguments", ctx.start.line)
        }
        val valArgs = ctx.valueArguments()?.valueArgument().orEmpty()
        valArgs.forEach { rejectSpreadOrNamed(it, "asm") }
        if (valArgs.isEmpty()) {
            throw SemaException("Inline asm must be a constant ASCII string literal", ctx.start.line)
        }
        val template = unwrapStringLiteral(valArgs[0].expression())?.let(::rawAsciiString)
            ?: throw SemaException("Inline asm must be a constant ASCII string literal", ctx.start.line)
        if (valArgs.size == 1) {
            return AsmExpr(template, constraints = null, args = emptyList(), type = Types.unit)
        }
        val constraints = unwrapStringLiteral(valArgs[1].expression())?.let(::rawAsciiString)
            ?: throw SemaException("Inline asm constraints must be a constant ASCII string literal", ctx.start.line)
        val operands = valArgs.drop(2).map { buildExpression(it.expression()) }
        return AsmExpr(template, constraints, operands, Types.unit)
    }

    private fun buildIncbin(ctx: KotlinParser.CallSuffixContext): ArrayLiteral {
        val line = ctx.start.line
        if (ctx.annotatedLambda().isNotEmpty() || ctx.typeArguments() != null) {
            throw SemaException("incbin does not accept lambdas or type arguments", line)
        }
        val valArgs = ctx.valueArguments()?.valueArgument().orEmpty()
        valArgs.forEach { rejectSpreadOrNamed(it, "incbin") }
        if (valArgs.size !in 1..3) {
            throw SemaException("incbin expects 1 to 3 arguments (path[, offset[, length]]), got ${valArgs.size}", line)
        }
        val pathStr = unwrapStringLiteral(valArgs[0].expression())?.let(::rawAsciiString)
            ?: throw SemaException("incbin path must be a constant ASCII string literal", line)
        val resolved = (baseDir ?: Path.of(".")).resolve(pathStr).normalize()
        if (!Files.isRegularFile(resolved)) {
            throw SemaException("incbin file not found: $pathStr", line)
        }
        val allBytes = Files.readAllBytes(resolved)
        fun intArg(arg: KotlinParser.ValueArgumentContext, name: String): Long =
            when (val e = buildExpression(arg.expression())) {
                is IntLit -> e.value
                is UnaryOp -> if (e.op == "-" && e.operand is IntLit) -e.operand.value else {
                    throw SemaException("incbin $name must be a constant integer literal", line)
                }
                else -> throw SemaException("incbin $name must be a constant integer literal", line)
            }
        val offset = if (valArgs.size >= 2) intArg(valArgs[1], "offset") else 0L
        if (offset < 0 || offset > allBytes.size) {
            throw SemaException("incbin offset $offset out of bounds for ${allBytes.size}-byte file $pathStr", line)
        }
        val length = if (valArgs.size == 3) intArg(valArgs[2], "length") else allBytes.size - offset
        if (length < 1) {
            throw SemaException("incbin length must be at least 1, got $length", line)
        }
        if (offset + length > allBytes.size) {
            throw SemaException("incbin range [$offset..${offset + length}) exceeds ${allBytes.size}-byte file $pathStr", line)
        }
        if (length > 65536) {
            throw SemaException("incbin length $length exceeds 64 KiB address space", line)
        }
        val slice = allBytes.copyOfRange(offset.toInt(), (offset + length).toInt())
        val indexType = if (slice.size <= 256) Types.ubyte else Types.uword
        val arrayType = Types.array(Types.ubyte, indexType, slice.size)
        return ArrayLiteral(
            slice.map { b -> IntLit((b.toInt() and 0xFF).toLong(), Types.ubyte) },
            arrayType,
            isIncbin = true,
        )
    }

    private fun buildArrayAccess(array: Expr, ctx: KotlinParser.ArrayAccessContext): Expr {
        val index = ctx.expression().firstOrNull() ?: unsupported("array access")
        return ArrayAccess(array, buildExpression(index), Types.unit)
    }

    private fun buildCollection(ctx: KotlinParser.CollectionLiteralContext): Expr {
        val elements = ctx.expression().map { buildExpression(it) }
        return ArrayLiteral(elements, Types.unit)
    }

    private fun buildAtomic(ctx: KotlinParser.AtomicExpressionContext): Expr {
        ctx.tupleLiteral()?.let {
            return TupleLit(it.expression().map { e -> buildExpression(e) }, Types.unit)
        }
        ctx.parenthesizedExpression()?.let { return buildExpression(it.expression()) }
        ctx.literalConstant()?.let { return buildLiteral(it) }
        ctx.functionLiteral()?.let { return buildFunctionLiteral(it) }
        ctx.simpleIdentifier()?.let { return VarRef(it.text, Types.unit) }
        ctx.conditionalExpression()?.let { conditional ->
            conditional.ifExpression()?.let { return buildIf(it) }
            conditional.whenExpression()?.let { return buildWhenExpr(it) }
        }
        ctx.jumpExpression()?.let { return buildJump(it) }
        ctx.loopExpression()?.let { return buildLoop(it) }
        ctx.thisExpression()?.let { return ThisRef(Types.unit) }
        ctx.superExpression()?.let { unsupported("super expression") }
        ctx.tryExpression()?.let { unsupported("try expression") }
        ctx.objectLiteral()?.let { unsupported("object literal") }
        ctx.collectionLiteral()?.let { return buildCollection(it) }
        unsupported("expression")
    }

    private fun buildIf(ctx: KotlinParser.IfExpressionContext): Expr {
        val cond = buildExpression(ctx.expression())
        val then = buildControlBody(ctx.controlStructureBody().getOrNull(0))
        val otherwise = buildControlBody(ctx.controlStructureBody().getOrNull(1))
        return IfExpr(cond, then, otherwise, Types.unit)
    }

    private fun buildWhen(ctx: KotlinParser.WhenExpressionContext): WhenStmt =
        WhenStmt(whenSubject(ctx), whenEntries(ctx))

    private fun buildWhenExpr(ctx: KotlinParser.WhenExpressionContext): WhenExpr =
        WhenExpr(whenSubject(ctx), whenEntries(ctx), Types.unit)

    private fun whenSubject(ctx: KotlinParser.WhenExpressionContext): Expr? =
        ctx.expression()?.let { buildExpression(it) }

    private fun whenEntries(ctx: KotlinParser.WhenExpressionContext): List<WhenEntry> =
        ctx.whenEntry().map { buildWhenEntry(it) }

    private fun buildWhenEntry(ctx: KotlinParser.WhenEntryContext): WhenEntry {
        val isElse = ctx.ELSE() != null
        val conditions = ctx.whenCondition().map { condition ->
            condition.expression()?.let { buildExpression(it) }
                ?: condition.rangeTest()?.let { unsupported("range test in when (v2)") }
                ?: condition.typeTest()?.let { unsupported("type test in when (v2)") }
                ?: unsupported("when condition")
        }
        return WhenEntry(conditions, buildControlBody(ctx.controlStructureBody()), isElse)
    }

    /**
     * The `when` a statement is built from, when the whole statement
     * expression is a bare `when` — no assignment, no operator, no wrapper
     * of any kind. A `when` anywhere else in an expression stays
     * unsupported (v2).
     */
    private fun bareWhen(expression: KotlinParser.ExpressionContext): KotlinParser.WhenExpressionContext? {
        if (expression.assignmentOperator().isNotEmpty()) return null
        val disjunctions = expression.disjunction()
        if (disjunctions.size != 1) return null
        val conjunctions = disjunctions[0].conjunction()
        if (conjunctions.size != 1) return null
        val equalities = conjunctions[0].equalityComparison()
        if (equalities.size != 1) return null
        val comparisons = equalities[0].comparison()
        if (comparisons.size != 1) return null
        val namedInfixes = comparisons[0].namedInfix()
        if (namedInfixes.size != 1) return null
        if (namedInfixes[0].isOperator() != null || namedInfixes[0].inOperator().isNotEmpty()) return null
        val elvises = namedInfixes[0].elvisExpression()
        if (elvises.size != 1 || elvises[0].ELVIS().isNotEmpty()) return null
        val infixCalls = elvises[0].infixFunctionCall()
        if (infixCalls.size != 1 || infixCalls[0].simpleIdentifier().isNotEmpty()) return null
        val ranges = infixCalls[0].rangeExpression()
        if (ranges.size != 1 || ranges[0].RANGE().isNotEmpty()) return null
        val additives = ranges[0].additiveExpression()
        if (additives.size != 1 || additives[0].additiveOperator().isNotEmpty()) return null
        val multiplications = additives[0].multiplicativeExpression()
        if (multiplications.size != 1 || multiplications[0].multiplicativeOperation().isNotEmpty()) return null
        val typeRHSes = multiplications[0].typeRHS()
        if (typeRHSes.size != 1 || typeRHSes[0].typeOperation().isNotEmpty()) return null
        val prefix = typeRHSes[0].prefixUnaryExpression()
        if (prefix.prefixUnaryOperation().isNotEmpty()) return null
        val postfix = prefix.postfixUnaryExpression() ?: return null
        if (postfix.callableReference() != null || postfix.postfixUnaryOperation().isNotEmpty()) return null
        val atomic = postfix.atomicExpression() ?: return null
        return atomic.conditionalExpression()?.whenExpression()
    }

    private fun buildJump(ctx: KotlinParser.JumpExpressionContext): Expr {
        if (ctx.THROW() != null) unsupported("throw expression")
        val value = ctx.expression()?.let { buildExpression(it) }
        val stmt = when {
            ctx.RETURN_AT() != null ->
                ReturnAtStmt(ReturnAtLabel(ctx.RETURN_AT().text.removePrefix("return@")))
            ctx.BREAK_AT() != null -> BreakStmt(ctx.BREAK_AT().text.removePrefix("break@"))
            ctx.CONTINUE_AT() != null -> ContinueStmt(ctx.CONTINUE_AT().text.removePrefix("continue@"))
            ctx.RETURN() != null -> ReturnStmt(value)
            ctx.BREAK() != null -> BreakStmt(null)
            ctx.CONTINUE() != null -> ContinueStmt(null)
            else -> unsupported("jump expression")
        }
        throw StmtSignal(stmt)
    }

    private fun buildLoop(ctx: KotlinParser.LoopExpressionContext): Expr {
        ctx.forExpression()?.let { forExpr ->
            throw StmtSignal(buildFor(forExpr))
        }
        ctx.whileExpression()?.let { whileExpression ->
            val cond = buildExpression(whileExpression.expression())
            val body = buildControlBody(whileExpression.controlStructureBody())
            throw StmtSignal(WhileStmt(cond, body, false))
        }
        ctx.doWhileExpression()?.let { doWhile ->
            val cond = buildExpression(doWhile.expression())
            val body = buildControlBody(doWhile.controlStructureBody())
            throw StmtSignal(WhileStmt(cond, body, true))
        }
        unsupported("loop expression")
    }

    private data class ForRange(
        val start: Expr,
        val end: Expr,
        val step: Expr?,
        val kind: ForKind,
    )

    private fun buildFor(ctx: KotlinParser.ForExpressionContext): ForStmt {
        if (ctx.annotations().isNotEmpty()) unsupported("for loop annotation")
        if (ctx.multiVariableDeclaration() != null) unsupported("destructuring in for loop")
        val varDecl = ctx.variableDeclaration() ?: unsupported("for loop variable")
        val varName = varDecl.simpleIdentifier().text
        val typeInfo = varDecl.type()?.let { buildType(it) }
        val range = extractForRange(ctx.expression())
        val body = buildControlBody(ctx.controlStructureBody())
        return ForStmt(
            varName = varName,
            declaredType = typeInfo?.type,
            start = range.start,
            end = range.end,
            step = range.step,
            kind = range.kind,
            body = body,
            line = ctx.start.line,
            varLocation = typeInfo?.location,
        )
    }

    private fun extractForRange(ctx: KotlinParser.ExpressionContext): ForRange {
        val infix = unwrapToInfixCall(ctx) ?: unsupported("for loop range")
        val ops = infix.simpleIdentifier().map { it.text }
        val ranges = infix.rangeExpression()
        return when (ops) {
            emptyList<String>() -> {
                val r = ranges[0]
                if (r.RANGE().size == 1) {
                    ForRange(
                        start = buildAdditive(r.additiveExpression(0)),
                        end = buildAdditive(r.additiveExpression(1)),
                        step = null,
                        kind = ForKind.UP_INCLUSIVE,
                    )
                } else {
                    val inner = unwrapParenFromRange(r) ?: unsupported("for loop range")
                    extractForRange(inner)
                }
            }
            listOf("until") -> ForRange(
                start = buildRange(ranges[0]),
                end = buildRange(ranges[1]),
                step = null,
                kind = ForKind.UP_EXCLUSIVE,
            )
            listOf("downTo") -> ForRange(
                start = buildRange(ranges[0]),
                end = buildRange(ranges[1]),
                step = null,
                kind = ForKind.DOWN_INCLUSIVE,
            )
            listOf("step") -> {
                val baseRange = if (ranges[0].RANGE().size == 1) {
                    ForRange(
                        start = buildAdditive(ranges[0].additiveExpression(0)),
                        end = buildAdditive(ranges[0].additiveExpression(1)),
                        step = null,
                        kind = ForKind.UP_INCLUSIVE,
                    )
                } else {
                    val inner = unwrapParenFromRange(ranges[0]) ?: unsupported("for loop range")
                    extractForRange(inner).also { if (it.step != null) unsupported("for loop range") }
                }
                baseRange.copy(step = buildRange(ranges[1]))
            }
            listOf("until", "step") -> ForRange(
                start = buildRange(ranges[0]),
                end = buildRange(ranges[1]),
                step = buildRange(ranges[2]),
                kind = ForKind.UP_EXCLUSIVE,
            )
            listOf("downTo", "step") -> ForRange(
                start = buildRange(ranges[0]),
                end = buildRange(ranges[1]),
                step = buildRange(ranges[2]),
                kind = ForKind.DOWN_INCLUSIVE,
            )
            else -> unsupported("for loop range")
        }
    }

    private fun unwrapToInfixCall(ctx: KotlinParser.ExpressionContext): KotlinParser.InfixFunctionCallContext? {
        if (ctx.assignmentOperator().isNotEmpty()) return null
        val disj = ctx.disjunction()
        if (disj.size != 1 || disj[0].DISJ().isNotEmpty()) return null
        val conj = disj[0].conjunction()
        if (conj.size != 1 || conj[0].CONJ().isNotEmpty()) return null
        val eq = conj[0].equalityComparison()
        if (eq.size != 1 || eq[0].equalityOperation().isNotEmpty()) return null
        val cmp = eq[0].comparison()
        if (cmp.size != 1 || cmp[0].comparisonOperator() != null) return null
        val ni = cmp[0].namedInfix()
        if (ni.size != 1 || ni[0].isOperator() != null || ni[0].inOperator().isNotEmpty()) return null
        val elvis = ni[0].elvisExpression()
        if (elvis.size != 1 || elvis[0].ELVIS().isNotEmpty()) return null
        val infixCalls = elvis[0].infixFunctionCall()
        if (infixCalls.size != 1) return null
        return infixCalls[0]
    }

    private fun unwrapParenFromRange(ctx: KotlinParser.RangeExpressionContext): KotlinParser.ExpressionContext? {
        if (ctx.RANGE().isNotEmpty() || ctx.additiveExpression().size != 1) return null
        val add = ctx.additiveExpression(0)
        if (add.additiveOperator().isNotEmpty() || add.multiplicativeExpression().size != 1) return null
        val mul = add.multiplicativeExpression(0)
        if (mul.multiplicativeOperation().isNotEmpty() || mul.typeRHS().size != 1) return null
        val tr = mul.typeRHS(0)
        if (tr.typeOperation().isNotEmpty()) return null
        val pre = tr.prefixUnaryExpression()
        if (pre.prefixUnaryOperation().isNotEmpty()) return null
        val post = pre.postfixUnaryExpression() ?: return null
        if (post.callableReference() != null || post.postfixUnaryOperation().isNotEmpty()) return null
        return post.atomicExpression()?.parenthesizedExpression()?.expression()
    }

    private fun buildFunctionLiteral(ctx: KotlinParser.FunctionLiteralContext): Expr {
        val params = ctx.lambdaParameters()?.lambdaParameter().orEmpty().map { parameter ->
            parameter.variableDeclaration()?.simpleIdentifier()?.text
                ?: unsupported("lambda parameter")
        }
        return FunctionLit(params, buildStatements(ctx.statements()), Types.unit)
    }

    private fun buildLiteral(ctx: KotlinParser.LiteralConstantContext): Expr {
        ctx.BooleanLiteral()?.let { return BoolLit(it.text == "true", Types.bool) }
        ctx.RealLiteral()?.let { return RealLit(it.text.replace("_", "").toDouble(), Types.float) }
        ctx.CharacterLiteral()?.let { return CharLit(characterValue(it.text), Types.ubyte) }
        ctx.AsciiCharacterLiteral()?.let { return CharLit(asciiCharacterValue(it.text), Types.ubyte) }
        ctx.stringLiteral()?.let { return buildStringLiteral(it) }
        ctx.NullLiteral()?.let { return NullLit(WolinType(TypeKind.UNIT, nullable = true)) }
        ctx.IntegerLiteral()?.let { return IntLit(integerValue(it.text), Types.unit) }
        ctx.HexLiteral()?.let { return IntLit(integerValue(it.text), Types.unit) }
        ctx.BinLiteral()?.let { return IntLit(integerValue(it.text), Types.unit) }
        ctx.LongLiteral()?.let { return IntLit(integerValue(it.text.removeSuffix("L")), Types.unit) }
        unsupported("literal")
    }

    // ---- types ------------------------------------------------------------

    private fun buildType(ctx: KotlinParser.TypeContext): TypeInfo {
        ctx.functionType()?.let { return buildFunctionType(it) }
        ctx.tupleType()?.let { tuple ->
            val elements = tuple.type().map { buildType(it).type }
            return TypeInfo(WolinType(TypeKind.TUPLE, tupleTypes = elements), null)
        }
        ctx.parenthesizedType()?.let { return buildType(it.type()) }
        ctx.nullableType()?.let { nullable ->
            val inner = nullable.typeReference()?.let { buildTypeReference(it) }
                ?: nullable.parenthesizedType()?.let { buildType(it.type()) }
                ?: unsupported("nullable type")
            return TypeInfo(inner.type.copy(nullable = true), inner.location)
        }
        ctx.typeReference()?.let { return buildTypeReference(it) }
        unsupported("type")
    }

    private fun buildTypeReference(ctx: KotlinParser.TypeReferenceContext): TypeInfo {
        if (ctx.OWN() != null) {
            val inner = buildOwnedType(ctx.ownedType() ?: unsupported("own type"))
            val type = applyArrayDeclaration(Types.own(inner), ctx.arrayDeclaration())
            val location = ctx.locationReference()?.let { buildLocation(it, type) }
            return TypeInfo(type, location)
        }
        if (ctx.REUOWN() != null) {
            val inner = buildOwnedType(ctx.ownedType() ?: unsupported("reuOwn type"))
            val type = applyArrayDeclaration(Types.reuOwn(inner), ctx.arrayDeclaration())
            val location = ctx.locationReference()?.let { buildLocation(it, type) }
            return TypeInfo(type, location)
        }
        if (ctx.DYNAMIC() != null) unsupported("dynamic type")
        val userType = ctx.userType() ?: unsupported("type")
        val base = parseRcTypeOrNull(userType, ctx.start.line) ?: baseType(qualifiedName(userType))
        val type = applyArrayDeclaration(base, ctx.arrayDeclaration())
        var location: Location? = null
        var isView = false
        if (ctx.CARON() != null) {
            val locRef = ctx.locationReference()
            if (locRef != null) {
                location = buildLocation(locRef, type)
            } else {
                isView = true
            }
        }
        return TypeInfo(type, location, isView)
    }

    private fun buildOwnedType(ctx: KotlinParser.OwnedTypeContext): WolinType {
        if (ctx.OWN() != null) {
            return Types.own(buildOwnedType(ctx.ownedType() ?: unsupported("own type")))
        }
        if (ctx.REUOWN() != null) {
            return Types.reuOwn(buildOwnedType(ctx.ownedType() ?: unsupported("reuOwn type")))
        }
        val userType = ctx.userType() ?: unsupported("own type")
        return parseRcTypeOrNull(userType, ctx.start.line) ?: baseType(qualifiedName(userType))
    }

    /** Parses `Rc<T>` (one concrete type argument), or returns null for any other user type. */
    private fun parseRcTypeOrNull(userType: KotlinParser.UserTypeContext, line: Int): WolinType? {
        val simple = userType.simpleUserType()
        if (simple.size != 1 || simple[0].simpleIdentifier().text != "Rc") return null
        val args = simple[0].typeArguments()
            ?: throw SemaException("Rc requires 1 type argument, got 0", line)
        val projections = args.typeProjection()
        if (projections.size != 1) {
            throw SemaException("Rc requires 1 type argument, got ${projections.size}", line)
        }
        val proj = projections.single()
        if (proj.typeProjectionModifierList() != null || proj.type() == null) {
            throw SemaException("Rc expects a concrete type argument", line)
        }
        val info = buildType(proj.type()!!)
        if (info.location != null || info.isView) {
            throw SemaException("Rc type argument cannot have a location", line)
        }
        return Types.rc(info.type)
    }

    private fun applyArrayDeclaration(
        base: WolinType,
        array: KotlinParser.ArrayDeclarationContext?,
    ): WolinType {
        if (array == null) return base
        if (array.userType() == null && array.arrayLength() == null) return Types.slice(base)
        val indexType = array.userType()?.let { baseType(qualifiedName(it)) } ?: Types.ubyte
        val count = array.arrayLength()?.let { arrayLengthValue(it) }
        return Types.array(base, indexType, count)
    }

    private fun buildFunctionType(ctx: KotlinParser.FunctionTypeContext): TypeInfo {
        val recvInfo = ctx.functionTypeReceiver()?.let { r ->
            r.typeReference()?.let { buildTypeReference(it) }
                ?: r.parenthesizedType()?.let { buildType(it.type()) }
                ?: r.nullableType()?.let { nullable ->
                    val inner = nullable.typeReference()?.let { buildTypeReference(it) }
                        ?: nullable.parenthesizedType()?.let { buildType(it.type()) }
                        ?: unsupported("nullable receiver type")
                    TypeInfo(inner.type.copy(nullable = true), inner.location)
                }
        }
        if (recvInfo?.location != null) {
            throw SemaException("Function receiver type cannot specify a fixed address", ctx.start.line)
        }
        val parameters = ctx.functionTypeParameters()
        val params = mutableListOf<WolinType>()
        val modes = mutableListOf<FunctionParamSpec>()
        for (ftp in parameters.functionTypeParameter()) {
            val hasVal = ftp.VAL() != null
            val hasVar = ftp.VAR() != null
            val typeCtx = ftp.parameter()?.type() ?: ftp.type() ?: continue
            val info = buildType(typeCtx)
            if ((hasVal || hasVar) && !info.isView) {
                throw SemaException("val/var modifier on function parameter type requires a borrowed view type T^", ftp.start.line)
            }
            if (info.location != null) {
                throw SemaException("Function parameter type cannot specify a fixed address", ftp.start.line)
            }
            params += info.type
            modes += if (info.isView) FunctionParamSpec(isView = true, isReadOnly = !hasVar) else FunctionParamSpec()
        }
        val retInfo = ctx.type()?.let { buildType(it) }
        if (retInfo?.isView == true) {
            throw SemaException("Borrowed view type T^ cannot be a return type", ctx.start.line)
        }
        val ret = retInfo?.type ?: Types.unit
        val paramModes = if (modes.any { it.isView }) modes else emptyList()
        return TypeInfo(Types.function(params, ret, paramModes, receiverType = recvInfo?.type), null)
    }

    private fun baseType(name: String): WolinType {
        if (name in activeTypeParams) return Types.typeParam(name)
        if (name == "CPU") throw SemaException("CPU is a reserved namespace")
        if (name.startsWith("CPU.")) unsupported("type '$name'")
        return when (name) {
            "ubyte" -> Types.ubyte
            "byte" -> Types.byte
            "uword" -> Types.uword
            "word" -> Types.word
            "udword" -> Types.udword
            "dword" -> Types.dword
            "bool" -> Types.bool
            "unit" -> Types.unit
            "float" -> Types.float
            "string" -> Types.string
            else -> Types.struct(name)
        }
    }

    private fun buildLocation(ctx: KotlinParser.LocationReferenceContext, type: WolinType): Location {
        ctx.literalConstant()?.let { literal ->
            val address = literalAddress(literal)
            return if (type.kind == TypeKind.ARRAY) FixedArray(address) else FixedAddress(address)
        }
        ctx.userType()?.let { userType ->
            val name = qualifiedName(userType)
            if (name.startsWith("CPU.")) return CpuRegister(name)
            if (userType.simpleUserType().size == 1 && userType.simpleUserType(0).typeArguments() == null) {
                return DynamicAddress(VarRef(name, Types.unit), type.kind == TypeKind.ARRAY)
            }
            if (userType.simpleUserType().size == 2 &&
                userType.simpleUserType().all { it.typeArguments() == null }
            ) {
                val receiver = VarRef(userType.simpleUserType(0).simpleIdentifier().text, Types.unit)
                val member = userType.simpleUserType(1).simpleIdentifier().text
                return DynamicAddress(MemberAccess(receiver, member, Types.unit), type.kind == TypeKind.ARRAY)
            }
            unsupported("location '$name'")
        }
        ctx.expression()?.let { expr ->
            return DynamicAddress(buildExpression(expr), type.kind == TypeKind.ARRAY)
        }
        unsupported("location")
    }

    /** The fixed address of a function or a fixed-address declaration. */
    private fun locationAddress(ctx: KotlinParser.LocationReferenceContext): Int? {
        val literal = ctx.literalConstant()
            ?: throw SemaException("Function address must be an integer literal", ctx.start.line)
        return literalAddress(literal)
    }

    private fun arrayLengthValue(ctx: KotlinParser.ArrayLengthContext): Int {
        val value = integerValue(ctx.text)
        if (value > Int.MAX_VALUE) throw SemaException("Array length is too large")
        return value.toInt()
    }

    private fun literalAddress(ctx: KotlinParser.LiteralConstantContext): Int {
        val literal = ctx.IntegerLiteral() ?: ctx.HexLiteral() ?: ctx.BinLiteral()
            ?: unsupported("location literal")
        return integerValue(literal.text).toInt()
    }

    // ---- names and literals -----------------------------------------------

    private fun qualifiedName(ctx: KotlinParser.UserTypeContext): String =
        ctx.simpleUserType().joinToString(".") { it.simpleIdentifier().text }

    private fun qualifiedName(ctx: KotlinParser.IdentifierContext): String =
        ctx.simpleIdentifier().joinToString(".") { it.text }

    private fun importPath(ctx: KotlinParser.ImportHeaderContext): String {
        val path = qualifiedName(ctx.identifier())
        return if (ctx.DOT() != null && ctx.MULT() != null) "$path.*" else path
    }

    private fun integerValue(text: String): Long {
        val cleaned = text.replace("_", "")
        return when {
            cleaned.startsWith("0x") || cleaned.startsWith("0X") -> cleaned.substring(2).toLong(16)
            cleaned.startsWith("0b") || cleaned.startsWith("0B") -> cleaned.substring(2).toLong(2)
            else -> cleaned.toLongOrNull()
                ?: cleaned.toDoubleOrNull()?.toLong()
                ?: throw SemaException("Value out of range")
        }
    }

    private fun characterValue(text: String): Int {
        val body = text.removePrefix("'").removeSuffix("'")
        fun petscii(byte: Byte): Int = byte.toInt() and 0xFF
        if (body.startsWith("\\")) {
            return when (body.getOrNull(1)) {
                'n' -> petscii(PetsciiConverter.byteToPetscii(0x0A.toByte()))
                't' -> petscii(PetsciiConverter.byteToPetscii(0x09.toByte()))
                'r' -> petscii(PetsciiConverter.byteToPetscii(0x0D.toByte()))
                'b' -> petscii(PetsciiConverter.byteToPetscii(0x08.toByte()))
                '\\' -> petscii(PetsciiConverter.byteToPetscii('\\'.code.toByte()))
                '\'' -> petscii(PetsciiConverter.byteToPetscii('\''.code.toByte()))
                '"' -> petscii(PetsciiConverter.byteToPetscii('"'.code.toByte()))
                '$' -> petscii(PetsciiConverter.codePointToPetscii('$'.code))
                'u' -> petscii(PetsciiConverter.codePointToPetscii(body.drop(2).toInt(16)))
                else -> throw SemaException("Unsupported character literal $text")
            }
        }
        if (body.isEmpty()) throw SemaException("Unsupported character literal $text")
        return petscii(PetsciiConverter.codePointToPetscii(body.codePointAt(0)))
    }

    private fun asciiCharacterValue(text: String): Int {
        val body = text.removePrefix("a'").removeSuffix("'")
        if (body.startsWith("\\")) {
            return when (body.getOrNull(1)) {
                'n' -> 0x0A
                't' -> 0x09
                'r' -> 0x0D
                'b' -> 0x08
                '\\' -> '\\'.code
                '\'' -> '\''.code
                '"' -> '"'.code
                '$' -> '$'.code
                'u' -> body.drop(2).toInt(16) and 0xFF
                else -> throw SemaException("Unsupported character literal $text")
            }
        }
        if (body.isEmpty()) throw SemaException("Unsupported character literal $text")
        return body.codePointAt(0) and 0xFF
    }

    /**
     * Builds a string literal as a plain [StringLit] or, when it contains
     * `${}` / `$name`, a [StringTemplate] of literal runs and expressions.
     *
     * Adjacent literal runs are merged. A template with no expression part is
     * folded back to a plain [StringLit], so the old literal path — including
     * global constant folding — is unchanged.
     */
    private fun buildStringLiteral(ctx: KotlinParser.StringLiteralContext): Expr {
        val parts = mutableListOf<StringPart>()
        val isAscii = ctx.lineStringLiteral()?.ASCII_QUOTE_OPEN() != null ||
            ctx.multiLineStringLiteral()?.ASCII_TRIPLE_QUOTE_OPEN() != null
        val isUtf8 = ctx.lineStringLiteral()?.UTF8_QUOTE_OPEN() != null ||
            ctx.multiLineStringLiteral()?.UTF8_TRIPLE_QUOTE_OPEN() != null

        fun decode(text: String): ByteArray = when {
            isUtf8 -> decodeUtf8Content(text)
            isAscii -> decodeAsciiContent(text)
            else -> decodeStringContent(text)
        }

        fun addLiteral(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            val last = parts.lastOrNull()
            if (last is Ast.StringTemplate.Literal) {
                parts[parts.lastIndex] = Ast.StringTemplate.Literal(last.bytes + bytes)
            } else {
                parts += Ast.StringTemplate.Literal(bytes)
            }
        }

        fun addValue(expr: Expr) {
            parts += Ast.StringTemplate.Value(expr)
        }

        fun visitLine(lit: KotlinParser.LineStringLiteralContext) {
            for (child in lit.children) when (child) {
                is KotlinParser.LineStringContentContext -> {
                    child.LineStrText()?.let { addLiteral(decode(it.text)) }
                    child.LineStrEscapedChar()?.let { addLiteral(decode(it.text)) }
                    child.LineStrRef()?.let {
                        addValue(VarRef(it.text.removePrefix("$").removeSurrounding("`"), Types.unit))
                    }
                }
                is KotlinParser.LineStringExpressionContext ->
                    addValue(buildExpression(child.expression()))
                else -> Unit
            }
        }

        fun visitMulti(lit: KotlinParser.MultiLineStringLiteralContext) {
            for (child in lit.children) when (child) {
                is KotlinParser.MultiLineStringContentContext -> {
                    child.MultiLineStrText()?.let { addLiteral(decode(it.text)) }
                    child.MultiLineStrEscapedChar()?.let { addLiteral(decode(it.text)) }
                    child.MultiLineStrRef()?.let {
                        addValue(VarRef(it.text.removePrefix("$").removeSurrounding("`"), Types.unit))
                    }
                }
                is KotlinParser.MultiLineStringExpressionContext ->
                    addValue(buildExpression(child.expression()))
                is KotlinParser.LineStringLiteralContext -> visitLine(child)
                is TerminalNode ->
                    if (child.symbol.type == KotlinParser.MultiLineStringQuote) {
                        addLiteral(decode(child.text))
                    }
                else -> Unit
            }
        }

        ctx.lineStringLiteral()?.let(::visitLine)
        ctx.multiLineStringLiteral()?.let(::visitMulti)

        if (parts.all { it is Ast.StringTemplate.Literal }) {
            val bytes = parts.fold(ByteArray(0)) { acc, part ->
                acc + (part as Ast.StringTemplate.Literal).bytes
            }
            return StringLit(bytes, Types.string)
        }
        return StringTemplate(parts, Types.string, ascii = isAscii || isUtf8)
    }

    /** Unwraps [ctx] when it is a plain string-literal expression with no operators or suffixes. */
    private fun unwrapStringLiteral(ctx: KotlinParser.ExpressionContext): KotlinParser.StringLiteralContext? {
        if (ctx.assignmentOperator().isNotEmpty() || ctx.disjunction().size != 1) return null
        val d = ctx.disjunction(0)
        if (d.conjunction().size != 1) return null
        val c = d.conjunction(0)
        if (c.equalityComparison().size != 1) return null
        val eq = c.equalityComparison(0)
        if (eq.comparison().size != 1) return null
        val cmp = eq.comparison(0)
        if (cmp.namedInfix().size != 1) return null
        val inf = cmp.namedInfix(0)
        if (inf.inOperator().isNotEmpty() || inf.isOperator() != null || inf.elvisExpression().size != 1) {
            return null
        }
        val elv = inf.elvisExpression(0)
        if (elv.infixFunctionCall().size != 1) return null
        val ifc = elv.infixFunctionCall(0)
        if (ifc.rangeExpression().size != 1) return null
        val rng = ifc.rangeExpression(0)
        if (rng.additiveExpression().size != 1) return null
        val add = rng.additiveExpression(0)
        if (add.multiplicativeExpression().size != 1) return null
        val mul = add.multiplicativeExpression(0)
        if (mul.typeRHS().size != 1) return null
        val tr = mul.typeRHS(0)
        val pre = tr.prefixUnaryExpression()
        if (pre.prefixUnaryOperation().isNotEmpty()) return null
        val post = pre.postfixUnaryExpression()
        if (post.postfixUnaryOperation().isNotEmpty()) return null
        return post.atomicExpression()?.literalConstant()?.stringLiteral()
    }

    /**
     * Decodes a [StringLiteralContext] as raw ASCII text (never PETSCII-converted),
     * treating `$name` references literally and returning null if `${...}` interpolation appears.
     */
    private fun rawAsciiString(ctx: KotlinParser.StringLiteralContext): String? {
        val sb = StringBuilder()
        fun decodeEscape(text: String): Char {
            if (!text.startsWith("\\") || text.length < 2) return text.firstOrNull() ?: '\u0000'
            return when (val e = text[1]) {
                'n' -> '\n'
                't' -> '\t'
                'r' -> '\r'
                '0' -> '\u0000'
                '\\' -> '\\'
                '"' -> '"'
                '\'' -> '\''
                '$' -> '$'
                'u' -> text.drop(2).toIntOrNull(16)?.toChar()
                    ?: throw SemaException("Unsupported escape \\u${text.drop(2)} in string literal")
                else -> throw SemaException("Unsupported escape \\$e in string literal")
            }
        }
        fun visitLine(lit: KotlinParser.LineStringLiteralContext): Boolean {
            for (child in lit.children) when (child) {
                is KotlinParser.LineStringContentContext -> {
                    child.LineStrText()?.let { sb.append(it.text) }
                    child.LineStrEscapedChar()?.let { sb.append(decodeEscape(it.text)) }
                    child.LineStrRef()?.let { sb.append(it.text) }
                }
                is KotlinParser.LineStringExpressionContext -> return false
                else -> Unit
            }
            return true
        }
        fun visitMulti(lit: KotlinParser.MultiLineStringLiteralContext): Boolean {
            for (child in lit.children) when (child) {
                is KotlinParser.MultiLineStringContentContext -> {
                    child.MultiLineStrText()?.let { sb.append(it.text) }
                    child.MultiLineStrEscapedChar()?.let { sb.append(decodeEscape(it.text)) }
                    child.MultiLineStrRef()?.let { sb.append(it.text) }
                }
                is KotlinParser.MultiLineStringExpressionContext -> return false
                is KotlinParser.LineStringLiteralContext -> if (!visitLine(child)) return false
                is TerminalNode -> if (child.symbol.type == KotlinParser.MultiLineStringQuote) sb.append(child.text)
                else -> Unit
            }
            return true
        }
        val ok = ctx.lineStringLiteral()?.let(::visitLine)
            ?: ctx.multiLineStringLiteral()?.let(::visitMulti)
            ?: false
        return if (ok) sb.toString() else null
    }

    private fun decodeUtf8Content(text: String): ByteArray {
        val out = ArrayList<Byte>(text.length)
        val points = text.codePoints().toArray()
        fun appendCodePoint(cp: Int) {
            for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) {
                out += b
            }
        }
        var p = 0
        while (p < points.size) {
            val cp = points[p]
            if (cp != '\\'.code || p + 1 >= points.size) {
                appendCodePoint(cp)
                p++
                continue
            }
            when (val e = points[p + 1].toChar()) {
                'n' -> out += 0x0A.toByte()
                't' -> out += 0x09.toByte()
                'r' -> out += 0x0D.toByte()
                'b' -> out += 0x08.toByte()
                '0' -> out += 0x00.toByte()
                '\\' -> out += '\\'.code.toByte()
                '"' -> out += '"'.code.toByte()
                '\'' -> out += '\''.code.toByte()
                '$' -> out += '$'.code.toByte()
                'u' -> {
                    val hex = StringBuilder()
                    for (k in 2..5) {
                        if (p + k < points.size) hex.appendCodePoint(points[p + k])
                    }
                    val code = hex.toString().toIntOrNull(16)
                        ?: throw SemaException("Unsupported escape \\u$hex in UTF-8 string literal")
                    appendCodePoint(code)
                    p += 4
                }
                else -> throw SemaException("Unsupported escape \\$e in UTF-8 string literal")
            }
            p += 2
        }
        return out.toByteArray()
    }

    private fun decodeAsciiContent(text: String): ByteArray {
        val out = ArrayList<Byte>(text.length)
        val points = text.codePoints().toArray()
        var p = 0
        while (p < points.size) {
            val cp = points[p]
            if (cp != '\\'.code || p + 1 >= points.size) {
                out += (cp and 0xFF).toByte()
                p++
                continue
            }
            when (val e = points[p + 1].toChar()) {
                'n' -> out += 0x0A.toByte()
                't' -> out += 0x09.toByte()
                'r' -> out += 0x0D.toByte()
                'b' -> out += 0x08.toByte()
                '0' -> out += 0x00.toByte()
                '\\' -> out += '\\'.code.toByte()
                '"' -> out += '"'.code.toByte()
                '\'' -> out += '\''.code.toByte()
                '$' -> out += '$'.code.toByte()
                'u' -> {
                    val hex = text.substring(p + 2, minOf(p + 6, text.length))
                    val code = hex.toIntOrNull(16)
                        ?: throw SemaException("Unsupported escape \\u$hex in string literal")
                    out += (code and 0xFF).toByte()
                    p += 4
                }
                else -> throw SemaException("Unsupported escape \\$e in string literal")
            }
            p += 2
        }
        return out.toByteArray()
    }

    /**
     * The bytes of one string-literal content token, with backslash escapes
     * decoded. `$` is ordinary text here: the lexer already split `${}` and
     * `$name` into their own tokens.
     */
    private fun decodeStringContent(text: String): ByteArray {
        val out = ArrayList<Byte>(text.length)
        // Walk by code point, not by Char: the PETSCII set includes
        // characters outside the BMP (the U+1FBxx block elements), which a
        // Char would split into surrogates.
        val points = text.codePoints().toArray()
        var p = 0
        while (p < points.size) {
            val cp = points[p]
            if (cp != '\\'.code || p + 1 >= points.size) {
                out += PetsciiConverter.codePointToPetscii(cp)
                p++
                continue
            }
            when (val e = points[p + 1].toChar()) {
                'n' -> out += PetsciiConverter.byteToPetscii(0x0A.toByte())
                't' -> out += PetsciiConverter.byteToPetscii(0x09.toByte())
                'r' -> out += PetsciiConverter.byteToPetscii(0x0D.toByte())
                '0' -> out += PetsciiConverter.byteToPetscii(0x00.toByte())
                '\\' -> out += PetsciiConverter.byteToPetscii('\\'.code.toByte())
                '"' -> out += PetsciiConverter.byteToPetscii('"'.code.toByte())
                '\'' -> out += PetsciiConverter.byteToPetscii('\''.code.toByte())
                '$' -> out += PetsciiConverter.codePointToPetscii('$'.code)
                'u' -> {
                    val hex = text.substring(p + 2, minOf(p + 6, text.length))
                    val code = hex.toIntOrNull(16)
                        ?: throw SemaException("Unsupported escape \\u$hex in string literal")
                    out += PetsciiConverter.codePointToPetscii(code)
                    p += 4
                }
                else -> throw SemaException("Unsupported escape \\$e in string literal")
            }
            p += 2
        }
        return out.toByteArray()
    }
    // ---- helpers ----------------------------------------------------------

    /** Folds a left-associative operator chain into nested binary operations. */
    private inline fun <T> chain(operands: List<T>, operators: List<String>, build: (T) -> Expr): Expr {
        var result = build(operands[0])
        for (i in operators.indices) {
            result = BinaryOp(operators[i], result, build(operands[i + 1]), Types.unit)
        }
        return result
    }

    /** The infix names the language defines as operators; any other is unsupported. */
    private val infixOperators = setOf("xor", "shl", "shr", "ushr")

    private fun unsupported(what: String): Nothing =
        throw SemaException("Unsupported construct: $what")
}
