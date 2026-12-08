package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class SizeOfIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `sizeOf lowers to compile-time i16 constant`() {
        val out = ir("""
            struct Enemy {
                var x: uword
                var y: ubyte
                var hp: ubyte
            }
            const val ENEMY_BYTES = sizeOf<Enemy>()
            fun main(): uword {
                var e: Enemy
                val a: uword = sizeOf<Enemy[4]>()
                val b: uword = sizeOf(e)
                return a + b + ENEMY_BYTES
            }
        """.trimIndent())
        assertTrue(out.contains("i16 16") || out.contains("store i16 16"), out)
        assertTrue(out.contains("i16 4") || out.contains("store i16 4"), out)
    }

    @Test fun `sizeOf of an own type is two bytes`() {
        val out = ir("""
            struct E { var hp: ubyte }
            const val N: uword = sizeOf<own E>()
            fun main(): uword { return N }
        """.trimIndent())
        assertTrue(out.contains("i16 2"), out)
    }
}
