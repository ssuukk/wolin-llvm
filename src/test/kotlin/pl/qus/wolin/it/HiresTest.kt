package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The hires library under VICE: the banking assumption, the VIC setup and
 * the bitmap/colour writes.
 */
class HiresTest {

    @Test fun `writes under ROM reach the RAM underneath`() {
        val prg = compilePlain(
            """
            package app
            var cpuPort: ubyte^0x0001
            var atA000: ubyte^0xa000
            var atE000: ubyte^0xe000
            var out: ubyte[ubyte]^0x0400
            fun main() {
                cpuPort = 0x37
                atA000 = 0xaa
                atE000 = 0xbb
                cpuPort = 0x34
                out[0] = atA000
                out[1] = atE000
                cpuPort = 0x3e
                while (true) {}
            }
            """.trimIndent(),
        )
        val mem = ViceRunner().run(prg, 0x0400, 0x0401)
        assertEquals(0xaa, mem[0].toInt() and 0xff, "\$a000 write did not reach RAM")
        assertEquals(0xbb, mem[1].toInt() and 0xff, "\$e000 write did not reach RAM")
    }

    @Test fun `hires init selects the bank three layout`() {
        val prg = compileHires(
            """
            package app
            import c64.hires.*
            var out: ubyte[ubyte]^0x0400
            fun main() {
                hiresInit(0, 0, 7)
                out[0] = cursorBlink
                out[1] = cia2PortA
                cpuPort = allRam
                out[2] = videoMatrix[0]
                cpuPort = bankIn
                out[3] = spriteEnable
                while (true) {}
            }
            """.trimIndent(),
        )
        // One read covers the low buffer and the VIC/colour registers.
        val mem = ViceRunner().run(prg, 0x0400, 0xd80f)
        val at = { address: Int -> mem[address - 0x0400].toInt() and 0xff }
        assertEquals(0x01, at(0x0400), "cursor blink must be disabled")
        assertEquals(0x00, at(0x0401) and 0x03, "VIC bank must be 3")
        assertEquals(0x3b, at(0xd011) and 0x7f, "\$d011 bitmap mode")
        assertEquals(0x08, at(0xd016) and 0x3f, "\$d016 control 2")
        assertEquals(0x78, at(0xd018) and 0xfe, "\$d018 memory pointers")
        assertEquals(0x00, at(0xd020) and 0x0f, "border")
        assertEquals(0x00, at(0xd021) and 0x0f, "background")
        assertEquals(0x70, at(0x0402), "screen matrix colour: fg 7, bg 0")
        assertEquals(0x00, at(0x0403), "sprites disabled")
    }

    @Test fun `hires done restores the saved state`() {
        val prg = compileHires(
            """
            package app
            import c64.hires.*
            var out: ubyte[ubyte]^0x0400
            fun main() {
                controlRegister1 = 0x1b
                controlRegister2 = 0x08
                memoryPointers = 0x14
                cia2PortA = 0x03
                borderColor = 14
                backgroundColor0 = 6
                cursorBlink = 0
                hiresInit(0, 0, 7)
                hiresDone()
                out[0] = cursorBlink
                out[1] = cpuPort
                while (true) {}
            }
            """.trimIndent(),
        )
        val mem = ViceRunner().run(prg, 0x0400, 0xdd00)
        val at = { address: Int -> mem[address - 0x0400].toInt() and 0xff }
        assertEquals(0x1b, at(0xd011) and 0x7f, "\$d011 restore")
        assertEquals(0x08, at(0xd016) and 0x3f, "\$d016 restore")
        assertEquals(0x14, at(0xd018) and 0xfe, "\$d018 restore")
        assertEquals(0x03, at(0xdd00) and 0x03, "\$dd00 restore")
        assertEquals(14, at(0xd020) and 0x0f, "border restore")
        assertEquals(6, at(0xd021) and 0x0f, "background restore")
        assertEquals(0x00, at(0x0400), "cursor blink restore")
        assertEquals(0x3e, at(0x0401), "\$01 restore")
    }

    @Test fun `setKernal banks out and restores the interrupt state`() {
        val prg = compileHires(
            """
            package app
            import c64.hires.*
            var out: ubyte[ubyte]^0x0400
            fun main() {
                hiresInit(0, 0, 7)
                setKernal(false)
                out[0] = cpuPort
                if (interruptMask) { out[1] = 1 } else { out[1] = 0 }
                setKernal(true)
                out[2] = cpuPort
                if (interruptMask) { out[3] = 1 } else { out[3] = 0 }
                while (true) {}
            }
            """.trimIndent(),
        )
        val mem = ViceRunner().run(prg, 0x0400, 0x0403)
        assertEquals(0x05, mem[0].toInt() and 0x07, "KERNAL out, I/O in")
        assertEquals(1, mem[1].toInt(), "interrupts must be disabled while out")
        assertEquals(0x06, mem[2].toInt() and 0x07, "KERNAL back in")
        assertEquals(0, mem[3].toInt(), "interrupts must be restored")
    }

    @Test fun `plot lands on both sides of the 256 boundary`() {
        val prg = compileHires(
            """
            package app
            import c64.hires.*
            fun main() {
                hiresInit(0, 0, 7)
                setKernal(false)
                plot(0, 0)
                plot(7, 0)
                plot(8, 0)
                plot(255, 0)
                plot(256, 0)
                plot(319, 199)
                while (true) {}
            }
            """.trimIndent(),
        )
        val actual = ViceRunner().run(prg, 0xe000, 0xff3f)
        val expected = expectedBytes(
            listOf(0 to 0, 7 to 0, 8 to 0, 255 to 0, 256 to 0, 319 to 199),
        )
        assertContentEquals(expected, actual)
    }

    @Test fun `plot read-modify-write preserves the other bits`() {
        val prg = compileHires(
            """
            package app
            import c64.hires.*
            fun main() {
                hiresInit(0, 0, 7)
                setKernal(false)
                plot(0, 0)
                plot(1, 0)
                while (true) {}
            }
            """.trimIndent(),
        )
        val mem = ViceRunner().run(prg, 0xe000, 0xe000)
        assertEquals(0xc0, mem[0].toInt() and 0xff)
    }

    @Test fun `line draws horizontal, vertical, diagonal and reverse lines`() {
        val prg = compileHires(
            """
            package app
            import c64.hires.*
            fun main() {
                hiresInit(0, 0, 7)
                setKernal(false)
                line(0, 0, 7, 0)
                line(0, 1, 0, 8)
                line(0, 10, 7, 17)
                line(7, 20, 0, 27)
                line(100, 100, 100, 100)
                while (true) {}
            }
            """.trimIndent(),
        )
        val pixels = mutableListOf<Pair<Int, Int>>()
        for (x in 0..7) pixels += x to 0
        for (y in 1..8) pixels += 0 to y
        for (i in 0..7) pixels += i to 10 + i
        for (i in 0..7) pixels += (7 - i) to 20 + i
        pixels += 100 to 100
        val actual = ViceRunner().run(prg, 0xe000, 0xff3f)
        assertContentEquals(expectedBytes(pixels), actual)
    }

    @Test fun `clear zeros 8000 bytes and leaves the tail alone`() {
        val prg = compileHires(
            """
            package app
            import c64.hires.*
            var out: ubyte[ubyte]^0x0400
            var outside: ubyte^0xff40
            fun main() {
                hiresInit(0, 0, 7)
                bitmap[0] = 0xff
                outside = 0x5a
                clear()
                var i: uword = 0
                setKernal(false)
                while (i < 16) { out[i.toUbyte()] = bitmap[i]; i++ }
                out[16] = outside
                setKernal(true)
                while (true) {}
            }
            """.trimIndent(),
        )
        val mem = ViceRunner().run(prg, 0x0400, 0x0410)
        for (i in 0 until 16) {
            assertEquals(0, mem[i].toInt(), "bitmap byte $i after clear")
        }
        assertEquals(0x5a, mem[16].toInt() and 0xff, "the byte at \$ff40 must survive clear")
    }

    /** The 8000-byte bitmap for the given pixels, using the hires layout. */
    private fun expectedBytes(pixels: List<Pair<Int, Int>>): ByteArray {
        val mem = ByteArray(8000)
        for ((x, y) in pixels) {
            // VIC hi-res fetch layout: 8x8 cells, eight consecutive bytes
            // per cell, not linear 40-byte rows.
            val at = (y / 8) * 320 + (x / 8) * 8 + y % 8
            mem[at] = (mem[at].toInt() or (0x80 shr (x % 8))).toByte()
        }
        return mem
    }

    /** Compiles a hires program with the library and the tables. */
    private fun compileHires(program: String): Path = compile(program, hires = true)

    /** Compiles a plain program with no stdlib. */
    private fun compilePlain(program: String): Path = compile(program, hires = false)

    private fun compile(program: String, hires: Boolean): Path {
        val dir = Files.createTempDirectory("wolinc-hires")
        val app = dir.resolve("app.wtk")
        app.writeText(program)
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-hires-ir")
        try {
            val inputs = if (hires) {
                listOf(
                    Path.of("stdlib/c64/hires_tables.wtk"),
                    Path.of("stdlib/c64/hires.wtk"),
                    app,
                )
            } else {
                listOf(app)
            }
            val linked = compileToPrgFile(inputs, output, sdk, workDir, hires = hires)
            check(linked != null) { "the program did not compile" }
        } finally {
            workDir.toFile().deleteRecursively()
        }
        return output
    }
}
