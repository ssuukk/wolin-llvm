package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * The PETSCII control-code enum in `stdlib/c64/petscii.wtk`, on the real
 * 6502. Every entry is written into screen RAM in declaration order, so a
 * wrong value or a missing entry shows up as a mismatched byte.
 *
 * The expected column is the table at https://sta.c64.org/cbm64pet.html
 * (codes $00-$1F and $80-$9F are controls).
 */
class PetsciiCodesTest {

    private val codes = listOf(
        "NULL" to 0x00,
        "STOP" to 0x03,
        "WHITE" to 0x05,
        "DISABLE_SHIFT_CBM" to 0x08,
        "ENABLE_SHIFT_CBM" to 0x09,
        "RETURN" to 0x0d,
        "CHARSET_LOWER_UPPER" to 0x0e,
        "CURSOR_DOWN" to 0x11,
        "REVERSE_ON" to 0x12,
        "HOME" to 0x13,
        "DELETE" to 0x14,
        "RED" to 0x1c,
        "CURSOR_RIGHT" to 0x1d,
        "GREEN" to 0x1e,
        "BLUE" to 0x1f,
        "ORANGE" to 0x81,
        "RUN" to 0x83,
        "F1" to 0x85,
        "F3" to 0x86,
        "F5" to 0x87,
        "F7" to 0x88,
        "F2" to 0x89,
        "F4" to 0x8a,
        "F6" to 0x8b,
        "F8" to 0x8c,
        "SHIFT_RETURN" to 0x8d,
        "CHARSET_UPPER_GRAPHICS" to 0x8e,
        "BLACK" to 0x90,
        "CURSOR_UP" to 0x91,
        "REVERSE_OFF" to 0x92,
        "CLEAR" to 0x93,
        "INSERT" to 0x94,
        "BROWN" to 0x95,
        "PINK" to 0x96,
        "DARK_GREY" to 0x97,
        "GREY" to 0x98,
        "LIGHT_GREEN" to 0x99,
        "LIGHT_BLUE" to 0x9a,
        "LIGHT_GREY" to 0x9b,
        "PURPLE" to 0x9c,
        "CURSOR_LEFT" to 0x9d,
        "YELLOW" to 0x9e,
        "CYAN" to 0x9f,
    )

    @Test fun `petscii control codes match the C64 table`() {
        val dir = Files.createTempDirectory("wolinc-petscii-codes-it")
        val main = dir.resolve("main.wtk")
        main.writeText(buildString {
            appendLine("package app")
            appendLine("import c64.petscii.Petscii")
            appendLine("fun main() {")
            appendLine("    var out: ubyte[${codes.size}]^0x0400")
            codes.forEachIndexed { i, (name, _) ->
                appendLine("    out[$i] = Petscii.$name")
            }
            appendLine("    while (true) {}")
            appendLine("}")
        })
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-petscii-codes-ir")
        try {
            val linked = compileToPrgFile(
                listOf(Path.of("stdlib/c64/petscii.wtk"), main),
                output,
                sdk,
                workDir,
            )
            check(linked != null) { "the PETSCII codes program did not compile" }
            val actual = ViceRunner().run(output, 0x0400, 0x0400 + codes.size - 1)
            assertContentEquals(codes.map { it.second.toByte() }.toByteArray(), actual)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
