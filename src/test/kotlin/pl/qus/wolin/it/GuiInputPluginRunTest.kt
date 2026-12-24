package pl.qus.wolin.it

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner

/**
 * VICE 6502 integration tests for pluggable UTF-8 keyboard layouts (WKM1 in
 * REU Bank 0:$9A00) and GEOS-style fixed-slot mouse drivers (WMD1 at $5D00).
 */
class GuiInputPluginRunTest {

    @Test fun `hot-swaps WKM1 UTF-8 keymaps (fallback, PL, DE) and WMD1 resident mouse drivers`() {
        val dir = Files.createTempDirectory("wolinc-gui-input-plugin")
        val stdlib = Path.of("stdlib")

        // 1. Generate PL and DE WKM1 keymaps via tools/gen_keymap.py.
        val gen = ProcessBuilder(
            "python3", "tools/gen_keymap.py", "--out-dir", dir.toString(), "--layouts", "pl", "de",
        ).redirectErrorStream(true).start()
        assertEquals(0, gen.waitFor(), "gen_keymap.py failed")
        val kmPl = Files.readAllBytes(dir.resolve("keymap_pl.bin"))
        val kmDe = Files.readAllBytes(dir.resolve("keymap_de.bin"))
        assertEquals(528, kmPl.size)
        assertEquals(528, kmDe.size)

        // 2. Compile real M1351 driver + synthetic hot-swap test driver with --os-gui-drv.
        val drv1351Prg = dir.resolve("drv_1351.prg")
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-drv", "-o", drv1351Prg.toString(),
                    stdlib.resolve("c64/cia.kt").toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    stdlib.resolve("wolin/gui/joystick.kt").toString(),
                    "examples/gui_os/drivers/drv_1351.kt",
                ),
            ),
            "drv_1351 failed to build",
        )
        val drv1351Payload = Files.readAllBytes(drv1351Prg).copyOfRange(2, Files.readAllBytes(drv1351Prg).size)
        assertTrue(drv1351Payload.size in 16..768, "drv_1351 payload=${drv1351Payload.size}")

        // All three drivers share the joystick delta helper and must fit the slot.
        for (drvName in listOf("drv_joy2", "drv_amiga")) {
            val drvPrg = dir.resolve("$drvName.prg")
            assertEquals(
                0,
                runCli(
                    listOf(
                        "--os-gui-drv", "-o", drvPrg.toString(),
                        stdlib.resolve("c64/cia.kt").toString(),
                        stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                        stdlib.resolve("wolin/gui/joystick.kt").toString(),
                        "examples/gui_os/drivers/$drvName.kt",
                    ),
                ),
                "$drvName failed to build",
            )
            val payload = Files.readAllBytes(drvPrg).copyOfRange(2, Files.readAllBytes(drvPrg).size)
            assertTrue(payload.size in 16..768, "$drvName payload=${payload.size}")
        }

        val customDrvSrc = dir.resolve("drv_custom.kt")
        customDrvSrc.writeText(
            """
            package wolin.gui.drv
            import wolin.gui.*

            @section(".wmd_meta")
            const val drvMeta: ubyte[10] = [
                0x4d, 0x44, 0x01, 0x00,
                a'C', a'U', a'S', a'T', a'O', a'M'
            ]

            private var stepX: byte = 0

            fun drvInit() {
                stepX = 7
            }

            fun drvPoll() {
                guiDrvOutDx = stepX
                guiDrvOutDy = -3
                guiDrvOutButtons = GuiMod.LMB
            }
            """.trimIndent(),
        )
        val customDrvPrg = dir.resolve("drv_custom.prg")
        assertEquals(
            0,
            runCli(
                listOf(
                    "--os-gui-drv", "-o", customDrvPrg.toString(),
                    stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                    customDrvSrc.toString(),
                ),
            ),
            "drv_custom failed to build",
        )
        val customDrvPayload = Files.readAllBytes(customDrvPrg).copyOfRange(2, Files.readAllBytes(customDrvPrg).size)
        assertTrue(customDrvPayload.size in 16..768, "drv_custom payload=${customDrvPayload.size}")

        // Pack staging blobs into REU Bank 2 (unused in this kernel-only test):
        //   Bank 2:$0000 = KEYMAP_PL (528 B)
        //   Bank 2:$0400 = KEYMAP_DE (528 B)
        //   Bank 2:$0800 = drv_1351 payload (up to 768 B)
        //   Bank 2:$0C00 = drv_custom payload (up to 768 B)
        val reu = ByteArray(512 * 1024)
        System.arraycopy(kmPl, 0, reu, (2 shl 16) + 0x0000, kmPl.size)
        System.arraycopy(kmDe, 0, reu, (2 shl 16) + 0x0400, kmDe.size)
        System.arraycopy(drv1351Payload, 0, reu, (2 shl 16) + 0x0800, drv1351Payload.size)
        System.arraycopy(customDrvPayload, 0, reu, (2 shl 16) + 0x0c00, customDrvPayload.size)
        val reuFile = dir.resolve("plugin_test.reu").toAbsolutePath()
        Files.write(reuFile, reu)

        val mainSrc = dir.resolve("plugin_kernel.kt")
        mainSrc.writeText(
            """
            package test.gui_input_plugin
            import c64.cia.*
            import c64.reu.*
            import wolin.gui.*
            import wolin.os.*

            var out: ubyte[48]^0xc000

            fun main() {
                // Disable CIA1 timer IRQs before using $0300-$063F (guiSysBatchBuf)
                // without a live OS IRQ handler (guiSysBatchBuf overlaps KERNAL $0314).
                osIrqDisable()
                cia1InterruptControl = 0x7f
                guiInputInit()

                // 1. Blank REU Bank 0 -> built-in 64-byte fallback active
                out[0] = guiKbdDecode(10, 0).lo              // 'a' (0x61)
                out[1] = guiKbdDecode(10, GuiMod.SHIFT).lo   // 'A' (0x41)
                out[2] = guiKbdDecode(7, GuiMod.SHIFT).lo    // CRSR-U (0x80)
                val info0: bool = guiInputGetKeymapInfo()
                out[3] = if (info0) guiSysBatchBuf[4] else 0 // 'F' ("FALLBACK")

                // 2. Hot-swap Polish UTF-8 keymap (KEYMAP_PL) via sysGuiInputCtrl
                swapIn(0x0300, udword(2, 0x0000), 528)
                out[4] = if (guiInputLoadKeymap(528)) 1 else 0
                guiInputGetKeymapInfo()
                out[5] = guiSysBatchBuf[4] // 'P'
                out[6] = guiSysBatchBuf[5] // 'L'

                val plA: uword = guiKbdDecode(10, GuiMod.CBM)                  // 'ą' = U+0105
                val plBigA: uword = guiKbdDecode(10, GuiMod.CBM | GuiMod.SHIFT) // 'Ą' = U+0104
                val plL: uword = guiKbdDecode(42, GuiMod.CBM)                  // 'ł' = U+0142
                val plO: uword = guiKbdDecode(38, GuiMod.CBM)                  // 'ó' = U+00F3
                out[7] = plA.lo
                out[8] = plA.hi
                out[9] = plBigA.lo
                out[10] = plBigA.hi
                out[11] = plL.lo
                out[12] = plL.hi
                out[13] = plO.lo
                out[14] = plO.hi

                var utf: ubyte[3]
                out[15] = guiUtf8Encode(plA, utf) // 2 bytes: C4 85
                out[16] = utf[0]
                out[17] = utf[1]

                // Verify U+010D ('č', lo == 0x0D == GuiKey.RETURN) does NOT match guiEventKeyCode!
                var ev: GuiEvent
                ev.type = GuiEventType.KEY_DOWN
                ev.param = 0x010d
                out[18] = guiEventKeyCode(ev)      // must be 0
                val kc: uword = guiEventKeyChar(ev)
                out[19] = kc.lo                    // 0x0D
                out[20] = kc.hi                    // 0x01

                // 3. Hot-swap German QWERTZ keymap (KEYMAP_DE)
                swapIn(0x0300, udword(2, 0x0400), 528)
                out[21] = if (guiInputLoadKeymap(528)) 1 else 0
                out[22] = guiKbdDecode(12, 0).lo             // Z key -> 'y'
                out[23] = guiKbdDecode(25, 0).lo             // Y key -> 'z'
                out[24] = guiKbdDecode(45, 0).lo             // ':' key -> 'ö' (0xF6)
                out[25] = guiKbdDecode(45, GuiMod.SHIFT).lo  // Shift+':' -> 'Ö' (0xD6)
                out[26] = guiKbdDecode(43, 0).lo             // '-' key -> 'ß' (0xDF)

                // 4. Hot-swap WMD1 mouse driver: M1351 first, then CUSTOM
                swapIn(0x0300, udword(2, 0x0800), ${drv1351Payload.size})
                out[27] = if (guiInputLoadMouse(${drv1351Payload.size})) 1 else 0
                guiInputGetMouseInfo()
                out[28] = guiSysBatchBuf[4] // '1'
                out[29] = guiSysBatchBuf[5] // '3'

                swapIn(0x0300, udword(2, 0x0c00), ${customDrvPayload.size})
                out[30] = if (guiInputLoadMouse(${customDrvPayload.size})) 1 else 0
                guiInputGetMouseInfo()
                out[31] = guiSysBatchBuf[4] // 'C'
                out[32] = guiSysBatchBuf[5] // 'U'

                // Poll once with CUSTOM driver (+7, -3) starting from (160, 100) -> (167, 97)
                guiCursorSetPos(160, 100)
                guiInputPollOnce()
                out[33] = guiCursorX.lo // 167
                out[34] = guiCursorY    // 97

                // Shared joystick mapping: packed word has hi=dy, lo=dx.
                val jdLeft: uword = joystickDelta(JoystickButton.LEFT, 2)
                out[35] = jdLeft.lo        // 0xfe (-2)
                out[36] = jdLeft.hi        // 0
                val jdDown: uword = joystickDelta(JoystickButton.DOWN, 3)
                out[37] = jdDown.lo        // 0
                out[38] = jdDown.hi        // 3

                out[47] = 0xaa
                while (true) {}
            }
            """.trimIndent(),
        )

        val prg = dir.resolve("plugin_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-input-plugin-ir")
        try {
            val inputs = listOf(
                stdlib.resolve("c64/cia.kt"),
                stdlib.resolve("c64/vic.kt"),
                stdlib.resolve("c64/sid.kt"),
                stdlib.resolve("c64/reu.kt"),
                stdlib.resolve("c64/ultimate.kt"),
                stdlib.resolve("wolin/os/kernel.kt"),
                stdlib.resolve("wolin/os/sync.kt"),
                stdlib.resolve("wolin/os/mailbox.kt"),
                stdlib.resolve("wolin/os/loader.kt"),
                stdlib.resolve("wolin/os/syscall_impl.kt"),
                stdlib.resolve("wolin/os/syscalls.kt"),
                stdlib.resolve("wolin/gui/vic_bank3.kt"),
                stdlib.resolve("wolin/gui/cursor_sprites.kt"),
                stdlib.resolve("wolin/gui/syscalls.kt"),
                stdlib.resolve("wolin/gui/events.kt"),
                stdlib.resolve("wolin/gui/input_driver.kt"),
                stdlib.resolve("wolin/gui/joystick.kt"),
                stdlib.resolve("wolin/gui/syscall_impl.kt"),
                mainSrc,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = prg,
                sdk = sdk,
                workDir = workDir,
                osGuiKernel = true,
            ) ?: error("failed to compile plugin_kernel.prg")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                prg, 0xc000, 0xc02f, 4_000L,
                listOf("-reu", "-reusize", "512", "-reuimage", reuFile.toString(), "-autostartprgmode", "1"),
            )
            val d = mem.map { it.toInt() and 0xff }
            assertEquals(0xaa, d[47], "sentinel missing; dump=$d")

            // 1. Fallback
            assertEquals('a'.code, d[0], "fallback 'a'")
            assertEquals('A'.code, d[1], "fallback Shift+'a' -> 'A'")
            assertEquals(0x80, d[2], "fallback Shift+CRSR-D -> CRSR-U")
            assertEquals('F'.code, d[3], "fallback info starts with 'F'")

            // 2. Polish WKM1 UTF-8
            assertEquals(1, d[4], "LOAD_KEYMAP PL succeeded")
            assertEquals('P'.code, d[5], "keymap name[0] == 'P'")
            assertEquals('L'.code, d[6], "keymap name[1] == 'L'")
            assertEquals(0x0105, d[7] or (d[8] shl 8), "C=+a == U+0105 (ą)")
            assertEquals(0x0104, d[9] or (d[10] shl 8), "C=+Shift+A == U+0104 (Ą)")
            assertEquals(0x0142, d[11] or (d[12] shl 8), "C=+l == U+0142 (ł)")
            assertEquals(0x00f3, d[13] or (d[14] shl 8), "C=+o == U+00F3 (ó)")
            assertEquals(2, d[15], "UTF-8 len(ą) == 2")
            assertEquals(0xc4, d[16], "UTF-8 byte 0 of ą")
            assertEquals(0x85, d[17], "UTF-8 byte 1 of ą")
            assertEquals(0, d[18], "guiEventKeyCode(U+010D) must be 0 (not RETURN!)")
            assertEquals(0x010d, d[19] or (d[20] shl 8), "guiEventKeyChar(U+010D) == 0x010D")

            // 3. German QWERTZ WKM1
            assertEquals(1, d[21], "LOAD_KEYMAP DE succeeded")
            assertEquals('y'.code, d[22], "DE idx 12 -> 'y'")
            assertEquals('z'.code, d[23], "DE idx 25 -> 'z'")
            assertEquals(0xf6, d[24], "DE idx 45 -> 'ö'")
            assertEquals(0xd6, d[25], "DE Shift+45 -> 'Ö'")
            assertEquals(0xdf, d[26], "DE idx 43 -> 'ß'")

            // 4. Resident WMD1 mouse driver hot-swap
            assertEquals(1, d[27], "LOAD_MOUSE M1351 succeeded")
            assertEquals('1'.code, d[28], "mouse name[0] == '1'")
            assertEquals('3'.code, d[29], "mouse name[1] == '3'")
            assertEquals(1, d[30], "LOAD_MOUSE CUSTOM succeeded")
            assertEquals('C'.code, d[31], "mouse name[0] == 'C'")
            assertEquals('U'.code, d[32], "mouse name[1] == 'U'")
            assertEquals(167, d[33], "cursor X moved 160 + 7 == 167")
            assertEquals(97, d[34], "cursor Y moved 100 - 3 == 97")
            assertEquals(0xfe, d[35], "joystick LEFT dx packs into low byte")
            assertEquals(0, d[36], "joystick LEFT dy == 0")
            assertEquals(0, d[37], "joystick DOWN dx == 0")
            assertEquals(3, d[38], "joystick DOWN dy packs into high byte")
        } finally {
            workDir.toFile().deleteRecursively()
            dir.toFile().deleteRecursively()
        }
    }
}
