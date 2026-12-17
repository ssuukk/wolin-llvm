package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompiledFile
import pl.qus.wolin.driver.DriverModule
import pl.qus.wolin.driver.runCli
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OsSwitchRuntimeTest {

    @Test fun `DriverModule omits OsSwitchRuntime for non-OS programs`() {
        val ir = DriverModule(IrBuilder()).emit(
            listOf(CompiledFile("t.kt", "t", "define void @\"t.main\"() { ret void }", null)),
        )
        assertFalse(ir.contains("__osSoftSwitch"), ir)
        assertFalse(ir.contains("__osTickIrqKernal"), ir)
        assertFalse(ir.contains("@llvm.used"), ir)
    }

    @Test fun `DriverModule emits OsSwitchRuntime and llvm-used anchor when declared`() {
        val ir = DriverModule(IrBuilder()).emit(
            listOf(
                CompiledFile(
                    "kernel.kt",
                    "wolin.os.kernel",
                    "define void @\"wolin.os.kernel.main\"() { ret void }",
                    null,
                    externalSymbols = setOf(
                        "wolin.os.kernel.__osSoftSwitch",
                        "wolin.os.kernel.__osTickIrqKernal",
                        "wolin.os.kernel.__osTickIrqHw",
                        "wolin.os.kernel.__osStartFirst",
                    ),
                ),
            ),
        )
        assertTrue(ir.contains("wolin.os.kernel.__osSoftSwitch"), ir)
        assertTrue(ir.contains("wolin.os.kernel.__osTickIrqKernal"), ir)
        assertTrue(ir.contains("wolin.os.kernel.__osTickIrqHw"), ir)
        assertTrue(ir.contains("wolin.os.kernel.__osStartFirst"), ir)
        assertTrue(ir.contains("@llvm.used"), ir)
    }

    @Test fun `OsSwitchRuntime assembles and LTO-links cleanly with c64-os-ld`() {
        val dir = Files.createTempDirectory("wolinc-os-switch-link")
        val kernel = dir.resolve("kernel.kt")
        kernel.writeText(
            """
            package wolin.os

            internal external fun __osSoftSwitch()
            internal external fun __osTickIrqKernal()
            internal external fun __osTickIrqHw()
            internal external fun __osStartFirst()

            @zeropage internal var osCurTask: ubyte = 0
            @zeropage internal var osLockDepth: ubyte = 0
            @zeropage internal var osSliceLeft: ubyte = 2
            @zeropage internal var osSleepPending: ubyte = 0
            @zeropage internal var osReschedFlag: ubyte = 0
            @zeropage internal var osNextWakeLo: ubyte = 0
            @zeropage internal var osNextWakeHi: ubyte = 0
            @zeropage internal var osTicksLo: ubyte = 0
            @zeropage internal var osTicksHi: ubyte = 0
            @zeropage internal var osActiveProcBank: ubyte = 0
            @zeropage internal var osActiveProcBaseHi: ubyte = 0
            @zeropage internal var osActiveProcPages: ubyte = 0
            @zeropage internal var osActiveZpBank: ubyte = 0
            internal var osHiresEnabled: bool = false

            internal var osTcbHwSp: ubyte[16]
            internal var osTcbReuLo: ubyte[16]
            internal var osTcbReuHi: ubyte[16]
            internal var osTcbReuBank: ubyte[16]
            internal var osTcbProcBank: ubyte[16]
            internal var osTcbProcBaseHi: ubyte[16]
            internal var osTcbProcPages: ubyte[16]

            internal noinline fun osSchedule() {
                osSliceLeft = 2
            }

            noinline fun osPanic(code: ubyte) {
                var border: ubyte^0xd020 = code
                while (true) {}
            }

            fun main() {
                var sink: uword^0x0400 = __osTickIrqKernal
                var sink2: uword^0x0402 = __osTickIrqHw
                __osSoftSwitch()
                __osStartFirst()
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("os_stub.prg")
        val rc = runCli(listOf("--os", "-o", prg.toString(), kernel.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("os_stub.prg.map").readText()
        assertTrue(map.contains("wolin.os.kernel.__osSoftSwitch"), map)
        assertTrue(map.contains("wolin.os.kernel.__osTickIrqKernal"), map)
        assertTrue(map.contains("wolin.os.kernel.__osTickIrqHw"), map)
        assertTrue(map.contains("wolin.os.kernel.__osStartFirst"), map)
        assertTrue(map.contains("wolin.os.kernel.osSchedule\$"), map)
    }
}
