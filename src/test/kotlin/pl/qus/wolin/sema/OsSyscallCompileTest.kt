package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.driver.runCli
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OsSyscallCompileTest {

    private fun kernelInputs(main: Path): List<Path> {
        val stdlib = Path.of("stdlib")
        return listOf(
            stdlib.resolve("c64/cia.kt"),
            stdlib.resolve("c64/reu.kt"),
            stdlib.resolve("c64/ultimate.kt"),
            stdlib.resolve("wolin/os/kernel.kt"),
            stdlib.resolve("wolin/os/sync.kt"),
            stdlib.resolve("wolin/os/mailbox.kt"),
            stdlib.resolve("wolin/os/loader.kt"),
            stdlib.resolve("wolin/os/syscall_impl.kt"),
            main,
        )
    }

    @Test fun `kernel links syscall jump table at 0x0900 with every vector`() {
        val dir = Files.createTempDirectory("wolinc-syscall-kernel")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import wolin.os.*
            var sink: ubyte^0x0400
            fun main() {
                if (osInit(useKernalIrq = false, tickLatch = 19704, quantum = 20)) {
                    sink = 1
                    osStart()
                }
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("kernel.prg")
        val rc = runCli(
            listOf("--os-kernel", "-o", prg.toString()) + kernelInputs(main).map { it.toString() },
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("kernel.prg.map").readText()
        assertTrue(Regex("""\n\s*900\s+900\s+80\s+1\s+\.kernel_syscalls""").containsMatchIn(map), map)
        for (helper in listOf(
            "sysYieldImpl", "sysSleepImpl", "sysExitImpl", "sysTicksImpl",
            "sysCurrentTaskImpl", "sysSpawnThreadImpl", "sysSendImpl", "sysRecvImpl",
            "sysSemWaitImpl", "sysSemSignalImpl", "sysPrintChImpl", "sysGrowMemImpl",
            "sysExecReuImpl", "sysAllocHiresImpl", "sysAcquireDisplayImpl",
            "sysReleaseDisplayImpl",
        )) {
            assertTrue(map.contains("wolin.os.syscall_impl.$helper\$"), "missing $helper in map")
        }
        val bytes = prg.readBytes()
        fun at(addr: Int): Int = bytes[2 + (addr - 0x0801)].toInt() and 0xff
        for (i in 0 until 15) {
            val vector = 0x0900 + i * 3
            assertEquals(0x4c, at(vector), "vector $vector must be JMP")
            val target = (at(vector + 1) or (at(vector + 2) shl 8))
            assertTrue(target in 0x0980 until 0x4000, "vector $vector target $target outside kernel text")
        }
        for (addr in 0x0930 until 0x0980) {
            assertEquals(0, at(addr), "padding byte at $addr must be zero")
        }
    }

    @Test fun `standalone proc image compiles and links calls to every syscall vector`() {
        val dir = Files.createTempDirectory("wolinc-syscall-proc")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import wolin.os.*
            var out: ubyte[16]^0x0400
            fun main() {
                sysYield()
                val t: uword = sysTicks()
                out[0] = t.lo
                out[1] = sysCurrentTask()
                val tid: ubyte = sysSpawnThread(0x4010, 2)
                out[2] = tid
                sysSleep(t)
                if (sysSend(1, 0x1234)) { out[3] = 1 }
                var msg: uword = 0
                if (sysRecv(1, msg)) { out[4] = msg.lo }
                if (sysSemWait(0)) { out[5] = 1 }
                sysSemSignal(0)
                sysPrintCh(65)
                if (sysGrowMem(10)) { out[6] = 1 }
                out[7] = sysExecReu(2, 1)
                if (sysAcquireDisplay()) {
                    if (sysAllocHires()) { out[8] = 1 }
                    sysReleaseDisplay()
                }
                sysExit()
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("app.prg")
        val rc = runCli(
            listOf(
                "--os-proc", "-o", prg.toString(),
                "stdlib/wolin/os/syscalls.kt",
                main.toString(),
            ),
        )
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("app.prg.map").readText()
        assertTrue(map.contains("__proc_header_start = 0x4000"), map)
        val bytes = prg.readBytes()
        var foundYield = false
        var foundRecv = false
        for (i in 0 until bytes.size - 2) {
            if ((bytes[i].toInt() and 0xff) == 0x20) {
                val lo = bytes[i + 1].toInt() and 0xff
                val hi = bytes[i + 2].toInt() and 0xff
                val addr = lo or (hi shl 8)
                if (addr == 0x0900) foundYield = true
                if (addr == 0x0915) foundRecv = true
            }
        }
        assertTrue(foundYield, "process image must contain jsr \$0900")
        assertTrue(foundRecv, "process image must contain jsr \$0915")
    }
}
