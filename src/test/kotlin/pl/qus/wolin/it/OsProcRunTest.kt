package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeBytes
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** REU-swapped process window and process ZP integration tests. */
class OsProcRunTest {

    private fun runKernelProgram(
        source: String,
        settleMillis: Long = 3_500L,
        readEnd: Int = 0x041F,
    ): ByteArray {
        val dir = Files.createTempDirectory("wolinc-os-proc-it")
        val main = dir.resolve("main.kt")
        main.writeText(source)
        val stdlib = Path.of("stdlib")
        val inputs = listOf(
            stdlib.resolve("c64/cia.kt"),
            stdlib.resolve("c64/reu.kt"),
            stdlib.resolve("c64/ultimate.kt"),
            stdlib.resolve("wolin/os/kernel.kt"),
            stdlib.resolve("wolin/os/sync.kt"),
            stdlib.resolve("wolin/os/mailbox.kt"),
            stdlib.resolve("wolin/os/loader.kt"),
            stdlib.resolve("wolin/os/syscall_impl.kt"),
            stdlib.resolve("wolin/os/syscalls.kt"),
            main,
        )
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-os-proc-it-ir")
        try {
            val linked = compileToPrgFile(
                inputs = inputs,
                output = output,
                sdk = sdk,
                workDir = workDir,
                osKernel = true,
            ) ?: error("wolinc failed to compile OS kernel test")
            assertTrue(linked.isNotEmpty())
            return ViceRunner().run(
                output,
                0x0400,
                readEnd,
                settleMillis,
                listOf("-reu", "-reusize", "512"),
            )
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `process ZP is swapped with procBank and restored after resident task`() {
        val mem = runKernelProgram(
            """
            package app
            import c64.reu.*
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var zpFirst: ubyte^0x0050
            var zpLast: ubyte^0x008F
            var procWin: ubyte[uword]^0x8000

            fun procTaskA(arg: uword) {
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 6) {
                    zpFirst = 0x10 + i
                    zpLast = 0x90 + i
                    procWin[0] = 0x10 + i
                    osYield()
                    if (zpFirst == (0x10 + i) && zpLast == (0x90 + i) && procWin[0] == (0x10 + i)) {
                        ok++
                    }
                    i++
                }
                out[0] = ok
            }

            fun procTaskB(arg: uword) {
                var ok: ubyte = 0
                var i: ubyte = 0
                while (i < 6) {
                    zpFirst = 0x20 + i
                    zpLast = 0xa0 + i
                    procWin[0] = 0x20 + i
                    osYield()
                    if (zpFirst == (0x20 + i) && zpLast == (0xa0 + i) && procWin[0] == (0x20 + i)) {
                        ok++
                    }
                    i++
                }
                out[1] = ok
            }

            fun residentTask(arg: uword) {
                var i: ubyte = 0
                while (i < 6) {
                    zpFirst = 0x55
                    zpLast = 0xaa
                    osYield()
                    i++
                }
                out[2] = 1
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    fill(0x0050, 64, 0)
                    swapOut(0x0050, 0x020120, 64)
                    swapOut(0x0050, 0x030120, 64)
                    fill(0x8000, 512, 0)
                    swapOut(0x8000, 0x028000, 512)
                    swapOut(0x8000, 0x038000, 512)

                    val tidA: ubyte = osSpawn(procTaskA, 0, 2)
                    val tidB: ubyte = osSpawn(procTaskB, 0, 2)
                    val tidR: ubyte = osSpawn(residentTask, 0, 2)
                    val okA: bool = osSetTaskProcess(tidA, 2, 0x80, 2)
                    val okB: bool = osSetTaskProcess(tidB, 3, 0x80, 2)
                    out[3] = if (okA && okB) 1 else 0
                    osStart()
                }
            }
            """.trimIndent(),
        )
        assertEquals(6.toByte(), mem[0], "procTaskA kept its ZP and window across switches")
        assertEquals(6.toByte(), mem[1], "procTaskB kept its ZP and window across switches")
        assertEquals(1.toByte(), mem[2], "resident task completed")
        assertEquals(1.toByte(), mem[3], "osSetTaskProcess succeeded for both tasks")
    }

    @Test fun `loader rejects malformed headers and frees bank on failure`() {
        val mem = runKernelProgram(
            """
            package app
            import c64.reu.*
            import wolin.os.*

            var out: ubyte[16]^0x0400
            var hdr: ubyte[16]

            fun putHdr(entryLo: ubyte, entryHi: ubyte, loadLo: ubyte, loadHi: ubyte,
                       memLo: ubyte, memHi: ubyte, zplLo: ubyte, zplHi: ubyte,
                       zpd: ubyte, zpb: ubyte, flags: ubyte) {
                hdr[0] = 0x57
                hdr[1] = 0x50
                hdr[2] = 1
                hdr[3] = flags
                hdr[4] = entryLo
                hdr[5] = entryHi
                hdr[6] = loadLo
                hdr[7] = loadHi
                hdr[8] = memLo
                hdr[9] = memHi
                hdr[10] = zplLo
                hdr[11] = zplHi
                hdr[12] = zpd
                hdr[13] = zpb
                hdr[14] = 0
                hdr[15] = 0
            }

            fun tryBad(bank: ubyte): bool {
                return osLoadProcessFromReu(bank, 2) == TASK_NONE
            }

            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    val bank: ubyte = osAllocProcBank()
                    out[0] = bank
                    // Valid baseline header: entry 0x5010, loadEnd 0x5100, memEnd 0x5200.
                    putHdr(0x10, 0x50, 0x00, 0x51, 0x00, 0x52, 0x00, 0x51, 1, 0, 0)
                    swapOut(addrOf(hdr), udword(bank.toUword(), 0x5000), 16)
                    // Magic bad.
                    hdr[0] = 0x00
                    swapOut(addrOf(hdr), udword(bank.toUword(), 0x5000), 16)
                    out[1] = if (tryBad(bank)) 1 else 0
                    // Version bad.
                    putHdr(0x10, 0x50, 0x00, 0x51, 0x00, 0x52, 0x00, 0x51, 1, 0, 0)
                    hdr[2] = 2
                    swapOut(addrOf(hdr), udword(bank.toUword(), 0x5000), 16)
                    out[2] = if (tryBad(bank)) 1 else 0
                    // loadEnd > memEnd.
                    putHdr(0x10, 0x50, 0x00, 0x53, 0x00, 0x52, 0x00, 0x51, 1, 0, 0)
                    swapOut(addrOf(hdr), udword(bank.toUword(), 0x5000), 16)
                    out[3] = if (tryBad(bank)) 1 else 0
                    // ZP sizes overflow 64.
                    putHdr(0x10, 0x50, 0x00, 0x51, 0x00, 0x52, 0x00, 0x51, 40, 30, 0)
                    swapOut(addrOf(hdr), udword(bank.toUword(), 0x5000), 16)
                    out[4] = if (tryBad(bank)) 1 else 0
                    // Hires flag without memEnd >= 0xC000.
                    putHdr(0x10, 0x50, 0x00, 0x51, 0x00, 0x52, 0x00, 0x51, 1, 0, 4)
                    swapOut(addrOf(hdr), udword(bank.toUword(), 0x5000), 16)
                    out[5] = if (tryBad(bank)) 1 else 0
                    // Failure leaves caller ownership; free then reallocate same bank.
                    out[6] = if (osFreeProcBank(bank)) 1 else 0
                    out[7] = osAllocProcBank()
                    out[8] = 1
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        assertEquals(2.toByte(), mem[0], "first process bank is Bank 2")
        for (i in 1..6) {
            assertEquals(1.toByte(), mem[i], "validation case $i rejected")
        }
        assertEquals(2.toByte(), mem[7], "freed bank reused by next allocation")
        assertEquals(1.toByte(), mem[8], "validation batch completed")
    }

    @Test fun `wproc loaded from REU runs, grows memory, spawns thread, and frees bank on last exit`() {
        val procDir = Files.createTempDirectory("wolinc-proc-image")
        val procSrc = procDir.resolve("proc.kt")
        procSrc.writeText(
            """
            package app
            import wolin.os.*
            var out: ubyte[16]^0x0400
            fun worker(arg: uword) {
                out[8] = 0x55
                sysExit()
            }
            fun main() {
                out[2] = 0x7a
                val t2: ubyte = sysSpawnThread(worker, 2)
                out[9] = t2
                while (out[8] != 0x55) {
                    sysYield()
                }
                if (sysGrowMem(10)) { out[6] = 1 }
                if (!sysGrowMem(5)) { out[7] = 1 }
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val procPrg = procDir.resolve("proc.prg").toAbsolutePath()
        val procRc = runCli(
            listOf(
                "--os-proc", "-o", procPrg.toString(),
                "stdlib/wolin/os/syscalls.kt",
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc)
        val prgBytes = procPrg.readBytes()
        val procBytes = prgBytes.copyOfRange(2, prgBytes.size)

        val dir = Files.createTempDirectory("wolinc-os-proc-run")
        dir.resolve("proc.bin").writeBytes(procBytes)
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import c64.reu.*
            import wolin.os.*
            var procBuf: ubyte[${procBytes.size}] = incbin("proc.bin")
            var out: ubyte[16]^0x0400
            fun supervisor(arg: uword) {
                while (out[2] != 0x7a) { osYield() }
                osSleep(4)
                val bank2: ubyte = osAllocProcBank()
                out[4] = bank2
                out[5] = 1
                while (true) {}
            }
            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    val bank: ubyte = osAllocProcBank()
                    out[0] = bank
                    if (bank != 0) {
                        swapOut(addrOf(procBuf), udword(bank.toUword(), 0x5000), uword(${procBytes.size and 0xff}, ${(procBytes.size shr 8) and 0xff}))
                        val tid: ubyte = sysExecReu(bank, 2)
                        out[1] = tid
                        osSpawn(supervisor, 0, 1)
                        osStart()
                    }
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-os-proc-run-ir")
        try {
            val linked = compileToPrgFile(
                inputs = listOf(
                    stdlib.resolve("c64/cia.kt"),
                    stdlib.resolve("c64/reu.kt"),
                    stdlib.resolve("c64/ultimate.kt"),
                    stdlib.resolve("wolin/os/kernel.kt"),
                    stdlib.resolve("wolin/os/sync.kt"),
                    stdlib.resolve("wolin/os/mailbox.kt"),
                    stdlib.resolve("wolin/os/loader.kt"),
                    stdlib.resolve("wolin/os/syscall_impl.kt"),
                    stdlib.resolve("wolin/os/syscalls.kt"),
                    main,
                ),
                output = output,
                sdk = sdk,
                workDir = workDir,
                osKernel = true,
            ) ?: error("wolinc failed to compile embedded-process test")
            assertTrue(linked.isNotEmpty())
            val mem = ViceRunner().run(
                output,
                0x0400,
                0x041F,
                4_500L,
                listOf("-reu", "-reusize", "512"),
            )
            val dump = mem.take(16).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(2.toByte(), mem[0], "process bank dump=$dump")
            assertTrue((mem[1].toInt() and 0xff) in 0..15, "sysExecReu returned task id dump=$dump")
            assertEquals(0x7a.toByte(), mem[2], "process ran dump=$dump")
            assertEquals(0x55.toByte(), mem[8], "intra-process thread ran dump=$dump")
            assertTrue((mem[9].toInt() and 0xff) in 0..15, "sysSpawnThread returned task id dump=$dump")
            assertEquals(1.toByte(), mem[6], "grow-mem accepted dump=$dump")
            assertEquals(1.toByte(), mem[7], "grow-mem rejected shrink dump=$dump")
            assertEquals(2.toByte(), mem[4], "bank freed and reused after last thread exit dump=$dump")
            assertEquals(1.toByte(), mem[5], "supervisor completed after process exit dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun c1541(vararg args: String) {
        val process = ProcessBuilder(listOf("c1541") + args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val rc = process.waitFor()
        if (rc != 0) error("c1541 failed ($rc): $output")
    }

    @Test fun `wproc loaded from disk via KERNAL rejects truncation and runs valid image`() {
        val procDir = Files.createTempDirectory("wolinc-file-proc")
        val procSrc = procDir.resolve("proc.kt")
        procSrc.writeText(
            """
            package app
            import wolin.os.*
            var out: ubyte[16]^0x0400
            fun main() {
                out[3] = 0x7a
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val procPrg = procDir.resolve("proc.prg").toAbsolutePath()
        val procRc = runCli(
            listOf(
                "--os-proc", "-o", procPrg.toString(),
                "stdlib/wolin/os/syscalls.kt",
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc)
        val fullBytes = procPrg.readBytes()
        val truncPrg = procDir.resolve("trunc.prg")
        truncPrg.writeBytes(fullBytes.copyOfRange(0, fullBytes.size - 12))
        val d64 = procDir.resolve("disk.d64")
        c1541("-format", "wolin,01", "d64", d64.toString())
        c1541("-attach", d64.toString(), "-write", procPrg.toString(), "proc")
        c1541("-attach", d64.toString(), "-write", truncPrg.toString(), "trunc")

        val dir = Files.createTempDirectory("wolinc-file-run")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import wolin.os.*
            var out: ubyte[16]^0x0400
            var nameGood: ubyte[4] = [80, 82, 79, 67]
            var nameBad: ubyte[5] = [84, 82, 85, 78, 67]
            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    val bank: ubyte = osAllocProcBank()
                    out[0] = bank
                    val bad: ubyte = osLoadProcessFromFile(bank, addrOf(nameBad), 5, 2, 8)
                    out[1] = if (bad == TASK_NONE) 1 else 0
                    out[4] = osLoadLastError
                    val tid: ubyte = osLoadProcessFromFile(bank, addrOf(nameGood), 4, 2, 8)
                    out[2] = tid
                    out[5] = osLoadLastError
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-file-run-ir")
        try {
            val linked = compileToPrgFile(
                inputs = listOf(
                    stdlib.resolve("c64/cia.kt"),
                    stdlib.resolve("c64/reu.kt"),
                    stdlib.resolve("c64/ultimate.kt"),
                    stdlib.resolve("wolin/os/kernel.kt"),
                    stdlib.resolve("wolin/os/sync.kt"),
                    stdlib.resolve("wolin/os/mailbox.kt"),
                    stdlib.resolve("wolin/os/loader.kt"),
                    stdlib.resolve("wolin/os/syscall_impl.kt"),
                    stdlib.resolve("wolin/os/syscalls.kt"),
                    main,
                ),
                output = output,
                sdk = sdk,
                workDir = workDir,
                osKernel = true,
            ) ?: error("wolinc failed to compile file loader test")
            assertTrue(linked.isNotEmpty())
            val mem = ViceRunner().run(
                output,
                0x0400,
                0x041F,
                5_000L,
                listOf(
                    "-reu", "-reusize", "512",
                    "-autostartprgmode", "1",
                    "-8", d64.toString(),
                ),
            )
            val dump = mem.take(16).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(2.toByte(), mem[0], "process bank dump=$dump")
            assertEquals(1.toByte(), mem[1], "truncated image rejected dump=$dump")
            assertTrue((mem[2].toInt() and 0xff) in 0..15, "valid file loader returned task id dump=$dump")
            assertEquals(0x7a.toByte(), mem[3], "file-loaded process ran dump=$dump")
            assertEquals(5.toByte(), mem[4], "truncated error code dump=$dump")
            assertEquals(0.toByte(), mem[5], "valid load error code dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `two disk-independent wproc processes communicate via sysSend and sysRecv`() {
        fun buildProc(dir: Path, name: String, source: String): ByteArray {
            val src = dir.resolve("$name.kt")
            src.writeText(source.trimIndent())
            val prg = dir.resolve("$name.prg").toAbsolutePath()
            val rc = runCli(
                listOf(
                    "--os-proc", "-o", prg.toString(),
                    "stdlib/wolin/os/syscalls.kt",
                    src.toString(),
                ),
            )
            assertEquals(0, rc, "compile $name")
            val bytes = prg.readBytes()
            return bytes.copyOfRange(2, bytes.size)
        }
        val procDir = Files.createTempDirectory("wolinc-ipc-procs")
        val bytesA = buildProc(
            procDir, "app_a",
            """
            package demo.proc_a
            import wolin.os.*
            fun main() {
                var n: ubyte = 1
                while (n <= 3) {
                    sysSend(1, uword(0, n))
                    sysSleep(2)
                    n++
                }
                sysExit()
                while (true) {}
            }
            """,
        )
        val bytesB = buildProc(
            procDir, "app_b",
            """
            package demo.proc_b
            import wolin.os.*
            var out: ubyte[16]^0x0400
            fun main() {
                var count: ubyte = 0
                while (count < 3) {
                    var msg: uword = 0
                    if (sysRecv(1, msg)) {
                        out[2 + count.toUword()] = msg.lo
                        count++
                    }
                }
                sysExit()
                while (true) {}
            }
            """,
        )
        val dir = Files.createTempDirectory("wolinc-ipc-run")
        dir.resolve("a.bin").writeBytes(bytesA)
        dir.resolve("b.bin").writeBytes(bytesB)
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package demo.os
            import c64.reu.*
            import wolin.os.*
            var bufA: ubyte[${bytesA.size}] = incbin("a.bin")
            var bufB: ubyte[${bytesB.size}] = incbin("b.bin")
            var out: ubyte[16]^0x0400
            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    val bankA: ubyte = osAllocProcBank()
                    out[0] = bankA
                    if (bankA != 0) {
                        swapOut(addrOf(bufA), udword(bankA.toUword(), 0x5000), uword(${bytesA.size and 0xff}, ${(bytesA.size shr 8) and 0xff}))
                        out[1] = sysExecReu(bankA, 2)
                    }
                    val bankB: ubyte = osAllocProcBank()
                    out[5] = bankB
                    if (bankB != 0) {
                        swapOut(addrOf(bufB), udword(bankB.toUword(), 0x5000), uword(${bytesB.size and 0xff}, ${(bytesB.size shr 8) and 0xff}))
                        out[6] = sysExecReu(bankB, 2)
                    }
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-ipc-run-ir")
        try {
            val linked = compileToPrgFile(
                inputs = listOf(
                    stdlib.resolve("c64/cia.kt"),
                    stdlib.resolve("c64/reu.kt"),
                    stdlib.resolve("c64/ultimate.kt"),
                    stdlib.resolve("wolin/os/kernel.kt"),
                    stdlib.resolve("wolin/os/sync.kt"),
                    stdlib.resolve("wolin/os/mailbox.kt"),
                    stdlib.resolve("wolin/os/loader.kt"),
                    stdlib.resolve("wolin/os/syscall_impl.kt"),
                    stdlib.resolve("wolin/os/syscalls.kt"),
                    main,
                ),
                output = output,
                sdk = sdk,
                workDir = workDir,
                osKernel = true,
            ) ?: error("wolinc failed to compile IPC test")
            assertTrue(linked.isNotEmpty())
            val mem = ViceRunner().run(
                output,
                0x0400,
                0x041F,
                5_000L,
                listOf("-reu", "-reusize", "512"),
            )
            val dump = mem.take(16).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(2.toByte(), mem[0], "process A bank dump=$dump")
            assertTrue((mem[1].toInt() and 0xff) in 0..15, "process A spawned dump=$dump")
            assertEquals(3.toByte(), mem[5], "process B bank dump=$dump")
            assertTrue((mem[6].toInt() and 0xff) in 0..15, "process B spawned dump=$dump")
            assertEquals(1.toByte(), mem[2], "message 1 dump=$dump")
            assertEquals(2.toByte(), mem[3], "message 2 dump=$dump")
            assertEquals(3.toByte(), mem[4], "message 3 dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    @Test fun `hires process saves and restores color shadow and window across foreground switch`() {
        val procDir = Files.createTempDirectory("wolinc-hires-image")
        val procSrc = procDir.resolve("hires.kt")
        procSrc.writeText(
            """
            package app
            import wolin.os.*
            var out: ubyte[16]^0x0400
            var colorRam: ubyte[uword]^0xd800
            var screenRam: ubyte[uword]^0x8000
            var bitmap: ubyte[uword]^0xa000
            fun main() {
                if (sysAcquireDisplay()) {
                    if (sysAllocHires()) { out[2] = 1 }
                }
                colorRam[0] = 5
                screenRam[0] = 0x11
                bitmap[0] = 0x22
                sysSleep(3)
                out[3] = if (colorRam[0] == 5) 1 else 0
                out[4] = if (screenRam[0] == 0x11 && bitmap[0] == 0x22) 1 else 0
                out[5] = 1
                while (true) {
                    sysYield()
                }
            }
            """.trimIndent(),
        )
        val procPrg = procDir.resolve("hires.prg").toAbsolutePath()
        val procRc = runCli(
            listOf(
                "--os-proc-hires", "-o", procPrg.toString(),
                "stdlib/wolin/os/syscalls.kt",
                procSrc.toString(),
            ),
        )
        assertEquals(0, procRc)
        val prgBytes = procPrg.readBytes()
        val procBytes = prgBytes.copyOfRange(2, prgBytes.size)

        val dir = Files.createTempDirectory("wolinc-hires-run")
        dir.resolve("hires.bin").writeBytes(procBytes)
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import c64.reu.*
            import wolin.os.*
            var procBuf: ubyte[${procBytes.size}] = incbin("hires.bin")
            var out: ubyte[16]^0x0400
            var colorRam: ubyte[uword]^0xd800
            var screenRam: ubyte[uword]^0x8000
            var bitmap: ubyte[uword]^0xa000
            fun supervisor(arg: uword) {
                while (out[2] != 1) { osYield() }
                colorRam[0] = 9
                screenRam[0] = 0x99
                bitmap[0] = 0x99
                out[6] = 1
                while (out[5] == 0) { osYield() }
                out[7] = 1
                while (true) { osYield() }
            }
            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    val bank: ubyte = osAllocProcBank()
                    if (bank != 0) {
                        swapOut(addrOf(procBuf), udword(bank.toUword(), 0x5000), uword(${procBytes.size and 0xff}, ${(procBytes.size shr 8) and 0xff}))
                        sysExecReu(bank, 2)
                        osSpawn(supervisor, 0, 1)
                        osStart()
                    }
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val stdlib = Path.of("stdlib")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-hires-run-ir")
        try {
            val linked = compileToPrgFile(
                inputs = listOf(
                    stdlib.resolve("c64/cia.kt"),
                    stdlib.resolve("c64/reu.kt"),
                    stdlib.resolve("c64/ultimate.kt"),
                    stdlib.resolve("wolin/os/kernel.kt"),
                    stdlib.resolve("wolin/os/sync.kt"),
                    stdlib.resolve("wolin/os/mailbox.kt"),
                    stdlib.resolve("wolin/os/loader.kt"),
                    stdlib.resolve("wolin/os/syscall_impl.kt"),
                    stdlib.resolve("wolin/os/syscalls.kt"),
                    main,
                ),
                output = output,
                sdk = sdk,
                workDir = workDir,
                osKernel = true,
            ) ?: error("wolinc failed to compile hires switching test")
            assertTrue(linked.isNotEmpty())
            val mem = ViceRunner().run(
                output,
                0x0400,
                0x041F,
                5_000L,
                listOf("-reu", "-reusize", "512"),
            )
            val dump = mem.take(16).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(1.toByte(), mem[2], "hires allocation succeeded dump=$dump")
            assertEquals(1.toByte(), mem[3], "color shadow restored after switch dump=$dump")
            assertEquals(1.toByte(), mem[4], "hires screen/bitmap restored after window swap dump=$dump")
            assertEquals(1.toByte(), mem[5], "hires process completed checks dump=$dump")
            assertEquals(1.toByte(), mem[6], "resident task ran and overwrote live color/window dump=$dump")
            assertEquals(1.toByte(), mem[7], "resident task observed hires completion dump=$dump")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
