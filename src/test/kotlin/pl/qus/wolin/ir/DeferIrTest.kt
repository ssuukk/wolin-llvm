package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class DeferIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `defers execute in LIFO order on normal exit and after evaluating return expression`() {
        val out = ir("""
            var trace: ubyte = 0
            fun mark(v: ubyte) { trace = v }
            fun compute(flag: bool): ubyte {
                defer { mark(1) }
                defer { mark(2) }
                if (flag) {
                    trace = 10
                    return trace + 5
                }
                return 0
            }
        """.trimIndent())
        val fn = out.substringAfter("define i8 @\"t.compute\$bool\"")
        val mark1 = """call void @"t.mark${'$'}u8"(i8 1)"""
        val mark2 = """call void @"t.mark${'$'}u8"(i8 2)"""
        val firstMark2 = fn.indexOf(mark2)
        val firstMark1 = fn.indexOf(mark1)
        assertTrue(firstMark2 >= 0 && firstMark1 > firstMark2, "Expected LIFO mark(2) before mark(1):\n$fn")
        // In the `if (flag)` branch, `trace + 5` (`add i8 ..., 5`) must happen before mark(2)
        val addPos = fn.indexOf("add i8")
        assertTrue(addPos in 0 until firstMark2, "Expected return expr evaluated before defer:\n$fn")
    }

    @Test fun `higher-order inline fun defer runs on normal exit, caller break, continue, and non-local return`() {
        val out = ir("""
            fun acquire(): ubyte { return 1 }
            fun release(x: ubyte) {}
            inline fun withLock(body: (ubyte) -> unit): bool {
                val h: ubyte = acquire()
                if (h == 0) return false
                defer { release(h) }
                body(h)
                return true
            }
            fun scan(): ubyte {
                var sum: ubyte = 0
                for (i in 0..4) {
                    withLock { h ->
                        if (i == 1) continue
                        if (i == 2) break
                        if (i == 3) return sum
                        sum += h
                    }
                }
                return sum
            }
        """.trimIndent())
        val scanFn = out.substringAfter("define i8 @\"t.scan\$\"")
        val releaseCount = Regex("""call void @"t\.release\${'$'}u8"""").findAll(scanFn).count()
        assertTrue(releaseCount >= 4, "Expected release on continue, break, non-local return, and normal exit, got $releaseCount:\n$scanFn")
    }
}
