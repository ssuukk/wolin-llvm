package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** Compile-time binary resource embedding (`incbin`) verified on real 6502 in VICE. */
class IncbinItTest {

    @Test fun `incbin loads exact raw bytes and sliced range into screen RAM`() {
        val dir = Files.createTempDirectory("wolinc-incbin-it")
        Files.write(
            dir.resolve("sprite.bin"),
            byteArrayOf(0x41, 0x61, 0x80.toByte(), 0xFF.toByte(), 0x11, 0x22, 0x33, 0x44),
        )
        val input = dir.resolve("t.wtk")
        input.writeText("""
            const val FULL: ubyte[] = incbin("sprite.bin")
            val SLICE: ubyte[] = incbin("sprite.bin", 4, 2)
            var screen: ubyte[8]^0x0400

            fun main() {
                screen[0] = FULL[0]
                screen[1] = FULL[1]
                screen[2] = FULL[2]
                screen[3] = FULL[3]
                screen[4] = SLICE[0]
                screen[5] = SLICE[1]
                while (true) {}
            }
        """.trimIndent())
        val output = dir.resolve("t.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-incbin-ir")
        try {
            val linked = compileToPrgFile(listOf(input), output, sdk, workDir)
            check(linked != null) { "wolinc failed to compile incbin test" }
        } finally {
            workDir.toFile().deleteRecursively()
        }
        val bytes = ViceRunner().run(output, 0x0400, 0x0407)
        assertEquals(listOf(0x41, 0x61, 0x80, 0xFF, 0x11, 0x22), bytes.take(6).map { it.toInt() and 0xFF })
    }
}
