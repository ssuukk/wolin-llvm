package pl.qus.wolin.it

import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

class ExtensionFunctionItTest {

    private fun runFiles(files: List<Path>, startAddr: Int, endAddr: Int): ByteArray {
        val dir = Files.createTempDirectory("wolinc-ext-it")
        val output = dir.resolve("out.prg").toAbsolutePath()
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        val workDir = Files.createTempDirectory("wolinc-ext-ir")
        try {
            val linked = compileToPrgFile(files, output, sdk, workDir)
            check(linked != null) { "program did not compile" }
            return ViceRunner().run(output, startAddr, endAddr)
        } finally {
            workDir.toFile().deleteRecursively()
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun `stdlib json Stream extensions escape bytes and strings into MemStream on C64`() {
        val dir = Files.createTempDirectory("wolinc-json-ext")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                package app
                import c64.io.MemStream
                import wolin.jsonWriteEscaped
                import wolin.jsonWriteEscapedByte

                var buf: ubyte[32]^0xc000
                var outLen: ubyte^0xc030 = 0
                var ms: MemStream

                fun main() {
                    ms.attach(0xc000, 32)
                    var n: uword = ms.jsonWriteEscaped("a\"b\\c")
                    n += ms.jsonWriteEscapedByte(0x0a)
                    outLen = n.toUbyte()
                    while (true) {}
                }
                """.trimIndent(),
            )
            val stdlib = Path.of("stdlib")
            val mem = runFiles(
                listOf(
                    stdlib.resolve("wolin/mem.kt"),
                    stdlib.resolve("c64/io/stream.kt"),
                    stdlib.resolve("util/json.kt"),
                    main,
                ),
                0xc000,
                0xc031,
            )
            // PETSCII: 'a'=0x41, '\\'=0x5c, '"'=0x22, 'b'=0x42, '\\'=0x5c, '\\'=0x5c, 'c'=0x43, '\\'=0x5c, 'n'=0x4e
            val expected = intArrayOf(0x41, 0x5c, 0x22, 0x42, 0x5c, 0x5c, 0x43, 0x5c, 0x4e)
            assertEquals(expected.size, mem[0x30].toInt() and 0xFF)
            for (i in expected.indices) {
                assertEquals(expected[i], mem[i].toInt() and 0xFF, "mismatch at byte $i")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun `scalar, struct, generic, and higher-order inline extensions run on C64`() {
        val dir = Files.createTempDirectory("wolinc-ext-features")
        try {
            val main = dir.resolve("main.kt")
            main.writeText(
                """
                trait Valued { fun value(): ubyte }
                struct Box { var v: ubyte }
                impl Box : Valued {
                    fun value(): ubyte { return this.v }
                }

                fun ubyte.double(): ubyte { return this + this }
                fun Box.plus(k: ubyte = this.v): ubyte { return this.v + k }
                fun <T : Valued> T.triple(): ubyte { return this.value() * 3 }
                inline fun Box.transform(f: (ubyte) -> ubyte): ubyte { return f(this.v) }

                var box: Box
                var out0: ubyte^0xc000 = 0
                var out1: ubyte^0xc001 = 0
                var out2: ubyte^0xc002 = 0
                var out3: ubyte^0xc003 = 0
                var out4: ubyte^0xc004 = 0

                fun main() {
                    box.v = 7
                    val x: ubyte = 9
                    out0 = x.double()
                    out1 = box.plus()
                    out2 = box.plus(k = 5)
                    out3 = box.triple<Box>()
                    out4 = box.transform { n -> n + 10 }
                    while (true) {}
                }
                """.trimIndent(),
            )
            val mem = runFiles(listOf(main), 0xc000, 0xc005)
            assertEquals(18, mem[0].toInt() and 0xFF)
            assertEquals(14, mem[1].toInt() and 0xFF)
            assertEquals(12, mem[2].toInt() and 0xFF)
            assertEquals(21, mem[3].toInt() and 0xFF)
            assertEquals(17, mem[4].toInt() and 0xFF)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
