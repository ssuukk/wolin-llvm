package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SheetFormulaRunTest {

    @Test fun `formula compiler and evaluator handle precedence ranges aggregates errors and cycles on 6502`() {
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")

        val dir = Files.createTempDirectory("wolinc-sheet-formula-it")
        val workDir = Files.createTempDirectory("wolinc-sheet-formula-ir")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package app
                import c64.reu.*
                import wolin.*
                import wolin.gui.*
                import demo.app_sheet.*

                // Output: 14 string slots x 16 B (0..223) + status bytes (224..255)
                var out: ubyte[uword, 256]^0xC000
                var bc: ubyte[128]
                var fmtBuf: ubyte[16]
                var dTmp: Dec

                var fPrec1: ubyte[8] = a"=1+2*3"
                var fPrec2: ubyte[10] = a"=(1+2)*3"
                var fUnary: ubyte[10] = a"=-5+12/4"
                var fSum: ubyte[14] = a"=SUM(A1:B2)"
                var fAvg: ubyte[14] = a"=AVG(A1:B2)"
                var fMin: ubyte[14] = a"=MIN(A1:B2)"
                var fMax: ubyte[14] = a"=MAX(A1:B2)"
                var fCnt: ubyte[16] = a"=COUNT(A1:B2)"
                var fFwd: ubyte[8] = a"=D1+10"
                var fFwdSrc: ubyte[8] = a"=A1*2"
                var fDiv0: ubyte[8] = a"=A1/0"
                var fTxtRef: ubyte[8] = a"=B1+1"
                var fCycle: ubyte[8] = a"=F1+1"
                var fBad1: ubyte[8] = a"=1+*2"
                var fBad2: ubyte[12] = a"=NOFUNC(1)"
                var fBad3: ubyte[16] = a"=SUM(A1:B2:C3)"
                var fBadRef: ubyte[8] = a"=A101"
                var fAvgEmpty: ubyte[14] = a"=AVG(E1:E2)"
                var sHello: ubyte[4] = a"hi"

                private noinline fun putFormula(row: ubyte, col: ubyte, src: ubyte[], len: ubyte): ubyte {
                    val ce: ubyte = sheetCompileFormula(src, len, bc, 127)
                    if (ce != SHEET_ERR_NONE) return ce
                    return sheetSetFormulaSource(row, col, src, len, bc, sheetCompiledLen)
                }

                private noinline fun writeSlot(slot: ubyte, row: ubyte, col: ubyte) {
                    val n: ubyte = sheetFormatValue(row, col, fmtBuf, 16)
                    val base: uword = slot.toUword() shl 4
                    var i: ubyte = 0
                    while (i < 16) {
                        out[base + i.toUword()] = if (i < n) fmtBuf[i] else 0
                        i++
                    }
                }

                fun main() {
                    procReuInitBank(2)
                    sheetInit()

                    // Populate A1=10, B1="hi" (text), A2=20, B2=30
                    decFromU32(10, dTmp); sheetSetNumber(0, 0, dTmp)
                    sheetSetText(0, 1, sHello, 2)
                    decFromU32(20, dTmp); sheetSetNumber(1, 0, dTmp)
                    decFromU32(30, dTmp); sheetSetNumber(1, 1, dTmp)

                    // Row 2: precedence & unary
                    out[224] = putFormula(2, 0, fPrec1, 6)
                    out[225] = putFormula(2, 1, fPrec2, 8)
                    out[226] = putFormula(2, 2, fUnary, 8)

                    // Row 3: SUM, AVG, MIN, MAX, COUNT over A1:B2 (10, "hi", 20, 30 -> 3 nums)
                    out[227] = putFormula(3, 0, fSum, 11)
                    out[228] = putFormula(3, 1, fAvg, 11)
                    out[229] = putFormula(3, 2, fMin, 11)
                    out[230] = putFormula(3, 3, fMax, 11)
                    out[231] = putFormula(3, 4, fCnt, 13)

                    // Forward reference: C1 = D1 + 10, D1 = A1 * 2 -> C1 = 30
                    out[232] = putFormula(0, 2, fFwd, 6)
                    out[233] = putFormula(0, 3, fFwdSrc, 5)

                    // Errors: G1 = A1/0 (#DIV/0), G2 = B1+1 (#VALUE), F1 = F1+1 (#CYCLE), G3 = AVG(E1:E2) (#DIV/0)
                    out[234] = putFormula(0, 6, fDiv0, 5)
                    out[235] = putFormula(1, 6, fTxtRef, 5)
                    out[236] = putFormula(0, 5, fCycle, 5)
                    out[237] = putFormula(2, 6, fAvgEmpty, 11)

                    sheetRecalcAll()

                    writeSlot(0, 2, 0)  // 7
                    writeSlot(1, 2, 1)  // 9
                    writeSlot(2, 2, 2)  // -2
                    writeSlot(3, 3, 0)  // 60
                    writeSlot(4, 3, 1)  // 20
                    writeSlot(5, 3, 2)  // 10
                    writeSlot(6, 3, 3)  // 30
                    writeSlot(7, 3, 4)  // 3
                    writeSlot(8, 0, 2)  // 30 (forward ref)
                    writeSlot(9, 0, 6)  // #DIV/0
                    writeSlot(10, 1, 6) // #VALUE
                    writeSlot(11, 0, 5) // #CYCLE
                    writeSlot(12, 2, 6) // #DIV/0

                    // Verify dirty & visiting flags are cleared after cycle error!
                    val f1Flags: ubyte = sheetCellFlags(0, 5)
                    out[238] = if ((f1Flags & (CELL_FLAG_DIRTY | CELL_FLAG_VISITING)) == 0) 1 else 0

                    // Edit A1 -> 15, mark dirty, recalc -> C1 becomes 15*2+10 = 40
                    decFromU32(15, dTmp); sheetSetNumber(0, 0, dTmp)
                    sheetMarkFormulaDirty()
                    sheetRecalcAll()
                    writeSlot(13, 0, 2) // 40

                    // Compile-time rejections
                    out[239] = sheetCompileFormula(fBad1, 5, bc, 127)
                    out[240] = sheetCompileFormula(fBad2, 10, bc, 127)
                    out[241] = sheetCompileFormula(fBad3, 14, bc, 127)
                    out[242] = sheetCompileFormula(fBadRef, 5, bc, 127)

                    out[255] = 0xCC
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("sheet_formula_it.prg").toAbsolutePath()
            val llFiles = compileToPrgFile(
                listOf(
                    Path.of("stdlib/c64/reu.kt"),
                    Path.of("stdlib/wolin/fixdec.kt"),
                    Path.of("stdlib/wolin/gui/client/reu_buf.kt"),
                    Path.of("examples/gui_os/sheet_model.kt"),
                    Path.of("examples/gui_os/sheet_parse.kt"),
                    Path.of("examples/gui_os/sheet_formula.kt"),
                    main,
                ),
                prg,
                sdk!!,
                workDir,
            )
            check(llFiles != null) { "SheetFormulaRunTest failed to compile" }

            // Verify zero IEEE-754 float symbols in map!
            val mapFile = Path.of("$prg.map")
            if (mapFile.exists()) {
                val mapText = mapFile.readText()
                for (sym in listOf("__addsf3", "__mulsf3", "__divsf3", "__floatsisf", "__fixsfsi", "sf3", "sfsi")) {
                    assertFalse(mapText.contains(sym), "Link map must not contain float symbol '$sym'")
                }
            }

            val mem = ViceRunner().run(
                prg,
                0xC000,
                0xC0FF,
                6_000L,
                extraArgs = listOf("-reu", "-reusize", "1024"),
            ).map { it.toInt() and 0xFF }

            fun slot(k: Int): String {
                val base = k * 16
                return (0 until 16).takeWhile { mem[base + it] != 0 }.map { mem[base + it].toChar() }.joinToString("")
            }

            assertEquals(0xCC, mem[255], "sentinel reached")
            for (i in 224..237) {
                assertEquals(0, mem[i], "formula compile/store index $i should succeed")
            }
            assertEquals("7", slot(0), "=1+2*3")
            assertEquals("9", slot(1), "=(1+2)*3")
            assertEquals("-2", slot(2), "=-5+12/4")
            assertEquals("60", slot(3), "=SUM(A1:B2)")
            assertEquals("20", slot(4), "=AVG(A1:B2)")
            assertEquals("10", slot(5), "=MIN(A1:B2)")
            assertEquals("30", slot(6), "=MAX(A1:B2)")
            assertEquals("3", slot(7), "=COUNT(A1:B2)")
            assertEquals("30", slot(8), "forward ref C1=D1+10, D1=A1*2")
            assertEquals("#DIV/0", slot(9), "=A1/0")
            assertEquals("#VALUE", slot(10), "=B1+1 (text cell)")
            assertEquals("#CYCLE", slot(11), "=F1+1 (self cycle)")
            assertEquals("#DIV/0", slot(12), "=AVG(E1:E2) empty range")
            assertEquals(1, mem[238], "dirty & visiting flags cleared after #CYCLE")
            assertEquals("40", slot(13), "recalc after editing A1 to 15")
            assertEquals(1, mem[239], "=1+*2 -> SHEET_ERR_SYNTAX")
            assertEquals(1, mem[240], "=NOFUNC(1) -> SHEET_ERR_SYNTAX")
            assertEquals(1, mem[241], "=SUM(A1:B2:C3) -> SHEET_ERR_SYNTAX")
            assertEquals(2, mem[242], "=A101 -> SHEET_ERR_REF")
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }
}
