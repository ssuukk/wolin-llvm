package pl.qus.wolin.it

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import pl.qus.wolin.driver.SdkLocator
import pl.qus.wolin.driver.compileToPrgFile
import pl.qus.wolin.test.ViceRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals

class StrBufTest {

    @Test fun `strbuf bounds formatting and utf8 truncation run on 6502`() {
        val sdk = SdkLocator.locate(
            env = System.getenv(),
            globRoots = listOf(Path.of(System.getProperty("user.home"), ".local/share/rust-mos")),
        )
        assumeTrue(sdk != null, "LLVM-MOS SDK unavailable")
        val dir = Files.createTempDirectory("wolinc-strbuf")
        val main = dir.resolve("main.kt")
        main.writeText(
            """
            package app
            import wolin.*

            var out: ubyte[uword, 128]^0xC000
            var src: ubyte[9] = a"XYZ12345"
            var utf: ubyte[8] = [0x41, 0xC3, 0xA9, 0x42, 0x00, 0x00, 0x00, 0x00]
            var sb: StrBuf

            fun main() {
                // 1: set/append/byteAt in out[0..15]
                sb.attach(slice(out, 0), 16)
                out[100] = sb.set(a"Hi")
                out[101] = sb.append(a"!")
                out[102] = sb.byteAt(1)
                out[103] = if (sb.isFull()) 1 else 0

                // 2: capacity 1 holds only NUL
                sb.attach(slice(out, 16), 1)
                out[104] = sb.set(a"abc")
                out[105] = if (sb.appendByte(a'x')) 1 else 0
                out[106] = if (sb.isFull()) 1 else 0

                // 3: appendDec values into out[20..47]
                sb.attach(slice(out, 20), 32)
                sb.appendDec(0)
                sb.append(a"|")
                sb.appendDec(9)
                sb.append(a"|")
                sb.appendDec(10)
                sb.append(a"|")
                sb.appendDec(255)
                sb.append(a"|")
                sb.appendDec(65535)
                out[107] = sb.len

                // 4: hex and byte hex into out[52..75]
                sb.attach(slice(out, 52), 24)
                sb.appendHex(0)
                sb.append(a"|")
                sb.appendHex(15)
                sb.append(a"|")
                sb.appendHex(4660)
                sb.append(a"|")
                sb.appendByteHex(0x0a)
                out[108] = sb.len

                // 5: setBytes from a slice source into out[76..83]
                sb.attach(slice(out, 76), 8)
                sb.setBytes(slice(src, 3), 4)
                out[109] = sb.len

                // 6: UTF-8-aware truncation into out[84..91]
                sb.attach(slice(out, 84), 8)
                sb.setBytes(utf, 4)
                out[110] = sb.len
                sb.truncateUtf8(2)
                out[111] = sb.len
                out[112] = out[84]
                sb.attach(slice(out, 84), 8)
                sb.setBytes(utf, 4)
                sb.truncateUtf8(3)
                out[113] = sb.len
                out[114] = out[85]
                out[115] = out[86]

                // 7: exact-fit buffer out[92..95] (cap 4 stores 3 bytes + NUL)
                sb.attach(slice(out, 92), 4)
                out[116] = sb.set(a"123456")
                out[117] = out[92]
                out[118] = out[95]
                out[119] = sb.byteAt(3)
                while (true) {}
            }
            """.trimIndent(),
        )
        val output = dir.resolve("out.prg").toAbsolutePath()
        val workDir = Files.createTempDirectory("wolinc-strbuf-ir")
        try {
            val linked = compileToPrgFile(
                listOf(Path.of("stdlib/wolin/strbuf.kt"), main),
                output,
                sdk!!,
                workDir,
            )
            check(linked != null) { "StrBuf program failed to compile" }
            val mem = ViceRunner().run(output, 0xC000, 0xC07F)
            val s = (0..15).takeWhile { (mem[it].toInt() and 0xFF) != 0 }
                .map { (mem[it].toInt() and 0xFF).toChar() }.joinToString("")
            assertEquals("Hi!", s, "first buffer content")
            assertEquals(2, mem[100].toInt() and 0xFF, "set length")
            assertEquals(3, mem[101].toInt() and 0xFF, "append length")
            assertEquals('i'.code, mem[102].toInt() and 0xFF, "byteAt(1)")
            assertEquals(0, mem[103].toInt() and 0xFF, "16-byte cap not full after 3 bytes")

            assertEquals(0, mem[104].toInt() and 0xFF, "cap 1 set length")
            assertEquals(0, mem[105].toInt() and 0xFF, "cap 1 appendByte rejected")
            assertEquals(1, mem[106].toInt() and 0xFF, "cap 1 isFull")
            assertEquals(0, mem[16].toInt() and 0xFF, "cap 1 NUL only")

            assertEquals(16, mem[107].toInt() and 0xFF, "appendDec length")
            assertEquals("0|9|10|255|65535", cString(mem, 20, 16), "appendDec")
            assertEquals(17, mem[108].toInt() and 0xFF, "appendHex length")
            assertEquals("0000|000F|1234|0A", cString(mem, 52, 17), "appendHex")

            assertEquals(4, mem[109].toInt() and 0xFF, "setBytes slice source")
            val sliced = (76..79).map { (mem[it].toInt() and 0xFF).toChar() }.joinToString("")
            assertEquals("1234", sliced, "setBytes copied from slice")

            assertEquals(4, mem[110].toInt() and 0xFF, "utf8 original len")
            assertEquals(1, mem[111].toInt() and 0xFF, "truncateUtf8(2) drops partial 2-byte sequence")
            assertEquals('A'.code, mem[112].toInt() and 0xFF, "truncateUtf8 kept A")
            assertEquals(3, mem[113].toInt() and 0xFF, "truncateUtf8(3) keeps complete 2-byte sequence")
            assertEquals(0xC3, mem[114].toInt() and 0xFF, "kept lead byte of é")
            assertEquals(0xA9, mem[115].toInt() and 0xFF, "kept continuation byte of é")

            assertEquals(3, mem[116].toInt() and 0xFF, "exact-fit cap 4 stores 3 bytes")
            assertEquals('1'.code, mem[117].toInt() and 0xFF, "exact-fit first byte")
            assertEquals(0, mem[118].toInt() and 0xFF, "exact-fit NUL terminator")
            assertEquals(0, mem[119].toInt() and 0xFF, "byteAt out of range returns 0")
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun cString(mem: ByteArray, offset: Int, len: Int): String =
        (offset until offset + len).map { (mem[it].toInt() and 0xFF).toChar() }.joinToString("")
}
