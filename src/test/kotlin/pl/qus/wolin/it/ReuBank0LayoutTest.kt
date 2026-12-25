package pl.qus.wolin.it

import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards the REU Bank 0 memory map shared by BOOT, the resident kernel,
 * build.sh and the generated assets.
 *
 * The boot path used to live at $9980, inside the SYSFONT icon area. Loading
 * SYSFONT overwrote it, so launchers and START fell back to cwd-relative
 * filenames. These tests fail if an asset grows into another region or a
 * production constant drifts away from the documented map.
 */
class ReuBank0LayoutTest {

    private data class Region(val name: String, val start: Int, val endExclusive: Int)

    private val bamStart = 0x0100
    private val bamEnd = 0x2100          // 32 BAM pages: $0100-$20FF
    private val filePickReqStart = 0x7E00
    private val filePickResStart = 0x7E40
    private val filePickBlockBytes = 64
    private val bootPathStart = 0x7F80
    private val bootPathBytes = 96
    private val fontBase = 0x8000
    private val iconsBase = 0x9800
    private val iconCount = 9
    private val iconBytes = 24 * 16 / 8  // 24x16 1bpp
    private val keymapBase = 0x9A00
    private val keymapBytes = 528
    private val mouseBase = 0x9D00
    private val mouseBytes = 768
    private val clipHdrBase = 0xA000
    private val clipHdrBytes = 16
    private val clipDataBase = 0xA010
    private val clipDataBytes = 4096

    private fun layoutConst(path: String, name: String): Int {
        val text = Path.of(path).readText()
        val re = Regex("""\b${Regex.escape(name)}\s*(?::\s*uword)?\s*=\s*(0x[0-9A-Fa-f]+)""")
        val match = re.find(text)
            ?: error("$name constant not found in $path")
        return match.groupValues[1].removePrefix("0x").toInt(16)
    }

    @Test fun `Bank 0 assets and boot path do not overlap`() {
        val font = Path.of("examples/gui_os/sysfont.bin").readBytes()
        val keymap = Path.of("examples/gui_os/keymap_us.bin").readBytes()
        val mousePrg = Path.of("examples/gui_os/drv_1351.prg").readBytes()
        assertTrue(mousePrg.size > 2, "M1351 must include a 2-byte PRG load header")
        val mouse = mousePrg.copyOfRange(2, mousePrg.size)

        assertEquals('W'.code, font[0].toInt() and 0xff, "SYSFONT must start with WFN1 magic 'W'")
        assertEquals('F'.code, font[1].toInt() and 0xff, "SYSFONT must start with WFN1 magic 'F'")
        assertEquals(keymapBytes, keymap.size, "WKM1 keymap must be exactly 528 bytes")
        assertTrue(mouse.size <= mouseBytes, "M1351 payload exceeds 768-byte WMD1 slot")

        // SYSFONT carries the font followed by the 9 launcher/desktop icons.
        val iconsEnd = iconsBase + iconCount * iconBytes
        assertTrue(
            fontBase + font.size >= iconsEnd,
            "SYSFONT is too short for 9 icons: end=0x${(fontBase + font.size).toString(16)}, iconsEnd=0x${iconsEnd.toString(16)}",
        )
        assertTrue(
            fontBase + font.size <= keymapBase,
            "SYSFONT end 0x${(fontBase + font.size).toString(16)} overlaps WKM1 at 0x${keymapBase.toString(16)}",
        )
        assertTrue(keymapBase + keymap.size <= mouseBase, "WKM1 overlaps WMD1 slot")
        assertTrue(mouseBase + mouseBytes <= 0x10000, "WMD1 slot exceeds Bank 0")

        val regions = listOf(
            Region("reu_heap BAM", bamStart, bamEnd),
            Region("FILE_PICK_REQ", filePickReqStart, filePickReqStart + filePickBlockBytes),
            Region("FILE_PICK_RES", filePickResStart, filePickResStart + filePickBlockBytes),
            Region("BOOT_PATH", bootPathStart, bootPathStart + bootPathBytes),
            Region("SYSFONT", fontBase, fontBase + font.size),
            Region("KEYMAP_US", keymapBase, keymapBase + keymap.size),
            Region("M1351", mouseBase, mouseBase + mouse.size),
            Region("CLIP_HDR", clipHdrBase, clipHdrBase + clipHdrBytes),
            Region("CLIP_DATA", clipDataBase, clipDataBase + clipDataBytes),
        ).sortedBy { it.start }
        assertTrue(clipDataBase + clipDataBytes <= 0x10000, "OS clipboard exceeds Bank 0")

        for (i in 0 until regions.size - 1) {
            val a = regions[i]
            val b = regions[i + 1]
            assertTrue(
                a.endExclusive <= b.start,
                "${a.name} [0x${a.start.toString(16)}..0x${a.endExclusive.toString(16)}) overlaps " +
                    "${b.name} [0x${b.start.toString(16)}..0x${b.endExclusive.toString(16)})",
            )
        }
    }

    @Test fun `production constants and asset loaders match the Bank 0 layout`() {
        assertEquals(bootPathStart, layoutConst("examples/gui_os/boot.kt", "BOOT_PATH_REU_OFF"))
        assertEquals(filePickReqStart, layoutConst("stdlib/wolin/gui/syscalls.kt", "GUI_FILE_PICK_REQ_REU_OFF"))
        assertEquals(filePickResStart, layoutConst("stdlib/wolin/gui/syscalls.kt", "GUI_FILE_PICK_RES_REU_OFF"))
        assertEquals(fontBase, layoutConst("stdlib/wolin/gui/font_reu.kt", "GUI_FONT_REU_BASE"))
        assertEquals(iconsBase, layoutConst("stdlib/wolin/gui/desktop.kt", "GUI_ICON_REU_BASE"))
        assertEquals(iconsBase, layoutConst("examples/gui_os/app_launcher.kt", "ICON_REU_BASE"))
        assertEquals(keymapBase, layoutConst("stdlib/wolin/gui/syscalls.kt", "GUI_KEYMAP_REU_OFF"))
        assertEquals(mouseBase, layoutConst("stdlib/wolin/gui/syscalls.kt", "GUI_MOUSE_REU_OFF"))
        assertEquals(clipHdrBase, layoutConst("stdlib/wolin/gui/syscalls.kt", "GUI_CLIP_HDR_REU_OFF"))
        assertEquals(clipDataBase, layoutConst("stdlib/wolin/gui/syscalls.kt", "GUI_CLIP_DATA_REU_OFF"))

        val iecIo = Path.of("stdlib/wolin/gui/iec_io.kt").readText()
        val bootPathRead = Regex("""swapIn\(dst,\s*udword\(0,\s*(0x[0-9A-Fa-f]+)\),\s*(\d+)\)""")
            .find(iecIo)
            ?: error("BOOT_PATH swapIn not found in iec_io.kt")
        assertEquals(bootPathStart, bootPathRead.groupValues[1].removePrefix("0x").toInt(16))
        assertEquals(bootPathBytes, bootPathRead.groupValues[2].toInt())

        val bootSource = Path.of("examples/gui_os/boot.kt").readText()
        val loads = Regex("""loadToReu\(0,\s*(0x[0-9A-Fa-f]+),\s*addrOf\(fn(\w+)\)""")
            .findAll(bootSource)
            .associate { it.groupValues[2] to it.groupValues[1].removePrefix("0x").toInt(16) }
        assertEquals(fontBase, loads["Font"], "BOOT must load SYSFONT at the font base")
        assertEquals(keymapBase, loads["Keymap"], "BOOT must load keymap at the WKM1 base")
        assertEquals(mouseBase, loads["MouseDrv"], "BOOT must load mouse driver at the WMD1 base")

        val build = Path.of("examples/gui_os/build.sh").readText()
        val packed = Regex("""reu\[(0x[0-9A-Fa-f]+):(0x[0-9A-Fa-f]+)\s*\+\s*len\((font|keymap|drv)\)]""")
            .findAll(build)
            .associate { it.groupValues[3] to it.groupValues[1].removePrefix("0x").toInt(16) }
        assertEquals(fontBase, packed["font"], "build.sh must pack sysfont at the font base")
        assertEquals(keymapBase, packed["keymap"], "build.sh must pack keymap at the WKM1 base")
        assertEquals(mouseBase, packed["drv"], "build.sh must pack mouse driver at the WMD1 base")
    }
}
