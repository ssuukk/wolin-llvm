package pl.qus.wolin.driver

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Runs the SDK's `mos-c64-clang` to validate IR and link modules.
 */
class Linker(private val sdk: Sdk) {

    /**
     * Validates the modules: compiles them to object code and discards the
     * result. Throws with the compiler's stderr on failure.
     *
     * All the modules are validated together, because a module may call into
     * another one: validating a file alone would reject every cross-module
     * call as an undefined value.
     */
    fun validate(llFiles: List<Path>, zpAvail: Int? = null) {
        if (llFiles.isEmpty()) return
        // Every module is compiled in one go, so the modules can call into
        // each other: the compiler resolves the cross-module references
        // while it validates. The object files land in a temporary
        // directory, which the compiler insists on for several inputs.
        val outDir = Files.createTempDirectory("wolinc-validate")
        try {
            run(
                listOf("-fno-lto", "-O2", "-x", "ir", "-c") +
                    zpArgs(zpAvail) + llFiles.map { it.toString() },
                workDir = outDir,
            )
        } finally {
            outDir.toFile().deleteRecursively()
        }
    }

    /**
     * Links the modules into the output `.prg`, writing the linker's map to
     * `<output>.map` beside it. The SDK's default configuration enables
     * `-flto`, which is what we want.
     *
     * [archives] are linked into the program as well — a Rust staticlib,
     * for instance. [rustMap] aliases the symbols the external functions
     * are declared under to the ones the archives define.
     */
    fun link(
        llFiles: List<Path>,
        output: Path,
        workDir: Path,
        archives: List<Path> = emptyList(),
        rustMap: RustMap = RustMap(emptyList()),
        linkerScript: Path? = null,
        zpAvail: Int? = null,
        optLevel: String = "-O2",
        noStartFiles: Boolean = false,
        extraLinkArgs: List<String> = emptyList(),
        disableLoopUnroll: Boolean = (optLevel == "-Oz"),
    ) {
        val map = output.resolveSibling(output.fileName.toString() + ".map")
        // The SDK linker is invoked with `-Tlink.ld`. A `link.ld` in a
        // directory passed earlier with -L wins the search, so copying the
        // script there replaces the default map without touching the SDK.
        val scriptArgs = if (linkerScript != null) {
            Files.copy(linkerScript, workDir.resolve("link.ld"), StandardCopyOption.REPLACE_EXISTING)
            listOf("-Wl,-L,${workDir.toAbsolutePath()}")
        } else {
            emptyList()
        }
        val startArgs = if (noStartFiles) listOf("-nostartfiles") else emptyList()
        // Suppress loop unrolling in both clang's pre-LTO pipeline and ld.lld's
        // LTO pipeline when optimizing for size (-Oz).
        val unrollArgs = if (disableLoopUnroll) {
            listOf("-fno-unroll-loops", "-Wl,-mllvm,-unroll-threshold=0")
        } else {
            emptyList()
        }
        run(
            listOf(optLevel) + startArgs + unrollArgs + ltoZpArgs(zpAvail) + llFiles.map { it.toString() } +
                archives.map { it.toString() } +
                rustMap.defsymArguments().map { "-Wl,$it" } +
                extraLinkArgs +
                scriptArgs +
                listOf("-o", output.toString(), "-Wl,-Map=$map"),
            workDir,
        )
    }

    private fun zpArgs(zpAvail: Int?): List<String> =
        if (zpAvail == null) emptyList() else listOf("-mllvm", "-zp-avail=$zpAvail")

    private fun ltoZpArgs(zpAvail: Int?): List<String> =
        if (zpAvail == null) emptyList() else listOf("-mlto-zp=$zpAvail")

    private fun run(args: List<String>, workDir: Path?) {
        val command = listOf(sdk.clang.toString()) + args
        val process = ProcessBuilder(command).apply { if (workDir != null) directory(workDir.toFile()) }.start()
        val stderr = StringBuilder()
        val pump = Thread { process.errorStream.bufferedReader().use { stderr.append(it.readText()) } }
        pump.start()
        val stdout = process.inputStream.bufferedReader().readText()
        pump.join()
        val code = process.waitFor()
        if (code != 0) {
            throw IllegalStateException("${command[0].substringAfterLast('/')} failed (exit $code):\n$stderr$stdout")
        }
    }
}
