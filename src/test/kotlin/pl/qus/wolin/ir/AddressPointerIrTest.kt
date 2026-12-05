package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class AddressPointerIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `addrOf emits ptrtoint i16 for arrays, strings, structs, and scalars`() {
        val out = ir("""
            struct P { var x: ubyte; var y: uword }
            var arr: ubyte[4]
            var p: P
            fun main() {
                var s: string = "hi"
                val a: uword = addrOf(arr)
                val b: uword = addrOf(p.y)
                val c: uword = addrOf(s)
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("ptrtoint ptr @t.arr to i16"), out)
        assertTrue(out.contains("ptrtoint ptr %"), out)
    }

    @Test fun `local dynamic address declaration emits inttoptr and volatile accesses`() {
        val out = ir("""
            fun main() {
                var base: uword = 0x0400
                var cell: ubyte^(base + 1) = 42
                var row: ubyte[40]^base
                row[2] = cell
                row[2]++
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("inttoptr i16 %"), out)
        assertTrue(out.contains("store volatile i8 42"), out)
        assertTrue(out.contains("load volatile i8"), out)
        assertTrue(out.contains("store volatile i8"), out)
    }
}
