package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.it.emitIr
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Enum entries are constants, not storage. */
class EnumIrTest {

    @Test fun `an anonymous entry is inlined and has no storage`() {
        val ir = emitIr("""
            enum { PENDING = 0, RUNNING = 5, ERROR = 255 }
            fun main() {
                var state: ubyte = RUNNING
                var out: ubyte^0x400 = 0
                out = state
                while (true) {}
            }
        """)
        assertTrue(ir.contains("store i8 5"), ir)
        assertFalse(ir.contains("RUNNING"), ir)
        assertFalse(ir.contains("ERROR"), ir)
    }

    @Test fun `a named entry is inlined and has no storage`() {
        val ir = emitIr("""
            enum Status { PENDING = 0, RUNNING = 5, ERROR = 255 }
            fun main() {
                var state: Status = Status.RUNNING
                var out: ubyte^0x400 = 0
                out = state
                while (true) {}
            }
        """)
        assertTrue(ir.contains("store i8 5"), ir)
        assertFalse(ir.contains("RUNNING"), ir)
        assertFalse(ir.contains("Status"), ir)
    }

    @Test fun `an entry initialises a global at compile time`() {
        val ir = emitIr("""
            enum Status { RUNNING = 5 }
            var state: ubyte = Status.RUNNING
            fun main() {
                var out: ubyte^0x400 = 0
                out = state
                while (true) {}
            }
        """)
        assertTrue(ir.contains("global i8 5"), ir)
    }

    @Test fun `a uword enum entry inlines as i16 with no storage`() {
        val ir = emitIr("""
            const val VIC_BASE: uword = 0xd000
            enum VicReg : uword {
                BORDER = VIC_BASE + 0x20,
                BG0,
            }
            fun main() {
                var reg: VicReg = VicReg.BG0
                var out: uword^0x400 = 0
                out = reg
                while (true) {}
            }
        """)
        assertTrue(ir.contains("store i16 53281"), ir)
        assertFalse(ir.contains("VicReg"), ir)
        assertFalse(ir.contains("BORDER"), ir)
    }
}
