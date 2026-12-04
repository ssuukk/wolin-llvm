package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.SourceFile
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * End-to-end 6502 execution tests for overloaded free functions, inherent
 * struct methods, overloaded trait methods (dynamic dispatch), and imports.
 */
class OverloadTest {
    @Test fun `overloaded free functions dispatch by arity and parameter type`() {
        val bytes = runProgram(
            """
            fun calc(x: ubyte): ubyte { return x + 1 }
            fun calc(a: ubyte, b: ubyte): ubyte { return a + b }
            fun calc(x: uword): uword { return x + 2 }
            fun main() {
                var r0: ubyte = calc(5)
                var r1: ubyte = calc(10, 20)
                var r2: uword = calc(300)
                var out: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                var out3: ubyte^0x403 = 0
                out = r0
                out1 = r1
                out2 = (r2 & 0xFF).toUbyte()
                out3 = (r2 shr 8).toUbyte()
                while (true) {}
            }
            """.trimIndent(),
        )
        assertEquals(6, bytes[0].toInt() and 0xFF)
        assertEquals(30, bytes[1].toInt() and 0xFF)
        assertEquals(302 and 0xFF, bytes[2].toInt() and 0xFF)
        assertEquals(302 shr 8, bytes[3].toInt() and 0xFF)
    }

    @Test fun `overloaded inherent struct methods run including this-calls`() {
        val bytes = runProgram(
            """
            struct Acc { var lo: ubyte; var hi: ubyte }
            impl Acc {
                fun add(x: ubyte) { this.add(x, 0) }
                fun add(lo: ubyte, hi: ubyte) {
                    this.lo += lo
                    this.hi += hi
                }
                fun add(x: uword) {
                    this.add((x & 0xFF).toUbyte(), (x shr 8).toUbyte())
                }
            }
            var a: Acc
            fun main() {
                a.add(3)
                a.add(0x0204)
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                out0 = a.lo
                out1 = a.hi
                while (true) {}
            }
            """.trimIndent(),
        )
        assertEquals(7, bytes[0].toInt() and 0xFF)
        assertEquals(2, bytes[1].toInt() and 0xFF)
    }

    @Test fun `overloaded trait methods dispatch dynamically through vtable`() {
        val bytes = runProgram(
            """
            trait Adder {
                fun add(x: ubyte): ubyte
                fun add(x: uword): uword
            }
            struct Bias { var k: ubyte }
            impl Bias : Adder {
                fun add(x: ubyte): ubyte { return x + this.k }
                fun add(x: uword): uword { return x + this.k.toUword() }
            }
            var b: Bias
            var ds: Adder[ubyte, 1]
            fun main() {
                b.k = 10
                ds[0] = b
                var r0: ubyte = ds[0].add(5)
                var r1: uword = ds[0].add(300)
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                out0 = r0
                out1 = (r1 & 0xFF).toUbyte()
                out2 = (r1 shr 8).toUbyte()
                while (true) {}
            }
            """.trimIndent(),
        )
        assertEquals(15, bytes[0].toInt() and 0xFF)
        assertEquals(310 and 0xFF, bytes[1].toInt() and 0xFF)
        assertEquals(310 shr 8, bytes[2].toInt() and 0xFF)
    }

    @Test fun `multi-file imported overloaded functions link and execute`() {
        val dir = Files.createTempDirectory("wolinc-overload-multi")
        val lib = dir.resolve("lib.wtk")
        val app = dir.resolve("app.wtk")
        lib.writeText(
            """
            package lib
            fun bump(x: ubyte): ubyte { return x + 1 }
            fun bump(x: uword): uword { return x + 10 }
            """.trimIndent(),
        )
        app.writeText(
            """
            package app
            import lib.bump
            fun main() {
                var a: ubyte = bump(4)
                var b: uword = bump(300)
                var out0: ubyte^0x400 = 0
                var out1: ubyte^0x401 = 0
                var out2: ubyte^0x402 = 0
                out0 = a
                out1 = (b & 0xFF).toUbyte()
                out2 = (b shr 8).toUbyte()
                while (true) {}
            }
            """.trimIndent(),
        )
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-overload-ir")
        val bytes = try {
            val linked = compileToPrgFile(listOf(lib, app), output, sdk, workDir)
            check(linked != null) { "program failed to compile" }
            ViceRunner().run(output, 0x0400, 0x040F)
        } finally {
            workDir.toFile().deleteRecursively()
        }
        assertEquals(5, bytes[0].toInt() and 0xFF)
        assertEquals(310 and 0xFF, bytes[1].toInt() and 0xFF)
        assertEquals(310 shr 8, bytes[2].toInt() and 0xFF)
    }
}
