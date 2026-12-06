package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Typed enums and expression enum entries on the real 6502. */
class TypedEnumItTest {

    @Test fun `uword enum and bitmask expression enum run on 6502`() {
        val bytes = runProgram(
            """
            const val VIC_BASE: uword = 0xd000
            enum VicReg : uword {
                BORDER = VIC_BASE + 0x20,
                BG0,
            }
            enum SpriteMask {
                SPRITE0 = 0x01,
                SPRITE1 = 0x02,
                BOTH = SPRITE0 | SPRITE1,
            }
            fun main() {
                var out0: uword^0x400 = 0
                var out2: ubyte^0x402 = 0
                var reg: VicReg = VicReg.BG0
                out0 = reg
                out2 = SpriteMask.BOTH
                while (true) {}
            }
            """.trimIndent(),
        )
        val lo = bytes[0].toInt() and 0xFF
        val hi = bytes[1].toInt() and 0xFF
        assertEquals(0xd021, lo or (hi shl 8))
        assertEquals(0x03, bytes[2].toInt() and 0xFF)
    }

    @Test fun `named enums in struct field initialisers and trait signatures run on 6502`() {
        val bytes = runProgram(
            """
            const val VIC_BASE: uword = 0xd000
            enum IoErr { OK, FAIL = 7 }
            enum VicReg : uword { BORDER = VIC_BASE + 0x20, BG0 }
            trait Device {
                fun error(): IoErr
                fun setReg(reg: VicReg, err: IoErr): VicReg
            }
            struct Port {
                var err: IoErr = IoErr.FAIL
                var reg: VicReg = VicReg.BORDER
            }
            impl Port : Device {
                fun error(): IoErr { return this.err }
                fun setReg(reg: VicReg, err: IoErr): VicReg {
                    this.reg = reg
                    this.err = err
                    return this.reg
                }
            }
            var gPort: Port
            fun main() {
                var lPort: Port
                var d: Device = lPort
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: uword^0x402 = 0
                out0 = gPort.error()
                val newReg: VicReg = d.setReg(VicReg.BG0, IoErr.OK)
                out1 = d.error()
                out2 = newReg
                while (true) {}
            }
            """.trimIndent(),
        )
        assertEquals(7, bytes[0].toInt() and 0xFF)
        assertEquals(0, bytes[1].toInt() and 0xFF)
        val lo = bytes[2].toInt() and 0xFF
        val hi = bytes[3].toInt() and 0xFF
        assertEquals(0xd021, lo or (hi shl 8))
    }
}
