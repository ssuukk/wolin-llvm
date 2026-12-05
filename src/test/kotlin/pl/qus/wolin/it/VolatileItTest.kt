package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** A `volatile` global shared with an `interrupt fun` is never hoisted out of a wait loop by `-O2`. */
class VolatileItTest {

    @Test fun `main loop observes volatile global updated by interrupt handler`() {
        val bytes = runProgram("""
            volatile var ticks: ubyte = 0

            interrupt fun onIrq() {
                ticks++
                return@0xea31
            }

            fun main() {
                var mask: bool^CPU.I = true
                var vec: uword^0x314 = 0
                var out: ubyte^0x400 = 0
                vec = onIrq
                mask = false
                while (ticks == 0) {}
                out = 77
                while (true) {}
            }
        """)
        assertEquals(77, bytes[0].toInt() and 0xFF)
    }
}
