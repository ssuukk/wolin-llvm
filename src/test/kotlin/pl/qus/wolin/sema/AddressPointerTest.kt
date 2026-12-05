package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AddressPointerTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, message: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(e.message!!.contains(message), "Expected '$message', got: ${e.message}")
    }

    @Test fun `addrOf returns uword for globals, locals, arrays, strings, structs, and functions`() {
        val program = check("""
            struct P { var x: ubyte; var y: uword }
            var g: ubyte = 1
            var arr: ubyte[4]
            var p: P
            fun helper() {}
            fun f() {
                var loc: uword = 2
                var s: string = "hi"
                val a1: uword = addrOf(g)
                val a2: uword = addrOf(loc)
                val a3: uword = addrOf(arr)
                val a4: uword = addrOf(arr[2])
                val a5: uword = addrOf(p)
                val a6: uword = addrOf(p.y)
                val a7: uword = addrOf(s)
                val a8: uword = addrOf("lit")
                val a9: uword = addrOf(helper)
            }
        """.trimIndent())
        assertEquals(1, program.structs.size)
    }

    @Test fun `addrOf rejects scalar constants, parameters, CPU flags, and literals`() {
        rejects("const val K: ubyte = 5\nfun f() { val a = addrOf(K) }", "Cannot take address of constant K")
        rejects("fun f(x: ubyte) { val a = addrOf(x) }", "Cannot take address of parameter x")
        rejects("var irq: bool^CPU.I\nfun f() { val a = addrOf(irq) }", "Cannot take address of CPU register irq")
        rejects("fun f() { val a = addrOf(5) }", "Cannot take address of expression")
    }

    @Test fun `local dynamic address declarations accept uword variables and expressions`() {
        check("""
            struct Vic { var regs: ubyte[48] }
            fun f(base: uword) {
                var b: ubyte^base = 1
                var w: uword^(base + 2)
                var row: ubyte[40]^(base + 40)
                var vic: Vic^base
                row[0] = b
                vic.regs[0x20] = 6
            }
        """.trimIndent())
    }

    @Test fun `dynamic address is rejected on globals, struct fields, and non-uword expressions`() {
        rejects(
            "var base: uword = 0x400\nvar g: ubyte^base",
            "Dynamic address is only allowed on local declarations",
        )
        rejects(
            "struct S { var x: ubyte^base }",
            "Dynamic address is only allowed on local declarations",
        )
        rejects(
            "fun f(b: ubyte) { var p: ubyte^b }",
            "Dynamic address must be uword",
        )
        rejects(
            "const val B: ubyte = 5\nvar g: ubyte^B",
            "Fixed address must be uword",
        )
    }

    @Test fun `global and local fixed addresses accept const val, constant expressions, and uword enum entries`() {
        val program = check("""
            const val VIC_BASE: uword = 0xd000
            const val SPRITE_ADDR: uword = 0x3000
            enum VicReg : uword { BORDER = VIC_BASE + 0x20, BG0 }
            var border: ubyte^VicReg.BORDER
            var bg0: ubyte^(VIC_BASE + 0x21)
            var sprite: ubyte[64]^SPRITE_ADDR = [1, 2, 3]
            fun f() {
                var locBorder: ubyte^VicReg.BORDER = 0
                var locArr: ubyte[64]^SPRITE_ADDR
            }
        """.trimIndent())
        val globals = program.globals.associateBy { it.name }
        assertEquals(Ast.FixedAddress(0xd020), globals["border"]!!.location)
        assertEquals(Ast.FixedAddress(0xd021), globals["bg0"]!!.location)
        assertEquals(Ast.FixedArray(0x3000), globals["sprite"]!!.location)
        val locals = program.functions.single().body.filterIsInstance<Ast.LocalDecl>()
        assertEquals(Ast.FixedAddress(0xd020), locals[0].location)
        assertEquals(Ast.FixedArray(0x3000), locals[1].location)
    }
}
