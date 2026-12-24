package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OverlayAnnotationTest {

    private fun build(src: String): Ast.Program =
        AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!)

    private fun assertRejected(src: String, fragment: String) {
        val e = assertThrows<SemaException> { build(src) }
        assertTrue(e.message!!.contains(fragment), "expected '$fragment', got: ${e.message}")
    }

    @Test fun `overlay annotation sets section and id`() {
        val p = build("@overlay(2) fun f() {}\nfun main() {}")
        val fn = p.functions.single { it.name == "f" }
        assertEquals(2, fn.overlayId)
        assertEquals(".ovl2", fn.section)
    }

    @Test fun `ovl section derives overlay id`() {
        val p = build("@section(\".ovl3\") fun g() {}\nfun main() {}")
        val fn = p.functions.single { it.name == "g" }
        assertEquals(3, fn.overlayId)
        assertEquals(".ovl3", fn.section)
    }

    @Test fun `matching overlay and section is accepted`() {
        val p = build("@overlay(1) @section(\".ovl1\") fun f() {}\nfun main() {}")
        assertEquals(1, p.functions.single { it.name == "f" }.overlayId)
    }

    @Test fun `conflicting overlay and section is rejected`() {
        assertRejected("@overlay(1) @section(\".ovl2\") fun f() {}\nfun main() {}", "conflicts")
    }

    @Test fun `overlay id out of range is rejected`() {
        assertRejected("@overlay(8) fun f() {}\nfun main() {}", "0..7")
        assertRejected("@overlay(-1) fun f() {}\nfun main() {}", "0..7")
    }

    @Test fun `overlay functions reject inline external fixed and interrupt modifiers`() {
        assertRejected("@overlay(0) inline fun f() {}\nfun main() {}", "cannot be inline")
        assertRejected("@overlay(0) external fun f()\nfun main() {}", "cannot be inline, external")
        assertRejected("@overlay(0) fun f^0x1000() {}\nfun main() {}", "cannot be inline, external")
        assertRejected("@overlay(0) interrupt fun f() {}\nfun main() {}", "cannot be inline, external")
    }

    @Test fun `overlay methods and extensions are rejected`() {
        assertRejected(
            "struct S { var x: ubyte }\nimpl S { @overlay(0) fun f() {} }\nfun main() {}",
            "only supported as free functions",
        )
        assertRejected(
            "@overlay(0) fun ubyte.f() {}\nfun main() {}",
            "only supported as free functions",
        )
    }
}
