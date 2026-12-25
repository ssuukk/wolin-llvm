package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/**
 * End-to-end VICE true-drive integration test for `IECLIB` device scanning
 * (`iecScanDevices()` via LISTEN + SECOND $6F + UNLISTEN) and resident page-2
 * bitmask `$02ED-$02F1`:
 *   - Attaches real emulated 1541 drives on device #8 and device #9.
 *   - Runs a `--wlib` app calling `iecScanDevices()`, `iecDeviceCount()`,
 *     `iecDeviceAt()`, and `iecStepDevice()` from `ieclib.wlib` (Slot 1).
 *   - Asserts exact detection of #8 and #9 and absence of #10..#30.
 */
class GuiIecDevScanRunTest {

    @Test fun `IECLIB iecScanDevices detects 1541 drives 8 and 9 and leaves 10 to 30 clear in VICE`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")

        val dir = Files.createTempDirectory("wolinc-iec-devscan-it")
        val stdlib = Path.of("stdlib")

        // 1. Build real ieclib.wlib (Slot 1)
        val ieclibOut = dir.resolve("ieclib.wlib")
        val rcLib = runCli(
            listOf(
                "--os-gui-lib", "1",
                "--wlib-export", stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                "--wlib-export", stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
                "-o", ieclibOut.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                stdlib.resolve("wolin/gui/client/web_url.kt").toString(),
            ),
        )
        assertEquals(0, rcLib, "failed to build ieclib.wlib")
        val ieclibExports = dir.resolve("ieclib.wlib.exports")

        // 2. Build scanner test app linked with --wlib ieclib.wlib.exports
        val appSrc = dir.resolve("scan_app.kt")
        appSrc.writeText(
            """
            package app.devscan_test
            import wolin.gui.*
            import wolin.os.*

            var out: ubyte[16]^0x0210

            fun main() {
                val n: ubyte = iecScanDevices()
                out[0] = n
                out[1] = guiIecDevValid
                out[2] = guiIecDevMask[0]
                out[3] = guiIecDevMask[1]
                out[4] = guiIecDevMask[2]
                out[5] = guiIecDevMask[3]
                out[6] = iecDeviceCount()
                out[7] = iecDeviceAt(0)
                out[8] = iecDeviceAt(1)
                out[9] = iecDeviceAt(2)
                out[10] = iecStepDevice(8, true)
                out[11] = iecStepDevice(9, true)
                out[12] = iecStepDevice(8, false)
                out[13] = if (iecDevicePresent(8)) 1 else 0
                out[14] = if (iecDevicePresent(10)) 1 else 0
                out[15] = 0xa5
                sysSend(5, uword(0, 0x55))
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val appPrg = dir.resolve("scan_app.prg")
        val rcApp = runCli(
            listOf(
                "--os-gui-proc",
                "--wlib", ieclibExports.toString(),
                "-o", appPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/fmt.kt").toString(),
                stdlib.resolve("wolin/gui/client/iec_client.kt").toString(),
                appSrc.toString(),
            ),
        )
        assertEquals(0, rcApp, "failed to compile scan_app.prg")

        // 3. Pack REU: Bank 6 Slot 1 = ieclib.wlib, Bank 7 = scan_app.prg
        val reuImage = ByteArray(1024 * 1024)
        val libPayload = ieclibOut.readBytes().let { it.copyOfRange(2, it.size) }
        libPayload.copyInto(reuImage, destinationOffset = (6 shl 16) + 0x2000)
        val appPayload = appPrg.readBytes().let { it.copyOfRange(2, it.size) }
        appPayload.copyInto(reuImage, destinationOffset = (7 shl 16) + 0x6000)
        val reuFile = dir.resolve("devscan.reu")
        reuFile.writeBytes(reuImage)

        // 4. Build kernel with IEC bridge + osLibInit(6)
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.devscan_kernel
            import c64.vic.*
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun driver(arg: uword) {
                guiIecInit()
                // Wait briefly for 1541 drives #8 and #9 to finish power-on reset
                osSleep(60)
                osLoadProcessFromReu(7, 2)
                var msg: uword = 0
                sysRecv(5, msg)
                kout[15] = 0xaa
                while (true) { osSleep(50) }
            }

            fun main() {
                guiInitVideo(Color.LIGHT_BLUE, Color.BLACK, Color.WHITE)
                guiIecDevValid = 0
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    kout[0] = osLibInit(6)
                    osSpawn(driver, 0, 4)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val kernelPrg = dir.resolve("kernel.prg")
        val krc = runCli(
            listOf(
                "--os-gui-kernel",
                "--rust-archive", archive.toString(),
                "--rust-map", rustMap.toString(),
                "-o", kernelPrg.toString(),
                stdlib.resolve("c64/cia.kt").toString(),
                stdlib.resolve("c64/vic.kt").toString(),
                stdlib.resolve("c64/sid.kt").toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("c64/ultimate.kt").toString(),
                stdlib.resolve("wolin/os/kernel.kt").toString(),
                stdlib.resolve("wolin/os/sync.kt").toString(),
                stdlib.resolve("wolin/os/mailbox.kt").toString(),
                stdlib.resolve("wolin/os/loader.kt").toString(),
                stdlib.resolve("wolin/os/syscall_impl.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/vic_bank3.kt").toString(),
                stdlib.resolve("wolin/gui/cursor_sprites.kt").toString(),
                stdlib.resolve("wolin/gui/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/events.kt").toString(),
                stdlib.resolve("wolin/gui/input_driver.kt").toString(),
                stdlib.resolve("wolin/gui/syscall_impl.kt").toString(),
                stdlib.resolve("wolin/gui/iec_io.kt").toString(),
                kernelSrc.toString(),
            ),
        )
        assertEquals(0, krc, "failed to compile kernel.prg")

        val dump = ViceRunner().run(
            kernelPrg,
            0x0200,
            0x021F,
            15_000L,
            listOf(
                "-autostartprgmode", "1",
                "-drive8type", "1541",
                "-drive8truedrive",
                "-drive9type", "1541",
                "-drive9truedrive",
                "-reu", "-reusize", "1024", "-reuimage", reuFile.toString(),
            ),
        ).map { it.toInt() and 0xff }

        assertEquals(0xaa, dump[15], "kernel driver did not complete; dump=$dump")
        assertEquals(1, dump[0], "osLibInit(6) should detect ieclib.wlib")
        assertEquals(0xa5, dump[16 + 15], "scan_app did not complete; dump=$dump")
        assertEquals(2, dump[16 + 0], "iecScanDevices() should find 2 drives (#8 and #9); dump=$dump")
        assertEquals(1, dump[16 + 1], "guiIecDevValid should be 1")
        assertEquals(0x00, dump[16 + 2], "mask[0] (devs 0..7) == 0")
        assertEquals(0x03, dump[16 + 3], "mask[1] (devs 8..15) == 0x03 (bits 8 & 9)")
        assertEquals(0x00, dump[16 + 4], "mask[2] (devs 16..23) == 0")
        assertEquals(0x00, dump[16 + 5], "mask[3] (devs 24..31) == 0")
        assertEquals(2, dump[16 + 6], "iecDeviceCount() == 2")
        assertEquals(8, dump[16 + 7], "iecDeviceAt(0) == 8")
        assertEquals(9, dump[16 + 8], "iecDeviceAt(1) == 9")
        assertEquals(0, dump[16 + 9], "iecDeviceAt(2) == 0")
        assertEquals(9, dump[16 + 10], "iecStepDevice(8, true) == 9")
        assertEquals(8, dump[16 + 11], "iecStepDevice(9, true) == 8")
        assertEquals(9, dump[16 + 12], "iecStepDevice(8, false) == 9")
        assertEquals(1, dump[16 + 13], "iecDevicePresent(8) == true")
        assertEquals(0, dump[16 + 14], "iecDevicePresent(10) == false")
    }
}
