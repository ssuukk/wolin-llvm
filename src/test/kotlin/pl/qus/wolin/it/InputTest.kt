package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests `stdlib/wolin/input.wtk` (`wolin.waitKey`) both at the IR level
 * and on the real 6502 under VICE.
 */
class InputTest {

    @Test fun `input stdlib compiles and calls kernal getin`() {
        val dir = Files.createTempDirectory("wolinc-input-ir")
        val main = dir.resolve("main.wtk")
        main.writeText(
            "package app\n" +
                "import wolin.waitKey\n" +
                "fun main() {\n" +
                "    val key = waitKey()\n" +
                "    var out: ubyte^0x400\n" +
                "    out = key\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val stdlib = Path.of("stdlib")
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-input-ir-work")
        try {
            val llFiles = compileToPrgFile(
                listOf(stdlib.resolve("c64/kernal.wtk"), stdlib.resolve("wolin/input.wtk"), main),
                dir.resolve("out.prg").toAbsolutePath(),
                sdk,
                workDir,
            )
            check(llFiles != null) { "input.wtk failed to compile" }
            val inputIr = llFiles[1].toFile().readText()
            assertTrue(inputIr.contains("define i8 @\"wolin.input.waitKey\$\""), inputIr)
            assertTrue(inputIr.contains("call i8 @\"c64.kernal.kernal.getin\$\"()"), inputIr)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `waitKey blocks until a key is pressed and returns its value`() {
        val (before, after) = runInputProgramWithKeys(
            body = """
                var out: ubyte[4]^0x400
                out[0] = 0xAA
                out[1] = 0
                out[1] = waitKey()
            """.trimIndent(),
            keys = byteArrayOf(0x41),
        )
        assertEquals(0xAA, before[0].toInt() and 0xFF, "program must reach waitKey()")
        assertEquals(0x00, before[1].toInt() and 0xFF, "waitKey() must wait while no key is pressed")
        assertEquals(0x41, after[1].toInt() and 0xFF, "waitKey() must return the pressed key")
    }

    @Test fun `waitKey returns sequential keys in order`() {
        val (before, after) = runInputProgramWithKeys(
            body = """
                var out: ubyte[4]^0x400
                out[0] = 0xAA
                out[1] = 0
                out[2] = 0
                out[1] = waitKey()
                out[2] = waitKey()
            """.trimIndent(),
            keys = byteArrayOf(0x41, 0x42),
        )
        assertEquals(0xAA, before[0].toInt() and 0xFF)
        assertEquals(0x00, before[1].toInt() and 0xFF)
        assertEquals(0x00, before[2].toInt() and 0xFF)
        assertEquals(0x41, after[1].toInt() and 0xFF)
        assertEquals(0x42, after[2].toInt() and 0xFF)
    }

    private fun runInputProgramWithKeys(body: String, keys: ByteArray): Pair<ByteArray, ByteArray> {
        val dir = Files.createTempDirectory("wolinc-input-it")
        val main = dir.resolve("main.wtk")
        main.writeText(
            "package app\n" +
                "import wolin.waitKey\n" +
                "fun main() {\n" +
                "    $body\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val stdlib = Path.of("stdlib")
        check(stdlib.resolve("c64/kernal.wtk").exists()) { "stdlib/c64/kernal.wtk is missing" }
        check(stdlib.resolve("wolin/input.wtk").exists()) { "stdlib/wolin/input.wtk is missing" }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-input-it-ir")
        try {
            val linked = compileToPrgFile(
                listOf(stdlib.resolve("c64/kernal.wtk"), stdlib.resolve("wolin/input.wtk"), main),
                output,
                sdk,
                workDir,
            )
            check(linked != null) { "the program did not compile" }
            return ViceRunner().runWithKeyboardFeed(output, keys, 0x0400, 0x0403)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
