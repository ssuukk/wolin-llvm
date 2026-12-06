package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForLoopIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `inclusive ubyte loop to 255 checks equality before increment so it never wraps`() {
        val out = ir("""
            fun main() {
                var sum: ubyte = 0
                for (i in 0..255) { sum = sum + i }
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("icmp ugt i8 0, 255"), out)
        assertTrue(out.contains("icmp eq i8 "), out)
        assertTrue(out.contains(", 255"), out)
        assertTrue(out.contains("add i8 "), out)
    }

    @Test fun `inclusive stepped loop uses unsigned remaining distance check`() {
        val out = ir("""
            fun main() {
                var sum: ubyte = 0
                for (i in 0..255 step 2) { sum = sum + i }
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("sub i8 255, "), out)
        assertTrue(out.contains("icmp uge i8 "), out)
        assertTrue(out.contains(", 2"), out)
    }

    @Test fun `until loop uses unsigned less-than comparison`() {
        val out = ir("""
            fun main() {
                var sum: ubyte = 0
                for (i in 0 until 40) { sum = sum + i }
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("icmp uge i8 0, 40"), out)
        assertTrue(out.contains("icmp ult i8 "), out)
    }

    @Test fun `downTo loop checks equality to end before decrement`() {
        val out = ir("""
            fun main() {
                var sum: ubyte = 0
                for (i in 10 downTo 0) { sum = sum + i }
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("icmp ult i8 10, 0"), out)
        assertTrue(out.contains("icmp eq i8 "), out)
        assertTrue(out.contains("sub i8 "), out)
    }

    @Test fun `leaf interrupt with for loop keeps trampoline rather than naked rti`() {
        val out = ir("""
            interrupt fun irq() {
                var acc: ubyte^0x0400 = 0
                for (i in 0..7) { acc = i }
                return@0xea31
            }
            fun main() { while (true) {} }
        """.trimIndent())
        assertFalse(out.contains("define void @t.irq() #0"), out)
    }
}
