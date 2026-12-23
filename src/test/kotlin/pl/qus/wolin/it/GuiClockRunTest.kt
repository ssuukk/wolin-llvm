package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/**
 * Real-6502 tests for the shared GUI wall-clock helpers in
 * `stdlib/wolin/gui/syscalls.kt`: set/read, calendar rollover, leap years,
 * and `T-RI` ISO line parsing.
 */
class GuiClockRunTest {

    @Test fun `wall clock sets reads rolls over leap days and parses ISO time`() {
        val dir = Files.createTempDirectory("wolinc-clock-it")
        val src = dir.resolve("clock_test.kt")
        src.writeText(
            """
            package test.clock
            import wolin.gui.*

            var out: ubyte[48]^0x0200
            var c: GuiClock
            private var isoOk: ubyte[24] = [
                0x32,0x30,0x32,0x36,0x2d,0x31,0x32,0x2d,0x32,0x33,0x54,
                0x31,0x34,0x3a,0x33,0x30,0x3a,0x30,0x35,0x20,0x53,0x41,
                0x54,0x0d
            ]
            private var isoBad: ubyte[22] = [
                0x33,0x31,0x2c,0x53,0x59,0x4e,0x54,0x41,0x58,0x20,0x45,
                0x52,0x52,0x4f,0x52,0x2c,0x30,0x30,0x2c,0x30,0x30,0x0d
            ]

            private noinline fun tickOne() {
                if (guiClockTryLock()) {
                    guiClockTickSecond()
                    guiClockUnlock()
                }
            }

            private noinline fun store(off: ubyte) {
                out[off] = c.year.lo
                out[off + 1] = c.year.hi
                out[off + 2] = c.month
                out[off + 3] = c.day
                out[off + 4] = c.hour
                out[off + 5] = c.minute
                out[off + 6] = c.second
                out[off + 7] = c.valid
            }

            fun main() {
                // 2026-12-31 23:59:59 -> 2027-01-01 00:00:00
                guiClockWrite(2026, 12, 31, 23, 59, 59)
                tickOne()
                guiClockRead(c)
                store(0)

                // 2028-02-28 23:59:59 -> 2028-02-29 00:00:00 (leap)
                guiClockWrite(2028, 2, 28, 23, 59, 59)
                tickOne()
                guiClockRead(c)
                store(8)

                // 2028-02-29 23:59:59 -> 2028-03-01 00:00:00
                guiClockWrite(2028, 2, 29, 23, 59, 59)
                tickOne()
                guiClockRead(c)
                store(16)

                // 2027-02-28 23:59:59 -> 2027-03-01 00:00:00 (non-leap)
                guiClockWrite(2027, 2, 28, 23, 59, 59)
                tickOne()
                guiClockRead(c)
                store(24)

                // Valid ISO line parses into the clock.
                out[32] = if (guiClockParseIso(isoOk, 24, c)) 1 else 0
                store(34)
                // Reject a DOS error line.
                out[42] = if (guiClockParseIso(isoBad, 22, c)) 1 else 0
                out[43] = 0x77
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("clock_test.prg")
        val rc = runCli(
            listOf(
                "-o", prg.toString(),
                Path.of("stdlib/wolin/gui/syscalls.kt").toString(),
                src.toString(),
            ),
        )
        assertEquals(0, rc, "clock helper test should compile")

        val mem = ViceRunner().run(prg, 0x0200, 0x022F, 3_000L)
            .map { it.toInt() and 0xff }

        fun assertClock(off: Int, year: Int, month: Int, day: Int, hour: Int, min: Int, sec: Int) {
            assertEquals(year and 0xff, mem[off], "year lo at $off")
            assertEquals(year shr 8, mem[off + 1], "year hi at $off")
            assertEquals(month, mem[off + 2], "month at $off")
            assertEquals(day, mem[off + 3], "day at $off")
            assertEquals(hour, mem[off + 4], "hour at $off")
            assertEquals(min, mem[off + 5], "minute at $off")
            assertEquals(sec, mem[off + 6], "second at $off")
            assertEquals(1, mem[off + 7], "valid at $off")
        }

        assertClock(0, 2027, 1, 1, 0, 0, 0)
        assertClock(8, 2028, 2, 29, 0, 0, 0)
        assertClock(16, 2028, 3, 1, 0, 0, 0)
        assertClock(24, 2027, 3, 1, 0, 0, 0)
        assertEquals(1, mem[32], "ISO line should parse")
        assertClock(34, 2026, 12, 23, 14, 30, 5)
        assertEquals(0, mem[42], "DOS error line should be rejected")
        assertEquals(0x77, mem[43], "done sentinel")
    }
}
