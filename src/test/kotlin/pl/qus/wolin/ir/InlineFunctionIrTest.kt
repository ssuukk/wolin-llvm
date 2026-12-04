package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * IR emission for `inline` (`alwaysinline`) and `noinline` (`noinline`) functions,
 * including distinct attribute groups across mixed functions.
 */
class InlineFunctionIrTest {
    private fun ir(src: String): String =
        CompilerPipeline().compileToIr(src.trimIndent(), "t.wtk")

    @Test fun `inline function emits unquoted alwaysinline attribute`() {
        val ir = ir(
            """
            inline fun inc(x: ubyte): ubyte { return x + 1 }
            fun main() { var y: ubyte = inc(1) }
            """.trimIndent(),
        )
        assertTrue(ir.contains("define i8 @\"t.inc\$u8\"(i8 %x) #0 {"), ir)
        assertTrue(ir.contains("attributes #0 = { alwaysinline }"), ir)
    }

    @Test fun `noinline function emits unquoted noinline attribute`() {
        val ir = ir(
            """
            noinline fun heavy(x: ubyte): ubyte { return x + 1 }
            fun main() { var y: ubyte = heavy(1) }
            """.trimIndent(),
        )
        assertTrue(ir.contains("define i8 @\"t.heavy\$u8\"(i8 %x) #0 {"), ir)
        assertTrue(ir.contains("attributes #0 = { noinline }"), ir)
    }

    @Test fun `mixed inline, noinline, and interrupt functions get distinct attribute groups`() {
        val ir = ir(
            """
            inline fun fast(x: ubyte): ubyte { return x + 1 }
            inline fun fast2(x: ubyte): ubyte { return x + 2 }
            noinline fun slow(x: ubyte): ubyte { return x + 3 }
            interrupt fun irq() { }
            fun main() {
                var a: ubyte = fast(1)
                var b: ubyte = fast2(a)
                var c: ubyte = slow(b)
            }
            """.trimIndent(),
        )
        assertTrue(ir.contains("define i8 @\"t.fast\$u8\"(i8 %x) #0 {"), ir)
        assertTrue(ir.contains("define i8 @\"t.fast2\$u8\"(i8 %x) #0 {"), ir)
        assertTrue(ir.contains("define i8 @\"t.slow\$u8\"(i8 %x) #1 {"), ir)
        assertTrue(ir.contains("define void @\"t.irq\$\"() #2 {"), ir)
        assertTrue(ir.contains("attributes #0 = { alwaysinline }"), ir)
        assertTrue(ir.contains("attributes #1 = { noinline }"), ir)
        assertTrue(ir.contains("attributes #2 = { \"interrupt\" }"), ir)
        assertEquals(1, Regex("attributes #0 =").findAll(ir).count(), ir)
    }

    @Test fun `fixed-address functions preserve inline and noinline attributes`() {
        val ir = ir(
            """
            inline fun chrout^0xffd2(c: ubyte^CPU.A)
            noinline fun readst^0xffb7(): ubyte^CPU.A
            """.trimIndent(),
        )
        assertTrue(ir.contains("define void @\"t.chrout\$u8\"(i8 %c) #0 {"), ir)
        assertTrue(ir.contains("attributes #0 = { alwaysinline }"), ir)
        assertTrue(ir.contains("define i8 @\"t.readst\$\"() #1 {"), ir)
        assertTrue(ir.contains("attributes #1 = { noinline }"), ir)
    }

    @Test fun `struct and trait methods preserve inline and noinline attributes`() {
        val ir = ir(
            """
            struct Counter { var v: ubyte }
            trait Stepper {
                inline fun step(): ubyte { return 1 }
            }
            impl Counter {
                inline fun get(): ubyte { return this.v }
                noinline fun bump(d: ubyte) { this.v = this.v + d }
            }
            impl Counter : Stepper {}
            """.trimIndent(),
        )
        assertTrue(ir.contains("define i8 @\"t.Counter.get\$\"(ptr %this) #0 {"), ir)
        assertTrue(ir.contains("define void @\"t.Counter.bump\$u8\"(ptr %this, i8 %d) #1 {"), ir)
        assertTrue(ir.contains("define i8 @\"t.Counter.step\$\"(ptr %this) #0 {"), ir)
        assertTrue(ir.contains("attributes #0 = { alwaysinline }"), ir)
        assertTrue(ir.contains("attributes #1 = { noinline }"), ir)
    }
}
