package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class FixDecRunTest {

    @Test fun `fixdec arithmetic parsing formatting rounding and errors run on 6502`() {
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")

        val dir = Files.createTempDirectory("wolinc-fixdec-it")
        val workDir = Files.createTempDirectory("wolinc-fixdec-it-ir")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package app
                import wolin.*

                // Output layout at ${'$'}C000:
                //   0..239 : 15 formatted string slots x 16 bytes each (slot k at k*16)
                //   240..255 : status / comparison / boolean flags
                var out: ubyte[uword, 256]^0xC000

                var a: Dec
                var b: Dec
                var r: Dec
                var tmp: ubyte[16]

                var sNegZero: ubyte[5] = a"-0.0"
                var s100: ubyte[4] = a"100"
                var sQuarter: ubyte[5] = a"0.25"
                var sOne: ubyte[2] = a"1"
                var sThree: ubyte[2] = a"3"
                var sTwo: ubyte[2] = a"2"
                var sThousandth: ubyte[6] = a"0.001"
                var sTen: ubyte[3] = a"10"
                var sTwelveHalf: ubyte[5] = a"12.5"
                var sNegFour: ubyte[3] = a"-4"
                var sRound7: ubyte[9] = a"12345675"
                var sCarry7: ubyte[10] = a"9999999.5"
                var sSmall: ubyte[8] = a"1.25e-5"
                var sExp99: ubyte[5] = a"1e99"
                var sExp60: ubyte[5] = a"1e60"
                var sExp100: ubyte[6] = a"1e100"
                var sUnder: ubyte[7] = a"1e-100"
                var sBad1: ubyte[2] = a"."
                var sBad2: ubyte[6] = a"1.2.3"
                var sBad3: ubyte[3] = a"1e"
                var sBad4: ubyte[4] = a"12x"
                var sExpNeg99: ubyte[6] = a"1e-99"
                var sE2: ubyte[4] = a"1e2"

                private noinline fun writeSlot(slot: ubyte, len: ubyte) {
                    val base: uword = slot.toUword() shl 4
                    var i: ubyte = 0
                    while (i < 16) {
                        out[base + i.toUword()] = if (i < len) tmp[i] else 0
                        i++
                    }
                }

                private noinline fun fmtSlot(slot: ubyte, d: Dec) {
                    val n: ubyte = decFormat(d, tmp, 16)
                    writeSlot(slot, n)
                }

                fun main() {
                    // Slot 0: -0.0 -> canonical "0"
                    out[240] = decParse(sNegZero, 4, a)
                    out[241] = if (decIsZero(a) && a.neg == 0 && a.exp == 0) 1 else 0
                    fmtSlot(0, a)

                    // Slot 1: 100 + 0.25 = 100.25
                    decParse(s100, 3, a)
                    decParse(sQuarter, 4, b)
                    decAdd(a, b, r)
                    fmtSlot(1, r)

                    // Slot 2: 1 - 0.001 = 0.999
                    decParse(sOne, 1, a)
                    decParse(sThousandth, 5, b)
                    decSub(a, b, r)
                    fmtSlot(2, r)

                    // Slot 3: 3 - 10 = -7
                    decParse(sThree, 1, a)
                    decParse(sTen, 2, b)
                    decSub(a, b, r)
                    fmtSlot(3, r)

                    // Slot 4: 12.5 * -4 = -50
                    decParse(sTwelveHalf, 4, a)
                    decParse(sNegFour, 2, b)
                    decMul(a, b, r)
                    fmtSlot(4, r)

                    // Slot 5: 1 / 3 = 0.3333333
                    decParse(sOne, 1, a)
                    decParse(sThree, 1, b)
                    decDiv(a, b, r)
                    fmtSlot(5, r)

                    // Slot 6: 2 / 3 = 0.6666667 (round-half-up)
                    decParse(sTwo, 1, a)
                    decParse(sThree, 1, b)
                    decDiv(a, b, r)
                    fmtSlot(6, r)

                    // Slot 7: 12345675 -> 1.234568E+07
                    decParse(sRound7, 8, a)
                    fmtSlot(7, a)

                    // Slot 8: 9999999.5 -> 1E+07
                    decParse(sCarry7, 9, a)
                    fmtSlot(8, a)

                    // Slot 9: 1.25e-5 -> 1.25E-05 (decFormat), Slot 10: decPlain -> 0.0000125
                    decParse(sSmall, 7, a)
                    fmtSlot(9, a)
                    val pn: ubyte = decPlain(a, tmp, 16)
                    writeSlot(10, pn)

                    // Slot 11: 1e99 -> 1E+99
                    out[242] = decParse(sExp99, 4, a)
                    fmtSlot(11, a)

                    // Slot 12: 1e-99 -> 1E-99
                    out[243] = decParse(sExpNeg99, 5, a)
                    fmtSlot(12, a)

                    // Slot 13: 1e-100 underflows to 0
                    out[244] = decParse(sUnder, 6, a)
                    fmtSlot(13, a)

                    // Slot 14: decFromU32(42) -> abs(neg(42)) = 42
                    decFromU32(42, a)
                    decNeg(a)
                    decAbs(a)
                    fmtSlot(14, a)

                    // Errors & comparisons
                    decParse(sOne, 1, a)
                    decZero(b)
                    out[245] = decDiv(a, b, r) // DEC_ERR_DIV0 = 3

                    decParse(sExp60, 4, a)
                    decParse(sExp60, 4, b)
                    out[246] = decMul(a, b, r) // DEC_ERR_OVERFLOW = 2

                    out[247] = decParse(sExp100, 5, a) // DEC_ERR_OVERFLOW = 2
                    out[248] = decParse(sBad1, 1, a)   // DEC_ERR_SYNTAX = 1
                    out[249] = decParse(sBad2, 5, a)   // DEC_ERR_SYNTAX = 1
                    out[250] = decParse(sBad3, 2, a)   // DEC_ERR_SYNTAX = 1
                    out[251] = decParse(sBad4, 3, a)   // DEC_ERR_SYNTAX = 1

                    // decCmp: 100 == 1e2 (0 -> +1 = 1), -4 < 1 (-1 -> +1 = 0), 10 > 3 (1 -> +1 = 2)
                    decParse(s100, 3, a)
                    decParse(sE2, 3, b)
                    out[252] = (decCmp(a, b) + 1).toUbyte()
                    decParse(sNegFour, 2, a)
                    decParse(sOne, 1, b)
                    out[253] = (decCmp(a, b) + 1).toUbyte()
                    decParse(sTen, 2, a)
                    decParse(sThree, 1, b)
                    out[254] = (decCmp(a, b) + 1).toUbyte()

                    out[255] = 0xAA
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("fixdec_it.prg").toAbsolutePath()
            val linked = compileToPrgFile(
                listOf(Path.of("stdlib/wolin/fixdec.kt"), main),
                prg,
                sdk!!,
                workDir,
            )
            check(linked != null) { "FixDecRunTest program failed to compile" }
            val mem = ViceRunner().run(prg, 0xC000, 0xC0FF, 4_000L).map { it.toInt() and 0xFF }

            fun slot(k: Int): String {
                val base = k * 16
                return (0 until 16).takeWhile { mem[base + it] != 0 }.map { mem[base + it].toChar() }.joinToString("")
            }

            assertEquals(0xAA, mem[255], "sentinel reached")
            assertEquals(0, mem[240], "-0.0 parse OK")
            assertEquals(1, mem[241], "-0.0 canonical zero")
            assertEquals("0", slot(0), "canonical zero format")
            assertEquals("100.25", slot(1), "100 + 0.25")
            assertEquals("0.999", slot(2), "1 - 0.001")
            assertEquals("-7", slot(3), "3 - 10")
            assertEquals("-50", slot(4), "12.5 * -4")
            assertEquals("0.3333333", slot(5), "1 / 3")
            assertEquals("0.6666667", slot(6), "2 / 3")
            assertEquals("1.234568E+07", slot(7), "7-digit round-half-up")
            assertEquals("1E+07", slot(8), "carry overflow on 9999999.5")
            assertEquals("1.25E-05", slot(9), "scientific format < 1e-4")
            assertEquals("0.0000125", slot(10), "decPlain format")
            assertEquals(0, mem[242], "1e99 parse OK")
            assertEquals("1E+99", slot(11), "1e99 format")
            assertEquals(0, mem[243], "1e-99 parse OK")
            assertEquals("1E-99", slot(12), "1e-99 format")
            assertEquals(0, mem[244], "1e-100 underflows OK")
            assertEquals("0", slot(13), "underflow to zero")
            assertEquals("42", slot(14), "decFromU32 + neg + abs")

            assertEquals(3, mem[245], "1 / 0 -> DEC_ERR_DIV0")
            assertEquals(2, mem[246], "1e60 * 1e60 -> DEC_ERR_OVERFLOW")
            assertEquals(2, mem[247], "1e100 -> DEC_ERR_OVERFLOW")
            assertEquals(1, mem[248], "'.' -> DEC_ERR_SYNTAX")
            assertEquals(1, mem[249], "'1.2.3' -> DEC_ERR_SYNTAX")
            assertEquals(1, mem[250], "'1e' -> DEC_ERR_SYNTAX")
            assertEquals(1, mem[251], "'12x' -> DEC_ERR_SYNTAX")

            assertEquals(1, mem[252], "decCmp(100, 1e2) == 0")
            assertEquals(0, mem[253], "decCmp(-4, 1) == -1")
            assertEquals(2, mem[254], "decCmp(10, 3) == +1")
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }
}
