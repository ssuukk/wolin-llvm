package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.ProgramBuilder
import pl.qus.wolin.driver.SourceFile
import kotlin.test.assertTrue

class ScopedBorrowIrTest {
    private val runtimeStub = """
        package wolin
        fun reuPinRead(h: udword): uword { return 0xc000 }
        fun reuPinWrite(h: udword): uword { return 0xc000 }
        fun reuUnpin(h: udword) {}
        inline fun <T> reuRead(handle: udword, body: (val view: T^) -> unit): bool {
            val addr: uword = reuPinRead(handle)
            if (addr == 0) return false
            defer { reuUnpin(handle) }
            var view: T^addr
            body(view)
            return true
        }
        inline fun <T> reuWrite(handle: udword, body: (var view: T^) -> unit): bool {
            val addr: uword = reuPinWrite(handle)
            if (addr == 0) return false
            defer { reuUnpin(handle) }
            var view: T^addr
            body(view)
            return true
        }
    """.trimIndent()

    private fun irForMain(src: String): String {
        val program = ProgramBuilder().build(
            listOf(
                SourceFile("reu_heap.wtk", runtimeStub),
                SourceFile("main.wtk", src),
            ),
        )
        val mainFile = program.files.first { it.fileName == "main.wtk" }
        return ModuleEmitter().emitFile(program, mainFile.mangledPrefix)
    }

    @Test fun `reuWrite and reuRead guard against null addr and emit reuUnpin on exit`() {
        val out = irForMain("""
            package app
            import wolin.*
            struct Enemy { var hp: ubyte }
            fun main() {
                val h: udword = 0x00040001
                reuWrite<Enemy>(h) { e ->
                    e.hp = 7
                }
            }
        """.trimIndent())
        assertTrue(out.contains("call i16 @\"wolin.reu_heap.reuPinWrite\$u32\""), out)
        assertTrue(out.contains("icmp eq i16"), out)
        assertTrue(out.contains("store volatile i8 7"), out)
        assertTrue(out.contains("call void @\"wolin.reu_heap.reuUnpin\$u32\""), out)
    }

    @Test fun `nested borrows and early return emit LIFO reuUnpin after evaluating return value`() {
        val out = irForMain("""
            package app
            import wolin.*
            struct Enemy { var hp: ubyte }
            fun check(h1: udword, h2: udword): ubyte {
                reuRead<Enemy>(h1) { e1 ->
                    reuWrite<Enemy>(h2) { e2 ->
                        e2.hp = e1.hp
                        if (e1.hp > 0) {
                            return e1.hp + 1
                        }
                    }
                }
                return 0
            }
        """.trimIndent())
        val unpinCount = Regex("""call void @"wolin\.reu_heap\.reuUnpin\${'$'}u32"""").findAll(out).count()
        assertTrue(unpinCount >= 4, "Expected unpins for early return (2) + normal exits (2), got $unpinCount:\n$out")
        assertTrue(out.contains("call i16 @\"wolin.reu_heap.reuPinRead\$u32\""), out)
        assertTrue(out.contains("call i16 @\"wolin.reu_heap.reuPinWrite\$u32\""), out)
    }

    @Test fun `break and continue inside borrow exit loop unpin before branching`() {
        val out = irForMain("""
            package app
            import wolin.*
            struct Enemy { var hp: ubyte }
            fun scan(h: udword): ubyte {
                var sum: ubyte = 0
                for (i in 0..3) {
                    reuRead<Enemy>(h) { e ->
                        if (e.hp == 0) continue
                        if (e.hp == 99) break
                        sum += e.hp
                    }
                }
                return sum
            }
        """.trimIndent())
        val unpinCount = Regex("""call void @"wolin\.reu_heap\.reuUnpin\${'$'}u32"""").findAll(out).count()
        assertTrue(unpinCount >= 3, "Expected unpins for continue, break, and normal exit, got $unpinCount:\n$out")
    }
}
