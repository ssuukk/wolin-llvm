package pl.qus.wolin.sema

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The checker rules for fixed-address functions (kernal calls): the
 * parameters must be single CPU registers, a return type must name the
 * register it comes from (`ubyte` one register, `uword` a register pair),
 * and a `bool` return is the Carry flag (CPU.C).
 */
class FixedAddressFunctionTest {

    private fun typeChecker(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))

    @Test fun `a return type without a register is rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun readst^0xffb7(lfn: ubyte^CPU.A): ubyte")
        }
        assertEquals("Fixed address function readst needs a CPU register return type", e.message)
    }

    @Test fun `a byte return is rejected`() {
        assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte^CPU.A): byte^CPU.A")
        }
    }

    @Test fun `a uword return needs a register pair`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte^CPU.A): uword^CPU.A")
        }
        assertEquals("Fixed address function f returns a register pair, not CPU.A", e.message)
    }

    @Test fun `a ubyte return needs one register`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte^CPU.A): ubyte^CPU.AX")
        }
        assertEquals("Fixed address function f returns one register, not CPU.AX", e.message)
    }

    @Test fun `a return from a flag is rejected`() {
        assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte^CPU.A): ubyte^CPU.C")
        }
    }

    @Test fun `a parameter without a register is rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte)")
        }
        assertEquals("Fixed address function f needs a CPU register parameter", e.message)
    }

    @Test fun `pair parameters are accepted on uword`() {
        typeChecker("fun setnam^0xffbd(len: ubyte^CPU.A, name: uword^CPU.XY)")
        typeChecker("fun f^0xff00(addr: uword^CPU.AX)")
    }

    @Test fun `signed word pair parameter is rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun setnam^0xffbd(len: ubyte^CPU.A, name: word^CPU.XY)")
        }
        assertEquals("Fixed address function setnam parameters must be ubyte, uword or bool, not word", e.message)
    }

    @Test fun `conflicting pair and single parameter registers are rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte^CPU.A, addr: uword^CPU.AX)")
        }
        assertEquals("Fixed address function f uses CPU.A for more than one parameter", e.message)
    }

    @Test fun `bool CPU C parameter is accepted`() {
        typeChecker("fun membot^0xff9c(read: bool^CPU.C, addr: uword^CPU.XY): uword^CPU.XY")
    }

    @Test fun `ubyte with CPU C parameter is rejected`() {
        assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte^CPU.C)")
        }
    }

    @Test fun `bool with non-carry parameter is rejected`() {
        assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: bool^CPU.A)")
        }
    }

    @Test fun `out parameters on fixed-address functions are accepted`() {
        typeChecker("fun rdtim^0xffde(out lo: ubyte^CPU.Y): uword^CPU.AX")
        typeChecker("fun chkin^0xffc6(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A")
        typeChecker("fun f^0xff00(a: ubyte^CPU.A, out b: ubyte^CPU.A, out z: bool^CPU.Z, out n: bool^CPU.N, out v: bool^CPU.V)")
    }

    @Test fun `var parameter on fixed-address function is rejected`() {
        assertThrows<SemaException> {
            typeChecker("fun f^0xff00(var x: ubyte^CPU.A)")
        }
    }

    @Test fun `duplicate out registers are rejected`() {
        assertThrows<SemaException> {
            typeChecker("fun f^0xff00(out a: ubyte^CPU.A): ubyte^CPU.A")
        }
        assertThrows<SemaException> {
            typeChecker("fun f^0xff00(out a: ubyte^CPU.A, out b: uword^CPU.AX)")
        }
    }

    @Test fun `out argument must be a mutable memory lvalue`() {
        typeChecker("fun rdtim^0xffde(out lo: ubyte^CPU.Y): uword^CPU.AX\nfun main() { var y: ubyte = 0; val t = rdtim(y) }")
        assertThrows<SemaException> {
            typeChecker("fun rdtim^0xffde(out lo: ubyte^CPU.Y): uword^CPU.AX\nfun main() { val y: ubyte = 0; val t = rdtim(y) }")
        }
        assertThrows<SemaException> {
            typeChecker("fun rdtim^0xffde(out lo: ubyte^CPU.Y): uword^CPU.AX\nfun main() { val t = rdtim(1) }")
        }
        assertThrows<SemaException> {
            typeChecker("fun chkin^0xffc6(lfn: ubyte^CPU.X, out err: bool^CPU.C): ubyte^CPU.A\nfun main() { var c: bool^CPU.C; chkin(1, c) }")
        }
    }

    @Test fun `a CPU register local variable is rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun f() { var x: ubyte^CPU.X = 1 }")
        }
        assertTrue(e.message!!.startsWith("CPU register variable x is not supported yet"))
    }

    @Test fun `a CPU register global variable is rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("var x: ubyte^CPU.X = 1")
        }
        assertTrue(e.message!!.startsWith("CPU register variable x is not supported yet"))
    }

    @Test fun `a valid return type is accepted`() {
        typeChecker("fun readst^0xffb7(lfn: ubyte^CPU.A, ch: ubyte^CPU.Y, dev: ubyte^CPU.X): ubyte^CPU.A")
        typeChecker("fun membot^0xff9c(): uword^CPU.XY")
        typeChecker("fun f^0xff00(a: ubyte^CPU.A): uword^CPU.AX")
    }

    @Test fun `a bool return is accepted without a location`() {
        typeChecker("fun kopen^0xffc0(): bool")
    }

    @Test fun `a bool return pinned to the carry flag is accepted`() {
        typeChecker("fun kopen^0xffc0(): bool^CPU.C")
    }

    @Test fun `a bool return pinned to a non-carry flag is rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun f^0xff00(): bool^CPU.I")
        }
        assertEquals(
            "Fixed address function f returns a bool from the Carry flag; a location must be CPU.C, not CPU.I",
            e.message,
        )
    }

    @Test fun `duplicate parameter registers are rejected`() {
        val e = assertThrows<SemaException> {
            typeChecker("fun f^0xff00(a: ubyte^CPU.A, b: ubyte^CPU.A)")
        }
        assertEquals(
            "Fixed address function f uses CPU.A for more than one parameter",
            e.message,
        )
    }
}
