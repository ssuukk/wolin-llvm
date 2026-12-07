package pl.qus.wolin.ir

import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.CompilerPipeline
import kotlin.test.assertTrue

class CapturingLambdaIrTest {
    private fun ir(src: String): String = CompilerPipeline().compileToIr(src, "t.wtk")

    @Test fun `typed function variables use 4-byte closure cells, env parameter, and named-function wrappers`() {
        val out = ir("""
            fun add(a: ubyte, b: ubyte): ubyte { return a + b }
            fun apply(x: ubyte, f: (ubyte, ubyte) -> ubyte): ubyte {
                return f(x, 1)
            }
            var gfn: (ubyte, ubyte) -> ubyte = add
            fun main() {
                var loc: (ubyte, ubyte) -> ubyte = { a, b -> a + b }
                val r1: ubyte = loc(2, 3)
                val r2: ubyte = apply(4, add)
                val r3: ubyte = gfn(5, 6)
            }
        """.trimIndent())
        assertTrue(out.contains("@\"t.gfn\" = global [4 x i8] zeroinitializer"), out)
        assertTrue(out.contains("alloca [4 x i8]"), out)
        assertTrue(out.contains("define i8 @\"t.__fnwrap.t.add\$u8\$u8\"(ptr %__env, i8 %a, i8 %b)"), out)
        assertTrue(out.contains("define i8 @\"t.lambda_function_0\"(ptr %__env, i8 %a, i8 %b)"), out)
        assertTrue(out.contains("call i8 %"), out)
    }

    @Test fun `uword function pointers remain raw 2-byte addresses without env parameter`() {
        val out = ir("""
            fun add(a: ubyte, b: ubyte): ubyte { return a + b }
            fun main(): ubyte {
                var p: uword = add
                return p(2, 3)
            }
        """.trimIndent())
        assertTrue(out.contains("ptrtoint i8* @\"t.add\$u8\$u8\" to i16"), out)
        assertTrue(!out.contains("__fnwrap"), out)
    }

    @Test fun `capturing lambdas allocate stack env, store by-val and by-ref captures, and load via __env`() {
        val out = ir("""
            struct Counter { var v: ubyte }
            fun run(step: ubyte): ubyte {
                val fixed: ubyte = 3
                var count: ubyte = 10
                var c: Counter
                val fn: (ubyte) -> ubyte = { x ->
                    count += x
                    c.v += step
                    count + fixed
                }
                return fn(2)
            }
        """.trimIndent())
        // Entry block allocates the env struct (1 + 2 + 2 + 1 = 6 bytes) and closure cell
        assertTrue(out.contains("alloca [6 x i8]"), out)
        // Lambda unpacks from %__env
        assertTrue(out.contains("define i8 @\"t.lambda_function_0\"(ptr %__env, i8 %x)"), out)
        assertTrue(out.contains("getelementptr i8, ptr %__env, i16"), out)
    }

    @Test fun `nested capturing lambda forwards captures through outer __env`() {
        val out = ir("""
            fun run(k: ubyte): ubyte {
                var acc: ubyte = 1
                val outer: () -> ubyte = {
                    val inner: () -> ubyte = {
                        acc += k
                        acc
                    }
                    inner()
                }
                return outer()
            }
        """.trimIndent())
        assertTrue(out.contains("define i8 @\"t.lambda_function_0\"(ptr %__env)"), out)
        assertTrue(out.contains("define i8 @\"t.lambda_function_1\"(ptr %__env)"), out)
    }

    @Test fun `inline 2-byte env packs into env_ptr with no stack env alloca and returns packed i32`() {
        val out = ir("""
            fun makeAffine(a: ubyte, b: ubyte): (ubyte) -> ubyte {
                return { x -> x + a + b }
            }
        """.trimIndent())
        val fn = out.substringAfter("define i32 @\"t.makeAffine\$u8\$u8\"").substringBefore("define ")
        assertTrue(!fn.contains("alloca [1 x i8]") && !fn.contains("alloca [2 x i8]"), "Expected zero env alloca for inline 2-byte capture:\n$fn")
        assertTrue(out.contains("shl i16"), out)
        assertTrue(out.contains("lshr i16"), out)
        assertTrue(out.contains("ptrtoint ptr %__env to i16"), out)
    }
}
