package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test

/**
 * Scratch probe: does `addrOf` on a global `string` yield the address of the
 * string data, or the address of the pointer cell that holds it? Temporary;
 * deleted after the measurement.
 */
class ScratchProbeTest {

    private fun compile(source: String, name: String): Pair<Path, String> {
        val dir = Files.createTempDirectory("wolinc-probe")
        val main = dir.resolve("$name.wtk")
        main.writeText(source)
        val output = dir.resolve("$name.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-probe-ir")
        try {
            val stdlib = Path.of("stdlib")
            val ll = compileToPrgFile(
                listOf(
                    stdlib.resolve("c64/kernal.wtk"),
                    stdlib.resolve("wolin/screen.wtk"),
                    stdlib.resolve("wolin/mem.wtk"),
                    main,
                ),
                output, sdk, workDir,
            )
            check(ll != null) { "the program did not compile" }
            return output to ll.first().toFile().readText()
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `probe addrOf on a global string`() {
        val (prg, ir) = compile(
            """
                package app
                import wolin.print
                import wolin.println
                import wolin.poke
                import wolin.peek

                var gs: string = "ABCDEFGHIJ"

                fun main() {
                    val a: uword = addrOf(gs)
                    poke(a, 90)
                    print(gs)
                    println("")
                    var out: ubyte[6]^0x0400
                    out[0] = peek(a)
                    out[1] = peek(a + 1)
                    out[2] = peek(a + 10)
                    out[3] = peek(a + 11)
                    out[4] = peek(a + 12)
                    out[5] = peek(a + 13)
                    while (true) {}
                }
            """.trimIndent(),
            "probe",
        )
        println("--- IR ---")
        ir.lines().filter { it.contains("@gs") }.forEach { println(it) }
        val bytes = ViceRunner().run(prg, 0x0400, 0x0405)
        println("--- screen $0400 ---")
        bytes.forEachIndexed { i, b -> println("  ${0x0400 + i}: ${b.toInt() and 0xFF}") }
    }

}
