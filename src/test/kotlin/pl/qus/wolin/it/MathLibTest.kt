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

/**
 * End-to-end 6502 execution tests for `stdlib/wolin/math_int.wtk` and
 * `stdlib/wolin/math_float.wtk`.
 *
 * Each test compiles both libraries with a test program, runs it under
 * VICE, and inspects RAM results.  The expected values are the xorshift32
 * sequence for seed 0x12345678, computed independently.
 */
class MathLibTest {

    private fun runMathProgram(mainBody: String): ByteArray {
        val dir = Files.createTempDirectory("wolinc-mathlib")
        val main = dir.resolve("main.wtk")
        main.writeText(
            "package app\n" +
                "import wolin.*\n" +
                "\n" +
                "var out: ubyte[ubyte]^0xC000\n" +
                "\n" +
                "fun putDword(at: ubyte, v: udword) {\n" +
                "    out[at] = v.toUbyte()\n" +
                "    out[at + 1] = (v shr 8).toUbyte()\n" +
                "    out[at + 2] = (v shr 16).toUbyte()\n" +
                "    out[at + 3] = (v shr 24).toUbyte()\n" +
                "}\n" +
                "\n" +
                "fun main() {\n" +
                mainBody + "\n" +
                "    while (true) {}\n" +
                "}\n",
        )
        val mathInt = Path.of("stdlib/wolin/math_int.wtk")
        val mathFloat = Path.of("stdlib/wolin/math_float.wtk")
        check(mathInt.exists()) { "stdlib/wolin/math_int.wtk is missing" }
        check(mathFloat.exists()) { "stdlib/wolin/math_float.wtk is missing" }
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-mathlib-ir")
        try {
            val linked = compileToPrgFile(
                listOf(mathInt, mathFloat, main),
                output,
                sdk,
                workDir,
            )
            check(linked != null) { "program with the math libraries failed to compile" }
            return ViceRunner().run(output, 0xC000, 0xC040)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun byteAt(mem: ByteArray, offset: Int): Int = mem[offset].toInt() and 0xFF

    private fun wordAt(mem: ByteArray, offset: Int): Int =
        byteAt(mem, offset) or (byteAt(mem, offset + 1) shl 8)

    private fun dwordAt(mem: ByteArray, offset: Int): Long =
        (byteAt(mem, offset).toLong()) or
            (byteAt(mem, offset + 1).toLong() shl 8) or
            (byteAt(mem, offset + 2).toLong() shl 16) or
            (byteAt(mem, offset + 3).toLong() shl 24)

    @Test fun `integer generator returns the xorshift32 high bits and avoids a zero seed`() {
        val mem = runMathProgram(
            """
                seedRandomInt(0x12345678)
                out[0] = randomUbyte()
                out[1] = randomUbyte()
                out[2] = randomUbyte()
                out[3] = randomUbyte()

                seedRandomInt(0x12345678)
                var w: uword = randomUword()
                out[4] = w.lo
                out[5] = w.hi
                w = randomUword()
                out[6] = w.lo
                out[7] = w.hi

                seedRandomInt(0x12345678)
                putDword(8, randomUdword())
                putDword(12, randomUdword())

                seedRandomInt(0)
                putDword(16, randomUdword())
            """.trimIndent(),
        )

        assertEquals(0x87, byteAt(mem, 0), "draw 1 high byte")
        assertEquals(0x15, byteAt(mem, 1), "draw 2 high byte")
        assertEquals(0x48, byteAt(mem, 2), "draw 3 high byte")
        assertEquals(0x81, byteAt(mem, 3), "draw 4 high byte")

        assertEquals(0x8798, wordAt(mem, 4), "first uword is draw 1 high 16 bits")
        assertEquals(0x155b, wordAt(mem, 6), "second uword is draw 2 high 16 bits")

        assertEquals(0x87985aa5L, dwordAt(mem, 8), "first udword")
        assertEquals(0x155b24a3L, dwordAt(mem, 12), "second udword")

        assertEquals(0x510c4619L, dwordAt(mem, 16), "seed 0 falls back to the default state")
    }

    @Test fun `float generator returns a value in the unit interval per draw`() {
        val mem = runMathProgram(
            """
                seedRandomFloat(0x12345678)
                var a: float = randomFloat()
                var b: float = randomFloat()
                var c: float = randomFloat()
                var d: float = randomFloat()
                var pa: udword^(addrOf(a))
                var pb: udword^(addrOf(b))
                var pc: udword^(addrOf(c))
                var pd: udword^(addrOf(d))
                putDword(0, pa)
                putDword(4, pb)
                putDword(8, pc)
                putDword(12, pd)
                out[16] = if (a >= .0 && a < 1.0) 1 else 0
                out[17] = if (b >= .0 && b < 1.0) 1 else 0
                out[18] = if (c >= .0 && c < 1.0) 1 else 0
                out[19] = if (d >= .0 && d < 1.0) 1 else 0

                seedRandomFloat(0)
                var z: float = randomFloat()
                var pz: udword^(addrOf(z))
                putDword(20, pz)
            """.trimIndent(),
        )

        assertEquals(0x3f07985aL, dwordAt(mem, 0), "float draw 1")
        assertEquals(0x3daad920L, dwordAt(mem, 4), "float draw 2")
        assertEquals(0x3e9041e8L, dwordAt(mem, 8), "float draw 3")
        assertEquals(0x3f01b3acL, dwordAt(mem, 12), "float draw 4")
        assertEquals(1, byteAt(mem, 16))
        assertEquals(1, byteAt(mem, 17))
        assertEquals(1, byteAt(mem, 18))
        assertEquals(1, byteAt(mem, 19))
        assertEquals(0x3ea2188cL, dwordAt(mem, 20), "float seed 0 falls back to the default state")
    }
}
