package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 0 integration test for the no-KERNAL ($01 = $35) VIC Bank 3 hires GUI OS
 * kernel (--os-gui-kernel) and standalone $6000 GUI process (--os-gui-proc).
 */
class GuiBootRunTest {

    @Test fun `no-KERNAL GUI kernel boots VIC Bank 3 hires, fires $FFFE ticks, and runs a $6000 GUI process in Bank 6`() {
        val dir = Files.createTempDirectory("wolinc-gui-boot-it")
        val stdlib = Path.of("stdlib")

        // 1. Build a standalone --os-gui-proc binary linked at $6000 with ZP $0080-$00F9.
        val procSrc = dir.resolve("gui_app.kt")
        procSrc.writeText(
            """
            package app.gui
            import wolin.os.*

            @zeropage var zpInit: ubyte = 0x2A
            @section(".bss") var bssZero: ubyte = 0
            var procLocal: ubyte = 0x10

            fun main() {
                // Sleep 1 tick so 0xFFFE hardware IRQ wakes this 0x6000 process, then
                // verify process ZP initializer and zeroed BSS survived seeding, report
                // via mailbox 2, and return normally (RTS -> osTaskExit).
                sysSleep(1)
                val sum: ubyte = zpInit + procLocal + bssZero
                val t: uword = sysTicks()
                val okHi: ubyte = if (t > 0) 1 else 0
                sysSend(2, uword(okHi, sum))
            }
            """.trimIndent(),
        )
        val procPrg = dir.resolve("gui_app.prg")
        val procRc = runCli(
            listOf(
                "--os-gui-proc",
                "-o", procPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc, "failed to compile --os-gui-proc binary")

        // Strip 2-byte PRG load address ($6000) and embed payload into a 1 MiB REU image at Bank 5 + $6000.
        val procPayload = procPrg.readBytes().copyOfRange(2, procPrg.readBytes().size)
        val reuImage = ByteArray(1024 * 1024)
        val bank5Offset = (5 shl 16) + 0x6000
        procPayload.copyInto(reuImage, destinationOffset = bank5Offset)
        val reuFile = dir.resolve("gui_reu.bin")
        reuFile.writeBytes(reuImage)

        // 2. Build a no-KERNAL --os-gui-kernel image that initializes VIC Bank 3 hires,
        //    starts osInit(useKernalIrq = false), allocates Bank 6, runs gui_app, and writes
        //    verification markers to $0200..$020F.
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_boot
            import c64.cia.*
            import c64.reu.*
            import c64.vic.*
            import wolin.gui.*
            import wolin.os.*

            var report: ubyte[16]^0x0200
            var cpuPortReg: ubyte^0x0001

            fun supervisor(arg: uword) {
                // Direct R/W test on VIC Bank 3 bitmap (0xE000) with 0x01 = 0x35 (no banking!).
                guiBitmap[0] = 0xa5
                guiBitmap[1] = 0x5a
                val b0: ubyte = guiBitmap[0]
                val b1: ubyte = guiBitmap[1]

                // Wait for at least 2 preemptive ticks via hardware IRQ 0xFFFE.
                osSleep(2)
                val ticksNow: uword = osTicks()

                // Receive message from the 0x6000 GUI process running in Bank 6.
                var msg: uword = 0
                val got: bool = sysRecv(2, msg)

                // Wait briefly for the process to exit and release Bank 6.
                osSleep(2)
                val nextBank: ubyte = osAllocProcBank()

                report[0] = cpuPortReg                   // expect 0x35
                report[1] = b0                           // expect 0xA5
                report[2] = b1                           // expect 0x5A
                report[3] = guiScreen[0]                 // expect 0x16 (WHITE on BLUE)
                report[4] = if (ticksNow >= 2) 1 else 0  // expect 1
                report[5] = if (got) 1 else 0            // expect 1
                report[6] = msg.lo                       // expect 0x2A + 0x10 = 0x3A
                report[7] = msg.hi                       // expect 1 (sysTicks() > 0)
                report[8] = nextBank                     // expect 6 (Bank 6 freed & reallocated)
                report[9] = controlRegister1             // expect 0x3B (or 0xBB with RST8)
                report[10] = screenAddressHigh           // expect 0x08
                report[11] = cia2PortA & 0x03            // expect 0x00 (VIC Bank 3)
                report[15] = 0x42                        // done sentinel

                while (true) {
                    osYield()
                }
            }

            fun main() {
                guiInitVideo(Color.DARK_GRAY, Color.WHITE, Color.BLUE)
                if (osInit(useKernalIrq = false)) {
                    val bank: ubyte = osAllocProcBank()
                    report[12] = bank                    // expect 5 (Banks 2..4 reserved for 12 window surfaces)
                    if (bank == 5) {
                        report[13] = osLoadProcessFromReu(bank, 2)
                    }
                    osSpawn(supervisor, 0, 1)
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )

        val kernelPrg = dir.resolve("gui_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-boot-ir")
        try {
            val inputs = listOf(
                stdlib.resolve("c64/cia.kt"),
                stdlib.resolve("c64/vic.kt"),
                stdlib.resolve("c64/reu.kt"),
                stdlib.resolve("c64/ultimate.kt"),
                stdlib.resolve("wolin/os/kernel.kt"),
                stdlib.resolve("wolin/os/sync.kt"),
                stdlib.resolve("wolin/os/mailbox.kt"),
                stdlib.resolve("wolin/os/loader.kt"),
                stdlib.resolve("wolin/os/syscall_impl.kt"),
                stdlib.resolve("wolin/os/syscalls.kt"),
                stdlib.resolve("wolin/gui/vic_bank3.kt"),
                kernelSrc,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = kernelPrg,
                sdk = sdk,
                workDir = workDir,
                osGuiKernel = true,
            ) ?: error("wolinc failed to compile --os-gui-kernel test")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x020F,
                3_500L,
                listOf("-autostartprgmode", "1", "-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
            )
            assertEquals(0x42, mem[15].toInt() and 0xff, "done sentinel not reached; mem=${mem.map { it.toInt() and 0xff }}")
            assertEquals(0x35, mem[0].toInt() and 0xff, "expected \$01 == \$35 (KERNAL unmapped)")
            assertEquals(0xa5, mem[1].toInt() and 0xff, "direct bitmap readback [0]")
            assertEquals(0x5a, mem[2].toInt() and 0xff, "direct bitmap readback [1]")
            assertEquals(0x16, mem[3].toInt() and 0xff, "screen matrix [0] WHITE on BLUE")
            assertEquals(1, mem[4].toInt() and 0xff, "expected >= 2 ticks via \$FFFE IRQ")
            assertEquals(1, mem[5].toInt() and 0xff, "expected mailbox message from GUI process")
            assertEquals(0x3a, mem[6].toInt() and 0xff, "expected zpInit(0x2A) + procLocal(0x10) = 0x3A")
            assertEquals(1, mem[7].toInt() and 0xff, "expected sysTicks() > 0 inside GUI process")
            assertEquals(5, mem[12].toInt() and 0xff, "expected first allocated process bank == 5")
            assertEquals(5, mem[8].toInt() and 0xff, "expected Bank 5 freed and reallocated after exit")
            assertEquals(0x3b, mem[9].toInt() and 0x7f, "expected VIC hires BMM+DEN+RSEL+YSCROLL=3")
            // Bit 0 of $D018 is unused on VIC-II and always reads back as 1 ($08 -> $09).
            assertEquals(0x08, mem[10].toInt() and 0xfe, "expected VIC \$D018 == \$08 (masking unused bit 0)")
            assertEquals(0x00, mem[11].toInt() and 0xff, "expected CIA2 PA low bits == 0 (VIC Bank 3)")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
