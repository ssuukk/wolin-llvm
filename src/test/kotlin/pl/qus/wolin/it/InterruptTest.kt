package pl.qus.wolin.it

import pl.qus.wolin.ast.Ast
import pl.qus.wolin.driver.Diagnostics
import pl.qus.wolin.parser.ParserFacade
import pl.qus.wolin.sema.AstBuilder
import pl.qus.wolin.sema.SemaException
import pl.qus.wolin.sema.TypeChecker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * An interrupt handler is emitted with `attributes #0 = { "interrupt" }`,
 * which makes the backend emit the register-save prologue and the `rti`.
 *
 * The compiler must NOT emit its own A/X/Y save/restore: the backend already
 * does it, and a second one would double the stack traffic.
 */
class InterruptTest {
    @Test fun `the interrupt handler is emitted with the interrupt attribute`() {
        val ir = emitIr("""
            interrupt fun handler() {
                var marker: ubyte^0x400 = 0
                marker = 99
            }

            fun main() {
                var vector: uword^0x314 = 0
                vector = handler
                while (true) {}
            }
        """)
        assertTrue(
            ir.contains("attributes #0 = { \"interrupt\" }"),
            "the handler must carry the interrupt attribute:\n$ir",
        )
    }

    @Test fun `the handler is the function the attribute group names`() {
        val ir = emitIr("""
            interrupt fun handler() {
                var marker: ubyte^0x400 = 0
                marker = 99
            }

            fun main() {
                while (true) {}
            }
        """)
        // The attribute group must belong to the handler, not to main.
        val handlerAt = ir.indexOf("handler")
        val attributeAt = ir.indexOf("attributes #0")
        assertTrue(handlerAt >= 0, "the handler must be emitted:\n$ir")
        assertTrue(attributeAt > handlerAt, "the attribute group must follow the handler:\n$ir")
        val mainAt = ir.indexOf("main")
        assertTrue(
            attributeAt < mainAt,
            "the attribute group must not belong to main:\n$ir",
        )
    }

    @Test fun `the handler runs and writes to RAM`() {
        val bytes = runProgram("""
            interrupt fun handler() {
                var marker: ubyte^0x400 = 0
                marker = 99
            }

            fun main() {
                var vector: uword^0x314 = 0
                vector = handler
                while (true) {}
            }
        """)
        assertEquals(99, bytes[0].toInt() and 0xFF)
    }

    /**
     * An `interrupt fun` cannot take arguments: the KERNAL's IRQ entry pushes
     * nothing for a handler to read.
     */
    @Test fun `an interrupt function with arguments is rejected`() {
        val e = assertFailsWith<SemaException> {
            compile("""
                interrupt fun handler(a: ubyte) {
                }
                fun main() { }
            """)
        }
        assertTrue(
            e.message!!.contains("Arguments not allowed for interrupt function!"),
            "message should name the arguments restriction, got: ${e.message}",
        )
    }

    /**
     * An `interrupt fun` cannot return a value: the exit is `rti`, which has
     * no register to hand a result back in.
     */
    @Test fun `an interrupt function with a return type is rejected`() {
        val e = assertFailsWith<SemaException> {
            compile("""
                interrupt fun handler(): ubyte {
                    return 1
                }
                fun main() { }
            """)
        }
        assertTrue(
            e.message!!.contains("Return not allowed for interrupt function!"),
            "message should name the return restriction, got: ${e.message}",
        )
    }

    @Test fun `kernal chained interrupt handler with helper calls preserves main zero-page state`() {
        val bytes = runProgram("""
            volatile var irqTicks: ubyte = 0
            var scratch: uword[8]

            noinline fun irqWork(a: uword, b: uword): uword {
                scratch[0] = a + b
                scratch[1] = a xor b
                return scratch[0] + scratch[1]
            }

            interrupt fun handler() {
                val r: uword = irqWork(0x1234, 0x5678)
                scratch[2] = r
                irqTicks++
                return@0xea31
            }

            fun main() {
                var mask: bool^CPU.I = true
                var vector: uword^0x314 = 0
                var out: uword^0x400 = 0
                vector = handler
                mask = false

                // Exercise 16-bit values across multiple loop iterations while IRQs fire.
                var acc: uword = 0
                var i: uword = 1
                while (irqTicks < 3 || i <= 200) {
                    if (i <= 200) {
                        acc = acc + i
                        i++
                    }
                }
                out = acc
                while (true) {}
            }
        """)
        // Sum 1..200 = 20100 = 0x4E84
        val result = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
        assertEquals(20100, result)
    }

    @Test fun `interrupt handler with mixed return@0xea81 and return@0xea31 runs both paths`() {
        val bytes = runProgram("""
            volatile var ticks: ubyte = 0
            var cia1Icr: ubyte^0xdc0d

            interrupt fun handler() {
                ticks++
                if ((ticks & 1) == 0) {
                    val ack: ubyte = cia1Icr
                    return@0xea81
                }
                return@0xea31
            }

            fun main() {
                var mask: bool^CPU.I = true
                var vector: uword^0x314 = 0
                var out: ubyte^0x400 = 0
                vector = handler
                mask = false
                while (ticks < 4) {}
                out = 55
                while (true) {}
            }
        """)
        assertEquals(55, bytes[0].toInt() and 0xFF)
    }

    /**
     * A naked handler has no prologue to reserve a software-stack frame: a
     * local would sit on top of the interrupted program's live frame.
     */
    @Test fun `a naked interrupt function cannot declare local variables`() {
        val e = assertFailsWith<SemaException> {
            compile("""
                naked interrupt fun h() {
                    val x: ubyte = 1
                }
                fun main() { }
            """)
        }
        assertTrue(
            e.message!!.contains("naked interrupt function cannot declare local variables"),
            "message should name the naked-handler restriction, got: ${e.message}",
        )
    }

    @Test fun `naked interrupt handler with inline asm runs under VICE`() {
        val bytes = runProgram("""
            naked interrupt fun irq() {
                asm("inc ${'$'}0400")
                return@0xea31
            }

            fun main() {
                var mask: bool^CPU.I = true
                var vector: uword^0x314 = 0
                var out: ubyte^0x400 = 0
                out = 0
                vector = irq
                mask = false
                while (out == 0) {}
                while (true) {}
            }
        """)
        assertTrue((bytes[0].toInt() and 0xFF) >= 1)
    }

    private fun compile(src: String): Ast.Program =
        TypeChecker().check(AstBuilder().build(ParserFacade(Diagnostics()).parse(src, "t.ktk")!!))
}
