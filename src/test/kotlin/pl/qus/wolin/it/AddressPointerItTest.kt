package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** `addrOf`, dynamic `^expr` views, and stdlib `peek`/`poke` on the real 6502. */
class AddressPointerItTest {

    @Test fun `addrOf and dynamic ^expr read and write arrays, structs, and strings`() {
        val bytes = runProgram("""
            struct Pair { var lo: ubyte; var hi: ubyte }
            var buf: ubyte[4] = [10, 20, 30, 40]
            var pair: Pair
            var msg: string = "AB"

            fun main() {
                var screen: ubyte[16]^0x400
                pair.lo = 77
                pair.hi = 88

                val bufAddr: uword = addrOf(buf)
                var view: ubyte[4]^bufAddr
                screen[0] = view[2]

                val pairAddr: uword = addrOf(pair)
                var pairView: Pair^pairAddr
                screen[1] = pairView.hi

                val msgAddr: uword = addrOf(msg)
                var msgView: ubyte[3]^msgAddr
                screen[2] = msgView[0]
                screen[3] = msgView[1]

                val screenAddr: uword = 0x0400
                var target: ubyte^(screenAddr + 4) = 99
                screen[5] = target
                while (true) {}
            }
        """)
        assertEquals(30, bytes[0].toInt() and 0xFF)
        assertEquals(88, bytes[1].toInt() and 0xFF)
        assertEquals(193, bytes[2].toInt() and 0xFF) // PETSCII 'A'
        assertEquals(194, bytes[3].toInt() and 0xFF) // PETSCII 'B'
        assertEquals(99, bytes[4].toInt() and 0xFF)
        assertEquals(99, bytes[5].toInt() and 0xFF)
    }

    @Test fun `stdlib peek, poke, peekWord, and pokeWord work via inline functions`() {
        val dir = Files.createTempDirectory("wolinc-mem-it")
        val main = dir.resolve("main.wtk")
        main.writeText("""
            package app
            import wolin.peek
            import wolin.poke
            import wolin.peekWord
            import wolin.pokeWord

            fun main() {
                poke(0x0400, 123)
                pokeWord(0x0402, 0x1234)
                val b: ubyte = peek(0x0400)
                val w: uword = peekWord(0x0402)
                poke(0x0401, b)
                pokeWord(0x0404, w + 1)
                while (true) {}
            }
        """.trimIndent())
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-mem-it-ir")
        val bytes = try {
            compileToPrgFile(listOf(Path.of("stdlib/wolin/mem.wtk"), main), output, sdk, workDir)
                ?: error("failed to compile mem test")
            ViceRunner().run(output, 0x0400, 0x040F)
        } finally {
            workDir.toFile().deleteRecursively()
        }
        assertEquals(123, bytes[0].toInt() and 0xFF)
        assertEquals(123, bytes[1].toInt() and 0xFF)
        assertEquals(0x1234, (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8))
        assertEquals(0x1235, (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8))
    }
}
