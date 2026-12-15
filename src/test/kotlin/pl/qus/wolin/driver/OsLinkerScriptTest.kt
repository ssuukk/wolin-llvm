package pl.qus.wolin.driver

import pl.qus.wolin.ir.IrBuilder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class OsLinkerScriptTest {

    @Test fun `DriverModule emits OS noinit intrinsics only when declared`() {
        val plain = DriverModule(IrBuilder()).emit(
            listOf(CompiledFile("t.kt", "t", "define void @\"t.main\"() { ret void }", null)),
        )
        assertFalse(plain.contains("__zpNoinitStart"), plain)
        assertFalse(plain.contains("__noinitStart"), plain)
        assertFalse(plain.contains("__osStackTop"), plain)

        val withOs = DriverModule(IrBuilder()).emit(
            listOf(
                CompiledFile(
                    "kernel.kt",
                    "wolin.os.kernel",
                    "define void @\"wolin.os.kernel.main\"() { ret void }",
                    null,
                    externalSymbols = setOf(
                        "wolin.os.kernel.__zpNoinitStart",
                        "wolin.os.kernel.__zpNoinitSize",
                        "wolin.os.kernel.__noinitStart",
                        "wolin.os.kernel.__noinitSize",
                        "wolin.os.kernel.__osStackTop",
                    ),
                ),
            ),
        )
        assertTrue(withOs.contains("define i16 @\"wolin.os.kernel.__zpNoinitStart\"()"), withOs)
        assertTrue(withOs.contains("define i16 @\"wolin.os.kernel.__zpNoinitSize\"()"), withOs)
        assertTrue(withOs.contains("define i16 @\"wolin.os.kernel.__noinitStart\"()"), withOs)
        assertTrue(withOs.contains("define i16 @\"wolin.os.kernel.__noinitSize\"()"), withOs)
        assertTrue(withOs.contains("define i16 @\"wolin.os.kernel.__osStackTop\"()"), withOs)
    }

    @Test fun `--os is mutually exclusive with --hires, --all-ram, and -T`() {
        val dir = Files.createTempDirectory("wolinc-os-cli")
        val src = dir.resolve("t.kt")
        src.writeText("fun main() { }")
        val out = dir.resolve("t.prg")

        assertNotEquals(0, runCli(listOf("--os", "--hires", "-o", out.toString(), src.toString())))
        assertNotEquals(0, runCli(listOf("--os", "--all-ram", "-o", out.toString(), src.toString())))
        assertNotEquals(
            0,
            runCli(listOf("--os", "-T", "stdlib/link/c64-allram.ld", "-o", out.toString(), src.toString())),
        )
    }

    @Test fun `--os links trivial program with empty zp-noinit and exports OS boundary symbols`() {
        val dir = Files.createTempDirectory("wolinc-os-link-empty")
        val src = dir.resolve("kernel.kt")
        src.writeText(
            """
            package wolin.os
            external fun __zpNoinitStart(): uword
            external fun __zpNoinitSize(): uword
            external fun __noinitStart(): uword
            external fun __noinitSize(): uword
            external fun __osStackTop(): uword
            var sink: uword^0x0400
            fun main() {
                sink = __zpNoinitStart() + __zpNoinitSize() + __noinitStart() + __noinitSize() + __osStackTop()
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("--os", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("t.prg.map").readText()
        assertTrue(map.contains("__basic_zp_end = 0x0090"), map)
        assertTrue(map.contains("__zp_noinit_start"), map)
        assertTrue(map.contains("__zp_noinit_size"), map)
        assertTrue(map.contains("__noinit_start"), map)
        assertTrue(map.contains("__noinit_size"), map)
        assertTrue(map.contains("__stack = 0xD000"), map)
    }

    @Test fun `--os links program with non-empty zp-noinit below 0x0090`() {
        val dir = Files.createTempDirectory("wolinc-os-link-nonempty")
        val src = dir.resolve("t.kt")
        src.writeText(
            """
            package app
            var sink: uword^0x0400
            noinline fun mix(a: uword, b: uword, c: uword): uword {
                var buf: uword[4]
                buf[0] = a + b
                buf[1] = b + c
                buf[2] = a xor c
                buf[3] = buf[0] + buf[1] + buf[2]
                return buf[3]
            }
            fun main() {
                sink = mix(sink, sink + 3, sink + 7)
                while (true) {}
            }
            """.trimIndent(),
        )
        val prg = dir.resolve("t.prg")
        val rc = runCli(listOf("--os", "-o", prg.toString(), src.toString()))
        assertEquals(0, rc)
        assertTrue(prg.exists())
        val map = dir.resolve("t.prg.map").readText()
        assertTrue(map.contains("__basic_zp_end = 0x0090"), map)
        assertTrue(map.contains("__zp_noinit_start"), map)
        assertTrue(map.contains("__zp_noinit_size"), map)
        assertTrue(map.contains(".zp.noinit") || map.contains(".noinit"), map)
    }
}
