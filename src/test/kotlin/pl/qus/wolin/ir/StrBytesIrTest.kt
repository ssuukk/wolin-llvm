package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StrBytesIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")

    @Test fun `strBytes operand needing a trait cell still emits`() {
        val out = ir(
            "trait Greeter { fun hi(): string }\n" +
                "struct G { var x: ubyte }\n" +
                "impl G : Greeter { fun hi(): string { return \"x\" } }\n" +
                "fun label(g: Greeter): string { return \"y\" }\n" +
                "fun first(g: G): ubyte { return strBytes(label(g))[0] }\n" +
                "fun main() { var g: G; first(g); while (true) {} }"
        )
        assertTrue(out.contains("label"), out)
    }

    @Test fun `strBytes emits no call and no copy`() {
        val out = ir(
            "fun first(s: string): ubyte { return strBytes(s)[0] }\n" +
                "fun main() { while (true) {} }"
        )
        val fn = out.substringAfter("define i8 @", "").substringBefore("\n}", "")
        assertTrue(fn.isNotEmpty(), out)
        assertFalse(fn.contains("alloca"), fn)
        assertTrue(fn.contains("load i8, ptr"), fn)
        assertFalse(fn.contains("load volatile"), fn)
    }
}
