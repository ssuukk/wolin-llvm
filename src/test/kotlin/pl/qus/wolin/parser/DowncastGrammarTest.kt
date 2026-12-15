package pl.qus.wolin.parser

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.Diagnostics
import kotlin.test.assertTrue

/** Type tests and casts on trait values. */
class DowncastGrammarTest {

    private fun parse(src: String): Boolean {
        val diag = Diagnostics()
        ParserFacade(diag).parse(src, "t.ktk")
        return diag.messages.isEmpty()
    }

    @Test fun `is and not-is parse`() {
        assertTrue(
            parse(
                "trait S { fun f() }\n" +
                    "fun main() { var s: S; val a = s is S; val b = s !is S }",
            ),
        )
    }

    @Test fun `as and chained as parse`() {
        assertTrue(
            parse(
                "trait S { fun f() }\n" +
                    "struct R { var x: ubyte }\n" +
                    "fun main() { var s: S; val r = s as R; val q = s as S as R }",
            ),
        )
    }

    @Test fun `as parses a full type target`() {
        assertTrue(
            parse(
                "trait S { fun f() }\n" +
                    "fun main() { var s: S; val x = s as S?; val y = s as S[ubyte, 2] }",
            ),
        )
    }
}
