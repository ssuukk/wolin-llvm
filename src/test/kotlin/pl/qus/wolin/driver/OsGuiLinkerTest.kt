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
        assertTrue(Regex("""\n\s*6010\s+6010\s+[0-9a-f]+\s+1\s+__wproc_start""").containsMatchIn(map), map)
        assertTrue(!map.contains("libcrt0.a"), "expected -nostartfiles without libcrt0.a:\n$map")
        assertTrue(!map.contains("crt0.o"), "expected -nostartfiles without crt0.o:\n$map")
        assertTrue(map.contains("__proc_zp_start = 0x0080"), map)
        assertTrue(map.contains("__proc_zp_end = 0x00fa") || map.contains("__proc_zp_end = 0x00FA"), map)
    }

    @Test fun `--os-gui-drv emits WMD1 header at 0x5D00, zero ZP, and enforces 768-byte cap`() {
        val (dir, src) = tempSource(
            "wolinc-gui-drv",
            """
            package wolin.gui.drv
            import wolin.gui.*

            @section(".wmd_meta")
            const val drvMeta: ubyte[10] = [
                0x4d, 0x44, 0x01, 0x00,
                a'T', a'E', a'S', a'T', a' ', a' '
            ]

            private var count: ubyte = 0

            fun drvInit() {
                count = 1
            }

            fun drvPoll() {
                count++
                guiDrvOutDx = 2
                guiDrvOutDy = -1
                guiDrvOutButtons = GuiMod.LMB
            }
            """,
        )
        val prg = dir.resolve("test_drv.prg")
        val rc = runCli(
            listOf(
                "--os-gui-drv", "-o", prg.toString(),
                "stdlib/wolin/gui/syscalls.kt",
                src.toString(),
            ),
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val bytes = prg.readBytes()
        assertTrue(bytes.size <= 2 + 768, "driver PRG exceeds 768-byte slot: ${bytes.size}")
        // 2-byte PRG load address $5D00
        assertEquals(0x00, bytes[0].toInt() and 0xff)
        assertEquals(0x5d, bytes[1].toInt() and 0xff)
        // JMP drvInit at $5D00, JMP drvPoll at $5D03
        assertEquals(0x4c, bytes[2].toInt() and 0xff)
        assertEquals(0x4c, bytes[5].toInt() and 0xff)
        val initTarget = uwordAt(bytes, 3)
        val pollTarget = uwordAt(bytes, 6)
        assertTrue(initTarget in 0x5d10 until 0x6000, "initTarget=$initTarget")
        assertTrue(pollTarget in 0x5d10 until 0x6000, "pollTarget=$pollTarget")
        // 'M','D', abi=1, flags=0, "TEST  " at $5D06..$5D0F
        assertEquals(0x4d, bytes[8].toInt() and 0xff)
        assertEquals(0x44, bytes[9].toInt() and 0xff)
        assertEquals(0x01, bytes[10].toInt() and 0xff)
        assertEquals('T'.code, bytes[12].toInt() and 0xff)

        // Overflow past 768 bytes must fail at link time
        val bigSrc = dir.resolve("big_drv.kt")
        bigSrc.writeText(
            """
            package wolin.gui.drv
            @section(".wmd_meta")
            const val drvMeta: ubyte[10] = [0x4d, 0x44, 1, 0, a'B', a'I', a'G', a' ', a' ', a' ']
            volatile var pad: ubyte[800]
            fun drvInit() { pad[0] = 1 }
            fun drvPoll() { pad[1] = pad[0] }
            """.trimIndent(),
        )
        val bigPrg = dir.resolve("big_drv.prg")
        assertNotEquals(0, runCli(listOf("--os-gui-drv", "-o", bigPrg.toString(), bigSrc.toString())))
    }

    @Test fun `--os-gui-proc emits REU ext for reu_rodata and ovl sections and enforces NOCROSSREFS`() {
        val (dir, src) = tempSource(
            "wolinc-gui-proc-ovl",
            """
            package app.ovl_link
            import wolin.gui.*

            @section(".reu_rodata")
            const val REU_TBL: ubyte[6] = [0x57, 0x4f, 0x4c, 0x49, 0x4e, 0x21]

            var sink: ubyte^0x0200
            var addrSink: uword^0x0202

            @section(".ovl0")
            private fun ovlZeroImpl(v: ubyte): ubyte {
                sink = v + 10
                return sink
            }

            @section(".ovl1")
            private fun ovlOneImpl(v: ubyte): ubyte {
                sink = v + 20
                return sink
            }

            fun main() {
                addrSink = addrOf(REU_TBL)
                val p0: ubyte = procOvlEnter(0)
                val a: ubyte = ovlZeroImpl(1)
                procOvlLeave(p0)
                val p1: ubyte = procOvlEnter(1)
                sink = ovlOneImpl(a)
                procOvlLeave(p1)
                while (true) {}
            }
            """,
        )
        val prg = dir.resolve("ovl_app.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc", "-o", prg.toString(),
                "stdlib/c64/reu.kt",
                "stdlib/wolin/gui/client/overlay.kt",
                src.toString(),
            ),
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val bytes = prg.readBytes()
        assertEquals(0x18, bytes[5].toInt() and 0xff, "flags must set GUI (0x08) | REU_EXT (0x10)")
        val loadEnd = uwordAt(bytes, 8)
        val memEnd = uwordAt(bytes, 10)
        val extSize = uwordAt(bytes, 16)
        assertTrue(loadEnd in 0x6010..0xB000, "resident loadEnd=$loadEnd must sit below $0xB000")
        assertTrue(memEnd in 0xB100..0xC000, "memEnd=$memEnd must cover overlay window")
        assertTrue(extSize > 6, "extSize=$extSize should hold .reu_rodata + .ovl0 + .ovl1")
        assertEquals(2 + (loadEnd - 0x6000) + extSize, bytes.size, "PRG size == 2 + resident + extSize")
        // First 6 bytes of REU ext must be REU_TBL ("WOLIN!")
        val extOff = 2 + (loadEnd - 0x6000)
        assertEquals("WOLIN!", String(bytes, extOff, 6, Charsets.US_ASCII))

        // Direct cross-overlay call (.ovl0 -> .ovl1) must be rejected by NOCROSSREFS
        val badSrc = dir.resolve("bad_cross.kt")
        badSrc.writeText(
            """
            package app.ovl_bad
            var sink: ubyte^0x0200
            @section(".ovl1") fun target(x: ubyte): ubyte { sink = x + 1; return sink }
            @section(".ovl0") fun caller(x: ubyte): ubyte { return target(x) }
            fun main() { sink = caller(3); while (true) {} }
            """.trimIndent(),
        )
        val badPrg = dir.resolve("bad_cross.prg")
        assertNotEquals(0, runCli(listOf("--os-gui-proc", "-o", badPrg.toString(), badSrc.toString())))
    }

    @Test fun `@section propagates to string and struct-table string payloads without leaking to resident rodata`() {
        val (dir, src) = tempSource(
            "wolinc-gui-ovl-strings",
            """
            package app.ovl_str
            import wolin.gui.*

            struct Entry {
                var label: string
                var id: ubyte
            }

            @section(".ovl0")
            const val OVL0_NAMES: string[2] = [a"SHARED_STR", a"ONLY_OVL0"]

            @section(".ovl0")
            const val OVL0_BYTES: ubyte[6] = a"HELLO"

            @section(".ovl1")
            const val OVL1_TABLE: Entry[2] = [
                [a"SHARED_STR", 7],
                [a"ONLY_OVL1", 9]
            ]

            var sink: ubyte^0x0200
            var dynIdx: ubyte^0x0201

            @section(".ovl0")
            private fun readOvl0(i: ubyte, k: ubyte): ubyte {
                val s: string = OVL0_NAMES[i]
                return s[k] + OVL0_BYTES[k]
            }

            @section(".ovl1")
            private fun readOvl1(i: ubyte, k: ubyte): ubyte {
                val s: string = OVL1_TABLE[i].label
                return s[k] + OVL1_TABLE[i].id
            }

            fun main() {
                val i: ubyte = dynIdx & 1
                val k: ubyte = dynIdx & 3
                val p0: ubyte = procOvlEnter(0)
                val a: ubyte = readOvl0(i, k)
                procOvlLeave(p0)
                val p1: ubyte = procOvlEnter(1)
                sink = a + readOvl1(i, k)
                procOvlLeave(p1)
            }
            """,
        )
        val prg = dir.resolve("ovl_str.prg")
        val rc = runCli(
            listOf(
                "--os-gui-proc", "-o", prg.toString(),
                "stdlib/c64/reu.kt",
                "stdlib/wolin/gui/client/overlay.kt",
                src.toString(),
            ),
        )
        assertEquals(0, rc, "overlay string tables (including duplicate literal across .ovl0/.ovl1) must link cleanly")
        val bytes = prg.readBytes()
        val loadEnd = uwordAt(bytes, 8)
        val residentLen = loadEnd - 0x6000
        val residentText = String(bytes, 2, residentLen, Charsets.ISO_8859_1)
        val extText = String(bytes, 2 + residentLen, bytes.size - 2 - residentLen, Charsets.ISO_8859_1)
        // None of the overlay string payloads may leak into resident RAM (.rodata).
        assertTrue(!residentText.contains("SHARED_STR"), "SHARED_STR leaked into resident image")
        assertTrue(!residentText.contains("ONLY_OVL0"), "ONLY_OVL0 leaked into resident image")
        assertTrue(!residentText.contains("HELLO"), "HELLO leaked into resident image")
        // All payloads must be present in the REU overlay extension (SHARED_STR twice: once in .ovl0, once in .ovl1).
        val firstShared = extText.indexOf("SHARED_STR")
        val secondShared = extText.indexOf("SHARED_STR", firstShared + 1)
        assertTrue(firstShared >= 0 && secondShared > firstShared, "expected separate SHARED_STR copies in .ovl0 and .ovl1")
        assertTrue(extText.contains("ONLY_OVL0"), "ONLY_OVL0 missing from overlay extension")
        assertTrue(extText.contains("HELLO"), "HELLO missing from overlay extension")
    }

    @Test fun `GUI profiles are mutually exclusive with each other and other profiles`() {
        val (dir, src) = tempSource("wolinc-gui-cli", "fun main() { }")
        val out = dir.resolve("t.prg")
        assertNotEquals(0, runCli(listOf("--os-gui-kernel", "--os-gui-proc", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-kernel", "--os-gui-drv", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-proc", "--os-gui-drv", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-kernel", "--os", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-proc", "--os", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os-gui-kernel", "--hires", "-o", out.toString(), src.toString())))
    }
}
