package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 6502 VICE integration tests for the proportional word-wrapping rich-text
 * engine (`text_doc.kt`) used by `examples/gui_os/app_write.kt`.
 */
class TextDocRunTest {

    @Test fun `word wraps proportionally, edits styles and alignment, handles clipboard, find, and WD1 save-load round trip`() {
        val dir = Files.createTempDirectory("wolinc-text-doc-it")
        val stdlib = Path.of("stdlib")
        val src = dir.resolve("text_doc_test.kt")
        src.writeText(
            """
            package test.textdoc
            import wolin.gui.*

            var outMeta: ubyte[64]^0xc000
            var outDoc: ubyte[uword, 128]^0xc040
            var outAttr: ubyte[uword, 128]^0xc0c0
            var outPlain: ubyte[uword, 64]^0xc140

            private var serialBuf: ubyte[256]
            private var serialLen: uword = 0
            private var ioChunk: ubyte[7]
            private var findWord: ubyte[6] = a"wolin"
            private var plainSrc: ubyte[18] = a"Line1\r\nLine2\tEnd"

            fun main() {
                // 1. Word wrap in a narrow 60px viewport
                tdocClear(60)
                tdocInsertString(a"Hello world from Wolin", 0, TDOC_ALIGN_LEFT)
                outMeta[0] = tdocLen.lo
                outMeta[1] = tdocLineCount
                outMeta[2] = tdocLineStart[0].lo
                outMeta[3] = tdocLineLen[0]
                outMeta[4] = tdocLineStart[1].lo
                outMeta[5] = tdocLineLen[1]
                outMeta[6] = tdocWordCount().lo

                // 2. Case-insensitive Find ("wolin" -> matches "Wolin" at end)
                tdocCursor = 0
                val found: bool = tdocFindNext(findWord, 5)
                outMeta[7] = if (found) 1 else 0
                outMeta[8] = tdocSelStart().lo
                outMeta[9] = tdocSelEnd().lo

                // 3. Apply Bold + Underline to selected "Wolin" and Center align paragraph
                tdocToggleStyle(TDOC_BOLD)
                tdocToggleStyle(TDOC_UNDERLINE)
                tdocSetAlign(TDOC_ALIGN_CENTER)
                outMeta[10] = tdocAttr[17] // 'W' in "Wolin" -> BOLD | UNDERLINE | CENTER (0x13)
                outMeta[11] = tdocAttr[0]  // 'H' in "Hello" -> CENTER only (0x10)
                outMeta[12] = tdocLineOffsetX(0) // centered offset > 0

                // 4. Cut selected "Wolin", move to start, Paste + space -> "Wolin Hello world from "
                val cutN: uword = tdocCut()
                outMeta[13] = cutN.lo
                outMeta[14] = tdocLen.lo
                tdocCursor = 0
                val pasteN: uword = tdocPaste()
                tdocInsertChar(a' ')
                outMeta[15] = pasteN.lo
                outMeta[16] = tdocLen.lo
                outMeta[17] = tdocAttr[0] // pasted 'W' preserves BOLD | UNDERLINE | CENTER (0x13)

                // 5. Backspace removes the inserted space, then hit-test line 0 at px 0 -> offset 0
                tdocBackspace()
                outMeta[18] = tdocLen.lo
                outMeta[19] = tdocHitTestLine(0, 0).lo

                // 6. Stream-save WD1 rich format in 7-byte chunks and reload in 7-byte chunks
                outMeta[20] = if (tdocHasFormatting()) 1 else 0
                tdocSaveBegin()
                serialLen = 0
                while (true) {
                    val got: ubyte = tdocSaveReadChunk(ioChunk, 7)
                    if (got == 0) break
                    var k: ubyte = 0
                    while (k < got && serialLen < 256) {
                        serialBuf[serialLen.toUbyte()] = ioChunk[k]
                        serialLen++
                        k++
                    }
                }
                outMeta[21] = serialLen.lo
                outMeta[22] = serialBuf[0] // 0x1b
                outMeta[23] = serialBuf[1] // 'W'
                outMeta[24] = serialBuf[2] // '1'
                outMeta[25] = serialBuf[3] // 0x00

                // Reload serialized WD1 stream in 7-byte chunks
                tdocLoadBegin()
                var pos: uword = 0
                while (pos < serialLen) {
                    var n: ubyte = 0
                    while (n < 7 && pos < serialLen) {
                        ioChunk[n] = serialBuf[pos.toUbyte()]
                        n++; pos++
                    }
                    tdocLoadFeedChunk(ioChunk, n)
                }
                tdocLoadFinish()

                outMeta[26] = tdocLen.lo
                var d: uword = 0
                while (d < tdocLen && d < 128) {
                    outDoc[d] = tdocBuf[d]
                    outAttr[d] = tdocAttr[d]
                    d++
                }

                // 7. Plain-text load with CRLF normalization and TAB -> 2 spaces
                tdocLoadBegin()
                tdocLoadFeedChunk(plainSrc, 16)
                tdocLoadFinish()
                outMeta[27] = tdocLen.lo
                outMeta[28] = if (tdocHasFormatting()) 1 else 0
                outMeta[29] = tdocLineCount
                var p: uword = 0
                while (p < tdocLen && p < 64) {
                    outPlain[p] = tdocBuf[p]
                    p++
                }

                outMeta[63] = 0x5a
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("text_doc_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/text_doc.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "failed to compile text_doc VICE test")

        val mem = ViceRunner().run(prg, 0xc000, 0xc17f, 2_500L)
        assertEquals(0x5a, mem[63].toInt() and 0xff, "done sentinel not reached")

        // 1. Word wrap
        assertEquals(22, mem[0].toInt() and 0xff, "initial docLen")
        val lineCount = mem[1].toInt() and 0xff
        assertTrue(lineCount >= 2, "60px viewport should wrap 'Hello world from Wolin' into >=2 lines, got $lineCount")
        assertEquals(0, mem[2].toInt() and 0xff, "line 0 starts at 0")
        assertEquals(mem[3].toInt() and 0xff, mem[4].toInt() and 0xff, "soft wrap line 1 starts immediately after line 0")
        assertEquals(4, mem[6].toInt() and 0xff, "word count == 4")

        // 2. Find
        assertEquals(1, mem[7].toInt() and 0xff, "case-insensitive find should succeed")
        assertEquals(17, mem[8].toInt() and 0xff, "selStart == 17")
        assertEquals(22, mem[9].toInt() and 0xff, "selEnd == 22")

        // 3. Style & alignment
        assertEquals(0x13, mem[10].toInt() and 0xff, "selected Wolin attr == BOLD|UNDERLINE|CENTER (0x13)")
        assertEquals(0x10, mem[11].toInt() and 0xff, "unselected Hello attr == CENTER (0x10)")
        assertTrue((mem[12].toInt() and 0xff) > 0, "centered line 0 should have positive X offset")

        // 4. Cut & Paste + Backspace
        assertEquals(5, mem[13].toInt() and 0xff, "cut 5 chars")
        assertEquals(17, mem[14].toInt() and 0xff, "len after cut == 17")
        assertEquals(5, mem[15].toInt() and 0xff, "pasted 5 chars")
        assertEquals(23, mem[16].toInt() and 0xff, "len after paste + space == 23")
        assertEquals(0x13, mem[17].toInt() and 0xff, "pasted W preserves 0x13 attr")
        assertEquals(22, mem[18].toInt() and 0xff, "len after backspace == 22")
        assertEquals(0, mem[19].toInt() and 0xff, "hitTestLine(0, 0) == 0")

        // 5. WD1 rich-text round-trip
        assertEquals(1, mem[20].toInt() and 0xff, "tdocHasFormatting() == true")
        assertEquals(0x1b, mem[22].toInt() and 0xff, "WD1 magic byte 0")
        assertEquals('W'.code, mem[23].toInt() and 0xff, "WD1 magic byte 1")
        assertEquals('1'.code, mem[24].toInt() and 0xff, "WD1 magic byte 2")
        assertEquals(0x00, mem[25].toInt() and 0xff, "WD1 magic byte 3")

        val reloadedLen = mem[26].toInt() and 0xff
        assertEquals(22, reloadedLen, "reloaded WD1 docLen == 22")
        val reloadedText = String(mem, 0x40, reloadedLen, Charsets.UTF_8)
        assertEquals("WolinHello world from ", reloadedText)
        for (i in 0 until 5) {
            assertEquals(0x13, mem[0xc0 + i].toInt() and 0xff, "reloaded attr[$i] == 0x13")
        }
        for (i in 5 until reloadedLen) {
            assertEquals(0x10, mem[0xc0 + i].toInt() and 0xff, "reloaded attr[$i] == 0x10")
        }

        // 6. Plain-text CRLF + TAB load
        val plainLen = mem[27].toInt() and 0xff
        assertEquals(0, mem[28].toInt() and 0xff, "plain text has no formatting")
        assertEquals(2, mem[29].toInt() and 0xff, "plain text has 2 lines")
        val plainText = String(mem, 0x140, plainLen, Charsets.UTF_8)
        assertEquals("Line1\nLine2  End", plainText)
    }
}
