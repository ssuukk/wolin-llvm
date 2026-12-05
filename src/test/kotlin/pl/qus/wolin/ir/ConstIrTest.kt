package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.it.emitIr
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `const` is inlined at every use and has no storage: no global slot, no
 * local `alloca`, no init store.
 */
class ConstIrTest {

    @Test fun `a constant global is inlined and has no storage`() {
        val ir = emitIr("""
            const val MAX: ubyte = 5
            fun main() {
                var out: ubyte^0x400 = 0
                out = MAX
                while (true) {}
            }
        """)
        assertTrue(ir.contains("store volatile i8 5"), ir)
        assertFalse(ir.contains("MAX"), ir)
    }

    @Test fun `a constant local is inlined and gets no slot`() {
        val ir = emitIr("""
            fun main() {
                const val LOCAL: ubyte = 7
                var out: ubyte^0x400 = 0
                out = LOCAL
                while (true) {}
            }
        """)
        assertTrue(ir.contains("store volatile i8 7"), ir)
        assertFalse(ir.contains("LOCAL"), ir)
        assertFalse(ir.contains("alloca i8"), ir)
    }

    @Test fun `a global initialised from a constant is static data`() {
        val ir = emitIr("""
            const val MAX: ubyte = 5
            var base: ubyte = MAX
            fun main() {
                var out: ubyte^0x400 = 0
                out = base
                while (true) {}
            }
        """)
        assertTrue(ir.contains("global i8 5"), ir)
    }

    @Test fun `a constant of a wider type keeps its width`() {
        val ir = emitIr("""
            const val MASK: uword = 0xFF00
            fun main() {
                var m: uword = MASK
                var out: ubyte^0x400 = 0
                out = 1
                while (true) {}
            }
        """)
        assertTrue(ir.contains("store i16 65280"), ir)
        assertFalse(ir.contains("MASK"), ir)
    }

    @Test fun `a boolean constant is inlined as a boolean`() {
        val ir = emitIr("""
            const val ON: bool = true
            fun main() {
                var out: ubyte^0x400 = 0
                if (ON) { out = 1 }
                while (true) {}
            }
        """)
        assertTrue(ir.contains("i1 true"), ir)
        assertFalse(ir.contains("ON"), ir)
    }

    @Test fun `a constant is not declared in the init function`() {
        val ir = emitIr("""
            const val MAX: ubyte = 5
            var base: ubyte = MAX
            fun main() {
                var out: ubyte^0x400 = 0
                out = base
                while (true) {}
            }
        """)
        assertFalse(ir.contains("MAX"), ir)
    }

    @Test fun `a constant expression is folded and inlined with no storage`() {
        val ir = emitIr("""
            const val VIC_BASE: uword = 0xd000
            const val BORDER = VIC_BASE + 0x20
            fun main() {
                const val OFFSET: uword = 1
                const val BG0 = BORDER + OFFSET
                var out: uword^0x400 = 0
                out = BG0
                while (true) {}
            }
        """)
        assertTrue(ir.contains("store volatile i16 53281"), ir)
        assertFalse(ir.contains("VIC_BASE"), ir)
        assertFalse(ir.contains("BORDER"), ir)
        assertFalse(ir.contains("OFFSET"), ir)
        assertFalse(ir.contains("BG0"), ir)
    }
}
