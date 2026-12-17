package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.parser.ParserFacade
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StructCtorTest {

    private fun check(src: String): Ast.Program {
        val diag = Diagnostics()
        val tree = ParserFacade(diag).parse(src, "t.kt")
        check(tree != null) { "syntax errors: ${diag.messages}" }
        return TypeChecker().check(AstBuilder().build(tree))
    }

    @Test fun `rejects unknown field, duplicate field, and positional after named`() {
        val e1 = assertThrows<SemaException> {
            check("struct P { var x: ubyte }\nfun main() { var p = P(z = 1) }")
        }
        assertTrue(e1.message!!.contains("no field z"), e1.message)

        val e2 = assertThrows<SemaException> {
            check("struct P { var x: ubyte }\nfun main() { var p = P(x = 1, x = 2) }")
        }
        assertTrue(e2.message!!.contains("Duplicate"), e2.message)

        val e3 = assertThrows<SemaException> {
            check("struct P { var x: ubyte; var y: ubyte }\nfun main() { var p = P(y = 2, 1) }")
        }
        assertTrue(e3.message!!.contains("Positional"), e3.message)
    }

    @Test fun `local and global struct constructors with defaults and nesting execute in VICE`() {
        val dir = Files.createTempDirectory("wolinc-struct-ctor-it")
        val src = dir.resolve("t.kt")
        src.writeText(
            """
            var out: ubyte[8]^0x0200

            struct Point {
                var x: ubyte = 1
                var y: ubyte = 2
            }

            struct Button {
                var pos: Point
                var w: uword = 60
                var h: ubyte = 14
                var label: string
            }

            var gBtn = Button(pos = Point(x = 10, y = 20), w = 80, label = a"Go")

            fun main() {
                var lBtn = Button(Point(3, 4), label = a"Ok")
                out[0] = gBtn.pos.x       // 10
                out[1] = gBtn.pos.y       // 20
                out[2] = gBtn.w.lo        // 80
                out[3] = gBtn.h           // 14 (default!)
                out[4] = gBtn.label[0]    // 'G' = 0x47
                out[5] = lBtn.pos.x       // 3
                out[6] = lBtn.w.lo        // 60 (default!)
                out[7] = lBtn.label[1]    // 'k' = 0x6B
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("t.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            explicit = null,
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-struct-ctor-ir")
        try {
            val linked = compileToPrgFile(listOf(src), prg, sdk, workDir)
            assertTrue(linked != null && linked.isNotEmpty())
            val mem = ViceRunner().run(prg, 0x0200, 0x0207).map { it.toInt() and 0xff }
            assertEquals(listOf(10, 20, 80, 14, 0x47, 3, 60, 0x6B), mem)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }
}
