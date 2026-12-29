package pl.qus.wolin.driver

import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MapSizeReportTest {

    private val procWlibMap = """
             VMA      LMA     Size Align Out     In      Symbol
               0        0        0     1 __proc_ram_limit = DEFINED(__wlib_enabled) ? 0xA000 : 0xC000
            6000     6000       10     1 .wproc_header
            6010     6010     2000     1 .text
            6010     6010       40     1         /tmp/app.lto.o:(.text.smallFn)
            6010     6010       40     1                 app.smallFn
            6050     6050      300     1         /tmp/app.lto.o:(.text.bigFn)
            6050     6050      300     1                 app.bigFn
            8010     8010      100     1 .rodata
            8010     8010      100     1         /tmp/app.lto.o:(.rodata.tbl)
            8010     8010      100     1                 app.tbl
            8110     8110       20     1 .data
            8130     8130        0     1 __proc_load_end = .
            8130     8130      400     1 .bss
            8130     8130      200     1         /tmp/app.lto.o:(.bss.buf)
            8130     8130      200     1                 app.buf
            8530     8530      100     1 .noinit
            8530     8530        0     1         __noinit_start = .
            8630     8630        0     1         __noinit_end = .
            c000     c000       80     1 .reu_rodata
           19000    19000      c00     1 .ovl0
           19000    19000      c00     1         /tmp/app.lto.o:(.ovl0)
           19000    19000      500     1                 app.drawOvl__ovl_body
           19500    19500      700     1                 app.redrawOvl__ovl_body
           29000    29000      800     1 .ovl1
           29000    29000      800     1         /tmp/app.lto.o:(.ovl1)
           29000    29000      800     1                 app.evalOvl__ovl_body
               0        0      bf0     4 .symtab
    """.trimIndent()

    private val overflowingWlibMap = """
             VMA      LMA     Size Align Out     In      Symbol
            a000     a000       3a     1 .wlib_header
            a03a     a03a     2100     1 .text
            a03a     a03a      800     1         /tmp/lib.lto.o:(.text.hugeFn)
            a03a     a03a      800     1                 wolin.fixdec.hugeFn
            a83a     a83a      400     1         /tmp/lib.lto.o:(.text.medFn)
            a83a     a83a      400     1                 wolin.fixdec.medFn
            c13a     c13a       20     1 .rodata
            c15a     c15a        0     1 __wlib_end = .
            c15a     c15a        0     1 .data
            c15a     c15a        0     1 .bss
            c15a     c15a        0     1 .noinit
    """.trimIndent()

    private val overflowingOvlMap = """
             VMA      LMA     Size Align Out     In      Symbol
            6000     6000       10     1 .wproc_header
            6010     6010     1800     1 .text
            7810     7810        0     1 __proc_load_end = .
            7810     7810      200     1 .bss
            7a10     7a10        0     1 .noinit
            7a10     7a10        0     1         __noinit_end = .
           19000    19000     1150     1 .ovl0
           19000    19000     1150     1         /tmp/app.lto.o:(.ovl0)
           19000    19000      900     1                 app.giantOvlFn__ovl_body
           19900    19900      850     1                 app.otherOvlFn__ovl_body
    """.trimIndent()

    @Test fun `parses normal os-gui-proc wlib map with sections overlays and symbols`() {
        val summary = MapSizeReport.parse(procWlibMap)
        assertEquals(0x2000, summary.textSize)
        assertEquals(0x100, summary.rodataSize)
        assertEquals(0x20, summary.dataSize)
        assertEquals(0x400, summary.bssSize)
        assertEquals(0x100, summary.noinitSize)
        assertEquals(0x80, summary.reuRodataSize)
        assertEquals(0xC00, summary.overlaySizes[0])
        assertEquals(0x800, summary.overlaySizes[1])
        assertEquals(0x80 + 0xC00 + 0x800, summary.extLen)
        assertEquals(0x8130L, summary.procLoadEnd)
        assertEquals(0x8630L, summary.noinitEnd)

        val report = MapSizeReport.format(summary, BuildMode.OS_GUI_PROC_WLIB)
        assertTrue(report.contains(".text"), report)
        assertTrue(report.contains(".ovl0"), report)
        assertTrue(report.contains(".ovl1"), report)
        assertTrue(report.contains("\$9000"), "Should report \$9000 resident limit with overlays + wlib:\n$report")
        assertTrue(report.contains("0x3F80") || report.contains("\$3F80") || report.contains("16256"), report)
        assertTrue(report.contains("app.bigFn"), report)
        assertTrue(report.contains("app.redrawOvl__ovl_body"), report)
        // Top symbols sorted descending: bigFn (0x300) appears before buf (0x200) and smallFn (0x40)
        assertTrue(report.indexOf("app.bigFn") < report.indexOf("app.smallFn"), report)
        assertTrue(report.indexOf("app.redrawOvl__ovl_body") < report.indexOf("app.drawOvl__ovl_body"), report)
    }

    @Test fun `formats overflowing wlib map with negative headroom and top symbols`() {
        val summary = MapSizeReport.parse(overflowingWlibMap)
        assertEquals(0xC15AL, summary.wlibEnd)
        assertEquals(0x2100, summary.textSize)
        assertEquals(0x20, summary.rodataSize)

        val report = MapSizeReport.format(summary, BuildMode.OS_GUI_LIB)
        assertTrue(report.contains("8192"), "Should show 8192 B limit:\n$report")
        assertTrue(report.contains("OVERFLOW"), "Should flag overflow:\n$report")
        assertTrue(report.contains("wolin.fixdec.hugeFn"), report)
        assertTrue(report.indexOf("wolin.fixdec.hugeFn") < report.indexOf("wolin.fixdec.medFn"), report)
    }

    @Test fun `formats overflowing overlay map highlighting ovl0 overflow`() {
        val summary = MapSizeReport.parse(overflowingOvlMap)
        assertEquals(0x1150, summary.overlaySizes[0])

        val report = MapSizeReport.format(summary, BuildMode.OS_GUI_PROC_WLIB)
        assertTrue(report.contains(".ovl0"), report)
        assertTrue(report.contains("OVERFLOW"), "Should flag .ovl0 overflow above 4096 B:\n$report")
        assertTrue(report.contains("app.giantOvlFn__ovl_body"), report)
    }

    @Test fun `cli --size-report prints section breakdown and top symbols to stdout`() {
        val dir = Files.createTempDirectory("wolinc-sizereport")
        val origOut = System.out
        val captured = ByteArrayOutputStream()
        try {
            val src = dir.resolve("hello.kt")
            src.writeText(
                """
                var count: ubyte = 0
                fun main() {
                    count = count + 1
                }
                """.trimIndent(),
            )
            val out = dir.resolve("hello.prg")
            System.setOut(PrintStream(captured))
            val rc = runCli(listOf("--size-report", "-o", out.toString(), src.toString()))
            assertEquals(0, rc, "CLI with --size-report should succeed")
            val text = captured.toString()
            assertTrue(text.contains("Wolin Size Report"), text)
            assertTrue(text.contains(".text"), text)
            assertTrue(text.contains("Top "), text)
        } finally {
            System.setOut(origOut)
            dir.toFile().deleteRecursively()
        }
    }
}
