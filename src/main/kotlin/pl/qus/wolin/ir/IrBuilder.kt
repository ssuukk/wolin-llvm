package pl.qus.wolin.ir

/**
 * Builds LLVM IR text.
 *
 * The builder owns the three things every emitter would otherwise repeat:
 *
 *  - SSA value names: `%v0`, `%v1`, … allocated in emission order and reset
 *    per function. Function parameters keep the names they were given.
 *  - Basic blocks: `startFunction` opens the `entry` block; [addBlock] opens
 *    the next one and makes it current.
 *  - Terminators: every block needs exactly one. [render] rejects a block
 *    that has none.
 *
 * Instruction text is rendered verbatim behind the result binding the
 * builder allocates, so `instr(IrType.I8, "add i8 %a, %b")` renders
 * `%v0 = add i8 %a, %b`. A [IrType.Void] result type means the instruction
 * produces no value, so nothing is bound and no SSA name is consumed:
 * `instr(IrType.Void, "ldy #0")` renders `ldy #0`.
 */
class IrBuilder(private val defaultFunctionAttrs: List<String> = emptyList()) {
    private class Block(val label: String) {
        /** Phi nodes come first in a block, so they are kept apart. */
        val phis = mutableListOf<String>()
        val instructions = mutableListOf<String>()
        var terminator: String? = null
    }

    private class Function(
        val name: String,
        val retType: IrType,
        val params: List<IrValue>,
        val linkage: String?,
        /** The function's attribute group, e.g. `["interrupt"]`. */
        val attributes: List<String>,
        /** Optional linker section (`section "..."`). */
        val section: String? = null,
    ) {
        val blocks = mutableListOf<Block>()
        val usedLabels = mutableSetOf<String>()
        var nextValue = 0
        var nextLabel = 1

        val current: Block get() = blocks.last()

        fun freshValue(): String = "%v${nextValue++}"

        /** The wanted label, or the next free `bbN` label when it is taken. */
        fun labelFor(wanted: String): String {
            if (wanted !in usedLabels) {
                usedLabels += wanted
                return wanted
            }
            while ("bb$nextLabel" in usedLabels) nextLabel++
            val label = "bb$nextLabel"
            nextLabel++
            usedLabels += label
            return label
        }
    }

    private val functions = mutableListOf<Function>()
    private val metadata = mutableListOf<String>()
    private var noUnrollFlagId: Int? = null
    private var open: Function? = null

    /**
     * Allocates a distinct LLVM loop ID metadata node carrying
     * `llvm.loop.unroll.disable`, returning its numeric ID for `!llvm.loop !N`.
     */
    fun noUnrollLoopMetadata(): Int {
        val flagId = noUnrollFlagId ?: metadata.size.also {
            metadata += "!$it = !{!\"llvm.loop.unroll.disable\"}"
            noUnrollFlagId = it
        }
        val loopId = metadata.size
        metadata += "!$loopId = distinct !{!$loopId, !$flagId}"
        return loopId
    }

    /**
     * Opens a function and its `entry` block.
     *
     * [linkage] is the LLVM linkage, e.g. `internal` for a function that
     * stays inside the module. It is omitted when null.
     */
    fun startFunction(
        name: String,
        retType: IrType,
        params: List<IrValue> = emptyList(),
        linkage: String? = null,
        attributes: List<String> = emptyList(),
        section: String? = null,
    ) {
        check(open == null) { "function ${open?.name} is still open" }
        val mergedAttrs = if (defaultFunctionAttrs.isEmpty()) {
            attributes
        } else if ("alwaysinline" in attributes) {
            (attributes + defaultFunctionAttrs.filter { '=' in it }).distinct()
        } else {
            (attributes + defaultFunctionAttrs).distinct()
        }
        val fn = Function(name, retType, params, linkage, mergedAttrs, section)
        fn.blocks += Block("entry")
        fn.usedLabels += "entry"
        params.forEach { fn.usedLabels += it.name.removePrefix("%") }
        functions += fn
        open = fn
    }

    /** Closes the current function. Its blocks are checked by [render]. */
    fun endFunction() {
        check(open != null) { "no function is open" }
        open = null
    }

    /**
     * Opens the next block of the current function and makes it current.
     *
     * [name] is the label the block gets, so callers can branch to it and
     * name it as a phi predecessor. A label already taken in this function
     * falls back to the next free `bbN` label.
     */
    fun addBlock(name: String) {
        val fn = requireFunction()
        fn.blocks += Block(fn.labelFor(name))
    }

    /**
     * Reserves [wanted] as a label and returns it: the wanted name, or the
     * next free `bbN` when it is taken.
     *
     * A reserved label is opened with [addBlockAt], which keeps the name
     * [addBlock] would have resolved a second time.
     */
    fun labelFor(wanted: String): String = requireFunction().labelFor(wanted)

    /** Opens a block under the already reserved [label]. */
    fun addBlockAt(label: String) {
        val fn = requireFunction()
        fn.blocks += Block(label)
    }

    /** The label of the current block. */
    fun block(): String = requireFunction().current.label
    /**
     * Materialises a value of [type] and returns its SSA name. The value is
     * defined by a zero-producing instruction, so the caller can use the name
     * right away. [IrType.Ptr] yields a null pointer.
     */
    fun value(type: IrType): IrValue {
        val text = when (type) {
            IrType.I1, IrType.I8, IrType.I16, IrType.I32 -> "add ${type.llvmName()} 0, 0"
            IrType.Float -> "fadd float 0.0, 0.0"
            IrType.Ptr -> "getelementptr i8, ptr null, i32 0"
            IrType.Void -> throw IllegalArgumentException("void has no value")
            is IrType.Array -> throw IllegalArgumentException("array types have no value form")
            is IrType.Struct -> throw IllegalArgumentException("struct types have no scalar zero value")
        }
        return instr(type, text)
    }

    /** Allocates a stack slot of [type] and returns the pointer to it. */
    fun alloca(type: IrType): IrValue = instr(IrType.Ptr, "alloca ${type.llvmName()}")

    /** Allocates a static stack slot in the function's entry block (safe inside loops). */
    fun entryAlloca(type: IrType): IrValue {
        val fn = requireFunction()
        val name = fn.freshValue()
        fn.blocks.first().instructions.add(0, "$name = alloca ${type.llvmName()}")
        return IrValue(name, IrType.Ptr)
    }

    /**
     * Emits one instruction and returns the SSA name of its result.
     *
     * [text] is the instruction itself without the result binding — the
     * builder allocates the name and writes it in front of the text. [text]
     * is rendered verbatim, so a caller that spells the operands out in the
     * text gets exactly what it wrote.
     *
     * [operands] is kept for the brief's signature; the builder does not read
     * it. Callers pass the values they spelled into [text].
     */
    fun instr(type: IrType, text: String, operands: List<IrValue> = emptyList()): IrValue {
        val block = requireFunction().current
        check(block.terminator == null) { "block ${block.label} already has a terminator" }
        if (type == IrType.Void) {
            block.instructions += text
            return IrValue("", IrType.Void)
        }
        val name = requireFunction().freshValue()
        block.instructions += "$name = $text"
        return IrValue(name, type)
    }

    /**
     * Emits a phi node with one incoming value per predecessor, in the given
     * order. The second element of each pair is the predecessor's block label.
     */
    fun phi(type: IrType, incoming: List<Pair<IrValue, String>>): IrValue {
        val fn = requireFunction()
        val block = fn.current
        check(block.terminator == null) { "block ${block.label} already has a terminator" }
        check(type != IrType.Void && type !is IrType.Array) {
            "a phi cannot have type ${type.llvmName()}"
        }
        val name = fn.freshValue()
        val entries = incoming.joinToString(", ") { (value, label) ->
            "[ ${value.name}, %${label.trimStart('%')} ]"
        }
        block.phis += "$name = phi ${type.llvmName()} $entries"
        return IrValue(name, type)
    }

    /** Terminates the current block with an unconditional branch. */
    fun branch(target: String, loopMdId: Int? = null) {
        val md = if (loopMdId != null) ", !llvm.loop !$loopMdId" else ""
        terminate("br label %${target.trimStart('%')}$md")
    }

    /** Terminates the current block with a conditional branch. */
    fun condBranch(cond: IrValue, ifTrue: String, ifFalse: String, loopMdId: Int? = null) {
        check(cond.type == IrType.I1) {
            "condBranch needs an i1 condition, not ${cond.type.llvmName()}"
        }
        val md = if (loopMdId != null) ", !llvm.loop !$loopMdId" else ""
        terminate(
            "br i1 ${cond.name}, label %${ifTrue.trimStart('%')}, label %${ifFalse.trimStart('%')}$md"
        )
    }

    /** Terminates the current block with a return. */
    fun ret(value: IrValue?) {
        val fn = requireFunction()
        if (value == null) {
            check(fn.retType == IrType.Void) {
                "function ${fn.name} returns ${fn.retType.llvmName()}, not void"
            }
        } else {
            check(value.type == fn.retType) {
                "ret type ${value.type.llvmName()} does not match function type ${fn.retType.llvmName()}"
            }
        }
        terminate(
            if (value == null || value.type == IrType.Void) "ret void"
            else "ret ${value.type.llvmName()} ${value.name}"
        )
    }

    /** Terminates the current block as unreachable — no further code runs from it. */
    fun unreachable() { terminate("unreachable") }

    /**
     * Emits a call whose result the caller does not use.
     *
     * Without [fnType] the call returns void: `call void @f(i8 %a)`. With a
     * non-void [fnType] the call still has a result, so it is bound to a
     * fresh SSA name that the caller may ignore.
     */
    fun callVoid(target: String, args: List<IrValue>, fnType: IrType? = null) {
        val type = fnType ?: IrType.Void
        emitCall(type, target, args)
    }

    /** Emits a call and returns the SSA name of its result. */
    fun call(retType: IrType, target: String, args: List<IrValue>): IrValue =
        emitCall(retType, target, args, tail = false)

    /** Emits a `tail call` (eligible for sibling-call / `jmp` lowering) and returns its result. */
    fun tailCall(retType: IrType, target: String, args: List<IrValue>): IrValue =
        emitCall(retType, target, args, tail = true)

    /** The whole module text: every function, in the order they were opened. */
    fun render(): String {
        val out = StringBuilder()
        val attrGroups = LinkedHashMap<List<String>, Int>()
        for ((index, fn) in functions.withIndex()) {
            if (index > 0) out.append('\n')
            val linkage = fn.linkage
            out.append("define ")
            if (linkage != null) out.append(linkage).append(' ')
            out.append(fn.retType.llvmName()).append(' ')
            out.append(renderTarget(fn.name)).append('(')
            out.append(fn.params.joinToString(", ") { "${it.type.llvmName()} ${it.name}" })
            out.append(')')
            // A function with an attribute group names its group ID after the
            // parameter list: `define void @"f"() #0 {`. Each distinct attribute
            // list gets its own ID (`#0`, `#1`, …) and is emitted once after
            // the first function that uses it.
            var newGroupId: Int? = null
            if (fn.attributes.isNotEmpty()) {
                val existing = attrGroups[fn.attributes]
                val groupId = existing ?: attrGroups.size.also {
                    attrGroups[fn.attributes] = it
                    newGroupId = it
                }
                out.append(" #").append(groupId)
            }
            if (fn.section != null) {
                out.append(" section \"").append(fn.section).append('"')
            }
            out.append(" {\n")
            for (block in fn.blocks) {
                out.append(block.label).append(":\n")
                for (line in block.phis + block.instructions) {
                    for (part in line.split('\n')) out.append("  ").append(part).append('\n')
                }
                val terminator = block.terminator
                    ?: throw IllegalStateException("block ${block.label} has no terminator")
                out.append("  ").append(terminator).append('\n')
            }
            out.append("}\n")
            if (newGroupId != null) {
                out.append("attributes #").append(newGroupId).append(" = { ")
                out.append(fn.attributes.joinToString(" ") { formatAttribute(it) })
                out.append(" }\n")
            }
        }
        if (metadata.isNotEmpty()) {
            out.append('\n')
            for (line in metadata) out.append(line).append('\n')
        }
        return out.toString()
    }

    /** Standard LLVM enum attributes are bare keywords; key=value pairs stay verbatim; others are quoted. */
    private fun formatAttribute(attr: String): String =
        if (attr in KEYWORD_ATTRIBUTES || '=' in attr) attr else "\"$attr\""

    companion object {
        private val KEYWORD_ATTRIBUTES = setOf("alwaysinline", "noinline", "naked")
    }

    private fun requireFunction(): Function = open ?: throw IllegalStateException("no function is open")

    private fun emitCall(type: IrType, target: String, args: List<IrValue>, tail: Boolean = false): IrValue {
        val prefix = if (tail) "tail call" else "call"
        val text = "$prefix ${type.llvmName()} ${renderTarget(target)}(${renderArgs(args)})"
        return if (type == IrType.Void) instr(IrType.Void, text) else instr(type, text)
    }

    private fun terminate(text: String) {
        val block = requireFunction().current
        check(block.terminator == null) { "block ${block.label} already has a terminator" }
        block.terminator = text
    }

    private fun renderArgs(args: List<IrValue>): String =
        args.joinToString(", ") { "${it.type.llvmName()} ${it.name}" }

    /**
     * A target is `@name` or a function pointer `%ptr`. A name that is not a
     * plain identifier — a mangled name with dots, for instance — is quoted.
     */
    private fun renderTarget(target: String): String = when {
        target.startsWith("%") || target.startsWith("@") -> target
        else -> "@${quoteIfNeeded(target)}"
    }

    /**
     * LLVM accepts a bare symbol only when it starts with an ASCII letter,
     * `_`, `$` or `-` and continues with ASCII letters, digits, `_`, `$` or
     * `-`. A name outside that set — a mangled name with dots, for instance —
     * is quoted.
     */
    private fun quoteIfNeeded(name: String): String {
        if (name.length >= 2 && name.startsWith("\"") && name.endsWith("\"")) return name
        val plain = name.isNotEmpty() &&
            (isAsciiLetter(name[0]) || name[0] == '_' || name[0] == '$' || name[0] == '-') &&
            name.all { isAsciiLetterOrDigit(it) || it in "_$-" }
        return if (plain) name else "\"$name\""
    }

    private fun isAsciiLetter(c: Char): Boolean = c in 'A'..'Z' || c in 'a'..'z'

    private fun isAsciiLetterOrDigit(c: Char): Boolean = isAsciiLetter(c) || c in '0'..'9'
}
