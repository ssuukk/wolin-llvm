package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NakedIrqIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `naked interrupt fun emits naked attribute and direct rti without interrupt prologue`() {
        val out = ir("""
            naked interrupt fun irq() {
                asm("inc ${'$'}d019")
            }
        """.trimIndent())
        assertTrue(out.contains("attributes #0 = { naked }"), out)
        assertFalse(out.contains("\"interrupt\""), out)
        assertTrue(out.contains("call void asm sideeffect \"rti\", \"\"()"), out)
        assertTrue(out.contains("unreachable"), out)
    }

    @Test fun `naked interrupt fun with plain return and return@address emits direct exits`() {
        val out = ir("""
            var flag: ubyte^0xd019
            naked interrupt fun irq() {
                if (flag == 0) return
                return@0xea31
            }
        """.trimIndent())
        assertTrue(out.contains("attributes #0 = { naked }"), out)
        assertFalse(out.contains(".__body"), out)
        assertTrue(out.contains("call void asm sideeffect \"rti\", \"\"()"), out)
        assertTrue(out.contains("call void asm sideeffect \"jmp \$\$ea31\", \"\"()"), out)
    }
}
