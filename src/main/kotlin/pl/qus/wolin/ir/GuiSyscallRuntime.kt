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
        // $0966: zero-spill .wlib call dispatcher (inline .byte slot; .word vecAddr)
        asmLines += "  jmp .Lgui_sys_guiLibCall"
        asmLines += ""
        asmLines += ".section .text.__wolin_gui_syscalls,\"ax\",@progbits"
        asmLines += ".globl \"wolin.gui.syscall_impl.__osGuiSyscallTable\""
        asmLines += "\"wolin.gui.syscall_impl.__osGuiSyscallTable\":"
        asmLines += "  rts"
        asmLines += ".Lgui_helper_tbl:"
        for (e in ENTRIES) {
            asmLines += "  .word \"${helperSymbol(e.helper)}\""
        }
        // Shared __rc0..__rc31 save/call/restore dispatchers.
        // Caller holds SEI, has saved Y in $02B2, and passes (index * 2) in Y.
        asmLines += ".Lgui_call_void:"
        asmLines += "  jsr .Lgui_call_common"
        asmLines += "  cli"
        asmLines += "  rts"
        asmLines += ".Lgui_call_word:"
        asmLines += "  jsr .Lgui_call_common"
        asmLines += "  lda \$02b3"
        asmLines += "  ldx \$02b4"
        asmLines += "  cli"
        asmLines += "  rts"
        asmLines += ".Lgui_call_bool:"
        asmLines += "  jsr .Lgui_call_common"
        asmLines += "  lda \$02b5"
        asmLines += "  lsr a"
        asmLines += "  cli"
        asmLines += "  rts"
        asmLines += ".Lgui_call_common:"
        asmLines += "  sta \$02b0"
        asmLines += "  stx \$02b1"
        asmLines += "  lda .Lgui_helper_tbl,y"
        asmLines += "  sta \$02c0"
        asmLines += "  lda .Lgui_helper_tbl+1,y"
        asmLines += "  sta \$02c1"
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
        ENTRIES.forEachIndexed { idx, e ->
            val target = when (e.result) {
                Result.VOID -> ".Lgui_call_void"
                Result.UBYTE, Result.UWORD -> ".Lgui_call_word"
                Result.BOOL -> ".Lgui_call_bool"
            }
            asmLines += ".Lgui_sys_${e.name}:"
            asmLines += "  sei"
            asmLines += "  sty \$02b2"
            asmLines += "  ldy #${idx * 2}"
            asmLines += "  jmp $target"
        }

        // Zero-spill .wlib dispatcher ($0966): called via 6-byte app stub:
        //   jsr $0966 ; .byte slot ; .word vecAddr
        // Preserves A, X, Y, P, and ALL __rc0..__rc31 across slot switch + return!
        // Uses page-2 scratch $027A-$027D and ZP $fb/$fc strictly under SEI.
        asmLines += ""
        asmLines += ".Lgui_sys_guiLibCall:"
        asmLines += "  php"
        asmLines += "  sei"
        asmLines += "  sta \$027a"
        asmLines += "  stx \$027b"
        asmLines += "  sty \$027c"
        asmLines += "  pla"
        asmLines += "  sta \$027d"
        asmLines += "  pla"
        asmLines += "  sta \$fb"
        asmLines += "  pla"
        asmLines += "  sta \$fc"
        asmLines += "  ldy #\$01"
        asmLines += "  lda (\$fb),y"
        asmLines += "  ldx \"wolin.os.kernel.osCurTask\""
        asmLines += "  ldy \$0261,x"
        asmLines += "  sta \$0261,x"
        asmLines += "  cmp \$0260"
        asmLines += "  beq .Lgui_lib_call_mapped"
        asmLines += "  tya"
        asmLines += "  pha"
        asmLines += "  ldy #\$01"
        asmLines += "  lda (\$fb),y"
        asmLines += "  jsr __wolin_wlib_fetch"
        asmLines += "  jmp .Lgui_lib_call_go"
        asmLines += ".Lgui_lib_call_mapped:"
        asmLines += "  tya"
        asmLines += "  pha"
        asmLines += ".Lgui_lib_call_go:"
        asmLines += "  lda #>(.Lgui_lib_call_ret - 1)"
        asmLines += "  pha"
        asmLines += "  lda #<(.Lgui_lib_call_ret - 1)"
        asmLines += "  pha"
        asmLines += "  ldy #\$03"
        asmLines += "  lda (\$fb),y"
        asmLines += "  pha"
        asmLines += "  dey"
        asmLines += "  lda (\$fb),y"
        asmLines += "  pha"
        asmLines += "  lda \$027d"
        asmLines += "  pha"
        asmLines += "  lda \$027a"
        asmLines += "  ldx \$027b"
        asmLines += "  ldy \$027c"
        asmLines += "  rti"
        asmLines += ".Lgui_lib_call_ret:"
        asmLines += "  php"
        asmLines += "  sei"
        asmLines += "  sta \$027a"
        asmLines += "  stx \$027b"
        asmLines += "  sty \$027c"
        asmLines += "  pla"
        asmLines += "  sta \$027d"
        asmLines += "  pla"
        asmLines += "  ldx \"wolin.os.kernel.osCurTask\""
        asmLines += "  sta \$0261,x"
        asmLines += "  cmp #\$ff"
        asmLines += "  beq .Lgui_lib_call_ret_done"
        asmLines += "  cmp \$0260"
        asmLines += "  beq .Lgui_lib_call_ret_done"
        asmLines += "  jsr __wolin_wlib_fetch"
        asmLines += ".Lgui_lib_call_ret_done:"
        asmLines += "  lda \$027d"
        asmLines += "  pha"
        asmLines += "  lda \$027a"
        asmLines += "  ldx \$027b"
        asmLines += "  ldy \$027c"
        asmLines += "  plp"
        asmLines += "  rts"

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
