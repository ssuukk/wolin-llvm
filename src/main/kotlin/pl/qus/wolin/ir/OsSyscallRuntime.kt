package pl.qus.wolin.ir

/**
 * Fixed-address resident syscall jump table (`$0900`) and hardware-register
 * marshalling stubs for `wolin.os` Phase 2.
 *
 * Emitted only when the kernel declares `wolin.os.syscall_impl.__osSyscallTable`.
 * Each vector is a 3-byte `jmp` into a stub in `.text.__wolin_os_syscalls`.
 *
 * Hardware argument/result exchange uses the resident syscall scratch block
 * at `$02B0-$02B5`:
 *   $02B0  arg A       $02B3  result A
 *   $02B1  arg X       $02B4  result X
 *   $02B2  arg Y       $02B5  result carry (0 or 1)
 *
 * Stubs save A/X/Y, call a no-argument/no-return Wolin helper that reads and
 * writes the scratch block, then materialize the declared return register(s).
 */
object OsSyscallRuntime {

    const val TRIGGER_SYMBOL = "wolin.os.syscall_impl.__osSyscallTable"

    private enum class Result { VOID, UBYTE, UWORD, BOOL, AX_BOOL }

    private data class Entry(val vector: Int, val name: String, val helper: String, val result: Result)

    private val ENTRIES = listOf(
        Entry(0x0900, "yield", "sysYieldImpl", Result.VOID),
        Entry(0x0903, "sleep", "sysSleepImpl", Result.VOID),
        Entry(0x0906, "exit", "sysExitImpl", Result.VOID),
        Entry(0x0909, "ticks", "sysTicksImpl", Result.UWORD),
        Entry(0x090c, "currentTask", "sysCurrentTaskImpl", Result.UBYTE),
        Entry(0x090f, "spawnThread", "sysSpawnThreadImpl", Result.UBYTE),
        Entry(0x0912, "send", "sysSendImpl", Result.BOOL),
        Entry(0x0915, "recv", "sysRecvImpl", Result.AX_BOOL),
        Entry(0x0918, "semWait", "sysSemWaitImpl", Result.BOOL),
        Entry(0x091b, "semSignal", "sysSemSignalImpl", Result.VOID),
        // $091E reserved (former legacy KERNAL sysPrintCh) — keeps $0921/$0924 ABI fixed
        Entry(0x0921, "growMem", "sysGrowMemImpl", Result.BOOL),
        Entry(0x0924, "execReu", "sysExecReuImpl", Result.UBYTE),
    )

    private fun helperSymbol(name: String): String = "wolin.os.syscall_impl.$name\$"

    /** Helper symbols that must be anchored in `@llvm.used`. */
    fun usedSymbols(): List<String> = ENTRIES.map { helperSymbol(it.helper) }

    fun emit(includeUsed: Boolean = true): String {
        val asmLines = mutableListOf(
            ".section .kernel_syscalls,\"ax\",@progbits",
            ".globl __wolin_os_syscalls",
            "__wolin_os_syscalls:",
        )
        var curAddr = 0x0900
        for (e in ENTRIES) {
            while (curAddr < e.vector) {
                asmLines += "  rts"
                asmLines += "  nop"
                asmLines += "  nop"
                curAddr += 3
            }
            asmLines += "  jmp .Los_sys_${e.name}"
            curAddr += 3
        }
        asmLines += ""
        asmLines += ".section .text.__wolin_os_syscalls,\"ax\",@progbits"
        asmLines += ".globl \"wolin.os.syscall_impl.__osSyscallTable\""
        asmLines += "\"wolin.os.syscall_impl.__osSyscallTable\":"
        asmLines += "  rts"
        asmLines += ".Los_sys_enter:"
        asmLines += "  sta \$02c2"
        asmLines += "  stx \$02c3"
        asmLines += "  ldx #\$1f"
        asmLines += ".Los_sys_save:"
        asmLines += "  lda \$0002,x"
        asmLines += "  pha"
        asmLines += "  dex"
        asmLines += "  bpl .Los_sys_save"
        asmLines += "  jsr .Los_sys_indirect"
        asmLines += "  ldx #\$00"
        asmLines += ".Los_sys_restore:"
        asmLines += "  pla"
        asmLines += "  sta \$0002,x"
        asmLines += "  inx"
        asmLines += "  cpx #\$20"
        asmLines += "  bne .Los_sys_restore"
        asmLines += "  rts"
        asmLines += ".Los_sys_indirect:"
        asmLines += "  jmp (\$02c2)"
        for (e in ENTRIES) {
            asmLines += ""
            asmLines += ".Los_sys_${e.name}:"
            // Mask IRQs (SEI preserves A/X/Y) while shared $02B0-$02B5 /
            // $02C2-$02C3 scratch is live across __rc save/restore. Helpers
            // re-enable IRQs before blocking and mask them again before writing
            // return scratch; CLI below preserves A/X/Y and Carry.
            asmLines += "  sei"
            asmLines += "  sta \$02b0"
            asmLines += "  stx \$02b1"
            asmLines += "  sty \$02b2"
            asmLines += "  lda #<(\"${helperSymbol(e.helper)}\")"
            asmLines += "  ldx #>(\"${helperSymbol(e.helper)}\")"
            asmLines += "  jsr .Los_sys_enter"
            when (e.result) {
                Result.VOID -> {
                    asmLines += "  cli"
                    asmLines += "  rts"
                }
                Result.UBYTE -> {
                    asmLines += "  lda \$02b3"
                    asmLines += "  ldx \$02b4"
                    asmLines += "  cli"
                    asmLines += "  rts"
                }
                Result.UWORD -> {
                    asmLines += "  lda \$02b3"
                    asmLines += "  ldx \$02b4"
                    asmLines += "  cli"
                    asmLines += "  rts"
                }
                Result.BOOL -> {
                    asmLines += "  lda \$02b5"
                    asmLines += "  lsr a"
                    asmLines += "  cli"
                    asmLines += "  rts"
                }
                Result.AX_BOOL -> {
                    asmLines += "  lda \$02b5"
                    asmLines += "  lsr a"
                    asmLines += "  lda \$02b3"
                    asmLines += "  ldx \$02b4"
                    asmLines += "  cli"
                    asmLines += "  rts"
                }
            }
        }

        val moduleAsm = asmLines
            .filter { it.isNotEmpty() }
            .joinToString("\n") { line ->
                val escaped = line.replace("\\", "\\\\").replace("\"", "\\22")
                "module asm \"$escaped\""
            }

        val decls = ENTRIES.joinToString("\n") { e ->
            "declare void @\"${helperSymbol(e.helper)}\"()"
        }
        if (!includeUsed) return "$decls\n\n$moduleAsm"
        val usedList = ENTRIES.joinToString(",\n") { e ->
            "  ptr @\"${helperSymbol(e.helper)}\""
        }
        val used = """
            @llvm.used = appending global [${ENTRIES.size} x ptr] [
            $usedList
            ], section "llvm.metadata"
        """.trimIndent()

        return "$decls\n\n$used\n\n$moduleAsm"
    }
}
