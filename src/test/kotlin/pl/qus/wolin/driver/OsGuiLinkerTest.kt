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

class OsGuiLinkerTest {

    private fun tempSource(prefix: String, body: String): Pair<java.nio.file.Path, java.nio.file.Path> {
        val dir = Files.createTempDirectory(prefix)
        val src = dir.resolve("main.kt")
        src.writeText(body.trimIndent())
        return dir to src
    }

    private fun uwordAt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    @Test fun `--os-gui-kernel links with expanded ZP, GUI syscall region, and $6000 window metadata`() {
        val (dir, src) = tempSource(
            "wolinc-gui-kernel",
            """
            package wolin.os
            @zeropage volatile var counter: ubyte = 1
            var sink: ubyte^0x0200
            fun main() {
                sink = counter
                while (true) {}
            }
            """,
        )
        val prg = dir.resolve("gui_kernel.prg")
        val rc = runCli(listOf("--os-gui-kernel", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("gui_kernel.prg.map").readText()
        assertTrue(map.contains("__basic_zp_end = 0x0080"), map)
        assertTrue(map.contains("__os_proc_zp_start = 0x0080"), map)
        assertTrue(map.contains("__os_proc_zp_size = 0x007a") || map.contains("__os_proc_zp_size = 0x007A"), map)
        assertTrue(map.contains("__os_proc_window_base = 0x6000"), map)
        assertTrue(map.contains("__os_proc_window_end = 0xc000") || map.contains("__os_proc_window_end = 0xC000"), map)
        assertTrue(map.contains("__os_proc_min_bank = 5") || map.contains("__os_proc_min_bank = 0x5"), map)
        assertTrue(map.contains("__kernel_syscalls_start = 0x0900"), map)
        assertTrue(map.contains("__gui_syscalls_start = 0x0930"), map)
        assertTrue(map.contains("__kernel_text_start = 0x0980"), map)
    }

    @Test fun `--os-gui-kernel fails at link when resident code and data exceed 0x5FFF`() {
        val dir = Files.createTempDirectory("wolinc-gui-kernel-overflow")
        val src = dir.resolve("main.kt")
        val decls = (0 until 130).joinToString("\n") { "volatile var pad$it: ubyte[200]" }
        val uses = (0 until 130).joinToString("\n") { "    sink = pad$it[0]" }
        src.writeText(
            """
            package wolin.os
            $decls
            var sink: ubyte^0x0200
            fun main() {
            $uses
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("gui_kernel.prg")
        assertNotEquals(
            0,
            runCli(listOf("--os-gui-kernel", "-o", prg.toString(), src.toString())),
        )
    }

    @Test fun `--os-gui-proc emits WP header at 0x6000, flags bit 3, and ZP at 0x0080-0x00F9`() {
        val (dir, src) = tempSource(
            "wolinc-gui-proc",
            """
            package app
            @zeropage volatile var zpVar: ubyte = 9
            var xs: ubyte[4] = [3, 4, 5, 6]
            var sink: ubyte^0x0200
            fun main() {
                sink = xs[0] + zpVar
                while (true) {}
            }
            """,
        )
        val prg = dir.resolve("gui_app.prg")
        val rc = runCli(listOf("--os-gui-proc", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val bytes = prg.readBytes()
        // 2-byte PRG load address $6000
        assertEquals(0x00, bytes[0].toInt() and 0xff)
        assertEquals(0x60, bytes[1].toInt() and 0xff)
        // "WP" magic + ABI v1 + flags bit 3 (0x08)
        assertEquals(0x57, bytes[2].toInt() and 0xff)
        assertEquals(0x50, bytes[3].toInt() and 0xff)
        assertEquals(0x01, bytes[4].toInt() and 0xff)
        assertEquals(0x08, bytes[5].toInt() and 0xff)
        val entry = uwordAt(bytes, 6)
        val loadEnd = uwordAt(bytes, 8)
        val memEnd = uwordAt(bytes, 10)
        val zpDataLma = uwordAt(bytes, 12)
        val zpDataSize = bytes[14].toInt() and 0xff
        assertEquals(0x6010, entry)
        assertTrue(loadEnd in 0x6010..0xC000, "loadEnd=$loadEnd")
        assertTrue(memEnd in loadEnd..0xC000, "memEnd=$memEnd loadEnd=$loadEnd")
        assertTrue(zpDataSize >= 1, "zpDataSize=$zpDataSize")
        assertTrue(
            zpDataLma >= 0x6010 && zpDataLma + zpDataSize <= loadEnd,
            "zpDataLma=$zpDataLma size=$zpDataSize loadEnd=$loadEnd",
        )
        val map = dir.resolve("gui_app.prg.map").readText()
        assertTrue(Regex("""\n\s*80\s+[0-9a-f]+\s+[1-9]""").containsMatchIn(map), map)
        assertTrue(map.contains("__proc_header_start = 0x6000"), map)
        assertTrue(Regex("""\n\s*6010\s+6010\s+.*\.text""").containsMatchIn(map), map)
        assertTrue(map.contains("__proc_zp_start = 0x0080"), map)
        assertTrue(map.contains("__proc_zp_end = 0x00fa") || map.contains("__proc_zp_end = 0x00FA"), map)
    }

    @Test fun `GUI profiles are mutually exclusive with each other and legacy profiles`() {
        val (dir, src) = tempSource("wolinc-gui-cli", "fun main() { }")
        val out = dir.resolve("t.prg")
        assertNotEquals(0, runCli(listOf("--os-gui-kernel", "--os-gui-proc", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-kernel", "--os-kernel", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-proc", "--os-proc", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-proc", "--os", "-o", out.toString(), src.toString())))
    }
}
