package pl.qus.wolin.ir

/**
 * Fixed-address resident GUI syscall jump table (`$0930`) and hardware-register
 * marshalling stubs for the Wolin graphical OS (`--os-gui-kernel`).
 *
 * Emitted only when the kernel declares `wolin.gui.syscall_impl.__osGuiSyscallTable`,
 * so non-GUI OS kernels pay zero code or RAM overhead.
 *
 * Uses the same `$02B0-$02B5` register scratch as [OsSyscallRuntime] and
 * exchanges 8-byte `GuiEvent` payloads through `$02B8-$02BF`.
 */
object GuiSyscallRuntime {

    const val TRIGGER_SYMBOL = "wolin.gui.syscall_impl.__osGuiSyscallTable"

    private enum class Result { VOID, UBYTE, UWORD, BOOL }

    private data class Entry(val vector: Int, val name: String, val helper: String, val result: Result)

    private val ENTRIES = listOf(
        Entry(0x0930, "guiCreateWindow", "sysGuiCreateWindowImpl", Result.UBYTE),
        Entry(0x0933, "guiDestroyWindow", "sysGuiDestroyWindowImpl", Result.VOID),
        Entry(0x0936, "guiWaitEvent", "sysGuiWaitEventImpl", Result.BOOL),
        Entry(0x0939, "guiPollEvent", "sysGuiPollEventImpl", Result.BOOL),
        Entry(0x093c, "guiPostUserEvent", "sysGuiPostUserEventImpl", Result.BOOL),
        Entry(0x093f, "guiDraw", "sysGuiDrawImpl", Result.BOOL),
        Entry(0x0942, "guiSetMenu", "sysGuiSetMenuImpl", Result.BOOL),
        Entry(0x0945, "guiMeasureText", "sysGuiMeasureTextImpl", Result.UWORD),
        Entry(0x0948, "guiServerWait", "sysGuiServerWaitImpl", Result.UBYTE),
        Entry(0x094b, "guiServerPopInput", "sysGuiServerPopInputImpl", Result.BOOL),
        Entry(0x094e, "guiServerReply", "sysGuiServerReplyImpl", Result.VOID),
        Entry(0x0951, "guiServerPostApp", "sysGuiServerPostAppImpl", Result.BOOL),
        Entry(0x0954, "guiTaskInfo", "sysGuiTaskInfoImpl", Result.UWORD),
        Entry(0x0957, "guiMemInfo", "sysGuiMemInfoImpl", Result.UWORD),
        Entry(0x095a, "guiBatchLock", "sysGuiBatchLockImpl", Result.VOID),
        Entry(0x095d, "guiBatchUnlock", "sysGuiBatchUnlockImpl", Result.VOID),
        Entry(0x0960, "guiIec", "sysGuiIecImpl", Result.UWORD),
        Entry(0x0963, "guiInputCtrl", "sysGuiInputCtrlImpl", Result.BOOL),
    )

    private fun helperSymbol(name: String): String = "wolin.gui.syscall_impl.$name\$"

    /** Helper symbols that must be anchored in `@llvm.used`. */
    fun usedSymbols(): List<String> = ENTRIES.map { helperSymbol(it.helper) }

    fun emit(includeUsed: Boolean = false): String {
        val asmLines = mutableListOf(
            ".section .gui_syscalls,\"ax\",@progbits",
            ".globl __wolin_gui_syscalls",
            "__wolin_gui_syscalls:",
        )
        for (e in ENTRIES) {
            asmLines += "  jmp .Lgui_sys_${e.name}"
        }
        asmLines += ""
        asmLines += ".section .text.__wolin_gui_syscalls,\"ax\",@progbits"
        asmLines += ".globl \"wolin.gui.syscall_impl.__osGuiSyscallTable\""
        asmLines += "\"wolin.gui.syscall_impl.__osGuiSyscallTable\":"
        asmLines += "  rts"
        // Shared __rc0..__rc31 save/call/restore trampoline: caller pushes
        // (helper - 1) hi then lo on stack? Even simpler: store target in
        // $02C0/$02C1? No — use a 2-byte jump target on stack via RTS trick!
        // Caller sets A/X/Y in $02B0..$02B2, puts target lo/hi in A/X, jumps here.
        asmLines += ".Lgui_sys_enter:"
        asmLines += "  sta \$02c0"
        asmLines += "  stx \$02c1"
        asmLines += "  ldx #\$1f"
        asmLines += ".Lgui_sys_save:"
        asmLines += "  lda \$0002,x"
        asmLines += "  pha"
        asmLines += "  dex"
        asmLines += "  bpl .Lgui_sys_save"
        asmLines += "  jsr .Lgui_sys_indirect"
        asmLines += "  ldx #\$00"
        asmLines += ".Lgui_sys_restore:"
        asmLines += "  pla"
        asmLines += "  sta \$0002,x"
        asmLines += "  inx"
        asmLines += "  cpx #\$20"
        asmLines += "  bne .Lgui_sys_restore"
        asmLines += "  rts"
        asmLines += ".Lgui_sys_indirect:"
        asmLines += "  jmp (\$02c0)"
        for (e in ENTRIES) {
            asmLines += ""
            asmLines += ".Lgui_sys_${e.name}:"
            // Mask IRQs (SEI preserves A/X/Y) while shared $02B0-$02B5 /
            // $02C0-$02C1 scratch is live across __rc save/restore. Helpers
            // re-enable IRQs before blocking and mask them again before writing
            // return scratch; CLI below preserves A/X/Y and Carry.
            asmLines += "  sei"
            asmLines += "  sta \$02b0"
            asmLines += "  stx \$02b1"
            asmLines += "  sty \$02b2"
            asmLines += "  lda #<(\"${helperSymbol(e.helper)}\")"
            asmLines += "  ldx #>(\"${helperSymbol(e.helper)}\")"
            asmLines += "  jsr .Lgui_sys_enter"
            when (e.result) {
                Result.VOID -> {
                    asmLines += "  cli"
                    asmLines += "  rts"
                }
                Result.UBYTE, Result.UWORD -> {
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
