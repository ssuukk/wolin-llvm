package pl.qus.wolin.it

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The CLI as a process: its exit code, the files it writes and its
 * diagnostics.
 *
 * The CLI runs as `java -cp <runtime classpath> pl.qus.wolin.driver.MainKt`,
 * so the test drives the shipped entry point rather than the pipeline in
 * process.
 */
class CliTest {

    @Test fun `emit ir writes a ll file and stops`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText("fun main() { }")
        val rc = runCli(listOf("--emit-ir", src.toString()))
        assertEquals(0, rc, errOutput)
        assertTrue(dir.resolve("t.ll").exists(), "the .ll file must be written next to the input")
    }

    @Test fun `a syntax error exits non-zero with a diagnostic`() {
        val dir = tempDir()
        val src = dir.resolve("bad.wtk")
        src.writeText("fun main( {")
        val rc = runCli(listOf(src.toString()))
        assertNotEquals(0, rc)
        assertTrue(errOutput.contains("error:"), errOutput)
    }

    @Test fun `compiling produces a prg`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText("fun main() { var out: ubyte^0x400 = 9; out = 9; while (true) {} }")
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("-o", prg.toString(), src.toString()))
        assertEquals(0, rc, errOutput)
        assertTrue(prg.exists(), "the .prg must be written")
        assertTrue(Files.size(prg) > 0, "the .prg must not be empty")
    }

    @Test fun `a float interpolation program compiles and links without printf`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText(
            """
            fun main() {
                var f: float = 1.5
                var s: string = "f=${'$'}{f}"
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("-o", prg.toString(), src.toString()))
        assertEquals(0, rc, errOutput)
        assertTrue(prg.exists(), "the .prg must be written")
        assertFalse(dir.resolve("t.prg.map").readText().contains("printf"))
    }

    @Test fun `no input file is an error`() {
        val rc = runCli(emptyList())
        assertNotEquals(0, rc)
        assertTrue(errOutput.contains("no input files"), errOutput)
    }

    @Test fun `compiling writes a link map next to the prg`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText("fun main() { var out: ubyte^0x400 = 9; out = 9; while (true) {} }")
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("-o", prg.toString(), src.toString()))
        assertEquals(0, rc, errOutput)
        val map = dir.resolve("t.prg.map")
        assertTrue(map.exists(), "the link map must be written next to the .prg")
        val text = map.readText()
        assertTrue(text.contains(".text"), text)
        assertTrue(
            Regex("(?m)^\\s*[0-9a-f]+\\s+[0-9a-f]+\\s+[0-9a-f]+\\s+1\\s+main\\s*$").containsMatchIn(text),
            "the map must give main an address and size:\n$text",
        )
    }

    @Test fun `hires keeps the program below C000`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText("fun main() { while (true) {} }")
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("--hires", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc, errOutput)
        val map = dir.resolve("t.prg.map").readText()
        assertTrue(map.contains("__stack = 0xD000"), map)
        val bss = Regex("(?m)^\\s*([0-9a-f]+)\\s+[0-9a-f]+\\s+[0-9a-f]+\\s+1\\s+\\.bss\\s*$")
            .find(map)?.groupValues?.get(1)?.toInt(16)
        assertTrue(bss != null && bss < 0xC000, "the hires .bss must stay below \$C000:\n$map")
    }

    @Test fun `hires rejects a program that overflows the 46K region`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText(
            """
            var pad: ubyte[uword, 47500]
            var src: ubyte^0x0401
            var src2: ubyte^0x0402
            var out: ubyte^0x0400
            fun main() {
                var i: uword = src.toUword()
                var j: uword = src2.toUword()
                pad[i] = 1
                out = pad[j]
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("--hires", "-o", prg.toString(), src.toString()))
        assertNotEquals(0, rc)
        assertTrue(errOutput.contains("will not fit in region 'ram'"), errOutput)
        // The same program fits the default $0801-$CFFF region.
        val rcDefault = runCli(listOf("-o", prg.toString(), src.toString()))
        assertEquals(0, rcDefault, errOutput)
    }

    @Test fun `the link map path supports directories with spaces`() {
        val dir = tempDir().resolve("with space")
        Files.createDirectories(dir)
        val src = dir.resolve("t.wtk")
        src.writeText("fun main() { while (true) {} }")
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("-o", prg.toString(), src.toString()))
        assertEquals(0, rc, errOutput)
        assertTrue(dir.resolve("t.prg.map").exists(), "the map must be written into the spaced directory")
    }

    @Test fun `all-ram profile allows programs larger than default 50K region`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText(
            """
            var pad: ubyte[uword, 53000]
            var src: ubyte^0x0401
            var src2: ubyte^0x0402
            var out: ubyte^0x0400
            fun main() {
                var i: uword = src.toUword()
                var j: uword = src2.toUword()
                pad[i] = 1
                out = pad[j]
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("t.prg")
        assertNotEquals(0, runCli(listOf("-o", prg.toString(), src.toString())))
        val rcAllRam = runCli(listOf("--all-ram", "-o", prg.toString(), src.toString()))
        assertEquals(0, rcAllRam, errOutput)
    }

    @Test fun `linker-script accepts a custom ld file and rejects conflicting flags`() {
        val dir = tempDir()
        val src = dir.resolve("t.wtk")
        src.writeText("fun main() { while (true) {} }")
        val ld = dir.resolve("custom.ld")
        ld.writeText(Path.of("stdlib/link/c64-hires.ld").toFile().readText())
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("--linker-script", ld.toString(), "-o", prg.toString(), src.toString()))
        assertEquals(0, rc, errOutput)
        assertNotEquals(0, runCli(listOf("--hires", "--linker-script", ld.toString(), "-o", prg.toString(), src.toString())))
    }

    /** A temporary directory for the test's files. */
    private fun tempDir(): Path = Files.createTempDirectory("wolinc-cli")

    /**
     * Runs the CLI with [args] and returns its exit code. The output lands
     * in [errOutput].
     */
    private fun runCli(args: List<String>): Int {
        val command = listOf("java", "-cp", runtimeClasspath, "pl.qus.wolin.driver.MainKt") + args
        val process = ProcessBuilder(command).redirectErrorStream(false).start()
        process.inputStream.readBytes()
        errOutput = process.errorStream.readBytes().toString(Charsets.UTF_8)
        process.waitFor()
        return process.exitValue()
    }

    /** The runtime classpath the CLI runs with. */
    private val runtimeClasspath: String
        get() = System.getProperty("wolinc.runtimeClasspath")
            ?: error("the wolinc.runtimeClasspath property is not set")

    /** The CLI's stderr from the last run. */
    private var errOutput: String = ""
}
