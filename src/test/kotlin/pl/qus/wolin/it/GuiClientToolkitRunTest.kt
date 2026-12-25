package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class GuiClientToolkitRunTest {

    @Test fun `formatting status IEC messages and app catalogue run on 6502`() {
        val dir = Files.createTempDirectory("wolinc-gui-toolkit-it")
        val src = dir.resolve("toolkit_test.kt")
        src.writeText(
            """
            package test.toolkit
            import wolin.gui.*
            import wolin.os.*

            var out: ubyte[220]^0xC000
            var dateBuf: ubyte[10]
            var timeBuf: ubyte[8]
            var dtBuf: ubyte[20]
            var tmp: ubyte[16]
            var msg: ubyte[40]
            var joined: ubyte[24]
            var sb = StatusBar(x = 0, y = 0, w = 100, maxChars = 10)
            var clock: GuiClock
            var src4: ubyte[4] = [a'W', a'X', a'Y', a'Z']
            var dirBuf: ubyte[2] = [a'8', a':']
            var nameBuf: ubyte[3] = [a'A', a'P', a'P']

            private noinline fun copyOut(off: ubyte, src: ubyte[], n: ubyte) {
                var i: ubyte = 0
                while (i < n) {
                    out[off + i] = src[i]
                    i++
                }
            }

            fun main() {
                // Date/time formatting.
                guiWriteDate(dateBuf, 0, 2026, 12, 24)
                copyOut(0, dateBuf, 10)
                guiWriteTime(timeBuf, 0, 7, 5, 9)
                copyOut(12, timeBuf, 8)
                clock.year = 2026
                clock.month = 12
                clock.day = 24
                clock.hour = 7
                clock.minute = 5
                clock.second = 9
                val dtLen: ubyte = guiWriteClockDateTime(dtBuf, clock)
                copyOut(22, dtBuf, dtLen)

                // Decimal formatting and truncation.
                var p: ubyte = guiBufSetStr(tmp, a"", 7)
                p = guiBufAppendDec(tmp, p, 0, 7)
                copyOut(44, tmp, 8)
                p = guiBufSetStr(tmp, a"", 7)
                p = guiBufAppendDec(tmp, p, 255, 7)
                copyOut(54, tmp, 8)
                p = guiBufSetStr(tmp, a"", 7)
                p = guiBufAppendDec(tmp, p, 65535, 4)
                copyOut(64, tmp, 8)

                // StatusBar enforces maxChars and NUL termination.
                sb.setText(a"0123456789ABCDEF")
                out[74] = sb.len
                copyOut(75, sb.buf, 11)
                sb.appendText(a"XYZ")
                out[86] = sb.len
                copyOut(87, sb.buf, 11)
                sb.setText(a"abc")
                sb.appendText(a"defgh")
                sb.appendDec(12345)
                out[98] = sb.len
                copyOut(99, sb.buf, 11)
                sb.setTextBytes(src4, 4)
                out[110] = sb.len
                copyOut(111, sb.buf, 5)

                // Shared IEC status / load-error messages.
                val n1: ubyte = iecFormatStatusMessage(msg, 31, 8, IEC_STATUS_NOT_PRESENT)
                copyOut(116, msg, 24)
                out[140] = n1
                val n2: ubyte = iecFormatStatusMessage(msg, 31, 8, IEC_STATUS_TIMEOUT)
                copyOut(141, msg, 24)
                out[165] = n2

                // Shared app catalogue and path join.
                out[166] = GUI_APP_COUNT
                out[167] = GUI_APPS[7].system
                val jl: ubyte = iecPathJoin(joined, 23, dirBuf, 2, nameBuf, 3)
                out[168] = jl
                copyOut(169, joined, jl)

                // Load-failure text mapping.
                val le4: ubyte = guiBufSetStr(msg, iecLoadErrorText(4), 31)
                out[179] = le4
                copyOut(180, msg, le4)
                val le1: ubyte = guiBufSetStr(msg, iecLoadErrorText(1), 31)
                out[204] = le1
                copyOut(205, msg, le1)
                out[230] = 0x55
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("toolkit_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                Path.of("stdlib/wolin/os/syscalls.kt").toString(),
                Path.of("stdlib/wolin/gui/syscalls.kt").toString(),
                Path.of("stdlib/wolin/gui/client/fmt.kt").toString(),
                Path.of("stdlib/wolin/gui/client/iec_client.kt").toString(),
                Path.of("stdlib/wolin/gui/client/app_catalog.kt").toString(),
                Path.of("stdlib/wolin/gui/client/batch.kt").toString(),
                Path.of("stdlib/wolin/gui/client/widget.kt").toString(),
                Path.of("stdlib/wolin/gui/client/clipboard.kt").toString(),
                Path.of("stdlib/wolin/gui/client/controls.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "toolkit helper test should compile")

        val mem = ViceRunner().run(prg, 0xC000, 0xC0E6, 3_000L).map { it.toInt() and 0xff }
        fun text(off: Int, len: Int): String =
            (0 until len).map { mem[off + it].toChar() }.joinToString("")

        assertEquals("2026-12-24", text(0, 10), "date format")
        assertEquals("07:05:09", text(12, 8), "time format")
        assertEquals("2026-12-24 07:05:09", text(22, 19), "date/time format")
        assertEquals("0", text(44, 1), "decimal zero")
        assertEquals(0, mem[45], "decimal NUL")
        assertEquals("255", text(54, 3), "decimal 255")
        assertEquals("6553", text(64, 4), "decimal truncation")
        assertEquals(0, mem[68], "truncated decimal NUL")

        assertEquals(10, mem[74], "StatusBar maxChars cap")
        assertEquals("0123456789", text(75, 10), "StatusBar setText")
        assertEquals(0, mem[85], "StatusBar NUL")
        assertEquals("0123456789", text(87, 10), "StatusBar appendText at cap")
        assertEquals("abcdefgh12", text(99, 10), "StatusBar appendText+appendDec")
        assertEquals(0, mem[109], "StatusBar NUL after appendDec")
        assertEquals("WXYZ", text(111, 4), "StatusBar setTextBytes")
        assertEquals(0, mem[115], "StatusBar setTextBytes NUL")

        assertEquals("IEC 8: not present", text(116, 18), "not-present status")
        assertEquals("IEC 8: timeout", text(141, 14), "timeout status")
        assertEquals(11, mem[166], "catalogue count")
        assertEquals(1, mem[167], "Prefs is a system app")
        assertEquals("8:/APP", text(169, 6), "path join")
        assertEquals(6, mem[168], "path join length")
        assertEquals(22, mem[179], "load error 4 length")
        assertEquals("Not a Wolin .wproc app", text(180, 22), "not a wproc message")
        assertEquals(21, mem[204], "load error 1 length")
        assertEquals("No free REU bank/task", text(205, 21), "no task message")
        assertEquals(0x55, mem[230], "sentinel")
    }
}
