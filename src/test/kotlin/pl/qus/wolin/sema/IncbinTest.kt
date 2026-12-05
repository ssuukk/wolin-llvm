package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IncbinTest {

    private fun check(src: String, baseDir: Path): Ast.Program =
        TypeChecker().check(
            AstBuilder(baseDir).build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!)
        )

    private fun rejects(src: String, baseDir: Path, message: String) {
        val e = assertFailsWith<SemaException> { check(src, baseDir) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `loads full file, sliced range, inferred ubyte slice, and raw binary bytes`(@TempDir dir: Path) {
        val raw = byteArrayOf(0x00, 0x41, 0x61, 0x7F, 0x80.toByte(), 0xFF.toByte())
        Files.write(dir.resolve("Font.Bin"), raw)

        val program = check("""
            const val FULL: ubyte[6] = incbin("Font.Bin")
            val INFERRED: ubyte[] = incbin("Font.Bin")
            val BARE = incbin("Font.Bin", 1, 3)
            var fixed: ubyte[2]^0x2000 = incbin("Font.Bin", 4)
            fun main() {}
        """.trimIndent(), dir)

        val globals = program.globals.associateBy { it.name }
        val fullInit = globals["FULL"]!!.init as Ast.ArrayLiteral
        assertEquals(listOf(0L, 0x41L, 0x61L, 0x7FL, 0x80L, 0xFFL), fullInit.elements.map { (it as Ast.IntLit).value })
        assertEquals("ubyte[ubyte, 6]", globals["INFERRED"]!!.type.toString())
        assertEquals("ubyte[ubyte, 3]", globals["BARE"]!!.type.toString())
        assertEquals(2, (globals["fixed"]!!.init as Ast.ArrayLiteral).elements.size)
    }

    @Test fun `infers uword index for incbin larger than 256 bytes`(@TempDir dir: Path) {
        Files.write(dir.resolve("big.bin"), ByteArray(300) { (it and 0xFF).toByte() })
        val program = check("const val BIG: ubyte[] = incbin(\"big.bin\")\nfun main() {}", dir)
        val g = program.globals.single()
        assertEquals("ubyte[uword, 300]", g.type.toString())
    }

    @Test fun `rejects invalid paths, bounds, element types, and non-initializer positions`(@TempDir dir: Path) {
        Files.write(dir.resolve("small.bin"), byteArrayOf(1, 2, 3, 4))

        rejects("val a = incbin(\"missing.bin\")", dir, "not found")
        rejects("val a = incbin(\"small.bin\", 5)", dir, "out of bounds")
        rejects("val a = incbin(\"small.bin\", 2, 3)", dir, "exceeds")
        rejects("val a = incbin(\"small.bin\", 0, 0)", dir, "at least 1")
        rejects("var w: uword[4] = incbin(\"small.bin\")", dir, "ubyte")
        rejects("var s: ubyte = incbin(\"small.bin\")", dir, "array")
        rejects("var tiny: ubyte[2] = incbin(\"small.bin\")", dir, "Too many array elements")
        rejects("fun g(a: ubyte[]) {}\nfun f() { g(incbin(\"small.bin\")) }", dir, "incbin can only initialise a declaration")
    }
}
