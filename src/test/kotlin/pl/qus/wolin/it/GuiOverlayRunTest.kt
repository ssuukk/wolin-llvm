package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end 6502 VICE integration tests for per-process REU `.reu_rodata`
 * tables and REU code overlays (`.ovl0`..`.ovl7`) under `--os-gui-kernel` /
 * `--os-gui-proc`:
 *   1. Static `@section(".reu_rodata")` tables loaded at `procBank:$C000` and
 *      read via `procReuRead(addrOf(sym), ...)`.
 *   2. Multiple overlays (`.ovl0`, `.ovl1`, `.ovl2`) sharing `$B000-$BFFF`.
 *   3. Nested overlay calls (`resident -> .ovl0 -> resident -> .ovl1 -> return to .ovl0`)
 *      automatically restoring `.ovl0` on unwind.
 *   4. `procReuAlloc()` Region B reserving `$C000..$C000+extSize` so runtime
 *      allocations never clobber `.reu_rodata` or overlays.
 *   5. Preemptive multitasking context switch mid-overlay preserving the mapped
 *      overlay cleanly across another running `.wproc`.
 *   6. Loading an overlay `.wproc` straight off a real `.d64` disk via
 *      `osLoadGuiProcessFromIec` (no KERNAL ROM, `$01 = $35`).
 */
class GuiOverlayRunTest {

    private fun locateC1541(): Path? {
        val candidates = listOf(
            Path.of(System.getProperty("user.home"), ".local/bin/c1541"),
            Path.of("/usr/bin/c1541"),
            Path.of("/usr/local/bin/c1541"),
        )
        return candidates.firstOrNull { Files.isExecutable(it) }
    }

    private fun packWprocIntoReu(prgBytes: ByteArray, reuImage: ByteArray, bank: Int) {
        val data = prgBytes.copyOfRange(2, prgBytes.size)
        val flags = data[3].toInt() and 0xff
        val loadEnd = (data[6].toInt() and 0xff) or ((data[7].toInt() and 0xff) shl 8)
        val resLen = loadEnd - 0x6000
        val extLen = if ((flags and 0x10) != 0) {
            (data[14].toInt() and 0xff) or ((data[15].toInt() and 0xff) shl 8)
        } else {
            0
        }
        data.copyInto(reuImage, destinationOffset = (bank shl 16) + 0x6000, startIndex = 0, endIndex = resLen)
        if (extLen > 0) {
            data.copyInto(
                reuImage,
                destinationOffset = (bank shl 16) + 0xC000,
                startIndex = resLen,
                endIndex = resLen + extLen,
            )
        }
    }

    @Test fun `wproc reads reu_rodata, runs nested and preempted code overlays, and loads overlay wproc from D64`() {
        val archive = Path.of("tools/c64-iec-bridge/libc64_iec_bridge.a").toAbsolutePath()
        val rustMap = Path.of("tools/c64-iec-bridge/c64-iec.map").toAbsolutePath()
        assumeTrue(archive.exists(), "tools/c64-iec-bridge/libc64_iec_bridge.a not built")
        val c1541 = locateC1541()
        assumeTrue(c1541 != null, "c1541 tool not installed")

        val dir = Files.createTempDirectory("wolinc-gui-ovl-it")
        val stdlib = Path.of("stdlib")

        // 1. Build overlay app #1 (loaded from REU Bank 5): tests .reu_rodata,
        //    nested overlays, Region B reservation, and preemption inside .ovl0.
        val app1Src = dir.resolve("ovl_app1.kt")
        app1Src.writeText(
            """
            package app.ovl1
            import wolin.gui.*
            import wolin.os.*

            var out: ubyte[32]^0x0200

            @section(".reu_rodata")
            const val BANNER: ubyte[8] = [a'R', a'E', a'U', a'-', a'O', a'V', a'L', a'!']

            @section(".bss") private var stage: ubyte[8]
            @section(".bss") private volatile var acc: ubyte = 0

            // Resident trampoline that enters .ovl1 while called FROM .ovl0!
            private noinline fun callOvl1FromResident(v: ubyte): ubyte {
                val prev: ubyte = procOvlEnter(1)
                defer { procOvlLeave(prev) }
                return ovl1AddImpl(v)
            }

            @section(".ovl1")
            private fun ovl1AddImpl(v: ubyte): ubyte {
                // Touch volatile acc so LTO emits real code into .ovl1 at 0xB000
                acc = v + 30
                return acc
            }

            @section(".ovl0")
            private fun ovl0NestedAndYieldImpl(start: ubyte): ubyte {
                // Step A: call back into resident -> .ovl1 -> unwind restores .ovl0!
                val mid: ubyte = callOvl1FromResident(start)
                // Step B: sleep/yield while executing INSIDE .ovl0 so Bank 6 runs and swaps 0x6000-0xBFFF!
                sysSleep(2)
                acc = mid + 7
                return acc
            }

            @section(".ovl2")
            private fun ovl2Mul2Impl(v: ubyte): ubyte {
                acc = v + v
                return acc
            }

            @overlay(3)
            private fun autoAddImpl(v: ubyte): ubyte {
                acc = v + 3
                return acc
            }

            private noinline fun runOvl0(start: ubyte): ubyte {
                val prev: ubyte = procOvlEnter(0)
                defer { procOvlLeave(prev) }
                return ovl0NestedAndYieldImpl(start)
            }

            private noinline fun runOvl2(v: ubyte): ubyte {
                val prev: ubyte = procOvlEnter(2)
                defer { procOvlLeave(prev) }
                return ovl2Mul2Impl(v)
            }

            fun main() {
                // 1. Read static .reu_rodata table from procBank:0xC000
                val tblOff: uword = addrOf(BANNER)
                out[0] = tblOff.lo
                out[1] = tblOff.hi
                procReuRead(tblOff, addrOf(stage), 8)
                var i: ubyte = 0
                while (i < 8) {
                    out[8 + i] = stage[i]
                    i++
                }

                // 2. Verify procReuAlloc Region B skips past 0xC000 + extSize
                val loOff: uword = procReuAlloc(24064) // fills all of Region A (0x0200..0x5FFF)
                val hiOff: uword = procReuAlloc(64)    // must land in Region B >= 0xC000 + extSize!
                out[2] = loOff.lo
                out[3] = loOff.hi
                out[4] = hiOff.lo
                out[5] = hiOff.hi

                // 3. Nested overlay call + preemptive sleep mid-overlay + second overlay
                val r0: ubyte = runOvl0(5)     // 5 + 30 + 7 = 42
                val r2: ubyte = runOvl2(r0)    // 42 * 2 = 84
                val r3: ubyte = autoAddImpl(9) // automatic wrapper: 9 + 3 = 12
                out[6] = r0
                out[7] = r2
                out[17] = r3
                out[16] = 0x55
                sysSend(5, uword(0, r2))
                while (true) {
                    sysSleep(10)
                }
            }
            """.trimIndent(),
        )
        val app1Prg = dir.resolve("ovl_app1.prg")
        val rc1 = runCli(
            listOf(
                "--os-gui-proc", "-o", app1Prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                app1Src.toString(),
            ),
        )
        assertEquals(0, rc1, "failed to compile ovl_app1.wproc")

        // 2. Build overlay app #2 (placed ONLY on .d64 disk, loaded via osLoadGuiProcessFromIec!)
        val app2Src = dir.resolve("disk_ovl.kt")
        app2Src.writeText(
            """
            package app.disk_ovl
            import wolin.gui.*
            import wolin.os.*

            var out2: ubyte[16]^0x0220

            @section(".reu_rodata")
            const val DISK_TAG: ubyte[4] = [a'D', a'6', a'4', a'!']

            @section(".bss") private var tagBuf: ubyte[4]
            @section(".bss") private volatile var scratch: ubyte = 0

            @section(".ovl0")
            private fun computeOvl0(x: ubyte): ubyte {
                scratch = x + 100
                return scratch
            }

            @section(".ovl1")
            private fun computeOvl1(x: ubyte): ubyte {
                scratch = x + 23
                return scratch
            }

            private noinline fun run0(x: ubyte): ubyte {
                val p: ubyte = procOvlEnter(0)
                defer { procOvlLeave(p) }
                return computeOvl0(x)
            }

            private noinline fun run1(x: ubyte): ubyte {
                val p: ubyte = procOvlEnter(1)
                defer { procOvlLeave(p) }
                return computeOvl1(x)
            }

            fun main() {
                procReuRead(addrOf(DISK_TAG), addrOf(tagBuf), 4)
                out2[0] = tagBuf[0]
                out2[1] = tagBuf[1]
                out2[2] = tagBuf[2]
                out2[3] = tagBuf[3]
                val a: ubyte = run0(11) // 111
                val b: ubyte = run1(a)  // 134
                out2[4] = a
                out2[5] = b
                out2[6] = 0xaa
                sysSend(6, uword(0, b))
                while (true) {
                    sysSleep(10)
                }
            }
            """.trimIndent(),
        )
        val app2Prg = dir.resolve("disk_ovl.prg")
        val rc2 = runCli(
            listOf(
                "--os-gui-proc", "-o", app2Prg.toString(),
                stdlib.resolve("c64/reu.kt").toString(),
                stdlib.resolve("wolin/os/syscalls.kt").toString(),
                stdlib.resolve("wolin/gui/client/reu_buf.kt").toString(),
                stdlib.resolve("wolin/gui/client/overlay.kt").toString(),
                app2Src.toString(),
            ),
        )
        assertEquals(0, rc2, "failed to compile disk_ovl.wproc")

        // 3. Create .d64 containing DISK_OVL and REU image containing ovl_app1 in Bank 5.
        val d64File = dir.resolve("ovl_test.d64")
        val c1541Proc = ProcessBuilder(
            c1541!!.toString(),
            "-format", "ovltest,01", "d64", d64File.toString(),
            "-attach", d64File.toString(),
            "-write", app2Prg.toString(), "diskovl,p",
        ).redirectErrorStream(true).start()
        val c1541Out = c1541Proc.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals(0, c1541Proc.waitFor(), "c1541 failed:\n$c1541Out")

        val app1Bytes = app1Prg.readBytes()
        val app1ExtSize = (app1Bytes[16].toInt() and 0xff) or ((app1Bytes[17].toInt() and 0xff) shl 8)
        val reuImage = ByteArray(1024 * 1024)
        packWprocIntoReu(app1Bytes, reuImage, bank = 5)
        val reuFile = dir.resolve("ovl_reu.bin")
        reuFile.writeBytes(reuImage)

        // 4. Compile --os-gui-kernel that launches Bank 5 + loads DISKOVL from D64 into Bank 6 concurrently.
        val kernelSrc = dir.resolve("kernel.kt")
        kernelSrc.writeText(
            """
            package demo.gui_ovl_kernel
            import wolin.gui.*
            import wolin.os.*

            var kout: ubyte[16]^0x0230
            private var fnameDiskOvl: ubyte[7] = [
                0x44, 0x49, 0x53, 0x4b, 0x4f, 0x56, 0x4c
            ] // "DISKOVL"

            fun coordTask(arg: uword) {
                kout[9] = 2
                guiIecInit()
                kout[9] = 3
                // Launch Bank 5 (ovl_app1) and load DISKOVL off D64 into Bank 6
                val tid1: ubyte = osLoadProcessFromReu(5, 2)
                kout[0] = tid1
                kout[10] = osLoadLastError
                val tid2: ubyte = osLoadGuiProcessFromIec(8, addrOf(fnameDiskOvl), 7, 2)
                kout[1] = tid2
                kout[2] = guiIecLastError
                kout[3] = osLoadLastError

                var m1: uword = 0
                var m2: uword = 0
                if (tid1 != TASK_NONE) sysRecv(5, m1)
                if (tid2 != TASK_NONE) sysRecv(6, m2)
                kout[4] = m1.lo
                kout[5] = m2.lo
                kout[15] = 0xdd
                while (true) {
                    osSleep(10)
                }
            }

            fun main() {
                kout[8] = 1
                guiInitVideo()
                if (osInit(useKernalIrq = false)) {
                    kout[8] = 2
                    guiEventsInit()
                    osAllocProcBank() // Reserve Bank 5 for pre-packed ovl_app1
                    osSpawn(coordTask, 0, 3)
                    kout[8] = 3
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val kernelPrg = dir.resolve("ovl_kernel.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-gui-ovl-ir")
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
                stdlib.resolve("wolin/gui/syscall_impl.kt"),
                stdlib.resolve("wolin/gui/iec_io.kt"),
                kernelSrc,
            )
            val linked = compileToPrgFile(
                inputs = inputs,
                output = kernelPrg,
                sdk = sdk,
                workDir = workDir,
                rustArchives = listOf(archive),
                rustMap = rustMap,
                osGuiKernel = true,
            ) ?: error("wolinc failed to compile overlay test kernel")
            assertTrue(linked.isNotEmpty())

            val mem = ViceRunner().run(
                kernelPrg,
                0x0200,
                0x023F,
                15_000L,
                listOf(
                    "-autostartprgmode", "1",
                    "-drive8type", "1541",
                    "-drive8truedrive",
                    "-8", d64File.toString(),
                    "-reu", "-reusize", "1024", "-reuimage", reuFile.toString(),
                ),
            )
            val dump = mem.map { it.toInt() and 0xff }
            // kout ($0230..$023F)
            val k = dump.subList(0x30, 0x40)
            assertEquals(0xdd, k[15], "kernel completion sentinel missing; dump=$dump")
            assertEquals(0, k[2], "guiIecLastError should be 0; k=$k")
            assertEquals(0, k[3], "osLoadLastError should be 0; k=$k")
            assertEquals(84, k[4], "ovl_app1 returned 84; k=$k")
            assertEquals(134, k[5], "disk_ovl returned 134; k=$k")

            // ovl_app1 ($0200..$021F)
            val tblOff = dump[0] or (dump[1] shl 8)
            val loOff = dump[2] or (dump[3] shl 8)
            val hiOff = dump[4] or (dump[5] shl 8)
            assertEquals(0xc000, tblOff, "BANNER should sit at $0xC000 in .reu_rodata")
            assertEquals("REU-OVL!", dump.subList(8, 16).map { it.toChar() }.joinToString(""))
            assertEquals(0x0200, loOff, "first procReuAlloc should start at Region A $0200")
            assertEquals(0xc000 + app1ExtSize, hiOff, "Region B allocation must start right after $0xC000 + extSize")
            assertEquals(42, dump[6], "nested .ovl0 -> .ovl1 -> sleep -> return == 42")
            assertEquals(84, dump[7], ".ovl2 doubled 42 -> 84")
            assertEquals(12, dump[17], "@overlay automatic wrapper returned 12")
            assertEquals(0x55, dump[16], "ovl_app1 sentinel missing")

            // disk_ovl ($0220..$022F)
            val d2 = dump.subList(0x20, 0x30)
            assertEquals("D64!", d2.subList(0, 4).map { it.toChar() }.joinToString(""))
            assertEquals(111, d2[4], "disk_ovl .ovl0 == 111")
            assertEquals(134, d2[5], "disk_ovl .ovl1 == 134")
            assertEquals(0xaa, d2[6], "disk_ovl sentinel missing")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
