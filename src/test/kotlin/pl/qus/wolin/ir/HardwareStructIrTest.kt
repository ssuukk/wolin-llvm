package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HardwareStructIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `offset and pad emit exact blob size, array stride, and GEP offsets`() {
        val out = ir("""
            struct Voice {
                var freq: uword
                @offset(4) var ctrl: ubyte
                pad(2)
            }
            var voices: Voice[ubyte, 3]^0xd400
            fun main() {
                voices[1].ctrl = 0x11
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("getelementptr [7 x i8], ptr %"), out)
        assertTrue(out.contains("getelementptr i8, ptr %"), out)
        assertTrue(out.contains("i16 4"), out)
    }

    @Test fun `val field default initialisers are emitted in global init and local decl`() {
        val out = ir("""
            struct Tagged {
                val tag: ubyte = 0x42
                var value: ubyte
            }
            var g: Tagged
            fun main() {
                var l: Tagged
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("store i8 66, ptr"), out)
    }

    @Test fun `ordinary struct impl methods emit non-volatile loads and stores on this`() {
        val out = ir("""
            struct Counter {
                var value: ubyte
                var arr: ubyte[2]
            }
            impl Counter {
                fun bump(): ubyte {
                    this.value++
                    this.arr[0] = this.value
                    return this.arr[0]
                }
            }
            var c: Counter
            fun main() { c.bump(); while (true) {} }
        """.trimIndent())
        val methodBody = out.substringAfter("define i8 @\"t.Counter.bump\$\"").substringBefore("}")
        assertFalse(methodBody.contains("load volatile"), methodBody)
        assertFalse(methodBody.contains("store volatile"), methodBody)
        assertTrue(methodBody.contains("load i8"), methodBody)
        assertTrue(methodBody.contains("store i8"), methodBody)
    }

    @Test fun `volatile struct impl methods and field accesses emit volatile loads and stores`() {
        val out = ir("""
            volatile struct Vic {
                @offset(0x12) var raster: ubyte
                @offset(0x1e) val collision: ubyte
                var regs: ubyte[2]
            }
            impl Vic {
                fun waitAndClear(): ubyte {
                    while (this.raster != 100) {}
                    this.regs[0] = this.collision
                    return this.collision
                }
            }
            var vic: Vic^0xd000
            var ramVic: Vic
            fun main() {
                val c: ubyte = vic.waitAndClear()
                val r: ubyte = ramVic.collision
                ramVic.raster = c + r
                while (true) {}
            }
        """.trimIndent())
        val methodBody = out.substringAfter("define i8 @\"t.Vic.waitAndClear\$\"").substringBefore("}")
        assertTrue(methodBody.contains("load volatile i8"), methodBody)
        assertTrue(methodBody.contains("store volatile i8"), methodBody)

        val mainBody = out.substringAfter("define void @\"t.main\"()").substringBefore("}")
        assertTrue(mainBody.contains("load volatile i8"), mainBody)
        assertTrue(mainBody.contains("store volatile i8"), mainBody)
    }

    @Test fun `volatile struct default initialisers emit volatile stores`() {
        val out = ir("""
            volatile struct Dev {
                val id: ubyte = 9
            }
            var d: Dev
            fun main() { while (true) {} }
        """.trimIndent())
        val initBody = out.substringAfter("define void @__wolin_init_file_t()").substringBefore("}")
        assertTrue(initBody.contains("store volatile i8 9"), initBody)
    }
}
