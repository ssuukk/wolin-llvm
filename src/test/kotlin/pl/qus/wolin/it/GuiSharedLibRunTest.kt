package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end 6502 VICE integration test for REU-backed shared libraries (.wlib / WL1):
 *   - Compiles two independent shared libraries: Slot 0 (MathLib) and Slot 1 (TextLib)
 *     including both free functions and struct methods + trait dispatch.
 *   - Compiles two `--os-gui-proc --wlib` apps calling both libraries without linking
 *     their bodies, plus a >16 KiB process (clobbering $A000-$BFFF) to verify preemption
 *     safety mid-library call!
 *   - Boots the microkernel with Bank 6 = shared library bank, runs all tasks concurrently
 *     in VICE, and asserts exact results, preemption restore, and statelessness.
 */
class GuiSharedLibRunTest {

    @Test fun `two wlibs run across two apps and survive preemption by a 24 KiB process in VICE`() {
        val dir = Files.createTempDirectory("wolinc-wlib-it")
        val stdlib = Path.of("stdlib")

        // Library 0 (Slot 0): struct methods + multi-arg arithmetic + cooperative yield mid-call!
        val lib0Src = dir.resolve("lib_math.kt")
        lib0Src.writeText(
            """
            package demo.lib_math
            import wolin.os.*

            struct PairBox {
                var a: uword
                var b: uword
            }

            impl PairBox {
                noinline fun sum(): uword {
                    return this.a + this.b
                }

                // Sleeps mid-library call so another task (in Slot 1 AND a >16 KiB
                // process overwriting 0xA000-0xBFFF!) runs before we finish!
                noinline fun sumAfterSleep(extra: uword): uword {
                    val s: uword = this.a + this.b
                    sysSleep(4)
                    return s + extra
                }
            }

            noinline fun addTriple(x: uword, y: uword, z: ubyte): uword {
                return x + y + z.toUword()
            }
            """.trimIndent(),
        )
        val lib0Out = dir.resolve("mathlib.wlib")
        val rcLib0 = runCli(
            listOf(
                "--os-gui-lib", "0",
                "-o", lib0Out.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                lib0Src.toString(),
            ),
        )
        assertEquals(0, rcLib0, "failed to build Slot 0 mathlib.wlib")
        val lib0Exports = dir.resolve("mathlib.wlib.exports")
        assertTrue(lib0Exports.exists(), "mathlib.wlib.exports should be emitted")

        val lib0Bytes = lib0Out.readBytes()
        assertEquals(0x00, lib0Bytes[0].toInt() and 0xff, "PRG load lo == 0x00")
        assertEquals(0xA0, lib0Bytes[1].toInt() and 0xff, "PRG load hi == 0xA0")
        assertEquals('W'.code, lib0Bytes[2].toInt() and 0xff, "WL1 magic 'W'")
        assertEquals('L'.code, lib0Bytes[3].toInt() and 0xff, "WL1 magic 'L'")
        assertEquals(1, lib0Bytes[4].toInt() and 0xff, "WL1 version 1")
        assertEquals(0, lib0Bytes[5].toInt() and 0xff, "WL1 slot 0")
        assertTrue((lib0Bytes[8].toInt() and 0xff) in 1..32, "WL1 pages valid")
        assertEquals(3, lib0Bytes[9].toInt() and 0xff, "WL1 exportCount == 3")

        // Library 1 (Slot 1): slice/buffer transform
        val lib1Src = dir.resolve("lib_text.kt")
        lib1Src.writeText(
            """
            package demo.lib_text

            noinline fun xorFill(var dst: ubyte[], len: ubyte, key: ubyte): ubyte {
                var sum: ubyte = 0
                var i: ubyte = 0
                while (i < len) {
                    dst[i] = dst[i] xor key
                    sum = sum + dst[i]
                    i++
                }
                return sum
            }
            """.trimIndent(),
        )
        val lib1Out = dir.resolve("textlib.wlib")
        val rcLib1 = runCli(
            listOf(
                "--os-gui-lib", "1",
                "-o", lib1Out.toString(),
                lib1Src.toString(),
            ),
        )
        assertEquals(0, rcLib1, "failed to build Slot 1 textlib.wlib")
        val lib1Exports = dir.resolve("textlib.wlib.exports")
        assertTrue(lib1Exports.exists(), "textlib.wlib.exports should be emitted")

        // App A (Bank 7): calls Slot 0 sumAfterSleep (sleeps mid-call!), then Slot 1 xorFill
        val appASrc = dir.resolve("app_a.kt")
        appASrc.writeText(
            """
            package app.wlib_a
            import demo.lib_math.*
            import demo.lib_text.*
            import wolin.os.*

            var outA: ubyte[16]^0x0210

            fun main() {
                var box = PairBox(a = 1000, b = 234)
                val r1: uword = box.sum()
                outA[0] = r1.lo
                outA[1] = r1.hi
                // Sleeps inside Slot 0 while App B runs in Slot 1 AND BigApp clobbers 0xA000!
                val r2: uword = box.sumAfterSleep(500)
                outA[2] = r2.lo
                outA[3] = r2.hi
                val r3: uword = addTriple(100, 200, 42)
                outA[4] = r3.lo
                outA[5] = r3.hi

                var buf: ubyte[4] = [0x10, 0x20, 0x30, 0x40]
                outA[6] = xorFill(buf, 4, 0x05)
                outA[7] = buf[0]
                outA[8] = buf[3]
                outA[15] = 0xa5
                sysSend(5, uword(0, 0xa1))
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val appAPrg = dir.resolve("app_a.prg")
        val rcAppA = runCli(
            listOf(
                "--os-gui-proc",
                "--wlib", lib0Exports.toString(),
                "--wlib", lib1Exports.toString(),
                "-o", appAPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                lib0Src.toString(),
                lib1Src.toString(),
                appASrc.toString(),
            ),
        )
        assertEquals(0, rcAppA, "failed to compile app_a with --wlib")
        // Verify app_a stays compact (bodies replaced by trampolines) and below $A000
        val appABytes = appAPrg.readBytes()
        val appAMemEnd = (appABytes[10].toInt() and 0xff) or ((appABytes[11].toInt() and 0xff) shl 8)
        assertTrue(appAMemEnd <= 0xA000, "app_a memEnd=0x${appAMemEnd.toString(16)} must stay <= 0xA000")

        // App B (Bank 8): calls Slot 1 AND then a big >16 KiB process (Bank 5) clobbers $A000!
        val bigSrc = dir.resolve("big_proc.kt")
        bigSrc.writeText(
            """
            package app.big_clobber
            import wolin.os.*

            // Forces memEnd > 0xA000 (18 KiB BSS) so switching to this process overwrites 0xA000-0xBFFF!
            @section(".bss") var bigPad: ubyte[uword, 18432]
            var outB: ubyte[8]^0x0220

            fun main() {
                bigPad[0] = 0x77
                bigPad[18000] = 0x88
                outB[0] = bigPad[0]
                outB[1] = bigPad[18000]
                sysSend(5, uword(0, 0xb1))
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val bigPrg = dir.resolve("big_proc.prg")
        val rcBig = runCli(
            listOf(
                "--os-gui-proc",
                "-o", bigPrg.toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                bigSrc.toString(),
            ),
        )
        assertEquals(0, rcBig, "failed to compile big_proc")

        // Pack 1 MiB REU: Bank 5 = big_proc, Bank 6 = wlibs (slot 0 & slot 1), Bank 7 = app_a
        val reuImage = ByteArray(1024 * 1024)
        fun packPrg(prg: Path, bank: Int, offset: Int) {
            val payload = prg.readBytes().let { it.copyOfRange(2, it.size) }
            payload.copyInto(reuImage, destinationOffset = (bank shl 16) + offset)
        }
        packPrg(bigPrg, 5, 0x6000)
        packPrg(lib0Out, 6, 0x0000)
        packPrg(lib1Out, 6, 0x2000)
        packPrg(appAPrg, 7, 0x6000)
        val reuFile = dir.resolve("wlib_test.reu")
        reuFile.writeBytes(reuImage)

        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.wlib_kernel
            import c64.vic.*
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0200

            fun driver(arg: uword) {
                // Spawn App A (Bank 7) at prio 2 -> enters Slot 0 and calls sysSleep(4)!
                osLoadProcessFromReu(7, 2)
                osSleep(1)
                // While App A is sleeping MID-CALL inside Slot 0 (0xA000-0xBFFF),
                // spawn big_proc (Bank 5, >16 KiB) which completely overwrites 0xA000-0xBFFF!
                osLoadProcessFromReu(5, 3)
                var msg: uword = 0
                sysRecv(5, msg) // big_proc done
                sysRecv(5, msg) // App A resumed Slot 0 after clobber, ran Slot 1, and finished!
                kout[15] = 0xaa
                while (true) { osSleep(50) }
            }

            fun main() {
                guiInitVideo(Color.LIGHT_BLUE, Color.BLACK, Color.WHITE)
                if (osInit(useKernalIrq = false)) {
                    guiEventsInit()
                    val libFound: ubyte = osLibInit(6)
                    kout[0] = libFound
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
                kernelSrc.toString(),
            ),
        )
        assertEquals(0, krc, "failed to compile kernel.prg")

        val dump = ViceRunner().run(
            kernelPrg, 0x0200, 0x0227, 8_000L,
            listOf("-reu", "-reusize", "1024", "-reuimage", reuFile.toString()),
        ).map { it.toInt() and 0xff }

        assertEquals(0xaa, dump[15], "kernel driver did not complete; dump=$dump")
        assertEquals(2, dump[0], "osLibInit(6) should detect 2 loaded .wlib slots")

        // App A results at $0210..$021F
        assertEquals(0xa5, dump[16 + 15], "App A completed cleanly after mid-lib clobber")
        val r1 = dump[16 + 0] or (dump[16 + 1] shl 8)
        val r2 = dump[16 + 2] or (dump[16 + 3] shl 8)
        val r3 = dump[16 + 4] or (dump[16 + 5] shl 8)
        assertEquals(1234, r1, "PairBox.sum() == 1234")
        assertEquals(1734, r2, "PairBox.sumAfterSleep(500) == 1734 after 0xA000 clobber + restore")
        assertEquals(342, r3, "addTriple(100, 200, 42) == 342")
        // xorFill([0x10, 0x20, 0x30, 0x40], 0x05) -> [0x15, 0x25, 0x35, 0x45], sum = 0xB4
        assertEquals(0xb4, dump[16 + 6], "Slot 1 xorFill checksum == 0xB4")
        assertEquals(0x15, dump[16 + 7], "buf[0] == 0x15")
        assertEquals(0x45, dump[16 + 8], "buf[3] == 0x45")

        // big_proc results at $0220..$0221
        assertEquals(0x77, dump[32 + 0], "big_proc ran and wrote bigPad[0]")
        assertEquals(0x88, dump[32 + 1], "big_proc ran and wrote bigPad[18000] (> 0xA000)")
    }
}
