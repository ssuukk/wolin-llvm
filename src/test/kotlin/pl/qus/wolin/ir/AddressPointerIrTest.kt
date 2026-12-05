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

    @Test fun `global and local constant-expression addresses fold to fixed inttoptr`() {
        val out = ir("""
            const val VIC_BASE: uword = 0xd000
            enum VicReg : uword { BORDER = VIC_BASE + 0x20 }
            var border: ubyte^VicReg.BORDER
            var bg0: ubyte^(VIC_BASE + 0x21)
            fun main() {
                var localBorder: ubyte^VicReg.BORDER = 6
                border = 1
                bg0 = localBorder
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("inttoptr i64 53280 to i8*"), out)
        assertTrue(out.contains("inttoptr i64 53281 to i8*"), out)
    }
}
