package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlacementTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `accepts valid align, section, and zeropage annotations on globals`() {
        val program = check("""
            @zeropage var zpCounter: ubyte
            @zeropage var zpInit: uword = 0x1234
            @align(256) var pageBuf: ubyte[256]
            @align(64) const val table: ubyte[4] = [1, 2, 3, 4]
            @section(".rodata") val romData: ubyte[4] = [5, 6, 7, 8]
            @section(".zp.data") @align(2) var ptrSlot: uword = 0x0400
            fun main() {}
        """.trimIndent())
        val globals = program.globals.associateBy { it.name }
        assertTrue(globals["zpCounter"]!!.isZeroPage)
        assertTrue(globals["zpInit"]!!.isZeroPage)
        assertEquals(256, globals["pageBuf"]!!.align)
        assertEquals(64, globals["table"]!!.align)
        assertEquals(".rodata", globals["romData"]!!.section)
        assertEquals(".zp.data", globals["ptrSlot"]!!.section)
        assertEquals(2, globals["ptrSlot"]!!.align)
    }

    @Test fun `rejects invalid align arguments`() {
        rejects("@align(3) var a: ubyte", "power of two")
        rejects("@align(0) var a: ubyte", "power of two")
        rejects("@align var a: ubyte", "@align requires")
        rejects("@align(4, 8) var a: ubyte", "@align requires")
    }

    @Test fun `rejects invalid section and zeropage combinations`() {
        rejects("@section(\"\") var a: ubyte", "@section")
        rejects("@section var a: ubyte", "@section requires")
        rejects("@zeropage(1) var a: ubyte", "@zeropage takes no arguments")
        rejects("@zeropage @section(\".data\") var a: ubyte", "Cannot combine @zeropage with @section")
    }

    @Test fun `rejects placement annotations on locals, struct fields, fixed addresses, and scalar consts`() {
        rejects("fun f() { @zeropage var x: ubyte = 1 }", "file-scope")
        rejects("fun f() { @align(64) var x: ubyte = 1 }", "file-scope")
        rejects("struct S { @zeropage var x: ubyte }", "struct field")
        rejects("@zeropage var vic: ubyte^0xd020", "fixed-address")
        rejects("@align(64) var buf: ubyte[64]^0x2000", "fixed-address")
        rejects("@section(\".bss\") var border: ubyte^0xd020", "fixed-address")
        rejects("@zeropage const val K: ubyte = 1", "scalar const")
    }
}
