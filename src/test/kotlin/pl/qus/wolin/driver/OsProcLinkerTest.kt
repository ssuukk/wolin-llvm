package pl.qus.wolin.driver

import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OsProcLinkerTest {

    private fun tempSource(prefix: String, body: String): Pair<java.nio.file.Path, java.nio.file.Path> {
        val dir = Files.createTempDirectory(prefix)
        val src = dir.resolve("main.kt")
        src.writeText(body.trimIndent())
        return dir to src
    }

    private fun uwordAt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    @Test fun `--os-kernel links with kernel ZP, fixed syscall table, and text at 0x0980`() {
        val (dir, src) = tempSource(
            "wolinc-os-kernel",
            """
            package wolin.os
            @zeropage volatile var counter: ubyte = 1
            var sink: ubyte^0x0400
            fun main() {
                sink = counter
                while (true) {}
            }
            """,
        )
        val prg = dir.resolve("kernel.prg")
        val rc = runCli(listOf("--os-kernel", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("kernel.prg.map").readText()
        assertTrue(map.contains("__basic_zp_end = 0x0050"), map)
        assertTrue(map.contains("__kernel_syscalls_start = 0x0900"), map)
        assertTrue(map.contains("__kernel_text_start = 0x0980"), map)
    }

    @Test fun `--os-kernel fails at link when resident code and data exceed 0x4FFF`() {
        val dir = Files.createTempDirectory("wolinc-os-kernel-overflow")
        val src = dir.resolve("main.kt")
        val decls = (0 until 120).joinToString("\n") { "volatile var pad$it: ubyte[200]" }
        val uses = (0 until 120).joinToString("\n") { "    sink = pad$it[0]" }
        src.writeText(
            """
            package wolin.os
            $decls
            var sink: ubyte^0x0400
            fun main() {
            $uses
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("kernel.prg")
        assertNotEquals(
            0,
            runCli(listOf("--os-kernel", "-o", prg.toString(), src.toString())),
        )
    }

    @Test fun `--os-proc emits WP header at 0x3000, code at 0x3010, and process ZP bounds`() {
        val (dir, src) = tempSource(
            "wolinc-os-proc",
            """
            package app
            @zeropage volatile var zpVar: ubyte = 7
            var xs: ubyte[4] = [1, 2, 3, 4]
            var sink: ubyte^0x0400
            fun main() {
                sink = xs[0] + zpVar
                while (true) {}
            }
            """,
        )
        val prg = dir.resolve("app.prg")
        val rc = runCli(listOf("--os-proc", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val bytes = prg.readBytes()
        assertEquals(0x00, bytes[0].toInt() and 0xff)
        assertEquals(0x50, bytes[1].toInt() and 0xff)
        assertEquals(0x57, bytes[2].toInt() and 0xff)
        assertEquals(0x50, bytes[3].toInt() and 0xff)
        assertEquals(0x01, bytes[4].toInt() and 0xff)
        assertEquals(0x00, bytes[5].toInt() and 0xff)
        val entry = uwordAt(bytes, 6)
        val loadEnd = uwordAt(bytes, 8)
        val memEnd = uwordAt(bytes, 10)
        val zpDataLma = uwordAt(bytes, 12)
        val zpDataSize = bytes[14].toInt() and 0xff
        assertEquals(0x5010, entry)
        assertTrue(loadEnd in 0x5010..0xC800, "loadEnd=$loadEnd")
        assertTrue(memEnd in loadEnd..0xC800, "memEnd=$memEnd loadEnd=$loadEnd")
        assertTrue(zpDataSize >= 1, "zpDataSize=$zpDataSize")
        assertTrue(
            zpDataLma >= 0x5010 && zpDataLma + zpDataSize <= loadEnd,
            "zpDataLma=$zpDataLma size=$zpDataSize loadEnd=$loadEnd",
        )
        val map = dir.resolve("app.prg.map").readText()
        assertTrue(Regex("""\n\s*50\s+[0-9a-f]+\s+[1-9]""").containsMatchIn(map), map)
        assertTrue(map.contains("__proc_header_start = 0x5000"), map)
        assertTrue(Regex("""\n\s*5010\s+5010\s+.*\.text""").containsMatchIn(map), map)
        assertTrue(map.contains("__proc_zp_start = 0x0050"), map)
        assertTrue(map.contains("__proc_zp_end = 0x0090"), map)
        assertTrue(map.contains("__zp_data_size"), map)
        assertTrue(map.contains("__zp_bss_size"), map)
    }

    @Test fun `--os-proc-hires sets flags bit 2, reserves holes, and enforces memEnd at least 0xC000`() {
        val (dir, src) = tempSource(
            "wolinc-os-proc-hires",
            """
            package app
            var xs: ubyte[4] = [1, 2, 3, 4]
            var sink: ubyte^0x0400
            fun main() {
                sink = xs[0]
                while (true) {}
            }
            """,
        )
        val prg = dir.resolve("app.prg")
        val rc = runCli(listOf("--os-proc-hires", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val bytes = prg.readBytes()
        assertEquals(0x00, bytes[0].toInt() and 0xff)
        assertEquals(0x50, bytes[1].toInt() and 0xff)
        assertEquals(0x57, bytes[2].toInt() and 0xff)
        assertEquals(0x50, bytes[3].toInt() and 0xff)
        assertEquals(0x04, bytes[5].toInt() and 0xff)
        val loadEnd = uwordAt(bytes, 8)
        val memEnd = uwordAt(bytes, 10)
        assertTrue(loadEnd <= 0x8000, "loadEnd=$loadEnd")
        assertEquals(0xC000, memEnd)
        val map = dir.resolve("app.prg.map").readText()
        assertTrue(map.contains("__hires_screen_start = 0x8000"), map)
        assertTrue(map.contains("__hires_screen_end = 0x8400"), map)
        assertTrue(map.contains("__hires_bitmap_start = 0xA000"), map)
        assertTrue(map.contains("__hires_bitmap_end = 0xC000"), map)
        assertTrue(map.contains("__proc_header_start = 0x5000"), map)
    }

    @Test fun `process profiles are mutually exclusive with each other and legacy profiles`() {
        val (dir, src) = tempSource("wolinc-os-proc-cli", "fun main() { }")
        val out = dir.resolve("t.prg")
        assertNotEquals(0, runCli(listOf("--os-proc", "--os-kernel", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-proc", "--os-proc-hires", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-proc", "--os", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-proc-hires", "--hires", "-o", out.toString(), src.toString())))
    }
}
