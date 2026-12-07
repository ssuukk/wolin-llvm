package pl.qus.wolin.it

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Runtime coverage for `defer` on the 6502: LIFO order, return-expression
 * evaluation before cleanup, and cleanup on caller `break`/`continue` and
 * non-local `return` through a higher-order `inline fun`.
 */
class DeferRunTest {

    @Test fun `defer runs LIFO after the return expression and on inlined break, continue, and non-local return`() {
        val bytes = runProgram("""
            var out: ubyte[16]^0x0400
            var n: ubyte = 0

            fun mark(v: ubyte) { out[n] = v; n++ }

            fun lifoOrder(): ubyte {
                var x: ubyte = 1
                defer { mark(1); x = 50 }
                defer { mark(2) }
                return x + 1
            }

            inline fun locked(body: () -> unit) {
                mark(10)
                defer { mark(11) }
                body()
            }

            fun scan(): ubyte {
                var sum: ubyte = 0
                for (i in 0..4) {
                    locked {
                        if (i == 1) continue
                        if (i == 2) break
                        sum += i + 1
                    }
                }
                return sum
            }

            fun abort(): ubyte {
                locked { return 42 }
            }

            fun main() {
                out[12] = lifoOrder()
                out[13] = scan()
                out[14] = abort()
                out[15] = n
                while (true) {}
            }
        """.trimIndent())

        // LIFO, and `return x + 1` evaluated before the first defer ran (2, not 51).
        assertEquals(2, bytes[0].toInt() and 0xff)
        assertEquals(1, bytes[1].toInt() and 0xff)
        // locked() defer on normal exit, continue, and break: i = 0, 1, 2.
        for (base in 2..7 step 2) {
            assertEquals(10, bytes[base].toInt() and 0xff, "acquire mark at trace index $base")
            assertEquals(11, bytes[base + 1].toInt() and 0xff, "release mark at trace index ${base + 1}")
        }
        // locked() defer on the non-local return from abort().
        assertEquals(10, bytes[8].toInt() and 0xff)
        assertEquals(11, bytes[9].toInt() and 0xff)
        assertEquals(2, bytes[12].toInt() and 0xff)
        assertEquals(1, bytes[13].toInt() and 0xff)
        assertEquals(42, bytes[14].toInt() and 0xff)
        assertEquals(10, bytes[15].toInt() and 0xff, "total defer marks")
    }
}
