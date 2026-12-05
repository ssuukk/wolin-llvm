package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class HardwareStructItTest {

    @Test fun `volatile struct with val fields, offset, pad, and impl method runs on 6502`() {
        val bytes = runProgram("""
            volatile struct FakeChip {
                var ctrl: ubyte
                pad(2)
                @offset(4) val status: ubyte
                var outVal: ubyte
                pad(2)
            }
            impl FakeChip {
                fun copyStatus() {
                    this.outVal = this.status + this.ctrl
                }
            }
            var chips: FakeChip[ubyte, 2]^0x3000
            fun main() {
                var raw: ubyte[16]^0x3000
                raw[4] = 30
                raw[12] = 40
                chips[0].ctrl = 5
                chips[1].ctrl = 7
                chips[0].copyStatus()
                chips[1].copyStatus()
                var out: ubyte[4]^0x0400
                out[0] = chips[0].outVal
                out[1] = chips[1].outVal
                while (true) {}
            }
        """.trimIndent())
        assertEquals(35, bytes[0].toInt() and 0xFF)
        assertEquals(47, bytes[1].toInt() and 0xFF)
    }

    @Test fun `val struct fields receive default initialisers and ordinary struct impl optimizes cleanly`() {
        val bytes = runProgram("""
            struct Item {
                val tag: ubyte = 10
                var count: ubyte = 2
            }
            impl Item {
                fun compute(): ubyte {
                    this.count += 3
                    return this.tag + this.count
                }
            }
            var gItem: Item
            fun main() {
                var lItem: Item
                var out: ubyte[2]^0x0400
                out[0] = gItem.compute()
                out[1] = lItem.compute()
                while (true) {}
            }
        """.trimIndent())
        assertEquals(15, bytes[0].toInt() and 0xFF)
        assertEquals(15, bytes[1].toInt() and 0xFF)
    }
}
