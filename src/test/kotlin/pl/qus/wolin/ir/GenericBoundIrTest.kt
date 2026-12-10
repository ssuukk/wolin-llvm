package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GenericBoundIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `a struct instantiation calls the bound method directly without a vtable`() {
        val out = ir(
            "trait Shape { fun area(): uword }\n" +
                "struct R { var w: ubyte }\n" +
                "impl R : Shape { fun area(): uword { return this.w.toUword() } }\n" +
                "fun <T : Shape> areaOf(s: T): uword { return s.area() }\n" +
                "var r: R\n" +
                "fun main() { val n: uword = areaOf<R>(r); while (true) {} }"
        )
        val mono = out.substringAfter("areaOf\$G_S1_R\$S1_R\"(ptr %s) {", "")
            .substringBefore("\n}", "")
        assertTrue(mono.isNotEmpty(), out)
        assertTrue(mono.contains("R.area"), mono)
        assertFalse(mono.contains("vtable"), mono)
    }
}
