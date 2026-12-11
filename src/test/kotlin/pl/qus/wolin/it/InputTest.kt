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
 * Tests `stdlib/wolin/input.kt` (`wolin.waitKey` and `wolin.inputLine`)
 * both at the IR level and on the real 6502 under VICE.
 */
class InputTest {

    @Test fun `input stdlib compiles and calls kernal getin`() {
        val dir = Files.createTempDirectory("wolinc-input-ir")
        val main = dir.resolve("main.kt")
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
                listOf(
                    stdlib.resolve("c64/kernal.kt"),
                    stdlib.resolve("c64/petscii.kt"),
                    stdlib.resolve("wolin/screen.kt"),
                    stdlib.resolve("util/screen_code.kt"),
                    stdlib.resolve("wolin/input.kt"),
                    main,
                ),
                dir.resolve("out.prg").toAbsolutePath(),
                sdk,
                workDir,
            )
            check(llFiles != null) { "input.kt failed to compile" }
            val inputIr = llFiles[4].toFile().readText()
            assertTrue(inputIr.contains("define i8 @\"wolin.input.waitKey\$\""), inputIr)
            assertTrue(inputIr.contains("call i8 @\"c64.kernal.kernal.getin\$\"()"), inputIr)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `inputLine compiles and calls kernal getin and plot`() {
        val dir = Files.createTempDirectory("wolinc-input-line-ir")
        val main = dir.resolve("main.kt")
        main.writeText(
            "package app\n" +
                "import wolin.inputLine\n" +
                "fun main() {\n" +
                "    var buf: ubyte[16]\n" +
                "    val n = inputLine(buf, 16)\n" +
                "    var out: ubyte^0x400\n" +
                "    out = n.toUbyte()\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val stdlib = Path.of("stdlib")
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-input-line-ir-work")
        try {
            val llFiles = compileToPrgFile(
                listOf(
                    stdlib.resolve("c64/kernal.kt"),
                    stdlib.resolve("c64/petscii.kt"),
                    stdlib.resolve("wolin/screen.kt"),
                    stdlib.resolve("util/screen_code.kt"),
                    stdlib.resolve("wolin/input.kt"),
                    main,
                ),
                dir.resolve("out.prg").toAbsolutePath(),
                sdk,
                workDir,
            )
            check(llFiles != null) { "inputLine failed to compile" }
            val inputIr = llFiles[4].toFile().readText()
            assertTrue(inputIr.contains("define i16 @\"wolin.input.inputLine\$V_u8\$u16\""), inputIr)
            assertTrue(inputIr.contains("c64.kernal.kernal.getin\$"), inputIr)
            assertTrue(inputIr.contains("c64.kernal.kernal.plot\$"), inputIr)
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

    @Test fun `inputLine shows typed text and a block cursor below println`() {
        val screen = runInputLineProgram(
            body = """
                println("")
                var buf: ubyte[16]
                inputLine(buf, 16)
            """.trimIndent(),
            keys = byteArrayOf(0x41),
        )
        // After println("") the KERNAL cursor is at row 13, column 0.
        assertEquals(1, screen[13 * 40].toInt() and 0xFF, "typed A must appear on the field row")
        assertEquals(0xA0, screen[13 * 40 + 1].toInt() and 0xFF, "block cursor must follow the A")
    }

    @Test fun `inputLine inserts at the cursor and handles left right and backspace`() {
        val screen = runInputLineProgram(
            body = """
                println("")
                var buf: ubyte[16]
                inputLine(buf, 16)
                var i: uword = 0
                while (buf[i] != 0) {
                    screen[560 + i] = screenCode(buf[i])
                    i++
                }
            """.trimIndent(),
            keys = byteArrayOf(
                0x41,            // A
                0x43,            // C
                0x9d.toByte(),   // cursor left
                0x42,            // B (insert before C)
                0x1d,            // cursor right
                0x14,            // delete C
                0x58,            // X (insert at the end)
                0x0d,            // Return
            ),
        )
        assertEquals(1, screen[13 * 40].toInt() and 0xFF)
        assertEquals(2, screen[13 * 40 + 1].toInt() and 0xFF)
        assertEquals(24, screen[13 * 40 + 2].toInt() and 0xFF)
        assertEquals(1, screen[14 * 40].toInt() and 0xFF, "returned A must print below the field")
        assertEquals(2, screen[14 * 40 + 1].toInt() and 0xFF)
        assertEquals(24, screen[14 * 40 + 2].toInt() and 0xFF)
    }

    @Test fun `inputLine scrolls its window for a buffer wider than the screen`() {
        val keys = ByteArray(46)
        for (i in 0 until 45) {
            keys[i] = ('0' + (i % 10)).code.toByte()
        }
        keys[45] = 0x0d
        val screen = runInputLineProgram(
            body = """
                println("")
                var buf: ubyte[64]
                inputLine(buf, 64)
                var i: uword = 0
                while (buf[i] != 0) {
                    screen[560 + i] = screenCode(buf[i])
                    i++
                }
            """.trimIndent(),
            keys = keys,
            afterFeedMillis = 4_000,
        )
        // Cursor at index 45 forces view = 6, so the field starts at '6'
        // and the cursor cell (column 39) is blank after Return.
        assertEquals(0x36, screen[13 * 40].toInt() and 0xFF)
        assertEquals(0x34, screen[13 * 40 + 38].toInt() and 0xFF)
        assertEquals(0x20, screen[13 * 40 + 39].toInt() and 0xFF)
        for (i in 0 until 40) {
            assertEquals(0x30 + (i % 10), screen[14 * 40 + i].toInt() and 0xFF)
        }
        for (i in 40 until 45) {
            assertEquals(0x30 + (i % 10), screen[15 * 40 + (i - 40)].toInt() and 0xFF)
        }
        assertEquals(0x20, screen[15 * 40 + 5].toInt() and 0xFF)
    }

    private fun runInputProgramWithKeys(body: String, keys: ByteArray): Pair<ByteArray, ByteArray> {
        val dir = Files.createTempDirectory("wolinc-input-it")
        val main = dir.resolve("main.kt")
        main.writeText(
            "package app\n" +
                "import wolin.waitKey\n" +
                "fun main() {\n" +
                "    $body\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val stdlib = Path.of("stdlib")
        check(stdlib.resolve("c64/kernal.kt").exists()) { "stdlib/c64/kernal.kt is missing" }
        check(stdlib.resolve("wolin/input.kt").exists()) { "stdlib/wolin/input.kt is missing" }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-input-it-ir")
        try {
            val linked = compileToPrgFile(
                listOf(
                    stdlib.resolve("c64/kernal.kt"),
                    stdlib.resolve("c64/petscii.kt"),
                    stdlib.resolve("wolin/screen.kt"),
                    stdlib.resolve("util/screen_code.kt"),
                    stdlib.resolve("wolin/input.kt"),
                    main,
                ),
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

    private fun runInputLineProgram(
        body: String,
        keys: ByteArray,
        afterFeedMillis: Long = 1_000L,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-input-line-it")
        val main = dir.resolve("main.kt")
        main.writeText(
            "package app\n" +
                "import wolin.println\n" +
                "import wolin.inputLine\n" +
                "import wolin.screen\n" +
                "import wolin.screenCode\n" +
                "fun main() {\n" +
                "    $body\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val stdlib = Path.of("stdlib")
        check(stdlib.resolve("c64/kernal.kt").exists()) { "stdlib/c64/kernal.kt is missing" }
        check(stdlib.resolve("wolin/screen.kt").exists()) { "stdlib/wolin/screen.kt is missing" }
        check(stdlib.resolve("wolin/input.kt").exists()) { "stdlib/wolin/input.kt is missing" }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-input-line-it-ir")
        try {
            val linked = compileToPrgFile(
                listOf(
                    stdlib.resolve("c64/kernal.kt"),
                    stdlib.resolve("c64/petscii.kt"),
                    stdlib.resolve("wolin/screen.kt"),
                    stdlib.resolve("util/screen_code.kt"),
                    stdlib.resolve("wolin/input.kt"),
                    main,
                ),
                output,
                sdk,
                workDir,
            )
            check(linked != null) { "the program did not compile" }
            val (_, after) = ViceRunner().runWithKeyboardFeed(
                output,
                keys,
                0x0400,
                0x07E7,
                afterFeedMillis = afterFeedMillis,
            )
            return after
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
