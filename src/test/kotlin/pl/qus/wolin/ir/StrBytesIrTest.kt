package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StrBytesIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `strBytes emits no call and no copy`() {
        val out = ir(
            "fun first(s: string): ubyte { return strBytes(s)[0] }\n" +
                "fun main() { while (true) {} }"
        )
        val fn = out.substringAfter("define i8 @", "").substringBefore("\n}", "")
        assertTrue(fn.isNotEmpty(), out)
        assertFalse(fn.contains("strBytes"), fn)
        assertTrue(fn.contains("load volatile i8"), fn)
    }
}
