package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end verification of `inline` (`alwaysinline`) and `noinline` functions:
 * linker map confirms LTO inlines `inline` helpers and preserves `noinline` ones
 * even across modules, and VICE confirms runtime results.
 */
class InlineFunctionTest {
    private fun compileFiles(files: Map<String, String>): Pair<Path, String> {
        val dir = Files.createTempDirectory("wolinc-inline-it")
        val inputs = files.map { (name, source) ->
            dir.resolve(name).also { it.writeText(source) }
        }
        val output = dir.resolve("app.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-inline-work")
        try {
            compileToPrgFile(inputs, output, sdk, workDir)
                ?: error("wolinc failed to compile")
        } finally {
            workDir.toFile().deleteRecursively()
        }
        val map = output.resolveSibling("app.prg.map").toFile().readText()
        return output to map
    }

    @Test fun `inline helper is inlined and noinline helper stays out of line in single module`() {
        val (prg, map) = compileFiles(
            mapOf(
                "t.wtk" to """
                    var input: ubyte^0x0401
                    var out: ubyte[ubyte]^0x0400

                    inline fun tinyAdd(a: ubyte, b: ubyte): ubyte {
                        return a + b
                    }

                    noinline fun keptAdd(a: ubyte, b: ubyte): ubyte {
                        return a + b
                    }

                    fun main() {
                        var v: ubyte = input
                        var a: ubyte = tinyAdd(v, 10)
                        var b: ubyte = keptAdd(a, 20)
                        out[0] = b
                        while (true) {}
                    }
                """.trimIndent(),
            ),
        )
        assertFalse(map.contains("t.tinyAdd"), "inline function should not appear in linker map:\n$map")
        assertTrue(map.contains("t.keptAdd"), "noinline function must remain in linker map:\n$map")

        val mem = ViceRunner().run(prg, 0x0400, 0x0401)
        // Screen RAM at $0401 starts as 0x20 (PETSCII space) after BASIC clear screen.
        val inputVal = mem[1].toInt() and 0xff
        val expected = (inputVal + 30) and 0xff
        assertEquals(expected, mem[0].toInt() and 0xff)
    }

    @Test fun `inline and noinline work across modules through LTO`() {
        val (prg, map) = compileFiles(
            mapOf(
                "lib.wtk" to """
                    package lib
                    inline fun fastDouble(x: ubyte): ubyte = x + x
                    noinline fun slowTriple(x: ubyte): ubyte = x + x + x
                """.trimIndent(),
                "app.wtk" to """
                    package app
                    import lib.*
                    var seed: ubyte^0x0402
                    var out: ubyte[ubyte]^0x0400
                    fun main() {
                        var x: ubyte = seed
                        out[0] = fastDouble(x)
                        out[1] = slowTriple(x)
                        while (true) {}
                    }
                """.trimIndent(),
            ),
        )
        assertFalse(map.contains("lib.lib.fastDouble"), "cross-module inline function should be inlined:\n$map")
        assertTrue(map.contains("lib.lib.slowTriple"), "cross-module noinline function must not be inlined:\n$map")

        val mem = ViceRunner().run(prg, 0x0400, 0x0402)
        val seedVal = mem[2].toInt() and 0xff
        assertEquals((seedVal * 2) and 0xff, mem[0].toInt() and 0xff)
        assertEquals((seedVal * 3) and 0xff, mem[1].toInt() and 0xff)
    }
}
