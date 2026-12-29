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

class SheetModelRunTest {

    @Test fun `reu-backed sheet model stores numbers text formulas rows and detects pool full`() {
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")

        val dir = Files.createTempDirectory("wolinc-sheet-model-it")
        val workDir = Files.createTempDirectory("wolinc-sheet-model-ir")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package app
                import c64.reu.*
                import wolin.*
                import wolin.gui.*
                import demo.app_sheet.*

                var out: ubyte[uword, 128]^0xC000
                var rowBuf: ubyte[208]
                var txtBuf: ubyte[32]
                var bcBuf: ubyte[16]
                var fill200: ubyte[200]
                var d1: Dec
                var d2: Dec
                var sNum: ubyte[7] = a"-12.75"
                var sTxt: ubyte[6] = a"Hello"
                var sFrm: ubyte[6] = a"A1+A2"
                var fakeBc: ubyte[4] = [0x01, 0x02, 0x03, 0xff]

                fun main() {
                    procReuInitBank(2)
                    val ok: bool = sheetInit()
                    out[0] = if (ok) 1 else 0
                    val cap: uword = sheetPoolCapacity()
                    out[1] = cap.lo
                    out[2] = cap.hi

                    // Set number in A1 (0, 0) and Z100 (99, 25)
                    decParse(sNum, 6, d1)
                    out[3] = sheetSetNumber(0, 0, d1)
                    decFromU32(999, d2)
                    out[4] = sheetSetNumber(99, 25, d2)

                    // Set text in B1 (0, 1)
                    out[5] = sheetSetText(0, 1, sTxt, 5)

                    // Set formula in C1 (0, 2)
                    out[6] = sheetSetFormulaSource(0, 2, sFrm, 5, fakeBc, 4)

                    // Verify kinds
                    out[7] = sheetCellKind(0, 0)   // CELL_NUMBER = 1
                    out[8] = sheetCellKind(0, 1)   // CELL_TEXT = 2
                    out[9] = sheetCellKind(0, 2)   // CELL_FORMULA = 3
                    out[10] = sheetCellKind(50, 10) // CELL_EMPTY = 0
                    out[11] = sheetCellKind(100, 0) // out of bounds -> CELL_EMPTY = 0
                    out[12] = sheetSetNumber(100, 0, d1) // SHEET_ERR_REF = 2
                    out[13] = sheetSetNumber(0, 26, d1)  // SHEET_ERR_REF = 2

                    // Read back number via row fetch
                    sheetRowFetch(0, rowBuf)
                    out[14] = sheetRowCellKind(rowBuf, 0)
                    sheetRowCellDec(rowBuf, 0, d2)
                    val fn: ubyte = decFormat(d2, txtBuf, 16)
                    out[15] = fn
                    var i: ubyte = 0
                    while (i < fn) {
                        out[16 + i.toUword()] = txtBuf[i]
                        i++
                    }

                    // Read back text payload
                    val tn: ubyte = sheetGetPayload(0, 1, txtBuf, 16)
                    out[24] = tn
                    i = 0
                    while (i < tn) {
                        out[25 + i.toUword()] = txtBuf[i]
                        i++
                    }

                    // Read back formula source and bytecode
                    val sn: ubyte = sheetGetPayload(0, 2, txtBuf, 16)
                    out[32] = sn
                    i = 0
                    while (i < sn) {
                        out[33 + i.toUword()] = txtBuf[i]
                        i++
                    }
                    val bn: ubyte = sheetGetFormulaBytecode(0, 2, bcBuf, 16)
                    out[40] = bn
                    out[41] = bcBuf[0]
                    out[42] = bcBuf[3]

                    // Verify dirty flag on formula, clear it, then markFormulaDirty restores it
                    out[43] = if ((sheetCellFlags(0, 2) & CELL_FLAG_DIRTY) != 0) 1 else 0
                    sheetClearDirty(0, 2)
                    out[44] = if ((sheetCellFlags(0, 2) & CELL_FLAG_DIRTY) != 0) 1 else 0
                    sheetMarkFormulaDirty()
                    out[45] = if ((sheetCellFlags(0, 2) & CELL_FLAG_DIRTY) != 0) 1 else 0

                    // Store formula error and verify payload source is preserved!
                    sheetSetFormulaResult(0, 2, d2, SHEET_ERR_DIV0)
                    out[46] = sheetCellError(0, 2)
                    out[47] = sheetPayloadLen(0, 2)

                    // Verify Z100 value
                    sheetGetDec(99, 25, d2)
                    out[48] = d2.mantissa.lo.lo
                    out[49] = d2.mantissa.lo.hi

                    // Fill pool until SHEET_ERR_FULL without corrupting B1
                    i = 0
                    while (i < 200) {
                        fill200[i] = a'X'
                        i++
                    }
                    var fullErr: ubyte = SHEET_ERR_NONE
                    var guard: ubyte = 0
                    while (guard < 90) {
                        val st: ubyte = sheetSetText(1, 0, fill200, 200)
                        if (st != SHEET_ERR_NONE) {
                            fullErr = st
                            break
                        }
                        guard++
                    }
                    out[50] = fullErr // SHEET_ERR_FULL = 7
                    // B1 text still intact!
                    out[51] = sheetGetPayload(0, 1, txtBuf, 16)
                    out[52] = txtBuf[0]
                    out[53] = txtBuf[4]

                    // sheetClear resets pool and clears cells
                    sheetClear()
                    val usedAfterClear: uword = sheetPoolUsed()
                    out[54] = usedAfterClear.lo
                    out[55] = usedAfterClear.hi
                    out[56] = sheetCellKind(0, 0)
                    out[57] = sheetCellKind(99, 25)
                    out[58] = if (sheetHasData) 1 else 0

                    out[127] = 0x5A
                    while (true) {}
                }
                """.trimIndent(),
            )
            val prg = dir.resolve("sheet_model_it.prg").toAbsolutePath()
            val linked = compileToPrgFile(
                listOf(
                    Path.of("stdlib/c64/reu.kt"),
                    Path.of("stdlib/wolin/fixdec.kt"),
                    Path.of("stdlib/wolin/gui/client/reu_buf.kt"),
                    Path.of("examples/gui_os/sheet_model.kt"),
                    main,
                ),
                prg,
                sdk!!,
                workDir,
            )
            check(linked != null) { "SheetModelRunTest failed to compile" }
            val mem = ViceRunner().run(
                prg,
                0xC000,
                0xC07F,
                5_000L,
                extraArgs = listOf("-reu", "-reusize", "1024"),
            ).map { it.toInt() and 0xFF }

            fun str(off: Int, len: Int): String =
                (0 until len).map { mem[off + it].toChar() }.joinToString("")

            assertEquals(0x5A, mem[127], "sentinel reached")
            assertEquals(1, mem[0], "sheetInit succeeded")
            val poolCap = mem[1] or (mem[2] shl 8)
            assertEquals(14000, poolCap, "full 14000 B pool cap in standalone bank")
            assertEquals(0, mem[3], "setNumber A1 OK")
            assertEquals(0, mem[4], "setNumber Z100 OK")
            assertEquals(0, mem[5], "setText B1 OK")
            assertEquals(0, mem[6], "setFormula C1 OK")
            assertEquals(1, mem[7], "A1 kind == NUMBER")
            assertEquals(2, mem[8], "B1 kind == TEXT")
            assertEquals(3, mem[9], "C1 kind == FORMULA")
            assertEquals(0, mem[10], "empty cell kind == EMPTY")
            assertEquals(0, mem[11], "OOB kind == EMPTY")
            assertEquals(2, mem[12], "OOB row -> SHEET_ERR_REF")
            assertEquals(2, mem[13], "OOB col -> SHEET_ERR_REF")
            assertEquals(1, mem[14], "row fetch kind == NUMBER")
            assertEquals(6, mem[15], "-12.75 len")
            assertEquals("-12.75", str(16, 6), "row fetch unpacked -12.75")
            assertEquals(5, mem[24], "text len")
            assertEquals("Hello", str(25, 5), "text payload")
            assertEquals(5, mem[32], "formula src len")
            assertEquals("A1+A2", str(33, 5), "formula source")
            assertEquals(4, mem[40], "bytecode len")
            assertEquals(0x01, mem[41], "bytecode[0]")
            assertEquals(0xff, mem[42], "bytecode[3]")
            assertEquals(1, mem[43], "formula starts dirty")
            assertEquals(0, mem[44], "dirty cleared")
            assertEquals(1, mem[45], "markFormulaDirty sets dirty")
            assertEquals(3, mem[46], "formula error == SHEET_ERR_DIV0")
            assertEquals(5, mem[47], "formula source preserved after error")
            assertEquals(999, mem[48] or (mem[49] shl 8), "Z100 value == 999")
            assertEquals(7, mem[50], "pool overflow -> SHEET_ERR_FULL")
            assertEquals(5, mem[51], "B1 len intact after #FULL")
            assertEquals('H'.code, mem[52], "B1[0] intact")
            assertEquals('o'.code, mem[53], "B1[4] intact")
            assertEquals(0, mem[54] or (mem[55] shl 8), "poolUsed == 0 after clear")
            assertEquals(0, mem[56], "A1 cleared")
            assertEquals(0, mem[57], "Z100 cleared")
            assertEquals(0, mem[58], "sheetHasData == false after clear")
        } finally {
            dir.toFile().deleteRecursively()
            workDir.toFile().deleteRecursively()
        }
    }
}
