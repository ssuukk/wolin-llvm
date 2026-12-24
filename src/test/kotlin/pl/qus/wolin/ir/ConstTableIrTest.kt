package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConstTableIrTest {

    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.kt")

    @Test fun `const string table emits private strings and shared pointer entries`() {
        val out = ir("""
            const val LABELS: string[3] = [a"Files", a"Hello", a"Files"]
            var sink: ubyte^0x400
            fun main() {
                sink = LABELS[1][0]
                while (true) {}
            }
        """.trimIndent())
        assertTrue(out.contains("@str_g_0 = private unnamed_addr constant [6 x i8] c\"Files\\00\""), out)
        assertTrue(out.contains("@str_g_1 = private unnamed_addr constant [6 x i8] c\"Hello\\00\""), out)
        assertTrue(out.contains("@\"t.LABELS\" = constant [3 x ptr] [ptr @str_g_0, ptr @str_g_1, ptr @str_g_0]"), out)
    }

    @Test fun `const string table emits null for omitted trailing slots`() {
        val out = ir("""
            const val LABELS: string[3] = [a"x"]
            fun main() {}
        """.trimIndent())
        assertTrue(out.contains("@\"t.LABELS\" = constant [3 x ptr] [ptr @str_g_0, ptr null, ptr null]"), out)
    }

    @Test fun `const struct table with string fields emits packed struct constants`() {
        val out = ir("""
            struct App { var name: string; var bank: ubyte }
            const val APPS: App[2] = [[a"HELLO", 15], [a"WEB", 12]]
            fun main() {}
        """.trimIndent())
        assertTrue(out.contains("@\"t.APPS\" = constant [2 x <{ ptr, i8 }>]"), out)
        assertTrue(out.contains("<{ ptr, i8 }> <{ ptr @str_g_0, i8 15 }>"), out)
        assertTrue(out.contains("<{ ptr, i8 }> <{ ptr @str_g_1, i8 12 }>"), out)
    }

    @Test fun `const struct table honours offsets padding and nested structs`() {
        val out = ir("""
            struct Inner { var x: ubyte; var y: uword }
            struct Outer { @offset(3) var inner: Inner; var name: string }
            const val T: Outer[1] = [[[7, 300], a"ok"]]
            fun main() {}
        """.trimIndent())
        assertTrue(out.contains("@\"t.T\" = constant [1 x <{ [3 x i8], <{ i8, i16 }>, ptr }>]"), out)
        assertTrue(out.contains("<{ [3 x i8] zeroinitializer, <{ i8, i16 }> <{ i8 7, i16 300 }>, ptr @str_g_0 }>"), out)
    }

    @Test fun `scalar-only const struct table in reu_rodata emits raw bytes`() {
        val out = ir("""
            struct P { var x: ubyte; var y: uword }
            @section(".reu_rodata")
            const val TABLE: P[2] = [[1, 300], [2, 400]]
            fun main() {}
        """.trimIndent())
        assertTrue(out.contains("@\"t.TABLE\" = constant [2 x [3 x i8]]"), out)
        assertTrue(out.contains("[3 x i8] [i8 1, i8 44, i8 1]"), out)
        assertTrue(out.contains("section \".reu_rodata\""), out)
        assertFalse(out.contains("getelementptr"), out)
    }

    @Test fun `mutually recursive struct tables use packed structs with pointers`() {
        val out = ir("""
            struct Leaf { var tag: ubyte; var text: string }
            struct Node { var leaf: Leaf; var n: ubyte = 9 }
            const val NODES: Node[1] = [[[1, a"x"]]]
            fun main() {}
        """.trimIndent())
        assertTrue(out.contains("@\"t.NODES\" = constant [1 x <{ <{ i8, ptr }>, i8 }>]"), out)
        assertTrue(out.contains("<{ i8, ptr }> <{ i8 1, ptr @str_g_0 }>"), out)
        assertTrue(out.contains("i8 9"), out)
    }
}
