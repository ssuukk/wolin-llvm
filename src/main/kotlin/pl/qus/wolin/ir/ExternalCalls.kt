package pl.qus.wolin.ir

import pl.qus.wolin.sema.TypeKind

/**
 * Emits ROM calls as `jsr` inline asm with full hardware register, flag,
 * and memory clobber tracking.
 *
 * Every fixed-address routine may trash `A`, `X`, `Y`, `C`, `V`, and `memory`.
 * Because LLVM forbids naming an input register in the `~{...}` clobber list,
 * any register used as an input is tied to an output slot (`=r` + input
 * index) alongside any return register(s) and `out` parameters, while remaining
 * unused hardware registers plus `~{c},~{v},~{memory}` appear in the clobber list.
 *
 * Return registers (`ubyte^CPU.A/X/Y`, `uword^CPU.AX/XY`), processor flags
 * (`CPU.C/N/Z/V`), and `out` parameters are captured atomically inside the
 * same `asm sideeffect` block so LLVM cannot schedule instructions between
 * `jsr` and reading the result, even when the wrapper function is inlined
 * under `-O2`/`-flto`.
 */
class ExternalCalls {

    /** One `out` parameter capture requirement (`reg` like `"CPU.Y"` or `"CPU.C"`). */
    data class OutParamSpec(val reg: String, val kind: TypeKind)

    /** Results produced by [emitCallWithOuts]: optional return value and one value per `out` parameter. */
    data class CallResult(val returnValue: IrValue?, val outValues: List<IrValue>)

    /**
     * Emits the ROM call at [target] with [args] (`(value, "CPU.A"|"CPU.X"|"CPU.Y")`),
     * optionally returning the captured result for [retKind] / [resultRegister].
     */
    fun emitCall(
        b: IrBuilder,
        target: Int,
        args: List<Pair<IrValue, String>>,
        retKind: TypeKind? = null,
        resultRegister: String? = null,
    ): IrValue? = emitCallWithOuts(b, target, args, retKind, resultRegister).returnValue

    /**
     * Emits the ROM call at [target] with single-register [args], optional
     * return value ([retKind]/[resultRegister]), optional [outParams],
     * optional [preInsn] (`"sec"` or `"clc"` placed immediately before `jsr`),
     * and optional [pScratchSlot] (`alloca i8` for the 3-reg + flag edge case).
     */
    fun emitCallWithOuts(
        b: IrBuilder,
        target: Int,
        args: List<Pair<IrValue, String>>,
        retKind: TypeKind? = null,
        resultRegister: String? = null,
        outParams: List<OutParamSpec> = emptyList(),
        preInsn: String? = null,
        pScratchSlot: IrValue? = null,
    ): CallResult {
        val hex = target.toString(16).padStart(4, '0')
        val wantedRegs = linkedSetOf<String>()
        val flagOutputs = mutableListOf<String>()

        fun registerWanted(kind: TypeKind?, reg: String?) {
            when (kind) {
                TypeKind.BOOL -> flagOutputs += reg ?: "CPU.C"
                TypeKind.UBYTE -> wantedRegs += reg!!.constraintChar()
                TypeKind.UWORD -> when (reg) {
                    "CPU.AX" -> { wantedRegs += "a"; wantedRegs += "x" }
                    "CPU.XY" -> { wantedRegs += "x"; wantedRegs += "y" }
                    else -> throw error("No accessor for register pair $reg")
                }
                null, TypeKind.UNIT -> Unit
                else -> throw error("Unsupported fixed-address return kind: $kind")
            }
        }

        registerWanted(retKind, resultRegister)
        outParams.forEach { registerWanted(it.kind, it.reg) }

        val needsFlags = flagOutputs.isNotEmpty()
        val singleFlagOnly = needsFlags && wantedRegs.isEmpty() && flagOutputs.size == 1
        val freeFlagReg = if (needsFlags) HARDWARE_REGS.firstOrNull { it !in wantedRegs } else null
        val useScratchFlagSlot = needsFlags && freeFlagReg == null

        val outputRegs = mutableListOf<String>()
        outputRegs += wantedRegs
        if (needsFlags && freeFlagReg != null) {
            outputRegs += freeFlagReg
        }
        for ((_, reg) in args) {
            val c = reg.constraintChar()
            if (c !in outputRegs) outputRegs += c
        }

        val inputConstraints = args.map { (_, reg) ->
            outputRegs.indexOf(reg.constraintChar()).toString()
        } + if (useScratchFlagSlot) listOf("r") else emptyList()

        val clobbers = HARDWARE_REGS
            .filter { it !in outputRegs }
            .map { "~{$it}" } + listOf("~{c}", "~{v}", "~{memory}")
        val constraints = (outputRegs.map { "=$it" } + inputConstraints + clobbers).joinToString(",")
        val operandParts = args.map { "${it.first.type.llvmName()} ${it.first.name}" } +
            if (useScratchFlagSlot) {
                val slot = pScratchSlot ?: error("pScratchSlot required when all 3 registers and flags are captured")
                listOf("ptr ${slot.name}")
            } else {
                emptyList()
            }
        val operands = operandParts.joinToString(", ")

        val insns = mutableListOf<String>()
        if (preInsn != null) insns += preInsn
        insns += "jsr \$\$${hex}"
        if (needsFlags) {
            if (singleFlagOnly) {
                val mask = CpuAccessors.flagMask(flagOutputs.single())
                insns += listOf("php", "pla", "and #$mask")
            } else {
                when (freeFlagReg) {
                    "a" -> insns += listOf("php", "pla")
                    "x" -> insns += listOf("pha", "php", "pla", "tax", "pla")
                    "y" -> insns += listOf("pha", "php", "pla", "tay", "pla")
                    null -> {
                        val opIdx = outputRegs.size + args.size
                        insns += listOf(
                            "php", "pha", "tya", "pha", "txa", "pha",
                            "tsx", "lda \$\$0104,x", "ldy #0", "sta (\$$opIdx),y",
                            "pla", "tax", "pla", "tay", "pla", "pla",
                        )
                    }
                    else -> throw error("Unexpected flag reg $freeFlagReg")
                }
            }
        }

        val template = insns.joinToString("\\0A")
        val asmRetType = when (outputRegs.size) {
            0 -> IrType.Void
            1 -> IrType.I8
            else -> IrType.Struct(List(outputRegs.size) { IrType.I8 })
        }
        val raw = b.instr(
            asmRetType,
            "call ${asmRetType.llvmName()} asm sideeffect \"$template\", \"$constraints\"($operands)",
        )

        fun field(index: Int): IrValue = if (asmRetType is IrType.Struct) {
            b.instr(IrType.I8, "extractvalue ${asmRetType.llvmName()} ${raw.name}, $index")
        } else {
            raw
        }

        var capturedP: IrValue? = null
        if (needsFlags && !singleFlagOnly) {
            capturedP = if (freeFlagReg != null) {
                field(outputRegs.indexOf(freeFlagReg))
            } else {
                b.instr(IrType.I8, "load i8, ptr ${pScratchSlot!!.name}")
            }
        }

        fun extractOutput(kind: TypeKind?, reg: String?): IrValue? = when (kind) {
            null, TypeKind.UNIT -> null
            TypeKind.UBYTE -> field(outputRegs.indexOf(reg!!.constraintChar()))
            TypeKind.BOOL -> {
                val flagName = reg ?: "CPU.C"
                if (singleFlagOnly) {
                    val bit = field(outputRegs.indexOf(freeFlagReg!!))
                    b.instr(IrType.I1, "icmp ne i8 ${bit.name}, 0")
                } else {
                    val mask = CpuAccessors.flagMask(flagName)
                    val masked = b.instr(IrType.I8, "and i8 ${capturedP!!.name}, $mask")
                    b.instr(IrType.I1, "icmp ne i8 ${masked.name}, 0")
                }
            }
            TypeKind.UWORD -> {
                val (loReg, hiReg) = when (reg) {
                    "CPU.AX" -> "a" to "x"
                    "CPU.XY" -> "x" to "y"
                    else -> throw error("No accessor for register pair $reg")
                }
                val lo = field(outputRegs.indexOf(loReg))
                val hi = field(outputRegs.indexOf(hiReg))
                val loWide = b.instr(IrType.I16, "zext i8 ${lo.name} to i16")
                val hiWide = b.instr(IrType.I16, "zext i8 ${hi.name} to i16")
                val shifted = b.instr(IrType.I16, "shl i16 ${hiWide.name}, 8")
                b.instr(IrType.I16, "or i16 ${shifted.name}, ${loWide.name}")
            }
            else -> throw error("Unsupported fixed-address return kind: $kind")
        }

        val retVal = extractOutput(retKind, resultRegister)
        val outVals = outParams.map { extractOutput(it.kind, it.reg)!! }
        return CallResult(retVal, outVals)
    }

    private companion object {
        val HARDWARE_REGS = listOf("a", "x", "y")
    }
}
