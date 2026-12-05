package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class AsmIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `raw asm preserves ASCII case and escapes hex dollar without PETSCII mangling`() {
        val out = ir("""
            fun main() {
                asm("inc ${'$'}d019\nbit ${'$'}ea")
            }
        """.trimIndent())
        assertTrue(
            out.contains("call void asm sideeffect \"inc \$\$d019\\0Abit \$\$ea\", \"~{a},~{x},~{y},~{flags},~{memory}\"()"),
            out,
        )
    }

    @Test fun `nop and brk emit minimal unclobbered inline asm`() {
        val out = ir("""
            fun main() {
                nop()
                brk()
            }
        """.trimIndent())
        assertTrue(out.contains("call void asm sideeffect \"nop\", \"\"()"), out)
        assertTrue(out.contains("call void asm sideeffect \"brk\", \"\"()"), out)
    }

    @Test fun `constrained asm emits operands and preserves operand placeholders`() {
        val out = ir("""
            fun f(x: ubyte): ubyte {
                val r: ubyte = asm("clc\nadc #1", "=a,0", x)
                return r
            }
        """.trimIndent())
        assertTrue(out.contains("call i8 asm sideeffect \"clc\\0Aadc #1\", \"=a,0\"(i8 %x)"), out)
    }
}
