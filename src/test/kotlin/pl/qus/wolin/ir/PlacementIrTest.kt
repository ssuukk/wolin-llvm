package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class PlacementIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `zeropage emits zp sections according to storage class`() {
        val out = ir("""
            @zeropage var zpBss: ubyte
            @zeropage var zpData: uword = 0x1234
            @zeropage const val zpRo: ubyte[4] = [1, 2, 3, 4]
            fun main() { while (true) {} }
        """.trimIndent())
        assertTrue(out.contains("@\"t.zpBss\" = global i8 0, section \".zp.bss\""), out)
        assertTrue(out.contains("@\"t.zpData\" = global i16 4660, section \".zp.data\""), out)
        assertTrue(out.contains("@\"t.zpRo\" = constant [4 x i8] [i8 1, i8 2, i8 3, i8 4], section \".zp.rodata\""), out)
    }

    @Test fun `align and raw ASCII section emit on LLVM globals without PETSCII case swap`() {
        val out = ir("""
            @align(256) var pageBuf: ubyte[256]
            @align(64) @section(".customSec") var custom: ubyte[4] = [1, 2, 3, 4]
            fun main() { while (true) {} }
        """.trimIndent())
        assertTrue(out.contains("@\"t.pageBuf\" = global [256 x i8] zeroinitializer, align 256"), out)
        assertTrue(
            out.contains("@\"t.custom\" = global [4 x i8] [i8 1, i8 2, i8 3, i8 4], section \".customSec\", align 64"),
            out,
        )
    }
}
