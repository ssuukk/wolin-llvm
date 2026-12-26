package pl.qus.wolin.driver

import pl.qus.wolin.ir.InterpRuntime
import pl.qus.wolin.ir.IrBuilder
import pl.qus.wolin.ir.IrType
import pl.qus.wolin.ir.IrValue
import pl.qus.wolin.ir.GuiSyscallRuntime
import pl.qus.wolin.ir.OsSwitchRuntime
import pl.qus.wolin.ir.OsSyscallRuntime

/**
 * One input file, compiled.
 *
 * [mangledPrefix] is the package-file prefix, e.g. `game.demo`; the file's
 * functions are `@"<mangledPrefix>.<symbol>"`. [initFnName] is the file's
 * init function (`__wolin_init_file_<mangledPrefix>`) when the file has one,
 * null when it does not.
 */
data class CompiledFile(
    val sourceName: String,
    val mangledPrefix: String,
    val moduleIr: String,
    val initFnName: String?,
    /** Interpolation helpers the file's module calls. */
    val usedInterpHelpers: Set<String> = emptySet(),
    /** Whether the file formats a float in a template. */
    val usesFloatInterp: Boolean = false,
    /** The symbols the file's external functions are declared under. */
    val externalSymbols: Set<String> = emptySet(),
)

/**
 * Emits the driver module.
 *
 * It defines only `main` — no wrapper functions. `main` calls each file's
 * init function ([CompiledFile.initFnName]) in the order the files were
 * given, only where it is non-null, then calls the user's `main`
 * (`@"<mangledPrefix>.main"`). When no file declares `main`, `main` performs
 * the init calls (if any) and returns immediately.
 *
 * The called functions live in the file modules, so the driver also declares
 * each of them; without the declarations the module is invalid IR on its
 * own. The files' init functions must be visible to this module at LTO link
 * time; their linkage is the emitter's concern.
 */
/** Metadata for emitting a `--os-gui-lib` (`WL1`) header + JMP export table. */
data class WlibEmitSpec(
    val slot: Int,
    val name8: String,
    val exports: List<String>,
)

class DriverModule(private val b: IrBuilder) {
    fun emit(
        files: List<CompiledFile>,
        osGuiDrv: Boolean = false,
        wlibSpec: WlibEmitSpec? = null,
        osGuiProc: Boolean = false,
    ): String {
        if (osGuiDrv) {
            return emitGuiDriver(files)
        }
        if (wlibSpec != null) {
            return emitGuiLib(wlibSpec)
        }
        if (osGuiProc) {
            // `--os-gui-proc` links with `-nostartfiles`: osLoadProcessFromReu
            // already initializes `.zp.data`, zeroes `.zp.bss`/`.bss`/`.noinit`,
            // sets `__rs0 = $D000`, and pushes `osTaskExit - 1` onto the hardware
            // stack. Placing `__wproc_start` in `.init.100` locates it at `_start`
            // ($6010); returning via `RTS` cleanly invokes `osTaskExit()`.
            b.startFunction("__wproc_start", IrType.Void, section = ".init.100")
        } else {
            b.startFunction("main", IrType.I32)
        }
        for (file in files) {
            val init = file.initFnName ?: continue
            b.callVoid(init, emptyList())
        }
        val mains = files.filter { declaresMain(it) }
        check(mains.size <= 1) { "main must be defined in exactly one place" }
        val userMain = mains.firstOrNull()
        userMain?.let { b.callVoid("${it.mangledPrefix}.main", emptyList()) }
        if (osGuiProc) {
            b.ret(null)
        } else {
            b.ret(IrValue("0", IrType.I32))
        }
        b.endFunction()

        val declares = files.mapNotNull { it.initFnName }.map { "declare void ${quoted(it)}()" } +
            (userMain?.let { "declare void ${quoted("${it.mangledPrefix}.main")}()" } ?: "")
        val runtime = InterpRuntime.emit(
            used = files.flatMap { it.usedInterpHelpers }.toSet(),
            includeFloat = files.any { it.usesFloatInterp },
        )
        val externals = files.flatMap { it.externalSymbols }.toSet()
        val declaredLinkerSyms = mutableSetOf<String>()
        fun linkerSymGetter(wolinSym: String, linkerSym: String): String {
            val decl = if (declaredLinkerSyms.add(linkerSym)) "@$linkerSym = external global i8\n" else ""
            return """
                ${decl}define i16 @"$wolinSym"() {
                entry:
                  %p = ptrtoint ptr @$linkerSym to i16
                  ret i16 %p
                }
            """.trimIndent()
        }
        val linkerIntrinsics = buildList {
            if ("wolin.heap.__heapStart" in externals) {
                add(linkerSymGetter("wolin.heap.__heapStart", "__heap_start"))
            }
            if ("wolin.heap.__stackBase" in externals) {
                add(linkerSymGetter("wolin.heap.__stackBase", "__stack"))
            }
            if ("wolin.os.kernel.__zpNoinitStart" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__zpNoinitStart", "__zp_noinit_start"))
            }
            if ("wolin.os.kernel.__zpNoinitSize" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__zpNoinitSize", "__zp_noinit_size"))
            }
            if ("wolin.os.kernel.__noinitStart" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__noinitStart", "__noinit_start"))
            }
            if ("wolin.os.kernel.__noinitSize" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__noinitSize", "__noinit_size"))
            }
            if ("wolin.os.kernel.__osStackTop" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__osStackTop", "__stack"))
            }
            if ("wolin.os.kernel.__osProcZpStart" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__osProcZpStart", "__os_proc_zp_start"))
            }
            if ("wolin.os.kernel.__osProcZpSize" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__osProcZpSize", "__os_proc_zp_size"))
            }
            if ("wolin.os.kernel.__osProcWindowBase" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__osProcWindowBase", "__os_proc_window_base"))
            }
            if ("wolin.os.kernel.__osProcWindowEnd" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__osProcWindowEnd", "__os_proc_window_end"))
            }
            if ("wolin.os.kernel.__osProcMinBank" in externals) {
                add(linkerSymGetter("wolin.os.kernel.__osProcMinBank", "__os_proc_min_bank"))
            }
            if ("wolin.gui.overlay.__ovlWinBase" in externals) {
                add(linkerSymGetter("wolin.gui.overlay.__ovlWinBase", "__ovl_win_base"))
            }
            if ("wolin.gui.overlay.__ovlReuOff" in externals || "wolin.gui.overlay.__ovlSize" in externals) {
                val offWords = (0..7).joinToString(", ") { "__ovl${it}_reu_off" }
                val szWords = (0..7).joinToString(", ") { "__ovl${it}_size" }
                add(
                    """
                    module asm ".section .rodata.__wolin_ovl_tbl,\22a\22,@progbits"
                    module asm ".globl __wolin_ovl_off_tbl"
                    module asm "__wolin_ovl_off_tbl:"
                    module asm "  .word $offWords"
                    module asm ".globl __wolin_ovl_size_tbl"
                    module asm "__wolin_ovl_size_tbl:"
                    module asm "  .word $szWords"
                    @__wolin_ovl_off_tbl = external constant [8 x i16]
                    @__wolin_ovl_size_tbl = external constant [8 x i16]
                    define i16 @"wolin.gui.overlay.__ovlReuOff"(i8 %id) {
                    entry:
                      %idx = zext i8 %id to i16
                      %p = getelementptr [8 x i16], ptr @__wolin_ovl_off_tbl, i16 0, i16 %idx
                      %v = load i16, ptr %p
                      ret i16 %v
                    }
                    define i16 @"wolin.gui.overlay.__ovlSize"(i8 %id) {
                    entry:
                      %idx = zext i8 %id to i16
                      %p = getelementptr [8 x i16], ptr @__wolin_ovl_size_tbl, i16 0, i16 %idx
                      %v = load i16, ptr %p
                      ret i16 %v
                    }
                    """.trimIndent(),
                )
            }
        }.joinToString("\n\n")
        val hasOsSwitch = OsSwitchRuntime.TRIGGER_SYMBOL in externals
        val hasOsSyscalls = OsSyscallRuntime.TRIGGER_SYMBOL in externals
        val hasGuiSyscalls = GuiSyscallRuntime.TRIGGER_SYMBOL in externals
        val extraUsed = buildList {
            if (osGuiProc) add("__wproc_start")
            if (hasOsSyscalls) addAll(OsSyscallRuntime.usedSymbols())
            if (hasGuiSyscalls) addAll(GuiSyscallRuntime.usedSymbols())
        }
        val osSwitchRuntime = if (hasOsSwitch) {
            OsSwitchRuntime.emit(extraUsed)
        } else {
            ""
        }
        val osSyscallRuntime = if (hasOsSyscalls) {
            OsSyscallRuntime.emit(includeUsed = false)
        } else {
            ""
        }
        val guiSyscallRuntime = if (hasGuiSyscalls) {
            GuiSyscallRuntime.emit(includeUsed = false)
        } else {
            ""
        }
        val combinedSyscallUsed = if (!hasOsSwitch && extraUsed.isNotEmpty()) {
            val usedList = extraUsed.joinToString(",\n") { "  ptr @\"$it\"" }
            "@llvm.used = appending global [${extraUsed.size} x ptr] [\n$usedList\n], section \"llvm.metadata\""
        } else {
            ""
        }
        val body = listOf(
            runtime, linkerIntrinsics, osSwitchRuntime, osSyscallRuntime, guiSyscallRuntime,
            combinedSyscallUsed, declares.joinToString("\n"), b.render(),
        )
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
        return "target triple = \"mos-c64\"\n\n" + body
    }

    /** Emits the WMD1 driver entry module (no `main`, fixed `.wmd_header` jump table). */
    private fun emitGuiDriver(files: List<CompiledFile>): String {
        val initTarget = files.firstOrNull { declaresFunction(it, "drvInit\$") }
            ?: error("--os-gui-drv requires a top-level `fun drvInit()`")
        val pollTarget = files.firstOrNull { declaresFunction(it, "drvPoll\$") }
            ?: error("--os-gui-drv requires a top-level `fun drvPoll()`")
        val metaTarget = files.firstOrNull { declaresGlobal(it, "drvMeta") }
            ?: error("--os-gui-drv requires `@section(\".wmd_meta\") const val drvMeta: ubyte[10]`")

        val initFnSym = "${initTarget.mangledPrefix}.drvInit\$"
        val pollFnSym = "${pollTarget.mangledPrefix}.drvPoll\$"
        val metaSym = "${metaTarget.mangledPrefix}.drvMeta"

        b.startFunction("__wmd_init", IrType.Void)
        for (file in files) {
            val init = file.initFnName ?: continue
            b.callVoid(init, emptyList())
        }
        b.callVoid(initFnSym, emptyList())
        b.ret(null)
        b.endFunction()

        val declares = buildList {
            for (file in files) {
                file.initFnName?.let { add("declare void ${quoted(it)}()") }
            }
            add("declare void ${quoted(initFnSym)}()")
            add("declare void ${quoted(pollFnSym)}()")
            add("@\"$metaSym\" = external constant [10 x i8]")
        }
        val used = """
            @llvm.used = appending global [3 x ptr] [
              ptr @__wmd_init,
              ptr @"$pollFnSym",
              ptr @"$metaSym"
            ], section "llvm.metadata"
        """.trimIndent()
        val asmLines = listOf(
            ".section .wmd_header,\"ax\",@progbits",
            ".globl _start",
            "_start:",
            "  jmp __wmd_init",
            "  jmp \"$pollFnSym\"",
        )
        val moduleAsm = asmLines.joinToString("\n") { line ->
            val escaped = line.replace("\\", "\\\\").replace("\"", "\\22")
            "module asm \"$escaped\""
        }
        val body = listOf(declares.joinToString("\n"), used, moduleAsm, b.render())
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
        return "target triple = \"mos-c64\"\n\n" + body
    }

    /** Emits the WL1 shared library metadata + JMP export table (no `main`). */
    private fun emitGuiLib(spec: WlibEmitSpec): String {
        require(spec.slot in 0..7) { "WLIB slot must be 0..7, got ${spec.slot}" }
        require(spec.exports.isNotEmpty()) { "WLIB must export at least one function or method" }
        require(spec.exports.size <= 255) { "WLIB supports at most 255 exports, got ${spec.exports.size}" }
        val padded = spec.name8.uppercase().padEnd(8, ' ').take(8)
        val nameBytes = padded.map { it.code and 0x7f }.joinToString(", ")

        val declares = spec.exports.map { "declare void ${quoted(it)}()" }
        val usedEntries = spec.exports.joinToString(",\n") { "  ptr ${quoted(it)}" }
        val used = """
            @llvm.used = appending global [${spec.exports.size} x ptr] [
            $usedEntries
            ], section "llvm.metadata"
        """.trimIndent()

        val asmLines = mutableListOf(
            ".section .wlib_slot,\"a\",@progbits",
            "  .byte ${spec.slot}",
            ".section .wlib_meta,\"a\",@progbits",
            "  .byte ${spec.exports.size}, $nameBytes",
            ".section .wlib_vectors,\"ax\",@progbits",
            ".globl _start",
            "_start:",
        )
        for (sym in spec.exports) {
            asmLines += "  jmp \"$sym\""
        }
        val moduleAsm = asmLines.joinToString("\n") { line ->
            val escaped = line.replace("\\", "\\\\").replace("\"", "\\22")
            "module asm \"$escaped\""
        }
        val body = listOf(declares.joinToString("\n"), used, moduleAsm)
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
        return "target triple = \"mos-c64\"\n\n" + body
    }

    /** Whether [file]'s module defines a user `main` under the mangled prefix. */
    private fun declaresMain(file: CompiledFile): Boolean =
        file.moduleIr.lineSequence().any {
            it.startsWith("define ") && it.contains("\"${file.mangledPrefix}.main\"")
        }

    private fun declaresFunction(file: CompiledFile, suffix: String): Boolean =
        file.moduleIr.lineSequence().any {
            it.startsWith("define ") && it.contains("\"${file.mangledPrefix}.$suffix\"")
        }

    private fun declaresGlobal(file: CompiledFile, name: String): Boolean =
        file.moduleIr.lineSequence().any {
            it.startsWith("@\"${file.mangledPrefix}.$name\" = ")
        }

    /**
     * The `@name` or `@"name"` spelling of a function target, mirroring the
     * quoting rule the IR builder applies when rendering targets.
     */
    private fun quoted(name: String): String {
        val plain = name.isNotEmpty() &&
            (isAsciiLetter(name[0]) || name[0] == '_' || name[0] == '$' || name[0] == '-') &&
            name.all { isAsciiLetterOrDigit(it) || it in "_$-" }
        return if (plain) "@$name" else "@\"$name\""
    }

    private fun isAsciiLetter(c: Char) = c in 'A'..'Z' || c in 'a'..'z'
    private fun isAsciiLetterOrDigit(c: Char) = isAsciiLetter(c) || c in '0'..'9'
}
