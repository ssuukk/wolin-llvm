package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HardwareStructTest {

    private fun check(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    private fun rejects(src: String, fragment: String) {
        val e = assertFailsWith<SemaException> { check(src) }
        assertTrue(
            e.message!!.contains(fragment),
            "Expected message containing '$fragment', got: ${e.message}",
        )
    }

    @Test fun `val struct fields are readable and accept default initialisers`() {
        val program = check("""
            struct Regs {
                val id: ubyte = 0x42
                val roArr: ubyte[2] = [1, 2]
                var rw: ubyte
            }
            var r: Regs
            fun main() {
                val x: ubyte = r.id
                val y: ubyte = r.roArr[0]
                r.rw = x + y
            }
        """.trimIndent())
        assertTrue(program.structs.single().fields[0].isVal)
        assertFalse(program.structs.single().isVolatile)
    }

    @Test fun `val struct field mutations and out arguments are rejected`() {
        rejects(
            "struct S { val ro: ubyte }\nvar s: S\nfun main() { s.ro = 1 }",
            "Cannot assign to val field ro",
        )
        rejects(
            "struct S { val ro: ubyte }\nvar s: S\nfun main() { s.ro += 1 }",
            "Cannot assign to val field ro",
        )
        rejects(
            "struct S { val ro: ubyte }\nvar s: S\nfun main() { s.ro++ }",
            "Cannot increment a val field ro",
        )
        rejects(
            "struct S { val ro: ubyte }\nvar s: S\nfun main() { s.ro-- }",
            "Cannot decrement a val field ro",
        )
        rejects(
            "struct S { val ro: ubyte }\nimpl S { fun m() { this.ro = 1 } }",
            "Cannot assign to val field ro",
        )
        rejects(
            "struct S { val roArr: ubyte[4] }\nvar s: S\nfun main() { s.roArr[0] = 1 }",
            "Cannot assign to val field roArr",
        )
        rejects(
            "struct S { val roArr: ubyte[4] }\nvar s: S\nfun main() { s.roArr[0]++ }",
            "Cannot increment a val field roArr",
        )
        rejects(
            "struct Inner { var x: ubyte }\nstruct Outer { val inner: Inner }\nvar o: Outer\nfun main() { o.inner.x = 1 }",
            "Cannot assign to val field inner",
        )
        rejects(
            "struct S { val ro: ubyte }\nfun inc^0x3000(out v: ubyte^CPU.A) {}\nvar s: S\nfun main() { inc(s.ro) }",
            "Cannot pass val field to out parameter",
        )
        rejects(
            "struct S { const val K: ubyte = 1 }",
            "cannot be const",
        )
    }

    @Test fun `offset and pad compute exact field offsets and struct size`() {
        val program = check("""
            volatile struct Vic {
                var spr0X: ubyte
                var spr0Y: ubyte
                @offset(0x12) var raster: ubyte
                @offset(0x1e) val sprCollision: ubyte
                pad(1)
                var border: ubyte
                pad(15)
            }
        """.trimIndent())
        val vic = program.structs.single()
        assertTrue(vic.isVolatile)
        assertEquals(0, vic.fieldOffsets["spr0X"])
        assertEquals(1, vic.fieldOffsets["spr0Y"])
        assertEquals(0x12, vic.fieldOffsets["raster"])
        assertEquals(0x1e, vic.fieldOffsets["sprCollision"])
        assertEquals(0x20, vic.fieldOffsets["border"])
        assertEquals(0x30, vic.size)
    }

    @Test fun `pad at start and between fields shifts offsets`() {
        val program = check("""
            struct P {
                pad(2)
                var a: ubyte
                pad(3)
                var b: uword
            }
        """.trimIndent())
        val p = program.structs.single()
        assertEquals(2, p.fieldOffsets["a"])
        assertEquals(6, p.fieldOffsets["b"])
        assertEquals(8, p.size)
    }

    @Test fun `invalid offset and pad usage are rejected`() {
        rejects(
            "struct S { var a: uword; @offset(1) var b: ubyte }",
            "precedes current offset 2",
        )
        rejects(
            "struct S { pad(4); @offset(2) var b: ubyte }",
            "precedes current offset 4",
        )
        rejects(
            "struct S { @offset(-1) var b: ubyte }",
            "@offset requires 1 integer argument in 0..65535",
        )
        rejects(
            "struct S { @offset(65536) var b: ubyte }",
            "@offset requires 1 integer argument in 0..65535",
        )
        rejects(
            "@offset(0) var g: ubyte = 1",
            "@offset can only be used on struct fields",
        )
        rejects(
            "fun f() { @offset(0) var l: ubyte = 1 }",
            "@offset can only be used on struct fields",
        )
        rejects(
            "struct S { pad(0); var a: ubyte }",
            "pad requires 1 positive integer byte count in 1..65535",
        )
        rejects(
            "struct S { pad(4) }",
            "must have at least one field",
        )
        rejects(
            "struct S { foo(4); var a: ubyte }",
            "Unsupported construct",
        )
    }

    @Test fun `pad remains usable as a normal identifier`() {
        check("""
            struct S { var pad: ubyte; pad(1); var x: ubyte }
            var pad: ubyte = 1
            fun padFn(): ubyte { return pad }
            fun main() { var s: S; s.pad = padFn() }
        """.trimIndent())
    }

    @Test fun `non-volatile modifiers and annotations on struct are rejected`() {
        rejects("private struct S { var x: ubyte }", "Unsupported construct")
        rejects("@zeropage struct S { var x: ubyte }", "Unsupported construct")
    }
}
