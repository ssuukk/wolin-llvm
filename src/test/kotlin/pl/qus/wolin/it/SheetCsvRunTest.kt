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

class SheetCsvRunTest {

    @Test fun `csv row encode and decode round-trip numbers quoted text formulas empty cells and full pool on 6502`() {
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")

        val dir = Files.createTempDirectory("wolinc-sheet-csv-it")
        val workDir = Files.createTempDirectory("wolinc-sheet-csv-ir")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package app
                import c64.reu.*
                import wolin.*
                import wolin.gui.*
                import demo.app_sheet.*

                // Output layout at ${'$'}C000:
                //   0..191  : 6 string slots x 32 B each (slot k at k*32)
                //   192..255: lengths, statuses, flags
                var out: ubyte[uword, 256]^0xC000
                var line0: ubyte[uword, 256]
                var line1: ubyte[uword, 256]
                var tmp: ubyte[32]
                var bc: ubyte[64]
                var dTmp: Dec

                var sNegDec: ubyte[7] = a"-12.75"
                var sCommaQ: ubyte[10] = a"a,b\"c"
                var sFrm: ubyte[12] = a"=SUM(A1:A2)"
                var sLong200: ubyte[204]

                private noinline fun writeSlot32(slot: ubyte, src: ubyte[], len: ubyte) {
                    val base: uword = slot.toUword() shl 5
                    var i: ubyte = 0
                    while (i < 32) {
                        out[base + i.toUword()] = if (i < len) src[i] else 0
                        i++
                    }
                }

                fun main() {
                    procReuInitBank(2)
                    sheetInit()

                    // Row 0: A1=-12.75, B1=(empty), C1='a,b"c', D1==SUM(A1:A2)
                    decParse(sNegDec, 6, dTmp)
                    sheetSetNumber(0, 0, dTmp)
                    sheetSetText(0, 2, sCommaQ, 5)
                    sheetCompileFormula(sFrm, 11, bc, 63)
                    sheetSetFormulaSource(0, 3, sFrm, 11, bc, sheetCompiledLen)

                    // Row 1: A2=32.75
                    var sPos: ubyte[6] = a"32.75"
                    decParse(sPos, 5, dTmp)
                    sheetSetNumber(1, 0, dTmp)

                    val bounds: uword = sheetFindLastUsed()
                    out[192] = bounds.lo // lastRow = 1
                    out[193] = bounds.hi // lastCol = 3

                    // Encode rows 0 and 1
                    val len0: uword = sheetCsvEncodeRow(0, 3, line0, 256)
                    val len1: uword = sheetCsvEncodeRow(1, 3, line1, 256)
                    out[194] = len0.lo
                    out[195] = len1.lo
                    // Copy encoded row 0 (without CRLF) to slot 0
                    var eLen: ubyte = if (len0 >= 2) (len0 - 2).lo else 0
                    var k: ubyte = 0
                    while (k < eLen && k < 31) { tmp[k] = line0[k.toUword()]; k++ }
                    writeSlot32(0, tmp, k)

                    // Clear sheet, decode both rows (stripping CRLF), and recalc
                    sheetClear()
                    out[196] = sheetCsvDecodeRow(0, line0, len0 - 2)
                    out[197] = sheetCsvDecodeRow(1, line1, len1 - 2)
                    sheetRecalcAll()

                    // Verify decoded kinds & values
                    out[198] = sheetCellKind(0, 0) // NUMBER = 1
                    out[199] = sheetCellKind(0, 1) // EMPTY  = 0
                    out[200] = sheetCellKind(0, 2) // TEXT   = 2
                    out[201] = sheetCellKind(0, 3) // FORMULA= 3
                    out[202] = sheetCellKind(1, 0) // NUMBER = 1

                    writeSlot32(1, tmp, sheetFormatValue(0, 0, tmp, 32)) // -12.75
                    writeSlot32(2, tmp, sheetFormatValue(0, 2, tmp, 32)) // a,b"c
                    writeSlot32(3, tmp, sheetFormatValue(0, 3, tmp, 32)) // 20 (-12.75 + 32.75)
                    writeSlot32(4, tmp, sheetGetPayload(0, 3, tmp, 32))  // =SUM(A1:A2)
                    writeSlot32(5, tmp, sheetFormatValue(1, 0, tmp, 32)) // 32.75

                    // Test #FULL during decode
                    var i: ubyte = 0
                    while (i < 120) { sLong200[i] = a'Z'; i++ }
                    var fullSt: ubyte = SHEET_ERR_NONE
                    var r: ubyte = 0
                    while (r < 140) {
                        val st: ubyte = sheetCsvDecodeRow(2, sLong200, 120)
                        if (st != SHEET_ERR_NONE) {
                            fullSt = st
                            break
                        }
                        r++
                    }
                    out[203] = fullSt // SHEET_ERR_FULL = 7
                    // A1 and C1 remain intact after #FULL
                    out[204] = sheetCellKind(0, 2)

                    out[255] = 0x77
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("sheet_csv_it.prg").toAbsolutePath()
            val linked = compileToPrgFile(
                listOf(
                    Path.of("stdlib/c64/reu.kt"),
                    Path.of("stdlib/wolin/os/syscalls.kt"),
                    Path.of("stdlib/wolin/gui/syscalls.kt"),
                    Path.of("stdlib/wolin/gui/client/reu_buf.kt"),
                    Path.of("stdlib/wolin/gui/client/fmt.kt"),
                    Path.of("stdlib/wolin/gui/client/iec_client.kt"),
                    Path.of("stdlib/wolin/fixdec.kt"),
                    Path.of("examples/gui_os/sheet_model.kt"),
                    Path.of("examples/gui_os/sheet_parse.kt"),
                    Path.of("examples/gui_os/sheet_formula.kt"),
                    Path.of("examples/gui_os/sheet_io.kt"),
                    main,
                ),
                prg,
                sdk!!,
                workDir,
            )
            check(linked != null) { "SheetCsvRunTest failed to compile" }
            val mem = ViceRunner().run(
                prg,
                0xC000,
                0xC0FF,
                6_000L,
                extraArgs = listOf("-reu", "-reusize", "1024"),
            ).map { it.toInt() and 0xFF }

            fun slot(k: Int): String {
                val base = k * 32
                return (0 until 32).takeWhile { mem[base + it] != 0 }.map { mem[base + it].toChar() }.joinToString("")
            }

            assertEquals(0x77, mem[255], "sentinel reached")
            assertEquals(1, mem[192], "lastRow == 1")
            assertEquals(3, mem[193], "lastCol == 3")
            assertEquals("-12.75,,\"a,b\"\"c\",=SUM(A1:A2)", slot(0), "RFC4180 encoded row 0")
            assertEquals(0, mem[196], "decode row 0 OK")
            assertEquals(0, mem[197], "decode row 1 OK")
            assertEquals(1, mem[198], "A1 NUMBER")
            assertEquals(0, mem[199], "B1 EMPTY")
            assertEquals(2, mem[200], "C1 TEXT")
            assertEquals(3, mem[201], "D1 FORMULA")
            assertEquals(1, mem[202], "A2 NUMBER")
            assertEquals("-12.75", slot(1), "round-trip A1")
            assertEquals("a,b\"c", slot(2), "round-trip quoted text C1")
            assertEquals("20", slot(3), "recalculated D1 = SUM(A1:A2)")
            assertEquals("=SUM(A1:A2)", slot(4), "round-trip formula source D1")
            assertEquals("32.75", slot(5), "round-trip A2")
            assertEquals(7, mem[203], "pool overflow -> SHEET_ERR_FULL")
            assertEquals(2, mem[204], "C1 intact after #FULL")
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }
}
