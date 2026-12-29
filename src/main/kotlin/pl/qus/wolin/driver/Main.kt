@file:OptIn(ExperimentalPathApi::class)

package pl.qus.wolin.driver

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.ast.Visibility
import pl.qus.wolin.ir.IrBuilder
import pl.qus.wolin.ir.ModuleEmitter
import pl.qus.wolin.ir.WlibImport
import pl.qus.wolin.sema.SemaException
import pl.qus.wolin.sema.TypeKind
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.system.exitProcess

private const val USAGE = """
wolinc [options] <file.kt>...
  -o, --output <file>     output .prg (default: first input's name)
  -d, --debug             keep intermediate .ll files
  -e, --emit-ir           write .ll and stop
  -S, --sdk <dir>         llvm-mos SDK path (overrides discovery)
      --target <name>     c64 (default)
      --keep-ir           keep the .ll next to the .prg
      --hires             link with the hi-res memory map
      --all-ram           link with the all-RAM memory map (${'$'}0801-${'$'}FFFF)
      --os                link with the REU multitasking OS memory map (enables --stack-interp)
      --os-gui-kernel     link with the no-KERNAL hires GUI OS microkernel map (${'$'}0801-${'$'}5CFF)
      --os-gui-proc       link a GUI OS process/server image (.wproc) at ${'$'}6000
      --os-gui-drv        link a 768-byte resident GUI mouse driver (WMD1) at ${'$'}5D00
      --os-gui-lib <0..7> link an 8 KiB shared library (.wlib / WL1) at ${'$'}A000 for REU slot 0..7
      --wlib-export <f>   restrict --os-gui-lib exports to functions/methods from <f> (repeatable)
      --wlib <file>       import shared library exports (.wlib.exports) into a --os-gui-proc app
      --stack-interp      allocate string interpolation buffers on the soft stack
      --file-section <file>=<section>
                          place functions from <file> in <section> unless annotated
      --size-report       print section sizes, headroom, and top symbols after linking
  -T, --linker-script <f> use a custom linker script
      --rust-archive <f>  link a Rust archive into the program (repeatable)
      --rust-map <file>   symbol map: '<wolin symbol> = <rust symbol>' per line
"""

private data class Options(
    val inputs: List<Path>,
    val output: Path?,
    val debug: Boolean,
    val emitIr: Boolean,
    val sdk: String?,
    val target: String,
    val keepIr: Boolean,
    /** Rust archives linked into the program. */
    val rustArchives: List<Path> = emptyList(),
    /** The symbol map tying Wolin external functions to Rust symbols. */
    val rustMap: Path? = null,
    /** Link with the hi-res memory map. */
    val hires: Boolean = false,
    /** Link with the all-RAM memory map. */
    val allRam: Boolean = false,
    /** Link with the REU multitasking OS memory map (and reentrant stack interpolation). */
    val os: Boolean = false,
    /** Link with the no-KERNAL hires GUI OS kernel map ($0801-$5CFF). */
    val osGuiKernel: Boolean = false,
    /** Link a GUI OS process image (.wproc) at $6000. */
    val osGuiProc: Boolean = false,
    /** Link a 768-byte resident GUI mouse driver (WMD1) at $5D00-$5FFF. */
    val osGuiDrv: Boolean = false,
    /** Link an 8 KiB shared library (.wlib / WL1) at $A000 for REU slot 0..7. */
    val osGuiLibSlot: Int? = null,
    /** Optional source-file filter for --os-gui-lib exports (empty = all non-syscalls.kt files). */
    val wlibExportFiles: List<String> = emptyList(),
    /** Shared library `.exports` files imported by a `--os-gui-proc` app. */
    val wlibFiles: List<Path> = emptyList(),
    /** Allocate string interpolation buffers on the soft stack instead of static .bss. */
    val stackInterp: Boolean = false,
    /** Custom linker script path. */
    val linkerScript: Path? = null,
    /** Default linker section for functions from a given source file. */
    val fileSections: Map<String, String> = emptyMap(),
    /** Print section/symbol size report to stdout after linking. */
    val sizeReport: Boolean = false,
)

/**
 * wolinc: the Wolin → C64 toolchain driver.
 *
 * For each input file: read, parse, build the AST, type-check, emit one IR
 * module under the mangled package-file prefix. Then emit the driver module,
 * write each module's `.ll`, validate each, and link the `.prg`.
 */
fun main(args: Array<String>) {
    exitProcess(runCli(args.asList()))
}

/**
 * The CLI's work, callable in-process: it returns the exit code instead of
 * calling [System.exit], so a test can drive it without killing the test
 * JVM.
 */
fun runCli(args: List<String>): Int {
    val opts = parseArgs(args) ?: run {
        System.err.println(USAGE)
        return 1
    }
    return run(opts)
}

private fun parseArgs(args: List<String>): Options? {
    val inputs = mutableListOf<Path>()
    val rustArchives = mutableListOf<Path>()
    var output: Path? = null
    var debug = false
    var emitIr = false
    var sdk: String? = null
    var target = "c64"
    var keepIr = false
    var hires = false
    var allRam = false
    var os = false
    var osGuiKernel = false
    var osGuiProc = false
    var osGuiDrv = false
    var osGuiLibSlot: Int? = null
    val wlibExportFiles = mutableListOf<String>()
    val wlibFiles = mutableListOf<Path>()
    var stackInterp = false
    var linkerScript: Path? = null
    var rustMap: Path? = null
    val fileSections = mutableMapOf<String, String>()
    var sizeReport = false
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        when (arg) {
            "-o", "--output" -> { if (i + 1 >= args.size) return null; i++; output = Path.of(args[i]) }
            "-d", "--debug" -> debug = true
            "-e", "--emit-ir" -> emitIr = true
            "-S", "--sdk" -> { if (i + 1 >= args.size) return null; i++; sdk = args[i] }
            "--target" -> { if (i + 1 >= args.size) return null; i++; target = args[i] }
            "--keep-ir" -> keepIr = true
            "--hires" -> hires = true
            "--all-ram" -> allRam = true
            "--os" -> os = true
            "--os-gui-kernel" -> osGuiKernel = true
            "--os-gui-proc" -> osGuiProc = true
            "--os-gui-drv" -> osGuiDrv = true
            "--os-gui-lib" -> {
                if (i + 1 >= args.size) return null
                i++
                val slot = args[i].toIntOrNull() ?: return null
                if (slot !in 0..7) return null
                osGuiLibSlot = slot
            }
            "--wlib-export" -> {
                if (i + 1 >= args.size) return null
                i++
                wlibExportFiles.add(args[i])
            }
            "--wlib" -> {
                if (i + 1 >= args.size) return null
                i++
                wlibFiles.add(Path.of(args[i]))
            }
            "--stack-interp" -> stackInterp = true
            "-T", "--linker-script" -> { if (i + 1 >= args.size) return null; i++; linkerScript = Path.of(args[i]) }
            "--rust-archive" -> {
                if (i + 1 >= args.size) return null
                i++
                rustArchives.add(Path.of(args[i]))
            }
            "--rust-map" -> { if (i + 1 >= args.size) return null; i++; rustMap = Path.of(args[i]) }
            "--file-section" -> {
                if (i + 1 >= args.size) return null
                i++
                val spec = args[i]
                val eq = spec.lastIndexOf('=')
                if (eq <= 0 || eq == spec.length - 1) return null
                fileSections[spec.substring(0, eq)] = spec.substring(eq + 1)
            }
            "--size-report" -> sizeReport = true
            else -> {
                if (arg.startsWith("-")) return null
                inputs.add(Path.of(arg))
            }
        }
        i++
    }
    return Options(
        inputs, output, debug, emitIr, sdk, target, keepIr, rustArchives, rustMap,
        hires, allRam, os, osGuiKernel, osGuiProc, osGuiDrv,
        osGuiLibSlot, wlibExportFiles, wlibFiles,
        stackInterp || os || osGuiKernel || osGuiProc || osGuiDrv || osGuiLibSlot != null,
        linkerScript,
        fileSections,
        sizeReport,
    )
}

private fun run(opts: Options): Int {
    if (opts.target != "c64") {
        System.err.println("error: only c64 target supported")
        return 1
    }
    if (opts.inputs.isEmpty()) {
        System.err.println("error: no input files")
        System.err.println(USAGE)
        return 1
    }
    val sdk = try {
        SdkLocator.locate(
            explicit = opts.sdk,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
    } catch (e: IllegalStateException) {
        System.err.println("error: ${e.message}")
        return 1
    }
    val output = (opts.output ?: defaultOutput(opts.inputs.first())).toAbsolutePath()
    output.parent?.let { Files.createDirectories(it) }
    val outDir = output.parent ?: Path.of(".")
    if (opts.emitIr) {
        val compiled = compileFiles(opts.inputs, opts.stackInterp, enableOverlays = opts.osGuiProc) ?: return 1
        writeIrFiles(compiled, outDir)
        return 0
    }
    val workDir = Files.createTempDirectory("wolinc")
    val profileCount = listOf(
        opts.hires, opts.allRam, opts.os,
        opts.osGuiKernel, opts.osGuiProc, opts.osGuiDrv, opts.osGuiLibSlot != null,
        opts.linkerScript != null,
    ).count { it }
    if (profileCount > 1) {
        System.err.println(
            "error: --hires, --all-ram, --os, " +
                "--os-gui-kernel, --os-gui-proc, --os-gui-drv, --os-gui-lib, and --linker-script are mutually exclusive"
        )
        return 1
    }
    if (opts.wlibFiles.isNotEmpty() && !opts.osGuiProc) {
        System.err.println("error: --wlib is only supported with --os-gui-proc")
        return 1
    }
    val llFiles = compileToPrgFile(
        opts.inputs, output, sdk, workDir, opts.rustArchives, opts.rustMap,
        opts.hires, opts.allRam, opts.linkerScript, opts.os, opts.stackInterp,
        opts.osGuiKernel, opts.osGuiProc, opts.osGuiDrv,
        opts.fileSections,
        opts.osGuiLibSlot, opts.wlibExportFiles, opts.wlibFiles,
        opts.sizeReport,
    )
    if (llFiles == null) {
        workDir.deleteRecursively()
        return 1
    }
    if (opts.keepIr || opts.debug) {
        for (ll in llFiles) Files.copy(ll, outDir.resolve(ll.fileName), StandardCopyOption.REPLACE_EXISTING)
    }
    if (opts.debug) {
        println("debug: intermediate files in $workDir")
    } else {
        workDir.deleteRecursively()
    }
    return 0
}

/**
 * The compile pipeline, callable in-process: compiles [inputs], emits one LLVM
 * IR module per file plus the driver module, validates every module and links
 * them into [output]. The `.ll` files are written to [workDir].
 *
 * Returns the `.ll` files on success. On failure it returns null after
 * printing the diagnostic to stderr.
 */
internal fun compileToPrgFile(
    inputs: List<Path>,
    output: Path,
    sdk: Sdk,
    workDir: Path,
    rustArchives: List<Path> = emptyList(),
    rustMap: Path? = null,
    hires: Boolean = false,
    allRam: Boolean = false,
    linkerScript: Path? = null,
    os: Boolean = false,
    stackInterp: Boolean = os,
    osGuiKernel: Boolean = false,
    osGuiProc: Boolean = false,
    osGuiDrv: Boolean = false,
    fileSections: Map<String, String> = emptyMap(),
    osGuiLibSlot: Int? = null,
    wlibExportFiles: List<String> = emptyList(),
    wlibFiles: List<Path> = emptyList(),
    sizeReport: Boolean = false,
): List<Path>? {
    val wlibImports = try {
        loadWlibImports(wlibFiles)
    } catch (e: IllegalArgumentException) {
        System.err.println("error: ${e.message}")
        return null
    } catch (e: IOException) {
        System.err.println("error: cannot read wlib exports: ${e.message}")
        return null
    }
    val optSize = osGuiKernel || osGuiProc || osGuiDrv || osGuiLibSlot != null
    val compiledResult = compileFilesWithExports(
        inputs, stackInterp, optSize, fileSections,
        collectWlibExports = osGuiLibSlot != null,
        wlibExportFiles = wlibExportFiles,
        wlibImports = wlibImports,
        enableOverlays = osGuiProc,
    ) ?: return null
    val (compiled, exportedSymbols) = compiledResult
    val wlibSpec = osGuiLibSlot?.let { slot ->
        WlibEmitSpec(
            slot = slot,
            name8 = Mangler.fileStem(output.fileName.toString()),
            exports = exportedSymbols,
        )
    }
    val llFiles = try {
        writeIrFiles(compiled, workDir, osGuiDrv, wlibSpec, osGuiProc)
    } catch (e: IllegalStateException) {
        System.err.println("error: ${e.message}")
        return null
    }
    val linker = Linker(sdk)
    val zpAvail = when {
        osGuiKernel -> 94
        osGuiProc -> 122
        osGuiDrv || osGuiLibSlot != null -> 0
        else -> null
    }
    try {
        // The modules are validated together: a module may call into
        // another one, which a single-module compile rejects.
        linker.validate(llFiles, zpAvail)
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        return null
    } catch (e: IOException) {
        System.err.println("error: cannot run ${sdk.clang}: ${e.message}")
        return null
    }
    // The map names the symbol each external function resolves to. A map
    // entry for a symbol the program does not declare is a mistake worth
    // reporting: the link would fail with a linker error instead.
    val map = if (rustMap != null) {
        try {
            RustMap.parse(rustMap)
        } catch (e: IllegalArgumentException) {
            System.err.println("error: ${e.message}")
            return null
        }
    } else {
        RustMap(emptyList())
    }
    val declared = compiled.flatMap { it.externalSymbols }.toSet()
    for ((wolin, _) in map.entries) {
        if (wolin !in declared) {
            System.err.println(
                "error: the symbol map names $wolin, which is not an external function of this program"
            )
            return null
        }
    }
    val resolvedScript = when {
        linkerScript != null -> {
            if (!Files.exists(linkerScript)) {
                System.err.println("error: linker script not found: $linkerScript")
                return null
            }
            linkerScript
        }
        hires -> {
            val script = Path.of("stdlib/link/c64-hires.ld")
            if (!Files.exists(script)) {
                System.err.println("error: hires linker script not found: $script")
                return null
            }
            script
        }
        allRam -> {
            val script = Path.of("stdlib/link/c64-allram.ld")
            if (!Files.exists(script)) {
                System.err.println("error: all-ram linker script not found: $script")
                return null
            }
            script
        }
        os -> {
            val script = Path.of("stdlib/link/c64-os.ld")
            if (!Files.exists(script)) {
                System.err.println("error: OS linker script not found: $script")
                return null
            }
            script
        }
        osGuiKernel -> {
            val script = Path.of("stdlib/link/c64-gui-kernel.ld")
            if (!Files.exists(script)) {
                System.err.println("error: GUI kernel linker script not found: $script")
                return null
            }
            script
        }
        osGuiProc -> {
            val script = Path.of("stdlib/link/c64-gui-proc.ld")
            if (!Files.exists(script)) {
                System.err.println("error: GUI process linker script not found: $script")
                return null
            }
            script
        }
        osGuiDrv -> {
            val script = Path.of("stdlib/link/c64-gui-drv.ld")
            if (!Files.exists(script)) {
                System.err.println("error: GUI driver linker script not found: $script")
                return null
            }
            script
        }
        osGuiLibSlot != null -> {
            val script = Path.of("stdlib/link/c64-gui-lib.ld")
            if (!Files.exists(script)) {
                System.err.println("error: GUI shared library linker script not found: $script")
                return null
            }
            script
        }
        else -> null
    }
    val optLevel = if (osGuiKernel || osGuiProc || osGuiDrv || osGuiLibSlot != null) "-Oz" else "-O2"
    val extraLinkArgs = buildList {
        if (osGuiProc && wlibImports.isNotEmpty()) {
            add("-Wl,--defsym=__wlib_enabled=1")
        }
        if (osGuiLibSlot != null) {
            add("-fno-static-stack")
            add("-freentrant")
        }
    }
    val buildMode = when {
        osGuiLibSlot != null -> BuildMode.OS_GUI_LIB
        osGuiDrv -> BuildMode.OS_GUI_DRV
        osGuiKernel -> BuildMode.OS_GUI_KERNEL
        osGuiProc && wlibImports.isNotEmpty() -> BuildMode.OS_GUI_PROC_WLIB
        osGuiProc -> BuildMode.OS_GUI_PROC
        os -> BuildMode.OS
        hires -> BuildMode.HIRES
        allRam -> BuildMode.ALL_RAM
        linkerScript != null -> BuildMode.CUSTOM
        else -> BuildMode.STANDARD
    }
    val mapPath = output.resolveSibling(output.fileName.toString() + ".map")
    Files.deleteIfExists(mapPath)
    try {
        linker.link(
            llFiles, output, workDir, rustArchives, map, resolvedScript,
            zpAvail, optLevel, noStartFiles = osGuiProc || osGuiDrv || osGuiLibSlot != null,
            extraLinkArgs = extraLinkArgs,
            disableLoopUnroll = (optLevel == "-Oz"),
        )
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        if (Files.isRegularFile(mapPath)) {
            runCatching {
                val summary = MapSizeReport.parse(mapPath.readText())
                System.err.print(MapSizeReport.format(summary, buildMode))
            }
        }
        return null
    } catch (e: IOException) {
        System.err.println("error: cannot run ${sdk.clang}: ${e.message}")
        return null
    }
    if (sizeReport && Files.isRegularFile(mapPath)) {
        val summary = MapSizeReport.parse(mapPath.readText())
        print(MapSizeReport.format(summary, buildMode))
    }
    if (wlibSpec != null) {
        val exportsPath = output.resolveSibling(output.fileName.toString() + ".exports")
        writeWlibExports(exportsPath, wlibSpec)
    }
    return llFiles
}

/**
 * Compiles every input file to an IR module.
 *
 * The files are checked together, so a name from another file resolves
 * through an import; each file is then emitted into its own module. Null on
 * failure.
 */
private fun compileFiles(
    inputs: List<Path>,
    stackInterp: Boolean = false,
    optSize: Boolean = false,
    fileSections: Map<String, String> = emptyMap(),
    enableOverlays: Boolean = false,
): List<CompiledFile>? =
    compileFilesWithExports(inputs, stackInterp, optSize, fileSections, enableOverlays = enableOverlays)?.first

private fun compileFilesWithExports(
    inputs: List<Path>,
    stackInterp: Boolean = false,
    optSize: Boolean = false,
    fileSections: Map<String, String> = emptyMap(),
    collectWlibExports: Boolean = false,
    wlibExportFiles: List<String> = emptyList(),
    wlibImports: Map<String, WlibImport> = emptyMap(),
    enableOverlays: Boolean = false,
): Pair<List<CompiledFile>, List<String>>? {
    val sources = mutableListOf<SourceFile>()
    for (input in inputs) {
        val source = try {
            input.readText()
        } catch (e: IOException) {
            System.err.println("error: cannot read $input")
            return null
        }
        sources += SourceFile(input.fileName.toString(), source, input.toAbsolutePath().parent)
    }
    val program = try {
        ProgramBuilder().build(sources)
    } catch (e: SemaException) {
        val msg = e.line?.let { "${e.message} (line $it)" } ?: e.message
        System.err.println("error: $msg")
        return null
    }
    if (enableOverlays) {
        applyFileOverlayIds(program, fileSections)
        if (hasOverlayFunctions(program) &&
            (program.functions.none { it.name == "procOvlEnter" } ||
                program.functions.none { it.name == "procOvlLeave" })
        ) {
            System.err.println(
                "error: overlay functions require procOvlEnter/procOvlLeave (link stdlib/wolin/gui/client/overlay.kt)"
            )
            return null
        }
    }
    val exports = if (collectWlibExports) collectWlibExportSymbols(program, wlibExportFiles) else emptyList()
    val compiled = emitFiles(
        program, stackInterp, optSize, fileSections, wlibImports,
        reentrant = collectWlibExports,
        enableOverlays = enableOverlays,
    ) ?: return null
    return compiled to exports
}

private fun collectWlibExportSymbols(program: Ast.Program, filterFiles: List<String>): List<String> {
    val result = LinkedHashSet<String>()
    for (scope in program.files) {
        val include = if (filterFiles.isEmpty()) {
            scope.fileName != "syscalls.kt"
        } else {
            filterFiles.any { f -> f == scope.fileName || Path.of(f).fileName.toString() == scope.fileName }
        }
        if (!include) continue
        val prefix = scope.mangledPrefix
        for (fn in scope.functions + scope.monomorphizedFunctions) {
            if (fn.visibility == Visibility.PRIVATE) continue
            if (fn.typeParams.isNotEmpty()) continue
            if (fn.isInline || fn.isExternal || fn.fixedAddress != null || fn.isInterrupt || fn.isNaked) continue
            if (fn.params.any { it.type.kind == TypeKind.FUNCTION && it.type.receiverType != null }) continue
            result += Mangler.functionSymbol(prefix, fn)
        }
        for (impl in scope.impls) {
            for (fn in impl.methods) {
                if (fn.visibility == Visibility.PRIVATE) continue
                if (fn.isInline || fn.isAbstract) continue
                if (fn.params.any { it.type.kind == TypeKind.FUNCTION && it.type.receiverType != null }) continue
                result += Mangler.methodSymbol(prefix, fn)
            }
        }
    }
    return result.toList()
}

private fun writeWlibExports(path: Path, spec: WlibEmitSpec) {
    val sb = StringBuilder()
    sb.appendLine("# Wolin OS shared library exports (${spec.name8.uppercase()})")
    sb.appendLine("slot=${spec.slot}")
    spec.exports.forEachIndexed { idx, sym ->
        val addr = 0xA010 + idx * 3
        sb.appendLine("$sym = 0x${addr.toString(16).uppercase()}")
    }
    path.writeText(sb.toString())
}

private fun loadWlibImports(files: List<Path>): Map<String, WlibImport> {
    if (files.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, WlibImport>()
    for (path in files) {
        var slot: Int? = null
        for (rawLine in path.readLines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("slot=")) {
                slot = line.removePrefix("slot=").trim().toIntOrNull()
                    ?: throw IllegalArgumentException("invalid slot in $path: $line")
                require(slot in 0..7) { "wlib slot out of range in $path: $slot" }
                continue
            }
            val eq = line.indexOf('=')
            require(eq > 0) { "invalid wlib export line in $path: $line" }
            val sym = line.substring(0, eq).trim()
            val addrStr = line.substring(eq + 1).trim()
            val addr = if (addrStr.startsWith("0x", ignoreCase = true)) {
                addrStr.substring(2).toInt(16)
            } else {
                addrStr.toInt()
            }
            val s = slot ?: throw IllegalArgumentException("missing slot= header in $path")
            val prev = result.put(sym, WlibImport(s, addr))
            require(prev == null) { "duplicate wlib export symbol '$sym' (slot $s vs ${prev?.slot})" }
        }
    }
    return result
}

private fun overlayIdForSection(section: String?): Int? {
    if (section == null) return null
    val match = Regex("""^\.ovl([0-7])$""").matchEntire(section) ?: return null
    return match.groupValues[1].toInt()
}

private fun applyFileOverlayIds(program: Ast.Program, fileSections: Map<String, String>) {
    for (scope in program.files) {
        val section = fileSections.entries.firstOrNull {
            it.key == scope.fileName ||
                Path.of(it.key).fileName.toString() == scope.fileName
        }?.value
        val id = overlayIdForSection(section) ?: continue
        for (fn in scope.functions) {
            if (fn.overlayId == null) fn.overlayId = id
        }
    }
}

private fun hasOverlayFunctions(program: Ast.Program): Boolean =
    program.files.any { scope ->
        scope.functions.any { it.overlayId != null } ||
            scope.monomorphizedFunctions.any { it.overlayId != null }
    }

/**
 * Emits one module per file from the whole-program view.
 */
private fun emitFiles(
    program: Ast.Program,
    stackInterp: Boolean = false,
    optSize: Boolean = false,
    fileSections: Map<String, String> = emptyMap(),
    wlibImports: Map<String, WlibImport> = emptyMap(),
    reentrant: Boolean = false,
    enableOverlays: Boolean = false,
): List<CompiledFile>? {
    if (enableOverlays) applyFileOverlayIds(program, fileSections)
    val compiled = mutableListOf<CompiledFile>()
    val fnAttrs = buildList {
        if (optSize) {
            add("optsize")
            add("minsize")
        }
        if (reentrant) {
            add("\"target-features\"=\"-static-stack\"")
        }
    }
    for (scope in program.files) {
        val defaultSection = fileSections.entries.firstOrNull {
            it.key == scope.fileName ||
                Path.of(it.key).fileName.toString() == scope.fileName
        }?.value
        val moduleEmitter = ModuleEmitter(
            b = pl.qus.wolin.ir.IrBuilder(fnAttrs),
            stackInterp = stackInterp,
            defaultSection = defaultSection,
            wlibImports = wlibImports,
            enableOverlays = enableOverlays,
        )
        val moduleIr = moduleEmitter.emitFile(
            Ast.Program(
                globals = scope.globals,
                functions = scope.functions + scope.monomorphizedFunctions,
                structs = program.structs,
                enums = scope.enums,
                traits = program.traits,
                impls = scope.impls,
                imports = scope.imports,
                resolved = program.resolved,
                packageName = scope.packageName,
                visibleGlobals = visibleGlobalsFor(program, scope),
                methods = program.methods,
                vtables = program.vtables,
                heapClosureRuntime = program.heapClosureRuntime,
            ),
            scope.mangledPrefix,
        )
        compiled += CompiledFile(
            sourceName = scope.fileName,
            mangledPrefix = scope.mangledPrefix,
            moduleIr = moduleIr,
            initFnName = moduleEmitter.initFnName,
            usedInterpHelpers = moduleEmitter.usedInterpHelpers,
            usesFloatInterp = moduleEmitter.usesFloatInterpolation,
            externalSymbols = moduleEmitter.externalSymbols,
        )
    }
    return compiled
}

/**
 * Writes each compiled module's `.ll` file plus the driver module into [dir].
 * Returns the files written, the driver module last.
 */
private fun writeIrFiles(
    compiled: List<CompiledFile>,
    dir: Path,
    osGuiDrv: Boolean = false,
    wlibSpec: WlibEmitSpec? = null,
    osGuiProc: Boolean = false,
): List<Path> {
    val llFiles = mutableListOf<Path>()
    for (file in compiled) {
        val ll = dir.resolve("${file.mangledPrefix}.ll")
        Files.writeString(ll, file.moduleIr)
        llFiles.add(ll)
    }
    val driverLl = dir.resolve("driver.ll")
    Files.writeString(driverLl, DriverModule(IrBuilder()).emit(compiled, osGuiDrv, wlibSpec, osGuiProc))
    llFiles.add(driverLl)
    return llFiles
}

/**
 * The globals of the other files that are visible in [scope]: the
 * same-package ones, and the imported ones.
 */
private fun visibleGlobalsFor(program: Ast.Program, scope: Ast.FileScope): List<Ast.ForeignGlobal> {
    val samePackage = program.files.filter { it.packageName == scope.packageName && it !== scope }
    val imported: List<Ast.GlobalDecl> = scope.imports.flatMap { import ->
        val path = import.path.removeSuffix(".*")
        val packageName = if (import.path.endsWith(".*")) {
            path
        } else {
            path.substringBeforeLast('.', "")
        }
        program.files.filter { it.packageName == packageName }.flatMap { it.globals }
    }
    val candidates: List<Ast.GlobalDecl> = samePackage.flatMap { it.globals } + imported
    return candidates.distinct().map { global ->
        val owner = program.files.firstOrNull { it.globals.contains(global) }
        Ast.ForeignGlobal(global, owner?.mangledPrefix ?: "")
    }
}

/** The default output: the first input's name with a `.prg` suffix. */
private fun defaultOutput(input: Path): Path {
    val name = Mangler.fileStem(input.fileName.toString())
    return (input.parent ?: Path.of(".")).resolve("$name.prg")
}
